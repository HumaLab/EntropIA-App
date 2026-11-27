#!/usr/bin/env python3
"""Contact sheets for the on-device crop check (English code/comments).

For levels 3 (and 5): draws GT quad in green, device crop in red, marks
abstentions with a label, and tiles thumbnails into sheets under
/tmp/entropia-ml/crop-check/ (gallery_L3_*.jpg, gallery_L5_*.jpg).

Usage: /tmp/entropia-ml/venv/bin/python -I scripts/crop-check/gallery.py [--device-root DIR] [--levels 3 5]
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

import cv2
import numpy as np

SETS = ("capturas_eval", "field50_eval")
OUT_DIR = Path("/tmp/entropia-ml/crop-check")
COLS = 5
ROWS = 4
THUMB_LONG = 480


def load_gt(setname: str) -> dict:
    out = {}
    for f in sorted((Path(f"/tmp/entropia-ml/{setname}") / "images").glob("*.json")):
        g = json.loads(f.read_text())
        out[g["id"]] = g
    return out


def load_device(device_root: Path, setname: str, level: int) -> dict:
    out = {}
    d = device_root / f"{setname}_L{level}"
    if not d.is_dir():
        return out
    for f in sorted(d.glob("*.json")):
        try:
            r = json.loads(f.read_text())
        except Exception:
            continue
        if r.get("id"):
            out[r["id"]] = r
    return out


def draw_one(img_path: Path, gt: dict | None, dev: dict | None) -> np.ndarray:
    img = cv2.imread(str(img_path))
    if img is None:
        img = np.full((640, 480, 3), 32, np.uint8)
    h, w = img.shape[:2]
    if gt is not None:
        try:
            pts = np.array(gt["corners"], np.float32)
            cv2.polylines(img, [pts.astype(np.int32)], True, (0, 255, 0), max(2, w // 400))
        except Exception:
            pass
    quad = (dev or {}).get("quad")
    if isinstance(quad, list) and len(quad) == 4:
        try:
            pts = np.array(quad, np.float32)
            cv2.polylines(img, [pts.astype(np.int32)], True, (0, 0, 255), max(2, w // 400))
        except Exception:
            pass
    else:
        cv2.putText(img, "ABSTAIN", (12, 34), cv2.FONT_HERSHEY_SIMPLEX, 1.0, (0, 255, 255), 2)
    label = (dev or {}).get("id", img_path.stem)
    src = (dev or {}).get("corner_source", "-")
    cv2.putText(img, f"{label} [{src}]", (12, h - 12),
                cv2.FONT_HERSHEY_SIMPLEX, 0.55, (255, 255, 255), 1)
    scale = THUMB_LONG / max(h, w)
    thumb = cv2.resize(img, (max(1, int(w * scale)), max(1, int(h * scale))))
    return thumb


def sheet(thumbs: list, title: str) -> np.ndarray:
    th, tw = THUMB_LONG // 2, THUMB_LONG // 2
    canvas_h = ROWS * (th + 24)
    canvas_w = COLS * tw
    canvas = np.full((canvas_h + 30, canvas_w, 3), 16, np.uint8)
    cv2.putText(canvas, title, (10, 22), cv2.FONT_HERSHEY_SIMPLEX, 0.7, (255, 255, 255), 1)
    for idx, t in enumerate(thumbs):
        r, c = divmod(idx, COLS)
        if r >= ROWS:
            break
        h, w = t.shape[:2]
        s = min(tw / w, th / h)
        nw, nh = max(1, int(w * s)), max(1, int(h * s))
        small = cv2.resize(t, (nw, nh))
        y0 = 30 + r * (th + 24) + (th - nh) // 2
        x0 = c * tw + (tw - nw) // 2
        canvas[y0:y0 + nh, x0:x0 + nw] = small
    return canvas


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--device-root", default=str(OUT_DIR / "device"))
    ap.add_argument("--levels", nargs="*", type=int, default=[3, 5])
    args = ap.parse_args()
    device_root = Path(args.device_root)
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    count = 0
    for setname in SETS:
        gt = load_gt(setname)
        for level in args.levels:
            dev = load_device(device_root, setname, level)
            ids = sorted(set(gt) | set(dev))
            thumbs = []
            for i in ids:
                g = gt.get(i)
                img_name = (g or {}).get("image", f"{i}.png")
                img_path = Path(f"/tmp/entropia-ml/{setname}/images/{img_name}")
                thumbs.append(draw_one(img_path, g, dev.get(i)))
            for start in range(0, len(thumbs), COLS * ROWS):
                part = thumbs[start:start + COLS * ROWS]
                title = f"{setname} L{level} {start // (COLS * ROWS) + 1} (green=GT red=device)"
                out = OUT_DIR / f"gallery_L{level}_{setname}_{start // (COLS * ROWS) + 1}.jpg"
                cv2.imwrite(str(out), sheet(part, title))
                count += 1
                print(f"wrote {out} ({len(part)} thumbs)")
    print(f"sheets: {count}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
