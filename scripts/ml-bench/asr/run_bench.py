#!/usr/bin/env python3
"""T1/S1,S3: run the desktop Spanish ASR bench (no app changes).

Models (all with --threads, default 4, for ORT/sherpa):
  moonshine-int8   Moonshine streaming tiny-es, five-graph ONNX (Masterx export,
                   official export.py recipe), onnxruntime CPU, greedy.
  whisper-tiny/base/small
                   sherpa-onnx OfflineRecognizer from_whisper, int8
                   encoder+decoder, language='es', task='transcribe', greedy.
                   NOTE: sherpa truncates waves to the first 30 s
                   (offline-recognizer-whisper-impl.h), so long-form clips are
                   pre-segmented at oracle pauses (see below); the truncation
                   warning is a phone-integration finding, not a model score.

Sets (under <root>/data/, written by fetch_data.py):
  test      full FLEURS es_419 test (908 utts)
  longform  6 x ~5 min concatenations; reference = joined raw transcripts.
            Moonshine: oracle-pause segments <=80 s (4096 positions = 82 s).
            Whisper: oracle-pause segments <=30 s (sherpa 30 s limit).
            Both mirror deployment endpointer/window segmentation.
  silence   3 x 10 s probes (digital silence, white noise, pink-ish noise);
            metric = non-empty output count (hallucination check).

Writes <root>/results/{model}.{set}.jsonl rows
  {id, ref, hyp, audio_s, wall_s, extra} (+ segment detail for longform)
and <root>/results/summary.json (timings, RTF, peak RSS per model x set).

Usage: python3 -I run_bench.py [--root /tmp/entropia-ml/asr] [--threads 4]
         [--models moonshine-int8,whisper-tiny] [--sets test] [--limit 20]
"""
from __future__ import annotations

import argparse
import json
import sys
import time
from pathlib import Path

import numpy as np
import psutil
import soundfile as sf

sys.path.insert(0, str(Path(__file__).resolve().parent))
from moonshine_onnx import MoonshineStreamingONNX  # noqa: E402

import sherpa_onnx  # noqa: E402

SR = 16000
MOONSHINE_SECS = 80.0
WHISPER_SECS = 30.0

MODELS = ["moonshine-int8", "whisper-tiny", "whisper-base", "whisper-small"]
SETS = ["test", "longform", "silence"]


def pack_segments(bounds: list[dict], limit_s: float) -> list[list[dict]]:
    """Group oracle-pause utterance spans into segments under limit_s."""
    utts = [b for b in bounds if "utt_id" in b]
    segs, cur, cur_dur = [], [], 0.0
    for u in utts:
        d = u["end_s"] - u["start_s"]
        add = d if not cur else d + 0.65  # avg pause; exact bounds unused here
        if cur and cur_dur + add > limit_s:
            segs.append(cur)
            cur, cur_dur = [], 0.0
        cur.append(u)
        cur_dur += add if cur_dur else d
    if cur:
        segs.append(cur)
    return segs


class Runner:
    def __init__(self, name: str, threads: int, mdir: Path) -> None:
        self.name = name
        self.proc = psutil.Process()
        t0 = time.time()
        if name == "moonshine-int8":
            self.ms = MoonshineStreamingONNX(
                mdir / "moonshine-streaming-tiny-es", quant="int8",
                threads=threads)
            self.kind = "moonshine"
        elif name.startswith("whisper-"):
            size = name.split("-", 1)[1]
            wd = mdir / f"whisper-{size}"
            self.rec = sherpa_onnx.OfflineRecognizer.from_whisper(
                encoder=str(wd / f"{size}-encoder.int8.onnx"),
                decoder=str(wd / f"{size}-decoder.int8.onnx"),
                tokens=str(wd / f"{size}-tokens.txt"),
                language="es", task="transcribe", num_threads=threads)
            self.kind = "whisper"
        else:
            raise ValueError(name)
        self.load_s = time.time() - t0
        self.rss_after_load_mb = self.proc.memory_info().rss / 1e6

    def decode_short(self, y: np.ndarray) -> tuple[str, dict]:
        if self.kind == "moonshine":
            return self.ms.transcribe(y)
        s = self.rec.create_stream()
        s.accept_waveform(SR, y)
        self.rec.decode_stream(s)
        return s.result.text, {}


