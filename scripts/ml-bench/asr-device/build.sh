#!/bin/bash
# T4/S3: cross-compile moonshine-runner for Android arm64 with the NDK
# already installed for the app build (~/Android/Sdk/ndk).
# Only host paths; no device access. Output: build/moonshine-runner.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

NDK="${ANDROID_NDK_HOME:-$HOME/Android/Sdk/ndk/29.0.14206865}"
CXX="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android24-clang++"
if [ ! -x "$CXX" ]; then
  echo "NDK clang++ not found: $CXX" >&2
  echo "Set ANDROID_NDK_HOME to a valid NDK root." >&2
  exit 1
fi

# Official ORT 1.32.0 Android headers+lib (same ORT version as desktop bench).
# Resolved from the Gradle cache; override with ORT_ANDROID_DIR if needed.
ORT_DIR="${ORT_ANDROID_DIR:-$(find "$HOME/.gradle" -path '*transformed/onnxruntime-android-1.32.0' -type d 2>/dev/null | head -n 1)}"
if [ -z "${ORT_DIR:-}" ] || [ ! -f "$ORT_DIR/headers/onnxruntime_c_api.h" ]; then
  ORT_DIR="/tmp/entropia-ml/aar/x"
fi
if [ ! -f "$ORT_DIR/headers/onnxruntime_c_api.h" ]; then
  echo "ORT Android headers not found in $ORT_DIR" >&2
  exit 1
fi
ORT_LIB="$ORT_DIR/jni/arm64-v8a/libonnxruntime.so"
if [ ! -f "$ORT_LIB" ]; then
  echo "ORT Android arm64 lib not found: $ORT_LIB" >&2
  exit 1
fi
echo "NDK: $CXX"
echo "ORT: $ORT_DIR"

mkdir -p "$HERE/build"
# -static-libstdc++ so the binary needs no libc++_shared.so at runtime
# (only libc/libm/libdl/liblog, all present on the phone).
"$CXX" -O2 -std=c++17 \
  -I"$ORT_DIR/headers" \
  "$HERE/src/moonshine_runner.cpp" \
  -L"$(dirname "$ORT_LIB")" -lonnxruntime \
  -static-libstdc++ -llog -landroid \
  -o "$HERE/build/moonshine-runner"
echo "built: $HERE/build/moonshine-runner"
ls -lh "$HERE/build/moonshine-runner"
readelf -d "$HERE/build/moonshine-runner" | grep -i needed || true
if readelf -d "$HERE/build/moonshine-runner" | grep -q 'libc++_shared'; then
  echo "ERROR: binary still needs libc++_shared.so" >&2
  exit 1
fi
