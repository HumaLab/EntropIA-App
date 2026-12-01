#!/usr/bin/env python3
"""AGN 1919 contact sheets: original | 0.1.12 | new models (T24, S8).

0.1.12 column = shipped v3 + v3 table (probeV4b v3_ship L5 quad) +
current orientation (probeOri current L5 rotation).
New column = v4 candidate (probeV4b v4 L5 quad, recalibrated table) +
candidate orientation (probeOri candidate L5 rotation).
Quad warp via cv2 (app geometry); rotation applied after warp (app apply
order: quad, rotation, straighten). Null quad -> full frame + rotation.
Sheets capped at 1600 px long edge.

English code/comments. No app code changes.
"""
from __future__ import annotations

import json
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageDraw

PROBE_C = Path("/tmp/entropia-ml/t24/probeV4b.jsonl")
PROBE_O = Path("/tmp/entropia-ml/t24/probeOri.jsonl")
OUT = Path("/tmp/entropia-ml/t24")
ROOT = "/tmp/entropia-ml/user_gt"


def load():
    corners = {}
    for l in open(PROBE_C):
        r = json.loads(l)
        if r["set"] != "agn1919_eval" or r["level"] != 5:
            continue
        corners[(r["cfg"], r["gid"])] = r["quad"]
    rot = {}
    for l in open(PROBE_O):
        r = json.loads(l)
        if r["set"] != "agn1919_eval" or r["level"] != 5:
            continue
        rot[(r["cfg"], r["gid"])] = r["rotation"]
    return corners, rot


def render(png: str, quad, rotation: int) -> np.ndarray:
    img = cv2.imread(png, cv2.IMREAD_COLOR)
    assert img is not None, png
    if quad is not None:
        q = np.array(quad, np.float32)
        top = float(np.linalg.norm(q[1] - q[0]))
        bot = float(np.linalg.norm(q[2] - q[3]))
        lef = float(np.linalg.norm(q[3] - q[0]))
        rig = float(np.linalg.norm(q[2] - q[1]))
        W = max(2, int(round(max(top, bot))))
        H = max(2, int(round(max(lef, rig))))
        dst = np.array([[0, 0], [W, 0], [W, H], [0, H]], np.float32)
        m = cv2.getPerspectiveTransform(q, dst)
        img = cv2.warpPerspective(img, m, (W, H), flags=cv2.INTER_LINEAR,
                                 borderMode=cv2.BORDER_REPLICATE)
    r = (rotation or 0) % 360
    if r == 90:
        img = cv2.rotate(img, cv2.ROTATE_90_CLOCKWISE)
    elif r == 180:
        img = cv2.rotate(img, cv2.ROTATE_180)
    elif r == 270:
        img = cv2.rotate(img, cv2.ROTATE_90_COUNTERCLOCKWISE)
    return img


def main() -> int:
    corners, rot = load()
    gids = sorted({g for (_, g) in corners}, key=lambda g: g.split(":")[1])
    assert len(gids) == 30, len(gids)
    per_sheet = 5
    for si in range(0, len(gids), per_sheet):
        chunk = gids[si:si + per_sheet]
        rows = []
        for gid in chunk:
            _, aid = gid.split(":", 1)
            png = f"{ROOT}/agn1919_eval/images/{aid}.png"
            orig = cv2.imread(png, cv2.IMREAD_COLOR)
            c0 = render(png, corners.get(("v3_ship", gid)), rot.get(("current", gid), 0))
            c1 = render(png, corners.get(("v4", gid)), rot.get(("candidate", gid), 0))
            rows.append((aid, orig, c0, c1))
        ph = 300
        def fit(im):
            h, w = im.shape[:2]
            s = ph / h
            return cv2.resize(im, (max(1, int(w * s)), ph), interpolation=cv2.INTER_AREA)
        fr = [fit(orig) for _, orig, _, _ in rows]
        f0 = [fit(c) for _, _, c, _ in rows]
        f1 = [fit(c) for _, _, _, c in rows]
        cw = max([i.shape[1] for i in fr + f0 + f1])
        sheet = Image.new("RGB", (3 * cw + 40, len(rows) * (ph + 26) + 10), (20, 20, 20))
        d = ImageDraw.Draw(sheet)
        for ri, (aid, a, b, c) in enumerate(zip([a for a, _, _, _ in rows], fr, f0, f1)):
            y = 10 + ri * (ph + 26)
            for ci, im in enumerate((a, b, c)):
                x = 10 + ci * (cw + 5)
                pil = Image.fromarray(cv2.cvtColor(im, cv2.COLOR_BGR2RGB))
                sheet.paste(pil, (x, y))
            tag = ["orig", "0.1.12", "new"][0]
            d.text((12, y + ph + 2), f"{aid}: orig | 0.1.12 | new",
                   fill=(255, 220, 80))
        w0, h0 = sheet.size
        s = min(1.0, 1600.0 / max(w0, h0))
        if s < 1.0:
            sheet = sheet.resize((int(w0 * s), int(h0 * s)), Image.LANCZOS)
        p = OUT / f"contact_1919_{si // per_sheet}.jpg"
        sheet.save(str(p), quality=82)
        print(f"wrote {p} {sheet.size}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
