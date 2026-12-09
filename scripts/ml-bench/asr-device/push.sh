#!/bin/bash
# T4/S3: push the measurement bundle to the S22 (physical device only).
# Authorized scope: `adb -s R5CW801V8HB push` into /data/local/tmp/entropia-asr/
# ONLY. Never emulators, never another serial, never install/uninstall.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SERIAL="${SERIAL:-R5CW801V8HB}"
STAGE="/tmp/entropia-ml/asr/device-work/staging"
TERMUX="/tmp/entropia-ml/asr/device-work/sherpa-onnx-v2.0.3-android-aarch64-termux-shared"
ORT_LIB="$(find "$HOME/.gradle" -path '*transformed/onnxruntime-android-1.32.0/jni/arm64-v8a/libonnxruntime.so' 2>/dev/null | head -n 1)"

D=/data/local/tmp/entropia-asr
adb -s "$SERIAL" shell "mkdir -p $D/bin-sherpa $D/lib-sherpa $D/bin-moon $D/lib-ort $D/models $D/audio $D/out"

push_one() {  # src dst
  adb -s "$SERIAL" push "$1" "$2" >/dev/null
  echo "push $(basename "$1")"
}

push_one "$TERMUX/bin/sherpa-onnx-vad" "$D/bin-sherpa/sherpa-onnx-vad"
push_one "$TERMUX/bin/sherpa-onnx-offline-speaker-diarization" "$D/bin-sherpa/sherpa-onnx-offline-speaker-diarization"
push_one "$TERMUX/lib/libonnxruntime.so" "$D/lib-sherpa/libonnxruntime.so"
push_one "/tmp/entropia-ml/asr/device-work/data/data/com.termux/files/usr/lib/libc++_shared.so" "$D/lib-sherpa/libc++_shared.so"
push_one "$HERE/build/moonshine-runner" "$D/bin-moon/moonshine-runner"
push_one "$ORT_LIB" "$D/lib-ort/libonnxruntime.so"

for f in "$STAGE/models/"*; do push_one "$f" "$D/models/$(basename "$f")"; done
adb -s "$SERIAL" push "$STAGE/audio/utt" "$D/audio/utt" >/dev/null && echo "push utt/"
adb -s "$SERIAL" push "$STAGE/audio/longform/clip_00.wav" "$D/audio/clip_00.wav" >/dev/null && echo "push clip_00"
adb -s "$SERIAL" push "$STAGE/audio/longform/clip_01.wav" "$D/audio/clip_01.wav" >/dev/null && echo "push clip_01"
adb -s "$SERIAL" push "$STAGE/audio/longform/pieces" "$D/audio/pieces" >/dev/null && echo "push pieces/"
for iv in iv04 iv05 iv19 iv20; do
  adb -s "$SERIAL" push "$STAGE/audio/iv/$iv/mix.wav" "$D/audio/${iv}.wav" >/dev/null && echo "push $iv"
done
adb -s "$SERIAL" push "$STAGE/audio/silence" "$D/audio/silence" >/dev/null && echo "push silence/"

adb -s "$SERIAL" shell "chmod 755 $D/bin-sherpa/* $D/bin-moon/*; du -sh $D; ls $D"
