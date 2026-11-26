#!/usr/bin/env python3
"""Real-photo ground truth for T8 (S5/S6/S8): inspect stored quads, annotate pages.

Privacy: every image stays under /tmp/entropia-ml/real*. The repo only gets
this script and aggregate numbers. Derived edit-*.jpg files are ignored.

Inputs:
  /tmp/entropia-ml/real/files/photos/{doc-*.jpg,photo-*.jpg}  (originals only)
  /tmp/entropia-ml/real/entropia.db  (files + edit_state join)

Coordinate frame: quads in edit_state are normalized TL,TR,BR,BL over the
EXIF-oriented original (see ImageEdit.kt APPLY_ORDER: oriented-original ->
quad -> rotation -> straighten -> filter; EditMath docs). All 23 originals
are EXIF-normal 3060x4080, so stored frame == file pixels. quarterTurns =
clockwise quarter turns applied AFTER the warp.

GT schema mirrors make_synthetic.py (corners px TL,TR,BR,BL in the
decoded/EXIF-applied frame, orientation = clockwise rotation present in the
image), plus a gt_provenance block recording verified vs hand-annotated.

Usage:
  python3 -I real_gt.py overlays   # render gt_check/ overlays + plain views
  python3 -I real_gt.py verify      # re-render overlays from gt/*.json (green)
  python3 -I real_gt.py zoom <name> x1,y1 x2,y2 x3,y3 x4,y4 [--size N]
                                   # full-res crops around estimates for annotation
GT JSONs in gt/ are written by hand (exact corners) after inspection.
"""
from __future__ import annotations

import json
import sqlite3
import sys
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont, ImageOps

REAL = Path("/tmp/entropia-ml/real")
PHOTOS = REAL / "files" / "photos"
DB = REAL / "entropia.db"
GT = REAL / "gt"
CHECK = REAL / "gt_check"

VIEW_LONG = 2040  # inspection long edge (1024px views hid ~40px edge errors)


def load_stored() -> dict:
    """{basename: {quad|None, quarterTurns, straighten, auto, mode, has_edit}}."""
    con = sqlite3.connect(str(DB))
    out = {}
    for rel, page_id, item_id, edit_json in con.execute(
        "SELECT f.rel_path, f.page_id, f.item_id, e.edit_json FROM files f "
        "LEFT JOIN edit_state e ON e.target_id = COALESCE(f.page_id, f.item_id) "
        "WHERE f.role='original' ORDER BY f.rel_path"
    ):
        name = Path(rel).name
        if name.startswith("edit-"):
            continue
        rec = {"quad": None, "quarterTurns": None, "has_edit": edit_json is not None}
        if edit_json:
            ej = json.loads(edit_json)
            rec["quad"] = [[p["x"], p["y"]] for p in ej["quad"]] if "quad" in ej else None
            rec["quarterTurns"] = ej.get("quarterTurns")
            rec["straighten"] = ej.get("straighten")
            rec["auto"] = ej.get("auto")
            rec["mode"] = ej.get("mode")
        out[name] = rec
    con.close()
    return out


def originals() -> list[Path]:
    return sorted([p for p in PHOTOS.glob("*.jpg")
                   if not p.name.startswith("edit-")
                   and (p.name.startswith("doc-") or p.name.startswith("photo-"))])


def decoded(p: Path) -> Image.Image:
    return ImageOps.exif_transpose(Image.open(str(p)).convert("RGB"))


def view_of(img: Image.Image) -> tuple[Image.Image, float]:
    s = VIEW_LONG / max(img.size)
    v = img.resize((round(img.width * s), round(img.height * s)), Image.BICUBIC)
    return v, s


