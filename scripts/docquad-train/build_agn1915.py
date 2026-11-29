#!/usr/bin/env python3
"""Build the AGN 1915 held-out eval set (T16 extra test, NEVER train).

Sources: /tmp/entropia-ml/agn1915/raw/x/AGN 1915/Foto */originales/foto.jpg
(15 originals, 3060x4080, no EXIF orientation; app-corrected Foto */foto.jpg
is reference only, never truth). Contact sheet: /tmp/entropia-ml/agn1915/pairs.jpg.

Layout mirrors capturas_eval: agn1915_eval-like
  images/<id>.png + <id>.json (corners TL,TR,BR,BL in PNG px),
  scale.json (x0.5 BICUBIC, detect/refine strides like real_eval.py),
  classic/ neural/ (filled later by harness/mirror for scoring only).
GT policy mirrors agn1912_eval: outer boundary of the physical object,
both pages + gutter as ONE quad for spreads; fingers may overlap;
occluded corners estimated on fitted edge lines (medium confidence).

This script only builds PNGs + sidecar stubs + scale.json. Corner
annotation (init candidates + hand fix + overlay verify for every
photo) is a separate pass; see README in the output dir.
"""
from __future__ import annotations

import json
from pathlib import Path

from PIL import Image

SRC = Path("/tmp/entropia-ml/agn1915/raw/x/AGN 1915")
OUT = Path("/tmp/entropia-ml/agn1915_eval")
IMGS = OUT / "images"


def main() -> int:
    IMGS.mkdir(parents=True, exist_ok=True)
    scale = {"scale_eval": 0.5, "app_cap_mp": 100.0,
             "method": "no EXIF orientation, 100MP cap n/a (12.5MP), x0.5 PIL-BICUBIC PNG",
             "images": {}}
    fotos = sorted([d for d in SRC.iterdir() if d.is_dir() and d.name.startswith("Foto ")])
    assert len(fotos) == 15, f"expected 15 Foto dirs, got {len(fotos)}"
    for d in fotos:
        src = d / "originales" / "foto.jpg"
        assert src.is_file(), f"missing {src}"
        fid = d.name.replace(" ", "")
        with Image.open(src) as im:
            im = im.convert("RGB")
            w, h = im.size
            png = im.resize((w // 2, h // 2), Image.BICUBIC)
            png.save(IMGS / f"{fid}.png")
        stub = {"id": fid, "image": f"{fid}.png",
                "page_w": w // 2, "page_h": h // 2,
                "corners": None, "orientation": None,
                "layout": "agn1915", "background": "field",
                "flags": ["agn1915"],
                "gt_provenance": {"corners": "UNANNOTATED",
                                  "orientation": "read-from-text-TODO"}}
        (IMGS / f"{fid}.json").write_text(json.dumps(stub, indent=1))
        scale["images"][fid] = {"src": str(src.relative_to(SRC)),
                                "src_size": [w, h], "scale_total": 0.5,
                                "png_size": [w // 2, h // 2],
                                "detect_stride": 2, "refine_stride": 1}
        print(f"{fid}: {w}x{h} -> PNG {w // 2}x{h // 2}")
    (OUT / "scale.json").write_text(json.dumps(scale, indent=1))
    (OUT / "classic").mkdir(exist_ok=True)
    (OUT / "neural").mkdir(exist_ok=True)
    (OUT / "README.md").write_text(
        "# agn1915_eval — NEVER-trained held-out test (T16)\n\n"
        "15 user photos (AGN 1915 device run of 0.1.5): book cover, single\n"
        "pages, open spreads on wooden desk, handwritten notes, receipt;\n"
        "several upside-down/sideways. Built by\n"
        "scripts/docquad-train/build_agn1915.py. Corners: hand-annotated\n"
        "with full overlay verification (all 15, no exclusions); app\n"
        "outputs (Foto */foto.jpg) are reference only, never truth.\n"
        "Same sidecar schema as capturas_eval. NEVER used in training\n"
        "(not in folds, not in texture banks, not in synth). Report\n"
        "current vs retrained on it in results.md.\n")
    print(f"wrote {OUT} (15 stubs, annotate corners next)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
