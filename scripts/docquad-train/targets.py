#!/usr/bin/env python3
"""Letterbox + 64x64 targets (T16, S2/S5).

Vendored from MakeACopy training/docquad_m1/{letterbox,targets}.py at
commit a72a7cf (Apache-2.0, (c) 2026 Christian Kierdorf). No math changes.
"""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np

OUT_H = 64
OUT_W = 64
OUT_SCALE = 4.0


@dataclass(frozen=True)
class LetterboxTransform:
    src_w: int
    src_h: int
    dst_w: int
    dst_h: int
    scale: float
    offset_x: float
    offset_y: float

    @staticmethod
    def create(src_w: int, src_h: int, dst_w: int = 256, dst_h: int = 256) -> "LetterboxTransform":
        if src_w <= 0 or src_h <= 0 or dst_w <= 0 or dst_h <= 0:
            raise ValueError("Invalid dimensions")
        sx = float(dst_w) / float(src_w)
        sy = float(dst_h) / float(src_h)
        scale = min(sx, sy)
        return LetterboxTransform(int(src_w), int(src_h), int(dst_w), int(dst_h), scale,
                                  (float(dst_w) - float(src_w) * scale) / 2.0,
                                  (float(dst_h) - float(src_h) * scale) / 2.0)

    def forward(self, pts_src: np.ndarray) -> np.ndarray:
        pts = np.asarray(pts_src, dtype=np.float64)
        if pts.shape[-1] != 2:
            raise ValueError("pts must have shape (..., 2)")
        out = np.empty_like(pts, dtype=np.float64)
        out[..., 0] = pts[..., 0] * self.scale + self.offset_x
        out[..., 1] = pts[..., 1] * self.scale + self.offset_y
        return out

    def inverse(self, pts_dst: np.ndarray) -> np.ndarray:
        pts = np.asarray(pts_dst, dtype=np.float64)
        if pts.shape[-1] != 2:
            raise ValueError("pts must have shape (..., 2)")
        out = np.empty_like(pts, dtype=np.float64)
        out[..., 0] = (pts[..., 0] - self.offset_x) / self.scale
        out[..., 1] = (pts[..., 1] - self.offset_y) / self.scale
        return out


def _clamp_corners_256(corners_256: np.ndarray) -> np.ndarray:
    corners = np.asarray(corners_256, dtype=np.float64)
    if corners.shape != (4, 2):
        raise ValueError("corners_256 must have shape (4, 2)")
    return np.clip(corners, 0.0, 255.0)


def generate_corner_heatmaps_64(corners_256: np.ndarray, sigma: float) -> np.ndarray:
    if not (sigma > 0.0):
        raise ValueError("sigma must be > 0")
    corners = _clamp_corners_256(corners_256)
    centers = corners / OUT_SCALE
    xs = np.arange(OUT_W, dtype=np.float64) + 0.5
    ys = np.arange(OUT_H, dtype=np.float64) + 0.5
    X, Y = np.meshgrid(xs, ys)
    inv2s2 = 1.0 / (2.0 * float(sigma) * float(sigma))
    out = np.empty((4, OUT_H, OUT_W), dtype=np.float32)
    for c in range(4):
        cx, cy = float(centers[c, 0]), float(centers[c, 1])
        dx = X - cx
        dy = Y - cy
        out[c] = np.exp(-(dx * dx + dy * dy) * inv2s2).astype(np.float32)
    return out


def generate_mask_target_64(corners_256: np.ndarray) -> np.ndarray:
    corners = _clamp_corners_256(corners_256)
    poly = (corners / OUT_SCALE).astype(np.float64)
    mask = np.zeros((OUT_H, OUT_W), dtype=np.uint8)
    for j in range(OUT_H):
        py = float(j) + 0.5
        for i in range(OUT_W):
            px = float(i) + 0.5
            if _point_in_polygon_inclusive(px, py, poly):
                mask[j, i] = 1
    return mask


def _point_in_polygon_inclusive(px: float, py: float, poly: np.ndarray) -> bool:
    n = int(poly.shape[0])
    for i in range(n):
        a = poly[(i - 1) % n]
        b = poly[i]
        if _point_on_segment(px, py, float(a[0]), float(a[1]), float(b[0]), float(b[1])):
            return True
    inside = False
    for i in range(n):
        xj, yj = poly[(i - 1) % n]
        xi, yi = poly[i]
        cond = (yi > py) != (yj > py)
        if cond:
            x_int = (xj - xi) * (py - yi) / (yj - yi) + xi
            if px < x_int:
                inside = not inside
    return inside


def _point_on_segment(px: float, py: float, ax: float, ay: float, bx: float, by: float) -> bool:
    eps = 1e-6
    abx, aby = bx - ax, by - ay
    apx, apy = px - ax, py - ay
    if abs(abx * apy - aby * apx) > eps:
        return False
    dot = apx * abx + apy * aby
    if dot < -eps:
        return False
    return dot <= abx * abx + aby * aby + eps
