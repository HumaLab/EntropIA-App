#!/usr/bin/env python3
"""JVM validation with retrained votes (T16): vote-swap + restore protocol.

Why: the harness sha-pins catalog weights (OnnxEngine.Integrity), so a
models-dir copy with swapped weights evaluates as model-absent. App code
and the catalog are FROZEN (no changes allowed). The two JVM tests that
exercise the EXACT production entry with recorded votes
(AutoCorrectFieldLevelsTest, AgnEvalSpreadTest) are read-only over
/tmp/eval classic JSONs, so this script:
  1. md5-manifests every classic/*.json in the 3 sets,
  2. swaps ONLY prod_dq_quad/prod_dq_conf to the candidate model votes,
  3. (human runs the gradle tests),
  4. restores byte-identical backups and verifies md5s.

Step 4 is mandatory: user GT/records must be bit-identical afterwards.
Usage:
  venv/bin/python scripts/docquad-train/jvm_vote_swap.py --votes votes.json backup
  ... run gradle tests ...
  venv/bin/python scripts/docquad-train/jvm_vote_swap.py --votes votes.json restore
votes.json: {"<set>:<id>": {"quad": [[x,y]x4], "conf": f}} (page px).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import shutil
from pathlib import Path

SETS = ("agn1912_eval", "capturas_eval", "field50_eval")
ROOT = Path("/tmp/entropia-ml")
BACKUP = Path("/tmp/entropia-ml/docquad-train/jvm_swap_backup")
MANIFEST = BACKUP / "md5.json"


def md5(p: Path) -> str:
    h = hashlib.md5()
    with open(p, "rb") as f:
        for c in iter(lambda: f.read(1 << 16), b""):
            h.update(c)
    return h.hexdigest()


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--votes", required=True)
    ap.add_argument("action", choices=("backup", "restore"))
    args = ap.parse_args()
    votes = json.loads(Path(args.votes).read_text())
    def backup_path(rel: str) -> Path:
        # backup layout is flat per set: <set>/<file.json>
        s, _, name = rel.partition("/classic/")
        return BACKUP / s / name
    if args.action == "backup":
        BACKUP.mkdir(parents=True, exist_ok=True)
        manifest = {}
        for s in SETS:
            for f in sorted((ROOT / s / "classic").glob("*.json")):
                rel = f"{s}/classic/{f.name}"
                (BACKUP / s).mkdir(parents=True, exist_ok=True)
                shutil.copy2(f, BACKUP / s / f.name)
                manifest[rel] = md5(f)
                gid = f"{s}:{f.stem}"
                if gid in votes:
                    j = json.loads(f.read_text())
                    j["prod_dq_quad"] = votes[gid]["quad"]
                    j["prod_dq_conf"] = votes[gid]["conf"]
                    f.write_text(json.dumps(j))
        MANIFEST.write_text(json.dumps(manifest, indent=1, sort_keys=True))
        print(f"backup: {len(manifest)} files, votes applied for "
              f"{sum(1 for g in votes if True)} gids")
    else:
        manifest = json.loads(MANIFEST.read_text())
        assert (BACKUP).is_dir(), "no backup dir; cannot restore"
        bad = []
        for rel in manifest:
            src = backup_path(rel)
            dst = ROOT / rel
            shutil.copy2(src, dst)
            if md5(dst) != manifest[rel]:
                bad.append(rel)
        if bad:
            print(f"RESTORE FAILED for {len(bad)} files: {bad[:5]}")
            return 1
        print(f"restore: {len(manifest)} files byte-identical, verified")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
