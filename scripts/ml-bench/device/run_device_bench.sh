#!/bin/bash
# T8 S8: push models + real photos to the phone, run the instrumented
# benchmark, pull results, clean up the pushed files.
#
# Usage (repo root):
#   bash scripts/ml-bench/device/run_device_bench.sh
#
# Env overrides: ADB (default ~/Android/Sdk/platform-tools/adb),
# ANDROID_SERIAL (default R5CW801V8HB), ANDROID_HOME, OUT_DIR
# (default /tmp/entropia-ml/device), SKIP_CLEANUP=1 to keep pushed files.
#
# HARD RULES honored here:
# - never touches package com.entropia.app (the user's field data lives
#   there); only the plugin's own instrumentation test package is used.
# - real photos are pushed ONLY to the test package's external files dir
#   (never into the repo) and deleted from the phone afterwards.
set -euo pipefail

ADB="${ADB:-$HOME/Android/Sdk/platform-tools/adb}"
SERIAL="${ANDROID_SERIAL:-R5CW801V8HB}"
export ANDROID_SERIAL="$SERIAL"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
GEN="apps/mobile/src-tauri/gen/android"
MODELS_DIR="/tmp/entropia-ml/models"
PHOTOS_SRC="/tmp/entropia-ml/real/files/photos"
OUT_DIR="${OUT_DIR:-/tmp/entropia-ml/device}"
TESTPKG="app.tauri.capture.test"
EXT="/sdcard/Android/data/$TESTPKG/files"
TMPROOT="/data/local/tmp/entropia-ml"

adb() { "$ADB" -s "$SERIAL" "$@"; }

echo "== T8 device bench: serial=$SERIAL"
adb shell echo device-ok
mkdir -p "$OUT_DIR"

echo "== pushing models to test package dir + $TMPROOT"
adb shell "mkdir -p $EXT/models $EXT/photos $TMPROOT/models $TMPROOT/photos"
adb push "$MODELS_DIR/pp-lcnet-doc-ori/inference.onnx" "$EXT/models/pp-lcnet-doc-ori-inference.onnx" >/dev/null
adb push "$MODELS_DIR/docquadnet-256/docquadnet256_trained_opset17.ort" "$EXT/models/docquadnet-256-docquadnet256_trained_opset17.ort" >/dev/null
adb push "$MODELS_DIR/pp-ocrv6-tiny-det/inference.onnx" "$EXT/models/pp-ocrv6-tiny-det-inference.onnx" >/dev/null
adb push "$MODELS_DIR/pp-ocrv6-tiny-rec/inference.onnx" "$EXT/models/pp-ocrv6-tiny-rec-inference.onnx" >/dev/null
adb push "$MODELS_DIR/uvdoc/inference.onnx" "$EXT/models/uvdoc-inference.onnx" >/dev/null
adb push "$MODELS_DIR/silero-vad-v5/silero_vad.onnx" "$EXT/models/silero-vad-v5-silero_vad.onnx" >/dev/null
echo "-- note: files land FLAT in $EXT/models; the layout step below rebuilds model subdirs"
adb shell "mkdir -p $EXT/models/pp-lcnet-doc-ori $EXT/models/docquadnet-256 $EXT/models/pp-ocrv6-tiny-det $EXT/models/pp-ocrv6-tiny-rec $EXT/models/uvdoc $EXT/models/silero-vad-v5"
adb shell "mv -f $EXT/models/pp-lcnet-doc-ori-inference.onnx $EXT/models/pp-lcnet-doc-ori/inference.onnx"
adb shell "mv -f $EXT/models/docquadnet-256-docquadnet256_trained_opset17.ort $EXT/models/docquadnet-256/docquadnet256_trained_opset17.ort"
adb shell "mv -f $EXT/models/pp-ocrv6-tiny-det-inference.onnx $EXT/models/pp-ocrv6-tiny-det/inference.onnx"
adb shell "mv -f $EXT/models/pp-ocrv6-tiny-rec-inference.onnx $EXT/models/pp-ocrv6-tiny-rec/inference.onnx"
adb shell "mv -f $EXT/models/uvdoc-inference.onnx $EXT/models/uvdoc/inference.onnx"
adb shell "mv -f $EXT/models/silero-vad-v5-silero_vad.onnx $EXT/models/silero-vad-v5/silero_vad.onnx"

