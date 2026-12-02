#!/usr/bin/env python3
"""Contact sheet of the worst T27 user-table losses at L4/L5.

For the N photos with the highest content loss under the user table at
L4 or L5 (UserGtShipRuleTest.probeV4 rows): thumbnail with user GT
(green), user-table crop (red) and shipped-v4 crop (cyan) at the same
level. One sheet, total width <= 1600 px.

Usage: venv/bin/python scripts/t27/t27_contact.py rows.jsonl --top 12 \
    --out /tmp/entropia-ml/t27/contact_worst_L4_L5.jpg [--levels 4,5]
English code/comments. No app code changes.
"""
from __future__ import annotations

import argparse
import json
import math
import sys
from pathlib import Path

ROOT = Path("/tmp/entropia-ml/user_gt")


def parse_quad(s) -> list | None:
    if s is None or s == "null":
        return None
    pts = json.loads(s) if isinstance(s, str) else s
    return [(float(x), float(y)) for x, y in pts]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("rows")
    ap.add_argument("--top", type=int, default=12)
    ap.add_argument("--levels", default="4,5")
    ap.add_argument("--out", required=True)
    args = ap.parse_args()
    levels = [int(x) for x in args.levels.split(",") if x.strip()]

    sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/ml-bench")
    from score import poly_metrics  # noqa: E402

    rows = [json.loads(l) for l in open(args.rows)]
    by_photo: dict = {}
    for r in rows:
        if r["cfg"] not in ("v4", "v4_ship") or r["level"] not in levels:
            continue
        if r["quad"] is None:
            continue
        s, i = r["gid"].split(":", 1)
        g = json.load(open(ROOT / s / "images" / f"{i}.json"))
        m = poly_metrics(g["corners"], r["quad"], g["page_w"], g["page_h"])
        key = (r["gid"], r["level"])
        by_photo.setdefault(key, {})[r["cfg"]] = (r["quad"], m["content_loss"],
                                                  m["iou"])
    ranked = []
    for (gid, lv), cfgs in by_photo.items():
        if "v4" not in cfgs:
            continue
        ranked.append((cfgs["v4"][1], gid, lv))
    ranked.sort(reverse=True)
    picks = ranked[:args.top]

    from PIL import Image, ImageDraw

    thumb = 384
    cols = 4
    items = []
    for loss, gid, lv in picks:
        s, i = gid.split(":", 1)
        png = ROOT / s / "images" / f"{i}.png"
        g = json.load(open(ROOT / s / "images" / f"{i}.json"))
        user = parse_quad(by_photo[(gid, lv)].get("v4", (None,))[0])
        ship = parse_quad(by_photo[(gid, lv)].get("v4_ship", (None,))[0])
        items.append((gid, lv, loss, str(png), g["corners"], user, ship,
                      g["page_w"], g["page_h"]))

    rows_n = math.ceil(len(items) / cols)
    canvas = Image.new("RGB", (cols * thumb, rows_n * (thumb + 30)), (20, 20, 20))
    dd = ImageDraw.Draw(canvas)
    for k, (gid, lv, loss, png, gt, user, ship, W, H) in enumerate(items):
        im = Image.open(png).convert("RGB")
        sc = thumb / max(im.size)
        tw, th = int(im.size[0] * sc), int(im.size[1] * sc)
        im = im.resize((tw, th), Image.BILINEAR)
        ox, oy = (k % cols) * thumb, (k // cols) * (thumb + 30)
        ox += (thumb - tw) // 2
        canvas.paste(im, (ox, oy))
        d = ImageDraw.Draw(canvas)

        def poly(quad, color, width=2):
            if not quad:
                return
            pts = [(ox + x / W * tw, oy + y / H * th) for x, y in quad]
            d.line(pts + [pts[0]], fill=color, width=width)

        poly(gt, (0, 255, 0), 2)
        poly(user, (255, 60, 60), 2)
        poly(ship, (0, 220, 255), 2)
        d.text((ox + 2, oy + th + 2),
               f"{gid.split(':')[1][:16]} L{lv} loss={loss:.3f}",
               fill=(220, 220, 220))
    dd.text((4, rows_n * (thumb + 30) - 24),
            "green=user GT red=user table (v4-user-v1) cyan=shipped v4",
            fill=(180, 180, 180))
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    canvas.save(out, quality=88)
    print(f"wrote {out} ({len(items)} photos)", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