def read_mono(p: str) -> np.ndarray:
    y, sr = sf.read(p, dtype="float32", always_2d=False)
    assert sr == SR, (p, sr)
    return np.ascontiguousarray(y, dtype=np.float32)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default="/tmp/entropia-ml/asr")
    ap.add_argument("--threads", type=int, default=4)
    ap.add_argument("--models", default=",".join(MODELS))
    ap.add_argument("--sets", default=",".join(SETS))
    ap.add_argument("--limit", type=int, default=0,
                    help="pilot: only first N test utterances (0 = all)")
    ap.add_argument("--offset", type=int, default=0,
                    help="start at manifest row OFFSET (for chunked runs)")
    ap.add_argument("--count", type=int, default=0,
                    help="decode COUNT rows from OFFSET (0 = to the end)")
    args = ap.parse_args()
    root = Path(args.root)
    mdir = root / "models"
    rdir = root / "results"
    rdir.mkdir(parents=True, exist_ok=True)

    man = [json.loads(l) for l in
           open(root / "data/fleurs_es419_test/manifest.jsonl")]
    if args.limit:
        man = man[:args.limit]
    man = man[args.offset:]
    if args.count:
        man = man[:args.count]
    lf_bounds = json.loads(
        (root / "data/longform/boundaries.json").read_text())
    sil = sorted((root / "data/silence").glob("*.wav"))

    summary: dict = {"threads": args.threads,
                     "sherpa_onnx": sherpa_onnx.__version__}
    import onnxruntime as ort
    summary["onnxruntime"] = ort.__version__

    for name in args.models.split(","):
        r = Runner(name, args.threads, mdir)
        base_rss = r.proc.memory_info().rss / 1e6
        peak = base_rss
        summary[name] = {"load_s": round(r.load_s, 2),
                         "rss_after_load_mb": round(r.rss_after_load_mb, 1)}
        for set_ in args.sets.split(","):
            out = rdir / f"{name}.{set_}.jsonl"
            rows, audio_tot, wall_tot = [], 0.0, 0.0
            peak = max(peak, r.proc.memory_info().rss / 1e6)
            set_peak = r.proc.memory_info().rss / 1e6
            if set_ == "test":
                done = set()
                if out.exists():
                    for l in open(out, encoding="utf-8"):
                        try:
                            done.add(json.loads(l)["id"])
                        except Exception:
                            pass
                mode = "a" if done else "w"
                if done:
                    print(f"{name} test resume: {len(done)} rows present",
                          flush=True)
                fout = open(out, mode, encoding="utf-8")
                for i, m in enumerate(man):
                    if m["id"] in done:
                        continue
                    y = read_mono(m["wav"])
                    t0 = time.time()
                    hyp, extra = r.decode_short(y)
                    dt = time.time() - t0
                    row = {"id": m["id"], "ref": m["ref_raw"],
                           "hyp": hyp, "audio_s": round(m["dur_s"], 3),
                           "wall_s": round(dt, 3), "extra": extra}
                    rows.append(row)
                    fout.write(json.dumps(row, ensure_ascii=False) + "\n")
                    audio_tot += m["dur_s"]
                    wall_tot += dt
                    if i % 10 == 0:
                        rss = r.proc.memory_info().rss / 1e6
                        peak = max(peak, rss)
                        set_peak = max(set_peak, rss)
                    if i % 100 == 0:
                        print(f"{name} test {i}/{len(man)}", flush=True)
            elif set_ == "longform":
                for clip in sorted(lf_bounds):
                    y = read_mono(str(root / "data/longform" / clip))
                    ref = (root / "data/longform"
                           / clip.replace(".wav", ".txt")).read_text()
                    bounds = lf_bounds[clip]["bounds"]
                    utts = [b for b in bounds if "utt_id" in b]
                    if r.kind == "moonshine":
                        # Deployment-realistic streaming: endpoint at every
                        # pause (utterance slices, frontend reset per slice).
                        segs = [[u] for u in utts]
                    else:
                        # sherpa Whisper truncates waves to the first 30 s,
                        # so pre-segment at oracle pauses (<=30 s).
                        segs = pack_segments(bounds, WHISPER_SECS)
                    # map bounds offsets (s) to samples for exact slicing
                    hyps, seginfo = [], []
                    t0 = time.time()
                    for su in segs:
                        a = int(su[0]["start_s"] * SR)
                        b = int(su[-1]["end_s"] * SR)
                        hyp, extra = r.decode_short(y[a:b])
                        hyps.append(hyp)
                        seginfo.append({"n_utts": len(su),
                                        "dur_s": round((b - a) / SR, 2),
                                        "extra": extra})
                    dt = time.time() - t0
                    xstress = {}
                    if r.kind == "moonshine":
                        # Stress probe: <=80 s packs (position-limit regime).
                        # Pilot showed early-EOS collapse here; quantified in
                        # score.py from xstress, primary stays endpointed.
                        s80 = pack_segments(bounds, MOONSHINE_SECS)
                        t1 = time.time()
                        h80 = []
                        for su in s80:
                            a = int(su[0]["start_s"] * SR)
                            b = int(su[-1]["end_s"] * SR)
                            hyp80, _ = r.decode_short(y[a:b])
                            h80.append(hyp80)
                        xstress = {"stress80_hyp": " ".join(
                            h for h in h80 if h.strip()),
                            "stress80_n_segments": len(s80),
                            "stress80_wall_s": round(time.time() - t1, 1)}
                    dur = len(y) / SR
                    rows.append({"id": clip, "ref": ref,
                                 "hyp": " ".join(hyph for hyph in hyps
                                                 if hyph.strip()),
                                 "audio_s": round(dur, 3),
                                 "wall_s": round(dt, 3),
                                 "extra": {"n_segments": len(segs),
                                           "segments": seginfo,
                                           **xstress}})
                    audio_tot += dur
                    wall_tot += dt
                    rss = r.proc.memory_info().rss / 1e6
                    peak = max(peak, rss)
                    set_peak = max(set_peak, rss)
                    print(f"{name} {clip}: {len(segs)} segs", flush=True)
            elif set_ == "silence":
                for p in sil:
                    y = read_mono(str(p))
                    t0 = time.time()
                    hyp, extra = r.decode_short(y)
                    dt = time.time() - t0
                    rows.append({"id": p.stem, "ref": "",
                                 "hyp": hyp, "audio_s": round(len(y) / SR, 3),
                                 "wall_s": round(dt, 3), "extra": extra})
                    audio_tot += len(y) / SR
                    wall_tot += dt
            if set_ == "test":
                fout.close()
            else:
                with open(out, "w", encoding="utf-8") as f:
                    for row in rows:
                        f.write(json.dumps(row, ensure_ascii=False) + "\n")
            if set_ == "test":
                # resume-safe totals over the whole file, not just new rows
                tall = [json.loads(l) for l in
                        open(out, encoding="utf-8")]
                audio_tot = sum(r["audio_s"] for r in tall)
                wall_tot = sum(r["wall_s"] for r in tall)
                rows = tall
            summary[name][set_] = {
                "n": len(rows), "audio_s": round(audio_tot, 1),
                "wall_s": round(wall_tot, 1),
                "rtf": round(wall_tot / max(1e-9, audio_tot), 4),
                "peak_rss_mb": round(set_peak, 1)}
            print(f"{name}/{set_}: n={len(rows)} "
                  f"rtf={wall_tot / max(1e-9, audio_tot):.4f}", flush=True)
        peak = max(peak, r.proc.memory_info().rss / 1e6)
        summary[name]["peak_rss_mb"] = round(peak, 1)
        del r

    with open(rdir / "summary.json", "w", encoding="utf-8") as f:
        json.dump(summary, f, indent=1)
    print(json.dumps(summary, indent=1))


if __name__ == "__main__":
    main()
