#!/usr/bin/env python3
"""T1/S4: fetch FLEURS es_419 test + build long-form and silence sets (desktop only).

Downloads (public, no account) into <root>/data/ (default /tmp/entropia-ml/asr):
  - test.tsv + audio/test.tar.gz from google/fleurs (data/es_419/)
  - extracts wavs to data/fleurs_es419_test/wavs/
  - writes data/fleurs_es419_test/manifest.jsonl: {id, wav, ref_raw, dur_s}
    (ref_raw = column 3 of the TSV, the original Spanish transcript)
  - builds data/longform/clip_{00..05}.wav (~5 min each, seeded concatenation
    of test utterances with 0.3-1.0 s digital-silence pauses) + .txt reference
    (space-joined raw transcripts) + boundaries.json (pause locations in
    seconds, for pause-aligned Moonshine segmentation)
  - builds data/silence/{silence,white_noise,pink_noise}_10s.wav (10 s each)

Long-form clips sample utterances WITHOUT replacement across clips (seeded),
so no test utterance repeats across the 6 clips.

Usage: python3 -I fetch_data.py [--root /tmp/entropia-ml/asr] [--seed 7]
"""
from __future__ import annotations

import argparse
import json
import random
import tarfile
import urllib.request
from pathlib import Path

import numpy as np
import soundfile as sf

SR = 16000
BASE = "https://huggingface.co/datasets/google/fleurs/resolve/main"
TEST_TSV = f"{BASE}/data/es_419/test.tsv"
TEST_TAR = f"{BASE}/data/es_419/audio/test.tar.gz"
LONG_N = 6
LONG_TARGET_S = 300.0


