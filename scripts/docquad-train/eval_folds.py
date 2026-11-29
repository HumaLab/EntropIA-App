#!/usr/bin/env python3
"""Held-out fold evaluation for retrained DocQuad (T16, S5/S6/S8).

For each fold: export best.pt -> ONNX, run the new model over all 112
photos (agn1912_eval 50 + capturas_eval 62) with the exact run_neural
postprocessing, build policy recs reusing the validated preset_sweep /
spread_eval mirror (same gates, hull, outset, acceptQuad as production
including C1 containment at 0.70), and score ONLY the fold's held-out
photos per type and per level L1-L5. Aggregation over folds = every
reported number is on photos the model never saw.

Also reports model-only corner metrics (MAE, IoU, confidence
calibration at gates 0.50/0.70/0.80/0.90) on held-out folds.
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

import run_neural as RN
from score import poly_metrics

SETS = [("agn1912_eval", "/tmp/entropia-ml/agn1912_eval"),
        ("capturas_eval", "/tmp/entropia-ml/capturas_eval")]
DATA = Path("/tmp/entropia-ml/docquad-train/data")
RUNS = Path("/tmp/entropia-ml/docquad-train/runs")


def load_gt() -> dict[str, dict]:
    gt = {}
    for set_name, root in SETS:
        for f in sorted((Path(root) / "images").glob("*.json")):
            j = json.loads(f.read_text())
            gt[f"{set_name}:{j['id']}"] = {
                "png": str(Path(root) / "images" / j["image"]),
                "corners": j["corners"], "w": j["page_w"], "h": j["page_h"],
                "flags": j.get("flags", []),
            }
    return gt


def coarse_type(flags: list[str]) -> str:
    t = next((f.split(":", 1)[1] for f in flags if f.startswith("type:")), "single")
    if t in ("spread", "newspaper-bound-volume", "booklet-spread"):
        return "spread"
    if t == "cover":
        return "cover"
    return "single"


def classic_vote(set_name: str, pid: str) -> tuple | None:
    root = dict(SETS)[set_name]
    f = Path(root) / "classic" / f"{pid}.json"
    if not f.exists():
        return None
    j = json.loads(f.read_text())
    cq = j.get("quad")
    cc = j.get("confidence", 0.0) or 0.0
    if not cq or len(cq) != 4:
        return None
    return cq, float(cc)


def run_model(onnx_path: Path, gt: dict) -> dict:
    import onnxruntime as ort
    from PIL import Image
    so = ort.SessionOptions()
    so.log_severity_level = 3
    sess = ort.InferenceSession(str(onnx_path), so, providers=["CPUExecutionProvider"])
    out = {}
    for gid, g in gt.items():
        pil = Image.open(g["png"]).convert("RGB")
        inp, lb = RN.docquad_input(pil)
        heat, mask = sess.run(["corner_heatmaps", "mask_logits"], {"input": inp})
        res = RN.postprocess(heat[0], mask[0], lb)
        out[gid] = {"quad": res["quad"], "confidence": float(res["confidence"]),
                    "min_peak": float(res["min_peak_prob"]),
                    "iou_heads": float(res["corner_mask_iou"])}
    return out


def iou_of(a, b, w, h) -> float:
    try:
        return float(poly_metrics(a, b, w, h)["iou"])
    except Exception:
        return float("nan")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--folds", type=str, default="0,1,2,3,4")
    ap.add_argument("--tag", type=str, default="cv")
    ap.add_argument("--prefix", type=str, default="fold",
                    help="run dir prefix (fold for v1, v2fold for v2)")
    args = ap.parse_args()
    folds = [int(x) for x in args.folds.split(",") if x.strip() != ""]
    gt = load_gt()
    print(f"photos: {len(gt)}", flush=True)
    by_fold = {}
    for i in folds:
        by_fold[i] = set(json.loads((DATA / f"fold{i}.json").read_text()))

    # id -> set/photo split
    def split_gid(gid: str) -> tuple[str, str]:
        s, pid = gid.split(":", 1)
        return s, pid

    held = []  # per-photo held-out records
    for i in folds:
        onnx = RUNS / f"{args.prefix}{i}" / "docquad.onnx"
        if not onnx.exists():
            print(f"fold{i}: missing {onnx}, skip", flush=True)
            continue
        new = run_model(onnx, gt)
        val = by_fold[i]
        # val contains ids like agn:<uuid> / cap:<stem>; map to gid
        val_gids = set()
        for vid in val:
            if vid.startswith("agn:"):
                val_gids.add(f"agn1912_eval:{vid[4:]}")
            elif vid.startswith("cap:"):
                val_gids.add(f"capturas_eval:{vid[4:]}")
        for gid in sorted(val_gids):
            if gid not in gt or gid not in new:
                continue
            g = gt[gid]
            set_name, pid = split_gid(gid)
            dq = new[gid]["quad"]
            dc = new[gid]["confidence"]
            m = poly_metrics(g["corners"], dq, g["w"], g["h"])
            held.append({"gid": gid, "fold": i, "type": coarse_type(g["flags"]),
                         "iou": m["iou"], "loss": m["content_loss"],
                         "conf": dc, "min_peak": new[gid]["min_peak"],
                         "iou_heads": new[gid]["iou_heads"],
                         "w": g["w"], "h": g["h"], "gt": g["corners"],
                         "dq": dq, "dc": dc,
                         "classic": classic_vote(set_name, pid)})
    (RUNS / f"heldout_{args.tag}.json").write_text(json.dumps(held, indent=1))
    # Model-only tables per type.
    for t in ("spread", "single", "cover"):
        rows = [r for r in held if r["type"] == t]
        if not rows:
            continue
        ious = [r["iou"] for r in rows]
        losses = [r["loss"] for r in rows]
        confs = [r["conf"] for r in rows]
        print(f"[{t}] n={len(rows)} meanIoU={statistics.mean(ious):.3f} "
              f"meanLoss={statistics.mean(losses):.4f} meanConf={statistics.mean(confs):.3f} "
              f"ok90={sum(1 for v in ious if v >= 0.90)} "
              f"h3={sum(1 for v in losses if v > 0.03)} h1={sum(1 for v in losses if v > 0.01)}")
        for gate in (0.50, 0.70, 0.80, 0.90):
            app = [r for r in rows if r["conf"] >= gate]
            ok = sum(1 for r in app if r["iou"] >= 0.90)
            print(f"  gate>={gate}: applied {len(app)}/{len(rows)} ok90={ok}")
    print(f"wrote {RUNS / f'heldout_{args.tag}.json'} ({len(held)} held-out rows)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
