#!/usr/bin/env python3
"""Build the T19 agn1917 user-GT eval set (S5, S6, S8). English code/comments.

The user hand-annotated all 42 AGN 1917 photos
(/tmp/entropia-ml/anotar/annotations_agn1917.json, 42 ok; types spread 11 /
stack 11 / other 12 / single 4 / cover 3 / receipt 1). Per L29 their
criterion is the reference: the crop covers the document being recorded.
These 42 were NEVER used in training (genuine held-out for v3final).

Layout mirrors the other user_gt sets:

  /tmp/entropia-ml/user_gt/agn1917_eval/
    images/<id>.png -> symlink to /tmp/entropia-ml/agn1917_eval/images/<id>.png
    images/<id>.json  sidecar (user corners + user type, orientation 0 kept)
    scale.json        copy (PNG sizes unchanged)
    classic/          EMPTY (filled by EvalHarnessTest: classic votes first,
                      then model votes with legacy + v3 weights)
    neural/           membership stubs (real run_neural.py votes optional;
                      scorers only need membership)

Sidecar schema mirrors user_gt_build.py exactly (id, image, page_w/h,
corners TL,TR,BR,BL in PNG px, orientation, layout, background, flags,
gt_provenance) except orientation: the 1917 annotations carry no
orientation (x0.5 PNGs of EXIF-transposed originals, all portrait), so
orientation is 0 with provenance "assumed-upright (no annotation)".

Types are kept RAW (spread/stack/other/single/cover/receipt): unlike the
127-set taxonomy collapse, the 1917 user types are the ship-rule groups
for T19, so the scorer must not remap them.

Usage: /tmp/entropia-ml/venv/bin/python -I scripts/docquad-train/user_gt_build_1917.py
"""
from __future__ import annotations

import json
import os
import shutil
from pathlib import Path

ANNOT = Path("/tmp/entropia-ml/anotar/annotations_agn1917.json")
SRC_IMG_DIR = Path("/tmp/entropia-ml/agn1917_eval/images")
SRC_SCALE = Path("/tmp/entropia-ml/agn1917_eval/scale.json")
DST = Path("/tmp/entropia-ml/user_gt/agn1917_eval")

USER_TYPES = {"spread", "stack", "other", "single", "cover", "receipt"}


def main() -> int:
    annot = json.loads(ANNOT.read_text())
    print(f"annotations: {len(annot)}")
    assert len(annot) == 42, f"expected 42 annotations, got {len(annot)}"
    img_dir = DST / "images"
    img_dir.mkdir(parents=True, exist_ok=True)
    (DST / "classic").mkdir(parents=True, exist_ok=True)
    (DST / "neural").mkdir(parents=True, exist_ok=True)

    counts: dict[str, int] = {}
    for key in sorted(annot):
        assert key.startswith("agn1917:"), f"bad key {key}"
        aid = key[len("agn1917:"):]
        a = annot[key]
        assert a.get("set") == "agn1917_eval", f"{key}: set {a.get('set')}"
        assert a.get("status") == "ok", f"{key}: status {a.get('status')}"
        assert a["type"] in USER_TYPES, f"{key}: bad type {a['type']}"
        assert len(a["corners"]) == 4, f"{key}: corners {a['corners']}"
        src_png = Path(a["png"])
        assert src_png.is_file(), f"{key}: missing {src_png}"
        assert src_png.name == f"{aid}.png", f"{key}: {src_png.name} != {aid}.png"
        w, h = a["w"], a["h"]
        assert (w, h) == (1530, 2040), f"{key}: size {(w, h)}"

        link = img_dir / f"{aid}.png"
        if link.is_symlink() or link.exists():
            link.unlink()
        link.symlink_to(src_png)
        assert link.resolve() == src_png.resolve()

        side = {
            "id": aid,
            "image": f"{aid}.png",
            "page_w": w,
            "page_h": h,
            "corners": [[float(x), float(y)] for x, y in a["corners"]],
            "orientation": 0,
            "layout": "agn1917",
            "background": "field",
            "flags": ["agn1917", f"type:{a['type']}"],
            "gt_provenance": {
                "corners": "user-annotated",
                "orientation": "assumed-upright (no annotation)",
                "confidence": "high",
                "note": ("T19 user hand annotation (42 photos, genuine "
                         "held-out for v3final); reference GT per L29 "
                         "(documented sheet, not the stack below nor desk)"),
            },
        }
        (img_dir / f"{aid}.json").write_text(json.dumps(side, indent=1) + "\n")
        # Neural membership stub (scorers key membership; run_neural.py
        # may overwrite with real votes later).
        neural_stub = DST / "neural" / f"{aid}.json"
        if not neural_stub.is_file():
            neural_stub.write_text(json.dumps({"id": aid}) + "\n")
        counts[a["type"]] = counts.get(a["type"], 0) + 1

    print("built types:", json.dumps(counts, sort_keys=True))
    assert counts == {"spread": 11, "stack": 11, "other": 12,
                      "single": 4, "cover": 3, "receipt": 1}, counts
    shutil.copyfile(SRC_SCALE, DST / "scale.json")

    n_ok = 0
    for key in sorted(annot):
        aid = key[len("agn1917:"):]
        a = annot[key]
        side = json.loads((img_dir / f"{aid}.json").read_text())
        assert side["corners"] == [[float(x), float(y)] for x, y in a["corners"]], key
        assert f"type:{a['type']}" in side["flags"], key
        assert side["gt_provenance"]["corners"] == "user-annotated", key
        assert os.path.realpath(img_dir / f"{aid}.png") == os.path.realpath(a["png"]), key
        n_ok += 1
    n_classic = sum(1 for _ in (DST / "classic").glob("*.json"))
    print(f"verified {n_ok}/42 sidecars; classic votes present={n_classic} "
          f"(EvalHarnessTest fills them next)")
    assert n_ok == 42
    print(f"wrote {DST}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
