#!/bin/bash
# T8 S8: report lib/arm64-v8a/*.so sizes (compressed + uncompressed) of an
# existing APK without rebuilding it. Usage:
#   bash scripts/ml-bench/device/apk_size.sh <apk> [abi]
set -euo pipefail
APK="${1:?apk path required}"
ABI="${2:-arm64-v8a}"
echo ""
echo "## 5. APK native size ($ABI, $(basename "$APK"))"
echo ""
echo "\`| unzip -lv\` Size = compressed bytes on disk; Length = uncompressed."
echo ""
echo "| lib | compressed B | uncompressed B |"
echo "|---|---|---|"
unzip -lv "$APK" "lib/$ABI/*.so" | awk '/\.so$/ {print "| " $NF " | " $3 " | " $1 " |"}'
echo ""
echo "- APK total bytes: $(stat -c%s "$APK")"
echo "- arm64 ORT note: libonnxruntime.so dominates; compare with the 36,307,784 B"
echo "  installed arm64 .so quoted in docs/research/2026-11-modelos-neuronales-locales.md section 2."
