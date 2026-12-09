#!/bin/bash
# T4/S3: run offline diarization (official sherpa-onnx Android binary,
# pyannote-seg-3.0 + WeSpeaker ResNet34, threshold 0.65 = desktop wes_auto)
# on 4 eval interviews at 1/2/4 threads.
# BOTH --segmentation.num-threads and --embedding.num-threads are pinned
# (desktop left segmentation at 1 thread; fixed here).
# One `adb shell` per (interview, threads) with `timeout 570` (<10 min).
# Resumable: skips interviews with a good segment list.
set -euo pipefail
SERIAL="${SERIAL:-R5CW801V8HB}"
RAW="/tmp/entropia-ml/asr/device-results/raw"
D=/data/local/tmp/entropia-asr
THREADS="${THREADS:-1 2 4}"
IVS="${IVS:-iv04 iv05 iv19 iv20}"

for t in $THREADS; do
  mkdir -p "$RAW/diar_t$t"
  for iv in $IVS; do
    f="$RAW/diar_t$t/$iv.log"
    if [ -s "$f" ] && grep -q "speaker_" "$f"; then continue; fi
    timeout 570 adb -s "$SERIAL" shell \
      "LD_LIBRARY_PATH=$D/lib-sherpa /system/bin/time -v $D/bin-sherpa/sherpa-onnx-offline-speaker-diarization --segmentation.pyannote-model=$D/models/segmentation.onnx --segmentation.num-threads=$t --embedding.model=$D/models/wespeaker.onnx --embedding.num-threads=$t --clustering.cluster-threshold=0.65 $D/audio/$iv.wav > $D/out/d_$iv.log 2> $D/out/d_$iv.time" \
      >/dev/null 2>&1 || echo "WARN diar t=$t $iv rc=$?"
    adb -s "$SERIAL" pull "$D/out/d_$iv.log" "$f" >/dev/null 2>&1 || true
    adb -s "$SERIAL" pull "$D/out/d_$iv.time" "$RAW/diar_t$t/$iv.time" >/dev/null 2>&1 || true
    adb -s "$SERIAL" shell "rm -f $D/out/d_$iv.log $D/out/d_$iv.time" >/dev/null 2>&1 || true
  done
  echo "diar threads=$t done"
done
