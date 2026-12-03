#!/usr/bin/env python3
"""T30-A6: exact original-page map-back for v2_paper10 (research only, no app code).

Bug (A5, paper fill): method grid-A takes the bbox of the inside-mask over
the WHOLE dewarped output. With paper fill, UVDoc's page-border prediction
no longer sits exactly on the original page edge, so the dewarped page
lands shifted/shrunk inside the padded frame (e.g. agn1918/Foto00150: page
occupies only the top ~64%, bottom ~36% is fill; Foto00155: ~40-60px fill
band on top). The inside-mask still touches all four output borders, so the
bbox is always the full padded frame and the final keeps the fill ring:
LOOSER output, edge shadow / desk slivers kept. Rounding (int min/max + 1)
adds another pixel.

Fix (this script): inverse-grid map-back. Each dewarped pixel votes its
fmap source (when inside P = central rect in the padded input, i.e. the
unexpanded GT quad) into a page-bin grid; the averaged grid is the exact
dew remap to W0xH0. It follows residual page curl exactly, so the final
samples (almost) only inside the original quad: no fill, no outside-page
area. UVDoc still sees the 10% paper context, so the edge-content benefit
is kept.

Frozen variant: v2_paper10 + inverse-grid (rotation fixes
agn1918/Foto00167->180, agn1919/Foto00180->180).

Usage: python3 -I margin2_fix.py --ids agn1918/Foto00155,... [--out DIR]
       python3 -I margin2_fix.py --all --warps --out /tmp/.../runs_final
       [--threads 8] [--no-save] [--sheet /tmp/.../sheet.jpg]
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
from margin2_run import MAX_SIDE, ROT, ROT_FIX, apply_rot_fix  # noqa: E402
from margin2_run import paper_color, warp_quad_ex  # noqa: E402
from margin_grid import inside_convex_quad  # noqa: E402
from upright_run import load_items  # noqa: E402

try:
    import onnxruntime as ort
except ImportError:  # pragma: no cover
    ort = None

T30 = Path("/tmp/entropia-ml/t30")
GRID_ONNX = T30 / "uvdoc_grid.onnx"
M = 0.10  # 10% paper context per side


def build_padded(bgr, it):
    """Tight GT-quad warp -> upright -> 10% paper pad. Returns
    (padded, P(4,2) original-page rect in padded px, (W0,H0), paper)."""
    rot = it["rotation"]
    tight, _, (Wt, Hh) = warp_quad_ex(bgr, it["corners"], MAX_SIDE)
    W0, H0 = (Hh, Wt) if rot in (90, 270) else (Wt, Hh)
    code = ROT[rot]
    up0 = cv2.rotate(tight, code) if code is not None else tight
    assert (up0.shape[1], up0.shape[0]) == (W0, H0), \
        f"tight {up0.shape} != V0 {(W0, H0)}"
    paper = paper_color(bgr, it["corners"])
    px, py = int(round(M * W0)), int(round(M * H0))
    padded = cv2.copyMakeBorder(up0, py, py, px, px,
                                cv2.BORDER_CONSTANT, value=paper)
    P = np.array([[px, py], [px + W0, py], [px + W0, py + H0], [px, py + H0]],
                 np.float64)
    return padded, P, (W0, H0), paper, up0


def invert_grid(fmap, P, Ww, Hh, W0, H0):
    """Forward-splat inverse: for each dew pixel, its fmap source inside P
    votes its dew coords into the spanned page-bin grid; the averaged grid
    (holes inpainted) upsampled to W0xH0 is the dew remap. Follows residual
    page curl exactly: no fill, no page cut. Returns (mapx, mapy, info)."""
    sx = (fmap[..., 0] + 1) / 2 * Ww - 0.5
    sy = (fmap[..., 1] + 1) / 2 * Hh - 0.5
    GW, GH = max(8, W0 // 4), max(8, H0 // 4)
    gx = np.round((sx - P[0][0]) / W0 * (GW - 1)).astype(np.int64)
    gy = np.round((sy - P[0][1]) / H0 * (GH - 1)).astype(np.int64)
    valid = (gx >= 0) & (gx < GW) & (gy >= 0) & (gy < GH)
    sumx = np.zeros((GH, GW))
    sumy = np.zeros((GH, GW))
    cnt = np.zeros((GH, GW))
    Y, X = np.mgrid[0:Hh, 0:Ww]
    np.add.at(sumx, (gy[valid], gx[valid]), X[valid])
    np.add.at(sumy, (gy[valid], gx[valid]), Y[valid])
    np.add.at(cnt, (gy[valid], gx[valid]), 1)
    hole_frac = float((cnt == 0).mean())
    avgx = sumx / np.maximum(cnt, 1)
    avgy = sumy / np.maximum(cnt, 1)
    hole = (cnt == 0).astype(np.uint8) * 255
    if hole.any():
        avgx = cv2.inpaint(avgx.astype(np.float32), hole, 4,
                           cv2.INPAINT_TELEA).astype(np.float64)
        avgy = cv2.inpaint(avgy.astype(np.float32), hole, 4,
                           cv2.INPAINT_TELEA).astype(np.float64)
    mapx = cv2.resize(avgx.astype(np.float32), (W0, H0),
                       interpolation=cv2.INTER_LINEAR)
    mapy = cv2.resize(avgy.astype(np.float32), (W0, H0),
                       interpolation=cv2.INTER_LINEAR)
    return mapx, mapy, {"valid_frac": round(float(valid.mean()), 4),
                         "hole_frac": round(hole_frac, 4),
                         "grid_wh": [GW, GH]}


def quad_area(q):
    q = np.asarray(q, np.float64)
    return abs(float(np.sum(q[:, 0] * np.roll(q[:, 1], -1)
                            - np.roll(q[:, 0], -1) * q[:, 1])) / 2)


def sane_quad(Q, W, H, W0, H0):
    if np.any(Q < -2) or np.any(Q[:, 0] > W + 1) or np.any(Q[:, 1] > H + 1):
        return False, "out-of-bounds"
    a = quad_area(Q)
    r = a / max(1, W0 * H0)
    if not (0.4 <= r <= 1.7):
        return False, f"area-ratio {r:.2f}"
    # convexity: consistent sign of cross products
    cr = []
    for i in range(4):
        e1 = Q[(i + 1) % 4] - Q[i]
        e2 = Q[(i + 2) % 4] - Q[(i + 1) % 4]
        cr.append(float(e1[0] * e2[1] - e1[1] * e2[0]))
    if not (all(c > 0 for c in cr) or all(c < 0 for c in cr)):
        return False, "non-convex"
    return True, "ok"


def run_fixed(sess, in_name, out_names, bgr, it):
    """Full frozen pipeline. Returns (final, sidecar dict)."""
    t = {}
    t0 = time.perf_counter()
    padded, P, (W0, H0), paper, up0 = build_padded(bgr, it)
    Hh, Ww = padded.shape[:2]
    t["warp"] = round((time.perf_counter() - t0) * 1000, 1)
    x = uvdoc_pre(padded)
    t0 = time.perf_counter()
    y = sess.run(out_names, {in_name: x})
    t["infer"] = round((time.perf_counter() - t0) * 1000, 1)
    t0 = time.perf_counter()
    dew = cv2.cvtColor(uvdoc_post(np.asarray(y[0])), cv2.COLOR_RGB2BGR)
    fmap = np.asarray(y[2])[0].astype(np.float64)
    assert dew.shape[:2] == (Hh, Ww) and fmap.shape[:2] == (Hh, Ww), \
        f"dew {dew.shape} fmap {fmap.shape} vs padded {(Hh, Ww)}"
    mapx, mapy, qinfo = invert_grid(fmap, P, Ww, Hh, W0, H0)
    if (qinfo["valid_frac"] < 0.5 or qinfo["hole_frac"] > 0.25
            or not np.isfinite(mapx).all()):
        # Fallback: central crop (method B). Counted, never silent.
        px, py = int(P[0][0]), int(P[0][1])
        final = dew[py:py + H0, px:px + W0]
        info = {"mapback": "central-crop-FALLBACK",
                "fallback_why": qinfo}
        remap = None
    else:
        final = cv2.remap(dew, mapx, mapy, interpolation=cv2.INTER_LINEAR,
                          borderMode=cv2.BORDER_REPLICATE)
        info = {"mapback": "inverse-grid"}
        remap = np.stack([mapx, mapy], -1)
    info.update(qinfo)
    t["post"] = round((time.perf_counter() - t0) * 1000, 1)
    side = {"rotation": it["rotation"], "warp_w": W0, "warp_h": H0,
            "pad_frac": M, "paper_bgr": [int(v) for v in paper],
            "info": info, "timings_ms": t}
    return final, up0, side, (dew, fmap, P, remap)


def outside_frac(final, map_to_dew, fmap, P, Ww, Hh):
    """Fraction of final pixels whose fmap source lies outside P.

    map_to_dew: (H0,W0,2) float32 dew coords per final pixel."""
    H0, W0 = map_to_dew.shape[:2]
    src = cv2.remap(fmap.astype(np.float32),
                    map_to_dew[..., 0], map_to_dew[..., 1],
                    interpolation=cv2.INTER_LINEAR,
                    borderMode=cv2.BORDER_REPLICATE)
    sx = (src[..., 0] + 1) / 2 * Ww - 0.5
    sy = (src[..., 1] + 1) / 2 * Hh - 0.5
    pts = np.stack([sx.ravel(), sy.ravel()], -1).astype(np.float64)
    # 0.5px tolerance so subpixel border interpolation is not "outside"
    Pe = P.copy()
    c = Pe.mean(0)
    Pe = c + (Pe - c) * np.array([(Ww - 1) / Ww, (Hh - 1) / Hh])
    inside = inside_convex_quad(pts, Pe).reshape(H0, W0)
    out = ~inside
    h, w = H0, W0
    bh, bw = max(1, int(round(0.02 * h))), max(1, int(round(0.02 * w)))
    border = np.zeros((h, w), bool)
    border[:bh, :] = border[-bh:, :] = border[:, :bw] = border[:, -bw:] = True
    return {"outside": round(float(out.mean()), 4),
            "border_outside": round(float(out[border].mean()), 4)}


def dew_affine_for_grid(bbox, W0, H0):
    """final(u,v) -> dew coords for a bbox-crop resized to W0xH0
    (cv2.resize INTER_LINEAR half-pixel centers)."""
    x0, y0, x1, y1 = bbox
    bw, bh = x1 - x0, y1 - y0
    us = (np.arange(W0, dtype=np.float32) + 0.5) * bw / W0 - 0.5 + x0
    vs = (np.arange(H0, dtype=np.float32) + 0.5) * bh / H0 - 0.5 + y0
    return np.stack(np.meshgrid(us, vs), -1)


def dew_affine_for_fixed(Qc, W0, H0):
    Minv = cv2.getPerspectiveTransform(
        np.array([[0, 0], [W0, 0], [W0, H0], [0, H0]], np.float32),
        np.asarray(Qc, np.float32))
    us, vs = np.meshgrid(np.arange(W0, dtype=np.float32),
                         np.arange(H0, dtype=np.float32))
    return cv2.perspectiveTransform(
        np.stack([us.ravel(), vs.ravel()], -1).reshape(1, -1, 2), Minv
    ).reshape(H0, W0, 2)


def main() -> int:
    if ort is None:
        print("need onnxruntime")
        return 1
    sets = ["agn1912_eval", "agn1915_eval", "agn1917_eval", "agn1918_eval",
            "capturas_eval", "agn1919_eval"]
    only, out, warps, sheet, threads, no_save = None, None, False, None, 8, False
    want_all = False
    for i, a in enumerate(sys.argv[1:]):
        if a == "--sets":
            sets = sys.argv[2 + i].split(",")
        elif a == "--ids":
            only = set(sys.argv[2 + i].split(","))
        elif a == "--out":
            out = Path(sys.argv[2 + i])
        elif a == "--warps":
            warps = True
        elif a == "--sheet":
            sheet = Path(sys.argv[2 + i])
        elif a == "--threads":
            threads = int(sys.argv[2 + i])
        elif a == "--no-save":
            no_save = True
        elif a == "--all":
            want_all = True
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
    print(f"{len(items)} photos threads={threads}", flush=True)
    metrics, n_fb, n_ok = {}, 0, 0
    t_all = time.perf_counter()
    for mi, it in enumerate(items):
        short = it["set"][:-5]
        bgr = cv2.imread(it["png"], cv2.IMREAD_COLOR)
        if bgr is None:
            print(f"  {short}/{it['id']}: unreadable")
            continue
        try:
            final, up0, side, _dbg = run_fixed(sess, in_name, out_names,
                                               bgr, it)
        except AssertionError as e:
            print(f"  {short}/{it['id']}: SHAPE {e}")
            continue
        if side["info"].get("mapback", "").endswith("FALLBACK"):
            n_fb += 1
        pid = f"{short}/{it['id']}"
        metrics[pid] = {"outside_fixed_est": None,
                        "fallback": side["info"].get("mapback", ""),
                        "timings_ms": side["timings_ms"]}
        if out is not None and not no_save:
            d = out / short
            d.mkdir(parents=True, exist_ok=True)
            cv2.imwrite(str(d / f"{it['id']}_dewarped.png"), final)
            if warps:
                cv2.imwrite(str(d / f"{it['id']}_warp.png"), up0)
            (d / f"{it['id']}.json").write_text(json.dumps(
                {"id": it["id"], **side}, ensure_ascii=False))
        n_ok += 1
        if (mi + 1) % 10 == 0:
            print(f"  {mi + 1}/{len(items)} fb={n_fb}", flush=True)
    print(f"done {n_ok} ok {n_fb} fallback in "
          f"{time.perf_counter() - t_all:.0f}s", flush=True)
    if out is not None:
        out.mkdir(parents=True, exist_ok=True)
        (out / "_metrics_fix.json").write_text(json.dumps(metrics, indent=1))
    return 0


if __name__ == "__main__":
    sys.exit(main())
