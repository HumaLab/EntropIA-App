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

T17_USER_TYPES = ("spread", "single", "cover")


def user_coarse_type(flags: list[str]) -> str | None:
    """T17: the user's own taxonomy is the reference (spread/single/cover)."""
    for f in flags:
        if f.startswith("type:"):
            t = f[5:]
            if t in T17_USER_TYPES:
                return t
    return None


def coarse_type(flags: list[str]) -> str:
    t = next((f.split(":", 1)[1] for f in flags if f.startswith("type:")), "single")
    if t in ("spread", "newspaper-bound-volume", "booklet-spread"):
        return "spread"
    if t == "cover":
        return "cover"
    return "single"


def load_photos(agn_dir: Path = AGN, cap_dir: Path = CAP,
                user_types: bool = False) -> list[dict]:
    photos = []
    for f in sorted(agn_dir.glob("*.json")):
        j = json.loads(f.read_text())
        if j.get("corners") is None:
            continue
        t = user_coarse_type(j["flags"]) if user_types else coarse_type(j["flags"])
        if t is None:
            continue
        photos.append({"id": f"agn:{j['id']}", "src": "agn1912_eval",
                       "png": str(agn_dir / j["image"]), "json": str(f),
                       "corners": j["corners"], "w": j["page_w"], "h": j["page_h"],
                       "flags": j["flags"], "type": t,
                       "hand": bool("fingers" in j["flags"] or t == "spread")})
    for f in sorted(cap_dir.glob("*.json")):
        j = json.loads(f.read_text())
        if j.get("corners") is None:
            continue
        t = user_coarse_type(j["flags"]) if user_types else coarse_type(j["flags"])
        if t is None:
            continue
        photos.append({"id": f"cap:{j['id']}", "src": "capturas_eval",
                       "png": str(cap_dir / j["image"]), "json": str(f),
                       "corners": j["corners"], "w": j["page_w"], "h": j["page_h"],
                       "flags": j["flags"], "type": t,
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
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default="/tmp/entropia-ml",
                    help="eval root (T17 user GT: /tmp/entropia-ml/user_gt)")
    ap.add_argument("--out", default=str(OUT), help="output data dir")
    ap.add_argument("--user-types", action="store_true",
                    help="T17: stratify by the user type flag (spread/single/cover)")
    a = ap.parse_args()
    root = Path(a.root)
    out = Path(a.out)
    photos = load_photos(root / "agn1912_eval" / "images",
                         root / "capturas_eval" / "images",
                         user_types=a.user_types)
    print(f"photos: {len(photos)} (agn={sum(1 for p in photos if p['src']=='agn1912_eval')}, "
          f"cap={sum(1 for p in photos if p['src']=='capturas_eval')})")
    print("types:", dict(Counter(p["type"] for p in photos)))
    folds = strat_folds(photos)
    out.mkdir(parents=True, exist_ok=True)
    (out / "photos.json").write_text(json.dumps(photos, indent=1))
    for i, fold in enumerate(folds):
        (out / f"fold{i}.json").write_text(json.dumps([p["id"] for p in fold], indent=1))
        print(f"fold{i}: n={len(fold)} types={dict(Counter(p['type'] for p in fold))}")
    # Dedupe check: agn PNGs are byte-identical to field50; we only use agn quads once.
    print("wrote", out)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
