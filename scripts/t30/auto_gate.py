#!/usr/bin/env python3
"""T30 AUTO-gate metric mirror: cheap lines.py-compatible instrument.

Why a new instrument: the on-device suggestion proxy
(UvDocGate.pageMetricsLite, projection profiles) cannot predict UVDoc
benefit (train precision <= 0.17 at any threshold: benefit/non-benefit
angvar distributions fully overlap), and OpenCV is unavailable on the
phone. This mirror is the exact algorithm the Kotlin port
(UvDocGate.autoMetrics) implements, so the operating point calibrated
here transfers to the device:

  long_side=400 area resize -> luma -> integral-image box-mean adaptive
  threshold (window=max(15,W//30), C=10) -> connected-component grain
  cleanup (area < max(8, WH//20000) dropped) -> rect close
  (max(9,W//50) x 2) -> CC components as line blobs (same geometric
  filters as lines.py: 0.06W <= cw <= 0.90W, ch <= 0.06H, cw > 3ch) ->
  24-bin column-centroid centerlines + Theil-Sen-lite slopes
  (full/halves) -> (xmed, angle, bow, kink, ch) -> derotation 0/90
  (most lines wins) -> page aggregates identical to lines.py
  (median bow, doubled-angle circular variance, thirds mirror tilt,
  median kink, coverage, hcv).

Differences vs scripts/uvdoc/lines.py (documented, recalibrated here):
Gaussian adaptive -> box-mean (integral, phone-cheap), findContours ->
CC labeling (identical components on binary masks), long_side 800 ->
400. The gate rule shape is unchanged
(nlines >= 5 AND (angvar >= T_ANG OR |tilt| >= T_TILT)).
"""
from __future__ import annotations

import json
import math
import sys

import cv2
import numpy as np

LONG_SIDE = 400
WINDOW_DIV = 30
WINDOW_MIN = 15
C = 10
CLOSE_DIV = 50
CLOSE_MIN = 9
MIN_LINES = 5


def _cc_label(mask: np.ndarray):
    """Two-pass connected-component labeling (4-connectivity not needed:
    8-connectivity like cv2.connectedComponentsWithStats). Returns
    (nlabels, bboxes, areas) with bboxes as (x, y, w, h)."""
    h, w = mask.shape
    lab = np.zeros((h, w), np.int32)
    parent = [0]
    n = 0

    def find(a):
        while parent[a] != a:
            parent[a] = parent[parent[a]]
            a = parent[a]
        return a

    for y in range(h):
        row = mask[y]
        lr = lab[y]
        pr = lab[y - 1] if y else None
        for x in range(w):
            if not row[x]:
                continue
            neigh = set()
            if x and lr[x - 1]:
                neigh.add(find(lr[x - 1]))
            if pr is not None:
                if pr[x]:
                    neigh.add(find(pr[x]))
                if x and pr[x - 1]:
                    neigh.add(find(pr[x - 1]))
                if x + 1 < w and pr[x + 1]:
                    neigh.add(find(pr[x + 1]))
            if not neigh:
                n += 1
                parent.append(n)
                lr[x] = n
            else:
                m = min(neigh)
                lr[x] = m
                for a in neigh:
                    if a != m:
                        parent[find(a)] = m
    # second pass + stats
    remap = {}
    bboxes = []
    areas = []
    for y in range(h):
        lr = lab[y]
        for x in range(w):
            if lr[x]:
                r = find(int(lr[x]))
                if r not in remap:
                    remap[r] = len(bboxes)
                    bboxes.append([x, y, 1, 1])
                    areas.append(0)
                i = remap[r]
                lr[x] = i + 1
                b = bboxes[i]
                b[0] = min(b[0], x)
                b[1] = min(b[1], y)
                b[2] = max(b[2], x - b[0] + 1)
                b[3] = max(b[3], y - b[1] + 1)
                areas[i] += 1
    return len(bboxes), bboxes, areas


def _rect_close(mask: np.ndarray, kw: int, kh: int) -> np.ndarray:
    k = np.ones((kh, kw), np.uint8)
    return cv2.morphologyEx(mask, cv2.MORPH_CLOSE, k)


def _ts_slope(bx, by) -> float:
    dx = np.diff(bx)
    ok = dx > 1e-9
    if int(ok.sum()) == 0:
        return 0.0
    return float(np.median(np.diff(by)[ok] / dx[ok]))


def _line_stats(mask: np.ndarray, W: int, H: int):
    n, bboxes, _ = _cc_label(mask)
    out = []
    for (x, y, cw, ch) in bboxes:
        if cw < 0.06 * W or cw > 0.90 * W or ch > 0.06 * H or cw < 3 * ch:
            continue
        col = mask[y:y + ch, x:x + cw]
        ys, xs = np.nonzero(col)
        if len(xs) < 20:
            continue
        xs = xs.astype(np.float64) + x
        ys = ys.astype(np.float64) + y
        order = np.argsort(xs, kind='stable')
        xs, ys = xs[order], ys[order]
        bins = np.clip((xs - x) / max(cw, 1) * 24, 0, 23).astype(int)
        cx = np.bincount(bins, weights=xs, minlength=24)
        cy = np.bincount(bins, weights=ys, minlength=24)
        cnt = np.bincount(bins, minlength=24)
        ok = cnt > 0
        if ok.sum() < 8:
            continue
        bx, by = cx[ok] / cnt[ok], cy[ok] / cnt[ok]
        if bx.max() - bx.min() < 0.5 * cw:
            continue
        half = len(bx) // 2
        b_full = _ts_slope(bx, by)
        b_l = _ts_slope(bx[:half], by[:half])
        b_r = _ts_slope(bx[half:], by[half:])
        kink = math.atan(float(b_r)) - math.atan(float(b_l))
        out.append((float(np.median(bx)), math.atan(float(b_full)),
                    abs(kink) * float(cw) / (8 * H), kink, float(ch)))
    return out


