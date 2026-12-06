#!/usr/bin/env python3
"""T35 S5/S8: fetch ~freely-licensed non-document photos for the orientation-robustness probe.

Downloads Lorem Picsum photos (Unsplash license) into /tmp/entropia-ml/nondoc/orig/
(scratch only, never in the repo) and writes sources.csv with per-photo source +
license. Plain urllib with a generic User-Agent; no personal data sent.

Usage:
  /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/nondoc/fetch_nondoc.py

Layout mirrors the other ml-bench eval dirs (images live outside the repo).
"""
from __future__ import annotations

import csv
import json
import sys
import time
import urllib.request
from pathlib import Path

UA = "Mozilla/5.0 (X11; Linux x86_64) entropia-ml-bench/1.0"
LICENSE = "Unsplash License"
LICENSE_URL = "https://unsplash.com/license"

# 62 candidates across people / landscapes / animals / objects / indoor / street.
# Final 40 are picked after the contact-sheet review (see README in this dir).
CANDIDATE_IDS = [
    0, 10, 12, 15, 16, 26, 28, 29, 30, 42, 60, 64, 65, 96, 102, 106,
    108, 111, 119, 120, 122, 133, 164, 175, 183, 190, 192, 195, 200,
    201, 211, 212, 217, 219, 230, 231, 234, 235, 236, 237, 238, 239,
    250, 257, 260, 274, 292, 299, 306, 312, 326, 367, 385, 425, 433,
    1005, 1011, 1027, 1024, 1025, 1084, 582,
]

ROOT = Path("/tmp/entropia-ml/nondoc")
ORIG = ROOT / "orig"


def get_json(url: str) -> dict | list:
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.loads(r.read().decode("utf-8"))


INFO_CACHE = ROOT / "orig" / ".info_cache.json"


def load_info_map() -> dict:
    """Author/page info for all candidates via the paginated list API
    (one request per 100 photos instead of one per photo)."""
    if INFO_CACHE.is_file():
        try:
            cached = json.loads(INFO_CACHE.read_text())
            if all(str(pid) in cached for pid in CANDIDATE_IDS):
                return cached
        except Exception:  # noqa: BLE001
            pass
    found: dict = {}
    page = 1
    while len(found) < len(CANDIDATE_IDS) and page <= 15:
        try:
            batch = get_json(f"https://picsum.photos/v2/list?page={page}&limit=100")
        except Exception as e:  # noqa: BLE001
            print(f"list page {page}: FAILED {type(e).__name__}: {e}")
            break
        if not batch:
            break
        for entry in batch:
            if int(entry["id"]) in CANDIDATE_IDS:
                found[str(entry["id"])] = entry
        page += 1
    try:
        INFO_CACHE.write_text(json.dumps(found, indent=1))
    except Exception:  # noqa: BLE001
        pass
    return found


def main() -> int:
    ORIG.mkdir(parents=True, exist_ok=True)
    info_map = load_info_map()
    missing = [pid for pid in CANDIDATE_IDS if str(pid) not in info_map]
    if missing:
        print(f"no list-API info for IDs: {missing} (per-id fallback)")
        for pid in missing:
            try:
                info_map[str(pid)] = get_json(f"https://picsum.photos/id/{pid}/info")
            except Exception as e:  # noqa: BLE001
                print(f"info {pid}: FAILED {type(e).__name__}: {e}")
    rows = []
    # Rule: any failed download -> non-zero exit, listing the failed IDs
    # (partial success still fails so a short probe never runs silently
    # on incomplete data; an empty result fails before touching rows[0]).
    failed: list[int] = []
    for pid in CANDIDATE_IDS:
        base = f"picsum-{pid}"
        out = ORIG / f"{base}.jpg"
        info = info_map.get(str(pid), {})
        author = info.get("author", "")
        page_url = info.get("url", "")
        dl = f"https://picsum.photos/id/{pid}/1600"
        if not out.is_file():
            try:
                req = urllib.request.Request(dl, headers={"User-Agent": UA})
                with urllib.request.urlopen(req, timeout=60) as r:
                    data = r.read()
                if len(data) < 20_000:
                    print(f"download {pid}: suspiciously small ({len(data)} B), skipped")
                    failed.append(pid)
                    continue
                out.write_bytes(data)
                print(f"download {pid}: {len(data)} B -> {out.name} (by {author})")
            except Exception as e:  # noqa: BLE001
                print(f"download {pid}: FAILED {type(e).__name__}: {e}")
                failed.append(pid)
                continue
        else:
            print(f"download {pid}: cached {out.name} (by {author})")
        rows.append({
            "base_id": base,
            "picsum_id": str(pid),
            "image_url": dl,
            "photo_page_url": page_url,
            "author": author,
            "license": LICENSE,
            "license_url": LICENSE_URL,
            "category": "",
            "has_text": "",
            "notes": "",
        })
        time.sleep(0.2)
    if not rows:
        print(f"ERROR: no downloads succeeded ({len(failed)} failed: {failed}); "
              f"not writing {ROOT / 'sources.csv'}", file=sys.stderr)
        return 1
    with open(ROOT / "sources.csv", "w", newline="") as f:
        w = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        w.writeheader()
        w.writerows(rows)
    print(f"wrote {ROOT / 'sources.csv'} with {len(rows)} rows")
    if failed:
        print(f"ERROR: {len(failed)} download(s) failed: {failed}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
