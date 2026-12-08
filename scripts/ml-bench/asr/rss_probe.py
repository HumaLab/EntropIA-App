#!/usr/bin/env python3
"""T1/S3: isolated peak-RSS probe per model on a fixed 60 s clip.

Loads ONE model in a fresh process, decodes the first 60 s of longform
clip_00 (4-5 utterances + pauses, realistic continuous audio) and prints
ru_maxrss. Run under /usr/bin/time -v for the external peak:
  /usr/bin/time -v python -I rss_probe.py <model> [--threads 4]
Whisper gets the 60 s clip as 2x30 s halves (the app chunking its 30 s
limit requires); Moonshine gets the whole 60 s (windowed streaming encoder).
"""
from __future__ import annotations

import argparse
import resource
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from run_bench import Runner, read_mono  # noqa: E402

SR = 16000


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("model")
    ap.add_argument("--threads", type=int, default=4)
    ap.add_argument("--root", default="/tmp/entropia-ml/asr")
    args = ap.parse_args()
    root = Path(args.root)
    y = read_mono(str(root / "data/longform/clip_00.wav"))[:60 * SR]
    r = Runner(args.model, args.threads, root / "models")
    t0 = time.time()
    if r.kind == "whisper":
        h1, _ = r.decode_short(y[:30 * SR])
        h2, _ = r.decode_short(y[30 * SR:])
        hyp = h1 + " " + h2
    else:
        hyp, _ = r.decode_short(y)
    dt = time.time() - t0
    peak = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024
    print(f"model={args.model} audio_s=60 wall_s={dt:.1f} "
          f"rtf={dt / 60:.4f} self_maxrss_MB={peak:.1f}")
    print("hyp:", hyp[:160])


if __name__ == "__main__":
    main()
