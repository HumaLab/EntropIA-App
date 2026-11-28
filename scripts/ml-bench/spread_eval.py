#!/usr/bin/env python3
"""Spread/low-IoU crop rules (T13 S5/S6/S8). English code/comments.

Pool: /tmp/entropia-ml/field50_eval (50 field photos) +
/tmp/entropia-ml/capturas_eval (62 archival with GT). Type mapping via
field50_bench.img_type (agnostic, document-first). Metrics mirror
field50_bench: applied, correct IoU>=0.90, harm>3%, harm>1% (content
loss), mean IoU/loss. Abstention scores loss 0.

Production (0.1.4) presets mirror Kotlin CropPolicy.PRESETS exactly,
including the D6 step-4 hull outset per level and the outset-only
fallback (7b20687: when only the outset breaks acceptQuad, the
unexpanded hull / raw rescue still applies). Geometry reuses the
validated preset_sweep mirror (tight hull + Kotlin-grid IoU +
acceptQuad), computed in the den frame ((det-1)*stride, the exact
Kotlin detection-px frame scaled by stride). L3 hybrid scores the
recorded JVM quad wherever both mirror and production apply
(exact production geometry); validation line reports decided-agree
and mean IoU(mirror,recorded) like preset_sweep.

Candidates (at most 3, all additive, S6-safe: never smaller than the
inputs, always accept-gated):
  A containment-rescue: classic inside DQ (inter/classic>=0.95, area
    ratio classic/DQ<0.85) and DQ>=0.90 -> apply DQ with the level
    outset (fallback to raw DQ when only the outset breaks the gate).
  B rescue-outset: rescue path outset raised from 1% to the level hull
    outset (2.4/2.4/2.4/1.5/0.5), same gates, same fallback.
  C confident-hull: both quads present, IoU below the gate, but
    DQ>=0.90 -> apply the hull with the level outset (fallback to raw
    hull). Superset of A without the containment check.

Rule (non-negotiable): a candidate ships ONLY if, at EVERY level
L1-L5, no type's harm>3% AND harm>1% exceeds production at that
level. Report per type/level applied/correct/harm.

Usage: /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/spread_eval.py
Writes stdout tables. Default outputs of corner_policy.py untouched.
"""
from __future__ import annotations

import json
import statistics
import sys
from pathlib import Path

sys.path.insert(0, "/tmp/entropia-ml/scratch_tight")
sys.path.insert(0, str(Path(__file__).resolve().parent))
from preset_sweep import load_all, precompute_cd, TYPES  # noqa: E402
from preset_sweep import accept_quad, kotlin_iou  # noqa: E402
from corner_policy import rescue_outset_px  # noqa: E402
from score import poly_metrics  # noqa: E402
from field50_bench import img_type  # noqa: E402 (mapping check only)

SETS_WANTED = ("field50_eval", "capturas_eval")
# Production presets: (agree, dqMin, hi, rescueT) + hull outset per level.
PRESETS = {
    1: ((0.80, 0.5, None, None), 2.4),
    2: ((0.80, 0.5, 0.93, 0.80), 2.4),
    3: ((0.80, 0.5, 0.90, 0.80), 2.4),
    4: ((0.80, 0.5, 0.88, 0.80), 1.5),
    5: ((0.80, 0.5, 0.88, 0.75), 0.5),
}
KNOWN_2 = {"field50_eval:foto_00015-e65d19d3",
           "field50_eval:foto_00020-013646ac"}


