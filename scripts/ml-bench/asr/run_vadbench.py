#!/usr/bin/env python3
"""T1: long-form + silence through the SHARED Silero VAD front-end.

VAD-segments each clip once (results/vad_segments/<clip>.json); every model
decodes the same segments. Reported next to the "raw" oracle-segmented rows:
  {model}.longform-vad.jsonl  (ref = full clip reference)
  {model}.silence-vad.jsonl   (0 VAD segments -> empty hyp, no decode)
Silence expectation: VAD finds no speech -> empty output for every model.

Usage: python3 -I run_vadbench.py [--models ...] [--clips 0,1,2,3,4,5]
         [--root /tmp/entropia-ml/asr] [--threads 4]
Chunks: --clips selects clip indices (for the ~10 min/command budget).
"""
from __future__ import annotations

import argparse
import json
import sys
import time
from pathlib import Path

import numpy as np
import soundfile as sf

sys.path.insert(0, str(Path(__file__).resolve().parent))
from run_bench import Runner, read_mono  # noqa: E402
from vad_segment import make_vad, segments  # noqa: E402

SR = 16000


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default="/tmp/entropia-ml/asr")
    ap.add_argument("--threads", type=int, default=4)
    ap.add_argument("--models", default="moonshine-int8,whisper-tiny,"
                    "whisper-base,whisper-small")
    ap.add_argument("--clips", default="0,1,2,3,4,5")
    args = ap.parse_args()
    root = Path(args.root)
    rdir = root / "results"
    segdir = rdir / "vad_segments"
    segdir.mkdir(exist_ok=True)
    want = {int(c) for c in args.clips.split(",") if c != ""}

    clips = sorted((root / "data/longform").glob("clip_*.wav"))
    clips = [c for i, c in enumerate(clips) if i in want]
    sil = sorted((root / "data/silence").glob("*.wav"))

    vad = make_vad()
    seg_cache: dict[str, list] = {}
    for wav in clips + sil:
        p = segdir / (wav.stem + ".json")
        if p.exists():
            segs = json.loads(p.read_text())
        else:
            segs = segments(vad, read_mono(str(wav)))
            p.write_text(json.dumps(segs))
            print(f"VAD {wav.name}: {len(segs)} segs", flush=True)
        seg_cache[wav.stem] = segs

    for name in args.models.split(","):
        r = Runner(name, args.threads, root / "models")
        # longform-vad (resume per clip)
        out = rdir / f"{name}.longform-vad.jsonl"
        have = set()
        if out.exists():
            for l in open(out, encoding="utf-8"):
                try:
                    have.add(json.loads(l)["id"])
                except Exception:
                    pass
        fout = open(out, "a" if have else "w", encoding="utf-8")
        for wav in clips:
            if wav.stem in have:
                continue
            y = read_mono(str(wav))
            ref = (wav.parent / (wav.stem + ".txt")).read_text()
            segs = seg_cache[wav.stem]
            hyps, t0 = [], time.time()
            for a, b in segs:
                hyp, _ = r.decode_short(
                    y[int(a * SR):int(b * SR)])
                if hyp.strip():
                    hyps.append(hyp)
            dt = time.time() - t0
            row = {"id": wav.stem + "-vad", "ref": ref,
                   "hyp": " ".join(hyps), "audio_s": round(len(y) / SR, 3),
                   "wall_s": round(dt, 3),
                   "extra": {"n_vad_segments": len(segs)}}
            fout.write(json.dumps(row, ensure_ascii=False) + "\n")
            fout.flush()
            print(f"{name} {wav.stem}-vad: {len(segs)} segs "
                  f"wall={dt:.0f}s", flush=True)
        fout.close()
        # silence-vad
        rows = []
        for wav in sil:
            segs = seg_cache[wav.stem]
            hyps, t0 = [], time.time()
            for a, b in segs:
                y = read_mono(str(wav))
                hyp, _ = r.decode_short(y[int(a * SR):int(b * SR)])
                if hyp.strip():
                    hyps.append(hyp)
            dt = time.time() - t0
            rows.append({"id": wav.stem + "-vad", "ref": "",
                         "hyp": " ".join(hyps),
                         "audio_s": 10.0, "wall_s": round(dt, 3),
                         "extra": {"n_vad_segments": len(segs)}})
        with open(rdir / f"{name}.silence-vad.jsonl", "w",
                  encoding="utf-8") as f:
            for row in rows:
                f.write(json.dumps(row, ensure_ascii=False) + "\n")
        print(f"{name} silence-vad: "
              f"{[(r['id'], len(r['hyp'])) for r in rows]}", flush=True)
        del r


if __name__ == "__main__":
    main()