def _dl(url: str, dst: Path) -> None:
    if dst.exists() and dst.stat().st_size > 0:
        print(f"reuse {dst} ({dst.stat().st_size / 1e6:.1f} MB)")
        return
    print(f"GET {url}")
    req = urllib.request.Request(url, headers={"user-agent": "entropia-ml-bench"})
    with urllib.request.urlopen(req) as r, open(dst, "wb") as f:
        total = int(r.headers.get("content-length", 0))
        got = 0
        while True:
            buf = r.read(1 << 20)
            if not buf:
                break
            f.write(buf)
            got += len(buf)
            if total:
                print(f"\r  {got / 1e6:.0f}/{total / 1e6:.0f} MB", end="", flush=True)
    print(f"\nwrote {dst}")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default="/tmp/entropia-ml/asr")
    ap.add_argument("--seed", type=int, default=7)
    args = ap.parse_args()
    root = Path(args.root)
    rng = random.Random(args.seed)
    np_rng = np.random.default_rng(args.seed)

    d = root / "data" / "fleurs_es419_test"
    wav_dir = d / "wavs"
    wav_dir.mkdir(parents=True, exist_ok=True)

    tsv_path = d / "test.tsv"
    tar_path = d / "test.tar.gz"
    _dl(TEST_TSV, tsv_path)
    _dl(TEST_TAR, tar_path)

    rows = []
    for line in tsv_path.read_text(encoding="utf-8").splitlines():
        parts = line.rstrip("\n").split("\t")
        if len(parts) != 7:
            raise ValueError(f"bad TSV line: {line[:120]!r}")
        rows.append((parts[1], parts[2]))  # (wav filename, raw transcript)
    print(f"tsv rows: {len(rows)}")

    with tarfile.open(tar_path, "r:gz") as tf:
        members = [m for m in tf.getmembers() if m.name.endswith(".wav")]
        print(f"tar wavs: {len(members)}")
        tf.extractall(wav_dir, filter="fully_trusted")

    # flatten: tar contains audio/es_419/test/*.wav (or similar nesting)
    found = sorted(wav_dir.rglob("*.wav"))
    for p in found:
        target = wav_dir / p.name
        if p != target:
            p.rename(target)
    for leftover in list(wav_dir.iterdir()):
        if leftover.is_dir():
            leftover.rmdir()

    manifest = []
    missing = 0
    for fname, ref in rows:
        p = wav_dir / fname
        if not p.exists():
            missing += 1
            continue
        info = sf.info(str(p))
        manifest.append(
            {
                "id": Path(fname).stem,
                "wav": str(p),
                "ref_raw": ref,
                "dur_s": round(info.frames / info.samplerate, 3),
                "sr": info.samplerate,
            }
        )
    print(f"manifest utterances: {len(manifest)} (missing wavs: {missing})")
    with open(d / "manifest.jsonl", "w", encoding="utf-8") as f:
        for m in manifest:
            f.write(json.dumps(m, ensure_ascii=False) + "\n")

    # --- long-form: pack shuffled utterances to ~5 min with seeded pauses ---
    cache: dict[str, np.ndarray] = {}

    def load(uid_path: str) -> np.ndarray:
        if uid_path not in cache:
            y, sr = sf.read(uid_path, dtype="float32", always_2d=False)
            assert sr == SR, (uid_path, sr)
            cache[uid_path] = np.ascontiguousarray(y, dtype=np.float32)
        return cache[uid_path]

    order = list(range(len(manifest)))
    rng.shuffle(order)
    lf_dir = root / "data" / "longform"
    lf_dir.mkdir(parents=True, exist_ok=True)
    pos = 0
    boundaries_all = {}
    for ci in range(LONG_N):
        chunks: list[np.ndarray] = []
        refs: list[str] = []
        bounds: list[dict] = []
        t = 0.0
        used = 0
        while t < LONG_TARGET_S and pos < len(order):
            m = manifest[order[pos]]
            pos += 1
            y = load(m["wav"])
            pause = rng.uniform(0.3, 1.0)
            if chunks:
                chunks.append(np.zeros(int(pause * SR), dtype=np.float32))
                bounds.append({"pause_s": round(pause, 3), "at_s": round(t, 3)})
                t += pause
            start = round(t, 3)
            chunks.append(y)
            t += len(y) / SR
            refs.append(m["ref_raw"])
            bounds.append({"utt_id": m["id"], "start_s": start,
                           "end_s": round(t, 3)})
            used += 1
        clip = np.concatenate(chunks)
        wav_p = lf_dir / f"clip_{ci:02d}.wav"
        sf.write(str(wav_p), clip, SR, subtype="PCM_16")
        (lf_dir / f"clip_{ci:02d}.txt").write_text(" ".join(refs), encoding="utf-8")
        boundaries_all[wav_p.name] = {
            "dur_s": round(len(clip) / SR, 3),
            "n_utts": used,
            "bounds": bounds,
        }
        print(f"{wav_p.name}: {len(clip)/SR:.1f}s from {used} utts")
    with open(lf_dir / "boundaries.json", "w", encoding="utf-8") as f:
        json.dump(boundaries_all, f, ensure_ascii=False, indent=1)

    # --- silence / noise probes (10 s each) ---
    sil_dir = root / "data" / "silence"
    sil_dir.mkdir(parents=True, exist_ok=True)
    n = 10 * SR
    sf.write(str(sil_dir / "silence_10s.wav"), np.zeros(n, dtype=np.float32),
             SR, subtype="PCM_16")
    white = np_rng.standard_normal(n).astype(np.float32)
    white *= 0.003 / max(1e-9, float(np.sqrt((white**2).mean())))  # ~-50 dBFS RMS
    sf.write(str(sil_dir / "white_noise_10s.wav"), white, SR, subtype="PCM_16")
    # pink-ish: cumulative smoothing of white noise, renormalized
    pink = np.cumsum(np_rng.standard_normal(n)).astype(np.float64)
    pink -= pink.mean()
    pink = (pink / max(1e-9, float(np.sqrt((pink**2).mean()))) * 0.003).astype(np.float32)
    sf.write(str(sil_dir / "pink_noise_10s.wav"), pink, SR, subtype="PCM_16")
    print("silence probes written")


if __name__ == "__main__":
    main()
