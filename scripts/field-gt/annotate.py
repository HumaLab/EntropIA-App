#!/usr/bin/env python3
"""Classical GT annotation for the capturas eval set (T8/D6; S5/S6/S8).

Privacy: every image stays under /tmp/entropia-ml/capturas*. The repo only
gets this script and aggregate numbers -- never the photos.

Method (detector-independent, no neural/classic detector reuse):
  init:  Canny edges on a ~1020px working copy, largest convex
         approxPolyDP quad -> init corners in PNG px.
  snap:  per-edge robust line fit from Canny points in a band around the
         init edge at full PNG res (iterative reweight, same family as
         scripts/ml-bench/field50_refine.py but reimplemented here and
         retuned for heterogeneous sizes), intersect adjacent lines,
         small radial outset (+6px) so the quad contains content.
Guards: non-convex or over-moving snaps keep the init and are marked
low confidence for hand annotation.

Zoomed corner crops (full PNG res, crosshair at the estimate) drive hand
annotation; every overlay is visually verified at least once.

Usage (run with the venv python -I):
  annotate.py init                  # propose quads for all pending ids
  annotate.py snap <id> ...         # re-snap listed ids (or 'all')
  annotate.py overlays [outdir]     # red proposal overlays + zoom crops
  annotate.py zoom <id> x,y ... [--size N]   # full-res crops (hand work)
  annotate.py set <id> --corners x1,y1 ... [options]
  annotate.py verify [outdir]       # green GT overlays for final review
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageDraw

EV = Path("/tmp/entropia-ml/capturas_eval")
IMG = EV / "images"
WORK = Path("/tmp/entropia-ml/capturas_work")

VIEW_LONG = 1020
LABELS = ["TL", "TR", "BR", "BL"]
OUTSET = 6.0


def load_jsons() -> dict:
    return {p.stem: json.loads(p.read_text()) for p in sorted(IMG.glob("*.json"))}


def save_json(rec: dict) -> None:
    (IMG / f"{rec['id']}.json").write_text(json.dumps(rec, indent=1) + "\n")


def png_of(rec: dict) -> Image.Image:
    return Image.open(str(IMG / rec["image"])).convert("RGB")


def order_tl_tr_br_bl(pts) -> list:
    """Order 4 points as TL,TR,BR,BL (image coords, y down)."""
    pts = np.asarray(pts, dtype=np.float64)
    s = pts.sum(axis=1)
    d = pts[:, 0] - pts[:, 1]
    tl = pts[int(np.argmin(s))]
    br = pts[int(np.argmax(s))]
    tr = pts[int(np.argmax(d))]
    bl = pts[int(np.argmin(d))]
    return [[float(tl[0]), float(tl[1])], [float(tr[0]), float(tr[1])],
            [float(br[0]), float(br[1])], [float(bl[0]), float(bl[1])]]


def convex(q) -> bool:
    def orient(a, b, c):
        return (b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0])
    s = 0
    for i in range(4):
        cr = orient(q[i], q[(i + 1) % 4], q[(i + 2) % 4])
        if abs(cr) <= 1e-9:
            return False
        sgn = 1 if cr > 0 else -1
        if s == 0:
            s = sgn
        elif s != sgn:
            return False
    return True


def contour_init(gray_small: np.ndarray, scale: float):
    """Largest convex approxPolyDP quad from Canny edges (PNG-px corners or None)."""
    edges = cv2.Canny(gray_small, 40, 120)
    cnts, _ = cv2.findContours(edges, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    area_min = 0.04 * gray_small.shape[0] * gray_small.shape[1]
    best = None
    for eps in (0.015, 0.02, 0.03, 0.045):
        for c in cnts:
            if cv2.contourArea(c) < area_min:
                continue
            peri = cv2.arcLength(c, True)
            approx = cv2.approxPolyDP(c, eps * peri, True)
            if len(approx) != 4 or not cv2.isContourConvex(approx):
                continue
            area = cv2.contourArea(approx)
            if best is None or area > best[0]:
                best = (area, approx.reshape(4, 2))
    if best is None:
        return None
    q = order_tl_tr_br_bl(best[1].astype(np.float64) / scale)
    return [[round(float(x), 1), round(float(y), 1)] for x, y in q]


def otsu_init(gray_small: np.ndarray, scale: float):
    """Paper-mask quad via Otsu (both polarities) + convex-hull approx.

    Dark wood backgrounds -> paper is the bright mask; light marble tables
    -> paper is the dark mask. Returns (quad|None, area_frac)."""
    H, W = gray_small.shape
    thr, _ = cv2.threshold(gray_small, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    kclose = cv2.getStructuringElement(cv2.MORPH_RECT, (9, 9))
    kopen = cv2.getStructuringElement(cv2.MORPH_RECT, (5, 5))
    best = None
    for invert in (False, True):
        flag = cv2.THRESH_BINARY_INV if invert else cv2.THRESH_BINARY
        _, bw = cv2.threshold(gray_small, thr, 255, flag)
        m = cv2.morphologyEx(bw, cv2.MORPH_CLOSE, kclose)
        m = cv2.morphologyEx(m, cv2.MORPH_OPEN, kopen)
        cnts, _ = cv2.findContours(m, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
        if not cnts:
            continue
        c = max(cnts, key=cv2.contourArea)
        area = cv2.contourArea(c)
        frac = area / (W * H)
        if frac < 0.05 or frac > 0.97:
            continue
        hull = cv2.convexHull(c)
        for eps in (0.01, 0.02, 0.03, 0.05, 0.08, 0.12):
            approx = cv2.approxPolyDP(hull, eps * cv2.arcLength(hull, True), True)
            if len(approx) == 4 and cv2.isContourConvex(approx):
                if best is None or area > best[0]:
                    best = (area, approx.reshape(4, 2), invert)
                break
    if best is None:
        return None, 0.0
    q = order_tl_tr_br_bl(best[1].astype(np.float64) / scale)
    return [[round(float(x), 1), round(float(y), 1)] for x, y in q], best[0] / (W * H)


def rect_init(gray_small: np.ndarray, scale: float):
    """minAreaRect init from the largest Otsu mask contour (either polarity)."""
    H, W = gray_small.shape
    thr, _ = cv2.threshold(gray_small, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    best = None
    for invert in (False, True):
        flag = cv2.THRESH_BINARY_INV if invert else cv2.THRESH_BINARY
        _, bw = cv2.threshold(gray_small, thr, 255, flag)
        cnts, _ = cv2.findContours(bw, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
        if not cnts:
            continue
        c = max(cnts, key=cv2.contourArea)
        area = cv2.contourArea(c)
        if area < 0.05 * W * H or area > 0.97 * W * H:
            continue
        if best is None or area > best[0]:
            best = (area, c)
    if best is None:
        return None
    box = cv2.boxPoints(cv2.minAreaRect(best[1])).astype(np.float64) / scale
    q = order_tl_tr_br_bl(box)
    return [[round(float(x), 1), round(float(y), 1)] for x, y in q]


def fit_line(pts: np.ndarray):
    p = pts.astype(np.float64)
    n = np.array([1.0, 0.0])
    w = np.ones(len(p))
    for _ in range(8):
        m = (p * w[:, None]).sum(0) / w.sum()
        q = p - m
        _, _, vt = np.linalg.svd(np.sqrt(w)[:, None] * q, full_matrices=False)
        n = vt[-1] / (np.linalg.norm(vt[-1]) + 1e-12)
        d = np.abs(q @ n)
        w = 1.0 / (1.0 + (d / 6.0) ** 2)
        if w.sum() < 8:
            break
    m = (p * w[:, None]).sum(0) / w.sum()
    resid = float(np.average(np.abs((p - m) @ n), weights=w))
    return n, float(n @ m), resid


def band_points(edges: np.ndarray, a: np.ndarray, b: np.ndarray, band: float):
    ys, xs = np.nonzero(edges)
    if len(xs) == 0:
        return np.zeros((0, 2))
    ab = b - a
    L = float(np.linalg.norm(ab)) + 1e-9
    rel = np.stack([xs, ys], 1).astype(np.float64) - a
    t = (rel @ ab) / (L * L)
    perp = np.abs(rel @ np.array([-ab[1], ab[0]])) / L
    m = (t > -0.03) & (t < 1.03) & (perp < band)
    return np.stack([xs[m], ys[m]], 1)


def intersect(l1, l2):
    (n1, c1), (n2, c2) = l1, l2
    A = np.stack([n1, n2], 0)
    if abs(float(np.linalg.det(A))) < 1e-9:
        return None
    return np.linalg.solve(A, np.array([c1, c2]))


def snap_quad(png_path: Path, init, canny=(40, 120), blur_k=5,
             band_k=40.0, move_k=120.0, min_pts=40) -> tuple:
    """Edge-snap init at full PNG res. Returns (quad|None, note, conf, resid)."""
    img = cv2.imread(str(png_path))
    h, w = img.shape[:2]
    k = max(w, h) / 2040.0
    band = band_k * k
    max_move = move_k * k
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    if blur_k >= 3:
        gray = cv2.GaussianBlur(gray, (blur_k, blur_k), 0)
    edges = cv2.Canny(gray, canny[0], canny[1])
    q = np.array(init, np.float64)
    lines, resids = [], []
    for i in range(4):
        pts = band_points(edges, q[i], q[(i + 1) % 4], band)
        if len(pts) < min_pts:
            return None, f"edge{i}-few({len(pts)})", None, None
        n, c, r = fit_line(pts)
        lines.append((n, c))
        resids.append(r)
    corners = []
    for i in range(4):
        p = intersect(lines[(i + 3) % 4], lines[i])
        if p is None:
            return None, f"corner{i}-parallel", None, None
        corners.append(p)
    corners = np.array(corners)
    if not convex([tuple(p) for p in corners]):
        return None, "nonconvex", None, None
    move = np.linalg.norm(corners - q, axis=1)
    if move.max() > max_move:
        return None, f"move{move.max():.0f}>lim{max_move:.0f}", None, None
    c = corners.mean(0)
    v = corners - c
    nrm = np.linalg.norm(v, axis=1, keepdims=True) + 1e-9
    corners = corners + v / nrm * OUTSET
    if not convex([tuple(p) for p in corners]):
        corners = corners - v / nrm * OUTSET
    quad = [[round(float(x), 1), round(float(y), 1)] for x, y in corners]
    resid = float(np.mean(resids)) / k
    conf = "high" if move.max() < 40 * k and resid < 3.0 else "medium"
    return quad, f"ok move_max={move.max():.0f}px resid={resid:.1f}", conf, resid


def propose(rec: dict) -> tuple:
    """Full propose path for one record: init + snap. Returns (quad, method, conf, note)."""
    img = png_of(rec)
    W, H = img.size
    s = VIEW_LONG / max(W, H)
    small = img.resize((round(W * s), round(H * s)), Image.BICUBIC)
    gray = cv2.cvtColor(np.array(small), cv2.COLOR_RGB2GRAY)
    gray = cv2.GaussianBlur(gray, (5, 5), 0)
    cands: list = []
    cq = contour_init(gray, s)
    if cq is not None:
        cands.append(("canny", cq))
    oq, frac = otsu_init(gray, s)
    if oq is not None:
        cands.append((f"otsu(frac={frac:.2f})", oq))
    sq, sfrac = sat_init(np.array(small), s)
    if sq is not None:
        cands.append((f"sat(frac={sfrac:.2f})", sq))
    rq = rect_init(gray, s)
    if rq is not None:
        cands.append(("minAreaRect", rq))
    if rec["id"].startswith("IMG_2025"):
        spq = spread_init(gray, s)
        if spq is not None:
            cands.append(("spread-merge", spq))
    # Largest area first (all are convex quads); try snapping each.
    cands.sort(key=lambda t: poly_area(t[1]), reverse=True)
    notes = []
    # Pass 1: standard snap on every init, keep the lowest-residual fit.
    # (A tight init on the true edge beats a loose init on a shadow even
    # when the loose mask has the larger area.)
    std = SNAP_PASSES[0]
    best = None
    for how, init in cands:
        quad, note, conf, resid = snap_quad(
            IMG / rec["image"], init, canny=std["canny"], blur_k=std["blur_k"],
            band_k=std["band_k"], move_k=std["move_k"], min_pts=std["min_pts"])
        if quad is not None:
            if best is None or resid < best[0]:
                best = (resid, quad, how, note, conf)
        else:
            notes.append(f"{how}: {note}")
    if best is not None:
        resid, quad, how, note, conf = best
        return quad, f"edge-snap-v1<{how}>", conf or "medium", note
    # Pass 2: low-contrast snap on every init, again lowest residual wins.
    low = SNAP_PASSES[1]
    best = None
    for how, init in cands:
        quad, note, conf, resid = snap_quad(
            IMG / rec["image"], init, canny=low["canny"], blur_k=low["blur_k"],
            band_k=low["band_k"], move_k=low["move_k"], min_pts=low["min_pts"])
        if quad is not None:
            if best is None or resid < best[0]:
                best = (resid, quad, how, note, conf)
        else:
            notes.append(f"{how}: {note}")
    if best is not None:
        resid, quad, how, note, conf = best
        return quad, f"edge-snap-v1<{how}>", conf or "medium", note + " [low-contrast]"
    if cands:
        return cands[0][1], f"init-only({cands[0][0]})", "low", \
            "snap failed: " + " | ".join(notes)
    inset = 0.05
    init = [[W * inset, H * inset], [W * (1 - inset), H * inset],
            [W * (1 - inset), H * (1 - inset)], [W * inset, H * (1 - inset)]]
    return init, "fallback-inset-5pct", "low", "no contour quad found"


def poly_area(q) -> float:
    a = 0.0
    for i in range(4):
        x1, y1 = q[i]
        x2, y2 = q[(i + 1) % 4]
        a += x1 * y2 - x2 * y1
    return abs(a) / 2.0


def spread_init(gray_small: np.ndarray, scale: float):
    """Two-page-spread init for bound volumes: bridge the gutter with a wide
    horizontal close, then hull-approx the merged mask. Falls back to the
    minAreaRect when the spread touches the frame (area >= 98.5%)."""
    H, W = gray_small.shape
    thr, _ = cv2.threshold(gray_small, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    _, bw = cv2.threshold(gray_small, thr, 255, cv2.THRESH_BINARY)
    wide = cv2.getStructuringElement(cv2.MORPH_RECT, (41, 9))
    m = cv2.morphologyEx(bw, cv2.MORPH_CLOSE, wide)
    m = cv2.morphologyEx(m, cv2.MORPH_OPEN,
                           cv2.getStructuringElement(cv2.MORPH_RECT, (5, 5)))
    cnts, _ = cv2.findContours(m, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    if not cnts:
        return None
    c = max(cnts, key=cv2.contourArea)
    area = cv2.contourArea(c)
    if area < 0.30 * W * H:
        return None
    if area < 0.985 * W * H:
        hull = cv2.convexHull(c)
        for eps in (0.01, 0.02, 0.03, 0.05, 0.08, 0.12):
            approx = cv2.approxPolyDP(hull, eps * cv2.arcLength(hull, True), True)
            if len(approx) == 4 and cv2.isContourConvex(approx):
                q = order_tl_tr_br_bl(approx.reshape(4, 2).astype(np.float64) / scale)
                return [[round(float(x), 1), round(float(y), 1)] for x, y in q]
    box = cv2.boxPoints(cv2.minAreaRect(c)).astype(np.float64) / scale
    q = order_tl_tr_br_bl(box)
    return [[round(float(x), 1), round(float(y), 1)] for x, y in q]


def edge_profile_positions(gray: np.ndarray, a: np.ndarray, b: np.ndarray,
                           out: float, inn: float, step: float = 8.0):
    """First sharp inward step along profiles perpendicular to edge a->b.

    The init quad is assumed to lie OUTSIDE the paper: from outside, the
    first sharp narrow gradient peak is the paper edge (soft shadow ramps
    are rejected by the width test). Returns Nx2 points in image px."""
    h, w = gray.shape
    ab = b - a
    L = float(np.linalg.norm(ab))
    if L < 1e-6:
        return np.zeros((0, 2))
    u = ab / L
    n = np.array([-u[1], u[0]])
    c = (a + b) / 2.0
    cen = np.array([w / 2.0, h / 2.0])
    if n @ (cen - c) > 0:
        n = -n  # n must point outward (away from quad centroid)
    npts = max(8, int(L / step))
    ts = np.linspace(0, 1, npts)
    offs = np.arange(-out, inn, 2.0)
    pts = []
    for t in ts:
        base = a + (b - a) * t
        xs: list = []
        vs: list = []
        for o in offs:
            p = base + n * o
            x, y = int(round(p[0])), int(round(p[1]))
            if 0 <= x < w and 0 <= y < h:
                xs.append(o)
                vs.append(float(gray[y, x]))
        if len(vs) < 0.5 * len(offs):
            continue
        sm = np.convolve(np.array(vs), np.ones(3) / 3.0, mode="same")
        g = np.abs(np.diff(sm))
        if len(g) == 0:
            continue
        gmax = g.max()
        if gmax < 10.0:
            continue
        # First peak from outside with height and narrow width.
        thr = max(12.0, 0.30 * gmax)
        found = None
        i = 0
        while i < len(g):
            if g[i] >= thr:
                j = i
                while j < len(g) and g[j] >= thr * 0.5:
                    j += 1
                width_px = (j - i) * 2.0
                if width_px <= 8.0:
                    peak = i + int(np.argmax(g[i:j]))
                    found = peak
                    break
                i = j
            else:
                i += 1
        if found is None:
            continue
        o_star = (xs[found] + xs[found + 1]) / 2.0
        pts.append(base + n * o_star)
    return np.array(pts)


def shrink_wrap(png_path: Path, quad, out_k=110.0, in_k=40.0):
    """Move each edge inward to the first sharp step. Returns (quad|None, note)."""
    img = cv2.imread(str(png_path))
    h, w = img.shape[:2]
    k = max(w, h) / 2040.0
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    gray = cv2.GaussianBlur(gray, (3, 3), 0)
    q = np.array(quad, np.float64)
    lines = []
    for i in range(4):
        pts = edge_profile_positions(gray, q[i], q[(i + 1) % 4],
                                     out_k * k, in_k * k)
        if len(pts) < 25:
            return None, f"edge{i}-few({len(pts)})"
        n, c, _r = fit_line(pts)
        lines.append((n, c))
    corners = []
    for i in range(4):
        p = intersect(lines[(i + 3) % 4], lines[i])
        if p is None:
            return None, f"corner{i}-parallel"
        corners.append(p)
    corners = np.array(corners)
    if not convex([tuple(p) for p in corners]):
        return None, "nonconvex"
    move = np.linalg.norm(corners - q, axis=1)
    if move.max() > 220.0 * k:
        return None, f"move{move.max():.0f}-too-far"
    c = corners.mean(0)
    v = corners - c
    nrm = np.linalg.norm(v, axis=1, keepdims=True) + 1e-9
    corners = corners + v / nrm * OUTSET
    quad = [[round(float(x), 1), round(float(y), 1)] for x, y in corners]
    return quad, f"ok move_max={move.max():.0f}px"


def refit_corner(png_path: Path, quad, idx: int, est, win: float = 320.0):
    """Re-fit one corner from a rough estimate using adjacent-edge priors.

    Edge pixels in the window vote for the two adjacent edge directions
    (angle-gated around the priors, so text clutter is rejected); each
    group is TLS-fit and the corner is their intersection."""
    img = cv2.imread(str(png_path))
    h, w = img.shape[:2]
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    gray = cv2.GaussianBlur(gray, (3, 3), 0)
    q = np.array(quad, np.float64)
    prev = q[(idx + 3) % 4]
    nxt = q[(idx + 1) % 4]
    d1 = q[idx] - prev
    d1 = d1 / (np.linalg.norm(d1) + 1e-9)
    d2 = nxt - q[idx]
    d2 = d2 / (np.linalg.norm(d2) + 1e-9)
    cx, cy = float(est[0]), float(est[1])
    x0 = int(min(max(cx - win / 2, 0), w - win))
    y0 = int(min(max(cy - win / 2, 0), h - win))
    crop = gray[y0:y0 + int(win), x0:x0 + int(win)]
    edges = cv2.Canny(crop, 15, 45)
    gx = cv2.Sobel(crop, cv2.CV_64F, 1, 0, ksize=3)
    gy = cv2.Sobel(crop, cv2.CV_64F, 0, 1, ksize=3)
    ys, xs = np.nonzero(edges)
    groups: list = [[], []]
    for x, y in zip(xs, ys):
        g = np.array([gx[y, x], gy[y, x]])
        if np.linalg.norm(g) < 8.0:
            continue
        gn = g / (np.linalg.norm(g) + 1e-9)
        # Edge tangent candidates from the two priors (either polarity).
        s1 = abs(gn @ np.array([-d1[1], d1[0]]))
        s2 = abs(gn @ np.array([-d2[1], d2[0]]))
        ang1 = np.arccos(float(np.clip(s1, 0, 1))) * 180 / np.pi
        ang2 = np.arccos(float(np.clip(s2, 0, 1))) * 180 / np.pi
        if ang1 < 25 and ang1 <= ang2:
            groups[0].append([x + x0, y + y0])
        elif ang2 < 25 and ang2 < ang1:
            groups[1].append([x + x0, y + y0])
    lines = []
    for gpts in groups:
        if len(gpts) < 15:
            return None, f"group-few({len(gpts)})"
        n, c, _r = fit_line(np.array(gpts))
        lines.append((n, c))
    p = intersect(lines[0], lines[1])
    if p is None:
        return None, "parallel"
    if not (x0 + win * 0.15 < p[0] < x0 + win * 0.85
            and y0 + win * 0.15 < p[1] < y0 + win * 0.85):
        return None, f"outside-window({p[0]:.0f},{p[1]:.0f})"
    newq = [list(pt) for pt in quad]
    newq[idx] = [round(float(p[0]), 1), round(float(p[1]), 1)]
    if not convex([tuple(pt) for pt in newq]):
        return None, "nonconvex"
    move = float(np.linalg.norm(np.array(newq[idx]) - q[idx]))
    klim = max(w, h) / 2040.0
    if move > 200.0 * klim:
        return None, f"move{move:.0f}-too-far"
    return newq, f"ok move={move:.0f}px"


def cmd_shrink(args) -> int:
    """Shrink-wrap listed ids (or 'loose') inward to the first sharp step."""
    recs = load_jsons()
    if args and args[0] == "loose":
        ids = [sid for sid, r in recs.items()
               if r.get("gt_provenance", {}).get("note", "").find("resid=") >= 0
               and float(r["gt_provenance"]["note"].split("resid=")[1].split()[0]) >= 4.5]
    else:
        ids = args
    for sid in sorted(ids):
        rec = recs[sid]
        quad, note = shrink_wrap(IMG / rec["image"], rec["corners"])
        if quad is None:
            print(f"{sid}: shrink FAILED ({note}), kept")
            continue
        rec["corners"] = quad
        prov = rec.get("gt_provenance", {})
        prov.update({"corners": prov.get("corners", "") + "+shrinkwrap",
                     "confidence": "medium", "note": note})
        rec["gt_provenance"] = prov
        save_json(rec)
        print(f"{sid}: shrink {note}")
    return 0


def cmd_refit(args) -> int:
    """refit-corner <id> CORNER x,y [--win N]: local two-line corner refit."""
    ap = argparse.ArgumentParser()
    ap.add_argument("id")
    ap.add_argument("corner", choices=["TL", "TR", "BR", "BL"])
    ap.add_argument("est")
    ap.add_argument("--win", type=float, default=320.0)
    a = ap.parse_args(args)
    recs = load_jsons()
    rec = recs[a.id]
    idx = LABELS.index(a.corner)
    est = [float(v) for v in a.est.split(",")]
    newq, note = refit_corner(IMG / rec["image"], rec["corners"], idx, est,
                              win=a.win)
    if newq is None:
        print(f"{a.id} {a.corner}: refit FAILED ({note}), kept")
        return 1
    rec["corners"] = newq
    prov = rec.get("gt_provenance", {})
    prov.update({"corners": prov.get("corners", "") + f"+refit-{a.corner}",
                 "confidence": "high", "note": note})
    rec["gt_provenance"] = prov
    save_json(rec)
    print(f"{a.id} {a.corner}: {note} -> {newq[idx]}")
    return 0


def cmd_clamp(args) -> int:
    """clamp-border <id> [--margin N]: project near-border corners outward
    along their side edge so exiting paper edges meet the frame border."""
    ap = argparse.ArgumentParser()
    ap.add_argument("id")
    ap.add_argument("--margin", type=float, default=6.0)
    a = ap.parse_args(args)
    recs = load_jsons()
    rec = recs[a.id]
    W, H = rec["page_w"], rec["page_h"]
    q = [list(map(float, pt)) for pt in rec["corners"]]
    near = 15.0
    changed = []
    # (corner, edge endpoint A, edge endpoint B, axis, target, test):
    # slide the corner along its side edge until it meets the frame border.
    specs = [
        (0, 3, 0, "y", -a.margin, lambda p: p[1] < near),
        (1, 1, 2, "y", -a.margin, lambda p: p[1] < near),
        (2, 1, 2, "y", H - 1 + a.margin, lambda p: p[1] > H - 1 - near),
        (3, 3, 0, "y", H - 1 + a.margin, lambda p: p[1] > H - 1 - near),
        (0, 0, 1, "x", -a.margin, lambda p: p[0] < near),
        (3, 2, 3, "x", -a.margin, lambda p: p[0] < near),
        (1, 0, 1, "x", W - 1 + a.margin, lambda p: p[0] > W - 1 - near),
        (2, 2, 3, "x", W - 1 + a.margin, lambda p: p[0] > W - 1 - near),
    ]
    for ci, e1, e2, axis, target, test in specs:
        if not test(q[ci]):
            continue
        A = np.array(q[e1], float)
        B = np.array(q[e2], float)
        d = B - A
        ax = 0 if axis == "x" else 1
        if abs(d[ax]) < 1e-9:
            continue
        P = A + d * ((target - A[ax]) / d[ax])
        q[ci] = [round(float(P[0]), 1), round(float(P[1]), 1)]
        changed.append(f"{LABELS[ci]}->{q[ci]}")
    if changed:
        rec["corners"] = q
        prov = rec.get("gt_provenance", {})
        prov.update({"corners": prov.get("corners", "") + "+clamp-border",
                     "note": (prov.get("note", "") + " | " + ";".join(changed)).strip(" | ")})
        rec["gt_provenance"] = prov
        save_json(rec)
    print(f"{a.id}: {'NONE' if not changed else '; '.join(changed)}")
    return 0


def cmd_respread(args) -> int:
    """Force spread-merge init + snap for bound-volume ids (or 'volumes')."""
    recs = load_jsons()
    if args and args[0] == "volumes":
        ids = [sid for sid in recs if sid.startswith("IMG_2025")]
    else:
        ids = args
    for sid in sorted(ids):
        rec = recs[sid]
        img = png_of(rec)
        W, H = img.size
        s = VIEW_LONG / max(W, H)
        small = img.resize((round(W * s), round(H * s)), Image.BICUBIC)
        gray = cv2.GaussianBlur(cv2.cvtColor(np.array(small), cv2.COLOR_RGB2GRAY), (5, 5), 0)
        init = spread_init(gray, s)
        how = "spread-merge"
        if init is None:
            init = rect_init(gray, s)
            how = "spread-rect-fallback"
        if init is None:
            print(f"{sid}: no spread init possible, kept")
            continue
        quad, note, conf = try_snap(IMG / rec["image"], init)
        if quad is None:
            rec["corners"] = init
            prov = rec.get("gt_provenance", {})
            prov.update({"corners": f"init-only({how})", "confidence": "low",
                         "note": f"snap failed: {note}"})
            rec["gt_provenance"] = prov
            save_json(rec)
            print(f"{sid}: init-only({how}) conf=low ({note})")
            continue
        rec["corners"] = quad
        prov = rec.get("gt_provenance", {})
        prov.update({"corners": f"edge-snap-v1<{how}>", "confidence": conf or "medium",
                     "note": note})
        rec["gt_provenance"] = prov
        save_json(rec)
        print(f"{sid}: edge-snap-v1<{how}> conf={conf} ({note})")
    return 0


def cmd_reinit(args) -> int:
    """Reset listed ids (or 'low') to pending and re-propose."""
    recs = load_jsons()
    if args and args[0] == "low":
        ids = [sid for sid, r in recs.items()
               if r.get("gt_provenance", {}).get("confidence", "low") == "low"
               or r.get("gt_provenance", {}).get("corners", "").startswith("fallback")]
    elif args and args[0] == "volumes":
        ids = [sid for sid in recs if sid.startswith("IMG_2025")]
    elif args and args[0] == "marble":
        ids = [sid for sid in recs if sid.startswith("IMG_26") or sid.startswith("IMG_27")]
    else:
        ids = args
    for sid in sorted(ids):
        rec = recs[sid]
        rec["corners"] = None
        prov = rec.get("gt_provenance", {})
        prov.update({"corners": "pending"})
        rec["gt_provenance"] = prov
        save_json(rec)
        quad, method, conf, note = propose(rec)
        rec["corners"] = quad
        prov.update({"corners": method, "confidence": conf, "note": note})
        save_json(rec)
        print(f"{sid}: {method} conf={conf} ({note})")
    return 0


def sat_init(bgr_small: np.ndarray, scale: float):
    """Paper-mask quad via saturation (cream paper vs neutral marble).

    Returns (quad|None, area_frac)."""
    hsv = cv2.cvtColor(bgr_small, cv2.COLOR_BGR2HSV)
    S = hsv[:, :, 1]
    thr, _ = cv2.threshold(S, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    H, W = S.shape
    _, bw = cv2.threshold(S, thr, 255, cv2.THRESH_BINARY)
    kclose = cv2.getStructuringElement(cv2.MORPH_RECT, (9, 9))
    kopen = cv2.getStructuringElement(cv2.MORPH_RECT, (5, 5))
    m = cv2.morphologyEx(bw, cv2.MORPH_CLOSE, kclose)
    m = cv2.morphologyEx(m, cv2.MORPH_OPEN, kopen)
    cnts, _ = cv2.findContours(m, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    if not cnts:
        return None, 0.0
    c = max(cnts, key=cv2.contourArea)
    area = cv2.contourArea(c)
    frac = area / (W * H)
    if frac < 0.05 or frac > 0.97:
        return None, frac
    hull = cv2.convexHull(c)
    for eps in (0.01, 0.02, 0.03, 0.05, 0.08, 0.12):
        approx = cv2.approxPolyDP(hull, eps * cv2.arcLength(hull, True), True)
        if len(approx) == 4 and cv2.isContourConvex(approx):
            q = order_tl_tr_br_bl(approx.reshape(4, 2).astype(np.float64) / scale)
            return [[round(float(x), 1), round(float(y), 1)] for x, y in q], frac
    return None, frac


SNAP_PASSES = [
    {"name": "std", "canny": (40, 120), "blur_k": 5,
     "band_k": 40.0, "move_k": 120.0, "min_pts": 40},
    {"name": "low-contrast", "canny": (15, 45), "blur_k": 3,
     "band_k": 60.0, "move_k": 150.0, "min_pts": 25},
]


def try_snap(png_path: Path, init):
    """Try snap passes in order; returns (quad|None, note, conf)."""
    notes = []
    for p in SNAP_PASSES:
        quad, note, conf, _resid = snap_quad(png_path, init, canny=p["canny"],
                                    blur_k=p["blur_k"], band_k=p["band_k"],
                                    move_k=p["move_k"], min_pts=p["min_pts"])
        if quad is not None:
            tag = f" [{p['name']}]" if p["name"] != "std" else ""
            return quad, note + tag, conf
        notes.append(f"{p['name']}:{note}")
    return None, " / ".join(notes), None


def cmd_init(_args) -> int:
    recs = load_jsons()
    for sid in sorted(recs):
        rec = recs[sid]
        if rec.get("corners"):
            print(f"{sid}: already annotated, skip")
            continue
        quad, method, conf, note = propose(rec)
        rec["corners"] = quad
        prov = rec.get("gt_provenance", {})
        prov.update({"corners": method, "confidence": conf, "note": note,
                     "orientation": prov.get("orientation", "pending")})
        rec["gt_provenance"] = prov
        save_json(rec)
        print(f"{sid}: {method} conf={conf} ({note})")
    return 0


def cmd_snap(args) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("ids", nargs="*")
    ap.add_argument("--band-k", type=float, default=None)
    ap.add_argument("--pass", dest="spass", default=None,
                    choices=["std", "low-contrast"])
    a = ap.parse_args(args)
    recs = load_jsons()
    ids = sorted(recs) if (a.ids and a.ids[0] == "all") else a.ids
    passes = SNAP_PASSES
    if a.spass:
        passes = [p for p in SNAP_PASSES if p["name"] == a.spass]
    for sid in ids:
        rec = recs[sid]
        init = rec.get("corners")
        if not init:
            print(f"{sid}: no init corners, skip")
            continue
        quad, note, conf = None, "", None
        for p in passes:
            kw: dict = {"canny": p["canny"], "blur_k": p["blur_k"],
                        "band_k": p["band_k"] if a.band_k is None else a.band_k,
                        "move_k": p["move_k"], "min_pts": p["min_pts"]}
            quad, note, conf, _r = snap_quad(IMG / rec["image"], init, **kw)
            if quad is not None:
                break
        if quad is None:
            print(f"{sid}: snap FAILED ({note}), kept init")
            continue
        rec["corners"] = quad
        prov = rec.get("gt_provenance", {})
        prov.update({"corners": prov.get("corners", "") + "+snap-polish",
                     "confidence": conf or "medium", "note": note})
        rec["gt_provenance"] = prov
        save_json(rec)
        print(f"{sid}: snapped conf={conf} ({note})")
    return 0


def cmd_labels(args) -> int:
    """apply-labels <tsv>: batch type/orientation/flags/provenance update.

    TSV columns (tab-separated, header required):
      id  type  orientation  add_flags  drop_flags  method  confidence  note
    Empty cells leave the field unchanged; add_flags/drop_flags are
    comma-separated. type sets the type:* flag (empty keeps current)."""
    import csv
    recs = load_jsons()
    n = 0
    with open(args[0], newline="") as f:
        for row in csv.DictReader(f, delimiter="\t"):
            sid = row["id"]
            rec = recs[sid]
            if row.get("type"):
                flags = [x for x in rec.get("flags", []) if not x.startswith("type:")]
                flags.append(f"type:{row['type']}")
                rec["flags"] = flags
            if row.get("orientation"):
                rec["orientation"] = int(row["orientation"])
            for key, op in (("add_flags", True), ("drop_flags", False)):
                for fl in (row.get(key) or "").split(","):
                    fl = fl.strip()
                    if not fl:
                        continue
                    if op:
                        if fl not in rec["flags"]:
                            rec["flags"].append(fl)
                    else:
                        rec["flags"] = [x for x in rec["flags"] if x != fl]
            prov = rec.get("gt_provenance", {})
            if row.get("method"):
                prov["corners"] = row["method"]
            if row.get("confidence"):
                prov["confidence"] = row["confidence"]
            if row.get("note"):
                prev = prov.get("note", "")
                prov["note"] = (prev + " | " + row["note"]).strip(" | ") if prev else row["note"]
            if row.get("orientation"):
                prov["orientation"] = "read-from-text"
            rec["gt_provenance"] = prov
            save_json(rec)
            n += 1
    print(f"labeled {n} records from {args[0]}")
    return 0


def draw_quad(d: ImageDraw.ImageDraw, q, s: float, color, width=2):
    pts = [(x * s, y * s) for x, y in q]
    d.polygon(pts, outline=color, width=width)
    for i, (cx, cy) in enumerate(pts):
        d.ellipse([cx - 5, cy - 5, cx + 5, cy + 5], outline=color, width=2)
        d.text((cx + 7, cy - 7), LABELS[i], fill=color)


def cmd_overlays(args) -> int:
    out = Path(args[0]) if args else WORK / "overlays"
    out.mkdir(parents=True, exist_ok=True)
    recs = load_jsons()
    for sid in sorted(recs):
        rec = recs[sid]
        img = png_of(rec)
        W, H = img.size
        s = VIEW_LONG / max(W, H)
        v = img.resize((round(W * s), round(H * s)), Image.BICUBIC)
        d = ImageDraw.Draw(v)
        if rec.get("corners"):
            draw_quad(d, rec["corners"], s, (255, 0, 0), 2)
        else:
            d.text((10, 10), "NO corners", fill=(255, 0, 0))
        flags = ",".join(rec.get("flags", []))
        d.text((10, v.height - 22),
               f"{sid} {W}x{H} {flags} ori={rec.get('orientation')}",
               fill=(255, 255, 0))
        v.save(str(out / f"{sid}.jpg"), quality=82)
        if rec.get("corners"):
            zdir = out / "zoom"
            zdir.mkdir(exist_ok=True)
            size = 500
            for i, (cx, cy) in enumerate(rec["corners"]):
                x0 = int(min(max(cx - size / 2, 0), W - size))
                y0 = int(min(max(cy - size / 2, 0), H - size))
                crop = img.crop((x0, y0, x0 + size, y0 + size))
                dr = ImageDraw.Draw(crop)
                ex, ey = cx - x0, cy - y0
                dr.line([ex - 40, ey, ex + 40, ey], fill=(255, 0, 0), width=2)
                dr.line([ex, ey - 40, ex, ey + 40], fill=(255, 0, 0), width=2)
                dr.text((8, 8), f"{sid} {LABELS[i]} ({cx:.0f},{cy:.0f})",
                        fill=(255, 255, 0))
                crop.save(str(zdir / f"{sid}-{LABELS[i]}.jpg"), quality=88)
    print(f"overlays -> {out} ({len(recs)} ids)")
    return 0


def cmd_zoom(args) -> int:
    size = 500
    if "--size" in args:
        k = args.index("--size")
        size = int(args[k + 1])
        args = args[:k] + args[k + 2:]
    sid, pts = args[0], args[1:]
    recs = load_jsons()
    rec = recs[sid]
    img = png_of(rec)
    W, H = img.size
    out = WORK / "overlays" / "zoom"
    out.mkdir(parents=True, exist_ok=True)
    for i, pt in enumerate(pts):
        cx, cy = (float(v) for v in pt.split(","))
        x0 = int(min(max(cx - size / 2, 0), W - size))
        y0 = int(min(max(cy - size / 2, 0), H - size))
        crop = img.crop((x0, y0, x0 + size, y0 + size))
        dr = ImageDraw.Draw(crop)
        ex, ey = cx - x0, cy - y0
        dr.line([ex - 40, ey, ex + 40, ey], fill=(255, 0, 0), width=2)
        dr.line([ex, ey - 40, ex, ey + 40], fill=(255, 0, 0), width=2)
        lab = LABELS[i] if i < 4 else f"C{i}"
        dr.text((8, 8), f"{sid} {lab} ({cx:.0f},{cy:.0f})", fill=(255, 255, 0))
        crop.save(str(out / f"{sid}-{lab}.jpg"), quality=88)
        print(f"{lab}: full-px ({cx:.0f},{cy:.0f}) win x0={x0} y0={y0}")
    return 0


def cmd_setcorner(args) -> int:
    """set-corner <id> CORNER x,y [--method M]: hand-place one corner."""
    ap = argparse.ArgumentParser()
    ap.add_argument("id")
    ap.add_argument("corner", choices=["TL", "TR", "BR", "BL"])
    ap.add_argument("xy")
    ap.add_argument("--method", default="hand-set-zoom-crop")
    a = ap.parse_args(args)
    recs = load_jsons()
    rec = recs[a.id]
    q = [list(map(float, pt)) for pt in rec["corners"]]
    idx = LABELS.index(a.corner)
    q[idx] = [round(float(v), 1) for v in a.xy.split(",")]
    if not convex([tuple(pt) for pt in q]):
        print(f"{a.id}: WARNING nonconvex after set, kept anyway")
    rec["corners"] = q
    prov = rec.get("gt_provenance", {})
    prov.update({"corners": prov.get("corners", "") + f"+{a.method}-{a.corner}",
                 "confidence": "high"})
    rec["gt_provenance"] = prov
    save_json(rec)
    print(f"{a.id} {a.corner} -> {q[idx]}")
    return 0


def cmd_set(args) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("id")
    ap.add_argument("--corners", nargs=4, default=None)
    ap.add_argument("--type", default=None)
    ap.add_argument("--add-flag", action="append", default=[])
    ap.add_argument("--drop-flag", action="append", default=[])
    ap.add_argument("--orientation", type=int, default=None)
    ap.add_argument("--method", default=None)
    ap.add_argument("--confidence", default=None,
                    choices=["high", "medium", "low"])
    ap.add_argument("--note", default=None)
    ap.add_argument("--exclude", default=None)
    a = ap.parse_args(args)
    recs = load_jsons()
    if a.id not in recs:
        print(f"unknown id {a.id}")
        return 1
    rec = recs[a.id]
    if a.corners:
        rec["corners"] = [[round(float(v), 1) for v in pt.split(",")]
                          for pt in a.corners]
    flags = [f for f in rec.get("flags", [])]
    if a.type:
        flags = [f for f in flags if not f.startswith("type:")] + [f"type:{a.type}"]
    for f in a.drop_flag:
        flags = [x for x in flags if x != f]
    for f in a.add_flag:
        if f not in flags:
            flags.append(f)
    rec["flags"] = flags
    if a.orientation is not None:
        rec["orientation"] = a.orientation
    prov = rec.get("gt_provenance", {})
    if a.method:
        prov["corners"] = a.method
    if a.confidence:
        prov["confidence"] = a.confidence
    if a.note is not None:
        prov["note"] = a.note
    if a.exclude:
        prov["corners"] = "excluded"
        prov["note"] = a.exclude
    rec["gt_provenance"] = prov
    save_json(rec)
    print(f"updated {a.id}: corners={rec['corners']} ori={rec['orientation']} "
          f"flags={rec['flags']} prov={prov}")
    return 0


def cmd_verify(args) -> int:
    out = Path(args[0]) if args else WORK / "verify"
    out.mkdir(parents=True, exist_ok=True)
    recs = load_jsons()
    n = 0
    for sid in sorted(recs):
        rec = recs[sid]
        if rec.get("gt_provenance", {}).get("corners") == "excluded":
            continue
        if not rec.get("corners"):
            print(f"  skip {sid}: no corners annotated")
            continue
        img = png_of(rec)
        W, H = img.size
        s = VIEW_LONG / max(W, H)
        v = img.resize((round(W * s), round(H * s)), Image.BICUBIC)
        d = ImageDraw.Draw(v)
        draw_quad(d, rec["corners"], s, (0, 255, 0), 2)
        d.text((10, v.height - 22),
               f"{sid} {','.join(rec.get('flags', []))} ori={rec.get('orientation')}",
               fill=(0, 255, 0))
        v.save(str(out / f"v-{sid}.jpg"), quality=85)
        n += 1
    print(f"verified {n} -> {out}")
    return 0


def main() -> int:
    cmd = sys.argv[1] if len(sys.argv) > 1 else "init"
    if cmd == "init":
        return cmd_init(sys.argv[2:])
    if cmd == "reinit":
        return cmd_reinit(sys.argv[2:])
    if cmd == "respread":
        return cmd_respread(sys.argv[2:])
    if cmd == "snap":
        return cmd_snap(sys.argv[2:])
    if cmd == "set-corner":
        return cmd_setcorner(sys.argv[2:])
    if cmd == "apply-labels":
        return cmd_labels(sys.argv[2:])
    if cmd == "refit":
        return cmd_refit(sys.argv[2:])
    if cmd == "shrink":
        return cmd_shrink(sys.argv[2:])
    if cmd == "clamp":
        return cmd_clamp(sys.argv[2:])
    if cmd == "overlays":
        return cmd_overlays(sys.argv[2:])
    if cmd == "zoom":
        return cmd_zoom(sys.argv[2:])
    if cmd == "set":
        return cmd_set(sys.argv[2:])
    if cmd == "verify":
        return cmd_verify(sys.argv[2:])
    print("unknown cmd", cmd)
    return 1


if __name__ == "__main__":
    sys.exit(main())
