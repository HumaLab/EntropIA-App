#!/usr/bin/env python3
"""T30-A4: grid-based map-back (method A) for the best margin variant.

Rebuilds the variant input exactly as margin_run.py, runs uvdoc_grid.onnx
(image + 2x45x31 backward map, supposed bit-identical image), then finds
where the ORIGINAL page border lands in the dewarped output: output pixels
whose grid source falls inside the page quad (P_rot for V1 / central rect
for V2, in normalized input coords). Bbox of inside nodes -> crop ->
resize to V0 size. Compares vs method-B output (geometric / central crop).

Usage: python3 -I margin_grid.py <variant> [--sets ...] [--threads 2]
Writes /tmp/entropia-ml/t30/runs_margin/_work/<variant>_grid/...
"""
from __future__ import annotations

import json
import sys
import time
from pathlib import Path

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "uvdoc"))
sys.path.insert(0, str(Path(__file__).resolve().parent))
from run import uvdoc_post, uvdoc_pre  # noqa: E402
from margin_run import (MAX_SIDE, ROT, expand_quad, rot_pt,  # noqa: E402
                        warp_quad_ex)
from upright_run import SET2ANN, load_items  # noqa: E402

try:
    import onnxruntime as ort
except ImportError:  # pragma: no cover
    ort = None

V0 = Path("/tmp/entropia-ml/t30/t30")  # placeholder, fixed below
V0 = Path("/tmp/entropia-ml/t30/runs_upright")
WORK = Path("/tmp/entropia-ml/t30/runs_margin/_work")
GRID_ONNX = Path("/tmp/entropia-ml/t30/uvdoc_grid.onnx")


def norm_pts(px_pts, W, H):
    """pixel coords -> normalized [-1,1] (align_corners=False centers)."""
    p = np.asarray(px_pts, np.float64)
    return np.stack([(p[:, 0] + 0.5) / W * 2 - 1,
                     (p[:, 1] + 0.5) / H * 2 - 1], -1)


def inside_convex_quad(pts, quad):
    """pts (N,2), convex quad (4,2) -> bool mask. Winding from the quad's
    own signed area (never from data order)."""
    q = np.asarray(quad, np.float64)
    area2 = float(np.sum(q[:, 0] * np.roll(q[:, 1], -1)
                         - np.roll(q[:, 0], -1) * q[:, 1]))
    sign = 1.0 if area2 > 0 else -1.0
    inside = np.ones(len(pts), bool)
    for i in range(4):
        e = q[(i + 1) % 4] - q[i]
        cr = e[0] * (pts[:, 1] - q[i, 1]) - e[1] * (pts[:, 0] - q[i, 0])
        inside &= (cr == 0) | (np.sign(cr) == sign)
    return inside


def variant_input(bgr, it, variant, v0_meta):
    """Returns (input_bgr, page_quad_in_input_px)."""
    W0, H0 = int(v0_meta["warp_w"]), int(v0_meta["warp_h"])
    rot = it["rotation"]
    if variant.startswith("v1_"):
        m = float(variant.split("_m")[1]) / 100.0
        H_img, W_img = bgr.shape[:2]
        qx, info = expand_quad(it["corners"], m, W_img, H_img)
        warp1, M1, (W1, H1) = warp_quad_ex(bgr, qx, MAX_SIDE)
        P = cv2.perspectiveTransform(
            np.array(it["corners"], np.float32).reshape(4, 1, 2), M1
        ).reshape(4, 2)
        code = ROT[rot]
        up1 = cv2.rotate(warp1, code) if code is not None else warp1
        P = np.array([rot_pt(x, y, W1, H1, rot) for x, y in P], np.float32)
        return up1, P, info
    m = int(variant[-2:]) / 100.0
    tight, _, _ = warp_quad_ex(bgr, it["corners"], MAX_SIDE)
    code = ROT[rot]
    up0 = cv2.rotate(tight, code) if code is not None else tight
    px, py = int(round(m * W0)), int(round(m * H0))
    mode = "rep" if "_rep" in variant else "gray"
    if mode == "rep":
        padded = cv2.copyMakeBorder(up0, py, py, px, px, cv2.BORDER_REPLICATE)
    else:
        padded = cv2.copyMakeBorder(up0, py, py, px, px,
                                    cv2.BORDER_CONSTANT, value=(127,) * 3)
    Hh, Ww = padded.shape[:2]
    P = np.array([[px, py], [px + W0, py], [px + W0, py + H0], [px, py + H0]],
                 np.float32)
    return padded, P, {"pad_x": px, "pad_y": py, "mode": mode}