def outset_norm_to_px(base_px, dx, dy, k_pct, conf):
    """Outset a den-px quad by k% of den diag, accept-gated (norm frame).

    Returns (quad_px|None, fallback_flag). Fallback (production 7b20687):
    when the outset quad fails acceptQuad but the raw base passes, the
    raw base applies with outset 0.0 recorded.
    """
    if base_px is None:
        return None, False
    if k_pct == 0:
        try:
            qn = [[x / dx, y / dy] for x, y in base_px]
            return (base_px, False) if accept_quad(qn, conf) else (None, False)
        except Exception:
            return None, False
    try:
        q = rescue_outset_px(base_px, dx, dy, k_pct)
    except Exception:
        return None, False
    if q is None:
        return None, False
    try:
        qn = [[x / dx, y / dy] for x, y in q]
        if accept_quad(qn, conf):
            return q, False
    except Exception:
        pass
    try:
        raw = [[x / dx, y / dy] for x, y in base_px]
        if accept_quad(raw, conf):
            return base_px, True
    except Exception:
        pass
    return None, False


def rescue_for(r, thresh, k_pct):
    """DQ-alone rescue in den frame with fallback. Returns px quad|None."""
    if r["dq"] is None or not isinstance(r["dc"], (int, float)):
        return None
    if r["dc"] < thresh:
        return None
    dx, dy = r["den_x"], r["den_y"]
    try:
        base = [[x, y] for x, y in r["dq"]]
        # _rescue precomputed is k=1 metadata-frame; recompute in den.
        q = rescue_outset_px(r["dq"], dx, dy, k_pct) if k_pct else [row[:] for row in r["dq"]]
    except Exception:
        return None
    if q is None:
        return None
    try:
        qn = [[x / dx, y / dy] for x, y in q]
        if accept_quad(qn, r["dc"]):
            return q
    except Exception:
        pass
    if k_pct:
        try:
            raw = [[min(max(x, 0.0), float(dx)), min(max(y, 0.0), float(dy))]
                   for x, y in r["dq"]]
            qn = [[x / dx, y / dy] for x, y in raw]
            if accept_quad(qn, r["dc"]):
                return raw
        except Exception:
            pass
    return None


def prod_quad(r, level):
    """Production (0.1.4) decision at level. Returns px quad|None."""
    (agree, dq_min, hi, rescue_t), h = PRESETS[level]
    cok = r["cq"] is not None and r["cc"] >= 0.60
    dx, dy = r["den_x"], r["den_y"]
    if cok and r["dq"] is not None:
        cd = r.get("_cd", float("nan"))
        if cd == cd and ((hi is not None and cd >= hi)
                         or (cd >= agree and r["dc"] >= dq_min)):
            q, _ = outset_norm_to_px(r.get("_hull"), dx, dy, h, r["cc"])
            return q
        return None
    if (not cok) and rescue_t is not None and r["dq"] is not None \
            and r["dc"] >= rescue_t:
        return rescue_for(r, rescue_t, 1.0)
    return None


def containment(r):
    """inter(classic,DQ)/area(classic) + area ratio, via den-frame rasters."""
    import cv2
    import numpy as np
    if r["cq"] is None or r["dq"] is None:
        return 0.0, 1.0
    dx, dy = r["den_x"], r["den_y"]
    try:
        c = np.zeros((dy, dx), np.uint8)
        d = np.zeros((dy, dx), np.uint8)
        cv2.fillPoly(c, [__import__("numpy").array(r["cq"], __import__("numpy").int32)], 1)
        cv2.fillPoly(d, [__import__("numpy").array(r["dq"], __import__("numpy").int32)], 1)
        ca = float(c.sum())
        if ca <= 0:
            return 0.0, 1.0
        inter = float(((c & d)).sum())
        da = float(d.sum())
        return inter / ca, (ca / da if da > 0 else 1.0)
    except Exception:
        return 0.0, 1.0


def cand_a_quad(r, level):
    """A: classic-inside-DQ containment rescue with level outset."""
    (agree, dq_min, hi, rescue_t), h = PRESETS[level]
    q0 = prod_quad(r, level)
    if q0 is not None:
        return q0
    if r["cq"] is None or r["dq"] is None:
        return None
    if not isinstance(r["dc"], (int, float)) or r["dc"] < 0.90:
        return None
    cov, ratio = containment(r)
    if not (cov >= 0.95 and ratio < 0.85):
        return None
    dx, dy = r["den_x"], r["den_y"]
    try:
        base = [[x, y] for x, y in r["dq"]]
        q, _ = outset_norm_to_px(base, dx, dy, h, r["dc"])
        return q
    except Exception:
        return None


