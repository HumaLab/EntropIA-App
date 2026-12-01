#!/usr/bin/env python3
"""Export a fine-tuned orientation checkpoint to ONNX (T24).

Usage: venv/bin/python scripts/orient-train/export_ori.py
         --checkpoint /tmp/entropia-ml/orient-train/ori_fold0/best.pt
         --out /tmp/entropia-ml/orient-train/ori_fold0/model.onnx
Same I/O contract as the shipped model (input `x` [N,3,224,224] float32,
output `fetch_name_0` [N,4] softmax probs). Parity-checked.
"""
from __future__ import annotations

import argparse
from pathlib import Path

import numpy as np
import torch

from model_pplcnet import PPLCNetDocOri


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--checkpoint", required=True)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()
    obj = torch.load(str(Path(args.checkpoint)), map_location="cpu")
    m = PPLCNetDocOri()
    m.load_state_dict(obj["state"], strict=True)
    m.eval()
    dummy = torch.zeros(1, 3, 224, 224)
    torch.onnx.export(m, dummy, args.out, dynamo=False,
                      input_names=["x"], output_names=["fetch_name_0"],
                      opset_version=17, do_constant_folding=True,
                      dynamic_axes={"x": {0: "N"}})
    import onnxruntime as ort
    so = ort.SessionOptions()
    so.log_severity_level = 3
    sess = ort.InferenceSession(args.out, so, providers=["CPUExecutionProvider"])
    rng = np.random.default_rng(0)
    xa = rng.random((2, 3, 224, 224), dtype=np.float32)
    with torch.no_grad():
        pt = m(torch.from_numpy(xa)).numpy()
    (oo,) = sess.run(["fetch_name_0"], {"x": xa})
    print(f"parity max={float(np.abs(pt - oo).max()):.2e}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
