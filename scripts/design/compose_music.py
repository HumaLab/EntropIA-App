#!/usr/bin/env python3
"""Compose ORIGINAL royalty-free music for the EntropIA reel.

No downloads, no third-party audio: everything is synthesized with numpy,
so there is zero licensing risk.

Styles (``--style``):
  ambient  - calm D major pad + sparse additive plucks (~70 BPM feel).
  piano    - solo felt/soft piano, slow reflective motif in A minor -> C major.
  cuerdas  - cinematic warm string swells with a rising end-card resolution.
  lofi     - light lo-fi hip-hop groove ~80 BPM (soft drums, mellow EP,
             vinyl crackle, sidechain-ish pump).
  guitarra - fingerpicked nylon-guitar arpeggios (real Karplus-Strong
             delay-line), folk/Latin feel, light cajon percussion, in
             E minor / G major.

All styles render exactly 20 s, 48 kHz stereo 16-bit WAV, with a 2 s
fade-in, a 3 s fade-out and peak normalization to -1 dBFS (no clipping).

Visual alignment: the 04-animacion reel crossfades scenes roughly every
4 s. From design/entropia-redes/04-animacion.html (baseSegs scaled by S=2)
the scene windows are [0-3.9], [3.6-7.6], [7.3-12.4], [12.1-16.0] and
[15.7-20.0] s, i.e. crossfade midpoints near 3.75, 7.45, 12.25 and
15.85 s (fractions 0.1875, 0.3725, 0.6125, 0.7925 of the 20 s timeline)
and full-in moments near 0.9, 4.5, 8.2, 13.0, 16.6 s (fractions 0.045,
0.225, 0.41, 0.65, 0.83). Every musical event below is placed as a
*fraction* of ``dur`` so the arrangement scales with the timeline and
accents land on those visual beats when dur == 20 s.

Deterministic via --seed.
Usage: compose_music.py [out.wav] [--style ambient] [--dur 20] [--sr 48000] [--seed 7]
"""
import argparse
import sys
import wave

import numpy as np

TARGET_DUR = 20.0

