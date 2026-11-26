#!/usr/bin/env python3
"""T8 real-photo eval set (S5/S6/S8): convert hand-verified GT into a scored eval dir.

Privacy: images stay under /tmp/entropia-ml/real*. The repo only gets this
script and aggregate numbers.

Reads /tmp/entropia-ml/real/gt/*.json (full-res 3060x4080 EXIF-applied px,
orientation = clockwise rotation present in image, same convention as
make_synthetic.py), skips `excluded` records, and writes:

/tmp/entropia-ml/real_eval/
  images/<id>.png + <id>.json   (corners scaled to PNG px, flags real_photo/rotated)
  scale.json                    (per-image scale + decode sizes)
  classic/  neural/  results.md (filled by EvalHarnessTest, run_neural.py, score.py)

Downscale (recorded): the phone plugin decodes with power-of-two
inSampleSize to <=800px (detect) and ~1600px (refine); focal unknown (null).
Pre-scaling the 3060x4080 JPEG to 1530x2040 PNG (scale 0.5, BICUBIC) keeps the
harness's own subsample math identical to a full-res input (detect stride 2 ->
765x1020; refine stride 1 -> 1530x2040) with a better prefilter. GT corners are
scaled by 0.5 into PNG px, exactly the schema EvalHarnessTest expects.

Usage: python3 -I real_eval.py   (no args; paths fixed for privacy)
"""
from __future__ import annotations

import json
from pathlib import Path

from PIL import Image, ImageOps

REAL = Path("/tmp/entropia-ml/real")
GT = REAL / "gt"
PHOTOS = REAL / "files" / "photos"
EVAL = Path("/tmp/entropia-ml/real_eval")

SCALE = 0.5  # 3060x4080 -> 1530x2040, see module docstring


def main() -> int:
    imgdir = EVAL / "images"
    imgdir.mkdir(parents=True, exist_ok=True)
    (EVAL / "classic").mkdir(parents=True, exist_ok=True)
    (EVAL / "neural").mkdir(parents=True, exist_ok=True)
    scale_rec: dict = {"scale": SCALE, "method": "PIL-BICUBIC half-res PNG", "images": {}}
    n = 0
    for gf in sorted(GT.glob("*.json")):
        g = json.loads(gf.read_text())
        if g.get("gt_provenance", {}).get("corners") == "excluded" or not g.get("corners"):
            print(f"skip {g['id']} (excluded)")
            continue
        src = PHOTOS / g["image"]
        img = ImageOps.exif_transpose(Image.open(str(src)).convert("RGB"))
        assert img.size == (g["page_w"], g["page_h"]), (g["image"], img.size)
        w, h = round(img.width * SCALE), round(img.height * SCALE)
        png = img.resize((w, h), Image.BICUBIC)
        sid = g["id"]
        png.save(str(imgdir / f"{sid}.png"))
        sidecar = {
            "id": sid,
            "image": f"{sid}.png",
            "page_w": w,
            "page_h": h,
            "corners": [[round(x * SCALE, 1), round(y * SCALE, 1)] for x, y in g["corners"]],
            "orientation": g["orientation"],
            "layout": "real_photo",
            "background": "field",
            "flags": g.get("flags", ["real_photo"]),
        }
        (imgdir / f"{sid}.json").write_text(json.dumps(sidecar, indent=1))
        scale_rec["images"][sid] = {
            "src": g["image"], "src_size": [img.width, img.height], "png_size": [w, h],
            "detect_stride": 2, "refine_stride": 1,
            "gt_provenance": g["gt_provenance"],
        }
        n += 1
    (EVAL / "scale.json").write_text(json.dumps(scale_rec, indent=1))
    print(f"wrote {n} eval images to {imgdir} at scale {SCALE}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
