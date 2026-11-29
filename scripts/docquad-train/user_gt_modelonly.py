#!/usr/bin/env python3
"""Model-only DQ comparison on user GT (T17, S5/S8).

Runs named ONNX models over user_gt photos (exact run_neural
postprocessing) and reports per-photo quad/confidence/min-peak/iou-heads
vs the user GT (IoU/loss via score.poly_metrics). Covers agn1915
(NEVER-trained for all models; no classic votes exist there, so no
policy levels — same scope as T16 eval_agn1915.py) and the 112 for
confidence-calibration tables (applied@0.50/0.70/0.80/0.90).

Usage:
  venv/bin/python scripts/docquad-train/user_gt_modelonly.py \
    --models prod=/tmp/entropia-ml/models/docquadnet-256/docquadnet256_trained_opset17.ort,v2final=/tmp/entropia-ml/docquad-train/release/docquad.onnx \
    --eval-root /tmp/entropia-ml/user_gt \
    --sets agn1912_eval,capturas_eval,agn1915_eval \
    --out /tmp/entropia-ml/user_gt/modelonly.json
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

import run_neural as RN
from score import poly_metrics


def run_model(onnx: Path, items: list[tuple[str, str, dict]]) -> dict:
    import onnxruntime as ort
    from PIL import Image
    so = ort.SessionOptions()
    so.log_severity_level = 3
    sess = ort.InferenceSession(str(onnx), so, providers=["CPUExecutionProvider"])
    out = {}
    for gid, png, g in items:
        pil = Image.open(png).convert("RGB")
        inp, lb = RN.docquad_input(pil)
        heat, mask = sess.run(["corner_heatmaps", "mask_logits"], {"input": inp})
        res = RN.postprocess(heat[0], mask[0], lb)
        try:
            m = poly_metrics(g["corners"], res["quad"], g["page_w"], g["page_h"])
            iou, loss = float(m["iou"]), float(m["content_loss"])
        except Exception:
            iou, loss = float("nan"), float("nan")
        out[gid] = {"quad": res["quad"], "conf": float(res["confidence"]),
                    "min_peak": float(res["min_peak_prob"]),
                    "iou_heads": float(res["corner_mask_iou"]),
                    "iou": iou, "loss": loss, "type": next(
                        (f[5:] for f in g.get("flags", []) if f.startswith("type:")), "?")}
    return out


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--models", required=True,
                    help="name=path pairs, comma-separated")
    ap.add_argument("--eval-root", default="/tmp/entropia-ml/user_gt")
    ap.add_argument("--sets", default="agn1912_eval,capturas_eval,agn1915_eval")
    ap.add_argument("--out", required=True)
    args = ap.parse_args()
    models = [tuple(p.split("=", 1)) for p in args.models.split(",")]
    root = Path(args.eval_root)
    sets = [s for s in args.sets.split(",") if s]
    items = []
    for s in sets:
        for f in sorted((root / s / "images").glob("*.json")):
            g = json.loads(f.read_text())
            if not g.get("corners"):
                continue
            items.append((f"{s}:{g['id']}", str(root / s / "images" / g["image"]), g))
    print(f"photos: {len(items)}", flush=True)
    report: dict = {"models": {}, "photos": len(items)}
    outs = {}
    for name, path in models:
        print(f"model {name}: {path}", flush=True)
        outs[name] = run_model(Path(path), items)
    for name, out in outs.items():
        by_type: dict[str, list] = {}
        for gid, r in out.items():
            by_type.setdefault(r["type"], []).append(r)
        summ = {}
        for t, rows in sorted(by_type.items()):
            ious = [r["iou"] for r in rows if r["iou"] == r["iou"]]
            losses = [r["loss"] for r in rows if r["loss"] == r["loss"]]
            confs = [r["conf"] for r in rows]
            s = {"n": len(rows),
                 "meanIoU": round(statistics.mean(ious), 4) if ious else 0.0,
                 "meanLoss": round(statistics.mean(losses), 5) if losses else 0.0,
                 "meanConf": round(statistics.mean(confs), 4),
                 "ok90": sum(1 for v in ious if v >= 0.90),
                 "h3": sum(1 for v in losses if v > 0.03),
                 "h1": sum(1 for v in losses if v > 0.01)}
            for gate in (0.50, 0.70, 0.80, 0.90):
                app = [r for r in rows if r["conf"] >= gate]
                s[f"applied@{gate}"] = f"{len(app)}/{len(rows)}"
            summ[t] = s
            print(f"[{name}/{t}] n={s['n']} meanIoU={s['meanIoU']} "
                  f"meanLoss={s['meanLoss']} meanConf={s['meanConf']} "
                  f"ok90={s['ok90']} h3={s['h3']} h1={s['h1']} " +
                  " ".join(f">={g}:{s[f'applied@{g}']}" for g in (0.5, 0.7, 0.8, 0.9)),
                  flush=True)
        report["models"][name] = {"summary": summ,
                                  "rows": {g: {"type": r["type"], "conf": round(r["conf"], 4),
                                               "iou": round(r["iou"], 4), "loss": round(r["loss"], 5)}
                                           for g, r in out.items()}}
    Path(args.out).write_text(json.dumps(report, indent=1))
    print(f"wrote {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
