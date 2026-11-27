#!/usr/bin/env python3
"""Annotation sheets for field50 v2 GT (S5/S6/S8). English code/comments.

For each image picks an init quad (largest convex valid quad among
classic quad, prod hull quad, DocQuad quad) and renders one sheet row:
small full view + 4 corner zoom crops (700px, grid every 50px labelled
every 100px, red crosshair at init corner). The annotator reads corrected
corner pixels off the crops; `field50_gt.py set` writes the GT.
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

from PIL import Image, ImageDraw

EV = Path("/tmp/entropia-ml/field50_eval")
IMG = EV / "images"
LABELS = ["TL", "TR", "BR", "BL"]
CROP = 700


def valid_convex(q) -> bool:
    if not q or len(q) != 4:
        return False
    try:
        pts = [(float(p[0]), float(p[1])) for p in q]
    except (TypeError, IndexError):
        return False
    if any(not (0 <= x <= 1530 and 0 <= y <= 2040) for x, y in pts):
        return False
    def orient(a, b, c):
        return (b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0])
    s = 0
    for i in range(4):
        cr = orient(pts[i], pts[(i + 1) % 4], pts[(i + 2) % 4])
        if abs(cr) <= 1e-9:
            return False
        sgn = 1 if cr > 0 else -1
        if s == 0:
            s = sgn
        elif s != sgn:
            return False
    area = abs(sum(pts[i][0] * pts[(i + 1) % 4][1] - pts[(i + 1) % 4][0] * pts[i][1]
                   for i in range(4))) / 2
    return area > 10000


def area(q) -> float:
    try:
        return abs(sum(q[i][0] * q[(i + 1) % 4][1] - q[(i + 1) % 4][0] * q[i][1]
                       for i in range(4))) / 2
    except (TypeError, IndexError):
        return -1.0


def init_quad(iid: str):
    cla = json.loads((EV / "classic" / f"{iid}.json").read_text())
    neu = json.loads((EV / "neural" / f"{iid}.json").read_text())
    cands = [cla.get("quad"), cla.get("prod_corner_quad"), neu.get("quad")]
    best, best_a = None, -1.0
    for q in cands:
        if valid_convex(q):
            a = area(q)
            if a > best_a:
                best, best_a = q, a
    return best


def crop_with_grid(img: Image.Image, cx: float, cy: float, label: str):
    W, H = img.size
    x0 = int(min(max(cx - CROP / 2, 0), W - CROP))
    y0 = int(min(max(cy - CROP / 2, 0), H - CROP))
    crop = img.crop((x0, y0, x0 + CROP, y0 + CROP))
    d = ImageDraw.Draw(crop)
    for gx in range(0, CROP + 1, 50):
        major = gx % 100 == 0
        d.line([gx, 0, gx, CROP], fill=(80, 80, 80), width=1)
        if major:
            d.text((gx + 2, 2), str(x0 + gx), fill=(255, 255, 0))
    for gy in range(0, CROP + 1, 50):
        d.line([0, gy, CROP, gy], fill=(80, 80, 80), width=1)
        if gy % 100 == 0:
            d.text((2, gy + 2), str(y0 + gy), fill=(255, 255, 0))
    ex, ey = cx - x0, cy - y0
    d.line([ex - 60, ey, ex + 60, ey], fill=(255, 0, 0), width=2)
    d.line([ex, ey - 60, ex, ey + 60], fill=(255, 0, 0), width=2)
    d.text((8, CROP - 22), f"{label} init=({cx:.0f},{cy:.0f}) x0={x0} y0={y0}",
           fill=(255, 80, 80))
    return crop


def sheet_row(iid: str, g: dict) -> Image.Image:
    img = Image.open(str(IMG / g["image"])).convert("RGB")
    W, H = img.size
    init = init_quad(iid)
    if init is None:
        init = [[W * 0.1, H * 0.1], [W * 0.9, H * 0.1],
                [W * 0.9, H * 0.9], [W * 0.1, H * 0.9]]
    full = img.resize((380, round(380 * H / W)))
    d = ImageDraw.Draw(full)
    sx = full.width / W
    pts = [(x * sx, y * sx) for x, y in init]
    d.polygon(pts, outline=(255, 0, 0), width=2)
    d.text((8, 8), iid, fill=(255, 255, 0))
    crops = [crop_with_grid(img, x, y, lab)
             .resize((380, 380)) for (x, y), lab in zip(init, LABELS)]
    row = Image.new("RGB", (380 * 5, max(full.height, 380)), (0, 0, 0))
    row.paste(full, (0, 0))
    for k, c in enumerate(crops):
        row.paste(c, (380 * (k + 1), 0))
    return row


def main() -> int:
    out = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("/tmp/ann_sheets")
    out.mkdir(parents=True, exist_ok=True)
    gts = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted(IMG.glob("*.json"))}
    ids = sorted(gts)
    for g0 in range(0, 50, 5):
        rows = [sheet_row(i, gts[i]) for i in ids[g0:g0 + 5]]
        m = Image.new("RGB", (rows[0].width, rows[0].height * len(rows)))
        for k, r in enumerate(rows):
            m.paste(r, (0, k * rows[0].height))
        m.save(str(out / f"ann_{g0 // 5:02d}.jpg"), quality=80)
        print(f"wrote ann_{g0 // 5:02d}.jpg: {ids[g0:g0 + 5]}")
    # dump inits for the record
    rec = {i: init_quad(i) for i in ids}
    (out / "inits.json").write_text(json.dumps(rec, indent=1))
    return 0


if __name__ == "__main__":
    sys.exit(main())
