#!/usr/bin/env bash
# End-to-end regression runner: boot the emulator (headless when needed),
# install the x86_64 APK, and run the Maestro suite in e2e/maestro/flows.
# Screenshots land in the output dir (the suite runs with cwd=OUT).
# Exit code is non-zero when any flow fails. Needs: adb, emulator, maestro.

usage() {
  cat <<'EOF'
Usage:
  scripts/e2e/android-e2e.sh [--apk PATH|--build] [--serial S]
                              [--out DIR] [--include-tags TAGS] [--skip-install]

  --apk PATH        use this APK (default: /tmp/entropia-ml/e2e/entropia-x86_64.apk)
  --build           build it first (pnpm tauri android build --target x86_64 --apk)
  --serial S        emulator serial (default emulator-5554; non-emulator
                    serials are REFUSED so a physical phone is never touched)
  --out DIR         output dir for screenshots/junit/logcat
                    (default e2e/.out/run-<timestamp>)
  --include-tags T  run only flows whose `tags:` header lists one of TAGS
                    (comma-separated; the filter runs script-side in order)
  --skip-install    reuse the installed app as-is
EOF
}

set -u -o pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SERIAL="${ANDROID_SERIAL:-emulator-5554}"
APK="/tmp/entropia-ml/e2e/entropia-x86_64.apk"
BUILD=0
SKIP_INSTALL=0
OUT=""
TAGS=""
AVD="EntropIA_E2E_API35"

while [ $# -gt 0 ]; do
  case "$1" in
    --apk) APK="$2"; shift 2 ;;
    --build) BUILD=1; shift ;;
    --serial) SERIAL="$2"; shift 2 ;;
    --out) OUT="$2"; shift 2 ;;
    --include-tags) TAGS="$2"; shift 2 ;;
    --skip-install) SKIP_INSTALL=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown arg: $1" >&2; exit 2 ;;
  esac
done

# HARD SAFETY RULE: never touch a physical device.
case "$SERIAL" in
  emulator-*) ;;
  *) echo "refusing non-emulator serial: $SERIAL" >&2; exit 2 ;;
esac

for cmd in adb maestro python3; do
  command -v "$cmd" >/dev/null || { echo "missing: $cmd" >&2; exit 2; }
done

if [ -z "$OUT" ]; then
  OUT="$REPO/e2e/.out/run-$(date +%Y%m%d-%H%M%S)"
fi
mkdir -p "$OUT"

export MAESTRO_CLI_NO_ANALYTICS=1
export MAESTRO_CLI_NO_UPDATE_NOTIFICATION=1

# Convention: in pipelines use `grep ... >/dev/null`, never `grep -q`.
# Under pipefail, -q exits early and the writer dies with SIGPIPE (141),
# turning a successful match into a failure. Do not "tidy" these back.

# 1. Optional build (documented project command, run as written).
if [ "$BUILD" -eq 1 ]; then
  echo "== building x86_64 APK =="
  # The Android release lint crashes on Java 17: build with JDK 21
  # (JAVA21_HOME, else the newest ~/.jdks/jdk-21*).
  if ! java -version 2>&1 | grep -E 'version "(2[1-9]|[3-9][0-9])' >/dev/null; then
    J21="${JAVA21_HOME:-$(ls -d "$HOME"/.jdks/jdk-21* 2>/dev/null | sort -V | tail -1)}"
    [ -n "$J21" ] && [ -x "$J21/bin/java" ] || { echo "JDK 21 required for --build (set JAVA21_HOME)" >&2; exit 2; }
    export JAVA_HOME="$J21" PATH="$J21/bin:$PATH"
  fi
  # A failed build must never fall back to an APK left by an earlier build:
  # stop on a non-zero build. When nothing changed, Gradle legitimately
  # leaves the up-to-date APK in place, so only check it exists for x86_64.
  (cd "$REPO/apps/mobile" && pnpm tauri android build --target x86_64 --apk) >"$OUT/build.log" 2>&1 \
    || { tail -20 "$OUT/build.log" >&2; echo "build failed (log: $OUT/build.log)" >&2; exit 1; }
  APK="$REPO/apps/mobile/src-tauri/gen/android/app/build/outputs/apk/universal/release/app-universal-release.apk"
  # grep without -q reads the whole listing: under pipefail, -q would SIGPIPE unzip.
  [ -f "$APK" ] && unzip -Z1 "$APK" 2>/dev/null | grep 'lib/x86_64/' >/dev/null \
    || { echo "build did not produce an x86_64 APK: $APK" >&2; exit 1; }
  echo "built: $APK"
