#!/usr/bin/env python3
"""T30-A2 contact sheets: harm pairs + benefit sample (research only).

Reads t30/eval_*.json labels (same rule as results.md) and montages
before|after pairs from t30/runs/<set>/ (<id>_warp.png, <id>_dewarped.png;
set dir = eval set name minus '_eval'). Each cell <=1600px. Writes:
  t30/contact_harm.jpg      all harm cases, annotated with harm reason
  t30/contact_benefit.jpg   stratified sample of 20 benefit cases with deltas
Printed table doubles as the label-check record (looks-right? y/n + why).
"""
from __future__ import annotations

import json
import sys
from glob import glob
from pathlib import Path

import cv2
import numpy as np

T30 = Path("/tmp/entropia-ml/t30")
RUNS = T30 / "runs"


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
    cv2.putText(bar, tag, (6, 18), cv2.FONT_HERSHEY_SIMPLEX, 0.55,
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
    for f in sorted(glob(str(T30 / "eval_*.json"))):
        rows += json.load(open(f))
    H, B = [], []
    for r in rows:
        h, b, rs = labels(r)
        if h:
            H.append((r, rs))
        if b:
            B.append(r)
    print(f"harm={len(H)} benefit={len(B)}")
    hc = []
    for r, rs in sorted(H, key=lambda t: (t[0]["set"], t[0]["id"])):
        d = RUNS / r["set"][:-5]
        tag = f"{r['set'][:-5]}/{r['id']} {r['type']} {';'.join(rs)}"
        c = cell(d / f"{r['id']}_warp.png", d / f"{r['id']}_dewarped.png", tag)
        if c is not None:
            hc.append(c)
        print("HARM", tag, "looks-right? (see jpg)")
    montage(hc, 2, T30 / "contact_harm.jpg")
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
        d = RUNS / r["set"][:-5]
        db = r["before"]["bow"] - r["after"]["bow"]
        da = r["before"]["angvar"] - r["after"]["angvar"]
        tag = (f"{r['set'][:-5]}/{r['id']} {r['type']} "
               f"d_bow={db:.4f} d_ang={da:.4f} nl={r['before']['nlines']}")
        c = cell(d / f"{r['id']}_warp.png", d / f"{r['id']}_dewarped.png", tag)
        if c is not None:
            bc.append(c)
    montage(bc, 2, T30 / "contact_benefit.jpg")
    return 0


if __name__ == "__main__":
    sys.exit(main())
