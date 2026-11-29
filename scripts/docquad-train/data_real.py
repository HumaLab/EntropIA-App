#!/usr/bin/env python3
"""Real GT index + stratified 5-fold splits (T16, S8).

Reads /tmp/entropia-ml/agn1912_eval/images/*.json (preferred quads for the
50 field photos) + /tmp/entropia-ml/capturas_eval/images/*.json (62),
builds a unified photo list with type labels, and writes stratified
5-fold splits under /tmp/entropia-ml/docquad-train/data/.

Types are reconciled to a small set for stratification:
  spread-like : type:spread, type:newspaper-bound-volume, type:booklet-spread
  single-like : type:single, type:newspaper-clipping, type:leaflet,
                type:folded-sheet, type:stack
  cover       : type:cover
Held-out rule: every reported number is on photos the model never saw
(synthetic textures for a fold only use that fold's train photos).
"""
from __future__ import annotations

import hashlib
import json
from collections import Counter, defaultdict
from pathlib import Path

AGN = Path("/tmp/entropia-ml/agn1912_eval/images")
CAP = Path("/tmp/entropia-ml/capturas_eval/images")
OUT = Path("/tmp/entropia-ml/docquad-train/data")


def coarse_type(flags: list[str]) -> str:
    t = next((f.split(":", 1)[1] for f in flags if f.startswith("type:")), "single")
    if t in ("spread", "newspaper-bound-volume", "booklet-spread"):
        return "spread"
    if t == "cover":
        return "cover"
    return "single"


def load_photos() -> list[dict]:
    photos = []
    for f in sorted(AGN.glob("*.json")):
        j = json.loads(f.read_text())
        photos.append({"id": f"agn:{j['id']}", "src": "agn1912_eval",
                       "png": str(AGN / j["image"]), "json": str(f),
                       "corners": j["corners"], "w": j["page_w"], "h": j["page_h"],
                       "flags": j["flags"], "type": coarse_type(j["flags"]),
                       "hand": bool("fingers" in j["flags"] or "spread" in coarse_type(j["flags"]))})
    for f in sorted(CAP.glob("*.json")):
        j = json.loads(f.read_text())
        photos.append({"id": f"cap:{j['id']}", "src": "capturas_eval",
                       "png": str(CAP / j["image"]), "json": str(f),
                       "corners": j["corners"], "w": j["page_w"], "h": j["page_h"],
                       "flags": j["flags"], "type": coarse_type(j["flags"]),
                       "hand": bool("fingers" in j["flags"])})
    return photos


def strat_folds(photos: list[dict], k: int = 5, seed: int = 0) -> list[list[dict]]:
    import random
    rng = random.Random(seed)
    by_type: dict[str, list[dict]] = defaultdict(list)
    for p in photos:
        by_type[p["type"]].append(p)
    for v in by_type.values():
        rng.shuffle(v)
    folds: list[list[dict]] = [[] for _ in range(k)]
    for _, group in sorted(by_type.items()):
        for i, p in enumerate(group):
            folds[i % k].append(p)
    for f in folds:
        rng.shuffle(f)
    return folds


def main() -> int:
    photos = load_photos()
    print(f"photos: {len(photos)} (agn={sum(1 for p in photos if p['src']=='agn1912_eval')}, "
          f"cap={sum(1 for p in photos if p['src']=='capturas_eval')})")
    print("types:", dict(Counter(p["type"] for p in photos)))
    folds = strat_folds(photos)
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "photos.json").write_text(json.dumps(photos, indent=1))
    for i, fold in enumerate(folds):
        (OUT / f"fold{i}.json").write_text(json.dumps([p["id"] for p in fold], indent=1))
        print(f"fold{i}: n={len(fold)} types={dict(Counter(p['type'] for p in fold))}")
    # Dedupe check: agn PNGs are byte-identical to field50; we only use agn quads once.
    print("wrote", OUT)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
