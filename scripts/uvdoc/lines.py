#!/usr/bin/env python3
"""Shared classic measurements for the UVDoc curvature gate and quality eval.

English comments per repo convention. All metrics run on a perspective-warped
page crop (GT or production quad), downscaled to ~800 px on the long side, so
any residual curvature is non-planar warp (bound volumes, folds, cockling),
not perspective.

Text lines: grayscale -> ink mask (adaptive threshold + grain cleanup) ->
horizontal morphological close (join words into line blobs) -> external
contours kept as lines when wide and short. Per line, column-centroid
centerlines give robust Theil-Sen slopes (full line + halves):
  angle    = atan(full slope)                    (fan / mirror tilt)
  kink     = atan(right slope) - atan(left slope) (V at the gutter)
  bow      = |kink| * width / (8 * page_H)        (V-approx sagitta)
  height   = bounding-box height                 (uniformity diagnostic)
Page level: median bow (``bow``), circular variance of doubled angles
(``angvar``: curl scatters line directions), mirror-tilt across thirds
(``tilt``), median kink (``kink``), line support ``coverage`` (0 when
fewer than 5 lines: the signal abstains) and height variation ``hcv``
(diagnostic only).
Orientation is resolved internally: line search runs at 0 and 90 degrees
and keeps the rotation with most line support.
"""
from __future__ import annotations

import math

import cv2
import numpy as np


def _rot90cw(img: np.ndarray, k: int) -> np.ndarray:
    k %= 4
    return np.rot90(img, -k, axes=(0, 1)).copy() if k else img


def _ts_slope(bx: np.ndarray, by: np.ndarray) -> float:
    """Theil-Sen-lite slope: median of consecutive-bin slopes."""
    dx = np.diff(bx)
    ok = dx > 1e-9
    if int(ok.sum()) == 0:
        return 0.0
    return float(np.median(np.diff(by)[ok] / dx[ok]))


