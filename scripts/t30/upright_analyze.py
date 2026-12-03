#!/usr/bin/env python3
"""T30-A3: upright labels, gate recalibration, always-apply baseline.

Reads eval_upright_*.json (same label rules as results.md / A2) +
grid_upright_*.json + runs_upright warps. Does NOT fire any gate on
held-out during calibration; held-out agn1919 is evaluated ONCE at the end
with frozen rules.

Label rules (unchanged):
  harm = dil_ink_ratio < 0.90 OR black_frac > 0.005 OR line-signal collapse
         (before nlines>=5 and after<5)
  benefit = (bow drop >= 3e-4 OR angvar drop >= 1e-3) AND before nlines>=5
            AND NOT harm
 harm_clean = metric harm minus visually-confirmed artifacts (audited on the
              upright contact sheet; A2's list is the starting hypothesis).

Frozen gates (from A/A2, unchanged thresholds):
  line gate: scripts/t30/auto_gate.py auto_metrics on the UPRIGHT warp,
             fire = nlines>=5 AND (angvar>=T_ANG OR |tilt|>=T_TILT).
             Sweep T_ANG on train for the report; acceptance uses the
             preregistered operating range.
  grid gate: res_h_mean>=0.018 AND sag_x>=0.03 (frozen A2 rule).
  always-apply: UVDoc on every upright crop (benefits / harms / no-change
             from labels; real-harm rate after visual audit).

Usage: python3 -I upright_analyze.py  (prints report tables)
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

import cv2

sys.path.insert(0, str(Path(__file__).resolve().parent))
from auto_gate import auto_metrics  # noqa: E402

T30 = Path("/tmp/entropia-ml/t30")
RUNS = T30 / "runs_upright"
TRAIN = ["agn1912", "agn1915", "agn1917", "agn1918", "capturas"]
HELD = "agn1919"

# A2 artifact ids (metric-harm but visually intact on UNROTATED inputs).
# Starting hypothesis only: the upright audit below re-decides each case.
A2_ARTIFACTS = {
    "Foto00090", "Foto00091", "Foto00117", "Foto00158", "Foto00172",
    "Foto00085", "Foto00132", "Foto00165",
    "DSC05208", "DSC05209", "DSC05212", "IMG_2697", "IMG_2701",
}


def labels(r):
    b, a = r["before"], r["after"]
    reasons = []
    if r["preservation"]["dil_ink_ratio"] is not None and \
            r["preservation"]["dil_ink_ratio"] < 0.90:
        reasons.append(f"inkloss {r['preservation']['dil_ink_ratio']}")
    if r["black_frac"] > 0.005:
        reasons.append(f"black {r['black_frac']:.3f}")
    if b["nlines"] >= 5 and a["nlines"] < 5:
        reasons.append(f"collapse {b['nlines']}->{a['nlines']}")
    harm = bool(reasons)
    ben = (b["nlines"] >= 5 and
           (b["bow"] - a["bow"] >= 3e-4 or b["angvar"] - a["angvar"] >= 1e-3)
           and not harm)
    return harm, ben, reasons


def load_eval():
    rows = []
    for f in sorted(T30.glob("eval_upright_*.json")):
        rows += json.load(open(f))
    return rows


def main() -> int:
    rows = load_eval()
    print(f"n={len(rows)}")
    for r in rows:
        h, b, rs = labels(r)
        r["_harm"], r["_ben"], r["_reasons"] = h, b, rs
        short = r["set"][:-5]
        r["_short"] = short
    # --- benefit / harm per set (metric labels) ---
    by_set: dict = {}
    for r in rows:
        by_set.setdefault(r["_short"], []).append(r)
    tot_b = tot_h = 0
    for s in sorted(by_set):
        rs = by_set[s]
        nb = sum(1 for r in rs if r["_ben"])
        nh = sum(1 for r in rs if r["_harm"])
        tot_b += nb
        tot_h += nh
        print(f"{s}: ben={nb} harm={nh} n={len(rs)}")
        for r in sorted([x for x in rs if x["_harm"]],
                        key=lambda x: x["id"]):
            print(f"  HARM {r['id']} {r['type']} {';'.join(r['_reasons'])}")
    print(f"TOTAL metric: ben={tot_b} harm={tot_h} "
          f"(unrotated run: ben=68 harm=23)")
    # --- line gate on upright warps (train sweep) ---
    for r in rows:
        p = RUNS / r["_short"] / f"{r['id']}_warp.png"
        bgr = cv2.imread(str(p), cv2.IMREAD_COLOR)
        m = auto_metrics(bgr)
        r["_m"] = m
    print("--- line gate sweep (train) ---")
    for t in (1e-4, 2e-4, 5e-4, 1e-3, 2e-3, 5e-3):
        f = [r for r in rows if r["_short"] in TRAIN
             and r["_m"]["nlines"] >= 5
             and (r["_m"]["angvar"] >= t or abs(r["_m"]["tilt"]) >= 0.1)]
        tp = sum(1 for r in f if r["_ben"])
        fp_h = sum(1 for r in f if r["_harm"])
        ben_tr = sum(1 for r in rows if r["_short"] in TRAIN and r["_ben"])
        prec = tp / len(f) if f else 0.0
        print(f"T_ANG={t:g}: fired={len(f)} P={prec:.2f} "
              f"R={tp / max(1, ben_tr):.2f} harm_fired={fp_h}")
    # --- grid gate (frozen A2 rule), train + held ONCE ---
    grids = {}
    for f in sorted(T30.glob("grid_upright_*.json")):
        for g in json.load(open(f)):
            grids[(f.stem.replace("grid_upright_", ""), g["id"])] = g
    print(f"grid rows: {len(grids)}")
    rule = lambda g: g["res_h_mean"] >= 0.018 and g["sag_x"] >= 0.03
    for tag, subset in (("train", [r for r in rows if r["_short"] in TRAIN]),
                        ("held-agn1919(FROZEN,ONCE)",
                         [r for r in rows if r["_short"] == HELD])):
        f = [r for r in subset
             if (r["_short"], r["id"]) in grids
             and rule(grids[(r["_short"], r["id"])])]
        tp = sum(1 for r in f if r["_ben"])
        ben = sum(1 for r in subset if r["_ben"])
        hh = sum(1 for r in f if r["_harm"])
        prec = tp / len(f) if f else 0.0
        print(f"grid {tag}: fired={len(f)} {[r['id'] for r in f]} "
              f"TP={tp} P={prec:.2f} R={tp / max(1, ben):.2f} harm={hh}")
    # --- always-apply baseline ---
    for tag, subset in (("train", [r for r in rows if r["_short"] in TRAIN]),
                        ("held-agn1919",
                         [r for r in rows if r["_short"] == HELD]),
                        ("all", rows)):
        nb = sum(1 for r in subset if r["_ben"])
        nh = sum(1 for r in subset if r["_harm"])
        nn = len(subset) - nb - nh
        print(f"always-apply {tag}: ben={nb} harm_metric={nh} "
              f"nochange={nn} n={len(subset)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
