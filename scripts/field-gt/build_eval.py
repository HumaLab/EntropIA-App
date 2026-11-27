#!/usr/bin/env python3
"""Build the capturas eval dir (T8/D6; S5/S6/S8): EXIF-applied PNGs + stubs.

Privacy: every image stays under /tmp/entropia-ml/capturas*. The repo only
gets this script and aggregate numbers -- never the photos.

Pipeline (mirrors scripts/ml-bench/real_eval.py conventions):
  1. EXIF-transpose each source (oriented frame = GT frame, corners
     TL,TR,BR,BL in PNG px, orientation = clockwise rotation present).
  2. App 100 MP cap (ImageEdit.MAX_PIXELS = 100_000_000): sources above
     the cap are downscaled by sqrt(100M/pixels) with BICUBIC (the app
     uses filtered createScaledBitmap; BICUBIC is the better prefilter,
     same rationale as real_eval.py). Only the 20x 108 MP bound-volume
     shots are affected (scale ~0.962).
  3. Eval downscale x0.5 BICUBIC for every image (the real_eval.py
     convention). For the capped 108 MP shots this keeps the harness
     power-of-two subsample math identical to a full-res input
     (detect sample 4 -> same pixels as sample 8 on the capped original;
     refine sample 2 -> same as sample 4). Small 7-8 MP shots keep the
     detect decode identical; their refine decode is the 0.5 prefilter.

Output: /tmp/entropia-ml/capturas_eval/images/<id>.png + <id>.json
(id = source stem) and scale.json with the per-image scale record.
Stub JSONs keep null corners/orientation until annotated; existing files
are never overwritten (re-runs only add missing outputs).

Usage: /tmp/entropia-ml/venv/bin/python -I scripts/field-gt/build_eval.py
"""
from __future__ import annotations

import json
import math
import sys
from pathlib import Path

from PIL import Image, ImageOps

SRC = Path("/tmp/entropia-ml/capturas/capturas")
EVAL = Path("/tmp/entropia-ml/capturas_eval")
IMGDIR = EVAL / "images"

MAX_PIXELS = 100_000_000
SCALE_EVAL = 0.5


def harness_stride(longest: int, target: int) -> int:
    """Mirror CapturePlugin.decodeDownscaled sampling for a long edge target."""
    sample = 1
    while longest // (sample * 2) >= target:
        sample *= 2
    return sample


def main() -> int:
    IMGDIR.mkdir(parents=True, exist_ok=True)
    (EVAL / "classic").mkdir(parents=True, exist_ok=True)
    (EVAL / "neural").mkdir(parents=True, exist_ok=True)
    scale_rec: dict = {
        "scale_eval": SCALE_EVAL,
        "app_cap_mp": MAX_PIXELS / 1e6,
        "method": "EXIF-transpose, 100MP cap then x0.5, PIL-BICUBIC PNG",
        "images": {},
    }
    srcs = sorted([p for p in SRC.iterdir()
                   if p.is_file() and p.suffix.lower() == ".jpg"
                   and p.name != "sheet.jpg"])
    n_new = 0
    for src in srcs:
        sid = src.stem
        raw = Image.open(str(src))
        raw_w, raw_h = raw.size
        raw_ori = raw.getexif().get(274)
        img = ImageOps.exif_transpose(raw.convert("RGB"))
        ow, oh = img.size
        s_cap = 1.0
        if ow * oh > MAX_PIXELS:
            s_cap = math.sqrt(MAX_PIXELS / (ow * oh))
            cw, ch = max(1, round(ow * s_cap)), max(1, round(oh * s_cap))
            img = img.resize((cw, ch), Image.BICUBIC)
        ew, eh = max(1, round(img.width * SCALE_EVAL)), max(1, round(img.height * SCALE_EVAL))
        png = img.resize((ew, eh), Image.BICUBIC)
        png.save(str(IMGDIR / f"{sid}.png"))
        n_new += 1
        s_total = s_cap * SCALE_EVAL
        longest = max(ew, eh)
        scale_rec["images"][sid] = {
            "src": src.name,
            "src_size": [raw_w, raw_h],
            "exif_orientation": raw_ori,
            "oriented_size": [ow, oh],
            "capped_size": [img.width, img.height],
            "png_size": [ew, eh],
            "scale_cap": round(s_cap, 6),
            "scale_eval": SCALE_EVAL,
            "scale_total": round(s_total, 6),
            "detect_stride": harness_stride(longest, 800),
            "refine_stride": harness_stride(longest, 1600),
        }
        sidecar = IMGDIR / f"{sid}.json"
        if not sidecar.exists():
            sidecar.write_text(json.dumps({
                "id": sid,
                "image": f"{sid}.png",
                "page_w": ew,
                "page_h": eh,
                "corners": None,
                "orientation": None,
                "layout": "capturas",
                "background": "field",
                "flags": ["capturas"],
                "gt_provenance": {"corners": "pending", "orientation": "pending"},
            }, indent=1) + "\n")
        print(f"{sid}: raw {raw_w}x{raw_h} ori={raw_ori} -> "
              f"oriented {ow}x{oh} -> png {ew}x{eh} (total x{s_total:.4f})")
    (EVAL / "scale.json").write_text(json.dumps(scale_rec, indent=1) + "\n")
    print(f"wrote {n_new} eval PNGs to {IMGDIR}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