def cmd_overlays() -> int:
    stored = load_stored()
    CHECK.mkdir(parents=True, exist_ok=True)
    for p in originals():
        img = decoded(p)
        v, s = view_of(img)
        plain = v.copy()
        plain.save(str(CHECK / (p.stem + ".plain.jpg")), quality=82)
        d = ImageDraw.Draw(v)
        rec = stored.get(p.name, {})
        q = rec.get("quad")
        if q:
            pts = [(x * img.width * s, y * img.height * s) for x, y in q]
            d.polygon(pts, outline=(255, 0, 0), width=3)
            for i, (cx, cy) in enumerate(pts):
                d.ellipse([cx - 8, cy - 8, cx + 8, cy + 8], fill=(255, 0, 0))
                d.text((cx + 10, cy - 10), ["TL", "TR", "BR", "BL"][i], fill=(255, 0, 0))
        else:
            d.text((10, 10), "NO edit_state quad", fill=(255, 0, 0))
        d.text((10, v.height - 24),
               f"{p.name} qTurns={rec.get('quarterTurns')} auto={rec.get('auto')}",
               fill=(255, 255, 0))
        v.save(str(CHECK / (p.stem + ".overlay.jpg")), quality=82)
        print(f"wrote {p.name} quad={'yes' if q else 'NO'}")
    return 0


def cmd_verify() -> int:
    """Re-render gt/*.json corners (green) + stored quad (red, thin) for review."""
    CHECK.mkdir(parents=True, exist_ok=True)
    stored = load_stored()
    for gf in sorted(GT.glob("*.json")):
        g = json.loads(gf.read_text())
        if g.get("gt_provenance", {}).get("corners") == "excluded":
            continue
        p = PHOTOS / g["image"]
        img = decoded(p)
        v, s = view_of(img)
        d = ImageDraw.Draw(v)
        sq = stored.get(p.name, {}).get("quad")
        if sq:
            pts = [(x * img.width * s, y * img.height * s) for x, y in sq]
            d.polygon(pts, outline=(255, 0, 0), width=1)
        gt = [(x * s, y * s) for x, y in g["corners"]]
        d.polygon(gt, outline=(0, 255, 0), width=2)
        for i, (cx, cy) in enumerate(gt):
            d.ellipse([cx - 6, cy - 6, cx + 6, cy + 6], outline=(0, 255, 0), width=2)
            d.text((cx + 8, cy - 8), ["TL", "TR", "BR", "BL"][i], fill=(0, 255, 0))
        d.text((10, v.height - 24), f"{p.name} ori={g['orientation']}", fill=(0, 255, 0))
        v.save(str(CHECK / ("gt-" + Path(g['image']).stem + ".jpg")), quality=85)
        print(f"verified {g['image']}")
    return 0


def cmd_zoom(args: list[str]) -> int:
    """zoom <name> x1,y1 ... [--size N]: full-res crops around estimates."""
    size = 500
    if "--size" in args:
        i = args.index("--size")
        size = int(args[i + 1])
        args = args[:i] + args[i + 2:]
    name, pts = args[0], args[1:]
    est = [[float(v) for v in pt.split(",")] for pt in pts]
    img = decoded(PHOTOS / name)
    W, H = img.size
    d = Path("/tmp/entropia-ml/real/gt_check")
    d.mkdir(parents=True, exist_ok=True)
    labels = ["TL", "TR", "BR", "BL", "C1", "C2", "C3", "C4"]
    for i, (nx, ny) in enumerate(est):
        lab = labels[i] if i < len(labels) else f"C{i}"
        cx, cy = nx * W, ny * H
        x0 = int(min(max(cx - size / 2, 0), W - size))
        y0 = int(min(max(cy - size / 2, 0), H - size))
        crop = img.crop((x0, y0, x0 + size, y0 + size))
        dr = ImageDraw.Draw(crop)
        ex, ey = cx - x0, cy - y0
        dr.line([ex - 30, ey, ex + 30, ey], fill=(255, 0, 0), width=2)
        dr.line([ex, ey - 30, ex, ey + 30], fill=(255, 0, 0), width=2)
        dr.text((8, 8), f"{name} {lab} est=({nx:.4f},{ny:.4f})", fill=(255, 255, 0))
        crop.save(str(d / f"zoom-{Path(name).stem}-{lab}.jpg"), quality=88)
        print(f"crop {i}: full-px estimate ({cx:.0f},{cy:.0f}) window x0={x0} y0={y0}")
    return 0


def main() -> int:
    cmd = sys.argv[1] if len(sys.argv) > 1 else "overlays"
    if cmd == "overlays":
        return cmd_overlays()
    if cmd == "verify":
        return cmd_verify()
    if cmd == "zoom":
        return cmd_zoom(sys.argv[2:])
    print("unknown cmd", cmd)
    return 1


if __name__ == "__main__":
    sys.exit(main())
