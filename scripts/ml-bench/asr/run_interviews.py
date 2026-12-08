#!/usr/bin/env python3
"""T1: ASR over the diarization bench's per-turn interview audio.

Decodes each reference turn slice [start,end] of mix.wav and scores WER
against the turn text (>=4 interviews). Turn boundaries are the reference;
this isolates ASR quality on conversational interview speech.
Writes results/interviews.{model}.jsonl rows
  {interview, turn, speaker, ref, hyp, audio_s, wall_s}.

Usage: python3 -I run_interviews.py [--models ...] [--ivs iv00,iv01,iv02,iv03]
         [--root /tmp/entropia-ml/asr] [--threads 4]
"""
from __future__ import annotations

import argparse
import json
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from run_bench import Runner, read_mono  # noqa: E402

SR = 16000


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default="/tmp/entropia-ml/asr")
    ap.add_argument("--threads", type=int, default=4)
    ap.add_argument("--models", default="moonshine-int8,whisper-tiny,"
                    "whisper-base,whisper-small")
    ap.add_argument("--ivs", default="iv00,iv01,iv02,iv03")
    args = ap.parse_args()
    root = Path(args.root)
    rdir = root / "results"

    jobs: list[dict] = []
    for iv in args.ivs.split(","):
        d = root / "interviews" / iv
        turns = json.loads((d / "turns.json").read_text(encoding="utf-8"))
        y = read_mono(str(d / "mix.wav"))
        for i, t in enumerate(turns):
            a, b = int(t["start"] * SR), int(t["end"] * SR)
            jobs.append({"iv": iv, "turn": i, "speaker": t["speaker"],
                         "ref": t["text"], "y": y[a:b]})

    for name in args.models.split(","):
        r = Runner(name, args.threads, root / "models")
        out = rdir / f"interviews.{name}.jsonl"
        have = set()
        if out.exists():
            for l in open(out, encoding="utf-8"):
                try:
                    o = json.loads(l)
                    have.add((o["interview"], o["turn"]))
                except Exception:
                    pass
        fout = open(out, "a" if have else "w", encoding="utf-8")
        aw = wt = 0.0
        n = 0
        for j in jobs:
            if (j["iv"], j["turn"]) in have:
                continue
            t0 = time.time()
            hyp, _ = r.decode_short(j["y"])
            dt = time.time() - t0
            dur = len(j["y"]) / SR
            fout.write(json.dumps({
                "interview": j["iv"], "turn": j["turn"],
                "speaker": j["speaker"], "ref": j["ref"], "hyp": hyp,
                "audio_s": round(dur, 3), "wall_s": round(dt, 3)},
                ensure_ascii=False) + "\n")
            aw += dur
            wt += dt
            n += 1
            if n % 20 == 0:
                fout.flush()
                print(f"{name} {n} turns", flush=True)
        fout.close()
        print(f"{name} interviews: {n} new turns, rtf="
              f"{wt / max(1e-9, aw):.4f}", flush=True)
        del r


if __name__ == "__main__":
    main()
