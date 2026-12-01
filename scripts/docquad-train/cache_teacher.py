#!/usr/bin/env python3
"""Precompute teacher (current shipped ORT) logits for the 112 real photos.

The shipped .ort has fixed batch 1, so on-the-fly teacher forwards dominate
epoch time (and real photos repeat 8x per epoch redundantly). Cache once:
runs/teacher_cache.pt = {photo_id: {"corner": (4,64,64), "mask": (1,64,64)}}
logit float32 tensors. train.py --teacher-cache reads it (real samples only;
synthetic samples still query the teacher live).
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent
sys.path.insert(0, str(REPO))

import numpy as np
import torch
from PIL import Image

from model_docquad import DocQuadNet256  # noqa: F401 (keeps import surface uniform)
from targets import LetterboxTransform
from train import pil_letterbox_256, Teacher, DATA_DIR

OUT = Path("/tmp/entropia-ml/docquad-train/runs/teacher_cache.pt")


def main() -> int:
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("--data-dir", default=str(DATA_DIR))
    ap.add_argument("--teacher-onnx", default="",
                    help="T24: cache logits from this ONNX (default: legacy .ort)")
    ap.add_argument("--out", default=str(OUT))
    a = ap.parse_args()
    photos = json.loads((Path(a.data_dir) / "photos.json").read_text())
    teacher = Teacher(a.teacher_onnx or None)
    cache: dict[str, dict[str, torch.Tensor]] = {}
    for p in photos:
        with Image.open(p["png"]) as im:
            x, _, _ = pil_letterbox_256(im.convert("RGB"))
        tc, tm = teacher.logits(x.unsqueeze(0))
        cache[p["id"]] = {"corner": tc[0].cpu(), "mask": tm[0].cpu()}
        if len(cache) % 20 == 0:
            print(f"cached {len(cache)}/{len(photos)}", flush=True)
    out = Path(a.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    torch.save(cache, out)
    print(f"wrote {out} ({len(cache)} photos)", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
