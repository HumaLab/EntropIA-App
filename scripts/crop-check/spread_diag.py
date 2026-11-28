#!/usr/bin/env python3
"""Spread abstain diagnosis (T13 S5/S6/S8). English code/comments.

Lists every L3 abstain in field50_eval + capturas_eval with its reason
(same taxonomy as AutoCorrectFieldLevelsTest.attribute) and the editor
«Corregir automáticamente» candidate the background path proposes
(hull else classic else confident-model else none, mirroring
AutoCorrect.bestCandidate). Plus a hardcoded summary of the AGN 1914
device lot (/tmp/entropia-ml/logcat-1128.txt, 9 photos) with the
candidate each abstain carries per the log.

Usage: /tmp/entropia-ml/venv/bin/python -I scripts/crop-check/spread_diag.py
Writes stdout only. Reads eval JSONs, never writes the repo.
"""
from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, "/tmp/entropia-ml/scratch_tight")
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ml-bench"))
from preset_sweep import load_all, precompute_cd, TYPES, accept_quad  # noqa: E402

SETS_WANTED = ("field50_eval", "capturas_eval")
AGREE, DQ_MIN, HI, RESCUE_T = 0.80, 0.5, 0.90, 0.80


def attribute(r):
    cok = r["cq"] is not None and r["cc"] >= 0.60
    if not cok:
        if r["dq"] is None:
            return "no-classic-no-dq"
        if r["dc"] < RESCUE_T:
            return "rescue-below-threshold"
        return "rescue-gate-fail"
    if r["dq"] is None:
        return "unknown"
    cd = r.get("_cd", float("nan"))
    agree_hi = cd == cd and cd >= HI
    agree_std = cd == cd and r["dc"] >= DQ_MIN and cd >= AGREE
    if not (agree_hi or agree_std):
        return "disagree"
    if r.get("_hull") is None:
        return "hull-fit-null"
    return "hull-gate-fail"


def candidate(r):
    if r["cq"] is not None and r["dq"] is not None:
        if r.get("_hull") is not None:
            return "agreement-hull"
        return "classic"
    if r["cq"] is not None:
        return "classic"
    if r["dq"] is not None and isinstance(r["dc"], (int, float)) \
            and r["dc"] >= 0.80:
        return "model"
    return "none"


def main() -> int:
    recs = load_all()
    precompute_cd(recs)
    rs = [r for r in recs if r["id"].split(":")[0] in SETS_WANTED]
    print(f"pool: {len(rs)} images")
    print("=== L3 abstains with reason + editor candidate ===")
    n_abst = 0
    for r in sorted(rs, key=lambda x: x["id"]):
        cok = r["cq"] is not None and r["cc"] >= 0.60
        # Production L3 decision (mirror, validated 1.0/0.9998).
        applied = False
        if cok and r["dq"] is not None:
            cd = r.get("_cd", float("nan"))
            if cd == cd and (cd >= HI or (cd >= AGREE and r["dc"] >= DQ_MIN)):
                applied = r.get("_hull") is not None
        elif (not cok) and r["dq"] is not None and r["dc"] >= RESCUE_T:
            import sys as _s
            _s.path.insert(0, "/tmp/entropia-ml/scratch_tight")
            applied = r.get("_rescue") is not None
        if applied:
            continue
        n_abst += 1
        cd = r.get("_cd", float("nan"))
        iou = f"{cd:.3f}" if cd == cd else "null"
        dc = f"{r['dc']:.2f}" if isinstance(r["dc"], float) else str(r["dc"])
        cc = f"{r['cc']:.2f}" if isinstance(r["cc"], float) else str(r["cc"])
        print(f"{r['id']} type={r['type']} cc={cc} dc={dc} iou={iou} "
              f"reason={attribute(r)} candidate={candidate(r)}")
    print(f"abstains: {n_abst}/{len(rs)}")
    print("")
    print("=== AGN 1914 device lot (logcat-1128.txt, 9 photos, v0.1.4) ===")
    print("4 abstain (quad=null corner=none):")
    print("  photo-001 DQ=0.645 no-classic -> rescue-below-threshold, candidate=none")
    print("  photo-003 DQ=0.690 no-classic -> rescue-below-threshold, candidate=none")
    print("  photo-004 DQ=0.923 IoU=0.53 classic-present -> disagree, candidate=agreement-hull")
    print("  photo-007 DQ=0.342 no-classic -> rescue-below-threshold, candidate=none")
    print("4 rescue-only (corner=model-rescue, 1% outset): DQ 0.79/0.91/0.92/0.76")
    print("1 agreement hull (IoU=0.941, outset 0.5): classic+model-hull")
    print("Editor candidate offers on the 4 abstains: hull for 1 (IoU 0.53), none for 3.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
