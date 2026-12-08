#!/usr/bin/env python3
"""T52: rescore captured per-line (text, conf) at arbitrary thresholds.

Reads /tmp/entropia-ml/ocr/drop_lines.json (written by measure_drop.py),
prints the CER/WER table plus blank-page detail and, with --detail, the
per-line confidences of the blank page and of lines dropped at each step.

Usage: python3 -I scripts/ml-bench/ocr/rescore_drop.py 0.45 0.5 0.55 0.6 [--detail]
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from score_ocr import micro_cer_wer, norm_keep, safe_cer, safe_wer  # noqa: E402

OCR = Path("/tmp/entropia-ml/ocr")


def main() -> int:
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    detail = "--detail" in sys.argv
    thresholds = [float(a) for a in args] or [0.0, 0.5, 0.55, 0.6]
    data = json.loads((OCR / "drop_lines.json").read_text())
    for c in ["A", "B"]:
        print(f"== cand {c}", flush=True)
        pages = data[c]["pages"]
        rec_only = data[c]["rec_only"]
        for t in thresholds:
            hyps: dict[str, list] = {}
            refs: dict[str, list] = {}
            for pid, p in list(pages.items()) + list(rec_only.items()):
                kept = "\n".join(tx for tx, cf in p["lines"] if cf >= t)
                hyps.setdefault(p["subset"], []).append(kept)
                refs.setdefault(p["subset"], []).append(p["ref"])
            cells = []
            for sub in ("forms", "handwritten", "catmus_rec_only"):
                hk = [norm_keep(h) for h in hyps[sub]]
                rk = [norm_keep(r) for r in refs[sub]]
                nb = [(h, r) for h, r in zip(hk, rk) if r == ""]
                nonblank = [(h, r) for h, r in zip(hk, rk) if r != ""]
                micro_cer, micro_wer = micro_cer_wer([h for h, _ in nonblank],
                                                     [r for _, r in nonblank])
                mean_cer = sum(safe_cer(r, h) for h, r in nonblank) / len(nonblank)
                blank_chars = sum(len(h) for h, _ in nb)
                cells.append(f"{sub}: CER={micro_cer:.4f}/{mean_cer:.4f} "
                             f"WER={micro_wer:.4f} blank={blank_chars}")
            print(f"  drop>={t} | " + " | ".join(cells), flush=True)
        if detail:
            blank_ids = [pid for pid, p in pages.items() if norm_keep(p["ref"]) == ""]
            for pid in blank_ids:
                print(f"  blank {pid} cand {c}:", flush=True)
                for tx, cf in pages[pid]["lines"]:
                    print(f"    conf={cf:.3f} text={tx!r}", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
