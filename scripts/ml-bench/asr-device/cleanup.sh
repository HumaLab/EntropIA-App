#!/bin/bash
# T4/S3: remove the whole measurement folder from the phone and verify.
# This is the last step; report its output in the final answer.
set -euo pipefail
SERIAL="${SERIAL:-R5CW801V8HB}"
D=/data/local/tmp/entropia-asr
adb -s "$SERIAL" shell "rm -rf $D; ls $D 2>&1; echo "---"; ls /data/local/tmp/ 2>&1"
