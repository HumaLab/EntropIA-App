#!/usr/bin/env python3
"""Field50 GT re-annotation helper (T8/D6; S5/S6/S8). English code/comments.

Privacy: every image stays under /tmp/entropia-ml/field50*. The repo only
gets this script and aggregate numbers -- never the photos.

Eval layout: /tmp/entropia-ml/field50_eval/images/<id>.png + <id>.json
(full-res user photos, EXIF-applied, 1530x2040 PNG; GT corners in PNG px
TL,TR,BR,BL). Detector mirrors: ../classic/<id>.json (EvalHarnessTest,
classic quad + prod P4/P6 fields) and ../neural/<id>.json (run_neural.py,
DocQuad quad + confidence).

New GT semantics (user intent): auto-crop removes everything that is not
the document. Open book/magazine spread -> OUTER boundary of the whole
spread (both pages incl. gutter, page edges, visible margins), never
cutting into pages; fingers on margins may remain. Stack -> top sheet if
clearly delimited, else outer boundary of the stack. Single -> page quad.
Curved/bulging edges -> quad containing all page content with minimal
background, flagged "curved". Flags: type:<single|spread|cover|stack>,
fingers, curved.

Usage:
  python3 -I field50_gt.py overlays [outdir]  # triage: oldGT/classic/DQ
  python3 -I field50_gt.py zoom <id> TL,TR,BR,BL --size N
  python3 -I field50_gt.py set <id> --corners x1,y1 ... --type spread \
      [--fingers] [--curved] [--note TXT] [--orientation DEG]
  python3 -I field50_gt.py verify [outdir]  # green GT overlays + zoom sheet
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

from PIL import Image, ImageDraw

EV = Path("/tmp/entropia-ml/field50_eval")
IMG = EV / "images"
CLA = EV / "classic"
NEU = EV / "neural"
SHEET = Path("/tmp/entropia-ml/field50")

VIEW_LONG = 1020
LABELS = ["TL", "TR", "BR", "BL"]
COLORS = {"gt": (0, 255, 0), "classic": (255, 0, 0), "dq": (0, 200, 255)}


def load() -> tuple[dict, dict, dict]:
    gts = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted(IMG.glob("*.json"))}
    cla = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted(CLA.glob("*.json"))} if CLA.is_dir() else {}
    neu = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted(NEU.glob("*.json"))} if NEU.is_dir() else {}
    return gts, cla, neu


def quad_of(entry: dict | None, key: str = "quad"):
    if not entry:
        return None
    q = entry.get(key)
    if not q or len(q) != 4 or q == [[0, 0]] * 4:
        return None
    try:
        return [(float(p[0]), float(p[1])) for p in q]
    except (TypeError, IndexError):
        return None


def draw_quad(d: ImageDraw.ImageDraw, q, s: float, color, width=2):
    pts = [(x * s, y * s) for x, y in q]
    d.polygon(pts, outline=color, width=width)
    for i, (cx, cy) in enumerate(pts):
        d.ellipse([cx - 5, cy - 5, cx + 5, cy + 5], outline=color, width=2)
        d.text((cx + 7, cy - 7), LABELS[i], fill=color)


def cmd_overlays(args: list[str]) -> int:
    out = Path(args[0]) if args else SHEET / "gt_check_v2"
    out.mkdir(parents=True, exist_ok=True)
    gts, cla, neu = load()
    for i, iid in enumerate(sorted(gts)):
        g = gts[iid]
        p = IMG / g["image"]
        img = Image.open(str(p)).convert("RGB")
        s = VIEW_LONG / max(img.size)
        v = img.resize((round(img.width * s), round(img.height * s)))
        d = ImageDraw.Draw(v)
        gq = quad_of(g, "corners")
        if gq and not (len(gq) == 4 and all(x == 0 and y == 0 for x, y in gq)):
            draw_quad(d, gq, s, COLORS["gt"], 2)
        cq = quad_of(cla.get(iid))
        if cq:
            draw_quad(d, cq, s, COLORS["classic"], 1)
        nq = quad_of(neu.get(iid))
        if nq:
            draw_quad(d, nq, s, COLORS["dq"], 1)
        flags = ",".join(g.get("flags", []))
        d.text((10, v.height - 22),
               f"{iid} {flags} classic={'y' if cq else 'n'} dq={'y' if nq else 'n'}",
               fill=(255, 255, 0))
        v.save(str(out / f"{iid}.jpg"), quality=82)
    print(f"wrote {len(gts)} to {out}")
    return 0


def cmd_zoom(args: list[str]) -> int:
    size = 500
    if "--size" in args:
        k = args.index("--size")
        size = int(args[k + 1])
        args = args[:k] + args[k + 2:]
    iid, pts = args[0], args[1:]
    gts, _, _ = load()
    g = gts[iid]
    img = Image.open(str(IMG / g["image"])).convert("RGB")
    W, H = img.size
    out = SHEET / "gt_check_v2" / "zoom"
    out.mkdir(parents=True, exist_ok=True)
    for i, pt in enumerate(pts):
        nx, ny = (float(v) for v in pt.split(","))
        cx, cy = nx, ny
        x0 = int(min(max(cx - size / 2, 0), W - size))
        y0 = int(min(max(cy - size / 2, 0), H - size))
        crop = img.crop((x0, y0, x0 + size, y0 + size))
        dr = ImageDraw.Draw(crop)
        ex, ey = cx - x0, cy - y0
        dr.line([ex - 40, ey, ex + 40, ey], fill=(255, 0, 0), width=2)
        dr.line([ex, ey - 40, ex, ey + 40], fill=(255, 0, 0), width=2)
        dr.text((8, 8), f"{iid} {LABELS[i] if i < 4 else i} ({cx:.0f},{cy:.0f})",
                fill=(255, 255, 0))
        crop.save(str(out / f"{iid}-{LABELS[i] if i < 4 else i}.jpg"), quality=88)
        print(f"{LABELS[i] if i < 4 else i}: full-px ({cx:.0f},{cy:.0f}) win x0={x0} y0={y0}")
    return 0


def cmd_set(args: list[str]) -> int:
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("id")
    ap.add_argument("--corners", nargs=4, required=True)
    ap.add_argument("--type", required=True,
                    choices=["single", "spread", "cover", "stack"])
    ap.add_argument("--fingers", action="store_true")
    ap.add_argument("--curved", action="store_true")
    ap.add_argument("--note", default="")
    ap.add_argument("--orientation", type=int, default=None)
    a = ap.parse_args(args)
    gts, _, _ = load()
    if a.id not in gts:
        print(f"unknown id {a.id}")
        return 1
    g = gts[a.id]
    corners = [[round(float(v), 1) for v in pt.split(",")] for pt in a.corners]
    flags = ["field50", f"type:{a.type}"]
    if a.fingers:
        flags.append("fingers")
    if a.curved:
        flags.append("curved")
    g["corners"] = corners
    g["flags"] = flags
    if a.orientation is not None:
        g["orientation"] = a.orientation
    prov = g.get("gt_provenance", {})
    prov["corners"] = "hand-annotated-v2"
    if a.note:
        prov["note"] = a.note
    g["gt_provenance"] = prov
    (IMG / f"{a.id}.json").write_text(json.dumps(g, indent=1) + "\n")
    print(f"updated {a.id}: {a.type} {corners}")
    return 0


def cmd_verify(args: list[str]) -> int:
    out = Path(args[0]) if args else SHEET / "gt_check_v2"
    out.mkdir(parents=True, exist_ok=True)
    gts, cla, neu = load()
    for iid in sorted(gts):
        g = gts[iid]
        img = Image.open(str(IMG / g["image"])).convert("RGB")
        s = VIEW_LONG / max(img.size)
        v = img.resize((round(img.width * s), round(img.height * s)))
        d = ImageDraw.Draw(v)
        gq = quad_of(g, "corners")
        if gq is not None:
            draw_quad(d, gq, s, COLORS["gt"], 2)
        d.text((10, v.height - 22), f"{iid} {','.join(g.get('flags', []))}",
               fill=(0, 255, 0))
        v.save(str(out / f"v2-{iid}.jpg"), quality=85)
    print(f"verified {len(gts)} -> {out}")
    return 0


def main() -> int:
    cmd = sys.argv[1] if len(sys.argv) > 1 else "overlays"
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
