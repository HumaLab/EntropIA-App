#!/bin/bash
# T4/S3: run Moonshine tiny-es on the S22 at 1/2/4 threads.
# Each decode is one `adb shell` command wrapped in `timeout` (<10 min each)
# and /system/bin/time -v (peak RSS). Resumable: skips ids with a good JSON.
# Device stdout (runner JSON) -> raw/asr_t<threads>/<id>.json
# Device stderr (time -v)     -> raw/asr_t<threads>/<id>.time
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SERIAL="${SERIAL:-R5CW801V8HB}"
STAGE="/tmp/entropia-ml/asr/device-work/staging"
RAW="/tmp/entropia-ml/asr/device-results/raw"
D=/data/local/tmp/entropia-asr

THREADS="${THREADS:-1 2 4}"
IDS="$(cd "$STAGE/audio/utt" && ls *.wav | sed 's/\.wav//')"
PIECES="$(cd "$STAGE/audio/longform/pieces" && ls *.wav | sed 's/\.wav//')"

for t in $THREADS; do
  mkdir -p "$RAW/asr_t$t"
  for id in $IDS; do
    f="$RAW/asr_t$t/$id.json"
    if [ -s "$f" ] && grep -q '"ids"' "$f"; then continue; fi
    timeout 300 adb -s "$SERIAL" shell \
      "LD_LIBRARY_PATH=$D/lib-ort /system/bin/time -v $D/bin-moon/moonshine-runner --model-dir=$D/models --threads=$t --wav=$D/audio/utt/$id.wav > $D/out/a_$id.json 2> $D/out/a_$id.time" \
      >/dev/null 2>&1 || echo "WARN asr t=$t $id rc=$?"
    adb -s "$SERIAL" pull "$D/out/a_$id.json" "$f" >/dev/null 2>&1 || true
    adb -s "$SERIAL" pull "$D/out/a_$id.time" "$RAW/asr_t$t/$id.time" >/dev/null 2>&1 || true
    adb -s "$SERIAL" shell "rm -f $D/out/a_$id.json $D/out/a_$id.time" >/dev/null 2>&1 || true
  done
  for id in $PIECES; do
    f="$RAW/asr_t$t/$id.json"
    if [ -s "$f" ] && grep -q '"ids"' "$f"; then continue; fi
    timeout 300 adb -s "$SERIAL" shell \
      "LD_LIBRARY_PATH=$D/lib-ort /system/bin/time -v $D/bin-moon/moonshine-runner --model-dir=$D/models --threads=$t --wav=$D/audio/pieces/$id.wav > $D/out/a_$id.json 2> $D/out/a_$id.time" \
      >/dev/null 2>&1 || echo "WARN asr t=$t $id rc=$?"
    adb -s "$SERIAL" pull "$D/out/a_$id.json" "$f" >/dev/null 2>&1 || true
    adb -s "$SERIAL" pull "$D/out/a_$id.time" "$RAW/asr_t$t/$id.time" >/dev/null 2>&1 || true
    adb -s "$SERIAL" shell "rm -f $D/out/a_$id.json $D/out/a_$id.time" >/dev/null 2>&1 || true
  done
  echo "asr threads=$t done: $(ls "$RAW/asr_t$t"/*.json 2>/dev/null | wc -l) jsons"
done
