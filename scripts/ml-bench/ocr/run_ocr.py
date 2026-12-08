#!/usr/bin/env python3
"""Run the T38 OCR candidates over the /tmp/entropia-ml/ocr sample.

Candidates (det + rec), all with 2 CPU threads:
  A) v6 tiny det + v6 small rec      B) v6 tiny det + v6 tiny rec
  C) v6 small det + v6 small rec     D) v5 mobile det + latin v5 rec (reference)
Optional textline-orientation pre-rotation (--ori on/off, default on).

Writes /tmp/entropia-ml/ocr/pred_<cand>[_noori].jsonl:
  {id, subset, text, n_boxes, det_ms, rec_ms, ori_ms, total_ms}

CATMuS lines are rec-only (the crop is the whole line image).

Usage: python3 -I scripts/ml-bench/ocr/run_ocr.py [--cand A|B|C|D|all] [--ori|--no-ori]
       [--limit N] [--threads 2]
"""
from __future__ import annotations

import json
import sys
import time
from pathlib import Path

import cv2

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ocr_pipeline import (DetParams, OrtSessions, load_det_params, load_vocab,  # noqa: E402
                          make_session, page_predict, rec_preprocess, ctc_decode,
                          textline_preprocess)

OCR = Path("/tmp/entropia-ml/ocr")
MODELS = Path("/tmp/entropia-ml/models")

CANDS = {
    "A": ("pp-ocrv6-tiny-det", "pp-ocrv6-small-rec"),
    "B": ("pp-ocrv6-tiny-det", "pp-ocrv6-tiny-rec"),
    "C": ("pp-ocrv6-small-det", "pp-ocrv6-small-rec"),
    "D": ("pp-ocrv5-mobile-det", "latin5"),
}


def load_rec_vocab(rec_id: str) -> list:
    if rec_id == "latin5":
        lines = (OCR / "latin_PP-OCRv5_mobile_rec_dict.txt").read_text(
            encoding="utf-8").split("\n")
        # RecDictLoader: skip truly empty lines, keep everything else (incl. " ").
        toks = [l for l in lines if l != ""]
        # Drop a single trailing "" produced by the final newline.
        return [""] + toks
    return load_vocab(str(MODELS / rec_id / "inference.yml"))


def load_sess(det_id: str, rec_id: str, threads: int) -> OrtSessions:
    det = make_session(str(MODELS / det_id / "inference.onnx"), threads)
    det_params = load_det_params(str(MODELS / det_id / "inference.yml"))
    if rec_id == "latin5":
        rec = make_session(str(OCR / "latin_PP-OCRv5_mobile_rec.ort"), threads)
    else:
        rec = make_session(str(MODELS / rec_id / "inference.onnx"), threads)
    return OrtSessions(det, rec, det_params, load_rec_vocab(rec_id))


def main() -> int:
    args = sys.argv[1:]
    cands = ["A", "B", "C", "D"]
    if "--cand" in args:
        cands = args[args.index("--cand") + 1].split(",")
    use_ori = "--no-ori" not in args
    limit = int(args[args.index("--limit") + 1]) if "--limit" in args else 0
    threads = int(args[args.index("--threads") + 1]) if "--threads" in args else 2

    gt = [json.loads(l) for l in (OCR / "gt.jsonl").read_text(encoding="utf-8").splitlines()]
    pages = [e for e in gt if e["subset"] in ("forms", "handwritten")]
    lines = [e for e in gt if e["subset"] == "catmus_rec_only"]
    if limit:
        pages = pages[:limit]
        lines = lines[:limit]

    ori_sess = make_session(str(MODELS / "pp-lcnet-textline-ori" / "inference.onnx"),
                            threads) if use_ori else None
    tag = "" if use_ori else "_noori"
    for c in cands:
        det_id, rec_id = CANDS[c]
        sess = load_sess(det_id, rec_id, threads)
        out = OCR / f"pred_{c}{tag}.jsonl"
        with out.open("w", encoding="utf-8") as f:
            for e in pages:
                bgr = cv2.imread(str(OCR / "pages" / e["image"]))
                text, quads, tm = page_predict(bgr, sess, ori_sess=ori_sess)
                f.write(json.dumps({"id": e["id"], "subset": e["subset"], "text": text,
                                    "n_boxes": tm["n_boxes"], **{k: round(v, 1) for k, v in tm.items()
                                                                 if k != "n_boxes"}},
                                   ensure_ascii=False) + "\n")
            for e in lines:  # rec-only: whole line image is the crop
                bgr = cv2.imread(str(OCR / "pages" / e["image"]))
                crop = bgr
                t0 = time.perf_counter()
                o_ms = 0.0
                if ori_sess is not None:
                    [lo] = ori_sess.run(None, {"x": textline_preprocess(crop)})
                    if int(lo.argmax()) == 1:
                        crop = cv2.rotate(crop, cv2.ROTATE_180)
                    o_ms = (time.perf_counter() - t0) * 1000
                t1 = time.perf_counter()
                [logits] = sess.rec.run(None, {"x": rec_preprocess(crop)})
                r_ms = (time.perf_counter() - t1) * 1000
                text, extra, _conf = ctc_decode(logits[0], sess.vocab)
                sess.extra_class_hits.append(extra)
                f.write(json.dumps({"id": e["id"], "subset": e["subset"], "text": text.strip(),
                                    "n_boxes": 1, "det_ms": 0.0,
                                    "rec_ms": round(r_ms, 1), "ori_ms": round(o_ms, 1),
                                    "total_ms": round((time.perf_counter() - t0) * 1000, 1)},
                                   ensure_ascii=False) + "\n")
        n_extra = sum(sess.extra_class_hits)
        print(f"cand {c}{tag}: {out.name} v6-space-class hits={n_extra}", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
