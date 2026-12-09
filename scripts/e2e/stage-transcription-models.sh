#!/usr/bin/env bash
# Stage the four transcription models for flow 12_transcription_models.
#
# Why staging, not run-as: the E2E APK is the release build (not
# debuggable), so `run-as com.entropia.app` cannot write the ModelStore
# (`no_backup/models/<id>/<version>/<name>` + `<name>.verified`). Instead
# this script pushes the nine catalog files to /sdcard/Download with
# their exact catalog names and flow 12 installs them through the app's
# own «Instalar desde archivo» picker — the real install path (size AND
# sha256 verified, WeSpeaker smoke check included).
#
# Sources (pinned to ModelCatalog, T1/T5 revisions):
#   /tmp/entropia-ml/asr/models/moonshine-streaming-tiny-es/* (6 files)
#   /tmp/entropia-ml/models/silero-vad-v5/silero_vad.onnx
#   /tmp/entropia-ml/asr/models/sherpa-onnx-pyannote-segmentation-3-0/model.onnx
#   /tmp/entropia-ml/asr/models/wespeaker_en_voxceleb_resnet34.onnx
#
# Exit 0 when every file is staged, 1 with a clear message otherwise
# (the harness skips flow 12 then; the suite stays green).

set -u -o pipefail

SERIAL="${ANDROID_SERIAL:-emulator-5554}"

# HARD SAFETY RULE: never touch a physical device.
case "$SERIAL" in
  emulator-*) ;;
  *) echo "stage-transcription-models: refusing non-emulator serial: $SERIAL" >&2; exit 1 ;;
esac

MOON=/tmp/entropia-ml/asr/models/moonshine-streaming-tiny-es
VAD=/tmp/entropia-ml/models/silero-vad-v5
SEG=/tmp/entropia-ml/asr/models/sherpa-onnx-pyannote-segmentation-3-0
WES=/tmp/entropia-ml/asr/models

# src_path expected_sha256 (dest name is the basename).
check_and_push() {
  src="$1"; sha="$2"
  [ -f "$src" ] || { echo "stage-transcription-models: missing source: $src" >&2; return 1; }
  got="$(sha256sum "$src" | awk '{print $1}')"
  [ "$got" = "$sha" ] || {
    echo "stage-transcription-models: sha256 mismatch for $src" >&2
    echo "  expected: $sha" >&2
    echo "  got:      $got" >&2
    return 1
  }
  adb -s "$SERIAL" push "$src" "/sdcard/Download/$(basename "$src")" || {
    echo "stage-transcription-models: adb push failed for $src" >&2
    return 1
  }
}

check_and_push "$MOON/frontend.onnx" \
  7c4841836f757f9fb599aa3883e280412b8da369ceb4f6eb8f339c438fdf4352 || exit 1
check_and_push "$MOON/encoder_int8.onnx" \
  2704f7f16da468185770a3b597f4c1160e10b0ec99012aaae7efdb1798a7d22c || exit 1
check_and_push "$MOON/adapter_int8.onnx" \
  4452db64e64a3f40fd57d82733a972b677dbeaccc20ca57a7df56957d1c6efbe || exit 1
check_and_push "$MOON/cross_kv_int8.onnx" \
  31d060c8959fce3d4c5f052ac3594e57c172869eb1175d6abeb93d5298f78ea2 || exit 1
check_and_push "$MOON/decoder_kv_int8.onnx" \
  1f29a09e63982fe3f730db0a29c24b18428e9b58efacb3df90c6bf061c85ece6 || exit 1
check_and_push "$MOON/tokenizer.json" \
  e8dae7af9c2b6e5a1f413819db1eb70837ff4cf53b5a482a37f2ffc608b8b977 || exit 1
check_and_push "$VAD/silero_vad.onnx" \
  6b99cbfd39246b6706f98ec13c7c50c6b299181f2474fa05cbc8046acc274396 || exit 1
check_and_push "$SEG/model.onnx" \
  220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079 || exit 1
check_and_push "$WES/wespeaker_en_voxceleb_resnet34.onnx" \
  6928c40c3b5c695352998c261cb6f2250c4e52a991e324c0f63c2e10fe7c31f8 || exit 1

echo "stage-transcription-models: 9 files staged on $SERIAL"
