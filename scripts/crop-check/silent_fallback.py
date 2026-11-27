#!/usr/bin/env python3
"""Silent-model fallback sweep: decide with classic alone when DQ is silent.

Hypothesis: on real archival photos DocQuadNet often has no opinion
(DQ conf ~0.00-0.11) while the classic detector finds a decent quad
(conf 0.61-0.80), and the agreement policy abstains. Treat "model
silent" (DQ conf < S) differently from "model disagrees": when DQ is
silent, apply the classic quad alone under a stricter classic gate
(classic conf >= C) plus the level's hull outset, gated by acceptQuad.
When DQ is confident (conf >= S) and disagrees, keep abstaining.

Params: S in {0.05, 0.10, 0.15, 0.20}, C in {0.60, 0.65, 0.70, 0.75,
0.80}, on top of each preset L1..L5 (gates + hull outset from the
slider-outset report). Geometry: validated Python mirror of the Kotlin
tight hull + Kotlin-grid IoU + acceptQuad mirror (imports read-only
from scratch_tight / ml-bench; no writes there).

Scoring mirrors field50_bench: per type correct@0.90, correct@0.85,
harm>3%, harm>1%, applied, mean excess; rule: no type's harm worse
than the current (mirror) preset for L1-L3, honest cost for L4/L5.

Usage: /tmp/entropia-ml/venv/bin/python -I scripts/crop-check/silent_fallback.py
Writes stdout tables; the caller pastes them into silent_fallback.md.
Also writes /tmp/entropia-ml/crop-check/silent_L3_new.json (newly applied
ids at the recommended L3 point, for the contact sheet step).
"""
from __future__ import annotations

import json
import statistics
import sys
from pathlib import Path

sys.path.insert(0, "/tmp/entropia-ml/scratch_tight")
sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/ml-bench")
from preset_sweep import load_all, precompute_cd, TYPES, accept_quad  # noqa: E402
from corner_policy import rescue_outset_px  # noqa: E402
from score import poly_metrics  # noqa: E402

# Preset gates: (agree, dqMin, hi, rescueT); hull outset per level.
PRESETS = {
    1: (0.80, 0.5, None, None),
    2: (0.80, 0.5, 0.93, 0.80),
    3: (0.80, 0.5, 0.90, 0.80),
    4: (0.80, 0.5, 0.88, 0.80),
    5: (0.80, 0.5, 0.88, 0.75),
}
HULL_H = {1: 2.4, 2: 2.4, 3: 2.4, 4: 1.5, 5: 0.5}
SS = (0.05, 0.10, 0.15, 0.20)
CS = (0.60, 0.65, 0.70, 0.75, 0.80)
OUT_DIR = Path("/tmp/entropia-ml/crop-check")
# The 2 known near-axis spreads (results_v2 D6 step 3): Kotlin takes the
# spec-allowed bbox (which fails the outset gate -> production abstains)
# while the mirror finds a tight fit. Hybrid scores them as production
# does (abstain), never as mirror fills.
KNOWN_2 = {"field50_eval:foto_00015-e65d19d3",
           "field50_eval:foto_00020-013646ac"}


def outset_px(q, w, h, k):
    """Outward outset through the same helper production uses."""
    if q is None:
        return None
    if k == 0:
        return q
    try:
        return rescue_outset_px(q, w, h, k)
    except Exception:
        return None


def precompute_silent(recs):
    """Classic-alone+outset and hull+outset per hull outset, accept-gated.

    Frame (D6 step 4 lesson): the px quads live in den units
    ((det-1)*stride); outset + acceptQuad run in that frame, exactly
    like sweep_fine.score_h — a metadata-frame revision validated at
    0.91 vs 0.9998 and was discarded. Scoring stays in the metadata
    frame like the scorer."""
    for r in recs:
        w, h = r["w"], r["h"]
        dx, dy = r["den_x"], r["den_y"]
        r["_cout"] = {}
        for k in sorted(set(HULL_H.values())):
            q = outset_px(r["cq"], dx, dy, k)
            if q is None:
                r["_cout"][k] = None
                continue
            try:
                qn = [[x / dx, y / dy] for x, y in q]
                r["_cout"][k] = q if accept_quad(qn, r["cc"]) else None
            except Exception:
                r["_cout"][k] = None
        # Hull+outset per k (baseline needs the level outset, not k=1).
        r["_hull_out"] = {}
        for k in sorted(set(HULL_H.values())):
            base = r.get("_hull")
            q = outset_px(base, dx, dy, k)
            if q is None or base is None:
                r["_hull_out"][k] = None
                continue
            try:
                qn = [[x / dx, y / dy] for x, y in q]
                r["_hull_out"][k] = q if accept_quad(qn, r["cc"]) else None
            except Exception:
                r["_hull_out"][k] = None


