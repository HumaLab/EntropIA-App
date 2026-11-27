#!/usr/bin/env python3
"""Compose an ORIGINAL royalty-free ambient track for the EntropIA reel.

No downloads, no third-party audio: everything is synthesized with numpy,
so there is zero licensing risk.

Mood: calm, warm, academic/archival. Slow D major progression (D - Bm - G - A)
at ~70 BPM with a soft sine/triangle pad (gentle attack/release), a sparse
soft piano-like plucked melody (decaying harmonics, Karplus-Strong character),
and light space from a generated reverb tail plus a soft ping-pong delay.

Output: 20 s, 48 kHz stereo 16-bit WAV, 2 s fade-in, 3 s fade-out,
peak-normalized to -1 dBFS (no clipping). Deterministic via --seed.
Usage: compose_music.py [out.wav] [--dur 20] [--sr 48000] [--seed 7]
"""
import argparse
import sys
import wave

import numpy as np


def midi_to_freq(m: float) -> float:
    return 440.0 * (2.0 ** ((m - 69.0) / 12.0))


def adsr_envelope(n: int, sr: int, attack: float, release: float) -> np.ndarray:
    """Gentle raised-cosine attack/release envelope (sustain at 1.0)."""
    env = np.ones(n)
    na = min(n, int(attack * sr))
    nr = min(n, int(release * sr))
    if na > 1:
        t = np.arange(na) / na
        env[:na] = 0.5 - 0.5 * np.cos(np.pi * t)
    if nr > 1:
        t = np.arange(nr) / nr
        env[n - nr:] *= 0.5 + 0.5 * np.cos(np.pi * t)
    return env


def pad_chord(freqs: list, start: float, length: float, sr: int,
              total: int, level: float) -> np.ndarray:
    """Warm pad: sine + soft harmonics with slow attack/release."""
    n = int(length * sr)
    t = np.arange(n) / sr
    tone = np.zeros(n)
    for f in freqs:
        tone += np.sin(2 * np.pi * f * t)
        tone += 0.12 * np.sin(2 * np.pi * 2 * f * t)   # octave warmth
        tone += 0.05 * np.sin(2 * np.pi * 3 * f * t)   # soft body
    tone /= max(1, len(freqs))
    tone *= 1.0 + 0.08 * np.sin(2 * np.pi * 0.1 * t)  # slow breathing LFO
    env = adsr_envelope(n, sr, attack=1.5, release=2.0)
    out = np.zeros(total)
    s0 = int(start * sr)
    s1 = min(total, s0 + n)
    if s1 > s0:
        out[s0:s1] = level * env[: s1 - s0] * tone[: s1 - s0]
    return out


def plucked_note(freq: float, length: float, sr: int,
                 seed: int = 0) -> np.ndarray:
    """Soft piano-like pluck: decaying harmonics (Karplus-Strong character).

    Fully vectorized: harmonic stack with per-partial decay plus a short
    soft pick transient and a click-free attack.
    """
    n = int(length * sr)
    t = np.arange(n) / sr
    rng = np.random.default_rng(seed)
    phases = rng.uniform(0, 2 * np.pi, 8)
    out = np.zeros(n)
    for k in range(1, 9):
        amp = 1.0 / (k ** 1.6)
        dec = 1.6 + 0.9 * k
        out += amp * np.sin(2 * np.pi * k * freq * t + phases[k - 1]) * np.exp(-t * dec)
    out /= 1.6
    npick = min(n, int(0.008 * sr))
    out[:npick] += 0.15 * rng.standard_normal(npick) * np.exp(-np.arange(npick) / (sr * 0.002))
    na = min(n, int(0.005 * sr))
    if na > 1:
        out[:na] *= np.linspace(0, 1, na)
    return out


