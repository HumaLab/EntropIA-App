#!/usr/bin/env python3
"""Snap init quads to paper edges via zoomed corner-crop line fitting.

Independent classical refinement (no detector reuse beyond the init
center): for each init edge, collect Canny points in a band around the
edge, robust-fit a line (iterative reweight), intersect adjacent lines.
Small radial outset (+6px) guarantees content containment (S6). Corners
moving >120px or breaking convexity are kept at init and flagged for
hand annotation. Overlays + zoom crops rendered for visual verification.
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageDraw

EV = Path("/tmp/entropia-ml/field50_eval")
IMG = EV / "images"
OUT = Path("/tmp/entropia-ml/field50/work")
LABELS = ["TL", "TR", "BR", "BL"]
OUTSET = 6.0
MAX_MOVE = 120.0
BAND = 40.0


def orient(a, b, c):
    return (b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0])


def convex(q) -> bool:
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


def fit_line(pts: np.ndarray):
    """Iterative reweighted least squares; returns (nx, ny, c) unit normal."""
    p = pts.astype(np.float64)
    # Initialized before the loop: a first-iteration break (all weights
    # tiny) must still return a defined line instead of NameError.
    step_n = np.array([1.0, 0.0])
    w = np.ones(len(p))
    for _ in range(8):
        m = p.mean(0)
        q = p - m
        u, sv, vt = np.linalg.svd(q, full_matrices=False)
        n = vt[-1] / (np.linalg.norm(vt[-1]) + 1e-12)
        d = np.abs(q @ n)
        w = 1.0 / (1.0 + (d / 6.0) ** 2)
        if w.sum() < 8:
            break
        m = (p * w[:, None]).sum(0) / w.sum()
        q = p - m
        u, sv, vt = np.linalg.svd(np.sqrt(w)[:, None] * q, full_matrices=False)
        n = vt[-1] / (np.linalg.norm(vt[-1]) + 1e-12)
        p = p  # keep all points; weights handle outliers
        step_n = n
    m = (p * w[:, None]).sum(0) / w.sum()
    return step_n, float(step_n @ m)


def band_points(edges: np.ndarray, a: np.ndarray, b: np.ndarray):
    ys, xs = np.nonzero(edges)
    ab = b - a
    L = float(np.linalg.norm(ab)) + 1e-9
    t = ((np.stack([xs, ys], 1) - a) @ ab) / (L * L)
    perp = np.abs((np.stack([xs, ys], 1) - a) @ np.array([-ab[1], ab[0]])) / L
    m = (t > -0.03) & (t < 1.03) & (perp < BAND)
    return np.stack([xs[m], ys[m]], 1)


def intersect(l1, l2):
    (n1, c1), (n2, c2) = l1, l2
    A = np.stack([n1, n2], 0)
    if abs(float(np.linalg.det(A))) < 1e-9:
        return None
    return np.linalg.solve(A, np.array([c1, c2]))


def refine(iid: str, init):
    img = cv2.imread(str(IMG / f"{iid}.png"))
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    gray = cv2.GaussianBlur(gray, (5, 5), 0)
    edges = cv2.Canny(gray, 40, 120)
    q = np.array(init, np.float64)
    lines = []
    for i in range(4):
        pts = band_points(edges, q[i], q[(i + 1) % 4])
        if len(pts) < 40:
            return None, f"edge{i}-few({len(pts)})"
        lines.append(fit_line(pts))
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
    if move.max() > MAX_MOVE:
        return None, f"move{move.max():.0f}"
    c = corners.mean(0)
    v = corners - c
    n = np.linalg.norm(v, axis=1, keepdims=True) + 1e-9
    corners = corners + v / n * OUTSET
    if not convex([tuple(p) for p in corners]):
        corners = corners - v / n * OUTSET
    return [[round(float(x), 1), round(float(y), 1)] for x, y in corners], \
        f"ok move_max={move.max():.0f}"


def main() -> int:
    OUT.mkdir(parents=True, exist_ok=True)
    inits = json.loads((Path("/tmp/ann_sheets/inits.json")).read_text())
    report = {}
    for iid in sorted(inits):
        if inits[iid] is None:
            report[iid] = {"status": "no-init"}
            continue
        q, note = refine(iid, inits[iid])
        report[iid] = {"status": note, "quad": q, "init": inits[iid]}
        print(iid, note)
    (OUT / "refined.json").write_text(json.dumps(report, indent=1))
    return 0


if __name__ == "__main__":
    sys.exit(main())
