#!/usr/bin/env python3
"""Compare AutoCorrect harness outputs before/after a change.

Usage: compare_autocorrect.py <baseline_dir> <current_dir>
Each dir holds per-set subdirs (real_eval, hist_real, p33_eval, eval)
with the classic/*.json files from EvalHarnessTest.

Compares, per image: quad corners (normalized px tolerance), rotation,
skew (<=0.25 deg), trims, confidence/reasons, plus the gated prod
fields when present. Prints per-image diffs and a summary. Exit 0 when
zero rotation/quad decision changes and every skew diff <= 0.25 deg;
exit 1 otherwise.
"""
import json
import math
import os
import sys

SETS = ["real_eval", "hist_real", "p33_eval", "eval"]
SKEW_TOL = 0.25


def load(d):
    out = {}
    for s in SETS:
        sd = os.path.join(d, s)
        if not os.path.isdir(sd):
            continue
        for f in sorted(os.listdir(sd)):
            if f.endswith(".json"):
                with open(os.path.join(sd, f)) as fh:
                    out[f"{s}/{f}"] = json.load(fh)
    return out


def quad_diff(a, b):
    if (a is None) != (b is None):
        return "quad-presence"
    if a is None:
        return None
    if len(a) != 4 or len(b) != 4:
        return "quad-shape"
    worst = 0.0
    for pa, pb in zip(a, b):
        worst = max(worst, abs(pa[0] - pb[0]), abs(pa[1] - pb[1]))
    return None if worst == 0.0 else f"quad-pts worst={worst:.3f}px"


def trim_diff(a, b):
    keys = ("left", "top", "right", "bottom")
    worst = max(abs(a[k] - b[k]) for k in keys)
    return None if worst == 0.0 else f"trim worst={worst:.4f}"


def main():
    base_dir, cur_dir = sys.argv[1], sys.argv[2]
    base, cur = load(base_dir), load(cur_dir)
    only_base = sorted(set(base) - set(cur))
    only_cur = sorted(set(cur) - set(base))
    n = rot_change = quad_change = 0
    skew_bad = []
    trim_diffs = 0
    prod_diffs = 0
    for key in sorted(set(base) & set(cur)):
        n += 1
        b, c = base[key], cur[key]
        notes = []
        qd = quad_diff(b.get("quad"), c.get("quad"))
        if qd:
            notes.append(qd)
            quad_change += 1
        if b.get("rotation") != c.get("rotation"):
            notes.append(f"rotation {b.get('rotation')}->{c.get('rotation')}")
            rot_change += 1
        sd = abs(b.get("straighten", 0.0) - c.get("straighten", 0.0))
        if sd > SKEW_TOL:
            notes.append(f"skew diff={sd:.3f}")
            skew_bad.append((key, sd))
        elif sd > 0:
            notes.append(f"skew tiny={sd:.4f}")
        for field in ("trim", "skin_trim", "applied_trim"):
            td = trim_diff(b.get(field, {}), c.get(field, {}))
            if td:
                notes.append(f"{field} {td}")
                trim_diffs += 1
        for field in ("confidence", "orientation_confidence",
                      "orientation_reason", "oracle_rotation"):
            if b.get(field) != c.get(field):
                notes.append(f"{field} {b.get(field)!r}->{c.get(field)!r}")
        for field in ("prod_rotation", "prod_orientation_source",
                      "prod_both_rotation",
                      "prod_both_orientation_source",
                      "prod_corner_source", "prod_both_corner_source"):
            if field in b or field in c:
                if b.get(field) != c.get(field):
                    notes.append(f"{field} {b.get(field)!r}->{c.get(field)!r}")
                    prod_diffs += 1
        for field in ("prod_orientation_probability",
                      "prod_neural_probability",
                      "prod_both_neural_probability",
                      "prod_corner_agreement_iou",
                      "prod_both_corner_agreement_iou"):
            if field in b or field in c:
                bv, cv = b.get(field), c.get(field)
                if bv is None or cv is None:
                    if bv != cv:
                        notes.append(f"{field} {bv!r}->{cv!r}")
                        prod_diffs += 1
                elif abs(bv - cv) > 1e-9:
                    notes.append(f"{field} {bv!r}->{cv!r}")
                    prod_diffs += 1
        if notes:
            print(f"DIFF {key}: " + "; ".join(notes))
    print(f"compared={n} only_base={len(only_base)} only_cur={len(only_cur)}")
    if only_base:
        print("only in baseline: " + ", ".join(only_base[:10]))
    if only_cur:
        print("only in current: " + ", ".join(only_cur[:10]))
    print(f"quad-decision-changes={quad_change} rotation-changes={rot_change} "
          f"skew>{SKEW_TOL}={len(skew_bad)} trim-diffs={trim_diffs} "
          f"prod-diffs={prod_diffs}")
    ok = (rot_change == 0 and quad_change == 0 and not skew_bad
          and not only_base and not only_cur)
    print("EQUIVALENCE: " + ("PASS" if ok else "FAIL"))
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
