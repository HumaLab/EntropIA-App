#!/bin/bash
# Crop-check device run (T8): installs ONLY the instrumentation test package
# (app.tauri.capture.test), stages the 2 models + capturas_eval/field50_eval
# PNGs into its INTERNAL files dir via run-as, runs MlDeviceCropTest at
# crop levels 1/3/5, pulls crop-check JSONs, then removes everything staged
# and uninstalls the test package.
#
# Usage (repo root): bash scripts/crop-check/run_device.sh
# Env: ADB, ANDROID_SERIAL (default R5CW801V8HB), OUT_DIR
# (default /tmp/entropia-ml/crop-check/device), SKIP_CLEANUP=1 to keep.
#
# HARD RULES: only the plugin's instrumentation test package is
# installed/touched; com.entropia.app is never installed, uninstalled,
# cleared or run-as'd. PNGs go only to the test package's dirs. Cleanup
# removes only what this script staged (the $EXT/stage push dir and the
# $INT models/capturas/field50 dirs plus the $INT/crop-check test output);
# shared roots such as /data/local/tmp are never touched.
set -euo pipefail

ADB="${ADB:-$HOME/Android/Sdk/platform-tools/adb}"
SERIAL="${ANDROID_SERIAL:-R5CW801V8HB}"
export ANDROID_SERIAL="$SERIAL"
MODELS_DIR="/tmp/entropia-ml/models"
CAPTURAS_SRC="/tmp/entropia-ml/capturas_eval/images"
FIELD50_SRC="/tmp/entropia-ml/field50_eval/images"
OUT_DIR="${OUT_DIR:-/tmp/entropia-ml/crop-check/device}"
TESTPKG="app.tauri.capture.test"
RUNNER="$TESTPKG/androidx.test.runner.AndroidJUnitRunner"
EXT="/sdcard/Android/data/$TESTPKG/files"
INT="/data/data/$TESTPKG/files"

adb() { "$ADB" -s "$SERIAL" "$@"; }
ras() { adb shell "run-as $TESTPKG $1"; }

# Cleanup runs on every exit (trap): an instrument failure still pulls
# artifacts (below) and still cleans up here. Only what this script
# staged is removed, all inside the test package dirs.
cleanup() {
  if [ "${SKIP_CLEANUP:-0}" = "1" ]; then
    echo "== SKIP_CLEANUP=1: APK + staged files left on the phone"
    return
  fi
  echo "== cleanup: remove staged dirs + test output, uninstall test package"
  adb shell "rm -rf $EXT/stage" || true
  ras "rm -rf $INT/models $INT/capturas $INT/field50 $INT/crop-check" || true
  adb uninstall "$TESTPKG" || true
  echo "-- cleanup done"
}
trap cleanup EXIT

APK="plugins/tauri-plugin-capture/android/build/outputs/apk/androidTest/debug/tauri-plugin-capture-debug-androidTest.apk"
[ -f "$APK" ] || { echo "test APK missing; build it first (assembleDebugAndroidTest)"; exit 1; }
echo "== test APK: $APK"

mkdir -p "$OUT_DIR"

echo "== installing $TESTPKG (test package only)"
adb install -r -t "$APK" | tail -1
adb shell pm list packages | grep "$TESTPKG" || { echo "install failed"; exit 1; }

