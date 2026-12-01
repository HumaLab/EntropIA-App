#!/usr/bin/env python3
"""Rotation-label conversion for orientation training (T24, S5/S6/S8, L42).

User annotations carry `rotation` = clockwise degrees to apply to the
axis-aligned bounding-box preview so it reads upright. The production
orientation model, however, votes on the WARPED page: the app orders the
annotated quad geometrically (EditMath.orderCorners: centroid y-split,
TL/TR/BR/BL) and warps ordered[i] -> rect corner i. Near 45 deg of tilt
the geometric TL may be a different document corner than the
annotator's TL, so the warped page can be quarter-turned relative to
the bbox preview and the label must be converted.

Conversion rule: the annotated corners are in SCREEN-geometric order
(screen TL,TR,BR,BL — the C[0]->C[1] edge of R=90/270 photos is
near-horizontal, i.e. NOT the document top edge). Let Q =
orderCorners(C). If Q is a cyclic rotation of C with offset kA
(Q[j] = C[(j+kA)%4]), the warp puts screen corner kA at its top-left
while the document corner there is (kA + R/90) mod 4 (screen position p
holds document corner (p + R/90) mod 4 when CW rotation R makes the
photo upright). Bringing docTL to the top-left needs an extra CW turn:
  rotation_warped = (R_photo + kA * 90) % 360.
For un-tilted photos kA = 0 and the label is unchanged; for tilted
swaps (centroid split disagrees with the screen split) it differs by a
quarter turn and MUST be verified visually.

Output: /tmp/entropia-ml/orient-train/labels_warped.json with, per photo:
  png, w/h, corners (annotated, PNG px), ordered (app order),
  rot_photo (annotated), rot_warped (proposal), match flag,
  model_label = (360 - rot_warped) % 360 (PP-LCNet rotation-in-image).
Plus verification contact sheets (<=1600 px) of
  bbox-preview-rotated | warped-proposal-rotated side by side.

English code/comments. No app code changes.
"""
from __future__ import annotations

import json
import math
import random
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageDraw

ANNOT_FILES = {
    "127": "/tmp/entropia-ml/anotar/annotations_rot127.json",
    "agn1917": "/tmp/entropia-ml/anotar/annotations_agn1917.json",
    "agn1918": "/tmp/entropia-ml/anotar/annotations_agn1918.json",
    "agn1919": "/tmp/entropia-ml/anotar/annotations_agn1919.json",
}
OUT_DIR = Path("/tmp/entropia-ml/orient-train")
LABELS_OUT = OUT_DIR / "labels_warped.json"

# L42: top edge >12 deg tilt candidates for mandatory visual check.
FLAGS_20 = {
    "agn1917:Foto00087", "agn1917:Foto00088", "agn1917:Foto00092",
    "agn1917:Foto00094", "agn1917:Foto00095", "agn1917:Foto00096",
    "agn1917:Foto00097", "agn1917:Foto00099", "agn1917:Foto00100",
    "agn1917:Foto00101", "agn1919:Foto00179", "agn1919:Foto00180",
    "agn1919:Foto00181", "agn1919:Foto00189", "agn1919:Foto00190",
    "agn1919:Foto00191", "agn1919:Foto00193", "agn1919:Foto00194",
    "agn1919:Foto00195", "agn1919:Foto00197",
}


def order_corners(pts: list[list[float]]) -> list[list[float]]:
    """Port of EditMath.orderCorners (ImageEdit.kt)."""
    cx = sum(p[0] for p in pts) / 4.0
    cy = sum(p[1] for p in pts) / 4.0
    top = sorted([p for p in pts if p[1] <= cy], key=lambda p: p[0])
    bot = sorted([p for p in pts if p[1] > cy], key=lambda p: p[0])
    if len(top) == 2 and len(bot) == 2:
        return [top[0], top[1], bot[1], bot[0]]
    ang = sorted(pts, key=lambda p: math.atan2(p[1] - cy, p[0] - cx))
    start = 0
    for i in range(1, 4):
        a, b = ang[i], ang[start]
        if a[1] < b[1] or (a[1] == b[1] and a[0] < b[0]):
            start = i
    return [ang[(start + i) % 4] for i in range(4)]


def rot_offset(ann: list[list[float]], ordered: list[list[float]]) -> int | None:
    """kA with ordered[j] == ann[(j+kA)%4], or None if not a rotation."""
    idx = {tuple(p): i for i, p in enumerate(ann)}
    try:
        oi = [idx[tuple(p)] for p in ordered]
    except KeyError:
        return None
    for k in range(4):
        if all(oi[j] == (j + k) % 4 for j in range(4)):
            return k
    return None


def top_edge_tilt_deg(c: list[list[float]]) -> float:
    dx = c[1][0] - c[0][0]
    dy = c[1][1] - c[0][1]
    return abs(math.degrees(math.atan2(dy, dx)))


def warp_ordered(img_bgr: np.ndarray, ordered: list[list[float]]) -> np.ndarray:
    q = np.array(ordered, np.float32)
    top = float(np.linalg.norm(q[1] - q[0]))
    bot = float(np.linalg.norm(q[2] - q[3]))
    lef = float(np.linalg.norm(q[3] - q[0]))
    rig = float(np.linalg.norm(q[2] - q[1]))
    W = max(2, int(round(max(top, bot))))
    H = max(2, int(round(max(lef, rig))))
    W = min(W, 800)
    H = min(H, 800)
    dst = np.array([[0, 0], [W, 0], [W, H], [0, H]], np.float32)
    m = cv2.getPerspectiveTransform(q, dst)
    return cv2.warpPerspective(img_bgr, m, (W, H), flags=cv2.INTER_LINEAR,
                               borderMode=cv2.BORDER_REPLICATE)


