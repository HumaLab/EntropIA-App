#!/usr/bin/env python3
"""T30-A2: UVDoc grid features (research only, no app code).

Runs the grid-exposing UVDoc copy (t30/uvdoc_grid.onnx: original graph +
two extra outputs, byte-identical fetch_name_0) on existing DocQuad warp
crops (runs/<set>/*_warp.png) and computes per-photo features from the raw
backward map bm [1,2,45,31] in normalized [-1,1] coords (align_corners=0):

  res_h_mean/p90/max : residual after best-fit homography (non-projective)
  res_a_mean/p90/max : residual after best-fit affine (non-affine)
  bend               : bending energy = mean squared 5-pt Laplacian of the
                       affine-removed displacement field
  sag_x / sag_y      : 1-D profile ranges (col-mean of Dy, row-mean of Dx)
                       after affine removal; gutter bow is ~1-D
  asym_lr            : |mean Dy left third - mean Dy right third|
  noise              : mean |G - box3(G)| high-frequency chatter
  oob_frac / oob_max : fraction of grid samples outside [-1,1] / max
                       outward excursion (predicts black-wedge clipping)
  ident_mean         : mean |G - identity lattice| (flat page ~= identity)
  mag                : mean |affine-removed displacement|

All units normalized (grid res fixed 45x31) so photos are comparable.
Timings (infer_ms, feat_ms) recorded per photo.

Usage: python3 -I grid_feats.py <grid.onnx> <runsdir> --out <json>
       [--ids a,b,c] [--threads 2]
"""
from __future__ import annotations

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


def _lattice(h: int, w: int) -> np.ndarray:
    # align_corners=False pixel centers, matching GridSample(align_corners=0)
    ys = (-1.0 + (2 * np.arange(h) + 1) / h).astype(np.float64)
    xs = (-1.0 + (2 * np.arange(w) + 1) / w).astype(np.float64)
    uu, vv = np.meshgrid(xs, ys)
    return np.stack([uu, vv], -1)  # (h,w,2)


def _fit_affine(p: np.ndarray, g: np.ndarray):
    a, *_ = np.linalg.lstsq(np.concatenate([p, np.ones((len(p), 1))], 1), g, rcond=None)
    return a  # (3,2)


def _fit_homography(p: np.ndarray, g: np.ndarray):
    u, v, x, y = p[:, 0], p[:, 1], g[:, 0], g[:, 1]
    z, o = np.zeros_like(u), np.ones_like(u)
    A = np.stack([
        np.stack([-u, -v, -o, z, z, z, x * u, x * v, x], 1),
        np.stack([z, z, z, -u, -v, -o, y * u, y * v, y], 1),
    ], 1).reshape(-1, 9)
    _, _, Vt = np.linalg.svd(A, full_matrices=False)
    return (Vt[-1] / (Vt[-1, -1] + 1e-12)).reshape(3, 3)


def _apply_h(H: np.ndarray, p: np.ndarray) -> np.ndarray:
    q = np.concatenate([p, np.ones((len(p), 1))], 1) @ H.T
    return q[:, :2] / (q[:, 2:3] + 1e-12)


def _pct(a: np.ndarray, q: float) -> float:
    return float(np.percentile(a, q))


