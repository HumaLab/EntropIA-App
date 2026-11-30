#!/usr/bin/env python3
"""T23 contact sheet (S5, S6, S8): GT vs app quads on downscaled photos.

Usage: contact.py <quads.json> <out.png> [--width 1600]
<quads.json>: {gid: {"gt": [[x,y]x4], "apps": {"label": quad-or-null},
                    "W": w, "H": h, "note": str}} with original-px quads.
Draws each photo fit to a 2-column grid, total width <= --width px.
"""
import json
import sys

from PIL import Image, ImageDraw


def main():
    qp, outp = sys.argv[1], sys.argv[2]
    width = 1600
    if "--width" in sys.argv:
        width = int(sys.argv[sys.argv.index("--width") + 1])
    items = json.load(open(qp))
    cols = 2
    cell_w = width // cols
    cells = []
    for gid, d in items.items():
        png = f"/tmp/entropia-ml/user_gt/{d['set']}/images/{d['id']}.png"
        im = Image.open(png).convert("RGB")
        W, H = d["W"], d["H"]
        s = cell_w / im.size[0]
        ch = int(im.size[1] * s)
        ims = im.resize((cell_w, ch))
        dr = ImageDraw.Draw(ims)
        gt = [(x / W * cell_w, y / H * ch) for x, y in d["gt"]]
        dr.line(gt + gt[:1], fill=(0, 255, 0), width=3)
        for i, (label, q) in enumerate(d["apps"].items()):
            if q is None:
                continue
            qq = [(x / W * cell_w, y / H * ch) for x, y in q]
            color = [(255, 80, 80), (80, 160, 255), (255, 200, 0)][i % 3]
            dr.line(qq + qq[:1], fill=color, width=2)
        dr.text((6, 6), f"{gid} {d.get('note', '')}", fill=(255, 255, 255))
        cells.append(ims)
    rows = (len(cells) + cols - 1) // cols
    sheet = Image.new("RGB", (width, max(c.size[1] for c in cells) * rows), (0, 0, 0))
    for i, c in enumerate(cells):
        sheet.paste(c, ((i % cols) * cell_w, (i // cols) * c.size[1]))
    sheet.save(outp)
    print(f"contact: {len(cells)} cells -> {outp} ({sheet.size[0]}x{sheet.size[1]})")


if __name__ == "__main__":
    main()
