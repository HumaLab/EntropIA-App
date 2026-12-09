# T4: S22 device bench — Moonshine streaming tiny-es int8 + Silero VAD v5 + pyannote-3.0/WeSpeaker (S3)

Chosen stack (T3): Moonshine streaming tiny-es int8 (the same five-graph ONNX
as the desktop bench), Silero VAD v5, sherpa-onnx offline diarization
pyannote-seg-3.0 + WeSpeaker ResNet34 (threshold 0.65).

## Key finding up front

sherpa-onnx's Android binaries **cannot** drive this exact Moonshine model:
`sherpa-onnx-offline --help` (v2.0.3) only supports the classic Moonshine
layout (preprocessor/encoder/uncached-decoder/cached-decoder + tokens.txt),
not the streaming five-graph export
(frontend/encoder/adapter/cross_kv/decoder_kv + tokenizer.json).
So VAD + diarization run on the official sherpa-onnx v2.0.3 Android
arm64 prebuilts, and Moonshine runs on a minimal native runner built for
this task (same five graphs, same sliding-window recipe as
`scripts/ml-bench/asr/moonshine_onnx.py`).

Second finding: the sherpa termux binaries need Termux's `libc++_shared.so`
(the NDK r29 one lacks `hash_memory`). We ship the Termux libc++ (1.4 MB)
next to them. Our Moonshine runner is built `-static-libstdc++` against the
official ORT 1.32.0 Android headers (same ORT as the desktop bench) and needs
no libc++ at runtime.

## Layout

- `src/moonshine_runner.cpp` — C++ ORT runner mirroring `moonshine_onnx.py`
  (frontend streaming chunks of 32000, windowed encoder H=96/LOOK=16/BLOCK=128,
  adapter pos_offset=0, cross_kv, greedy decode BOS=1/EOS=2, ≤448 tokens).
  Outputs one JSON line with token IDs + per-stage timings (host decodes IDs
  with the desktop `tokenizer.json`, so parity = identical strings).
- `build.sh` — cross-compile with the app NDK (`~/Android/Sdk/ndk`, r29).
- `prepare_inputs.py` — stage `/tmp/entropia-ml/asr/device-work/staging/`:
  20 FLEURS utts (first 20 manifest rows = desktop ids), 2 longform clips +
  their 51 desktop-identical VAD pieces, 4 eval interviews
  (iv04 2spk-noisy, iv05 2spk-clean, iv19 3spk-clean, iv20 3spk-noisy),
  3 silence probes, 8 model files.
- `push.sh` — `adb -s R5CW801V8HB push` ONLY into
  `/data/local/tmp/entropia-asr/` (235 MB total, < 600 MB budget).
- `run_vad.sh` / `run_asr.sh` / `run_diar.sh` — one `adb shell` per input,
  each wrapped in `timeout` (<10 min) and `/system/bin/time -v` (peak RSS);
  resumable (skip inputs with good outputs). Override with
  `THREADS="1 2 4"` and `IVS="iv04 iv05 iv19 iv20"`.
- `collect.py` — pull `raw/` → `results.json` + `results_table.md`
  (WER via `asr/score.py`, DER via `diar/diar_common.py`).
- `cleanup.sh` — `rm -rf` the phone folder + verify with `ls`.

## Exact commands (from the repo root, `SERIAL=R5CW801V8HB`)

```bash
scripts/ml-bench/asr-device/build.sh
/tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/asr-device/prepare_inputs.py
scripts/ml-bench/asr-device/push.sh
adb -s R5CW801V8HB shell "dumpsys thermalservice" > /tmp/entropia-ml/asr/device-results/raw/thermal_before.txt
scripts/ml-bench/asr-device/run_vad.sh
THREADS="1" scripts/ml-bench/asr-device/run_asr.sh   # then "2", then "4"
THREADS="4" scripts/ml-bench/asr-device/run_diar.sh  # then 2, then 1 per-iv
adb -s R5CW801V8HB shell "dumpsys thermalservice" > /tmp/entropia-ml/asr/device-results/raw/thermal_after.txt
/tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/asr-device/collect.py
scripts/ml-bench/asr-device/cleanup.sh
```

Raw logs: `/tmp/entropia-ml/asr/device-results/raw/`
(`asr_t{1,2,4}/`, `vad_t{1,2,4}/`, `diar_t{1,2,4}/`, `results.json`,
`results_table.md`).

## Notes

- Diarization pins BOTH `--segmentation.num-threads` and
  `--embedding.num-threads` (desktop left segmentation at 1 thread).
- VAD flags mirror `vad_segment.py` (0.5/0.3/0.2/25s/512).
- Diarization uses `--clustering.cluster-threshold=0.65` (desktop wes_auto).
- No `adb install/uninstall`, no APK, nothing outside
  `/data/local/tmp/entropia-asr/`, serial `R5CW801V8HB` only.
