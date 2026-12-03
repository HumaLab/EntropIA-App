#!/usr/bin/env python3
"""T30-A3 contact sheets on upright pairs (research only).

Reads eval_upright_*.json; montages before|after from
t30/runs_upright/<short>/ (<id>_warp.png = upright crop,
<id>_dewarped.png). Each cell <=1600px. Writes:
  contact_upright_harm.jpg     all metric-harm cases + reasons
  contact_upright_benefit.jpg  stratified sample of 20 benefit cases
  heldout_upright_line.jpg     held-out pairs fired by the FROZEN line gate
  heldout_upright_grid.jpg     held-out pairs fired by the FROZEN grid rule

Frozen line gate (chosen on TRAIN only, before any held look): fire =
nlines>=5 AND (angvar>=2e-4 OR |tilt|>=0.1), metrics from
scripts/t30/auto_gate.py on the upright warp. This script evaluates it on
held-out agn1919 exactly ONCE (printed below, never re-run with other
thresholds on held).
Frozen grid rule (A2): res_h_mean>=0.018 AND sag_x>=0.03 (already evaluated
once in upright_analyze.py; reprinted here for the sheet only).
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
from auto_gate import auto_metrics  # noqa: E402

T30 = Path("/tmp/entropia-ml/t30")
RUNS = T30 / "runs_upright"
HELD = "agn1919"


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


def cell(wp, dp, tag, maxw=760):
    b = cv2.imread(str(wp), cv2.IMREAD_COLOR)
    a = cv2.imread(str(dp), cv2.IMREAD_COLOR)
    if b is None or a is None:
        return None
    h = max(b.shape[0], a.shape[0])
    s = min(1.0, 420 / h)
    b = cv2.resize(b, (max(1, int(b.shape[1] * s)), max(1, int(b.shape[0] * s))))
    a = cv2.resize(a, (max(1, int(a.shape[1] * s)), max(1, int(a.shape[0] * s))))
    h = max(b.shape[0], a.shape[0])
    pad = lambda im: cv2.copyMakeBorder(im, 0, h - im.shape[0], 0, 0,
                                        cv2.BORDER_CONSTANT, value=(255, 255, 255))
    pair = np.hstack([pad(b), np.full((h, 6, 3), 200, np.uint8), pad(a)])
    if pair.shape[1] > maxw:
        s = maxw / pair.shape[1]
        pair = cv2.resize(pair, (maxw, int(pair.shape[0] * s)))
    bar = np.full((26, pair.shape[1], 3), 30, np.uint8)
    cv2.putText(bar, tag[:110], (6, 18), cv2.FONT_HERSHEY_SIMPLEX, 0.55,
                (255, 255, 255), 1, cv2.LINE_AA)
    return np.vstack([bar, pair])


def montage(cells, cols, path):
    W = max(c.shape[1] for c in cells)
    cells = [np.hstack([c, np.full((c.shape[0], W - c.shape[1], 3), 255, np.uint8)])
             if c.shape[1] < W else c for c in cells]
    rows = [cells[i:i + cols] for i in range(0, len(cells), cols)]
    if len(rows[-1]) < cols:
        h0 = max(c.shape[0] for c in rows[-1])
        w0 = rows[-1][0].shape[1]
        rows[-1] += [np.full((h0, w0, 3), 255, np.uint8)] * (cols - len(rows[-1]))
    out = []
    for r in rows:
        w = max(c.shape[1] for c in r)
        r = [np.hstack([c, np.full((c.shape[0], w - c.shape[1], 3), 255, np.uint8)])
             for c in r]
        h = max(c.shape[0] for c in r)
        r = [np.vstack([c, np.full((h - c.shape[0], c.shape[1], 3), 255, np.uint8)])
             for c in r]
        out.append(np.hstack(r))
    m = np.vstack(out)
    cv2.imwrite(str(path), m, [cv2.IMWRITE_JPEG_QUALITY, 82])
    print(f"{path.name}: {len(cells)} cells {m.shape[1]}x{m.shape[0]}")


def main() -> int:
    rows = []
    for f in sorted(T30.glob("eval_upright_*.json")):
        rows += json.load(open(f))
    H, B = [], []
    for r in rows:
        h, b, rs = labels(r)
        r["_h"], r["_b"], r["_rs"] = h, b, rs
        if h:
            H.append(r)
        if b:
            B.append(r)
    print(f"harm={len(H)} benefit={len(B)}")
    hc = []
    for r in sorted(H, key=lambda t: (t["set"], t["id"])):
        short = r["set"][:-5]
        d = RUNS / short
        tag = f"{short}/{r['id']} {r['type']} {';'.join(r['_rs'])}"
        c = cell(d / f"{r['id']}_warp.png", d / f"{r['id']}_dewarped.png", tag)
        if c is not None:
            hc.append(c)
        print("HARM", tag)
    montage(hc, 2, T30 / "contact_upright_harm.jpg")
    import random
    random.seed(7)
    by_set: dict = {}
    for r in B:
        by_set.setdefault(r["set"], []).append(r)
    sample = []
    while len(sample) < 20 and any(by_set.values()):
        for s in sorted(by_set):
            if by_set[s] and len(sample) < 20:
                sample.append(by_set[s].pop(0))
    bc = []
    for r in sorted(sample, key=lambda r: (r["set"], r["id"])):
        short = r["set"][:-5]
        d = RUNS / short
        db = r["before"]["bow"] - r["after"]["bow"]
        da = r["before"]["angvar"] - r["after"]["angvar"]
        tag = (f"{short}/{r['id']} {r['type']} "
               f"d_bow={db:.4f} d_ang={da:.4f} nl={r['before']['nlines']}")
        c = cell(d / f"{r['id']}_warp.png", d / f"{r['id']}_dewarped.png", tag)
        if c is not None:
            bc.append(c)
    montage(bc, 2, T30 / "contact_upright_benefit.jpg")
    # --- FROZEN line gate on held-out, evaluated ONCE ---
    held = [r for r in rows if r["set"] == "agn1919_eval"]
    grids = {}
    for g in json.load(open(T30 / "grid_upright_agn1919.json")):
        grids[g["id"]] = g
    lf, gf = [], []
    for r in sorted(held, key=lambda x: x["id"]):
        bgr = cv2.imread(str(RUNS / HELD / f"{r['id']}_warp.png"),
                         cv2.IMREAD_COLOR)
        m = auto_metrics(bgr)
        line_fire = (m["nlines"] >= 5 and
                     (m["angvar"] >= 2e-4 or abs(m["tilt"]) >= 0.1))
        g = grids[r["id"]]
        grid_fire = g["res_h_mean"] >= 0.018 and g["sag_x"] >= 0.03
        r["_ben_held"] = r["_b"]
        r["_harm_held"] = r["_h"]
        if line_fire:
            lf.append(r)
        if grid_fire:
            gf.append(r)
        print(f"HELD {r['id']} ben={r['_b']} harm={r['_h']} "
              f"line={int(line_fire)} grid={int(grid_fire)}")
    tp_l = sum(1 for r in lf if r["_b"])
    h_l = sum(1 for r in lf if r["_h"])
    print(f"FROZEN-LINE held: fired={len(lf)} "
          f"{[r['id'] for r in lf]} TP={tp_l} "
          f"P={tp_l / max(1, len(lf)):.2f} harm={h_l}")
    tp_g = sum(1 for r in gf if r["_b"])
    h_g = sum(1 for r in gf if r["_h"])
    print(f"FROZEN-GRID held: fired={len(gf)} "
          f"{[r['id'] for r in gf]} TP={tp_g} "
          f"P={tp_g / max(1, len(gf)):.2f} harm={h_g}")
    for name, fired in (("heldout_upright_line.jpg", lf),
                        ("heldout_upright_grid.jpg", gf)):
        cells = []
        for r in fired:
            d = RUNS / HELD
            tag = (f"{r['id']} ben={r['_b']} harm={r['_h']} "
                   f"{';'.join(r['_rs'])}")
            c = cell(d / f"{r['id']}_warp.png",
                     d / f"{r['id']}_dewarped.png", tag)
            if c is not None:
                cells.append(c)
        if cells:
            montage(cells, 2, T30 / name)
        else:
            print(f"{name}: no firings, no sheet")
    return 0


if __name__ == "__main__":
    sys.exit(main())
