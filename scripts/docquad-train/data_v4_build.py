#!/usr/bin/env python3
"""Build the T24 v4 corner-training index (S2, S5, S6, S8).

219 user-annotated photos: 127 (agn1912 50 + capturas 62 + agn1915 15)
+ AGN 1917 (42) + AGN 1918 (50). AGN 1919 (30) is FINAL TEST ONLY and is
never written here (its labels live in orient-train/labels_warped.json).

agn1915 joins training now (it was held-out for v3): the parent task
explicitly allows this when documented — documented here and in
/tmp/entropia-ml/t24/results.md.

Corners are the user's exact floats (screen-geometric TL,TR,BR,BL order,
already canonical for the heatmap channels; DocQuadDetector reorders
geometrically at inference, as in v3). Types are the user's verbatim
taxonomy (1918 `newspaper` stays `newspaper`; the old user_gt 1918
sidecars mapped it to `spread`).

Output: /tmp/entropia-ml/docquad-train/data_v4/photos.json + fold0-4.json
(5-fold CV stratified by (set, type), seed 0).

English code/comments. No app code changes.
"""
from __future__ import annotations

import json
from collections import Counter, defaultdict
from pathlib import Path

A127 = Path("/tmp/entropia-ml/anotar/annotations.json")
A1917 = Path("/tmp/entropia-ml/anotar/annotations_agn1917.json")
A1918 = Path("/tmp/entropia-ml/anotar/annotations_agn1918.json")
OUT = Path("/tmp/entropia-ml/docquad-train/data_v4")

PREFIX_SET = {"agn:": "agn1912_eval", "cap:": "capturas_eval",
              "agn1915:": "agn1915_eval"}


def main() -> int:
    a127 = json.loads(A127.read_text())
    a1917 = json.loads(A1917.read_text())
    a1918 = json.loads(A1918.read_text())
    assert len(a127) == 127 and len(a1917) == 42 and len(a1918) == 50
    photos: list[dict] = []
    for key in sorted(a127):
        a = a127[key]
        setname = PREFIX_SET[[p for p in PREFIX_SET if key.startswith(p)][0]]
        src = Path(a["png"])
        assert src.is_file(), key
        assert a.get("status", "ok") == "ok", key
        photos.append({
            "id": key, "set": setname, "png": str(src),
            "corners": [[float(x), float(y)] for x, y in a["corners"]],
            "w": a["w"], "h": a["h"],
            "flags": [setname.split("_")[0], f"type:{a['type']}"],
            "type": a["type"]})
    for key in sorted(a1917):
        a = a1917[key]
        assert a.get("status", "ok") == "ok", key
        src = Path(a["png"])
        assert src.is_file(), key
        photos.append({
            "id": f"1917:{key.split(':', 1)[1]}", "set": "agn1917_eval",
            "png": str(src),
            "corners": [[float(x), float(y)] for x, y in a["corners"]],
            "w": a["w"], "h": a["h"],
            "flags": ["agn1917", f"type:{a['type']}"],
            "type": a["type"]})
    for key in sorted(a1918):
        a = a1918[key]
        assert a.get("status", "ok") == "ok", key
        src = Path(a["png"])
        assert src.is_file(), key
        photos.append({
            "id": f"1918:{key.split(':', 1)[1]}", "set": "agn1918_eval",
            "png": str(src),
            "corners": [[float(x), float(y)] for x, y in a["corners"]],
            "w": a["w"], "h": a["h"],
            "flags": ["agn1918", f"type:{a['type']}"],
            "type": a["type"]})
    print(f"photos: {len(photos)}")
    assert len(photos) == 219
    print("types:", dict(Counter((p["set"], p["type"]) for p in photos)))

    import random
    rng = random.Random(0)
    by_group: dict[tuple[str, str], list[dict]] = defaultdict(list)
    for p in photos:
        by_group[(p["set"], p["type"])].append(p)
    for v in by_group.values():
        rng.shuffle(v)
    folds: list[list[dict]] = [[] for _ in range(5)]
    for _, group in sorted(by_group.items()):
        for i, p in enumerate(group):
            folds[i % 5].append(p)
    for f in folds:
        rng.shuffle(f)
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "photos.json").write_text(json.dumps(photos, indent=1))
    for i, fold in enumerate(folds):
        (OUT / f"fold{i}.json").write_text(
            json.dumps([p["id"] for p in fold], indent=1))
        print(f"fold{i}: n={len(fold)} "
              f"types={dict(Counter((p['set'], p['type']) for p in fold))}")
    print(f"wrote {OUT}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
