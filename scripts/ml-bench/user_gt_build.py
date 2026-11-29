#!/usr/bin/env python3
"""Build the T17 user-GT eval sets (S5, S6, S8). English code/comments.

The user hand-annotated all 127 unique photos
(/tmp/entropia-ml/anotar/annotations.json); per L29 their criterion is
now the reference: the crop covers the document being recorded (the
visible double page of an open book / the documented sheet), not the
stack below nor the desk. Old GT disagreed on 96/126 photos, so the old
eval dirs are FROZEN and these new dirs are built alongside them:

  /tmp/entropia-ml/user_gt/{agn1912_eval,capturas_eval,agn1915_eval}/
    images/<id>.png -> symlink to the original PNG (same bytes)
    images/<id>.json  new sidecar (user corners + user type, see below)
    scale.json        copy (PNG sizes unchanged)
    classic/<id>.json copy of the old classic votes for the 112
                      (pixel-dependent only, PNGs byte-identical);
                      agn1915 stays empty until EvalHarnessTest fills it
    neural/<id>.json  filled afterwards by run_neural.py (membership +
                      user-consistent ori_crop)
    README.md

Sidecar schema mirrors the old harness layout exactly (id, image,
page_w/h, corners TL,TR,BR,BL in PNG px, orientation, layout,
background, flags, gt_provenance):
- corners <- user's (exact floats from annotations.json)
- type:* flag <- user's type (spread/single/cover); all other flags kept
- exclusion flags (no_corner_gt, orientation-only, non-document)
  dropped: the user gave corners for all 127 (incl. Foto00076)
- orientation + orientation provenance kept as before
- gt_provenance.corners = "user-annotated"

No field50_eval equivalent is created: agn1912 PNGs are byte-identical
to field50_eval, so pooling both would double-count. Scorers must use
--sets agn1912_eval,capturas_eval,agn1915_eval on --eval-root user_gt.

Usage: /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/user_gt_build.py
"""
from __future__ import annotations

import json
import os
import shutil
from pathlib import Path

ANNOT = Path("/tmp/entropia-ml/anotar/annotations.json")
OLD_ROOT = Path("/tmp/entropia-ml")
NEW_ROOT = Path("/tmp/entropia-ml/user_gt")

PREFIX_SET = {"agn:": "agn1912_eval", "cap:": "capturas_eval", "agn1915:": "agn1915_eval"}
EXCLUDE_FLAGS = {"no_corner_gt", "orientation-only", "non-document"}
USER_TYPES = {"spread", "single", "cover"}


def key_to_set_id(key: str) -> tuple[str, str]:
    for prefix, setname in PREFIX_SET.items():
        if key.startswith(prefix):
            return setname, key[len(prefix):]
    raise ValueError(f"unknown key prefix: {key}")


