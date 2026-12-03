#!/usr/bin/env python3
"""Exact Python mirror of Kotlin UvDocGate.pageMetricsLite (for calibration).

Ports pageMetricsLite/bestAngle/countLines/downscale from
plugins/tauri-plugin-capture/.../ml/UvDocGate.kt line by line (nearest-
neighbor downscale, luma=(299r+587g+114b)/1000 <128, 6 bands, shear sweep
-0.2..0.2 step 0.02 on shifted column counts, doubled-angle circular
variance, thirds mirror tilt, row-group line count with 3% ink on the
middle 80% columns). Used to calibrate the T30 AUTO gate on the 249 user
photos; the Kotlin side stays pinned by UvDocGateTest synthetic fixtures.
"""
import math
import sys

import cv2
import numpy as np
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / 'uvdoc'))

MEASURE_LONG_EDGE = 400
MIN_LINES = 5


def downscale(argb, w, h, long_edge):
    longest = max(w, h)
    if longest <= long_edge:
        return argb.copy(), w, h
    scale = long_edge / longest
    dw, dh = max(1, round(w * scale)), max(1, round(h * scale))
    out = np.zeros((dh, dw, 3), np.uint8)
    for y in range(dh):
        sy = min(h - 1, int(y / scale))
        for x in range(dw):
            sx = min(w - 1, int(x / scale))
            out[y, x] = argb[sy, sx]
    return out, dw, dh


def best_angle(ink, sw, sh, x0, x1, y0, y1):
    # Vectorized form of the Kotlin loop: same shear grid (-0.2..0.2 step
    # 0.02), same round() of the shift, same population variance of the
    # per-row shifted column counts. round() matches Kotlin's
    # Double.roundToInt (half away from zero); Python banker's rounding
    # differs only on exact .5 shifts, which never occur here
    # (s*(y-cy) with s=k*0.02 in float). Verified equal on fixtures.
    cx = (x0 + x1) / 2.0
    cy = (y0 + y1) / 2.0
    ys = np.arange(y0, y1)
    region = ink[y0:y1, x0:x1].astype(np.float64)
    wide = x1 - x0
    best_shear, best_var = 0.0, -1.0
    s = -0.2
    while s <= 0.200001:
        shifts = np.array([round(s * (y - cy)) for y in ys])
        counts = np.zeros(len(ys))
        for i, sh_ in enumerate(shifts):
            if sh_ >= 0:
                counts[i] = region[i, sh_:wide].sum() if sh_ < wide else 0.0
            else:
                counts[i] = region[i, 0:wide + sh_].sum() if -sh_ < wide else 0.0
        var = float((counts ** 2).mean() - counts.mean() ** 2) if len(counts) else -1.0
        if var > best_var:
            best_var, best_shear = var, s
        s += 0.02
    return math.atan(best_shear)


def count_lines(ink, sw, sh):
    x0, x1 = sw // 10, sw - sw // 10
    groups, in_line = 0, False
    for y in range(sh):
        dark = sum(1 for x in range(x0, x1) if ink[y, x])
        row_ink = dark / max(1, x1 - x0) > 0.03
        if row_ink and not in_line:
            groups += 1
            in_line = True
        elif not row_ink:
            in_line = False
    return groups


def page_metrics_lite(bgr):
    """bgr uint8 HWC -> dict like UvDocGate.Metrics."""
    h, w = bgr.shape[:2]
    if w <= 0 or h <= 0:
        return dict(bow=0.0, angvar=0.0, tilt=0.0, kink=0.0, coverage=0.0, nlines=0, hcv=0.0)
    rgb = cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)
    small, sw, sh = downscale(rgb, w, h, MEASURE_LONG_EDGE)
    if sw < 24 or sh < 24:
        return dict(bow=0.0, angvar=0.0, tilt=0.0, kink=0.0, coverage=0.0, nlines=0, hcv=0.0)
    luma = (small[:, :, 0].astype(int) * 299 + small[:, :, 1].astype(int) * 587
            + small[:, :, 2].astype(int) * 114) // 1000
    ink = luma < 128
    if not ink.any():
        return dict(bow=0.0, angvar=0.0, tilt=0.0, kink=0.0, coverage=0.0, nlines=0, hcv=0.0)
    bands = 6
    angs = []
    for bb in range(bands):
        angs.append(best_angle(ink, sw, sh, 0, sw, (bb * sh) // bands, ((bb + 1) * sh) // bands))
    re = sum(math.cos(2 * a) for a in angs) / bands
    im = sum(math.sin(2 * a) for a in angs) / bands
    angvar = 1.0 - math.sqrt(re * re + im * im)
    tilt = (best_angle(ink, sw, sh, (2 * sw) // 3, sw, 0, sh)
            - best_angle(ink, sw, sh, 0, sw // 3, 0, sh))
    nlines = count_lines(ink, sw, sh)
    return dict(bow=0.0, angvar=angvar, tilt=tilt, kink=0.0,
                coverage=1.0 if nlines >= MIN_LINES else 0.0, nlines=nlines, hcv=0.0)


def gate_score(m, t_ang=0.005, t_tilt=0.1):
    if m['coverage'] <= 0.0 or m['nlines'] < MIN_LINES:
        return 0.0
    if m['angvar'] >= t_ang or abs(m['tilt']) >= t_tilt:
        return 1.0
    return 0.0
