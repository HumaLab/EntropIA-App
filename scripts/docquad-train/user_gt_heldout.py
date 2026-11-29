#!/usr/bin/env python3
"""Pooled held-out production-policy eval on user GT (T17, S5/S6/S8).

For each fold i: run runs/<prefix><i>/docquad.onnx over the fold's
HELD-OUT photos only (fold val ids from --data-dir/fold<i>.json,
mapped agn:X->agn1912_eval:X, cap:Y->capturas_eval:Y), build recs with
the validated production-policy mirror (eval_policy.load_with_dq +
c1_quad = current production incl. T13b C1), and score per level L1-L5.
Pooling over folds = every reported number is on photos the scoring
model never saw.

Also scores agn1915 (NEVER-trained for all models) with --final-onnx
(in-sample/all-data model) for production-vs-candidate comparison.

Metrics: applied, correct IoU>=0.90, harm>3%, harm>1% per user type.

Usage:
  venv/bin/python scripts/docquad-train/user_gt_heldout.py \
    --prefix v2fold --data-dir /tmp/entropia-ml/docquad-train/data \
    --eval-root /tmp/entropia-ml/user_gt \
    --sets agn1912_eval,capturas_eval \
    --out /tmp/entropia-ml/user_gt/v2_heldout.json
"""
from __future__ import annotations

import argparse
import json
import statistics
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent
sys.path.insert(0, str(REPO))
sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/ml-bench")
sys.path.insert(0, "/tmp/entropia-ml/scratch_tight")

import eval_policy as EP  # noqa: E402
from score import poly_metrics  # noqa: E402

RUNS = Path("/tmp/entropia-ml/docquad-train/runs")


def gid_of(pid: str) -> str:
    if pid.startswith("agn:"):
        return f"agn1912_eval:{pid[4:]}"
    if pid.startswith("cap:"):
        return f"capturas_eval:{pid[4:]}"
    raise ValueError(f"bad pid {pid}")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--prefix", default="v2fold")
    ap.add_argument("--folds", default="0,1,2,3,4")
    ap.add_argument("--data-dir", default="/tmp/entropia-ml/docquad-train/data")
    ap.add_argument("--eval-root", default="/tmp/entropia-ml/user_gt")
    ap.add_argument("--sets", default="agn1912_eval,capturas_eval")
    ap.add_argument("--final-onnx", default="",
                    help="all-data model for agn1915 (never-trained) scoring")
    ap.add_argument("--out", required=True)
    args = ap.parse_args()
    EP.USER_TYPES_MODE = True
    root = Path(args.eval_root)
    sets = tuple(s for s in args.sets.split(",") if s)
    folds = [int(x) for x in args.folds.split(",") if x.strip() != ""]
    data_dir = Path(args.data_dir)

    per_photo: dict[str, dict] = {}
    for i in folds:
        val_ids = json.loads((data_dir / f"fold{i}.json").read_text())
        want = {gid_of(p) for p in val_ids}
        onnx = RUNS / f"{args.prefix}{i}" / "docquad.onnx"
        assert onnx.is_file(), f"missing {onnx}"
        print(f"fold{i}: onnx={onnx} val={len(want)}", flush=True)
        votes = EP.run_candidate(onnx, sets=sets, root=root)
        recs = EP.load_with_dq(votes, sets, root=root)
        EP.precompute_cd(recs) if hasattr(EP, "precompute_cd") else None
        from preset_sweep import precompute_cd
        precompute_cd(recs)
        for r in recs:
            if r["id"] not in want:
                continue
            if r["id"] in per_photo:
                raise RuntimeError(f"duplicate held-out {r['id']}")
            lv_q = {}
            for lv in (1, 2, 3, 4, 5):
                try:
                    lv_q[lv] = EP.c1_quad(r, lv)
                except Exception:
                    lv_q[lv] = None
            per_photo[r["id"]] = {"fold": i, "type": r["type"], "gt": r["gt"],
                                  "w": r["w"], "h": r["h"], "quads": lv_q}
    print(f"pooled held-out: {len(per_photo)} photos", flush=True)

    report: dict = {"prefix": args.prefix, "n": len(per_photo), "levels": {},
                    "photos": {}}
    for lv in (1, 2, 3, 4, 5):
        per = {}
        for gid, p in per_photo.items():
            s = per.setdefault(p["type"], {"n": 0, "app": 0, "ok": 0, "h1": 0,
                                           "h3": 0, "ious": [], "loss": []})
            s["n"] += 1
            q = p["quads"][lv]
            m = None
            if q is not None:
                try:
                    m = poly_metrics(p["gt"], q, p["w"], p["h"])
                except Exception:
                    m = None
            if m is None:
                s["loss"].append(0.0)
                rec = report["photos"].setdefault(gid, {"type": p["type"],
                                                        "fold": p["fold"]})
                rec[f"L{lv}"] = {"applied": False}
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
            rec = report["photos"].setdefault(gid, {"type": p["type"],
                                                    "fold": p["fold"]})
            rec[f"L{lv}"] = {"applied": True, "iou": round(m["iou"], 4),
                             "loss": round(m["content_loss"], 4)}
        report["levels"][str(lv)] = {
            t: {"n": per[t]["n"], "applied": per[t]["app"], "ok90": per[t]["ok"],
                "harm3": per[t]["h3"], "harm1": per[t]["h1"],
                "mean_iou": (statistics.mean(per[t]["ious"]) if per[t]["ious"] else 0.0),
                "mean_loss": (statistics.mean(per[t]["loss"]) if per[t]["loss"] else 0.0)}
            for t in sorted(per)}
        cells = " | ".join(
            f"{t}: a{per[t]['app']}/ok{per[t]['ok']}/h3={per[t]['h3']}/h1={per[t]['h1']}"
            for t in sorted(per))
        print(f"L{lv}: {cells}", flush=True)

    # agn1915 NEVER-trained scoring with the all-data model.
    if args.final_onnx:
        votes = EP.run_candidate(Path(args.final_onnx), sets=("agn1915_eval",),
                                 root=root)
        recs = EP.load_with_dq(votes, ("agn1915_eval",), root=root)
        from preset_sweep import precompute_cd
        precompute_cd(recs)
        det1915 = {}
        for r in recs:
            row = {"type": r["type"]}
            for lv in (1, 2, 3, 4, 5):
                try:
                    q = EP.c1_quad(r, lv)
                except Exception:
                    q = None
                if q is None:
                    row[f"L{lv}"] = {"applied": False}
                    continue
                try:
                    m = poly_metrics(r["gt"], q, r["w"], r["h"])
                except Exception:
                    row[f"L{lv}"] = {"applied": False}
                    continue
                row[f"L{lv}"] = {"applied": True, "iou": round(m["iou"], 4),
                                 "loss": round(m["content_loss"], 4)}
            det1915[r["id"]] = row
        report["agn1915"] = det1915
        print(f"agn1915: {len(det1915)} photos", flush=True)
        for gid, row in sorted(det1915.items()):
            l3 = row.get("L3", {})
            print(f"  {gid} type={row['type']} L3={l3}", flush=True)

    Path(args.out).write_text(json.dumps(report, indent=1))
    print(f"wrote {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