def auto_metrics(bgr: np.ndarray, long_side: int = LONG_SIDE) -> dict:
    h, w = bgr.shape[:2]
    s = long_side / max(h, w)
    small = cv2.resize(bgr, (max(1, int(round(w * s))), max(1, int(round(h * s)))),
                       interpolation=cv2.INTER_AREA)
    H, W = small.shape[:2]
    gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY).astype(np.float64)
    # integral-image box-mean adaptive threshold (Kotlin-identical math)
    integ = np.zeros((H + 1, W + 1))
    integ[1:, 1:] = gray.cumsum(0).cumsum(1)
    win = max(WINDOW_MIN, W // WINDOW_DIV)
    r = win // 2
    ys, xs = np.mgrid[0:H, 0:W]
    x0 = np.clip(xs - r, 0, W - 1)
    x1 = np.clip(xs + r + 1, 0, W)
    y0 = np.clip(ys - r, 0, H - 1)
    y1 = np.clip(ys + r + 1, 0, H)
    area = (x1 - x0) * (y1 - y0)
    mean = (integ[y1, x1] - integ[y0, x1] - integ[y1, x0] + integ[y0, x0]) / area
    ink = (gray < mean - C)
    # grain cleanup: single flood-fill pass, keep components >= min_area
    # (Kotlin does the same single pass; _cc_label above stays for blobs)
    from collections import deque
    min_area = max(8, (W * H) // 20000)
    seen = np.zeros((H, W), bool)
    keep = np.zeros((H, W), bool)
    for yy in range(H):
        for xx in range(W):
            if ink[yy, xx] and not seen[yy, xx]:
                q = deque([(yy, xx)])
                seen[yy, xx] = True
                comp = [(yy, xx)]
                while q:
                    cy_, cx_ = q.popleft()
                    for dy in (-1, 0, 1):
                        for dx in (-1, 0, 1):
                            ny, nx = cy_ + dy, cx_ + dx
                            if 0 <= ny < H and 0 <= nx < W and ink[ny, nx] and not seen[ny, nx]:
                                seen[ny, nx] = True
                                q.append((ny, nx))
                                comp.append((ny, nx))
                if len(comp) >= min_area:
                    for cy_, cx_ in comp:
                        keep[cy_, cx_] = True
    ink = keep
    kern_w = max(CLOSE_MIN, W // CLOSE_DIV)
    blobs = _rect_close(ink.astype(np.uint8) * 255, kern_w, 2) > 0
    best = None
    for rot in (0, 1):
        m = np.rot90(blobs, -rot).copy() if rot else blobs
        rH, rW = m.shape
        stats = _line_stats(m, rW, rH)
        angs = [st[1] for st in stats]
        if len(angs) >= 3:
            R = abs(np.exp(1j * 2 * np.array(angs)).mean())
        else:
            R = 0.0
        cov = float(min(1.0, len(stats) / max(1, rW // 24)))
        key = (len(stats), R, cov)
        if best is None or key > best[0]:
            best = (key, rW, rH, stats, cov)
    _, rW, rH, stats, coverage = best
    hs = np.array([st[4] for st in stats])
    hcv = float(hs.std() / max(1e-9, hs.mean())) if len(hs) else 1.0
    if len(stats) >= MIN_LINES:
        bow = float(np.median([st[2] for st in stats]))
        angs = np.array([st[1] for st in stats])
        angvar = float(1 - abs(np.exp(1j * 2 * angs).mean()))
        lo = [st[1] for st in stats if st[0] < rW / 3]
        hi = [st[1] for st in stats if st[0] > 2 * rW / 3]
        tilt = float(np.median(hi) - np.median(lo)) if len(lo) >= 3 and len(hi) >= 3 else 0.0
        kink = float(np.median([st[3] for st in stats]))
    else:
        bow, angvar, tilt, kink = 0.0, 0.0, 0.0, 0.0
        coverage = 0.0
    return {'bow': bow, 'angvar': angvar, 'tilt': tilt, 'kink': kink,
            'coverage': coverage, 'nlines': len(stats), 'hcv': hcv}


def gate_score(m: dict, t_ang: float = 0.005, t_tilt: float = 0.1) -> float:
    if m['coverage'] <= 0 or m['nlines'] < MIN_LINES:
        return 0.0
    if m['angvar'] >= t_ang or abs(m['tilt']) >= t_tilt:
        return 1.0
    return 0.0
