#!/usr/bin/env python3
"""T56 measurement: pre-downscale pages before the T38 det+rec pipeline.

Runs candidates A (v6 tiny det + small rec) and B (tiny + tiny) over the
20-page T38 sample (10 XFUND forms + 10 GERMANA incl. the ruled blank) with
the page pre-downscaled through the PRODUCTION decode path (T57: power-of-two
`inSampleSize` decimation like `CapturePlugin.decodeDownscaled`, then the
exact density scale to TARGET on the long side — see `scale_production_bgr`;
sizes match `OcrEngine.productionDecodedSize` exactly), plus one synthetic
large page (first forms page upscaled 2x, long side 7016 > 2x cap) so the
integer-decimation branch is exercised. Detection stays at the T38 1536
letterbox; `--no-ori` (T38 found the textline-ori hurts); drop reported at
0.0 (T38 baseline) and at the production 0.54
(OcrEngine.REC_MIN_CONFIDENCE).

Writes nothing by default (stdout table); with --json writes the per-page
 kept/conf lines for rescoring.

Unreadable pages are SKIPPED with a stderr message and the run exits 1 at
the end (R3-BENCH-NULL-IMREAD: never crash on a failed imread).

Usage: python3 -I scripts/ml-bench/ocr/measure_downscale.py [--targets 3072,2560,2048,1600] [--cands A,B] [--threads 2] [--json out.json]
"""
from __future__ import annotations

import json
import math
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ocr_pipeline import Quad, ctc_decode, db_postprocess, det_preprocess, quad_crop, rec_preprocess  # noqa: E402
from run_ocr import CANDS, load_sess  # noqa: E402
from score_ocr import micro_cer_wer, norm_keep, safe_cer  # noqa: E402

OCR = Path("/tmp/entropia-ml/ocr")


def production_sample_size(longest: int, target: int) -> int:
    """T57: `CapturePlugin.decodeDownscaled` inSampleSize twin (largest power
    of two with `longest // (s * 2) >= target`)."""
    if longest <= 0 or target <= 0:
        return 1
    s = 1
    while longest // (s * 2) >= target:
        s *= 2
    return s


def production_decoded_size(w: int, h: int, target: int) -> tuple[int, int]:
    """T57: `OcrEngine.productionDecodedSize` twin — ceil sampled dims, exact
    density scale to `target` on the long side (nearest px, half up like
    Java Math.round; Python round() would banker's-round instead)."""
    if w <= 0 or h <= 0 or target <= 0:
        return (w, h)
    longest = max(w, h)
    if longest <= target:
        return (w, h)
    s = production_sample_size(longest, target)
    sw, sh = (w + s - 1) // s, (h + s - 1) // s
    if max(sw, sh) <= target:
        return (sw, sh)
    scale = target / max(sw, sh)
    return (max(1, int(math.floor(sw * scale + 0.5))),
            max(1, int(math.floor(sh * scale + 0.5))))


def scale_production_bgr(bgr, target):
    """T57: JVM `OcrEngine.emulateProductionDownscale` twin — the production
    capped-decode path, not a single-step resampler.

    Step 1 (only past 2x the cap): integer `inSampleSize` decimation via
    INTER_AREA (area averaging ≈ the box-average step). Step 2: exact
    density scale to `target` on the long side via INTER_LINEAR
    (approximates Android's density scaler; BitmapFactory/Skia's exact
    filters are implementation-defined with no desktop equivalent, so
    pixels approximate production while SIZES match it exactly). Pages
    at/below TARGET keep every pixel.
    """
    import cv2
    if target is None:
        return bgr
    h, w = bgr.shape[:2]
    L = max(h, w)
    if L <= target:
        return bgr
    img = bgr
    s = production_sample_size(L, target)
    if s > 1:
        sw, sh = (w + s - 1) // s, (h + s - 1) // s
        img = cv2.resize(img, (sw, sh), interpolation=cv2.INTER_AREA)
    dw, dh = production_decoded_size(w, h, target)
    fh, fw = img.shape[:2]
    if (fw, fh) == (dw, dh):
        return img
    return cv2.resize(img, (dw, dh), interpolation=cv2.INTER_LINEAR)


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


