#!/usr/bin/env python3
"""T30-A4: comparative edge metric (research only, no app code).

Absolute warp-vs-flat loss measures failed calibration (tone/shift noise;
best acc ~0.51, see results_margin.md). This metric compares two UVDoc
outputs (V0 flat vs variant flat, same tone family) per edge band:

  rec_s = ink in variant band missing in V0 band (recovery direction)
  reg_s = ink in V0 band missing in variant band (regression direction)

own-Otsu each + dilation tolerance. Machinery validated on SYNTHETIC
edge-eating (3% strip removed+resized, known side) + identical pairs.

Outputs /tmp/entropia-ml/t30/margin_cmp.json + tables.
Usage: python3 -I margin_cmp.py
"""
from __future__ import annotations

import json
import random
import sys
import time
from pathlib import Path

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
from upright_run import load_items  # noqa: E402

T30 = Path("/tmp/entropia-ml/t30")
RUNS = T30 / "runs_upright"
WORK = T30 / "runs_margin" / "_work"
LABELS = json.load(open(T30 / "pair_labels.json"))
VARIANTS = ["v1_m03", "v1_m06", "v1_m10",
            "v2_rep06", "v2_rep10", "v2_gray06", "v2_gray10"]
BAND = 0.08


def bands(h, w):
    b = max(int(round(BAND * w)), 1)
    c = max(int(round(BAND * h)), 1)
    return {"L": (slice(None), slice(0, b)), "R": (slice(None), slice(w - b, w)),
            "T": (slice(0, c), slice(None)), "B": (slice(h - c, h), slice(None))}