def fft_convolve(x: np.ndarray, h: np.ndarray) -> np.ndarray:
    n = len(x) + len(h) - 1
    nfft = 1 << (n - 1).bit_length()
    return np.fft.irfft(np.fft.rfft(x, nfft) * np.fft.rfft(h, nfft))[:n]


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("out", nargs="?",
                    default="/home/agustin/entropia-redes-export/entropia-musica-20s.wav")
    ap.add_argument("--dur", type=float, default=20.0)
    ap.add_argument("--sr", type=int, default=48000)
    ap.add_argument("--seed", type=int, default=7)
    args = ap.parse_args()
    sr, dur = args.sr, args.dur
    rng = np.random.default_rng(args.seed)
    total = int(dur * sr)
    t = np.arange(total) / sr

    # D - Bm - G - A, one chord per 5 s with 1 s crossfade overlap.
    chords_midi = [
        [50, 54, 57, 62],  # D: D3 F#3 A3 D4
        [47, 50, 54, 59],  # Bm: B2 D3 F#3 B3
        [43, 47, 50, 55],  # G: G2 B2 D3 G3
        [45, 49, 52, 57],  # A: A2 C#3 E3 A3
    ]
    chord_len = dur / 4 + 1.0  # 6 s window -> 1 s overlap each side
    pad_l = np.zeros(total)
    pad_r = np.zeros(total)
    for i, ch in enumerate(chords_midi):
        start = max(0.0, i * (dur / 4) - 0.5)
        freqs = [midi_to_freq(m) for m in ch]
        mono = pad_chord(freqs, start, chord_len, sr, total, level=0.30)
        lfo_l = 1.0 + 0.04 * np.sin(2 * np.pi * 0.07 * t + i)
        lfo_r = 1.0 + 0.04 * np.sin(2 * np.pi * 0.07 * t + i + 1.3)
        pad_l += mono * lfo_l
        pad_r += mono * lfo_r

    # Sparse melody in D major pentatonic (midi, start_s).
    melody = [
        (74, 2.5),   # D5
        (78, 5.5),   # F#5
        (81, 8.0),   # A5
        (79, 10.5),  # G5 passing
        (83, 12.5),  # B5
        (81, 15.0),  # A5
        (78, 17.0),  # F#5
        (74, 18.6),  # D5 closing (short)
    ]
    pluck = np.zeros(total)
    for j, (midi, ts) in enumerate(melody):
        f = midi_to_freq(midi)
        note_len = 2.6 if ts < 18.0 else 1.4
        ks = plucked_note(f, note_len, sr, seed=args.seed * 100 + j)
        ks *= 0.35 * np.exp(-max(0.0, ts - 10.0) * 0.02)  # later notes softer
        s0 = int(ts * sr)
        s1 = min(total, s0 + len(ks))
        if s1 > s0:
            pluck[s0:s1] += ks[: s1 - s0]

    # Light generated reverb: exponentially decaying noise IR (1.4 s).
    ir_len = int(1.4 * sr)
    ir = rng.standard_normal(ir_len) * np.exp(-np.arange(ir_len) / (sr * 0.35))
    ir /= np.sqrt(np.sum(ir ** 2)) + 1e-12
    wet_l = fft_convolve(pad_l + pluck, ir)[:total] * 0.16
    wet_r = fft_convolve(pad_r + pluck, ir[::-1])[:total] * 0.16

    # Soft ping-pong delay at half a 70 BPM beat (~0.4286 s), feedforward.
    dly = int(sr * 60.0 / 70.0 / 2.0)
    echo_l = np.zeros(total)
    echo_r = np.zeros(total)
    echo_l[dly:] += 0.22 * pluck[:-dly]
    echo_r[dly:] += 0.22 * pluck[:-dly]
    if 2 * dly < total:
        echo_r[2 * dly:] += 0.10 * pluck[:-2 * dly]
        echo_l[2 * dly:] += 0.07 * pluck[:-2 * dly]

    left = pad_l * 0.8 + pluck * 0.55 + wet_l + echo_l * 0.5
    right = pad_r * 0.8 + pluck * 0.55 + wet_r + echo_r * 0.5

    # 2 s fade-in, 3 s fade-out (raised cosine).
    n_in = int(2.0 * sr)
    n_out = int(3.0 * sr)
    fi = 0.5 - 0.5 * np.cos(np.pi * np.arange(n_in) / n_in)
    fo = 0.5 + 0.5 * np.cos(np.pi * np.arange(n_out) / n_out)
    left[:n_in] *= fi
    right[:n_in] *= fi
    left[-n_out:] *= fo
    right[-n_out:] *= fo

    # Peak-normalize to -1 dBFS, keep mix quiet and pleasant.
    peak = max(np.max(np.abs(left)), np.max(np.abs(right)), 1e-9)
    target = 10.0 ** (-1.0 / 20.0)  # 0.891
    g = target / peak
    left *= g
    right *= g

    stereo = np.stack([left, right], axis=1)
    pcm = np.clip(stereo * 32767.0, -32768, 32767).astype(np.int16)
    with wave.open(args.out, "wb") as w:
        w.setnchannels(2)
        w.setsampwidth(2)
        w.setframerate(sr)
        w.writeframes(pcm.tobytes())

    rms = float(np.sqrt(np.mean(stereo ** 2)))
    print(f"WAV {args.out} ({dur:.1f}s @ {sr}Hz stereo)", flush=True)
    print(f"peak {20 * np.log10(target):.1f} dBFS, rms {20 * np.log10(rms + 1e-12):.1f} dBFS, gain {g:.3f}", flush=True)


if __name__ == "__main__":
    sys.exit(main())
