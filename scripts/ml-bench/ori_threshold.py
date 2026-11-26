#!/usr/bin/env python3
"""Abstention threshold for PP-LCNet_x1_0_doc_ori (T5 item 4, re-tuned T8).

Reads per-image neural JSONs (`run_neural.py`: ori_full + ori_crop
label/prob) and GT sidecars (`orientation` = page rotation-in-image,
clockwise) from an eval dir, then prints accuracy-vs-coverage for
max-prob thresholds and picks the lowest threshold that keeps accuracy
>= --min-acc on accepted predictions.

True-probability regime: the model output is already a probability
vector (rows sum to 1.0), so the sweep covers 0.5-0.95 (the old
0.25-0.44 range belonged to the double-softmax bug).

The production input is the warped page crop (`PageOrientation` input),
so `ori_crop` is the reference distribution; `ori_full` is reported for
context. The chosen production gate (0.90) applies ONLY to the
neural-alone branch of the agreement policy (classic abstains); when
both engines pronounce they must agree regardless of probability.
Tuned on real photos (`/tmp/entropia-ml/real_eval`, T8); the synthetic
set (`/tmp/entropia-ml/eval`) is reported for context.

Usage: python3 -I scripts/ml-bench/ori_threshold.py /tmp/entropia-ml/real_eval [--min-acc 0.97]
"""
from __future__ import annotations

import json
import statistics
import sys
from pathlib import Path

THRESHOLDS = [0.5, 0.6, 0.7, 0.75, 0.8, 0.85, 0.9, 0.92, 0.95]


def load(eval_dir: Path):
    gt, neu = {}, {}
    for mf in sorted((eval_dir / "images").glob("*.json")):
        m = json.loads(mf.read_text())
        gt[m["id"]] = m["orientation"]
    for nf in sorted((eval_dir / "neural").glob("*.json")):
        n = json.loads(nf.read_text())
        neu[n["id"]] = n
    ids = [i for i in gt if i in neu]
    if not ids:
        raise SystemExit(f"no matched images in {eval_dir}")
    return ids, gt, neu


def table(ids, gt, neu, which: str):
    rows = []
    for thr in THRESHOLDS:
        ok = acc = 0
        for i in ids:
            if neu[i][which]["prob"] >= thr:
                acc += 1
                if neu[i][which]["label"] == gt[i]:
                    ok += 1
        a = ok / acc if acc else float("nan")
        rows.append((thr, acc, len(ids), a))
    return rows


def pick(rows, min_acc: float):
    feasible = [(t, a, c) for t, n, tot, a in rows for c in [n / tot] if a >= min_acc]
    if not feasible:
        best = max(rows, key=lambda r: (r[3] if r[3] == r[3] else -1))
        return best[0], best[3], best[1] / best[2], False
    feasible.sort(key=lambda r: r[0])
    t, a, c = feasible[0]
    return t, a, c, True


def main() -> int:
    eval_dir = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("/tmp/entropia-ml/eval")
    min_acc = 0.97
    if "--min-acc" in sys.argv:
        min_acc = float(sys.argv[sys.argv.index("--min-acc") + 1])
    ids, gt, neu = load(eval_dir)
    print(f"images: {len(ids)} (GT = rotation-in-image, correction satisfies (GT+rot)%360==0)")
    avg = lambda xs: statistics.mean(xs) if xs else float("nan")
    ok_mean = {w: avg([neu[i][w]["prob"] for i in ids if neu[i][w]["label"] == gt[i]]) for w in ("ori_full", "ori_crop")}
    bad_mean = {w: avg([neu[i][w]["prob"] for i in ids if neu[i][w]["label"] != gt[i]]) for w in ("ori_full", "ori_crop")}
    for which in ("ori_full", "ori_crop"):
        print(f"\n== {which} (mean prob correct={ok_mean[which]:.3f} wrong={bad_mean[which]:.3f})")
        print("thr | accepted cov acc")
        rows = table(ids, gt, neu, which)
        for thr, n, tot, a in rows:
            print(f"{thr:.2f} {n:3d}/{tot} cov={n / tot:.3f} acc={a:.3f}")
        t, a, c, feasible = pick(rows, min_acc)
        status = "OK" if feasible else "IMPOSSIBLE (best shown)"
        print(f"-> threshold {t:.2f}: acc={a:.3f} cov={c:.3f} [{status}]")
    return 0


if __name__ == "__main__":
    sys.exit(main())
