#!/usr/bin/env python3
"""Score T38 predictions: page-level CER/WER with jiwer, both normalizations.

Normalization: NFC + collapse whitespace. Primary run keeps case and
punctuation; secondary run lowercases and strips punctuation.
Reports per-subset (forms / handwritten / historical-printed-substitute)
mean and micro-average, plus per-model latency/page and model sizes.

Writes /tmp/entropia-ml/ocr/results.md (table + notes placeholders).

Usage: python3 -I scripts/ml-bench/ocr/score_ocr.py
"""
from __future__ import annotations

import json
import re
import unicodedata
from pathlib import Path

import jiwer

OCR = Path("/tmp/entropia-ml/ocr")
CAND_NAMES = {
    "A": "v6 tiny det + v6 small rec",
    "B": "v6 tiny det + v6 tiny rec",
    "C": "v6 small det + v6 small rec",
    "D": "v5 mobile det + latin v5 rec (ref)",
}


def norm_keep(s: str) -> str:
    s = unicodedata.normalize("NFC", s)
    return re.sub(r"\s+", " ", s).strip()


def norm_lower_nopunct(s: str) -> str:
    s = norm_keep(s).lower()
    return re.sub(r"[^\w\s]", "", s, flags=re.UNICODE)


def safe_wer(ref: str, hyp: str) -> float:
    try:
        return jiwer.process_words(ref, hyp).wer
    except Exception:  # noqa: BLE001 - empty strings
        return 0.0 if ref == hyp else 1.0


def safe_cer(ref: str, hyp: str) -> float:
    try:
        return jiwer.process_characters(ref, hyp).cer
    except Exception:  # noqa: BLE001 - empty strings
        return 0.0 if ref == hyp else 1.0


def micro_cer_wer(hyps: list[str], refs: list[str]) -> tuple[float, float]:
    return jiwer.cer(refs, hyps), jiwer.wer(refs, hyps)


def main() -> int:
    gt = {json.loads(l)["id"]: json.loads(l)
          for l in (OCR / "gt.jsonl").read_text(encoding="utf-8").splitlines()}
    models = {m["id"]: m for m in
              json.loads((OCR / "models.json").read_text())["models"]}

    results: dict = {}
    for tag in ["A", "B", "C", "D", "A_noori", "B_noori", "C_noori", "D_noori"]:
        p = OCR / f"pred_{tag}.jsonl"
        if not p.exists():
            continue
        preds = [json.loads(l) for l in p.read_text(encoding="utf-8").splitlines()]
        subsets: dict[str, dict[str, list]] = {}
        blank_fp: dict[str, list] = {}
        for pr in preds:
            g = gt[pr["id"]]
            ref_k = norm_keep(g["text"])
            if ref_k == "":
                # Blank page (GERMANA p0180: ruled empty page, 0-byte
                # transcript). CER is undefined; report emitted chars as
                # false positives instead of polluting the aggregates.
                blank_fp.setdefault(g["subset"], []).append((pr["id"], pr["text"]))
                continue
            s = subsets.setdefault(g["subset"], {"hyp": [], "ref": [], "lat": [], "boxes": []})
            s["hyp"].append(pr["text"])
            s["ref"].append(g["text"])
            s["lat"].append(pr["total_ms"])
            s["boxes"].append(pr["n_boxes"])
        rows = {}
        for sub, d in subsets.items():
            hyp_k = [norm_keep(h) for h in d["hyp"]]
            ref_k = [norm_keep(r) for r in d["ref"]]
            hyp_l = [norm_lower_nopunct(h) for h in d["hyp"]]
            ref_l = [norm_lower_nopunct(r) for r in d["ref"]]
            per_page_cer = [safe_cer(r, h) for h, r in zip(hyp_k, ref_k)]
            per_page_wer = [safe_wer(r, h) for h, r in zip(hyp_k, ref_k)]
            per_page_cer_l = [safe_cer(r, h) for h, r in zip(hyp_l, ref_l)]
            per_page_wer_l = [safe_wer(r, h) for h, r in zip(hyp_l, ref_l)]
            import numpy as np
            micro_cer, micro_wer = micro_cer_wer(hyp_k, ref_k)
            micro_cer_l, micro_wer_l = micro_cer_wer(hyp_l, ref_l)
            rows[sub] = {
                "n": len(d["hyp"]),
                "micro_cer": micro_cer,
                "micro_wer": micro_wer,
                "mean_cer": float(np.mean(per_page_cer)),
                "mean_wer": float(np.mean(per_page_wer)),
                "micro_cer_low": micro_cer_l,
                "micro_wer_low": micro_wer_l,
                "mean_cer_low": float(np.mean(per_page_cer_l)),
                "mean_wer_low": float(np.mean(per_page_wer_l)),
                "mean_lat_ms": float(np.mean(d["lat"])),
                "mean_boxes": float(np.mean(d["boxes"])),
            }
        results[tag] = {"subsets": rows, "blank_fp":
                          {s: [(i, t) for i, t in v] for s, v in blank_fp.items()}}
        print(f"== {tag}", flush=True)
        for sub, r in rows.items():
            print(f"  {sub:15} n={r['n']} micro CER={r['micro_cer']:.3f} WER={r['micro_wer']:.3f} "
                  f"mean CER={r['mean_cer']:.3f} WER={r['mean_wer']:.3f} "
                  f"low micro CER={r['micro_cer_low']:.3f} WER={r['micro_wer_low']:.3f} "
                  f"lat={r['mean_lat_ms']:.0f}ms boxes={r['mean_boxes']:.0f}", flush=True)

    (OCR / "scores.json").write_text(json.dumps(results, indent=2))
    return 0


if __name__ == "__main__":
    import sys
    sys.exit(main())
