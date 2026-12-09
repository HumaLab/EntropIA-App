#!/bin/bash
# T4/S3: run Silero VAD v5 (official sherpa-onnx Android binary) on the S22
# at 1/2/4 threads: 2 full longform clips + 3 silence probes.
# VAD flags mirror vad_segment.py (threshold 0.5, min_silence 0.3,
# min_speech 0.2, max_speech 25, window 512).
# Each run <10 min (VAD RTF << 1). Resumable by output-wav presence.
set -euo pipefail
SERIAL="${SERIAL:-R5CW801V8HB}"
RAW="/tmp/entropia-ml/asr/device-results/raw"
D=/data/local/tmp/entropia-asr
THREADS="${THREADS:-1 2 4}"
INPUTS="clip_00 clip_01 silence/silence_10s silence/white_noise_10s silence/pink_noise_10s"

for t in $THREADS; do
  mkdir -p "$RAW/vad_t$t"
  for inp in $INPUTS; do
    base="$(basename "$inp")"
    f="$RAW/vad_t$t/$base.log"
    if [ -s "$f" ] && grep -q "Saved to" "$f"; then continue; fi
    timeout 400 adb -s "$SERIAL" shell \
      "LD_LIBRARY_PATH=$D/lib-sherpa /system/bin/time -v $D/bin-sherpa/sherpa-onnx-vad --vad-num-threads=$t --silero-vad-model=$D/models/silero_vad.onnx --silero-vad-threshold=0.5 --silero-vad-min-silence-duration=0.3 --silero-vad-min-speech-duration=0.2 --silero-vad-max-speech-duration=25 --silero-vad-window-size=512 $D/audio/$inp.wav $D/out/v_$base.wav > $D/out/v_$base.log 2> $D/out/v_$base.time" \
      >/dev/null 2>&1 || echo "WARN vad t=$t $base rc=$?"
    adb -s "$SERIAL" pull "$D/out/v_$base.log" "$f" >/dev/null 2>&1 || true
    adb -s "$SERIAL" pull "$D/out/v_$base.time" "$RAW/vad_t$t/$base.time" >/dev/null 2>&1 || true
    adb -s "$SERIAL" pull "$D/out/v_$base.wav" "$RAW/vad_t$t/$base.wav" >/dev/null 2>&1 || true
    adb -s "$SERIAL" shell "rm -f $D/out/v_$base.log $D/out/v_$base.time $D/out/v_$base.wav" >/dev/null 2>&1 || true
  done
  echo "vad threads=$t done"
done
