#!/usr/bin/env python3
"""T52 measurement: recognition-confidence drop rule (PaddleOCR `drop_score`).

Runs candidates A (v6 tiny det + small rec) and B (tiny det + tiny rec) once
over the forms + handwritten pages (incl. the ruled blank GERMANA page) and
the CATMuS rec-only lines, capturing per-line (text, confidence) with the
T52 `ctc_decode` confidence (mean max-softmax-prob over non-blank steps).
Then scores thresholds without re-running inference and prints the
before/after CER/WER table plus blank-page emitted chars.

Usage: python3 -I scripts/ml-bench/ocr/measure_drop.py [--threads 2]
Writes /tmp/entropia-ml/ocr/drop_sweep.json
"""
from __future__ import annotations

import json
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ocr_pipeline import (Quad, ctc_decode, db_postprocess, det_preprocess,  # noqa: E402
                          quad_crop, rec_preprocess, DROP_SCORE)
from run_ocr import CANDS, load_sess  # noqa: E402
from score_ocr import micro_cer_wer, norm_keep, safe_cer, safe_wer  # noqa: E402

OCR = Path("/tmp/entropia-ml/ocr")
# T52: the PaddleOCR default rides along so the sweep always evaluates it.
THRESHOLDS = [0.0, 0.3, 0.4, DROP_SCORE, 0.6, 0.7]


def page_lines(bgr, sess):
    """Det + per-line rec; returns ([(text, conf)], n_boxes, det_ms, rec_ms)."""
    import numpy as np
    t0 = time.perf_counter()
    t_in, (scale, pad_x, pad_y, w, h) = det_preprocess(bgr, 1536)
    det_out = sess.det.run(None, {"x": t_in})[0][0, 0]
    det_ms = (time.perf_counter() - t0) * 1000
    quads = db_postprocess(det_out, sess.det_params)
    page_quads = []
    for q in quads:
        xs = np.clip((q.xs - pad_x) / scale, 0, w - 1)
        ys = np.clip((q.ys - pad_y) / scale, 0, h - 1)
        page_quads.append(Quad(xs, ys, q.score))
    page_quads.sort(key=lambda q: (q.ys.min(), q.xs.min()))
    lines = []
    rec_ms = 0.0
    for q in page_quads:
        crop = quad_crop(bgr, q)
        if crop.size == 0:
            continue
        r0 = time.perf_counter()
        [logits] = sess.rec.run(None, {"x": rec_preprocess(crop)})
        rec_ms += (time.perf_counter() - r0) * 1000
        text, _, conf = ctc_decode(logits[0], sess.vocab)
        lines.append((text.strip(), float(conf)))
    return lines, len(page_quads), det_ms, rec_ms


def main() -> int:
    import cv2
    threads = int(sys.argv[sys.argv.index("--threads") + 1]) if "--threads" in sys.argv else 2
    gt = [json.loads(l) for l in (OCR / "gt.jsonl").read_text(encoding="utf-8").splitlines()]
    pages = [e for e in gt if e["subset"] in ("forms", "handwritten")]
    rec_only = [e for e in gt if e["subset"] == "catmus_rec_only"]

    # per-candidate, per-page: ordered [(text, conf)]
    data: dict = {}
    for c in ["A", "B"]:
        det_id, rec_id = CANDS[c]
        sess = load_sess(det_id, rec_id, threads)
        pages_out = {}
        for e in pages:
            bgr = cv2.imread(str(OCR / "pages" / e["image"]))
            lines, n_boxes, det_ms, rec_ms = page_lines(bgr, sess)
            pages_out[e["id"]] = {
                "subset": e["subset"], "ref": e["text"], "lines": lines,
                "n_boxes": n_boxes, "det_ms": round(det_ms, 1), "rec_ms": round(rec_ms, 1),
            }
        lines_out = {}
        for e in rec_only:
            bgr = cv2.imread(str(OCR / "pages" / e["image"]))
            t0 = time.perf_counter()
            [logits] = sess.rec.run(None, {"x": rec_preprocess(bgr)})
            r_ms = (time.perf_counter() - t0) * 1000
            text, _, conf = ctc_decode(logits[0], sess.vocab)
            lines_out[e["id"]] = {
                "subset": e["subset"], "ref": e["text"],
                "lines": [(text.strip(), float(conf))], "rec_ms": round(r_ms, 1),
            }
        data[c] = {"pages": pages_out, "rec_only": lines_out}
        print(f"cand {c}: {len(pages_out)} pages, {len(lines_out)} rec-only lines", flush=True)

    report: dict = {}
    for c in ["A", "B"]:
        report[c] = {}
        for t in THRESHOLDS:
            hyps: dict[str, list] = {}
            refs: dict[str, list] = {}
            for pid, p in list(data[c]["pages"].items()) + list(data[c]["rec_only"].items()):
                kept = "\n".join(tx for tx, cf in p["lines"] if cf >= t)
                sub = p["subset"]
                hyps.setdefault(sub, []).append(kept)
                refs.setdefault(sub, []).append(p["ref"])
            rows = {}
            for sub in hyps:
                hk = [norm_keep(h) for h in hyps[sub]]
                rk = [norm_keep(r) for r in refs[sub]]
                # blank ruled page(s): CER undefined — chars of the kept page text
                blank_chars = sum(
                    len("\n".join(tx for tx, cf in p["lines"] if cf >= t))
                    for pid, p in data[c]["pages"].items()
                    if norm_keep(p["ref"]) == ""
                )
                micro_cer, micro_wer = (0.0, 0.0)
                nonblank = [(h, r) for h, r in zip(hk, rk) if r != ""]
                if nonblank:
                    micro_cer, micro_wer = micro_cer_wer([h for h, _ in nonblank],
                                                         [r for _, r in nonblank])
                    mean_cer = sum(safe_cer(r, h) for h, r in nonblank) / len(nonblank)
                    mean_wer = sum(safe_wer(r, h) for h, r in nonblank) / len(nonblank)
                else:
                    mean_cer = mean_wer = 0.0
                rows[sub] = {"n": len(hk), "micro_cer": round(micro_cer, 4),
                             "micro_wer": round(micro_wer, 4),
                             "mean_cer": round(mean_cer, 4),
                             "mean_wer": round(mean_wer, 4),
                             "blank_chars": blank_chars}
            report[c][str(t)] = rows
            line = f"== cand {c} drop>={t}"
            for sub, r in rows.items():
                line += (f" | {sub}: n={r['n']} microCER={r['micro_cer']:.4f} "
                         f"WER={r['micro_wer']:.4f} blank={r['blank_chars']}")
            print(line, flush=True)
    (OCR / "drop_sweep.json").write_text(json.dumps(report, indent=2))
    (OCR / "drop_lines.json").write_text(json.dumps(data, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