echo "== pushing real photos (doc-*/photo-*.jpg only) to test package dir"
count=0
for f in "$PHOTOS_SRC"/doc-*.jpg "$PHOTOS_SRC"/photo-*.jpg; do
  [ -f "$f" ] || continue
  adb push "$f" "$EXT/photos/$(basename "$f")" >/dev/null
  count=$((count + 1))
done
echo "-- pushed $count photos"

echo "== staging into the test app internal dir (run-as; the app process"
echo "   cannot stat shell-pushed files under its external dir on this device)"
INT="/data/data/$TESTPKG/files"
ras() { adb shell "run-as $TESTPKG $1"; }
ras "mkdir -p $INT/models/pp-lcnet-doc-ori $INT/models/docquadnet-256 $INT/models/pp-ocrv6-tiny-det $INT/models/pp-ocrv6-tiny-rec $INT/models/uvdoc $INT/models/silero-vad-v5 $INT/photos"
ras "cp $EXT/models/pp-lcnet-doc-ori/inference.onnx $INT/models/pp-lcnet-doc-ori/inference.onnx"
ras "cp $EXT/models/docquadnet-256/docquadnet256_trained_opset17.ort $INT/models/docquadnet-256/docquadnet256_trained_opset17.ort"
ras "cp $EXT/models/pp-ocrv6-tiny-det/inference.onnx $INT/models/pp-ocrv6-tiny-det/inference.onnx"
ras "cp $EXT/models/pp-ocrv6-tiny-rec/inference.onnx $INT/models/pp-ocrv6-tiny-rec/inference.onnx"
ras "cp $EXT/models/uvdoc/inference.onnx $INT/models/uvdoc/inference.onnx"
ras "cp $EXT/models/silero-vad-v5/silero_vad.onnx $INT/models/silero-vad-v5/silero_vad.onnx"
ras "cp $EXT/photos/*.jpg $INT/photos/" || echo "-- internal photos copy failed; test falls back to external"

echo "== running instrumented benchmark (this takes several minutes)"
# shellcheck disable=SC2164
cd "$GEN"
./gradlew :tauri-plugin-capture:connectedDebugAndroidTest \
  "-Pandroid.testInstrumentationRunnerArguments.modelsDir=$INT/models" \
  "-Pandroid.testInstrumentationRunnerArguments.photosDir=$INT/photos"
cd - >/dev/null

echo "== pulling results (internal via run-as first: the gradle task"
echo "   uninstalls the test package afterwards, wiping the external dir)"
adb shell "run-as $TESTPKG cat $INT/ml-bench/results.json" > "$OUT_DIR/results.json" \
  || adb pull "$EXT/ml-bench/results.json" "$OUT_DIR/results.json"
adb shell "run-as $TESTPKG cat $INT/ml-bench/results.md" > "$OUT_DIR/results.md" \
  || adb pull "$EXT/ml-bench/results.md" "$OUT_DIR/results.md" || true
ls -la "$OUT_DIR/results.json" "$OUT_DIR/results.md"

if [ "${SKIP_CLEANUP:-0}" = "1" ]; then
  echo "== SKIP_CLEANUP=1: pushed files left on the phone"
else
  echo "== cleaning pushed files off the phone (models + photos + results)"
  adb shell "rm -rf $EXT/models $EXT/photos $EXT/ml-bench $TMPROOT" || true
  ras "rm -rf $INT/models $INT/photos $INT/ml-bench" || true
  echo "-- cleanup done (test package itself untouched)"
fi

echo "== appending APK native-size section to results.md"
APK="apps/mobile/src-tauri/gen/android/app/build/outputs/apk/universal/debug/app-universal-debug.apk"
bash scripts/ml-bench/device/apk_size.sh "$APK" >> "$OUT_DIR/results.md"
echo done
