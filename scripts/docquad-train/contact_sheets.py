#!/usr/bin/env python3
"""Before/after contact sheets (T16 deliverable).

For a sampled list of photos: thumbnail with GT (green), current-model
quad (red), retrained-model quad (cyan). One sheet per eval set.
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent
sys.path.insert(0, str(REPO))
sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/ml-bench")

import run_neural as RN
from PIL import Image, ImageDraw

OLD = Path("/tmp/entropia-ml/models/docquadnet-256/docquadnet256_trained_opset17.ort")


def quads_for(onnx_path: Path, items: list[tuple[str, str, str]]) -> dict:
    import onnxruntime as ort
    so = ort.SessionOptions()
    so.log_severity_level = 3
    sess = ort.InferenceSession(str(onnx_path), so, providers=["CPUExecutionProvider"])
    out = {}
    for gid, png, _ in items:
        pil = Image.open(png).convert("RGB")
        inp, lb = RN.docquad_input(pil)
        heat, mask = sess.run(["corner_heatmaps", "mask_logits"], {"input": inp})
        res = RN.postprocess(heat[0], mask[0], lb)
        out[gid] = (res["quad"], float(res["confidence"]))
    return out


def sheet(items, gt_of, old_q, new_q, out_path: Path, cols: int = 4, thumb: int = 384):
    import math
    rows = math.ceil(len(items) / cols)
    canvas = Image.new("RGB", (cols * thumb, rows * (thumb + 22)), (20, 20, 20))
    d = ImageDraw.Draw(canvas)
    for k, (gid, png, _label) in enumerate(items):
        im = Image.open(png).convert("RGB")
        s = thumb / max(im.size)
        tw, th = int(im.size[0] * s), int(im.size[1] * s)
        im = im.resize((tw, th), Image.BILINEAR)
        ox, oy = (k % cols) * thumb, (k // cols) * (thumb + 22)
        ox += (thumb - tw) // 2
        canvas.paste(im, (ox, oy))
        dd = ImageDraw.Draw(canvas)

        def poly(quad, color, width=2):
            if not quad:
                return
            pts = [(ox + x * (tw / _w(png)), oy + y * (th / _h(png))) for x, y in quad]
            dd.line(pts + [pts[0]], fill=color, width=width)

        _cache: dict[str, tuple] = {}

        def _wh(p):
            if p not in _cache:
                with Image.open(p) as _im:
                    _cache[p] = _im.size
            return _cache[p]

        def _w(p):
            return _wh(p)[0]

        def _h(p):
            return _wh(p)[1]

        poly(gt_of[gid], (0, 255, 0), 2)
        poly(old_q.get(gid, (None,))[0], (255, 60, 60), 2)
        poly(new_q.get(gid, (None,))[0], (0, 220, 255), 2)
        dd.text((ox + 2, oy + th + 2), gid.split(":")[1][:18], fill=(220, 220, 220))
    canvas.save(out_path, quality=88)
    print(f"wrote {out_path}", flush=True)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--new-onnx", required=True)
    ap.add_argument("--outdir", default="/tmp/entropia-ml/docquad-train/release")
    ap.add_argument("--per-set", type=int, default=12)
    args = ap.parse_args()
    import random
    rng = random.Random(0)
    for set_name in ("agn1912_eval", "capturas_eval", "field50_eval"):
        root = Path(f"/tmp/entropia-ml/{set_name}")
        items = []
        gt_of = {}
        for f in sorted((root / "images").glob("*.json")):
            j = json.loads(f.read_text())
            gid = f"{set_name}:{j['id']}"
            items.append((gid, str(root / "images" / j["image"]), ""))
            gt_of[gid] = j["corners"]
        items = rng.sample(items, min(args.per_set, len(items)))
        old_q = quads_for(OLD, items)
        new_q = quads_for(Path(args.new_onnx), items)
        sheet(items, gt_of, old_q, new_q, Path(args.outdir) / f"contact_{set_name}.jpg")
    # Legend.
    print("legend: green=GT, red=current model, cyan=retrained", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
