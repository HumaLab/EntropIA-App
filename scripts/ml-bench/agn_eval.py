#!/usr/bin/env python3
"""AGN1912 production measurement + spread-rule candidates (T13b S5/S6/S8).

Pool: field50_eval + capturas_eval + agn1912_eval (162 images). Metrics mirror
field50_bench/spread_eval: applied, correct IoU>=0.90, harm>3%, harm>1%
(content loss); abstention scores loss 0. Production presets mirror Kotlin
CropPolicy.PRESETS exactly (see spread_eval.py).

Usage: /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/agn_eval.py [prod|diag|cand]
  prod: production 0.1.4 per type/level on AGN1912 (+ mirror validation).
  diag: failure-mode diagnosis on AGN1912.
  cand: candidate evaluation on all three sets, type-balanced macro, harm rule.
Writes stdout tables. No repo outputs (results go to /tmp only).
"""
from __future__ import annotations

import json
import statistics
import sys
from pathlib import Path

sys.path.insert(0, "/tmp/entropia-ml/scratch_tight")
sys.path.insert(0, str(Path(__file__).resolve().parent))
from preset_sweep import (  # noqa: E402
    load_all as _load_all_base, precompute_cd, TYPES,
    accept_quad, kotlin_iou, to_norm, det_stride,
    unfold_quad,
)
from preset_sweep import SETS as _SETS  # noqa: E402
from corner_policy import rescue_outset_px  # noqa: E402
from score import poly_metrics  # noqa: E402
from field50_bench import img_type as _img_type_base  # noqa: E402
import spread_eval as SE  # noqa: E402 (production + candidate fns)

SETS3 = ("field50_eval", "capturas_eval", "agn1912_eval")
PRESETS = SE.PRESETS


def img_type3(setname: str, g: dict):
    if setname == "agn1912_eval":
        for f in g.get("flags", []):
            if f.startswith("type:"):
                t = f[5:]
                if t in ("spread", "single", "stack", "cover"):
                    return t
        return None
    return _img_type_base(setname, g)


def load_all3():
    import preset_sweep as PS
    old_sets, old_fn = PS.SETS, PS.img_type
    PS.SETS, PS.img_type = SETS3, img_type3
    try:
        return _load_all_base()
    finally:
        PS.SETS, PS.img_type = old_sets, old_fn


def score_level(rs, qfn, level):
    per = {t: {"n": 0, "app": 0, "ok": 0, "h1": 0, "h3": 0,
               "ious": [], "loss": []} for t in TYPES}
    for r in rs:
        s = per[r["type"]]
        s["n"] += 1
        try:
            q = qfn(r, level)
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


def cmd_prod() -> int:
    recs = load_all3()
    precompute_cd(recs)
    agn = [r for r in recs if r["id"].startswith("agn1912_eval:")]
    print(f"agn1912 images with classic+neural: {len(agn)}")
    by_type: dict = {}
    for r in agn:
        by_type.setdefault(r["type"], []).append(r["id"])
    for t, ids in sorted(by_type.items()):
        print(f"  {t}: {len(ids)}")
    # Mirror validation L3 vs recorded JVM quads.
    agree = tot = 0
    ious = []
    for r in agn:
        m = SE.prod_quad(r, 3)
        tot += 1
        agree += 1 if ((m is not None) == (r["pq"] is not None)) else 0
        if m is not None and r["pq"] is not None:
            try:
                ious.append(poly_metrics(m, r["pq"], r["w"], r["h"])["iou"])
            except Exception:
                pass
    mi = statistics.mean(ious) if ious else 0.0
    print(f"mirror validation L3: decided-agree {agree}/{tot} = "
          f"{agree / tot if tot else 0:.4f}; mean IoU(mirror,recorded)={mi:.4f} "
          f"(n={len(ious)})")
    print("===== production 0.1.4 on AGN1912 per type/level =====")
    for lv in (1, 2, 3, 4, 5):
        per = score_level(agn, SE.prod_quad, lv)
        cells = " | ".join(
            f"{t}: a{per[t]['app']}/ok{per[t]['ok']}/h3={per[t]['h3']}/h1={per[t]['h1']}"
            for t in TYPES if per[t]["n"])
        print(f"L{lv}: {cells}")
    # Abstain reasons at L3 (classic absent vs disagree).
    n_abs = n_noclassic = n_dis = n_resth = 0
    for r in agn:
        if SE.prod_quad(r, 3) is not None:
            continue
        n_abs += 1
        cok = r["cq"] is not None and r["cc"] >= 0.60
        if not cok:
            n_noclassic += 1
            if r["dq"] is not None and isinstance(r["dc"], (int, float)):
                if r["dc"] < 0.80:
                    n_resth += 1
        else:
            n_dis += 1
    print(f"L3 abstains: {n_abs}/{len(agn)} (no-classic {n_noclassic} "
          f"of which rescue-below-threshold {n_resth}; disagree {n_dis})")
    return 0


