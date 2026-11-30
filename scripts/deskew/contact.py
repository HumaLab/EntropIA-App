#!/usr/bin/env python3
"""T22 contact sheets: app output before (0.1.11) vs after (fix), with a
horizontal reference grid. Usage:
  contact.py <eval_img_dir> <probe_base.jsonl> <probe_new.jsonl> <outdir> <id1,id2,...>
Renders warp(app quad) -> rotation -> straighten via PIL (nearest homography
verified against the Kotlin warp maps).
"""
import json
import math
import os
import sys

sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/deskew")
from tilt_metric import solve_homography, invert3, quad_target_size, rotated_dims  # noqa: E402

from PIL import Image, ImageDraw  # noqa: E402


def render(png_path, quad, rot, straighten):
    im = Image.open(png_path).convert("RGB")
    iw, ih = im.size
    if quad is None:
        out = im
    else:
        qn = [(p[0] / iw, p[1] / ih) for p in quad]
        tw, th = quad_target_size(qn, iw, ih)
        src_px = []
        for nx, ny in qn:
            src_px += [nx * (iw - 1), ny * (ih - 1)]
        hmat = solve_homography(float(tw), float(th), src_px)
        # PIL PERSPECTIVE maps output->input, so feed the homography itself
        # (dst->src, h[8] is 1 by construction).
        out = im.transform((tw, th), Image.PERSPECTIVE, list(hmat[:8]), Image.BICUBIC)
    if rot:
        out = out.rotate(-rot % 360, expand=True, fillcolor=(255, 255, 255))
    if straighten:
        out = out.rotate(-straighten, expand=True, fillcolor=(255, 255, 255), resample=Image.BICUBIC)
    return out


def grid(im, label):
    d = ImageDraw.Draw(im)
    step = max(40, min(im.size) // 12)
    for y in range(0, im.height, step):
        d.line([(0, y), (im.width, y)], fill=(255, 0, 0), width=1)
    d.text((8, 8), label, fill=(255, 0, 0))
    return im


def main():
    imgdir, base_p, new_p, outdir, ids = sys.argv[1:6]
    os.makedirs(outdir, exist_ok=True)
    want = set(ids.split(","))
    base = {}
    for ln in open(base_p):
        r = json.loads(ln)
        base[(r["set"], r["id"])] = r
    for ln in open(new_p):
        r = json.loads(ln)
        key = (r["set"], r["id"])
        short = r["id"].replace("Foto", "").lstrip("0")
        if key not in want and r["id"] not in want and short not in want and ("Foto" + short) not in want:
            continue
        b = base.get(key, r)
        for tag, label in (("classic", "classic"), ("both", "both")):
            for which, rr, sfx in (("base", b, "before"), ("new", r, "after")):
                q = rr.get(f"{tag}_quad")
                rot = int(rr.get(f"{tag}_rot") or 0)
                st = float(rr.get(f"{tag}_str") or 0.0)
                try:
                    out = render(os.path.join(imgdir, r["id"] + ".png"), q, rot, st)
                except Exception as e:
                    print(f"skip {r['id']} {tag} {which}: {e}")
                    continue
                out = grid(out, f"{r['id']}/{tag} {which} rot={rot} str={st:+.2f}")
                out.thumbnail((700, 700))
                out.save(os.path.join(outdir, f"{r['id']}_{tag}_{sfx}.jpg"), quality=88)
        print(f"wrote {r['id']}")


if __name__ == "__main__":
    main()