def ink_each(bgr):
    g = cv2.cvtColor(bgr, cv2.COLOR_BGR2GRAY)
    thr, _ = cv2.threshold(g, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    m = (g < thr)
    m = m & ~((bgr < 25).all(-1))  # black wedges are not content
    return m


def cmp_pair(mut_bgr, ref_bgr):
    """rec/reg per side + max. Both same size expected."""
    h, w = ref_bgr.shape[:2]
    if mut_bgr.shape[:2] != (h, w):
        mut_bgr = cv2.resize(mut_bgr, (w, h), interpolation=cv2.INTER_AREA)
    # work at <=800px: morphology with big kernels is too slow at full res
    s = min(1.0, 800 / max(h, w))
    if s < 1.0:
        nw, nh = int(round(w * s)), int(round(h * s))
        mut_bgr = cv2.resize(mut_bgr, (nw, nh), interpolation=cv2.INTER_AREA)
        ref_bgr = cv2.resize(ref_bgr, (nw, nh), interpolation=cv2.INTER_AREA)
        h, w = nh, nw
    im, ir = ink_each(mut_bgr), ink_each(ref_bgr)
    r = max(2, int(round(0.015 * max(h, w))))
    k = np.ones((2 * r + 1, 2 * r + 1), np.uint8)
    dm = cv2.dilate(im.astype("uint8"), k) > 0
    dr = cv2.dilate(ir.astype("uint8"), k) > 0
    rec, reg = {}, {}
    for s, sl in bands(h, w).items():
        area = float(im[sl].size)
        rec[s] = float((im[sl] & ~dr[sl]).sum()) / area
        reg[s] = float((ir[sl] & ~dm[sl]).sum()) / area
    return rec, reg


def synth_eat(img_bgr, side, frac=0.03):
    h, w = img_bgr.shape[:2]
    if side == "L":
        c = img_bgr[:, int(w * frac):]
    elif side == "R":
        c = img_bgr[:, :int(w * (1 - frac))]
    elif side == "T":
        c = img_bgr[int(h * frac):, :]
    else:
        c = img_bgr[:int(h * (1 - frac)), :]
    return cv2.resize(c, (w, h), interpolation=cv2.INTER_AREA)


def main() -> int:
    items = load_items(["agn1912_eval", "agn1915_eval", "agn1917_eval",
                        "agn1918_eval", "capturas_eval", "agn1919_eval"])
    recs = {}
    for it in items:
        short = it["set"][:-5]
        recs[f"{short}/{it['id']}"] = short
    # --- synthetic validation: 48 photos x (identical + 4 sides eaten) ---
    rng = random.Random(20261203)
    pids = rng.sample(sorted(recs), 48)
    det_ok = det_n = 0
    ident_max = 0.0
    side_ok = 0
    for pid in pids:
        short = recs[pid]
        stem = pid.split("/", 1)[1]
        ref = cv2.imread(str(RUNS / short / f"{stem}_dewarped.png"))
        r0, g0 = cmp_pair(ref, ref)
        ident_max = max(ident_max, max(r0.values()), max(g0.values()))
        det_n += 1
        for side in ("L", "R", "T", "B"):
            mut = synth_eat(ref, side)
            r, g = cmp_pair(mut, ref)
            # detection: argmax reg side == eaten side
            if max(g, key=g.get) == side:
                side_ok += 1
            det_n += 1
    print(f"synth: identical-pair max rec/reg = {ident_max:.4f}")
    print(f"synth: eaten-side attribution {side_ok}/{det_n - 48} "
          f"= {side_ok / (det_n - 48):.3f}")
    # threshold from identical noise: T0 above ident_max
    T0 = round(max(0.004, ident_max * 1.5 + 0.001), 4)
    # detection rate: eaten pairs with reg on eaten side > T0
    det = tot = 0
    for pid in pids:
        short = recs[pid]
        stem = pid.split("/", 1)[1]
        ref = cv2.imread(str(RUNS / short / f"{stem}_dewarped.png"))
        for side in ("L", "R", "T", "B"):
            mut = synth_eat(ref, side)
            _, g = cmp_pair(mut, ref)
            tot += 1
            if g[side] > T0 and max(g, key=g.get) == side:
                det += 1
    print(f"synth: T0={T0} detection {det}/{tot} = {det / tot:.3f} "
          f"{'PASS>=0.85' if det / tot >= 0.85 else 'FAIL<0.85'}")
    # --- apply to variants ---
    loss_ids = [p for p in recs if LABELS.get(p, {}).get("flat_loss")]
    better_ids = [p for p in recs
                  if LABELS.get(p, {}).get("verdict") == "flat_better"]
    print(f"n_loss={len(loss_ids)} n_better={len(better_ids)} n_all={len(recs)}")
    summary = {"T0": T0,
               "synthetic": {"ident_max": round(ident_max, 4),
                             "attribution": round(side_ok / (det_n - 48), 3),
                             "detection": round(det / tot, 3), "n": tot},
               "variants": {}}
    t_all = time.perf_counter()
    for v in VARIANTS:
        rr = rg = 0
        br = bg = 0
        ar = ag = 0
        n = 0
        t_v = time.perf_counter()
        for pid, short in recs.items():
            stem = pid.split("/", 1)[1]
            ref = cv2.imread(str(RUNS / short / f"{stem}_dewarped.png"))
            mut = cv2.imread(str(WORK / v / short / f"{stem}_dewarped.png"))
            if ref is None or mut is None:
                continue
            r, g = cmp_pair(mut, ref)
            R, G = max(r.values()), max(g.values())
            n += 1
            ar += R > T0
            ag += G > T0
            if pid in loss_ids:
                rr += R > T0
                rg += G > T0
            if pid in better_ids:
                br += R > T0
                bg += G > T0
        nl, nb = len(loss_ids), len(better_ids)
        print(f"{v}: loss-set rec={rr / nl:.2f} reg={rg / nl:.2f} | "
              f"better-set rec={br / nb:.2f} reg={bg / nb:.2f} | "
              f"all rec={ar / n:.2f} reg={ag / n:.2f} n={n} "
              f"({time.perf_counter() - t_v:.0f}s)", flush=True)
        summary["variants"][v] = {
            "loss_rec": round(rr / nl, 3), "loss_reg": round(rg / nl, 3),
            "better_rec": round(br / nb, 3), "better_reg": round(bg / nb, 3),
            "all_rec": round(ar / n, 3), "all_reg": round(ag / n, 3)}
    print(f"compared in {time.perf_counter() - t_all:.0f}s", flush=True)
    json.dump(summary, open(T30 / "margin_cmp.json", "w"), indent=1)
    print("wrote margin_cmp.json", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
