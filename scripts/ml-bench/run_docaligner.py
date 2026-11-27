#!/usr/bin/env python3
"""DocAligner heatmap-regression runner (T8/D6; S2/S5/S8). English code/comments.

Faithful port of the official DocAligner heatmap inference
(Apache-2.0 DocsaidLab, docaligner/heatmap_reg/infer.py + capybara
imresize/imbinarize/Polygons semantics verified against capybara-docsaid
1.0.1):
  pre:   BGR uint8 HxW -> cv2.resize (256,256) BILINEAR (aspect-distorting,
         NO letterbox, NO mean/std norm) -> NCHW float32 /255, input 'img'.
  infer: ONNX heatmap [1,4,128,128], channels are TL,TR,BR,BL in order.
  post:  per channel: cv2.resize BILINEAR to (W,H) -> zero <0.3 ->
         uint8(*255) -> cv2.threshold OTSU+BINARY -> findContours
         RETR_EXTERNAL + CHAIN_APPROX_SIMPLE -> drop <=1-pt contours ->
         largest-area contour -> spatial-moments centroid.
Weights (Google Drive, NO explicit weights license file found -- code is
Apache-2.0 per LICENSE/PyPI, weights license UNVERIFIED, eval-use only):
  lcnet100_h_e_bifpn_256_fp32.onnx 4.77 MB
  fastvit_t8_h_e_bifpn_256_fp32.onnx 13.17 MB

Confidence: the official code returns NO confidence measure. For
threshold sweeps this runner records a documented proxy: per-corner max
heat (raw 128x128 channel max) and quad proxy = min of the four, in the
spirit of DocQuad's minPeakProb. Proxy only, never presented as official.

Usage: python3 -I run_docaligner.py <models_dir> <images_dir> <out_dir>
       [--cfg lcnet100|fastvit_t8]
Writes <out_dir>/<id>.json per image. Desktop CPU timings (NOT phone).
"""
from __future__ import annotations

import json
import sys
import time
from pathlib import Path

import cv2
import numpy as np
import onnxruntime as ort
from PIL import Image

CFGS = ("lcnet100", "fastvit_t8")
HEAT_T = 0.3


def preprocess(bgr: np.ndarray) -> np.ndarray:
    small = cv2.resize(bgr, (256, 256), interpolation=cv2.INTER_LINEAR)
    return (small.transpose(2, 0, 1)[None].astype(np.float32)) / 255.0


def corner_from_heat(hm128: np.ndarray, w: int, h: int):
    """(x, y, max_heat, npix) or None when no contour (faithful port)."""
    mx = float(hm128.max())
    up = cv2.resize(hm128, (w, h), interpolation=cv2.INTER_LINEAR)
    up[up < HEAT_T] = 0
    u8 = np.uint8(up * 255)
    _, bw = cv2.threshold(u8, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    contours, _ = cv2.findContours(bw, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    contours = [c for c in contours if c.shape[0] > 1]
    if not contours:
        return None
    areas = [float(cv2.contourArea(c)) for c in contours]
    best = contours[int(np.argmax(areas))]
    m = cv2.moments(best)
    if abs(float(m["m00"])) < 1e-9:
        return None
    npix = int((bw > 0).sum())
    return (float(m["m10"] / (m["m00"] + 1e-5)),
            float(m["m01"] / (m["m00"] + 1e-5)), mx, npix)


def parse_args(argv: list[str]):
    """Split options from positionals. Supports --cfg X and --cfg=X."""
    cfg = "lcnet100"
    pos: list[str] = []
    i = 0
    while i < len(argv):
        a = argv[i]
        if a.startswith("--cfg="):
            cfg = a.split("=", 1)[1]
        elif a == "--cfg":
            if i + 1 >= len(argv):
                return None, f"--cfg needs a value (one of {CFGS})"
            cfg = argv[i + 1]
            i += 1
        elif a.startswith("--"):
            return None, f"unknown option {a}"
        else:
            pos.append(a)
        i += 1
    if cfg not in CFGS:
        return None, f"unknown cfg {cfg} (one of {CFGS})"
    if len(pos) < 3:
        return None, "usage: run_docaligner.py <models_dir> <images_dir> <out_dir> [--cfg lcnet100|fastvit_t8]"
    return (cfg, pos[0], pos[1], pos[2]), ""


def main() -> int:
    parsed, err = parse_args(sys.argv[1:])
    if parsed is None:
        print(err)
        return 2
    cfg, models, imgdir, outdir = parsed[0], Path(parsed[1]), Path(parsed[2]), Path(parsed[3])
    outdir.mkdir(parents=True, exist_ok=True)
    so = ort.SessionOptions()
    so.log_severity_level = 3
    paths = {"lcnet100": "lcnet100_h_e_bifpn_256_fp32.onnx",
             "fastvit_t8": "fastvit_t8_h_e_bifpn_256_fp32.onnx"}
    sess = ort.InferenceSession(str(models / "docaligner" / paths[cfg]),
                                so, providers=["CPUExecutionProvider"])
    metas = sorted(imgdir.glob("*.json"))
    print(f"{len(metas)} images cfg={cfg}")
    for mi, mf in enumerate(metas):
        meta = json.loads(mf.read_text())
        t_all = time.perf_counter()
        rgb = np.array(Image.open(str(imgdir / meta["image"])).convert("RGB"))
        H, W = rgb.shape[:2]
        bgr = cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR)
        t0 = time.perf_counter()
        inp = preprocess(bgr)
        t_pre = (time.perf_counter() - t0) * 1000
        t0 = time.perf_counter()
        heat = sess.run(["heatmap"], {"img": inp})[0][0]
        t_inf = (time.perf_counter() - t0) * 1000
        t0 = time.perf_counter()
        corners = [corner_from_heat(heat[c], W, H) for c in range(4)]
        t_post = (time.perf_counter() - t0) * 1000
        ok = all(c is not None for c in corners)
        out = {
            "id": meta["id"],
            "cfg": cfg,
            "quad": ([[round(c[0], 1), round(c[1], 1)] for c in corners]
                     if ok else None),
            "n_corners": sum(c is not None for c in corners),
            "corner_maxheat": [round(c[2], 4) if c else 0.0 for c in corners],
            "corner_npix": [c[3] if c else 0 for c in corners],
            "proxy_conf": (round(min(c[2] for c in corners), 4) if ok else 0.0),
            "heat_stats": {"min": round(float(heat.min()), 4),
                           "max": round(float(heat.max()), 4),
                           "mean": round(float(heat.mean()), 5)},
            "timings_ms": {"pre": round(t_pre, 1), "inf": round(t_inf, 1),
                           "post": round(t_post, 1),
                           "total": round((time.perf_counter() - t_all) * 1000, 1)},
        }
        (outdir / f"{meta['id']}.json").write_text(json.dumps(out))
        if (mi + 1) % 20 == 0:
            print(f"  {mi + 1}/{len(metas)}")
    print(f"wrote {len(metas)} to {outdir}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