def cmd_diag() -> int:
    import cv2
    import numpy as np
    recs = load_all3()
    precompute_cd(recs)
    agn = [r for r in recs if r["id"].startswith("agn1912_eval:")]
    print(f"diag on {len(agn)} agn1912 images")
    # Classic quality vs GT; DQ quality vs GT; containment cases.
    rows = []
    for r in agn:
        try:
            ciou = poly_metrics(r["gt"], r["cq"], r["w"], r["h"])["iou"] \
                if r["cq"] is not None else float("nan")
        except Exception:
            ciou = float("nan")
        try:
            diou = poly_metrics(r["gt"], r["dq"], r["w"], r["h"])["iou"] \
                if r["dq"] is not None else float("nan")
        except Exception:
            diou = float("nan")
        cd = r.get("_cd", float("nan"))
        # Border brightness: dark printer vs wood desk (mean luma outer 6%).
        try:
            im = cv2.imread(
                f"/tmp/entropia-ml/agn1912_eval/images/{r['id'].split(':')[1]}.png".replace(
                    r['id'].split(':')[1] + ".png",
                    r['id'].split(':')[1] + ".png"),
                cv2.IMREAD_GRAYSCALE)
            if im is None:
                ev = Path("/tmp/entropia-ml/agn1912_eval/images") / \
                    (r["id"].split(":")[1] + ".png")
                im = cv2.imread(str(ev), cv2.IMREAD_GRAYSCALE)
            h, w = im.shape
            b = np.concatenate([im[:h, :max(1, w * 6 // 100)].ravel(),
                                im[:h, -max(1, w * 6 // 100):].ravel(),
                                im[:max(1, h * 6 // 100), :].ravel(),
                                im[-max(1, h * 6 // 100):, :].ravel()])
            border = float(b.mean())
        except Exception:
            border = float("nan")
        try:
            carea = (poly_metrics(r["gt"], r["cq"], r["w"], r["h"])["iou"],) \
                if r["cq"] is not None else (float("nan"),)
        except Exception:
            carea = (float("nan"),)
        rows.append((r["id"].split(":")[1][:8], r["type"],
                     round(r["cc"], 2),
                     round(ciou, 3) if ciou == ciou else None,
                     round(r["dc"], 3) if isinstance(r["dc"], float) else r["dc"],
                     round(diou, 3) if diou == diou else None,
                     round(cd, 3) if cd == cd else None,
                     round(border, 1) if border == border else None))
    print("id type cc cqIoU dc dqIoU agreeIoU borderLuma")
    for row in rows:
        print(" ".join(str(x) for x in row))
    # Marginals.
    lows = [r for r in rows if r[4] is not None and r[4] < 0.5]
    print(f"DQ conf<0.5: {len(lows)}/{len(rows)}")
    textlock = [r for r in rows
                if r[3] is not None and r[3] < 0.70 and r[2] is not None and r[2] >= 0.60]
    print(f"classic confident but GT-IoU<0.70 (text-lock suspects): {len(textlock)}")
    for r in textlock:
        print("  ", r)
    dark = [r for r in rows if r[7] is not None and r[7] < 60]
    print(f"dark-printer border (luma<60): {len(dark)}/{len(rows)}")
    return 0


def main() -> int:
    which = sys.argv[1] if len(sys.argv) > 1 else "prod"
    if which == "prod":
        return cmd_prod()
    if which == "diag":
        return cmd_diag()
    if which == "cand":
        return cmd_cand()
    print("usage: agn_eval.py [prod|diag|cand]", file=sys.stderr)
    return 2



# ---------------------------------------------------------------- candidates
import cv2 as _cv2
import numpy as _np

_PAPER_CACHE: dict = {}


def paper_mask_cached(png_path: str):
    m = _PAPER_CACHE.get(png_path)
    if m is not None:
        return m
    img = _cv2.imread(png_path, _cv2.IMREAD_GRAYSCALE)
    if img is None:
        _PAPER_CACHE[png_path] = (None, 0.0)
        return None, 0.0
    h, w = img.shape
    thr, _ = _cv2.threshold(img, 0, 255, _cv2.THRESH_BINARY + _cv2.THRESH_OTSU)
    _, bw = _cv2.threshold(img, thr, 255, _cv2.THRESH_BINARY)
    kclose = _cv2.getStructuringElement(_cv2.MORPH_RECT, (9, 9))
    kopen = _cv2.getStructuringElement(_cv2.MORPH_RECT, (5, 5))
    m = _cv2.morphologyEx(bw, _cv2.MORPH_CLOSE, kclose)
    m = _cv2.morphologyEx(m, _cv2.MORPH_OPEN, kopen)
    cnts, _ = _cv2.findContours(m, _cv2.RETR_EXTERNAL, _cv2.CHAIN_APPROX_SIMPLE)
    if not cnts:
        _PAPER_CACHE[png_path] = (None, 0.0)
        return None, 0.0
    c = max(cnts, key=_cv2.contourArea)
    frac = _cv2.contourArea(c) / (w * h)
    mask = _np.zeros((h, w), _np.uint8)
    _cv2.drawContours(mask, [c], -1, 1, _cv2.FILLED)
    _PAPER_CACHE[png_path] = (mask, frac)
    return mask, frac


def _png_of(r) -> str:
    setname = r["id"].split(":")[0]
    iid = r["id"].split(":")[1]
    return f"/tmp/entropia-ml/{setname}/images/{iid}.png"


def paper_ok(r, quad_den) -> bool:
    """Third-voter: paper mask valid (0.55<=frac<=0.97) and quad covers it.

    den-px ~= PNG-px (stride math); tolerance absorbed in the threshold.
    """
    try:
        mask, frac = paper_mask_cached(_png_of(r))
    except Exception:
        return False
    if mask is None or not (0.55 <= frac <= 0.97):
        return False
    try:
        h, w = mask.shape
        q = _np.zeros((h, w), _np.uint8)
        _cv2.fillPoly(q, [_np.array(quad_den, _np.int32)], 1)
        m = float(mask.sum())
        if m <= 0:
            return False
        return float((mask & q).sum() / m) >= 0.97
    except Exception:
        return False


def cand_c1_contain70(r, level):
    """C1: classic-inside-DQ containment (DQ>=0.70) -> DQ + level outset."""
    q0 = SE.prod_quad(r, level)
    if q0 is not None:
        return q0
    if r["cq"] is None or r["dq"] is None:
        return None
    if not isinstance(r["dc"], (int, float)) or r["dc"] < 0.70:
        return None
    cov, ratio = SE.containment(r)
    if not (cov >= 0.95 and ratio < 0.85):
        return None
    dx, dy = r["den_x"], r["den_y"]
    try:
        base = [[x, y] for x, y in r["dq"]]
        q, _ = SE.outset_norm_to_px(base, dx, dy, SE.PRESETS[level][1], r["dc"])
        return q
    except Exception:
        return None


def cand_c2_paperveto(r, level):
    """C2: production, but veto the apply when the paper voter fails it."""
    q0 = SE.prod_quad(r, level)
    if q0 is None:
        return None
    if paper_ok(r, q0):
        return q0
    return None


def cand_c3_rescue75(r, level):
    """C3: production gates with rescue threshold lowered to 0.75."""
    (agree, dq_min, hi, rescue_t), h = SE.PRESETS[level]
    rescue_t = 0.75 if rescue_t is not None else None
    cok = r["cq"] is not None and r["cc"] >= 0.60
    dx, dy = r["den_x"], r["den_y"]
    if cok and r["dq"] is not None:
        cd = r.get("_cd", float("nan"))
        if cd == cd and ((hi is not None and cd >= hi)
                         or (cd >= agree and r["dc"] >= dq_min)):
            q, _ = SE.outset_norm_to_px(r.get("_hull"), dx, dy, h, r["cc"])
            return q
        return None
    if (not cok) and rescue_t is not None and r["dq"] is not None \
            and r["dc"] >= rescue_t:
        return SE.rescue_for(r, rescue_t, 1.0)
    return None


def cand_c4_hiwide(r, level):
    """C4: HI path widened (agree>=0.85, DQ>=0.65) -> hull + level outset."""
    q0 = SE.prod_quad(r, level)
    if q0 is not None:
        return q0
    (agree, dq_min, hi, rescue_t), h = SE.PRESETS[level]
    if r["cq"] is None or r["dq"] is None:
        return None
    if not (r["cc"] >= 0.60 and isinstance(r["dc"], (int, float))):
        return None
    cd = r.get("_cd", float("nan"))
    if not (cd == cd and cd >= 0.85 and r["dc"] >= 0.65):
        return None
    dx, dy = r["den_x"], r["den_y"]
    # Hull in den frame (same outer hull as the SE agreement path).
    try:
        import preset_sweep as PS
        cq_n = [[x / dx, y / dy] for x, y in r["cq"]]
        dq_n = [[x / dx, y / dy] for x, y in r["dq"]]
        hull_n = PS.tight_hull_norm(cq_n, dq_n)
        if hull_n is None:
            return None
        base = [[x * dx, y * dy] for x, y in hull_n]
        q, _ = SE.outset_norm_to_px(base, dx, dy, h, r["cc"])
        return q
    except Exception:
        return None


def cmd_cand() -> int:
    recs = load_all3()
    precompute_cd(recs)
    sets = {s: [r for r in recs if r["id"].startswith(s + ":")] for s in SETS3}
    print("counts: " + ", ".join(f"{s}={len(sets[s])}" for s in SETS3))
    fns = {"PROD": SE.prod_quad, "C1-contain70": cand_c1_contain70,
           "C2-paperveto": cand_c2_paperveto, "C3-rescue75": cand_c3_rescue75,
           "C4-hiwide": cand_c4_hiwide}
    # Per-set per-level per-type tables.
    all_per: dict = {}
    for name, fn in fns.items():
        all_per[name] = {}
        for lv in (1, 2, 3, 4, 5):
            all_per[name][lv] = {}
            for s in SETS3:
                all_per[name][lv][s] = score_level(sets[s], fn, lv)
    for s in SETS3:
        print(f"===== {s} =====")
        for lv in (1, 2, 3, 4, 5):
            cells = []
            for name in fns:
                per = all_per[name][lv][s]
                a = sum(per[t]["app"] for t in TYPES)
                o = sum(per[t]["ok"] for t in TYPES)
                h3 = sum(per[t]["h3"] for t in TYPES)
                h1 = sum(per[t]["h1"] for t in TYPES)
                cells.append(f"{name} a{a}/ok{o}/h3={h3}/h1={h1}")
            print(f"  L{lv}: " + " | ".join(cells))
    print("===== harm rule per set (candidate vs PROD, same level, every type) =====")
    verdict: dict = {}
    for name in ("C1-contain70", "C2-paperveto", "C3-rescue75", "C4-hiwide"):
        ok_all = True
        bad = []
        for s in SETS3:
            for lv in (1, 2, 3, 4, 5):
                for t in TYPES:
                    p, c = all_per["PROD"][lv][s][t], all_per[name][lv][s][t]
                    if p["n"] == 0:
                        continue
                    if c["h3"] > p["h3"] or c["h1"] > p["h1"]:
                        ok_all = False
                        bad.append(f"{s}/L{lv}/{t}: prod h3={p['h3']}/h1={p['h1']} "
                                   f"vs {name} h3={c['h3']}/h1={c['h1']}")
        verdict[name] = ok_all
        print(f"{name}: {'PASS all levels+sets' if ok_all else 'FAIL'}")
        for b in bad[:12]:
            print(f"  {b}")
        if len(bad) > 12:
            print(f"  ... +{len(bad) - 12} more")
        # Spread gains (pooled + per set).
        g = []
        for s in SETS3:
            row = " ".join(
                f"L{lv}:{all_per['PROD'][lv][s]['spread']['app']}/"
                f"{all_per['PROD'][lv][s]['spread']['ok']}->"
                f"{all_per[name][lv][s]['spread']['app']}/"
                f"{all_per[name][lv][s]['spread']['ok']}"
                for lv in (1, 2, 3, 4, 5))
            g.append(f"{s} spread(a/ok) {row}")
        for row in g:
            print(f"  {row}")
    out = {"verdict": verdict}
    Path("/tmp/entropia-ml/agn1912_eval/cand_eval.json").write_text(
        json.dumps(out, indent=2) + "\n")
    return 0

if __name__ == "__main__":
    sys.exit(main())
