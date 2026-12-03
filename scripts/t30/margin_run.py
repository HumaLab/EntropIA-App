#!/usr/bin/env python3
"""T30-A4: margin variants for UVDoc edge-loss (research only, no app code).

Hypothesis (L67): UVDoc expects to see the page border; fed a tight crop it
treats inner content as border and stretches it out -> edge content lost.
Give it context around the page and map back to the page extent.

Per photo (same GT quad + rotation as upright_run.py):
  V1 v1_m03/06/10: push each GT corner outward from the quad centroid by
      m% of the quad diagonal (clamped to the image), warp, rotate, UVDoc,
      then map back with the EXACT geometric inset (method B: original
      corners mapped through the expanded warp homography, perspective
      rectified to the V0 upright size). No extra inference needed.
  V2 v2_rep06/10, v2_gray06/10: pad the tight upright warp with m% border
      per side (replicate edge / neutral gray 127), UVDoc, crop centre.
      Exact central crop (method B). Grid-based map-back (method A) is done
      separately for the best variant only (margin_grid.py).

Outputs: /tmp/entropia-ml/t30/runs_margin/_work/<variant>/<short>/
         <stem>_dewarped.png + .json (params, clamp, timings).

Usage: python3 -I margin_run.py --sets agn1918_eval --variants v1_m06 [--threads 2]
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
from upright_run import MAX_SIDE, ROT, SET2ANN, load_items  # noqa: E402

try:
    import onnxruntime as ort
except ImportError:  # pragma: no cover
    ort = None

ANOT = Path("/tmp/entropia-ml/anotar")
V0 = Path("/tmp/entropia-ml/t30/runs_upright")
WORK = Path("/tmp/entropia-ml/t30/runs_margin/_work")

VARIANTS = ["v1_m03", "v1_m06", "v1_m10",
            "v2_rep06", "v2_rep10", "v2_gray06", "v2_gray10"]


def warp_quad_ex(bgr, quad, max_side=0):
    """warp_quad + homography + size (same math as scripts/uvdoc/run.py)."""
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
    return cv2.warpPerspective(bgr, m, (w, h), flags=cv2.INTER_LINEAR), m, (w, h)


def expand_quad(corners, m, img_w, img_h):
    """Push each corner outward from centroid by m*diag. Returns quad, info."""
    q = np.array(corners, np.float64)
    c = q.mean(0)
    d = (np.linalg.norm(q[0] - q[2]) + np.linalg.norm(q[1] - q[3])) / 2.0
    out = []
    maxclip = 0.0
    for p in q:
        v = p - c
        n = np.linalg.norm(v)
        p2 = p + (v / (n + 1e-9)) * m * d
        cx = float(np.clip(p2[0], 0, img_w - 1))
        cy = float(np.clip(p2[1], 0, img_h - 1))
        maxclip = max(maxclip, abs(cx - p2[0]) + abs(cy - p2[1]))
        out.append([cx, cy])
    return out, {"diag": round(float(d), 1),
                 "push_px": round(float(m * d), 1),
                 "clamp_L1": round(float(maxclip), 1)}


def rot_pt(x, y, W, H, rot):
    if rot == 90:
        return (H - 1 - y, x)
    if rot == 180:
        return (W - 1 - x, H - 1 - y)
    if rot == 270:
        return (y, W - 1 - x)
    return (x, y)


def rot_size(W, H, rot):
    return (H, W) if rot in (90, 270) else (W, H)


def run_variant(sess, in_name, bgr, it, variant, v0_meta):
    """Returns (final_bgr_page_size, info). Raises on shape mismatch."""
    W0, H0 = int(v0_meta["warp_w"]), int(v0_meta["warp_h"])
    rot = it["rotation"]
    t = {}
    if variant.startswith("v1_"):
        m = float(variant.split("_m")[1]) / 100.0
        H_img, W_img = bgr.shape[:2]
        qx, info = expand_quad(it["corners"], m, W_img, H_img)
        t0 = time.perf_counter()
        warp1, M1, (W1, H1) = warp_quad_ex(bgr, qx, MAX_SIDE)
        P = cv2.perspectiveTransform(
            np.array(it["corners"], np.float32).reshape(4, 1, 2), M1
        ).reshape(4, 2)
        code = ROT[rot]
        up1 = cv2.rotate(warp1, code) if code is not None else warp1
        P = np.array([rot_pt(x, y, W1, H1, rot) for x, y in P], np.float32)
        t["warp"] = round((time.perf_counter() - t0) * 1000, 1)
        x = uvdoc_pre(up1)
        t0 = time.perf_counter()
        y = sess.run(None, {in_name: x})[0]
        t["infer"] = round((time.perf_counter() - t0) * 1000, 1)
        out = uvdoc_post(y)
        out = cv2.cvtColor(out, cv2.COLOR_RGB2BGR)
        # dst correspondence: V0 upright = rotate(tight warp); the tight
        # warp maps Q[i] -> C[i], so in the upright frame Q[i] sits at
        # rot(C[i]) (for rot=0 this is the plain rect; the old code used
        # the plain rect for all rotations, flipping 180s).
        Wt, Ht = (H0, W0) if rot in (90, 270) else (W0, H0)
        dst = np.array([rot_pt(x, y, Wt, Ht, rot)
                        for x, y in [(0, 0), (Wt, 0), (Wt, Ht), (0, Ht)]],
                       np.float32)
        M2 = cv2.getPerspectiveTransform(P, dst)
        final = cv2.warpPerspective(out, M2, (W0, H0), flags=cv2.INTER_LINEAR)
        info.update({"W1": W1, "H1": H1, "mapback": "geometric-inset"})
        return final, info, t
    # V2: pad the tight upright warp
    m = int(variant[-2:]) / 100.0
    mode = "v2_rep" if "_rep" in variant else "v2_gray"
    t0 = time.perf_counter()
    tight, _, (Wt, Ht) = warp_quad_ex(bgr, it["corners"], MAX_SIDE)
    code = ROT[rot]
    up0 = cv2.rotate(tight, code) if code is not None else tight
    assert (up0.shape[1], up0.shape[0]) == (W0, H0), \
        f"tight {up0.shape} != V0 {(W0, H0)}"
    px, py = int(round(m * W0)), int(round(m * H0))
    if mode == "v2_rep":
        padded = cv2.copyMakeBorder(up0, py, py, px, px, cv2.BORDER_REPLICATE)
    else:
        padded = cv2.copyMakeBorder(up0, py, py, px, px,
                                    cv2.BORDER_CONSTANT, value=(127,) * 3)
    t["warp"] = round((time.perf_counter() - t0) * 1000, 1)
    x = uvdoc_pre(padded)
    t0 = time.perf_counter()
    y = sess.run(None, {in_name: x})[0]
    t["infer"] = round((time.perf_counter() - t0) * 1000, 1)
    out = uvdoc_post(y)
    out = cv2.cvtColor(out, cv2.COLOR_RGB2BGR)
    final = out[py:py + H0, px:px + W0]
    assert final.shape[:2] == (H0, W0), f"crop {final.shape} != {(H0, W0)}"
    return final, {"pad_x": px, "pad_y": py, "mode": mode,
                   "mapback": "central-crop"}, t


def main() -> int:
    if ort is None:
        print("need onnxruntime")
        return 1
    sets = ["agn1912_eval", "agn1915_eval", "agn1917_eval", "agn1918_eval",
            "capturas_eval", "agn1919_eval"]
    variants = list(VARIANTS)
    threads = 2
    for i, a in enumerate(sys.argv[1:]):
        if a == "--sets":
            sets = sys.argv[2 + i].split(",")
        elif a == "--variants":
            variants = sys.argv[2 + i].split(",")
        elif a == "--threads":
            threads = int(sys.argv[2 + i])
    models = Path("/tmp/entropia-ml/models_v4")
    onnx_path = models / "uvdoc" / "inference.onnx"
    manifest = {}
    for e in json.load(open(models / "manifest.json")).get("models", []):
        if e["id"] == "uvdoc" and e["file"].endswith(".onnx"):
            manifest = e
    so = ort.SessionOptions()
    so.log_severity_level = 3
    so.intra_op_num_threads = threads
    sess = ort.InferenceSession(str(onnx_path), sess_options=so,
                                providers=["CPUExecutionProvider"])
    in_name = sess.get_inputs()[0].name
    items = load_items(sets)
    print(f"{len(items)} photos sets={sets} variants={variants}", flush=True)
    n_ok = n_skip = 0
    t_all = time.perf_counter()
    for mi, it in enumerate(items):
        short = it["set"][:-5]
        bgr = cv2.imread(it["png"], cv2.IMREAD_COLOR)
        if bgr is None:
            print(f"  {it['id']}: unreadable")
            n_skip += 1
            continue
        sj = V0 / short / f"{it['id']}.json"
        if not sj.exists():
            print(f"  {it['id']}: no V0 sidecar")
            n_skip += 1
            continue
        v0_meta = json.load(open(sj))
        for variant in variants:
            outdir = WORK / variant / short
            outdir.mkdir(parents=True, exist_ok=True)
            try:
                final, info, t = run_variant(sess, in_name, bgr, it,
                                             variant, v0_meta)
            except AssertionError as e:
                print(f"  {it['id']}/{variant}: SHAPE {e}")
                n_skip += 1
                continue
            cv2.imwrite(str(outdir / f"{it['id']}_dewarped.png"), final)
            (outdir / f"{it['id']}.json").write_text(json.dumps({
                "id": it["id"], "variant": variant, "rotation": rot
                if (rot := it["rotation"]) is not None else 0,
                "warp_w": final.shape[1], "warp_h": final.shape[0],
                "info": info, "timings_ms": t,
                "model": {"id": "uvdoc", "revision": manifest.get("revision"),
                          "sha256": manifest.get("sha256")},
            }))
            n_ok += 1
        if (mi + 1) % 10 == 0:
            print(f"  {mi + 1}/{len(items)}", flush=True)
    print(f"done {n_ok} ok {n_skip} skip in "
          f"{time.perf_counter() - t_all:.0f}s -> {WORK}", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
