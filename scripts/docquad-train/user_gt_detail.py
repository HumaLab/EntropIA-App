#!/usr/bin/env python3
"""Per-photo production-policy detail on user GT (T17 analysis tool).

Recorded votes (JVM-exact) + c1 (current production) per photo per level:
applied/iou/loss. Used to list worst remaining cases for the contact
sheet and the ship-rule comparison.

Usage:
  venv/bin/python scripts/docquad-train/user_gt_detail.py \
    --eval-root /tmp/entropia-ml/user_gt --sets agn1912_eval,capturas_eval \
    --out /tmp/entropia-ml/user_gt/prod_detail.json
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/ml-bench")
sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/docquad-train")
sys.path.insert(0, "/tmp/entropia-ml/scratch_tight")

import user_gt_score as UGS  # noqa: E402
import eval_policy as EP  # noqa: E402
from score import poly_metrics  # noqa: E402
from preset_sweep import precompute_cd  # noqa: E402


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--eval-root", default="/tmp/entropia-ml/user_gt")
    ap.add_argument("--sets", default="agn1912_eval,capturas_eval")
    ap.add_argument("--out", required=True)
    args = ap.parse_args()
    recs = UGS.load_recorded(Path(args.eval_root),
                             tuple(s for s in args.sets.split(",") if s))
    precompute_cd(recs)
    det = {}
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
        det[r["id"]] = row
    Path(args.out).write_text(json.dumps(det, indent=1))
    print(f"wrote {args.out} ({len(det)} photos)")
    worst = sorted(((g, p) for g, p in det.items()),
                   key=lambda kv: -max((kv[1].get(f"L{lv}", {}).get("loss", 0.0)
                                        for lv in (1, 2, 3, 4, 5))))
    print("top harm (max loss over L1-L5):")
    for g, p in worst[:12]:
        ls = " ".join(f"L{lv}={p.get(f'L{lv}', {}).get('loss', '-')}" for lv in (1, 2, 3, 4, 5))
        print(f"  {g} {p['type']} {ls}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
