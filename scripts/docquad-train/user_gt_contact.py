#!/usr/bin/env python3
"""Contact sheet of worst remaining cases on user GT (T17 deliverable).

For the N photos with the highest adopted-model loss (model-only DQ
quads vs user GT): thumbnail with user GT (green), production quad
(red), adopted-model quad (cyan). One sheet per eval set.

Usage:
  venv/bin/python scripts/docquad-train/user_gt_contact.py \
    --new-onnx /tmp/entropia-ml/docquad-train/release_v3/docquad.onnx \
    --new-name v3final --top 12 --outdir /tmp/entropia-ml/user_gt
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

OLD = Path("/tmp/entropia-ml/models/docquadnet-256/docquadnet256_trained_opset17.ort")


def quads_for(onnx_path: Path, pngs: list[str]) -> dict:
    import onnxruntime as ort
    from PIL import Image
    so = ort.SessionOptions()
    so.log_severity_level = 3
    sess = ort.InferenceSession(str(onnx_path), so, providers=["CPUExecutionProvider"])
    out = {}
    for png in pngs:
        pil = Image.open(png).convert("RGB")
        inp, lb = RN.docquad_input(pil)
        heat, mask = sess.run(["corner_heatmaps", "mask_logits"], {"input": inp})
        res = RN.postprocess(heat[0], mask[0], lb)
        out[png] = (res["quad"], float(res["confidence"]))
    return out


def sheet(items, gt_of, old_q, new_q, out_path: Path, new_name: str,
          cols: int = 4, thumb: int = 384):
    import math
    from PIL import Image, ImageDraw
    rows = math.ceil(len(items) / cols)
    canvas = Image.new("RGB", (cols * thumb, rows * (thumb + 30)), (20, 20, 20))
    d = ImageDraw.Draw(canvas)
    _cache: dict[str, tuple] = {}

    def _wh(p):
        if p not in _cache:
            with Image.open(p) as _im:
                _cache[p] = _im.size
        return _cache[p]

    for k, (gid, png) in enumerate(items):
        im = Image.open(png).convert("RGB")
        s = thumb / max(im.size)
        tw, th = int(im.size[0] * s), int(im.size[1] * s)
        im = im.resize((tw, th), Image.BILINEAR)
        ox, oy = (k % cols) * thumb, (k // cols) * (thumb + 30)
        ox += (thumb - tw) // 2
        canvas.paste(im, (ox, oy))
        dd = ImageDraw.Draw(canvas)
        W, H = _wh(png)

        def poly(quad, color, width=2):
            if not quad:
                return
            pts = [(ox + x * (tw / W), oy + y * (th / H)) for x, y in quad]
            dd.line(pts + [pts[0]], fill=color, width=width)

        poly(gt_of[gid], (0, 255, 0), 2)
        poly(old_q.get(png, (None,))[0], (255, 60, 60), 2)
        poly(new_q.get(png, (None,))[0], (0, 220, 255), 2)
        dd.text((ox + 2, oy + th + 2), f"{gid.split(':')[1][:18]}",
                fill=(220, 220, 220))
    d.text((4, rows * (thumb + 30) - 24),
           f"green=user GT red=production cyan={new_name}", fill=(180, 180, 180))
    canvas.save(out_path, quality=88)
    print(f"wrote {out_path}", flush=True)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--new-onnx", required=True)
    ap.add_argument("--new-name", default="v3final")
    ap.add_argument("--modelonly", required=True,
                    help="modelonly json with per-photo rows for prod + new model")
    ap.add_argument("--eval-root", default="/tmp/entropia-ml/user_gt")
    ap.add_argument("--sets", default="agn1912_eval,capturas_eval,agn1915_eval")
    ap.add_argument("--top", type=int, default=12)
    ap.add_argument("--outdir", default="/tmp/entropia-ml/user_gt")
    args = ap.parse_args()
    mo = json.loads(Path(args.modelonly).read_text())
    root = Path(args.eval_root)
    outdir = Path(args.outdir)
    outdir.mkdir(parents=True, exist_ok=True)
    for setname in [s for s in args.sets.split(",") if s]:
        gt_of, pngs, losses = {}, [], {}
        for f in sorted((root / setname / "images").glob("*.json")):
            g = json.loads(f.read_text())
            if not g.get("corners"):
                continue
            gid = f"{setname}:{g['id']}"
            png = str(root / setname / "images" / g["image"])
            gt_of[gid] = g["corners"]
            pngs.append(png)
            rows = mo["models"][args.new_name]["rows"]
            losses[gid] = rows.get(gid, {}).get("loss", 0.0)
        worst = sorted(losses, key=lambda g: -losses[g])[:args.top]
        items = [(g, str(root / setname / "images" /
                         f"{g.split(':', 1)[1]}.png")) for g in worst]
        old_q = quads_for(OLD, [p for _, p in items])
        new_q = quads_for(Path(args.new_onnx), [p for _, p in items])
        sheet(items, gt_of, old_q, new_q,
              outdir / f"contact_worst_{setname}.jpg", args.new_name)
    print("legend: green=user GT, red=production, cyan=new", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
