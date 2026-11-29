#!/usr/bin/env python3
"""Export a trained checkpoint to ONNX with the production I/O contract (T16).

Contract (must match DocQuadDetector.kt / run_neural.py):
  input `input` [1,3,256,256] float32 RGB 0..1 NCHW
  outputs `corner_heatmaps` [1,4,64,64] logits, `mask_logits` [1,1,64,64] logits
  opset 17, no dynamic axes.
"""
from __future__ import annotations

import argparse
import hashlib
from pathlib import Path

import numpy as np
import torch
import torch.nn as nn

from model_docquad import DocQuadNet256


class Wrapper(nn.Module):
    def __init__(self, m: DocQuadNet256):
        super().__init__()
        self.m = m

    def forward(self, x: torch.Tensor):
        o = self.m(x)
        return o.corner_heatmaps, o.mask_logits


def sha256(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for c in iter(lambda: f.read(1 << 16), b""):
            h.update(c)
    return h.hexdigest()


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--checkpoint", required=True)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()
    ckpt = Path(args.checkpoint)
    out = Path(args.out)
    obj = torch.load(str(ckpt), map_location="cpu")
    cfg = obj.get("config", {})
    model = DocQuadNet256(backbone=str(cfg.get("backbone", "large")),
                          fpn_channels=int(cfg.get("fpn_channels", 96)))
    model.load_state_dict(obj["model_state"], strict=True)
    model.eval()
    wrap = Wrapper(model).eval()
    dummy = torch.zeros(1, 3, 256, 256)
    out.parent.mkdir(parents=True, exist_ok=True)
    with torch.no_grad():
        try:
            torch.onnx.export(wrap, dummy, str(out), dynamo=False,
                              input_names=["input"],
                              output_names=["corner_heatmaps", "mask_logits"],
                              opset_version=17, do_constant_folding=True)
        except TypeError:
            torch.onnx.export(wrap, dummy, str(out),
                              input_names=["input"],
                              output_names=["corner_heatmaps", "mask_logits"],
                              opset_version=17, do_constant_folding=True)
    # Parity check.
    import onnxruntime as ort
    so = ort.SessionOptions()
    so.log_severity_level = 3
    sess = ort.InferenceSession(str(out), so, providers=["CPUExecutionProvider"])
    rng = np.random.default_rng(0)
    xa = rng.random((1, 3, 256, 256), dtype=np.float32)
    with torch.no_grad():
        o = model(torch.from_numpy(xa))
        pt_c = o.corner_heatmaps.numpy()
        pt_m = o.mask_logits.numpy()
    oc, om = sess.run(["corner_heatmaps", "mask_logits"], {"input": xa})
    print(f"parity corner max={float(np.abs(pt_c - oc).max()):.2e} "
          f"mask max={float(np.abs(pt_m - om).max()):.2e}")
    print(f"wrote {out} bytes={out.stat().st_size} sha256={sha256(out)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