def joined(lines, drop=0.0):
    return "\n".join(tx for tx, cf in lines if cf >= drop)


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

    # T57: synthetic large page — first non-blank forms page upscaled 2x
    # (INTER_LINEAR, like the JVM bilinear upscale), long side 7016, so the
    # inSampleSize=2 decimation branch runs. Same GT text; compared full vs
    # capped on its own line, excluded from the micro aggregates.
    large = None
    large_failed = False
    base_forms = next((e for e in pages
                       if e["subset"] == "forms" and norm_keep(e["text"]) != ""), None)
    if base_forms is not None:
        src = cv2.imread(str(OCR / "pages" / base_forms["image"]))
        if src is None:
            print(f"SKIP unreadable large-page source {base_forms['id']}",
                  file=sys.stderr, flush=True)
            large_failed = True
        else:
            h0, w0 = src.shape[:2]
            big = cv2.resize(src, (w0 * 2, h0 * 2), interpolation=cv2.INTER_LINEAR)
            large = {"id": base_forms["id"] + "_x2", "text": base_forms["text"],
                     "bgr": big, "orig": (w0 * 2, h0 * 2)}

    failures: list[str] = []
    dump: dict = {}
    for c in cands:
        det_id, rec_id = CANDS[c]
        sess = load_sess(det_id, rec_id, threads)
        full_lines: list = []
        if large is not None:
            full_lines, _, _, _ = run_one(sess, large["bgr"])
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
                if bgr is None:
                    # R3-BENCH-NULL-IMREAD: skip with a message, fail at end.
                    print(f"SKIP unreadable page {e['id']} ({e['image']})",
                          file=sys.stderr, flush=True)
                    if e["id"] not in failures:
                        failures.append(e["id"])
                    continue
                sbgr = scale_production_bgr(bgr, tgt)
                lines, nb, _, _ = run_one(sess, sbgr)
                if json_out:
                    dump.setdefault(c, {}).setdefault(tag, {})[e["id"]] = {
                        "subset": e["subset"], "lines": lines, "n_boxes": nb}
                sub = e["subset"]
                if norm_keep(e["text"]) == "":
                    blank0 += len(joined(lines))
                    blank54 += len(joined(lines, 0.54))
                    continue
                hyps0[sub].append(joined(lines))
                hyps54[sub].append(joined(lines, 0.54))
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
            if large is not None:
                sc = scale_production_bgr(large["bgr"], tgt)
                dh, dw = sc.shape[:2]
                cap_lines, cap_nb, _, _ = run_one(sess, sc)
                ref = norm_keep(large["text"])
                # Full-vs-capped gap on the large page, both drop levels.
                gaps = {}
                for drop in (0.0, 0.54):
                    cer_cap = safe_cer(ref, norm_keep(joined(cap_lines, drop)))
                    cer_full = safe_cer(ref, norm_keep(joined(full_lines, drop))) \
                        if tgt is not None else cer_cap
                    gaps[drop] = (cer_full, cer_cap, cer_cap - cer_full)
                ow, oh = large["orig"]
                print(f"cand {c} target {tag} large {large['id']} orig={ow}x{oh} "
                      f"decode={dw}x{dh} "
                      f"drop0 full={gaps[0.0][0]:.4f} cap={gaps[0.0][1]:.4f} "
                      f"gap={gaps[0.0][2]:+.4f} "
                      f"| drop0.54 full={gaps[0.54][0]:.4f} cap={gaps[0.54][1]:.4f} "
                      f"gap={gaps[0.54][2]:+.4f}", flush=True)
                if json_out:
                    dump.setdefault(c, {}).setdefault(tag, {})[large["id"]] = {
                        "subset": "forms-x2", "lines": cap_lines,
                        "n_boxes": cap_nb}
    if large is None and large_failed:
        print("SKIP large page: source unreadable", file=sys.stderr, flush=True)
        failures.append("<large-page-source>")
    if json_out:
        Path(json_out).write_text(json.dumps(dump, ensure_ascii=False))
    if failures:
        print(f"FAILED pages: {', '.join(failures)}", file=sys.stderr, flush=True)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