def cand_b_quad(r, level):
    """B: production gates, rescue outset raised to the level outset."""
    (agree, dq_min, hi, rescue_t), h = PRESETS[level]
    cok = r["cq"] is not None and r["cc"] >= 0.60
    dx, dy = r["den_x"], r["den_y"]
    if cok and r["dq"] is not None:
        cd = r.get("_cd", float("nan"))
        if cd == cd and ((hi is not None and cd >= hi)
                         or (cd >= agree and r["dc"] >= dq_min)):
            q, _ = outset_norm_to_px(r.get("_hull"), dx, dy, h, r["cc"])
            return q
        return None
    if (not cok) and rescue_t is not None and r["dq"] is not None \
            and r["dc"] >= rescue_t:
        return rescue_for(r, rescue_t, h)
    return None


def cand_c_quad(r, level):
    """C: confident-DQ hull on low IoU (DQ>=0.90, both present)."""
    (agree, dq_min, hi, rescue_t), h = PRESETS[level]
    cok = r["cq"] is not None and r["cc"] >= 0.60
    dx, dy = r["den_x"], r["den_y"]
    if cok and r["dq"] is not None:
        cd = r.get("_cd", float("nan"))
        gated = cd == cd and ((hi is not None and cd >= hi)
                              or (cd >= agree and r["dc"] >= dq_min))
        if gated:
            q, _ = outset_norm_to_px(r.get("_hull"), dx, dy, h, r["cc"])
            return q
        if isinstance(r["dc"], (int, float)) and r["dc"] >= 0.90 \
                and r.get("_hull") is not None:
            q, _ = outset_norm_to_px(r.get("_hull"), dx, dy, h, r["cc"])
            return q
        return None
    if (not cok) and rescue_t is not None and r["dq"] is not None \
            and r["dc"] >= rescue_t:
        return rescue_for(r, rescue_t, 1.0)
    return None


def score_quads(rs, qfn):
    per = {t: {"n": 0, "app": 0, "ok": 0, "h1": 0, "h3": 0,
               "ious": [], "loss": []} for t in TYPES}
    for r in rs:
        s = per[r["type"]]
        s["n"] += 1
        try:
            q = qfn(r)
        except Exception:
            q = None
        if q is None:
            s["loss"].append(0.0)
            continue
        try:
            m = poly_metrics(r["gt"], q, r["w"], r["h"])
        except Exception:
            s["loss"].append(0.0)
            continue
        s["app"] += 1
        s["ious"].append(m["iou"])
        s["loss"].append(m["content_loss"])
        if m["iou"] >= 0.90:
            s["ok"] += 1
        if m["content_loss"] > 0.01:
            s["h1"] += 1
        if m["content_loss"] > 0.03:
            s["h3"] += 1
    return per


