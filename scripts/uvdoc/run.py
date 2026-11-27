#!/usr/bin/env python3
"""UVDoc dewarp runner: faithful PaddleX TextImageUnwarping port (EVALUATION only).

Faithful to paddlex 3.7.2
``paddlex/inference/models/image_unwarping/predictor.py`` (WarpRunnerPredictor)
and ``modeling/uvdoc.py`` (UVDocNet.forward), Apache-2.0:

  pre:  BGR uint8 HWC -> float32 * (1/255) [mean=0, std=1] -> CHW -> batch.
        NO resize: the net interpolates internally to upsample_size [712, 488]
        (H, W portrait working resolution) and upsamples the predicted
        backward map back to the FULL input resolution before grid_sample.
  model: output ``fetch_name_0`` is the RECTIFIED image itself (NCHW float32
        in [0, 1]), NOT a sampling grid. Full-resolution resampling is
        therefore automatic; feeding a larger crop yields a larger output.
        (The "upsample the grid and remap" step in the task brief is already
        inside the exported graph: bm_up = interpolate(bm, (h_ori, w_ori)).)
  post: DocTrPostProcess: squeeze(0) -> HWC -> *255 -> BGR2RGB -> uint8.
        grid_sample pads out-of-bounds with zeros (black wedges possible).

S6: inputs are only read; outputs are derived PNGs under an out dir in /tmp.
Never touches the originals.

Usage: python3 -I run.py <models_dir> <eval_dir> <out_dir>
       [--quad gt|classic] [--max-side 1600] [--ids a,b,c] [--threads 2]
<eval_dir> holds <id>.png + <id>.json sidecars (capturas_eval/field50_eval/
hist_real/real_eval layout). --quad classic reads the production quad from
<eval_dir>/classic/<id>.json ("quad" key, EvalHarnessTest output).
"""
from __future__ import annotations

import hashlib
import json
import sys
import time
from pathlib import Path

import cv2
import numpy as np

try:
    import onnxruntime as ort
except ImportError:  # pragma: no cover
    ort = None


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def warp_quad(bgr: np.ndarray, quad, max_side: int = 0) -> np.ndarray:
    """Perspective-warp the quad to a rectangle (cv2 INTER_LINEAR)."""
    q = np.array(quad, np.float32)
    e01 = float(np.linalg.norm(q[1] - q[0]))
    e12 = float(np.linalg.norm(q[2] - q[1]))
    e23 = float(np.linalg.norm(q[3] - q[2]))
    e30 = float(np.linalg.norm(q[0] - q[3]))
    w = int(round(max((e01 + e23) / 2, 1)))
    h = int(round(max((e12 + e30) / 2, 1)))
    if max_side and max(w, h) > max_side:
        s = max_side / max(w, h)
        w, h = int(round(w * s)), int(round(h * s))
    m = cv2.getPerspectiveTransform(
        q, np.array([[0, 0], [w, 0], [w, h], [0, h]], np.float32))
    return cv2.warpPerspective(bgr, m, (w, h), flags=cv2.INTER_LINEAR)


def uvdoc_pre(bgr_crop: np.ndarray) -> np.ndarray:
    """PaddleX WarpRunnerPredictor pre: BGR/255 -> CHW -> batch, no resize."""
    return (bgr_crop.astype(np.float32) / 255.0).transpose(2, 0, 1)[None]


def uvdoc_post(net_out: np.ndarray) -> np.ndarray:
    """PaddleX DocTrPostProcess: squeeze -> HWC -> *255 -> BGR2RGB -> uint8."""
    im = net_out[0].transpose(1, 2, 0) * 255.0
    return im[:, :, ::-1].astype("uint8", copy=False)


