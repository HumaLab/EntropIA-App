#!/usr/bin/env python3
"""T30-A5: grid map-back (method A) for margin2 variants.

Rebuilds the variant input exactly as margin2_run.py, runs uvdoc_grid.onnx,
finds where the ORIGINAL page border lands in the dewarped output
(inside-nodes bbox -> crop -> resize to V0 size).

Usage: python3 -I margin2_grid.py <variant> [--ids s/i,...] [--threads 8]
Writes /tmp/entropia-ml/t30/runs_margin2/_work/<variant>_grid/...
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
from margin_grid import inside_convex_quad, norm_pts  # noqa: E402
from margin2_run import (MAX_SIDE, ROT, ROT_FIX, apply_rot_fix,  # noqa: E402
                         expand_noclamp, paper_color, rot_pt, warp_quad_ex)
from upright_run import load_items  # noqa: E402

try:
    import onnxruntime as ort
except ImportError:  # pragma: no cover
    ort = None

V0 = Path("/tmp/entropia-ml/t30/runs_upright")
WORK = Path("/tmp/entropia-ml/t30/runs_margin2/_work")
GRID_ONNX = Path("/tmp/entropia-ml/t30/uvdoc_grid.onnx")


def variant_input(bgr, it, variant, v0_meta):
    W0, H0 = int(v0_meta["warp_w"]), int(v0_meta["warp_h"])
    rot = it["rotation"]
    if variant.startswith("v3_"):
        m = float(variant.split("_paper")[1]) / 100.0
        paper = paper_color(bgr, it["corners"])
        qx, info = expand_noclamp(it["corners"], m)
        q = np.array(qx, np.float32)
        e01 = float(np.linalg.norm(q[1] - q[0]))
        e12 = float(np.linalg.norm(q[2] - q[1]))
        e23 = float(np.linalg.norm(q[3] - q[2]))
        e30 = float(np.linalg.norm(q[0] - q[3]))
        w = int(round(max((e01 + e23) / 2, 1)))
        h = int(round(max((e12 + e30) / 2, 1)))
        if MAX_SIDE and max(w, h) > MAX_SIDE:
            s = MAX_SIDE / max(w, h)
            w, h = int(round(w * s)), int(round(h * s))
        M1 = cv2.getPerspectiveTransform(
            q, np.array([[0, 0], [w, 0], [w, h], [0, h]], np.float32))
        up1 = cv2.warpPerspective(bgr, M1, (w, h), flags=cv2.INTER_LINEAR,
                                  borderMode=cv2.BORDER_CONSTANT,
                                  borderValue=paper)
        P = cv2.perspectiveTransform(
            np.array(it["corners"], np.float32).reshape(4, 1, 2), M1
        ).reshape(4, 2)
        code = ROT[rot]
        up1 = cv2.rotate(up1, code) if code is not None else up1
        P = np.array([rot_pt(x, y, w, h, rot) for x, y in P], np.float32)
        return up1, P, info
    m = float(variant.split("_paper")[1]) / 100.0
    paper = paper_color(bgr, it["corners"])
    tight, _, _ = warp_quad_ex(bgr, it["corners"], MAX_SIDE)
    code = ROT[rot]
    up0 = cv2.rotate(tight, code) if code is not None else tight
    px, py = int(round(m * W0)), int(round(m * H0))
    padded = cv2.copyMakeBorder(up0, py, py, px, px,
                                cv2.BORDER_CONSTANT, value=paper)
    P = np.array([[px, py], [px + W0, py], [px + W0, py + H0], [px, py + H0]],
                 np.float32)
    return padded, P, {"pad_x": px, "pad_y": py}


def grid_crop(dew_bgr, fmap, page_px, W0, H0):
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
    variant = sys.argv[1] if len(sys.argv) > 1 else "v3_paper10"
    sets = ["agn1912_eval", "agn1915_eval", "agn1917_eval", "agn1918_eval",
            "capturas_eval", "agn1919_eval"]
    threads = 8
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
    items = [apply_rot_fix(it) for it in load_items(sets)]
    if only:
        items = [it for it in items
                 if f"{it['set'][:-5]}/{it['id']}" in only]
    outdir_base = WORK / f"{variant}_grid"
    n_ok, n_fallback = 0, 0
    t_all = time.perf_counter()
    for mi, it in enumerate(items):
        short = it["set"][:-5]
        bgr = cv2.imread(it["png"], cv2.IMREAD_COLOR)
        if bgr is None:
            continue
        v0_meta = json.load(open(V0 / short / f"{it['id']}.json"))
        # Same rotation-class rule as margin2_run (ROT_FIX may swap dims).
        _, _, (Wt, Hh) = warp_quad_ex(bgr, it["corners"], MAX_SIDE)
        if it["rotation"] in (90, 270):
            W0, H0 = Hh, Wt
        else:
            W0, H0 = Wt, Hh
        v0_meta = dict(v0_meta, warp_w=W0, warp_h=H0)
        up, P, info = variant_input(bgr, it, variant, v0_meta)
        x = uvdoc_pre(up)
        y = sess.run(out_names, {in_name: x})
        grid_img = cv2.cvtColor(uvdoc_post(np.asarray(y[0])),
                                cv2.COLOR_RGB2BGR)
        fmap = np.asarray(y[2])[0]
        crop, ginfo = grid_crop(grid_img, fmap, P, W0, H0)
        outdir = outdir_base / short
        outdir.mkdir(parents=True, exist_ok=True)
        if crop is None:
            n_fallback += 1
            twin = WORK / variant / short / f"{it['id']}_dewarped.png"
            if twin.exists():
                cv2.imwrite(str(outdir / f"{it['id']}_dewarped.png"),
                            cv2.imread(str(twin)))
            continue
        cv2.imwrite(str(outdir / f"{it['id']}_dewarped.png"), crop)
        (outdir / f"{it['id']}.json").write_text(json.dumps({
            "id": it["id"], "variant": variant, "rotation": it["rotation"],
            "bbox": ginfo.get("bbox"), "frac": ginfo.get("frac")}))
        n_ok += 1
        if (mi + 1) % 10 == 0:
            print(f"  {mi + 1}/{len(items)}", flush=True)
    print(f"done {n_ok} ok {n_fallback} fallback in "
          f"{time.perf_counter() - t_all:.0f}s", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