# Scene crossfade midpoints and full-in moments as fractions of the timeline
# (derived from baseSegs in 04-animacion.html, S=2). Accents in every style
# land on these fractions.
EDGE_FRACS = (0.1875, 0.3725, 0.6125, 0.7925)
FULLIN_FRACS = (0.045, 0.225, 0.41, 0.65, 0.83)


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
    """Soft piano-like pluck: decaying additive harmonics, no delay line.

    Fully vectorized: harmonic stack with per-partial decay plus a short
    soft pick transient and a click-free attack. (This is additive
    synthesis only; the real delay-line Karplus-Strong lives in
    karplus_strong() and is used by the guitarra style.)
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


def karplus_strong(freq: float, length: float, sr: int, damp: float = 0.996,
                   brightness: float = 0.7, seed: int = 0,
                   attack_round: float = 0.0) -> np.ndarray:
    """Real Karplus-Strong plucked string: a noise burst circulating in a
    delay line of N = round(sr / freq) samples with a two-point averaging
    low-pass (y[n] = damp * 0.5 * (y[n-N] + y[n-N-1])).

    Computed period by period (each output period only reads the already
    rendered previous period), which is exactly equivalent to the sample
    loop but vectorized. ``brightness`` (0..1) darkens the excitation
    burst for a nylon/warm character; ``damp`` sets sustain.
    """
    n_period = max(2, int(round(sr / freq)))
    n = int(length * sr)
    rng = np.random.default_rng(seed)
    init = rng.standard_normal(n_period)
    if brightness < 1.0:
        alpha = float(min(1.0, max(0.05, brightness)))
        lp = np.empty(n_period)
        acc = 0.0
        for i in range(n_period):
            acc = alpha * init[i] + (1.0 - alpha) * acc
            lp[i] = acc
        init = lp * np.sqrt(np.sum(init ** 2) / (np.sum(lp ** 2) + 1e-12))
    out = np.zeros(n)
    first = min(n_period, n)
    out[:first] = init[:first]
    pos = n_period
    while pos < n:
        blk = min(n_period, n - pos)
        prev = out[pos - n_period: pos - n_period + blk]
        neigh = np.empty(blk)
        # Ring-buffer wrap for the very first sample (y[-1] -> last cell).
        neigh[0] = out[pos - n_period - 1] if pos - n_period - 1 >= 0 else out[pos - 1]
        if blk > 1:
            neigh[1:] = prev[:-1]
        out[pos:pos + blk] = damp * 0.5 * (prev + neigh)
        pos += blk
    na = min(n, int(0.002 * sr))
    if na > 1:
        out[:na] *= 0.5 - 0.5 * np.cos(np.pi * np.arange(na) / na)
    if attack_round > 0.0:
        # Gently round the excitation burst so stacked attacks stay musical
        # while the decaying tail (the pluck character) is untouched.
        t = np.arange(n) / sr
        out *= 1.0 - attack_round * np.exp(-t / 0.008)
    peak = np.max(np.abs(out))
    if peak > 1e-9:
        out /= peak
    return out


def felt_piano_note(freq: float, length: float, sr: int, seed: int = 0,
                    inharmonicity: float = 0.00035, decay: float = 2.0) -> np.ndarray:
    """Solo felt/soft piano voice: additive partials with real piano-style
    inharmonicity (f_k = k * f0 * sqrt(1 + B * k^2)), fast-decaying highs
    for the felt damping, plus a short soft hammer transient."""
    n = int(length * sr)
    t = np.arange(n) / sr
    rng = np.random.default_rng(seed)
    out = np.zeros(n)
    for k in range(1, 13):
        fk = k * freq * np.sqrt(1.0 + inharmonicity * k * k)
        if fk > sr * 0.45:
            break
        amp = 1.0 / (k ** 1.5)
        dec = decay * (0.55 + 0.38 * k)
        phase = rng.uniform(0, 2 * np.pi)
        out += amp * np.sin(2 * np.pi * fk * t + phase) * np.exp(-t * dec)
    peak = np.max(np.abs(out))
    if peak > 1e-9:
        out /= peak
    nh = min(n, int(0.006 * sr))
    out[:nh] += 0.10 * rng.standard_normal(nh) * np.exp(-np.arange(nh) / (sr * 0.0012))
    na = min(n, int(0.003 * sr))
    if na > 1:
        out[:na] *= np.linspace(0, 1, na)
    return out


def bowed_swell(freq: float, length: float, sr: int, seed: int = 0,
                cutoff_hz: float = 1400.0, attack: float = 1.8,
                release: float = 2.2, detune_cents: float = 7.0) -> np.ndarray:
    """Warm string-section swell: three detuned saw stacks through a smooth
    FFT low-pass (warmth), slow attack/release, gentle vibrato."""
    n = int(length * sr)
    t = np.arange(n) / sr
    rng = np.random.default_rng(seed)
    ratios = [2.0 ** (-detune_cents / 1200.0), 1.0, 2.0 ** (detune_cents / 1200.0)]
    saw = np.zeros(n)
    for r in ratios:
        f = freq * r
        harm = np.zeros(n)
        for k in range(1, 15):
            if k * f > 6000.0:
                break
            harm += np.sin(2 * np.pi * k * f * t + rng.uniform(0, 2 * np.pi)) / k
        saw += harm
    saw /= 3.0
    spec = np.fft.rfft(saw)
    faxis = np.fft.rfftfreq(n, 1.0 / sr)
    spec *= np.exp(-faxis / max(300.0, cutoff_hz))
    warm = np.fft.irfft(spec, n)
    vib = 1.0 + 0.06 * np.sin(2 * np.pi * 5.5 * t + rng.uniform(0, 2 * np.pi))
    warm *= vib
    warm *= adsr_envelope(n, sr, attack=attack, release=release)
    peak = np.max(np.abs(warm))
    if peak > 1e-9:
        warm /= peak
    return warm


def ep_note(freq: float, length: float, sr: int, seed: int = 0) -> np.ndarray:
    """Mellow electric-piano voice: singing fundamental, fast-decaying
    tine overtones, soft attack click."""
    n = int(length * sr)
    t = np.arange(n) / sr
    rng = np.random.default_rng(seed)
    p1, p2, p3 = rng.uniform(0, 2 * np.pi, 3)
    out = (np.sin(2 * np.pi * freq * t + p1) * np.exp(-t * 1.1)
           + 0.38 * np.sin(2 * np.pi * 2.0 * freq * 1.004 * t + p2) * np.exp(-t * 3.2)
           + 0.12 * np.sin(2 * np.pi * 3.9 * freq * t + p3) * np.exp(-t * 6.0))
    out /= 1.3
    nh = min(n, int(0.004 * sr))
    out[:nh] += 0.06 * rng.standard_normal(nh)
    na = min(n, int(0.004 * sr))
    if na > 1:
        out[:na] *= np.linspace(0, 1, na)
    return out


def kick_drum(sr: int, seed: int = 0) -> np.ndarray:
    """Soft lo-fi kick: sine pitch drop 130 -> 42 Hz plus a gentle click."""
    n = int(0.32 * sr)
    t = np.arange(n) / sr
    rng = np.random.default_rng(seed)
    f0, f1 = 130.0, 42.0
    phase = 2 * np.pi * (f1 * t + (f0 - f1) * 0.045 * (1 - np.exp(-t / 0.045)))
    tone = np.sin(phase) * np.exp(-t / 0.11)
    click = np.zeros(n)
    nc = min(n, int(0.004 * sr))
    click[:nc] = 0.5 * rng.standard_normal(nc) * np.exp(-np.arange(nc) / (sr * 0.001))
    out = tone + click
    peak = np.max(np.abs(out))
    if peak > 1e-9:
        out /= peak
    return out


def snare_drum(sr: int, seed: int = 0) -> np.ndarray:
    """Soft lo-fi snare: 190 Hz body plus a short noise snap."""
    n = int(0.24 * sr)
    t = np.arange(n) / sr
    rng = np.random.default_rng(seed)
    body = np.sin(2 * np.pi * 190.0 * t) * np.exp(-t / 0.06)
    snap = rng.standard_normal(n) * np.exp(-t / 0.035)
    out = 0.6 * body + 0.4 * snap
    peak = np.max(np.abs(out))
    if peak > 1e-9:
        out /= peak
    return out


def hat_hit(sr: int, seed: int = 0, length: float = 0.05) -> np.ndarray:
    """Closed hat: differenced (high-passed) noise with a fast decay."""
    n = max(8, int(length * sr))
    rng = np.random.default_rng(seed)
    noise = rng.standard_normal(n)
    hp = np.diff(noise, prepend=noise[0])
    out = hp * np.exp(-np.arange(n) / (sr * 0.012))
    peak = np.max(np.abs(out))
    if peak > 1e-9:
        out /= peak
    return out


def cajon_bajo(sr: int, seed: int = 0) -> np.ndarray:
    """Cajon low thump: 68 Hz sine with a woody knock transient."""
    n = int(0.30 * sr)
    t = np.arange(n) / sr
    rng = np.random.default_rng(seed)
    tone = np.sin(2 * np.pi * 68.0 * t) * np.exp(-t / 0.09)
    knock = np.zeros(n)
    nk = min(n, int(0.006 * sr))
    knock[:nk] = 0.6 * rng.standard_normal(nk) * np.exp(-np.arange(nk) / (sr * 0.0015))
    out = tone + knock
    peak = np.max(np.abs(out))
    if peak > 1e-9:
        out /= peak
    return out


def cajon_slap(sr: int, seed: int = 0) -> np.ndarray:
    """Cajon slap: band-ish noise snap around 800 Hz plus 250 Hz body."""
    n = int(0.16 * sr)
    t = np.arange(n) / sr
    rng = np.random.default_rng(seed)
    noise = rng.standard_normal(n)
    snap = (noise - np.concatenate([[0.0], noise[:-1]])) * np.exp(-t / 0.02)
    body = np.sin(2 * np.pi * 250.0 * t) * np.exp(-t / 0.03)
    out = 0.65 * snap + 0.45 * body
    peak = np.max(np.abs(out))
    if peak > 1e-9:
        out /= peak
    return out


def vinyl_crackle(n: int, sr: int, rng: np.random.Generator,
                  density: float = 9.0, level: float = 0.05) -> np.ndarray:
    """Gentle vinyl crackle: sparse Poisson impulses plus a faint hiss bed."""
    out = np.zeros(n)
    expected = int(density * n / sr)
    idx = rng.integers(0, n, size=max(1, expected))
    out[idx] += rng.standard_normal(len(idx)) * level
    hiss = rng.standard_normal(n) * 0.004
    # soften the hiss with a short moving average (vectorized low-pass)
    k = max(1, int(sr * 0.0004))
    hiss = np.convolve(hiss, np.ones(k) / k, mode="same")
    return out + hiss


def fft_convolve(x: np.ndarray, h: np.ndarray) -> np.ndarray:
    n = len(x) + len(h) - 1
    nfft = 1 << (n - 1).bit_length()
    return np.fft.irfft(np.fft.rfft(x, nfft) * np.fft.rfft(h, nfft))[:n]


def place(track: np.ndarray, note: np.ndarray, ts_frac: float,
          dur: float, sr: int, level: float) -> None:
    """Mix ``note`` into ``track`` at fraction ``ts_frac`` of ``dur``."""
    s0 = int(ts_frac * dur * sr)
    s1 = min(len(track), s0 + len(note))
    if s1 > s0:
        track[s0:s1] += level * note[: s1 - s0]


def apply_reverb(mono: np.ndarray, sr: int, rng: np.random.Generator,
                 ir_dur: float = 1.4, decay: float = 0.35,
                 wet: float = 0.16) -> tuple:
    """Stereo generated reverb: exponentially decaying noise IR, the right
    channel uses the time-reversed IR for width (same trick as ambient)."""
    ir_len = int(ir_dur * sr)
    ir = rng.standard_normal(ir_len) * np.exp(-np.arange(ir_len) / (sr * decay))
    ir /= np.sqrt(np.sum(ir ** 2)) + 1e-12
    wet_l = fft_convolve(mono, ir)[:len(mono)] * wet
    wet_r = fft_convolve(mono, ir[::-1])[:len(mono)] * wet
    return wet_l, wet_r


def soft_glue(mono: np.ndarray, drive: float = 1.5) -> np.ndarray:
    """Gentle bus saturation: tanh soft-clipping that tames sharp attacks
    (small-signal gain stays ~1) so peak normalization leaves a fuller
    RMS body."""
    return np.tanh(mono * drive) / drive


def fade_and_normalize(left: np.ndarray, right: np.ndarray, sr: int) -> tuple:
    """2 s fade-in, 3 s fade-out (raised cosine), peak to -1 dBFS."""
    n_in = int(2.0 * sr)
    n_out = int(3.0 * sr)
    fi = 0.5 - 0.5 * np.cos(np.pi * np.arange(n_in) / n_in)
    fo = 0.5 + 0.5 * np.cos(np.pi * np.arange(n_out) / n_out)
    left[:n_in] *= fi
    right[:n_in] *= fi
    left[-n_out:] *= fo
    right[-n_out:] *= fo
    peak = max(np.max(np.abs(left)), np.max(np.abs(right)), 1e-9)
    target = 10.0 ** (-1.0 / 20.0)  # 0.891
    g = target / peak
    left *= g
    right *= g
    stereo = np.stack([left, right], axis=1)
    rms = float(np.sqrt(np.mean(stereo ** 2)))
    return stereo, g, rms


def build_ambient(sr: int, dur: float, seed: int) -> tuple:
    """Original D major ambient track (default; byte-identical output).

    Chord/pad windows and melody hits below are written as fractions of
    ``dur``: 0.125*dur == 2.5 s, 0.275*dur == 5.5 s, ... exactly when
    dur == 20 s, so the default render is bit-for-bit the original."""
    rng = np.random.default_rng(seed)
    total = int(dur * sr)
    t = np.arange(total) / sr
    # D - Bm - G - A, one chord per quarter of dur with overlap on both sides.
    chords_midi = [
        [50, 54, 57, 62],  # D: D3 F#3 A3 D4
        [47, 50, 54, 59],  # Bm: B2 D3 F#3 B3
        [43, 47, 50, 55],  # G: G2 B2 D3 G3
        [45, 49, 52, 57],  # A: A2 C#3 E3 A3
    ]
    chord_len = dur / 4 + 0.05 * dur  # 6 s window -> 1 s overlap each side
    pad_l = np.zeros(total)
    pad_r = np.zeros(total)
    for i, ch in enumerate(chords_midi):
        start = max(0.0, i * (dur / 4) - 0.025 * dur)
        freqs = [midi_to_freq(m) for m in ch]
        mono = pad_chord(freqs, start, chord_len, sr, total, level=0.30)
        lfo_l = 1.0 + 0.04 * np.sin(2 * np.pi * 0.07 * t + i)
        lfo_r = 1.0 + 0.04 * np.sin(2 * np.pi * 0.07 * t + i + 1.3)
        pad_l += mono * lfo_l
        pad_r += mono * lfo_r

    # Sparse melody in D major pentatonic (midi, fraction of dur).
    melody = [
        (74, 0.125),   # D5
        (78, 0.275),   # F#5
        (81, 0.40),    # A5
        (79, 0.525),   # G5 passing
        (83, 0.625),   # B5
        (81, 0.75),    # A5
        (78, 0.85),    # F#5
        (74, 0.93),    # D5 closing (short)
    ]
    pluck = np.zeros(total)
    for j, (midi, ts_frac) in enumerate(melody):
        f = midi_to_freq(midi)
        note_len = 2.6 if ts_frac < 0.90 else 1.4
        ks = plucked_note(f, note_len, sr, seed=seed * 100 + j)
        ks *= 0.35 * np.exp(-max(0.0, ts_frac * dur - 10.0) * 0.02)
        place(pluck, ks, ts_frac, dur, sr, level=1.0)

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
    return left, right


def build_piano(sr: int, dur: float, seed: int) -> tuple:
    """Solo felt piano: slow A minor -> C major reflection.

    Five 4 s scene windows (Am, F, C, G, C): soft sustained chord, broken
    chord arpeggio and a sparse singing motif whose accents land on the
    scene edges/full-ins."""
    total = int(dur * sr)
    t = np.arange(total) / sr
    piano = np.zeros(total)
    bass = np.zeros(total)
    # One chord per scene window (midi).
    windows = [
        [45, 52, 57, 60],  # Am: A2 E3 A3 C4
        [41, 48, 53, 57],  # F: F2 C3 F3 A3
        [48, 55, 60, 64],  # C: C3 G3 C4 E4
        [43, 50, 55, 59],  # G: G2 D3 G3 B3
        [48, 55, 60, 64],  # C: resolution home
    ]
    for i, ch in enumerate(windows):
        w0 = i * 0.2  # window start as fraction of dur
        # Soft sustained chord tones.
        for k, midi in enumerate(ch):
            f = midi_to_freq(midi)
            note = felt_piano_note(f, 0.22 * dur, sr, seed=seed * 100 + i * 10 + k)
            place(piano, note, max(0.0, w0 - 0.0125), dur, sr, level=0.11)
        # Gentle broken-chord arpeggio, one note per 0.5 s.
        arp_order = [0, 1, 2, 3, 2, 1, 2, 3]
        for s, idx in enumerate(arp_order):
            midi = ch[idx] + (12 if s in (3, 7) else 0)
            f = midi_to_freq(midi)
            note = felt_piano_note(f, 0.09 * dur, sr, seed=seed * 200 + i * 10 + s)
            place(piano, note, w0 + s * 0.025, dur, sr, level=0.13)
        # Low root doubling, one octave down feel.
        root = felt_piano_note(midi_to_freq(ch[0] - 12), 0.2 * dur, sr,
                               seed=seed * 300 + i)
        place(bass, root, w0, dur, sr, level=0.10)

    # Sparse reflective motif, A minor breathing into C major (midi, frac).
    motif = [
        (69, 0.045, 0.20),   # A4, cover full-in
        (72, 0.125, 0.22),   # C5
        (76, 0.1875, 0.26),  # E5, cap scene accent
        (74, 0.27, 0.20),    # D5 passing
        (72, 0.3725, 0.26),  # C5, fix scene accent
        (69, 0.41, 0.24),    # A4, fix full-in
        (67, 0.50, 0.20),    # G4
        (64, 0.6125, 0.26),  # E4, card scene accent (low point)
        (67, 0.65, 0.22),    # G4, card full-in
        (72, 0.72, 0.22),    # C5 lift
        (76, 0.7925, 0.26),  # E5, end-card accent
        (79, 0.83, 0.24),    # G5, end full-in
        (76, 0.89, 0.18),    # E5 settling
        (72, 0.94, 0.20),    # C5 closing home
    ]
    for j, (midi, frac, vel) in enumerate(motif):
        f = midi_to_freq(midi)
        note = felt_piano_note(f, 0.16 * dur, sr, seed=seed * 400 + j)
        place(piano, note, frac, dur, sr, level=vel)

    mono = piano * 0.9 + bass * 0.8
    mono = soft_glue(mono, drive=1.8)
    rng = np.random.default_rng(seed + 999)
    wet_l, wet_r = apply_reverb(mono, sr, rng, ir_dur=1.8, decay=0.45, wet=0.14)
    # Narrow felt-piano image with a touch of width.
    left = mono * 0.85 + wet_l + 0.04 * np.roll(mono, int(0.004 * sr))
    right = mono * 0.85 + wet_r + 0.04 * np.roll(mono, -int(0.004 * sr))
    # Slow breathing swell following the five scenes.
    swell = 1.0 + 0.10 * np.sin(2 * np.pi * t / dur * 2.5)
    return left * swell, right * swell


def build_cuerdas(sr: int, dur: float, seed: int) -> tuple:
    """Cinematic warm strings: detuned saw swells through a low-pass that
    opens toward the finale, slow crescendo, rising resolution over the
    end card (last scene window)."""
    total = int(dur * sr)
    t = np.arange(total) / sr
    strings = np.zeros(total)
    # One swell per scene window; cutoff opens and level rises (crescendo).
    windows = [
        ([48, 55, 60, 64], 900.0, 0.15),    # C
        ([43, 50, 55, 59], 1100.0, 0.17),   # G
        ([45, 52, 57, 60], 1400.0, 0.19),   # Am
        ([41, 48, 53, 57], 1800.0, 0.21),   # F lift
        ([48, 55, 60, 64, 67], 2400.0, 0.24),  # C home, brighter
    ]
    for i, (ch, cutoff, level) in enumerate(windows):
        w0 = i * 0.2
        for k, midi in enumerate(ch):
            f = midi_to_freq(midi)
            note = bowed_swell(f, 0.30 * dur, sr, seed=seed * 100 + i * 10 + k,
                               cutoff_hz=cutoff, attack=0.09 * dur,
                               release=0.11 * dur)
            place(strings, note, max(0.0, w0 - 0.025), dur, sr, level=level)
        # Deep root an octave below for weight.
        deep = bowed_swell(midi_to_freq(ch[0] - 12), 0.28 * dur, sr,
                           seed=seed * 300 + i, cutoff_hz=cutoff * 0.6,
                           attack=0.09 * dur, release=0.11 * dur)
        place(strings, deep, max(0.0, w0 - 0.025), dur, sr, level=level * 0.7)

    # Rising resolution over the end card: C D E G C ascent + tonic crown.
    ascent = [(60, 0.80), (62, 0.83), (64, 0.86), (67, 0.89), (72, 0.92)]
    for j, (midi, frac) in enumerate(ascent):
        f = midi_to_freq(midi)
        note = bowed_swell(f, 0.10 * dur, sr, seed=seed * 500 + j,
                           cutoff_hz=2600.0, attack=0.015 * dur,
                           release=0.06 * dur)
        place(strings, note, frac, dur, sr, level=0.20)
    crown = bowed_swell(midi_to_freq(72), 0.09 * dur, sr, seed=seed * 777,
                        cutoff_hz=2800.0, attack=0.01 * dur, release=0.07 * dur)
    place(strings, crown, 0.945, dur, sr, level=0.18)

    # Broad crescendo ramp across the whole reel.
    cresc = 0.75 + 0.55 * (t / dur)
    mono = strings * cresc
    rng = np.random.default_rng(seed + 555)
    wet_l, wet_r = apply_reverb(mono, sr, rng, ir_dur=2.2, decay=0.6, wet=0.20)
    left = mono * 0.75 + wet_l
    right = mono * 0.75 + wet_r
    # Gentle stereo bloom: delayed crossfeed.
    d = int(0.009 * sr)
    left += 0.10 * np.concatenate([np.zeros(d), right[:-d]])
    right += 0.10 * np.concatenate([np.zeros(d), left[:-d]])
    return left, right


def build_lofi(sr: int, dur: float, seed: int) -> tuple:
    """Light lo-fi groove at 80 BPM: soft kick/snare/hats, mellow EP
    seventh chords, walking-ish soft bass, vinyl crackle and a
    sidechain-style pump ducking the chords on every beat."""
    bpm = 80.0
    beat = 60.0 / bpm          # 0.75 s
    bar = 4 * beat             # 3.0 s
    total = int(dur * sr)
    t = np.arange(total) / sr
    rng = np.random.default_rng(seed)
    chords = np.zeros(total)
    bass = np.zeros(total)
    drums = np.zeros(total)

    # One chord per bar (fractions keep bars aligned for any dur).
    # Am7 - Fmaj7 - Cmaj7 - G6 - Am7 - Fmaj7, then G -> C turnaround tag.
    bar_chords = [
        (0.00, [55, 60, 64, 67], 45),  # Am7 / A bass
        (0.15, [53, 57, 60, 65], 41),  # Fmaj7 / F bass
        (0.30, [55, 59, 60, 64], 48),  # Cmaj7 / C bass
        (0.45, [55, 59, 62, 64], 43),  # G6 / G bass
        (0.60, [55, 60, 64, 67], 45),  # Am7 / A bass
        (0.75, [53, 57, 60, 65], 41),  # Fmaj7 / F bass
    ]
    for b, (bfrac, tones, root) in enumerate(bar_chords):
        for k, midi in enumerate(tones):
            note = ep_note(midi_to_freq(midi), 0.14 * dur, sr,
                           seed=seed * 100 + b * 10 + k)
            # EP stabs on beat 1, the swung "and" of 2, and beat 4.
            for s, off_beats in enumerate((0.0, 1.75, 2.5)):
                ts = (bfrac * dur + off_beats * beat) / dur
                if ts < 0.985:
                    place(chords, note, ts, dur, sr,
                          level=0.16 if s == 0 else 0.12)
        # Soft bass: root on 1, fifth-ish walk on 3.5.
        for s, (off_beats, midi) in enumerate(((0.0, root - 12), (2.5, root - 5))):
            ts = (bfrac * dur + off_beats * beat) / dur
            if ts < 0.985:
                bn = ep_note(midi_to_freq(midi), 0.08 * dur, sr,
                             seed=seed * 200 + b * 10 + s)
                place(bass, bn, ts, dur, sr, level=0.15)
    # Turnaround tag: G (0.90) -> C home (0.945).
    for ts, tones in ((0.90, [55, 59, 62, 64]), (0.945, [55, 60, 64, 67])):
        for k, midi in enumerate(tones):
            note = ep_note(midi_to_freq(midi), 0.06 * dur, sr,
                           seed=seed * 900 + k)
            place(chords, note, ts, dur, sr, level=0.14)

    # Drums across six bars + tag; hats swing the offbeat 8ths.
    kick = kick_drum(sr, seed=seed + 11)
    snare = snare_drum(sr, seed=seed + 22)
    hat = hat_hit(sr, seed=seed + 33)
    n_bars = 6
    for b in range(n_bars):
        bfrac = b * 0.15
        for off in (0.0, 1.75, 2.5):  # soft boom-bap kick
            ts = (bfrac * dur + off * beat) / dur
            if ts < 0.99:
                place(drums, kick, ts, dur, sr, level=0.50)
        for off in (1.0, 3.0):  # snare backbeat
            ts = (bfrac * dur + off * beat) / dur
            if ts < 0.99:
                place(drums, snare, ts, dur, sr, level=0.34)
        for h in range(8):  # swung 8th hats, accents on beats
            off = h * 0.5 + (0.12 if h % 2 == 1 else 0.0)
            ts = (bfrac * dur + off * beat) / dur
            if ts < 0.99:
                place(drums, hat, ts, dur, sr,
                      level=0.13 if h % 2 == 0 else 0.09)
    # Tag hits: kick + snare pickup into the final C.
    place(drums, kick, 0.90, dur, sr, level=0.50)
    place(drums, snare, 0.945, dur, sr, level=0.30)

    # Sidechain-ish pump: duck chords + bass briefly on every beat.
    pump = np.ones(total)
    n_beats = int(dur / beat)
    for bi in range(n_beats + 1):
        tb = bi * beat
        s0 = int(tb * sr)
        if s0 >= total:
            break
        seg = np.arange(total - s0) / sr
        pump[s0:] *= 1.0 - 0.38 * np.exp(-seg / 0.16)
    keys = (chords + bass * 0.9) * pump

    # Vinyl dust throughout.
    crackle = vinyl_crackle(total, sr, rng, density=9.0, level=0.05)

    mono = keys * 0.9 + drums * 0.8 + crackle * 0.5
    mono = soft_glue(mono, drive=1.4)
    rng2 = np.random.default_rng(seed + 777)
    wet_l, wet_r = apply_reverb(keys, sr, rng2, ir_dur=1.2, decay=0.3, wet=0.10)
    left = mono * 0.8 + wet_l + 0.25 * drums
    right = mono * 0.8 + wet_r + 0.22 * np.roll(drums, int(0.003 * sr))
    return left, right


def build_guitarra(sr: int, dur: float, seed: int) -> tuple:
    """Fingerpicked nylon guitar in E minor / G major with a Latin-folk
    lilt: real Karplus-Strong strings, 8-bar arpeggio (bar = 0.125*dur),
    light cajon (bajo on 1/3, slap on 2/4 plus pickups) and accent
    golpes exactly on the scene-edge fractions."""
    bpm = 96.0
    beat = 60.0 / bpm          # 0.625 s
    eighth = beat / 2.0
    total = int(dur * sr)
    guitar = np.zeros(total)
    perc = np.zeros(total)

    # 8 bars of 4/4: Em C G D | C Am G Em (E minor / G major colors).
    bar_chords = [
        [40, 47, 52, 55, 59, 64],  # Em
        [48, 52, 55, 60, 64, 67],  # C
        [43, 47, 50, 55, 59, 62],  # G
        [50, 54, 57, 59, 62, 66],  # D
        [48, 52, 55, 60, 64, 67],  # C
        [45, 52, 57, 60, 64, 69],  # Am
        [43, 47, 50, 55, 59, 62],  # G
        [40, 47, 52, 55, 59, 64],  # Em home
    ]
    # Fingerpicking: thumb bass, then inner strings rolling.
    pattern = [0, 2, 3, 4, 3, 2, 4, 5]
    for b, ch in enumerate(bar_chords):
        bfrac = b * 0.125
        for s, idx in enumerate(pattern):
            midi = ch[idx % len(ch)]
            f = midi_to_freq(midi)
            bright = 0.55 if idx == 0 else 0.75
            damp = 0.997 if idx == 0 else 0.9985
            note = karplus_strong(f, 0.075 * dur, sr, damp=damp,
                                  brightness=bright, attack_round=0.4,
                                  seed=seed * 100 + b * 10 + s)
            ts = (bfrac * dur + s * eighth) / dur
            if ts < 0.985:
                place(guitar, note, ts, dur, sr,
                      level=0.33 if idx == 0 else 0.25)
    # Final strummed Em crown: six strings staggered by 8 ms.
    crown = [40, 47, 52, 55, 59, 64]
    for k, midi in enumerate(crown):
        note = karplus_strong(midi_to_freq(midi), 0.06 * dur, sr,
                              damp=0.9985, brightness=0.7, attack_round=0.4,
                              seed=seed * 800 + k)
        place(guitar, note, 0.94 + k * 0.0004, dur, sr, level=0.15)

    # Cajon: bajo on 1 and 3, slap on 2 and 4, syncopated pickup each bar.
    bajo = cajon_bajo(sr, seed=seed + 41)
    slap = cajon_slap(sr, seed=seed + 42)
    for b in range(8):
        bfrac = b * 0.125
        for off, hit, level in ((0.0, bajo, 0.38), (2.0, bajo, 0.32),
                                (1.0, slap, 0.28), (3.0, slap, 0.30),
                                (3.5, slap, 0.18)):
            ts = (bfrac * dur + off * beat) / dur
            if ts < 0.99:
                place(perc, hit, ts, dur, sr, level=level)
    # Golpes (accent taps) exactly on the four scene-edge fractions.
    for e, frac in enumerate(EDGE_FRACS):
        place(perc, slap, frac, dur, sr, level=0.22)

    guitar_g = soft_glue(guitar, drive=8.0)
    perc_g = soft_glue(perc, drive=2.0)
    rng = np.random.default_rng(seed + 313)
    wet_l, wet_r = apply_reverb(guitar, sr, rng, ir_dur=1.0, decay=0.28, wet=0.10)
    # Intimate stereo: guitar slightly left, percussion slightly right.
    left = guitar_g * 0.55 + perc_g * 0.28 + wet_l
    right = guitar_g * 0.42 + perc_g * 0.40 + wet_r
    return left, right


BUILDERS = {
    "ambient": build_ambient,
    "piano": build_piano,
    "cuerdas": build_cuerdas,
    "lofi": build_lofi,
    "guitarra": build_guitarra,
}


def main() -> int:
    ap = argparse.ArgumentParser(
        description="Synthesize an ORIGINAL 20 s track for the EntropIA reel.")
    ap.add_argument("out", nargs="?",
                    default="/home/agustin/entropia-redes-export/entropia-musica-20s.wav")
    ap.add_argument("--style", default="ambient", choices=sorted(BUILDERS),
                    help="musical style (default: ambient)")
    ap.add_argument("--dur", type=float, default=20.0)
    ap.add_argument("--sr", type=int, default=48000)
    ap.add_argument("--seed", type=int, default=7)
    args = ap.parse_args()
    sr, dur = args.sr, args.dur
    left, right = BUILDERS[args.style](sr, dur, args.seed)
    stereo, g, rms = fade_and_normalize(left, right, sr)

    pcm = np.clip(stereo * 32767.0, -32768, 32767).astype(np.int16)
    with wave.open(args.out, "wb") as w:
        w.setnchannels(2)
        w.setsampwidth(2)
        w.setframerate(sr)
        w.writeframes(pcm.tobytes())

    rms_db = 20 * np.log10(rms + 1e-12)
    print(f"WAV {args.out} ({dur:.1f}s @ {sr}Hz stereo)", flush=True)
    print(f"style {args.style}, peak -1.0 dBFS, rms {rms_db:.1f} dBFS, gain {g:.3f}", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