def main() -> int:
    annot = json.loads(ANNOT.read_text())
    print(f"annotations: {len(annot)}")
    assert len(annot) == 127, f"expected 127 annotations, got {len(annot)}"
    built: dict[str, int] = {}
    for key in sorted(annot):
        a = annot[key]
        setname, aid = key_to_set_id(key)
        assert a["set"] == setname, f"{key}: set {a['set']} != {setname}"
        src_png = Path(a["png"])
        assert src_png.is_file(), f"{key}: missing {src_png}"
        stem = src_png.stem
        assert stem == aid, f"{key}: id {aid} != png stem {stem}"
        assert a["type"] in USER_TYPES, f"{key}: bad type {a['type']}"
        assert a.get("status") == "ok", f"{key}: status {a.get('status')}"
        assert len(a["corners"]) == 4, f"{key}: corners {a['corners']}"

        old_side = OLD_ROOT / setname / "images" / f"{aid}.json"
        assert old_side.is_file(), f"{key}: missing old sidecar {old_side}"
        old = json.loads(old_side.read_text())
        assert old["id"] == aid, f"{key}: old id {old['id']}"
        assert old["image"] == f"{aid}.png", f"{key}: old image {old['image']}"
        # PNG size must match the annotation (same file the user saw).
        assert old["page_w"] == a["w"] and old["page_h"] == a["h"], (
            f"{key}: size old=({old['page_w']},{old['page_h']}) "
            f"vs annot=({a['w']},{a['h']})")

        new_dir = NEW_ROOT / setname
        img_dir = new_dir / "images"
        img_dir.mkdir(parents=True, exist_ok=True)

        # PNG: symlink (same bytes the old votes were computed on).
        link = img_dir / f"{aid}.png"
        if link.is_symlink() or link.exists():
            link.unlink()
        link.symlink_to(src_png)
        assert link.resolve() == src_png.resolve()

        # Sidecar: old schema, user corners + user type, orientation kept.
        flags = [f for f in old.get("flags", [])
                 if not f.startswith("type:") and f not in EXCLUDE_FLAGS]
        flags.append(f"type:{a['type']}")
        old_prov = old.get("gt_provenance", {})
        prov = {
            "corners": "user-annotated",
            "orientation": old_prov.get("orientation", "read-from-text"),
            "confidence": "high",
            "note": ("T17 user hand annotation (all 127 photos); reference GT "
                     "per L29 (documented sheet, not the stack below nor desk)"),
        }
        side = {
            "id": aid,
            "image": f"{aid}.png",
            "page_w": old["page_w"],
            "page_h": old["page_h"],
            "corners": [[float(x), float(y)] for x, y in a["corners"]],
            "orientation": old.get("orientation", 0),
            "layout": old.get("layout", setname.replace("_eval", "")),
            "background": old.get("background", "field"),
            "flags": flags,
            "gt_provenance": prov,
        }
        (img_dir / f"{aid}.json").write_text(json.dumps(side, indent=1) + "\n")
        built[setname] = built.get(setname, 0) + 1

    print("built sidecars:", built)
    assert built == {"agn1912_eval": 50, "capturas_eval": 62, "agn1915_eval": 15}, built

    # scale.json: copy (PNG sizes unchanged).
    for setname in ("agn1912_eval", "capturas_eval", "agn1915_eval"):
        src = OLD_ROOT / setname / "scale.json"
        dst = NEW_ROOT / setname / "scale.json"
        shutil.copyfile(src, dst)

    # classic/neural: copy the 112 (pixel-dependent only, PNGs identical).
    # agn1915 old dirs are empty; they are filled afterwards (EvalHarnessTest
    # for classic, run_neural.py for neural).
    for setname in ("agn1912_eval", "capturas_eval"):
        for sub in ("classic", "neural"):
            src_d = OLD_ROOT / setname / sub
            dst_d = NEW_ROOT / setname / sub
            dst_d.mkdir(parents=True, exist_ok=True)
            for f in sorted(src_d.glob("*.json")):
                shutil.copyfile(f, dst_d / f.name)
    for setname in ("agn1915_eval",):
        for sub in ("classic", "neural"):
            (NEW_ROOT / setname / sub).mkdir(parents=True, exist_ok=True)

    (NEW_ROOT / "README.md").write_text(
        "# user_gt — T17 reference eval sets (user hand annotation)\n\n"
        "All 127 unique photos hand-annotated by the user "
        "(/tmp/entropia-ml/anotar/annotations.json, 127 ok; types spread 79 / "
        "single 40 / cover 8). Per L29 the user's criterion is the reference: "
        "the crop covers the document being recorded (visible double page / "
        "documented sheet), not the stack below nor the desk. Old GT "
        "disagreed on 96/126 photos; the old eval dirs are FROZEN.\n\n"
        "Layout mirrors the old harness dirs (images symlinked, sidecars "
        "with user corners + user type flag, gt_provenance.corners = "
        "\"user-annotated\", orientation kept). classic/ holds copies of the "
        "old pixel-dependent votes for the 112 (PNGs byte-identical); "
        "agn1915 classic/neural are filled by EvalHarnessTest / run_neural.py. "
        "No field50_eval equivalent: agn1912 PNGs are byte-identical to "
        "field50_eval, pooling both would double-count.\n"
    )

    # ---- verification pass (read back everything) ----
    n_ok = 0
    for key in sorted(annot):
        a = annot[key]
        setname, aid = key_to_set_id(key)
        side = json.loads((NEW_ROOT / setname / "images" / f"{aid}.json").read_text())
        assert side["corners"] == [[float(x), float(y)] for x, y in a["corners"]], key
        assert side["orientation"] == json.loads(
            (OLD_ROOT / setname / "images" / f"{aid}.json").read_text())["orientation"], key
        assert f"type:{a['type']}" in side["flags"], key
        assert not any(f.startswith("type:") and f != f"type:{a['type']}"
                       for f in side["flags"]), key
        assert not (set(side["flags"]) & EXCLUDE_FLAGS), key
        assert side["gt_provenance"]["corners"] == "user-annotated", key
        assert os.path.realpath(NEW_ROOT / setname / "images" / f"{aid}.png") == \
            os.path.realpath(a["png"]), key
        n_ok += 1
    n_classic = sum(1 for _ in (NEW_ROOT / "agn1912_eval" / "classic").glob("*.json"))
    n_classic += sum(1 for _ in (NEW_ROOT / "capturas_eval" / "classic").glob("*.json"))
    n_neural = sum(1 for _ in (NEW_ROOT / "agn1912_eval" / "neural").glob("*.json"))
    n_neural += sum(1 for _ in (NEW_ROOT / "capturas_eval" / "neural").glob("*.json"))
    print(f"verified {n_ok}/127 sidecars; classic copies={n_classic} neural copies={n_neural}")
    assert n_ok == 127 and n_classic == 112 and n_neural == 112
    print(f"wrote {NEW_ROOT}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