fi

# 2. Boot the AVD headless when the serial is not already up.
booted() {
  adb devices 2>/dev/null | grep "^${SERIAL}[[:space:]]*device$" >/dev/null &&
    [ "$(adb -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]
}
if booted; then
  echo "== reusing running $SERIAL =="
else
  echo "== booting $AVD headless =="
  command -v emulator >/dev/null || { echo "missing: emulator" >&2; exit 2; }
  emulator -list-avds 2>/dev/null | grep -x "$AVD" >/dev/null || { echo "no such AVD: $AVD" >&2; exit 2; }
  nohup emulator -avd "$AVD" -no-window -no-audio -no-snapshot-save \
    -no-boot-anim -camera-back virtualscene >"$OUT/emulator.log" 2>&1 &
  echo "emulator pid: $!"
  deadline=$((SECONDS + 420))
  until booted; do
    [ $SECONDS -ge $deadline ] && { echo "emulator did not boot" >&2; exit 1; }
    sleep 10
  done
  echo "== $SERIAL booted =="
fi

# 3. Install (or reuse) the app.
if [ "$SKIP_INSTALL" -eq 0 ]; then
  [ -f "$APK" ] || { echo "no such APK: $APK (pass --apk or --build)" >&2; exit 1; }
  echo "== installing $APK =="
  adb -s "$SERIAL" install -r "$APK" || exit 1
else
  echo "== skipping install =="
fi
adb -s "$SERIAL" shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r' | sed 's/^/api: /'
adb -s "$SERIAL" logcat -c

# 4. agent-device and Maestro cannot share the device: close any session.
# Prefer agent-device from PATH; fall back to the newest toolchain copy.
AGENT_DEVICE="$(command -v agent-device 2>/dev/null || true)"
if [ -z "$AGENT_DEVICE" ]; then
  # Newest executable toolchain copy wins (version sort, like the JDK
  # lookup above: the glob itself expands lexicographically, not by
  # version). A broken newest copy falls back to the next executable one.
  while IFS= read -r cand; do
    [ -x "$cand" ] && AGENT_DEVICE="$cand"
  done < <(ls -d "$HOME"/.local/share/gentle-shell-gpui/toolchain/devices/agent-device-*/node_modules/.bin/agent-device 2>/dev/null | sort -V)
fi
if [ -n "$AGENT_DEVICE" ] && [ -x "$AGENT_DEVICE" ]; then
  echo "== closing agent-device sessions =="
  "$AGENT_DEVICE" --platform android --serial "$SERIAL" close >/dev/null 2>&1 || true
else
  echo "warning: agent-device not found; skipping session close" >&2
fi

# 5. Run the suite sequentially in config.yaml order. One Maestro invocation
# per flow: this keeps flow order deterministic, isolates failures, and
# gives per-flow junit. (--include-tags keeps only flows whose `tags:`
# header lists one of the requested tags.)
mkdir -p "$OUT/junit" "$OUT/debug"
ORDER_TEXT="$(python3 - "$REPO/e2e/maestro/config.yaml" <<'PY'
import re, sys
in_order = False
seen_order = False
flows = []
for line in open(sys.argv[1]):
    if re.match(r'^order:\s*$', line):
        in_order = True
        seen_order = True
        continue
    if in_order:
        if re.match(r'\s*(?:#|$)', line):
            continue
        m = re.match(r'\s*-\s*(\S+)', line)
        if m:
            flows.append(m.group(1))
        else:
            break
if not seen_order:
    sys.exit('e2e/maestro/config.yaml has no order: section')
if not flows:
    sys.exit('e2e/maestro/config.yaml lists no flows')
print('\n'.join(flows))
PY
)" || { echo "could not read the flow order from e2e/maestro/config.yaml" >&2; exit 2; }
mapfile -t ORDER <<< "$ORDER_TEXT"
[ -n "${ORDER[0]:-}" ] || { echo "e2e/maestro/config.yaml lists no flows" >&2; exit 2; }
PASS=0; FAIL=0; FAILED_FLOWS=()
: >"$OUT/summary.txt"
for rel in "${ORDER[@]}"; do
  flow="$REPO/e2e/maestro/$rel"
  name="$(basename "$rel" .yaml)"
  if [ -n "$TAGS" ]; then
    ftags=$(sed -n '/^tags:/,/^---/p' "$flow" | grep -oE '^\s+- [A-Za-z0-9_.-]+' | awk '{print $2}' | paste -sd, -)
    match=0
    IFS=',' read -ra want <<< "$TAGS"
    for w in "${want[@]}"; do
      case ",$ftags," in *",$w,"*) match=1 ;; esac
    done
    if [ "$match" -eq 0 ]; then echo "SKIP $name (tags: $ftags)" | tee -a "$OUT/summary.txt"; continue; fi
  fi
  # Flow 12 installs the transcription models through the picker from
  # files staged on /sdcard/Download. Without the /tmp/entropia-ml
  # sources there is nothing to install: skip with a clear message and
  # keep the suite green (flow 11 already covers the no-models path).
  if [ "$name" = "12_transcription_models" ]; then
    echo "== staging transcription models for $name ==" | tee -a "$OUT/summary.txt"
    if ! ANDROID_SERIAL="$SERIAL" "$REPO/scripts/e2e/stage-transcription-models.sh" >"$OUT/stage-models.log" 2>&1; then
      tail -5 "$OUT/stage-models.log" | tee -a "$OUT/summary.txt"
      echo "SKIP $name (transcription models unavailable; see $OUT/stage-models.log)" | tee -a "$OUT/summary.txt"
      continue
    fi
    cat "$OUT/stage-models.log" | tee -a "$OUT/summary.txt"
  fi
  echo "== flow $name ==" | tee -a "$OUT/summary.txt"
  start=$SECONDS
  # Screenshots land in Maestro's debug output; copy them flat into OUT.
  (cd "$OUT" && maestro test "$flow" --device "$SERIAL" \
    -e ENTROPIA_E2E_EMULATOR_GUARD=1 \
    --format junit --output "$OUT/junit/$name.xml" \
    --debug-output "$OUT/debug/$name" >"$OUT/debug/$name.log" 2>&1)
  st=$?
  dur=$((SECONDS - start))
  find "$OUT/debug/$name" -path '*takeScreenshot*' -name '*.png' \
    -exec cp -n {} "$OUT/" \; 2>/dev/null || true
  if [ "$st" -eq 0 ]; then
    PASS=$((PASS + 1)); echo "PASS ${dur}s $name" | tee -a "$OUT/summary.txt"
  else
    FAIL=$((FAIL + 1)); FAILED_FLOWS+=("$name")
    echo "FAIL ${dur}s $name (see $OUT/debug/$name)" | tee -a "$OUT/summary.txt"
  fi
done

# 6. Collect logcat + final summary.
adb -s "$SERIAL" logcat -d >"$OUT/logcat.txt" 2>/dev/null || true
echo "== results: $PASS passed, $FAIL failed ==" | tee -a "$OUT/summary.txt"
[ "$FAIL" -gt 0 ] && echo "failed: ${FAILED_FLOWS[*]}" | tee -a "$OUT/summary.txt"

echo "out: $OUT"
# Zero flows run (e.g. a mistyped tag) is a failure, never a green gate.
if [ $((PASS + FAIL)) -eq 0 ]; then
  echo "no flow ran${TAGS:+ for tags: $TAGS}" | tee -a "$OUT/summary.txt" >&2
  exit 1
fi
[ "$FAIL" -eq 0 ]