def baseline_quad(r, agree, dq_min, hi, rescue_t, h):
    """Mirror preset decision with hull outset h (px quad or None)."""
    cok = r["cq"] is not None and r["cc"] >= 0.60
    if cok and r["dq"] is not None:
        cd = r.get("_cd", float("nan"))
        if cd == cd and ((hi is not None and cd >= hi)
                         or (cd >= agree and r["dc"] >= dq_min)):
            return r["_hull_out"][h]
        return None
    if ((not cok) and rescue_t is not None and r["dq"] is not None
            and r["dc"] >= rescue_t):
        return r.get("_rescue")
    return None


def silent_quad(r, agree, dq_min, hi, rescue_t, h, s, c):
    """Baseline; if it abstains and DQ is silent, classic alone + outset.

    Returns (quad|None, tag) with tag in {base, silent, abstain}.
    Never fires when DQ is confident (dc >= s), even on disagreement.
    """
    q0 = baseline_quad(r, agree, dq_min, hi, rescue_t, h)
    if q0 is not None:
        return q0, "base"
    if r["cq"] is not None and r["cc"] >= c and r["dc"] < s:
        q = r["_cout"][h]
        if q is not None:
            return q, "silent"
    return None, "abstain"


def validate(recs):
    """Mirror baseline vs recorded Kotlin PROD decisions at L3 defaults."""
    agree = total = 0
    ious = []
    mism = []
    a, d, hi, rt = PRESETS[3]
    h = HULL_H[3]
    for r in recs:
        q = baseline_quad(r, a, d, hi, rt, h)
        ok = (q is not None) == (r["pq"] is not None)
        total += 1
        agree += 1 if ok else 0
        if not ok:
            mism.append((r["id"], r["ps"]))
            continue
        if r["pq"] is None:
            continue
        try:
            ious.append(poly_metrics(q, r["pq"], r["w"], r["h"])["iou"])
        except Exception:
            pass
    mean = statistics.mean(ious) if ious else 0.0
    print(f"mirror validation (L3 baseline, h={h}): decided-agree "
          f"{agree}/{total} = {agree / total:.4f}; "
          f"mean IoU(mirror,recorded)={mean:.4f} (n={len(ious)})")
    for m in mism[:12]:
        print("  mismatch:", m)
    # The 2 known near-axis spreads (results_v2 D6 step 3: Kotlin takes
    # the spec-allowed bbox, the mirror finds a tight fit) are excluded
    # from the gate; everything else must agree.
    unexplained = [m for m in mism if m[0] not in KNOWN_2]
    return agree, total, mean, unexplained


def score(recs, agree, dq_min, hi, rescue_t, h, s=None, c=None,
          hybrid=True):
    """Score a preset, optionally with the silent fallback (S=s, C=c).

    hybrid=True: wherever the mirror baseline applies AND production
    applies, the RECORDED quad scores (exact production behavior); the
    mirror quad fills only genuinely new applications (silent-new crops
    and no other case: the KNOWN_2 spreads always score recorded). With
    hybrid the silent-vs-baseline delta is apples-to-apples AND the
    rule reads against production, not against the mirror."""
    per = {t: {"n": 0, "applied": 0, "ok90": 0, "ok85": 0, "h1": 0,
               "h3": 0, "ious": [], "losses": [], "excess": [],
               "new": []} for t in TYPES}
    for r in recs:
        t = r["type"]
        st = per[t]
        st["n"] += 1
        if s is None:
            q, tag = baseline_quad(r, agree, dq_min, hi, rescue_t, h), "base"
        else:
            q, tag = silent_quad(r, agree, dq_min, hi, rescue_t, h, s, c)
        if q is None:
            st["losses"].append(0.0)
            continue
        if hybrid:
            if r["pq"] is not None:
                q = r["pq"]  # both apply: production geometry scores
            elif r["id"] in KNOWN_2:
                # Mirror applies where production abstains, on a
                # spec-divergent shape: scores recorded (abstain).
                assert tag == "base", r["id"]
                st["losses"].append(0.0)
                continue
            # Mirror fill: genuinely new vs production at these gates
            # (baseline HI/rescue widening, or tag == "silent").
        if tag == "silent":
            st["new"].append(r["id"])
        try:
            m = poly_metrics(r["gt"], q, r["w"], r["h"])
        except Exception:
            st["losses"].append(0.0)
            continue
        st["applied"] += 1
        st["ious"].append(m["iou"])
        st["losses"].append(m["content_loss"])
        st["excess"].append(m["excess_bg"])
        if m["iou"] >= 0.90:
            st["ok90"] += 1
        if m["iou"] >= 0.85:
            st["ok85"] += 1
        if m["content_loss"] > 0.01:
            st["h1"] += 1
        if m["content_loss"] > 0.03:
            st["h3"] += 1
    return per


