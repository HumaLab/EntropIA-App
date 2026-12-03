#!/usr/bin/env python3
"""T30-B: A7 golden values for the Kotlin port (research reference only).

Computes, on a fully SYNTHETIC page (no user photos, no /tmp inputs), the
exact reference outputs of the frozen A7 variant
(`final2_run.py` + `margin2_run.py` + `margin2_fix.py`) for the pure steps
the app ports to Kotlin (`PageDewarpA7`):

  1. quad expansion: `margin2_run.expand_noclamp` on a synthetic quad.
  2. paper colour: `margin2_run.paper_color` on a synthetic BGR image.
  3. output mask + axis crop: `final2_run.output_mask` / `axis_crop`
     on a synthetic normalized backward map (identity + sinusoidal bow),
     tau = 0.90.
  4. grid upsampling: hand-rolled bilinear upsample of a tiny 4x3 grid
     to 8x6 with half-pixel centers (the mapping the Kotlin port uses),
     cross-checked against cv2.resize(INTER_LINEAR).

Usage: python3 -I a7_parity.py --out <a7parity.json>
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
from final2_run import axis_crop, output_mask  # noqa: E402
from margin2_run import expand_noclamp, paper_color  # noqa: E402


def bilin_upsample(grid: np.ndarray, W: int, H: int) -> np.ndarray:
    """Bilinear upsample (gh,gw[,C]) -> (H,W[,C]), half-pixel centers."""
    gh, gw = grid.shape[:2]
    ys = (np.arange(H, dtype=np.float64) + 0.5) * gh / H - 0.5
    xs = (np.arange(W, dtype=np.float64) + 0.5) * gw / W - 0.5
    ys = np.clip(ys, 0, gh - 1)
    xs = np.clip(xs, 0, gw - 1)
    y0 = np.floor(ys).astype(int)
    x0 = np.floor(xs).astype(int)
    y1 = np.minimum(y0 + 1, gh - 1)
    x1 = np.minimum(x0 + 1, gw - 1)
    wy = (ys - y0)[:, None]
    wx = (xs - x0)[None, :]
    g = grid.astype(np.float64)
    wy = wy[..., None]
    wx = wx[..., None]
    return (g[y0][:, x0] * (1 - wy) * (1 - wx)
            + g[y0][:, x1] * (1 - wy) * wx
            + g[y1][:, x0] * wy * (1 - wx)
            + g[y1][:, x1] * wy * wx)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    # 1. Quad expansion (synthetic 200x140 page, slightly rotated quad).
    quad = [[20.0, 10.0], [185.0, 25.0], [178.0, 132.0], [12.0, 118.0]]
    qx, info = expand_noclamp(quad, 0.10)

    # 2. Paper colour: synthetic upright page, paper (202,191,178) with a
    # darker 6px desk border; the 3px outer ring is pure paper.
    page = np.full((90, 120, 3), (202, 191, 178), np.uint8)
    page[:1, :] = page[-1:, :] = (40, 42, 45)
    page[:, :1] = page[:, -1:] = (40, 42, 45)
    paper = paper_color(page, [[0, 0], [119, 0], [119, 89], [0, 89]])

    # 3. Mask + axis crop on a synthetic normalized backward map
    # (120x90 output, central 96x72 page rect, sinusoidal x-bow of 6px).
    Ww, Hh, W0, H0 = 120, 90, 96, 72
    px, py = (Ww - W0) // 2, (Hh - H0) // 2
    P = np.array([[px, py], [px + W0, py], [px + W0, py + H0],
                  [px, py + H0]], np.float64)
    yy, xx = np.mgrid[0:Hh, 0:Ww].astype(np.float64)
    # Like a real flatten: the page spreads over the frame (2px overscan
    # per side) with a 3px sinusoidal x-bow; P is the central rect.
    sx = (px - 2) + (xx + 0.5) / Ww * (W0 + 4) + 3 * np.sin(np.pi * (yy + 0.5) / Hh)
    sy = (py - 2) + (yy + 0.5) / Hh * (H0 + 4)
    fmap = np.stack([(sx + 0.5) / Ww * 2 - 1, (sy + 0.5) / Hh * 2 - 1], -1)
    M = output_mask(fmap, P, Ww, Hh)
    box = axis_crop(M, 0.90)

    # 4. Grid upsample parity (4x3 -> 8x6, 2 channels) + cv2 cross-check.
    gw, gh, W, H = 4, 3, 8, 6
    grid = (np.arange(gh * gw * 2, dtype=np.float64).reshape(gh, gw, 2)
            * 0.05 - 0.5)
    up = bilin_upsample(grid, W, H)
    cv = cv2.resize(grid.astype(np.float32), (W, H),
                     interpolation=cv2.INTER_LINEAR).astype(np.float64)
    up_diff = float(np.abs(up - cv).max())

    out = {
        "expand_quad": [[round(float(v), 6) for v in p] for p in qx],
        "expand_diag": info["diag"],
        "expand_push_px": info["push_px"],
        "paper_bgr": list(paper),
        "mask_frac": round(float(M.mean()), 6),
        "box_tau090": list(box) if box is not None else None,
        "box_tau097": list(axis_crop(M, 0.97) or []) or None,
        "grid_in": grid.tolist(),
        "grid_up_8x6": np.round(up, 6).tolist(),
        "grid_up_cv2_maxdiff": up_diff,
    }
    Path(args.out).write_text(json.dumps(out, indent=1))
    print(json.dumps({k: (v if not isinstance(v, list) else f"[{len(v)}]")
                      for k, v in out.items()}, indent=1))
    assert up_diff < 1e-6, f"upsample mapping != cv2: {up_diff}"
    assert box is not None, "synthetic mask must crop"
    print("a7 parity reference ok")
    return 0


if __name__ == "__main__":
    sys.exit(main())