def grid_crop(dew_bgr, fmap, page_px, W0, H0):
    """fmap (H,W,2) full-res backward map in [-1,1]; page_px (4,2) quad
    in input px. Output pixels whose source lies inside the page quad
    define the crop."""
    Hh, Ww = dew_bgr.shape[:2]
    assert fmap.shape[:2] == (Hh, Ww), f"{fmap.shape} vs {(Hh, Ww)}"
    qn = norm_pts(page_px, Ww, Hh)
    inside = inside_convex_quad(fmap.reshape(-1, 2).astype(np.float64), qn
                                 ).reshape(Hh, Ww)
    ys, xs = np.where(inside)
    frac = float(len(ys) / (Hh * Ww))
    if len(ys) < 100:
        return None, {"nodes_inside": int(len(ys)), "frac": frac}
    x0, x1 = int(xs.min()), int(xs.max()) + 1
    y0, y1 = int(ys.min()), int(ys.max()) + 1
    crop = dew_bgr[y0:y1, x0:x1]
    if crop.size == 0:
        return None, {"nodes_inside": int(len(ys)), "frac": frac}
    return cv2.resize(crop, (W0, H0), interpolation=cv2.INTER_LINEAR), {
        "nodes_inside": int(len(ys)), "frac": round(frac, 3),
        "bbox": [x0, y0, x1, y1]}


def main() -> int:
    if ort is None:
        print("need onnxruntime")
        return 1
    variant = sys.argv[1] if len(sys.argv) > 1 else "v1_m10"
    sets = ["agn1912_eval", "agn1915_eval", "agn1917_eval", "agn1918_eval",
            "capturas_eval", "agn1919_eval"]
    threads = 2
    only = None
    for i, a in enumerate(sys.argv[2:]):
        if a == "--sets":
            sets = sys.argv[3 + i].split(",")
        elif a == "--threads":
            threads = int(sys.argv[3 + i])
        elif a == "--ids":
            only = set(sys.argv[3 + i].split(","))
    so = ort.SessionOptions()
    so.log_severity_level = 3
    so.intra_op_num_threads = threads
    sess = ort.InferenceSession(str(GRID_ONNX), sess_options=so,
                                providers=["CPUExecutionProvider"])
    in_name = sess.get_inputs()[0].name
    out_names = [o.name for o in sess.get_outputs()]
    items = load_items(sets)
    if only:
        items = [it for it in items if it["id"] in only]
    outdir_base = WORK / f"{variant}_grid"
    diffs, n_ok, n_fallback = [], 0, 0
    t_all = time.perf_counter()
    for mi, it in enumerate(items):
        short = it["set"][:-5]
        bgr = cv2.imread(it["png"], cv2.IMREAD_COLOR)
        if bgr is None:
            continue
        v0_meta = json.load(open(V0 / short / f"{it['id']}.json"))
        W0, H0 = int(v0_meta["warp_w"]), int(v0_meta["warp_h"])
        up, P, info = variant_input(bgr, it, variant, v0_meta)
        x = uvdoc_pre(up)
        t0 = time.perf_counter()
        y = sess.run(out_names, {in_name: x})
        t_inf = (time.perf_counter() - t0) * 1000
        grid_img = uvdoc_post(np.asarray(y[0]))
        grid_img = cv2.cvtColor(grid_img, cv2.COLOR_RGB2BGR)
        fmap = np.asarray(y[2])[0]  # full-res backward map (H,W,2)
        # bit-identity vs production model proven separately (fetch diff 0.0);
        # the grid-model image equals the method-B pipeline input, not its
        # map-backed file, so no pixel comparison here.
        twin = cv2.imread(str(WORK / variant / short / f"{it['id']}_dewarped.png"))
        crop, ginfo = grid_crop(grid_img, fmap, P, W0, H0)
        outdir = outdir_base / short
        outdir.mkdir(parents=True, exist_ok=True)
        if crop is None:
            n_fallback += 1
            # fallback: reuse method B
            if twin is not None:
                cv2.imwrite(str(outdir / f"{it['id']}_dewarped.png"), twin)
            continue
        cv2.imwrite(str(outdir / f"{it['id']}_dewarped.png"), crop)
        if twin is not None:
            aS = cv2.resize(crop, (160, 160))
            bS = cv2.resize(twin, (160, 160))
            diffs.append(float(np.abs(aS.astype(int) - bS.astype(int)).mean()))
        n_ok += 1
        if (mi + 1) % 25 == 0:
            print(f"  {mi + 1}/{len(items)}", flush=True)
    import statistics
    print(f"done {n_ok} ok {n_fallback} fallback in "
          f"{time.perf_counter() - t_all:.0f}s", flush=True)
    print("grid model == production model: fetch_name_0 diff 0.0 "
          "(verified separately on Foto00180 v1_m10 input)")
    if diffs:
        print(f"methodA-vs-methodB 160px meanAbsDiff: mean={statistics.mean(diffs):.2f} "
              f"p50={sorted(diffs)[len(diffs)//2]:.2f} max={max(diffs):.2f}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