echo "== staging: push to external, then run-as copy to internal files dir"
adb shell "mkdir -p $EXT/stage/models $EXT/stage/capturas $EXT/stage/field50"
adb push "$MODELS_DIR/pp-lcnet-doc-ori/inference.onnx" "$EXT/stage/models/pp-lcnet-doc-ori_inference.onnx" >/dev/null
adb push "$MODELS_DIR/docquadnet-256/docquadnet256_trained_opset17.ort" "$EXT/stage/models/docquadnet-256_inference.ort" >/dev/null
ncap=0; for f in "$CAPTURAS_SRC"/*.png; do [ -f "$f" ] || continue; adb push "$f" "$EXT/stage/capturas/$(basename "$f")" >/dev/null; ncap=$((ncap+1)); done
nf50=0; for f in "$FIELD50_SRC"/*.png; do [ -f "$f" ] || continue; adb push "$f" "$EXT/stage/field50/$(basename "$f")" >/dev/null; nf50=$((nf50+1)); done
echo "-- staged $ncap capturas + $nf50 field50 + 2 models"
ras "mkdir -p $INT/models/pp-lcnet-doc-ori $INT/models/docquadnet-256 $INT/capturas $INT/field50"
ras "cp $EXT/stage/models/pp-lcnet-doc-ori_inference.onnx $INT/models/pp-lcnet-doc-ori/inference.onnx"
ras "cp $EXT/stage/models/docquadnet-256_inference.ort $INT/models/docquadnet-256/docquadnet256_trained_opset17.ort"
ras "cp $EXT/stage/capturas/*.png $INT/capturas/"
ras "cp $EXT/stage/field50/*.png $INT/field50/"
echo "== verifying staged counts (both ls run under run-as)"
staged_cap=$(adb shell "run-as $TESTPKG ls $INT/capturas/" 2>/dev/null | tr -d '\r' | grep -c '\.png$' || true)
staged_f50=$(adb shell "run-as $TESTPKG ls $INT/field50/" 2>/dev/null | tr -d '\r' | grep -c '\.png$' || true)
echo "-- internal: $staged_cap capturas + $staged_f50 field50 (pushed $ncap + $nf50)"
[ "$staged_cap" -eq "$ncap" ] || { echo "staged capturas mismatch: $staged_cap != $ncap"; exit 1; }
[ "$staged_f50" -eq "$nf50" ] || { echo "staged field50 mismatch: $staged_f50 != $nf50"; exit 1; }

echo "== clearing old logcat, running MlDeviceCropTest (several minutes)"
adb logcat -c
# The instrument step may fail: capture the status without tripping
# `set -e` so artifacts are still pulled and the trap still cleans up.
set +e
adb shell am instrument -w -r \
  -e modelsDir "$INT/models" -e capturasDir "$INT/capturas" -e field50Dir "$INT/field50" \
  -e class "app.tauri.capture.MlDeviceCropTest" \
  "$RUNNER" > "$OUT_DIR/instrument.log" 2>&1
INSTR_STATUS=$?
set -e
tail -8 "$OUT_DIR/instrument.log" || true
FAILED=0
if [ "$INSTR_STATUS" -ne 0 ]; then
  echo "!! instrument failed (status $INSTR_STATUS); still pulling artifacts"
  FAILED=1
fi

echo "== pulling crop-check JSONs (internal via run-as)"
adb shell "run-as $TESTPKG ls $INT/crop-check/" || true
for d in capturas_eval_L1 capturas_eval_L3 capturas_eval_L5 field50_eval_L1 field50_eval_L3 field50_eval_L5; do
  mkdir -p "$OUT_DIR/$d"
  adb shell "run-as $TESTPKG ls $INT/crop-check/$d/" 2>/dev/null | tr -d '\r' | while read -r j; do
    [ -n "$j" ] || continue
    adb shell "run-as $TESTPKG cat $INT/crop-check/$d/$j" > "$OUT_DIR/$d/$j" || true
  done
done
adb shell "run-as $TESTPKG cat $INT/crop-check/summary.json" > "$OUT_DIR/summary.json" || true
adb logcat -d > "$OUT_DIR/logcat.txt" || true
ls -R "$OUT_DIR" | head -n 30
find "$OUT_DIR" -name "*.json" | wc -l

if [ "$FAILED" -ne 0 ]; then
  echo "!! device run failed (instrument status $INSTR_STATUS); artifacts pulled, cleaning up"
  exit "$INSTR_STATUS"
fi
echo done
