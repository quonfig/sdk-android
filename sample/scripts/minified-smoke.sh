#!/usr/bin/env bash
# Runs the minified (R8) sample release build on a booted emulator or device and
# waits for its self-check (plan section 11: the SDK needs no consumer keep rules).
#
#   ./gradlew :sample:assembleRelease && sample/scripts/minified-smoke.sh
#
# The app runs in fixture mode (its in-process server), so no key or network is
# needed. Exit 0 on "SELF-CHECK PASS", 1 on a FAIL line, a crash or a timeout.
set -euo pipefail

cd "$(dirname "$0")/../.."
APK="${1:-sample/build/outputs/apk/release/sample-release.apk}"
PKG=com.quonfig.sample
TAG=QuonfigSample
TIMEOUT_SECONDS="${SMOKE_TIMEOUT_SECONDS:-90}"

[ -f "$APK" ] || { echo "missing $APK; run ./gradlew :sample:assembleRelease"; exit 1; }

adb wait-for-device
# Clear every buffer (crash included) so a crash from an earlier run on this
# emulator is not reported as ours.
adb logcat -b all -c
adb uninstall "$PKG" >/dev/null 2>&1 || true
adb install -r "$APK"
adb shell am start -W -n "$PKG/.MainActivity" --ez selfCheck true

dump() {
  echo "---- logcat (sample, SDK, crashes) ----"
  adb logcat -d -s "$TAG:*" "Quonfig:*" "AndroidRuntime:E" || true
}

for _ in $(seq 1 "$TIMEOUT_SECONDS"); do
  log="$(adb logcat -d -s "$TAG:*")"
  if grep -q "SELF-CHECK PASS" <<<"$log"; then
    grep "SELF-CHECK" <<<"$log"
    echo "minified sample: PASS"
    exit 0
  fi
  if grep -q "SELF-CHECK FAIL" <<<"$log"; then
    dump
    echo "minified sample: FAIL"
    exit 1
  fi
  # Capture first: `adb | grep -q` under pipefail can SIGPIPE adb and miss the crash.
  crash="$(adb logcat -d -b crash)"
  if grep -q "$PKG" <<<"$crash"; then
    echo "$crash"
    dump
    echo "minified sample: CRASHED"
    exit 1
  fi
  sleep 1
done

dump
echo "minified sample: no self-check result after ${TIMEOUT_SECONDS}s"
exit 1