def feats_from_bm(bm: np.ndarray) -> dict:
    """bm: (2,gh,gw) float normalized grid. Returns feature dict."""
    G = np.stack([bm[0], bm[1]], -1).astype(np.float64)  # (gh,gw,2)
    gh, gw = G.shape[:2]
    P = _lattice(gh, gw)
    p, g = P.reshape(-1, 2), G.reshape(-1, 2)
    A = _fit_affine(p, g)
    H = _fit_homography(p, g)
    ra = np.linalg.norm(p @ A[:2].T + A[2] - g, axis=1)
    rh = np.linalg.norm(_apply_h(H, p) - g, axis=1)
    D = (g - (p @ A[:2].T + A[2])).reshape(gh, gw, 2)
    lap = D[1:-1, 1:-1] * -4 + D[:-2, 1:-1] + D[2:, 1:-1] + D[1:-1, :-2] + D[1:-1, 2:]
    bend = float((lap ** 2).sum(-1).mean())
    col = D[:, :, 1].mean(0)
    row = D[:, :, 0].mean(1)
    third = max(gw // 3, 1)
    asym = float(abs(D[:, :third, 1].mean() - D[:, -third:, 1].mean()))
    K = np.ones((3, 3)) / 9.0
    S = sum(cv2.filter2D(G[:, :, c], -1, K) for c in (0, 1)) / 2
    noise = float(np.abs(G - np.stack([cv2.filter2D(G[:, :, c], -1, K)
                                       for c in (0, 1)], -1)).mean())
    _ = S
    oob = (np.abs(G) > 1.0)
    oob_frac = float(oob.any(-1).mean())
    oob_max = float(max(0.0, np.abs(G).max() - 1.0))
    ident = float(np.linalg.norm(G - P, axis=-1).mean())
    mag = float(np.linalg.norm(D, axis=-1).mean())
    return {
        "res_h_mean": float(ra.mean() * 0 + rh.mean()),
        "res_h_p90": _pct(rh, 90), "res_h_max": float(rh.max()),
        "res_a_mean": float(ra.mean()), "res_a_p90": _pct(ra, 90),
        "res_a_max": float(ra.max()),
        "bend": bend,
        "sag_x": float(col.max() - col.min()),
        "sag_y": float(row.max() - row.min()),
        "asym_lr": asym, "noise": noise,
        "oob_frac": oob_frac, "oob_max": oob_max,
        "ident_mean": ident, "mag": mag,
    }


def main() -> int:
    args = sys.argv[1:]
    if len(args) < 3:
        print(__doc__)
        return 2
    onnx_path, runsdir = Path(args[0]), Path(args[1])
    out = Path(args[args.index("--out") + 1]) if "--out" in args else None
    only = set(args[args.index("--ids") + 1].split(",")) if "--ids" in args else None
    threads = int(args[args.index("--threads") + 1]) if "--threads" in args else 2
    if ort is None or out is None:
        print("need onnxruntime and --out")
        return 1
    so = ort.SessionOptions()
    so.log_severity_level = 3
    so.intra_op_num_threads = threads
    sess = ort.InferenceSession(str(onnx_path), sess_options=so,
                                providers=["CPUExecutionProvider"])
    in_name = sess.get_inputs()[0].name
    names = [o.name for o in sess.get_outputs()]
    warps = sorted(runsdir.glob("*_warp.png"))
    if only:
        warps = [w for w in warps if w.stem[:-5] in only]
    rows = []
    t_all = time.perf_counter()
    for i, wp in enumerate(warps):
        iid = wp.stem[:-5]
        bgr = cv2.imread(str(wp), cv2.IMREAD_COLOR)
        if bgr is None:
            continue
        x = (bgr.astype(np.float32) / 255.0).transpose(2, 0, 1)[None]
        t0 = time.perf_counter()
        y = sess.run([names[0], names[1], names[2]], {in_name: x})
        t_inf = (time.perf_counter() - t0) * 1000
        t0 = time.perf_counter()
        f = feats_from_bm(np.asarray(y[1])[0])
        t_feat = (time.perf_counter() - t0) * 1000
        f.update({"id": iid, "set": runsdir.name, "w": int(bgr.shape[1]),
                  "h": int(bgr.shape[0]), "infer_ms": round(t_inf, 1),
                  "feat_ms": round(t_feat, 2)})
        rows.append(f)
        if (i + 1) % 25 == 0:
            print(f"  {i + 1}/{len(warps)}", flush=True)
    out.write_text(json.dumps(rows, indent=0))
    dt = time.perf_counter() - t_all
    print(f"done {len(rows)} in {dt:.0f}s -> {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
