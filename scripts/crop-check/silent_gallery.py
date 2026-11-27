#!/usr/bin/env python3
"""Contact sheet of silent-fallback NEWLY applied crops (English code).

For a chosen (level, S, C): draws GT quad in green, silent crop in red,
labels each thumb with id + IoU/loss, tiles into ONE jpg:
  /tmp/entropia-ml/crop-check/silent_L3.jpg
(best L3 cell: S=0.05, C=0.80 = smallest harm increase; still FAILs).

Usage: /tmp/entropia-ml/venv/bin/python -I scripts/crop-check/silent_gallery.py
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

import cv2
import numpy as np

sys.path.insert(0, "/tmp/entropia-ml/scratch_tight")
sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/ml-bench")
sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/crop-check")
from preset_sweep import load_all, precompute_cd  # noqa: E402
from silent_fallback import (  # noqa: E402
    precompute_silent, silent_quad, PRESETS, HULL_H)
from score import poly_metrics  # noqa: E402

LEVEL, S, C = 3, 0.05, 0.80
OUT = Path("/tmp/entropia-ml/crop-check/silent_L3.jpg")
COLS = 5
THUMB_LONG = 480


def draw(setname, img_name, gt_corners, quad, caption, sub):
    p = Path(f"/tmp/entropia-ml/{setname}/images/{img_name}")
    img = cv2.imread(str(p))
    if img is None:
        img = np.full((640, 480, 3), 32, np.uint8)
    h, w = img.shape[:2]
    k = max(2, w // 400)
    try:
        cv2.polylines(img, [np.array(gt_corners, np.float32).astype(np.int32)],
                      True, (0, 255, 0), k)
    except Exception:
        pass
    try:
        cv2.polylines(img, [np.array(quad, np.float32).astype(np.int32)],
                      True, (0, 0, 255), k)
    except Exception:
        pass
    cv2.putText(img, caption, (12, 30), cv2.FONT_HERSHEY_SIMPLEX, 0.8,
                (255, 255, 255), 2)
    cv2.putText(img, sub, (12, h - 12), cv2.FONT_HERSHEY_SIMPLEX, 0.6,
                (255, 255, 255), 1)
    sc = THUMB_LONG / max(h, w)
    return cv2.resize(img, (max(1, int(w * sc)), max(1, int(h * sc))))


def main():
    recs = load_all()
    precompute_cd(recs)
    precompute_silent(recs)
    ag, dq, hi, rt = PRESETS[LEVEL]
    h = HULL_H[LEVEL]
    thumbs = []
    for r in recs:
        q, tag = silent_quad(r, ag, dq, hi, rt, h, S, C)
        if tag != "silent":
            continue
        setname, iid = r["id"].split(":", 1)
        g = json.loads(open(
            f"/tmp/entropia-ml/{setname}/images/{iid}.json").read())
        try:
            m = poly_metrics(r["gt"], q, r["w"], r["h"])
            sub = f"IoU {m['iou']:.3f} loss {m['content_loss']:.3f} " \
                f"cc {r['cc']:.2f} dc {r['dc']:.2f}"
        except Exception:
            sub = "metric-fail"
        thumbs.append(draw(setname, g["image"], g["corners"], q, iid, sub))
    print(f"new crops: {len(thumbs)}")
    rows = (len(thumbs) + COLS - 1) // COLS
    tw, th = THUMB_LONG, THUMB_LONG // 2 + 60
    canvas = np.full((rows * th + 34, COLS * tw, 3), 16, np.uint8)
    cv2.putText(canvas, f"L{LEVEL} S={S} C={C} silent-new "
                "(green=GT red=crop)", (10, 24),
                cv2.FONT_HERSHEY_SIMPLEX, 0.7, (255, 255, 255), 1)
    for idx, t in enumerate(thumbs):
        rr, cc = divmod(idx, COLS)
        hh, ww = t.shape[:2]
        sc = min(tw / ww, (th - 60) / hh)
        nw, nh = max(1, int(ww * sc)), max(1, int(hh * sc))
        small = cv2.resize(t, (nw, nh))
        y0 = 34 + rr * th + (th - 60 - nh) // 2 + 30
        x0 = cc * tw + (tw - nw) // 2
        canvas[y0:y0 + nh, x0:x0 + nw] = small
    cv2.imwrite(str(OUT), canvas)
    print(f"wrote {OUT}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