def _ink_mask(gray: np.ndarray) -> np.ndarray:
    """Binary ink mask (ink=255), robust to newsprint grain at thumbnails."""
    H, W = gray.shape[:2]
    ink = cv2.adaptiveThreshold(gray, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C,
                                cv2.THRESH_BINARY_INV, 101, 15)
    nlab, lab, stats, _ = cv2.connectedComponentsWithStats(ink, 8)
    if nlab > 1:
        keep = np.where(stats[1:, cv2.CC_STAT_AREA]
                        >= max(8, (W * H) // 50000))[0] + 1
        ink = (np.isin(lab, keep)).astype(np.uint8) * 255
    return ink


def _line_stats(mask: np.ndarray, W: int, H: int):
    """Return per-line (x_center, angle, bow, kink, height), robust:
    Theil-Sen slopes on binned centerlines; bow = |kink|*w/8H (V-approx)."""
    kern = cv2.getStructuringElement(cv2.MORPH_RECT, (max(15, W // 40), 2))
    blobs = cv2.morphologyEx(mask, cv2.MORPH_CLOSE, kern, iterations=1)
    contours, _ = cv2.findContours(blobs, cv2.RETR_EXTERNAL,
                                    cv2.CHAIN_APPROX_SIMPLE)
    out = []
    for c in contours:
        x, y, cw, ch = cv2.boundingRect(c)
        # wide and short; drop full-width spanning blobs (photos, bands)
        if cw < 0.06 * W or cw > 0.90 * W or ch > 0.06 * H or cw < 3 * ch:
            continue
        col = mask[y:y + ch, x:x + cw]
        ys, xs = np.nonzero(col)
        if len(xs) < 20:
            continue
        xs = xs.astype(np.float64) + x
        ys = ys.astype(np.float64) + y
        order = np.argsort(xs, kind="stable")
        xs, ys = xs[order], ys[order]
        bins = np.clip((xs - x) / max(cw, 1) * 24, 0, 23).astype(int)
        cx = np.bincount(bins, weights=xs, minlength=24)
        cy = np.bincount(bins, weights=ys, minlength=24)
        n = np.bincount(bins, minlength=24)
        ok = n > 0
        if ok.sum() < 8:
            continue
        bx, by = cx[ok] / n[ok], cy[ok] / n[ok]
        if bx.max() - bx.min() < 0.5 * cw:
            continue  # ink bunched in part of the box: not a text line
        half = len(bx) // 2
        b_full = _ts_slope(bx, by)
        b_l = _ts_slope(bx[:half], by[:half])
        b_r = _ts_slope(bx[half:], by[half:])
        kink = math.atan(float(b_r)) - math.atan(float(b_l))
        out.append((float(np.median(bx)), math.atan(float(b_full)),
                    abs(kink) * float(cw) / (8 * H), kink, float(ch)))
    return out


def page_metrics(bgr: np.ndarray, long_side: int = 800) -> dict:
    """Return {bow, angvar, tilt, kink, coverage, nlines} for a warped crop."""
    h, w = bgr.shape[:2]
    s = long_side / max(h, w)
    small = cv2.resize(bgr, (max(1, int(round(w * s))), max(1, int(round(h * s)))),
                       interpolation=cv2.INTER_AREA)
    H, W = small.shape[:2]
    gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY)

    # --- text lines (derotate: keep the orientation with most line support)
    ink = _ink_mask(gray)
    best = None
    for k in (0, 1):
        rot = _rot90cw(ink, k)
        rH, rW = rot.shape[:2]
        stats = _line_stats(rot, rW, rH)
        angs = [st[1] for st in stats]
        if len(angs) >= 3:
            dbl = 2 * np.array(angs)
            R = abs(np.exp(1j * dbl).mean())
        else:
            R = 0.0
        cov = float(min(1.0, len(stats) / max(1, rW // 24)))
        key = (len(stats), R, cov)
        if best is None or key > best[0]:
            best = (key, rW, rH, stats, cov)
    _, rW, rH, stats, coverage = best
    bows = [st[2] for st in stats]
    angs = [st[1] for st in stats]
    hs = np.array([st[4] for st in stats])
    # print uniformity: printed lines share one height; handwriting varies.
    hcv = float(hs.std() / max(1e-9, hs.mean())) if len(hs) else 1.0
    if len(stats) >= 5:
        # robust: median bow (single spanning blobs must not dominate)
        bow = float(np.median(np.array(bows)))
        dbl = 2 * np.array(angs)
        angvar = float(1 - abs(np.exp(1j * dbl).mean()))
        # mirror-tilt across the page: gutter curl tilts the left and right
        # thirds oppositely (systematic); wander is sign-random (median ~ 0).
        lo = [st[1] for st in stats if st[0] < rW / 3]
        hi = [st[1] for st in stats if st[0] > 2 * rW / 3]
        if len(lo) >= 3 and len(hi) >= 3:
            tilt = float(np.median(np.array(hi)) - np.median(np.array(lo)))
        else:
            tilt = 0.0
        # center kink: same idea within each line (V at the gutter)
        kink = float(np.median(np.array([st[3] for st in stats])))
    else:
        bow, angvar, tilt, kink = 0.0, 0.0, 0.0, 0.0
        coverage = 0.0  # not enough support: line signal abstains
    return {"bow": bow, "angvar": angvar, "tilt": tilt, "kink": kink,
            "coverage": coverage, "nlines": len(stats), "hcv": hcv}


def gate_score(m: dict, t_ang: float = 0.005, t_tilt: float = 0.1) -> float:
    """Scalar curvature score: 1.0 = curved. Needs >= 5 text lines and
    either scattered line directions (angle fan from curl) or a systematic
    mirror-tilt across the page thirds (gutter fold). Calibrated operating
    point: T_ANG=0.01, T_TILT=0.1 (see results.md). Handwriting wander is a
    known confounder (fires the fan); the gate is therefore ADVISORY — the
    app must confirm with the user before applying the dewarp (S6)."""
    if m["coverage"] <= 0:
        return 0.0
    if m["angvar"] >= t_ang:
        return 1.0
    if abs(m["tilt"]) >= t_tilt:
        return 1.0
    return 0.0
