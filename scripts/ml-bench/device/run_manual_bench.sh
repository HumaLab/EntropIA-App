#!/bin/bash
# T8 S8 (manual flow): install the test APK, stage models+photos into the
# test app's INTERNAL files dir (via run-as: the app process cannot stat
# shell-pushed files under its own external dir on this device, EACCES
# masked as missing, while run-as = same UID reads them fine), run with
# `am instrument`, pull results, clean up.
#
# Usage (repo root): bash scripts/ml-bench/device/run_manual_bench.sh
# Env: ADB, ANDROID_SERIAL (default R5CW801V8HB), ANDROID_HOME,
# OUT_DIR (default /tmp/entropia-ml/device), SKIP_CLEANUP=1.
#
# HARD RULES: only the plugin's instrumentation test package
# (app.tauri.capture.test) is installed/touched; com.entropia.app is
# never installed, uninstalled, cleared or run-as'd. Photos go only to
# the test package's dirs and are deleted afterwards.
set -euo pipefail

ADB="${ADB:-$HOME/Android/Sdk/platform-tools/adb}"
SERIAL="${ANDROID_SERIAL:-R5CW801V8HB}"
export ANDROID_SERIAL="$SERIAL"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
MODELS_DIR="/tmp/entropia-ml/models"
PHOTOS_SRC="/tmp/entropia-ml/real/files/photos"
OUT_DIR="${OUT_DIR:-/tmp/entropia-ml/device}"
TESTPKG="app.tauri.capture.test"
RUNNER="$TESTPKG/androidx.test.runner.AndroidJUnitRunner"
EXT="/sdcard/Android/data/$TESTPKG/files"
INT="/data/data/$TESTPKG/files"

adb() { "$ADB" -s "$SERIAL" "$@"; }
ras() { adb shell "run-as $TESTPKG $1"; }

APK="plugins/tauri-plugin-capture/android/build/outputs/apk/androidTest/debug/tauri-plugin-capture-debug-androidTest.apk"
[ -f "$APK" ] || { echo "test APK not found; build it first (assembleDebugAndroidTest)"; exit 1; }
echo "== test APK: $APK"

echo "== installing $TESTPKG (test package only)"
adb install -r -t "$APK" | tail -1
adb shell pm list packages | grep "$TESTPKG" || { echo "install failed"; exit 1; }

echo "== staging: push to external, then run-as copy to internal files dir"
adb shell "mkdir -p $EXT/stage/models $EXT/stage/photos"
for m in "pp-lcnet-doc-ori/inference.onnx" "docquadnet-256/docquadnet256_trained_opset17.ort" \
         "pp-ocrv6-tiny-det/inference.onnx" "pp-ocrv6-tiny-rec/inference.onnx" \
         "uvdoc/inference.onnx" "silero-vad-v5/silero_vad.onnx"; do
  adb push "$MODELS_DIR/$m" "$EXT/stage/models/$(echo "$m" | tr '/' '_')" >/dev/null
done
count=0
for f in "$PHOTOS_SRC"/doc-*.jpg "$PHOTOS_SRC"/photo-*.jpg; do
  [ -f "$f" ] || continue
  adb push "$f" "$EXT/stage/photos/$(basename "$f")" >/dev/null
  count=$((count + 1))
done
echo "-- staged $count photos + 6 models"
ras "mkdir -p $INT/models/pp-lcnet-doc-ori $INT/models/docquadnet-256 $INT/models/pp-ocrv6-tiny-det $INT/models/pp-ocrv6-tiny-rec $INT/models/uvdoc $INT/models/silero-vad-v5 $INT/photos"
ras "cp $EXT/stage/models/pp-lcnet-doc-ori_inference.onnx $INT/models/pp-lcnet-doc-ori/inference.onnx"
ras "cp $EXT/stage/models/docquadnet-256_docquadnet256_trained_opset17.ort $INT/models/docquadnet-256/docquadnet256_trained_opset17.ort"
ras "cp $EXT/stage/models/pp-ocrv6-tiny-det_inference.onnx $INT/models/pp-ocrv6-tiny-det/inference.onnx"
ras "cp $EXT/stage/models/pp-ocrv6-tiny-rec_inference.onnx $INT/models/pp-ocrv6-tiny-rec/inference.onnx"
ras "cp $EXT/stage/models/uvdoc_inference.onnx $INT/models/uvdoc/inference.onnx"
ras "cp $EXT/stage/models/silero-vad-v5_silero_vad.onnx $INT/models/silero-vad-v5/silero_vad.onnx"
ras "cp $EXT/stage/photos/*.jpg $INT/photos/"
ras "ls -la $INT/models/pp-lcnet-doc-ori/ | head -4; ls $INT/photos/ | wc -l"

echo "== clearing old logcat, running instrumented benchmark (takes several minutes)"
adb logcat -c
adb shell am instrument -w -r \
  -e modelsDir "$INT/models" -e photosDir "$INT/photos" \
  "$RUNNER" 2>&1 | tail -8

mkdir -p "$OUT_DIR"
echo "== pulling results (internal via run-as first, external as fallback)"
adb shell "run-as $TESTPKG cat $INT/ml-bench/results.json" > "$OUT_DIR/results.json" \
  || adb pull "$EXT/ml-bench/results.json" "$OUT_DIR/results.json"
adb shell "run-as $TESTPKG cat $INT/ml-bench/results.md" > "$OUT_DIR/results.md" \
  || adb pull "$EXT/ml-bench/results.md" "$OUT_DIR/results.md" || true
adb logcat -d > "$OUT_DIR/logcat.txt" || true
grep -h "EntropiaMlBench" "$OUT_DIR/logcat.txt" > "$OUT_DIR/logcat-bench.txt" || true
ls -la "$OUT_DIR/"

if [ "${SKIP_CLEANUP:-0}" = "1" ]; then
  echo "== SKIP_CLEANUP=1: APK + staged files left on the phone"
else
  echo "== cleanup: remove staged + internal files, uninstall test package"
  adb shell "rm -rf $EXT/stage $EXT/models $EXT/photos $EXT/ml-bench" || true
  ras "rm -rf $INT/models $INT/photos $INT/ml-bench" || true
  adb shell "rm -rf /data/local/tmp/entropia-ml /data/local/tmp/entropia-probe" || true
  adb uninstall "$TESTPKG" || true
  echo "-- cleanup done"
fi
echo done
