#!/usr/bin/env bash
# Build a reduced ONNX Runtime for Android that only contains the operators
# used by EntropIA's candidate models (phase 0 size proof; see
# docs/research/2026-11-modelos-neuronales-locales.md).
#
# Usage: build_ort_minimal.sh <work_dir> <models_dir> [abi]
#   work_dir    scratch directory (ORT sources and build output live here)
#   models_dir  output of fetch_models.py
#   abi         arm64-v8a (default) | armeabi-v7a | x86_64 | x86
#
# Requires ANDROID_HOME with an NDK, cmake, ninja, python3 with onnxruntime+onnx.
set -euo pipefail

WORK=$(realpath "$1"); MODELS=$(realpath "$2"); ABI=${3:-arm64-v8a}
ORT_VERSION=${ORT_VERSION:-v1.32.0}
PY=${PYTHON:-python3}
ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk}
NDK=${ANDROID_NDK:-$(ls -d "$ANDROID_HOME"/ndk/* | sort -V | tail -1)}

mkdir -p "$WORK/ort-models"
# 1. Models in ORT format + the merged operator list.
for m in pp-lcnet-doc-ori pp-lcnet-textline-ori pp-ocrv6-tiny-det pp-ocrv6-tiny-rec uvdoc; do
  cp "$MODELS/$m/inference.onnx" "$WORK/ort-models/$m.onnx"
done
cp "$MODELS/silero-vad-v5/silero_vad.onnx" "$WORK/ort-models/silero-vad-v5.onnx"
"$PY" -I -m onnxruntime.tools.convert_onnx_models_to_ort "$WORK/ort-models" \
  --optimization_style Fixed --output_dir "$WORK/ort-models/out" >/dev/null
cp "$MODELS/docquadnet-256/docquadnet256_trained_opset17.ort" "$WORK/ort-models/out/docquadnet-256.ort"
CONFIG="$WORK/ort-models/out/required_operators.config"
# DocQuad ships its own operator list: merge it.
cat "$MODELS/docquadnet-256/docquadnet256_trained_opset17.required_operators.config" >> "$CONFIG"

# 2. ORT sources, pinned.
if [ ! -d "$WORK/onnxruntime" ]; then
  git clone --depth 1 --branch "$ORT_VERSION" --recurse-submodules --shallow-submodules \
    https://github.com/microsoft/onnxruntime "$WORK/onnxruntime"
fi

# 3. Reduced build: minimal (ORT format only), only our operators, Java bindings.
cd "$WORK/onnxruntime"
"$PY" tools/ci_build/build.py \
  --build_dir "$WORK/build-$ABI" --config MinSizeRel --update --build --parallel \
  --android --android_sdk_path "$ANDROID_HOME" --android_ndk_path "$NDK" \
  --android_abi "$ABI" --android_api 24 \
  --minimal_build extended --disable_ml_ops \
  --include_ops_by_config "$CONFIG" --enable_reduced_operator_type_support \
  --build_java --build_shared_lib --skip_tests --cmake_generator Ninja 2>&1 | tail -20 || true

find "$WORK/build-$ABI/MinSizeRel" -maxdepth 1 -name 'lib*.so' -exec ls -l {} \;
