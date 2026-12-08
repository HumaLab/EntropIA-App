#!/usr/bin/env python3
"""T1: Silero VAD segmentation via sherpa-onnx (app-like front-end).

Same VAD front-end for every model so long-form/silence comparisons are fair.
Usage: python3 -I vad_segment.py <in.wav> [--out seg.json]
Prints/42writes [(start_s, end_s)] merged speech regions (pad 0.15 s,
merge gaps < 0.25 s, drop < 0.2 s).
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import numpy as np
import soundfile as sf

import sherpa_onnx

SR = 16000
VAD_MODEL = "/tmp/entropia-ml/models/silero-vad-v5/silero_vad.onnx"


def make_vad(model: str = VAD_MODEL) -> sherpa_onnx.VoiceActivityDetector:
    cfg = sherpa_onnx.VadModelConfig()
    cfg.silero_vad.model = model
    cfg.silero_vad.threshold = 0.5
    cfg.silero_vad.min_silence_duration = 0.3
    cfg.silero_vad.min_speech_duration = 0.2
    cfg.silero_vad.max_speech_duration = 25.0
    cfg.silero_vad.window_size = 512
    cfg.sample_rate = SR
    return sherpa_onnx.VoiceActivityDetector(cfg,
                                             buffer_size_in_seconds=400)


def segments(vad: sherpa_onnx.VoiceActivityDetector,
             y: np.ndarray) -> list[tuple[float, float]]:
    # Canonical sherpa pattern: feed window-by-window, drain queue each step
    # (whole-file accept_waveform empirically drops all but the tail).
    vad.reset()
    win = vad.config.silero_vad.window_size or 512
    out: list[tuple[float, float]] = []

    def drain() -> None:
        while not vad.empty():
            s = vad.front
            out.append((s.start / SR, (s.start + len(s.samples)) / SR))
            vad.pop()

    for off in range(0, len(y), win):
        vad.accept_waveform(y[off:off + win])
        drain()
    vad.flush()
    drain()
    # pad, merge small gaps, drop crumbs
    padded = [(max(0.0, a - 0.15), b + 0.15) for a, b in out]
    merged: list[list[float]] = []
    for a, b in padded:
        if merged and a - merged[-1][1] < 0.25:
            merged[-1][1] = max(merged[-1][1], b)
        else:
            merged.append([a, b])
    return [(a, b) for a, b in merged if b - a >= 0.2]


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("wav")
    ap.add_argument("--out", default="")
    ap.add_argument("--model", default=VAD_MODEL)
    args = ap.parse_args()
    y, sr = sf.read(args.wav, dtype="float32", always_2d=False)
    assert sr == SR, sr
    segs = segments(make_vad(args.model), np.ascontiguousarray(y))
    print(f"{args.wav}: {len(segs)} segments, "
          f"{sum(b - a for a, b in segs):.1f}s speech")
    for a, b in segs:
        print(f"  {a:.2f} - {b:.2f}")
    if args.out:
        Path(args.out).write_text(json.dumps(segs))


if __name__ == "__main__":
    main()
