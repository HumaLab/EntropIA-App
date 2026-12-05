#!/usr/bin/env python3
"""T35 S5/S8: build the rotated non-document eval dir from the fetched photos.

Reads /tmp/entropia-ml/nondoc/orig/*.jpg + sources.csv, keeps the FINAL40 set
(contact-sheet reviewed: no documents, incidental text labelled), moves the
unused downloads to orig_extra/, rewrites sources.csv (40 rows), and writes
lossless 0/90/180/270 rotations as PNG + GT sidecars into rot/images/:

  rot/images/<base>_r{R}.png + .json   R = clockwise rotation present (GT)

Sidecar schema mirrors the other harness dirs (id, image, page_w/h, corners,
orientation, layout, background, flags, gt_provenance). Corners are the
full-frame dummy [[0,0],[W,0],[W,H],[0,H]] (same "no page" convention as
hist_ori): the harness only needs >= 8 corner numbers; scoring never uses
the quad for non-documents. GT orientation follows the make_synthetic.py
convention: clockwise rotation present in the image; a correction is right
iff (present + applied) % 360 == 0.

Usage:
  /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/nondoc/make_nondoc_eval.py
"""
from __future__ import annotations

import csv
import json
import shutil
import sys
from pathlib import Path

from PIL import Image

ROOT = Path("/tmp/entropia-ml/nondoc")
ORIG = ROOT / "orig"
EXTRA = ROOT / "orig_extra"
ROT = ROOT / "rot" / "images"

# picsum_id -> (category, has_text): has_text in {"", "minor", "yes"}.
# Reviewed on contact sheets (_sheet.jpg, _sheet2.jpg) at full thumbs;
# "minor" = only tiny/blurred glyphs (plates, distant signs) a human must
# zoom to read; "yes" = legible at a glance (mug label, clock numerals,
# billboards). 367 (hand holding an e-reader showing a book page) is
# document-like and excluded from the set entirely.
FINAL = {
    64: ("people", ""), 65: ("people", ""), 239: ("people", ""),
    326: ("people", ""), 1005: ("people", ""), 1011: ("people", ""),
    1027: ("people", ""),
    10: ("landscape", ""), 12: ("landscape", ""), 15: ("landscape", ""),
    28: ("landscape", ""), 29: ("landscape", ""), 108: ("landscape", ""),
    231: ("landscape", ""), 385: ("landscape", ""),
    200: ("animal", ""), 219: ("animal", ""), 237: ("animal", ""),
    433: ("animal", ""), 582: ("animal", ""), 1024: ("animal", ""),
    1025: ("animal", ""),
    26: ("object", ""), 30: ("object", "yes"), 96: ("object", ""),
    175: ("object", "yes"), 250: ("object", ""), 312: ("object", ""),
    425: ("object", ""),
    42: ("indoor", ""), 60: ("indoor", ""), 119: ("indoor", ""),
    192: ("indoor", ""),
    122: ("street", ""), 133: ("street", "minor"), 164: ("street", ""),
    183: ("street", "minor"), 195: ("street", "minor"), 234: ("street", "minor"),
    274: ("street", "yes"),
}

TEXT_NOTES = {
    30: "printed label on the mug, legible at a glance",
    175: "clock-face numerals 12/3/6/9",
    274: "Times Square billboards and shop signs",
    133: "small number plates on the parked cars",
    183: "small plate on the van",
    195: "blurred market-stall signs",
    234: "possible small shop signs",
}

ROTATE = {0: None, 90: Image.Transpose.ROTATE_270, 180: Image.Transpose.ROTATE_180,
          270: Image.Transpose.ROTATE_90}


def main() -> int:
    assert len(FINAL) == 40, len(FINAL)
    EXTRA.mkdir(parents=True, exist_ok=True)
    ROT.mkdir(parents=True, exist_ok=True)
    rows = list(csv.DictReader(open(ROOT / "sources.csv")))
    by_id = {r["picsum_id"]: r for r in rows}
    kept, final_rows = [], []
    for pid, (cat, has_text) in FINAL.items():
        base = f"picsum-{pid}"
        src = ORIG / f"{base}.jpg"
        assert src.is_file(), f"missing {src}"
        r = by_id[str(pid)]
        r["category"] = cat
        r["has_text"] = has_text
        r["notes"] = TEXT_NOTES.get(pid, "")
        final_rows.append(r)
        kept.append(f"{base}.jpg")
    for jpg in sorted(ORIG.glob("*.jpg")):
        if jpg.name not in kept:
            shutil.move(str(jpg), str(EXTRA / jpg.name))
    with open(ROOT / "sources.csv", "w", newline="") as f:
        w = csv.DictWriter(f, fieldnames=list(final_rows[0].keys()))
        w.writeheader()
        w.writerows(sorted(final_rows, key=lambda r: int(r["picsum_id"])))
    n = 0
    for r in final_rows:
        base = r["base_id"]
        im = Image.open(ORIG / f"{base}.jpg").convert("RGB")
        im.thumbnail((2048, 2048), Image.Resampling.LANCZOS)
        for rot, method in ROTATE.items():
            out = im if method is None else im.transpose(method)
            sid = f"{base}_r{rot}"
            out.save(ROT / f"{sid}.png")
            w, h = out.size
            flags = ["nondoc", f"cat:{r['category']}"]
            flags += ["upright"] if rot == 0 else ["rotated"]
            if r["has_text"] == "yes":
                flags.append("has-text")
            elif r["has_text"] == "minor":
                flags.append("has-text-minor")
            meta = {"id": sid, "image": f"{sid}.png", "page_w": w, "page_h": h,
                    "corners": [[0, 0], [w, 0], [w, h], [0, h]],
                    "orientation": rot, "layout": "nondoc",
                    "background": r["category"], "flags": flags,
                    "src_base": base, "applied_rotation": rot,
                    "gt_provenance": {"corners": "full-frame-dummy-no-page",
                                      "orientation": "constructed-lossless-rotation"}}
            (ROT / f"{sid}.json").write_text(json.dumps(meta, indent=1))
            n += 1
    print(f"final set: {len(final_rows)} photos, {n} rotated images in {ROT}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