def rot_cv(img: np.ndarray, deg: int) -> np.ndarray:
    deg = deg % 360
    if deg == 0:
        return img
    if deg == 90:
        return cv2.rotate(img, cv2.ROTATE_90_CLOCKWISE)
    if deg == 180:
        return cv2.rotate(img, cv2.ROTATE_180)
    return cv2.rotate(img, cv2.ROTATE_90_COUNTERCLOCKWISE)


def load_all() -> dict[str, dict]:
    photos: dict[str, dict] = {}
    for _tag, path in ANNOT_FILES.items():
        d = json.loads(Path(path).read_text())
        for key, a in d.items():
            assert a.get("status", "ok") == "ok", key
            photos[key] = a
    return photos


def main() -> int:
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    photos = load_all()
    print(f"photos: {len(photos)}")
    labels: dict[str, dict] = {}
    mismatch: list[str] = []
    noswap: list[str] = []
    for key, a in sorted(photos.items()):
        c = [[float(x), float(y)] for x, y in a["corners"]]
        q = order_corners(c)
        k = rot_offset(c, q)
        rp = int(a.get("rotation", 0)) % 360
        if k is None:
            prop = rp  # scramble: fall back to photo rotation, flag for review
            ok = False
        else:
            prop = (rp + k * 90) % 360
            ok = True
        if prop != rp:
            mismatch.append(key)
        else:
            noswap.append(key)
        labels[key] = {
            "png": a["png"], "w": a["w"], "h": a["h"],
            "corners": c, "ordered": q,
            "rot_photo": rp, "rot_warped": prop,
            "is_rotation": ok,
            "model_label": (360 - prop) % 360,
            "tilt_deg": round(top_edge_tilt_deg(c), 2),
            "type": a.get("type", ""),
            "set": a.get("set", ""),
        }
    print(f"mismatch proposal!=annotated: {len(mismatch)}")
    for k in sorted(mismatch):
        L = labels[k]
        print(f"  {k} tilt={L['tilt_deg']} photo={L['rot_photo']} "
              f"warped={L['rot_warped']} swap={L['is_rotation']}")
    flagged = sorted(set(FLAGS_20) & set(labels))
    print(f"flagged20 present: {len(flagged)}/20")
    missing = sorted(set(FLAGS_20) - set(labels))
    if missing:
        print(f"flagged MISSING keys: {missing}")
    LABELS_OUT.write_text(json.dumps(labels, indent=1))
    print(f"wrote {LABELS_OUT}")

    # Verification sheets: flagged 20 + random sample of the rest.
    rng = random.Random(7)
    rest = [k for k in sorted(labels) if k not in FLAGS_20]
    sample = rng.sample(rest, 30)
    todo = [("flagged", sorted(set(FLAGS_20) & set(labels))),
            ("sample", sorted(sample))]
    for name, keys in todo:
        tiles = []
        for key in keys:
            L = labels[key]
            img = cv2.imread(L["png"], cv2.IMREAD_COLOR)
            assert img is not None, key
            xs = [p[0] for p in L["corners"]]
            ys = [p[1] for p in L["corners"]]
            x0, y0 = max(0, int(min(xs))), max(0, int(min(ys)))
            x1, y1 = min(img.shape[1], int(max(xs))), min(img.shape[0], int(max(ys)))
            bbox = img[y0:y1, x0:x1]
            prev = rot_cv(bbox, L["rot_photo"])
            warped = rot_cv(warp_ordered(img, L["ordered"]), L["rot_warped"])
            tiles.append((key, L, prev, warped))
        # 5 pairs per sheet (2 cols x 5 rows of pair-tiles).
        per_sheet = 5
        for si in range(0, len(tiles), per_sheet):
            chunk = tiles[si:si + per_sheet]
            pair_w, pair_h = 620, 300
            sheet = Image.new("RGB", (2 * pair_w + 30, len(chunk) * (pair_h + 24) + 10),
                              (20, 20, 20))
            d = ImageDraw.Draw(sheet)
            for ri, (key, L, prev, warped) in enumerate(chunk):
                for ci, (im, tag) in enumerate(
                        ((prev, f"bbox+{L['rot_photo']}"),
                         (warped, f"warp+{L['rot_warped']}"))):
                    h0, w0 = im.shape[:2]
                    s = min(pair_w / 2 / w0, pair_h / h0)
                    small = cv2.resize(im, (max(1, int(w0 * s)), max(1, int(h0 * s))),
                                       interpolation=cv2.INTER_AREA)
                    pil = Image.fromarray(cv2.cvtColor(small, cv2.COLOR_BGR2RGB))
                    x = 10 + ci * pair_w
                    y = 10 + ri * (pair_h + 24)
                    sheet.paste(pil, (x, y))
                    d.text((x + 4, y + pair_h - 2),
                           f"{key.split(':')[1]} {tag} tilt={L['tilt_deg']} "
                           f"k={'?' if not L['is_rotation'] else 'ok'}",
                           fill=(255, 220, 80))
            # Cap long edge at 1500 px.
            w0, h0 = sheet.size
            s = min(1.0, 1500.0 / max(w0, h0))
            if s < 1.0:
                sheet = sheet.resize((int(w0 * s), int(h0 * s)), Image.LANCZOS)
            p = OUT_DIR / f"verify_{name}_{si // per_sheet}.jpg"
            sheet.save(str(p), quality=82)
            print(f"wrote {p} {sheet.size}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