def summarize(per):
    macro = statistics.mean(s["ok90"] / s["n"] for s in per.values()
                            if s["n"])
    tot = {k: sum(s[k] for s in per.values())
           for k in ("ok90", "ok85", "h3", "h1", "applied")}
    n = sum(s["n"] for s in per.values())
    xs = [e for s in per.values() for e in s["excess"]]
    tot["n"] = n
    tot["macro"] = macro
    tot["xs"] = round(statistics.mean(xs), 3) if xs else 0.0
    return tot


def main():
    recs = load_all()
    print("images:", len(recs))
    precompute_cd(recs)
    precompute_silent(recs)
    a, total, gmean, unexplained = validate(recs)
    assert not unexplained, f"unexplained mirror mismatches: {unexplained}"

    base = {}
    for lv in sorted(PRESETS):
        ag, dq, hi, rt = PRESETS[lv]
        h = HULL_H[lv]
        per = score(recs, ag, dq, hi, rt, h)
        base[lv] = per
        t = summarize(per)
        print(f"BASE L{lv} (h={h}): macro={t['macro']:.3f} "
              f"ok90={t['ok90']} ok85={t['ok85']} h3={t['h3']} h1={t['h1']} "
              f"app={t['applied']}/383 xs={t['xs']}")
        for ty in TYPES:
            s = per[ty]
            print(f"    {ty:9s} n={s['n']:3d} app={s['applied']:3d} "
                  f"ok90={s['ok90']:3d} ok85={s['ok85']:3d} "
                  f"h3={s['h3']:2d} h1={s['h1']:2d}")

    print("SWEEP S x C per level (deltas vs mirror baseline):")
    results = {}
    for lv in sorted(PRESETS):
        ag, dq, hi, rt = PRESETS[lv]
        h = HULL_H[lv]
        b = summarize(base[lv])
        print(f"--- L{lv} baseline: macro={b['macro']:.3f} ok90={b['ok90']} "
              f"ok85={b['ok85']} h3={b['h3']} h1={b['h1']} app={b['applied']} ---")
        print("| S | C | macro | ok90(+d) | ok85(+d) | h3(+d) | h1(+d) | "
              "app(+d) | xs | new | rule |")
        print("|---|---|---|---|---|---|---|---|---|---|---|---|")
        for s in SS:
            for c in CS:
                per = score(recs, ag, dq, hi, rt, h, s, c)
                t = summarize(per)
                new = sum(len(x["new"]) for x in per.values())
                bad = [ty for ty in TYPES
                       if per[ty]["h3"] > base[lv][ty]["h3"]
                       or per[ty]["h1"] > base[lv][ty]["h1"]]
                rule = "PASS" if not bad else "FAIL:" + ",".join(bad)
                results[(lv, s, c)] = (t, new, rule, per)
                print(f"| {s:.2f} | {c:.2f} | {t['macro']:.3f} | "
                      f"{t['ok90']}(+{t['ok90'] - b['ok90']}) | "
                      f"{t['ok85']}(+{t['ok85'] - b['ok85']}) | "
                      f"{t['h3']}(+{t['h3'] - b['h3']}) | "
                      f"{t['h1']}(+{t['h1'] - b['h1']}) | "
                      f"{t['applied']}(+{t['applied'] - b['applied']}) | "
                      f"{t['xs']} | {new} | {rule} |")
    # Best PASS point per level by (macro, ok90, lower C(NOT tighter) first).
    print("BEST-PASS per level (max macro, then max ok90):")
    for lv in sorted(PRESETS):
        cand = [(t, s, c, new) for (l, s, c), (t, new, rule, _)
                in results.items() if l == lv and rule == "PASS"]
        if not cand:
            print(f"  L{lv}: NO PASS POINT — hypothesis fails at this level")
            continue
        cand.sort(key=lambda x: (-x[0]["macro"], -x[0]["ok90"]))
        t, s, c, new = cand[0]
        print(f"  L{lv}: S={s:.2f} C={c:.2f} macro={t['macro']:.3f} "
              f"ok90={t['ok90']} ok85={t['ok85']} h3={t['h3']} h1={t['h1']} "
              f"app={t['applied']} new={new}")
    # Persist newly-applied ids at each level's best-PASS L3 point and the
    # full new-id map for the gallery step.
    newmap = {}
    for (lv, s, c), (t, new, rule, per) in results.items():
        if rule == "PASS":
            newmap[f"L{lv}_S{s:.2f}_C{c:.2f}"] = {
                ty: per[ty]["new"] for ty in TYPES}
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    (OUT_DIR / "silent_new.json").write_text(json.dumps(newmap, indent=1))
    print(f"wrote {OUT_DIR / 'silent_new.json'} "
          f"({len(newmap)} passing combos)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
