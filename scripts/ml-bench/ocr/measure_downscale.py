#!/usr/bin/env python3
"""T56 measurement: pre-downscale pages before the T38 det+rec pipeline.

Runs candidates A (v6 tiny det + small rec) and B (tiny + tiny) over the
20-page T38 sample (10 XFUND forms + 10 GERMANA incl. the ruled blank) with
the page pre-downscaled so its long side is <= TARGET (INTER_AREA, aspect
kept; pages at/below TARGET keep every pixel). Detection stays at the T38
1536 letterbox; `--no-ori` (T38 found the textline-ori hurts); drop reported
at 0.0 (T38 baseline) and at the production 0.54 (OcrEngine.REC_MIN_CONFIDENCE).

Writes nothing by default (stdout table); with --json writes the per-page
 kept/conf lines for rescoring.

Usage: python3 -I scripts/ml-bench/ocr/measure_downscale.py [--targets 3072,2560,2048,1600] [--cands A,B] [--threads 2] [--json out.json]
"""
from __future__ import annotations

import json
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ocr_pipeline import Quad, ctc_decode, db_postprocess, det_preprocess, quad_crop, rec_preprocess  # noqa: E402
from run_ocr import CANDS, load_sess  # noqa: E402
from score_ocr import micro_cer_wer, norm_keep  # noqa: E402

OCR = Path("/tmp/entropia-ml/ocr")


def scale_bgr(bgr, target):
    import cv2
    if target is None:
        return bgr
    h, w = bgr.shape[:2]
    L = max(h, w)
    if L <= target:
        return bgr
    s = target / L
    return cv2.resize(bgr, (round(w * s), round(h * s)), interpolation=cv2.INTER_AREA)


def run_one(sess, bgr):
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
    args = sys.argv[1:]
    def opt(name, default):
        return args[args.index(name) + 1] if name in args else default
    targets_raw = opt("--targets", "full,3072,2560,2048,1600")
    cands = opt("--cands", "A,B").split(",")
    threads = int(opt("--threads", "2"))
    limit = int(opt("--limit", "0"))
    json_out = opt("--json", "")

    targets: list = []
    for t in targets_raw.split(","):
        targets.append(None if t == "full" else int(t))

    gt = [json.loads(l) for l in (OCR / "gt.jsonl").read_text(encoding="utf-8").splitlines()]
    pages = [e for e in gt if e["subset"] in ("forms", "handwritten")]
    if limit:
        pages = pages[:limit]

    dump: dict = {}
    for c in cands:
        det_id, rec_id = CANDS[c]
        sess = load_sess(det_id, rec_id, threads)
        for tgt in targets:
            tag = "full" if tgt is None else str(tgt)
            hyps0: dict[str, list] = {"forms": [], "handwritten": []}
            refs: dict[str, list] = {"forms": [], "handwritten": []}
            hyps54: dict[str, list] = {"forms": [], "handwritten": []}
            nboxes: dict[str, list] = {"forms": [], "handwritten": []}
            kept0: dict[str, int] = {"forms": 0, "handwritten": 0}
            kept54: dict[str, int] = {"forms": 0, "handwritten": 0}
            blank0 = blank54 = 0
            for e in pages:
                bgr = cv2.imread(str(OCR / "pages" / e["image"]))
                sbgr = scale_bgr(bgr, tgt)
                lines, nb, _, _ = run_one(sess, sbgr)
                if json_out:
                    dump.setdefault(c, {}).setdefault(tag, {})[e["id"]] = {
                        "subset": e["subset"], "lines": lines, "n_boxes": nb}
                sub = e["subset"]
                if norm_keep(e["text"]) == "":
                    blank0 += len("\n".join(tx for tx, _ in lines))
                    blank54 += len("\n".join(tx for tx, cf in lines if cf >= 0.54))
                    continue
                hyps0[sub].append("\n".join(tx for tx, _ in lines))
                hyps54[sub].append("\n".join(tx for tx, cf in lines if cf >= 0.54))
                refs[sub].append(e["text"])
                nboxes[sub].append(nb)
                kept0[sub] += len(lines)
                kept54[sub] += sum(1 for _, cf in lines if cf >= 0.54)
            for sub in ("forms", "handwritten"):
                hk0 = [norm_keep(h) for h in hyps0[sub]]
                hk54 = [norm_keep(h) for h in hyps54[sub]]
                rk = [norm_keep(r) for r in refs[sub]]
                mc0, mw0 = micro_cer_wer(hk0, rk)
                mc54, mw54 = micro_cer_wer(hk54, rk)
                meanb = sum(nboxes[sub]) / max(1, len(nboxes[sub]))
                print(f"cand {c} target {tag} sub {sub} n={len(hk0)} "
                      f"drop0 CER={mc0:.4f} WER={mw0:.4f} keptLines={kept0[sub]} "
                      f"| drop0.54 CER={mc54:.4f} WER={mw54:.4f} keptLines={kept54[sub]} "
                      f"meanBoxes={meanb:.1f}", flush=True)
            print(f"cand {c} target {tag} blank chars drop0={blank0} drop0.54={blank54}", flush=True)
    if json_out:
        Path(json_out).write_text(json.dumps(dump, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