def main() -> int:
    recs = load_all()
    precompute_cd(recs)
    rs = [r for r in recs if r["id"].split(":")[0] in SETS_WANTED]
    print(f"images: {len(rs)} ({sorted(set(r['id'].split(':')[0] for r in rs))})")
    by_type = {t: [r for r in rs if r["type"] == t] for t in TYPES}
    print("counts: " + ", ".join(f"{t}={len(by_type[t])}" for t in TYPES))
    # L3 mirror-vs-recorded validation (hybrid scoring basis).
    agree = tot = 0
    ious = []
    for r in rs:
        m = prod_quad(r, 3)
        if r["id"] in KNOWN_2:
            continue
        tot += 1
        agree += 1 if ((m is not None) == (r["pq"] is not None)) else 0
        if m is not None and r["pq"] is not None:
            try:
                ious.append(poly_metrics(m, r["pq"], r["w"], r["h"])["iou"])
            except Exception:
                pass
    mean_iou = statistics.mean(ious) if ious else 0.0
    print(f"mirror validation L3 (excl KNOWN_2): decided-agree "
          f"{agree}/{tot} = {agree / tot if tot else 0:.4f}; "
          f"mean IoU(mirror,recorded)={mean_iou:.4f} (n={len(ious)})")
    fns = {"PROD": prod_quad, "A-contain": cand_a_quad,
           "B-rescueOut": cand_b_quad, "C-confHull": cand_c_quad}
    all_per = {}
    for name, fn in fns.items():
        all_per[name] = {}
        for lv in (1, 2, 3, 4, 5):
            all_per[name][lv] = score_quads(rs, lambda r, _f=fn, _l=lv: _f(r, _l))
    for lv in (1, 2, 3, 4, 5):
        print(f"===== L{lv} =====")
        print("| policy | " + " | ".join(TYPES) + " |")
        print("|---|" + "---|" * len(TYPES))
        for name in fns:
            per = all_per[name][lv]
            cells = " ".join(
                f"{t}=a{per[t]['app']}/ok{per[t]['ok']}/"
                f"h3={per[t]['h3']}/h1={per[t]['h1']}" for t in TYPES)
            print(f"{name}: {cells}")
    print("===== harm rule (candidate vs PROD, same level) =====")
    verdict = {}
    for name in ("A-contain", "B-rescueOut", "C-confHull"):
        ok_all = True
        bad = []
        for lv in (1, 2, 3, 4, 5):
            for t in TYPES:
                p, c = all_per["PROD"][lv][t], all_per[name][lv][t]
                if c["h3"] > p["h3"] or c["h1"] > p["h1"]:
                    ok_all = False
                    bad.append(f"L{lv}/{t}: prod h3={p['h3']}/h1={p['h1']} "
                               f"vs {name} h3={c['h3']}/h1={c['h1']}")
        verdict[name] = ok_all
        print(f"{name}: {'PASS all levels' if ok_all else 'FAIL'}")
        for b in bad:
            print(f"  {b}")
        # Spread gains where it matters.
        gains = " ".join(
            f"L{lv}: prod a{all_per['PROD'][lv]['spread']['app']}/"
            f"ok{all_per['PROD'][lv]['spread']['ok']} vs {name} "
            f"a{all_per[name][lv]['spread']['app']}/"
            f"ok{all_per[name][lv]['spread']['ok']}" for lv in (1, 2, 3, 4, 5))
        print(f"  spread {gains}")
    # JSON dump for results.md (machine-readable, /tmp only).
    out = {"counts": {t: len(by_type[t]) for t in TYPES},
           "validation_L3": {"agree": agree, "total": tot,
                             "mean_iou": mean_iou},
           "levels": {}}
    for lv in (1, 2, 3, 4, 5):
        out["levels"][str(lv)] = {
            name: {t: {"n": all_per[name][lv][t]["n"],
                       "applied": all_per[name][lv][t]["app"],
                       "ok90": all_per[name][lv][t]["ok"],
                       "harm3": all_per[name][lv][t]["h3"],
                       "harm1": all_per[name][lv][t]["h1"],
                       "mean_iou": (statistics.mean(all_per[name][lv][t]["ious"])
                                    if all_per[name][lv][t]["ious"] else 0.0),
                       "mean_loss": (statistics.mean(all_per[name][lv][t]["loss"])
                                     if all_per[name][lv][t]["loss"] else 0.0)}
                   for t in TYPES} for name in fns}
    Path("/tmp/entropia-ml/spread").mkdir(parents=True, exist_ok=True)
    Path("/tmp/entropia-ml/spread/spread_eval.json").write_text(
        json.dumps(out, indent=2) + "\n")
    print("wrote /tmp/entropia-ml/spread/spread_eval.json")
    return 0


if __name__ == "__main__":
    sys.exit(main())