def main() -> int:
    args = sys.argv[1:]
    if len(args) < 3:
        print(__doc__)
        return 2
    models, evdir, outdir = Path(args[0]), Path(args[1]), Path(args[2])
    quad_src = "gt"
    max_side = 1600
    only = None
    threads = 2
    for i, a in enumerate(args[3:]):
        if a == "--quad":
            quad_src = args[4 + i]
        elif a == "--max-side":
            max_side = int(args[4 + i])
        elif a == "--ids":
            only = set(args[4 + i].split(","))
        elif a == "--threads":
            threads = int(args[4 + i])
    if ort is None:
        print("need onnxruntime")
        return 1
    onnx_path = models / "uvdoc" / "inference.onnx"
    if not onnx_path.exists():  # flat models dir fallback
        onnx_path = models / "inference.onnx"
    so = ort.SessionOptions()
    so.log_severity_level = 3
    so.intra_op_num_threads = threads
    sess = ort.InferenceSession(str(onnx_path), sess_options=so,
                                providers=["CPUExecutionProvider"])
    in_name = sess.get_inputs()[0].name
    manifest = {}
    mpath = models / "manifest.json"
    if mpath.exists():
        for e in json.loads(mpath.read_text()).get("models", []):
            if e["id"] == "uvdoc" and e["file"].endswith(".onnx"):
                manifest = e
    outdir.mkdir(parents=True, exist_ok=True)
    metas = sorted(evdir.glob("images/*.json"))
    if only:
        metas = [m for m in metas if m.stem in only]
    print(f"{len(metas)} images quad={quad_src} max_side={max_side or 'native'} "
          f"model={manifest.get('revision', '?')[:7]} sha={manifest.get('sha256', '?')[:12]}")
    n_ok = n_skip = 0
    t_all = time.perf_counter()
    for mi, mf in enumerate(metas):
        meta = json.loads(mf.read_text())
        iid = meta["id"]
        quad = meta["corners"]
        if quad_src == "classic":
            cf = evdir / "classic" / f"{iid}.json"
            cmeta = json.loads(cf.read_text()) if cf.exists() else {}
            quad = cmeta.get("quad")  # None when the classic pass abstained
            if not quad:
                (outdir / f"{iid}.json").write_text(json.dumps({
                    "id": iid, "quad_source": quad_src,
                    "skipped": "no production quad", "flags": meta.get("flags", [])}))
                n_skip += 1
                continue
        img_path = evdir / "images" / meta["image"]
        bgr = cv2.imread(str(img_path), cv2.IMREAD_COLOR)
        if bgr is None:
            print(f"  {iid}: unreadable {img_path}")
            n_skip += 1
            continue
        t0 = time.perf_counter()
        crop = warp_quad(bgr, quad, max_side)
        t_warp = (time.perf_counter() - t0) * 1000
        # cv2.imread is already BGR, matching PaddleX ReadImage(format="BGR").
        x = uvdoc_pre(crop)
        t0 = time.perf_counter()
        y = sess.run(None, {in_name: x})[0]
        t_inf = (time.perf_counter() - t0) * 1000
        t0 = time.perf_counter()
        out = uvdoc_post(y)  # RGB uint8, PaddleX-faithful
        t_post = (time.perf_counter() - t0) * 1000
        # cv2.imwrite expects BGR: convert back for disk only.
        cv2.imwrite(str(outdir / f"{iid}_dewarped.png"),
                    cv2.cvtColor(out, cv2.COLOR_RGB2BGR))
        cv2.imwrite(str(outdir / f"{iid}_warp.png"), crop)
        (outdir / f"{iid}.json").write_text(json.dumps({
            "id": iid,
            "quad_source": quad_src,
            "flags": meta.get("flags", []),
            "warp_w": int(crop.shape[1]),
            "warp_h": int(crop.shape[0]),
            "out_min": float(y.min()),
            "out_max": float(y.max()),
            "model": {"id": "uvdoc", "revision": manifest.get("revision"),
                      "sha256": manifest.get("sha256")},
            "timings_ms": {"warp": round(t_warp, 1), "infer": round(t_inf, 1),
                           "post": round(t_post, 1)},
        }))
        n_ok += 1
        if (mi + 1) % 20 == 0:
            print(f"  {mi + 1}/{len(metas)}")
    print(f"done {n_ok} ok {n_skip} skip in {time.perf_counter() - t_all:.0f}s -> {outdir}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
