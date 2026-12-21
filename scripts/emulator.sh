#!/bin/sh
# Shared AVD boot, smoke-install, launch, logcat check, and cleanup helper for retespice_apk.
#
# Usage:
#   sh scripts/emulator.sh <avd-name> [apk-path] [screenshot-out.png]

set -e

ROOT=$(cd "$(dirname "$0")/.." && pwd)
. "$ROOT/scripts/env.sh"
require_sdk

AVD_NAME="${1:-}"
[ -n "$AVD_NAME" ] || fail "usage: scripts/emulator.sh <avd-name> [apk-path] [screenshot-out.png]"

APK_PATH="${2:-}"
if [ -z "$APK_PATH" ]; then
    APK_PATH=$(ls -t "$ROOT"/dist/*.apk 2>/dev/null | grep -v -- '-unsigned\.apk$' | head -1)
fi
[ -n "$APK_PATH" ] && [ -f "$APK_PATH" ] || fail "APK not found; run sh scripts/build.sh first"

SHOT_PATH="${3:-}"
ADB="$ANDROID_SDK_ROOT/platform-tools/adb"
EMULATOR="$ANDROID_SDK_ROOT/emulator/emulator"
[ -x "$EMULATOR" ] || fail "emulator binary not installed"

ANDROID_HOME="$ANDROID_SDK_ROOT"
: "${ANDROID_AVD_HOME:=$HOME/.android/avd}"
export ANDROID_HOME ANDROID_SDK_ROOT ANDROID_AVD_HOME

LOG="$ROOT/build/emulator-$AVD_NAME.log"
mkdir -p "$ROOT/build"
rm -f "$ANDROID_AVD_HOME/$AVD_NAME.avd/hardware-qemu.ini.lock" 2>/dev/null || true

ANDROID_SERIAL=""
cleanup() {
    if [ -n "$ANDROID_SERIAL" ]; then
        echo "==> shutting down emulator $ANDROID_SERIAL"
        "$ADB" -s "$ANDROID_SERIAL" emu kill >/dev/null 2>&1 || true
    fi
}
trap cleanup EXIT INT TERM

ACCEL=""
[ -w /dev/kvm ] || ACCEL="-accel off"

echo "==> booting $AVD_NAME (accel: ${ACCEL:-kvm})"
# shellcheck disable=SC2086
"$EMULATOR" -avd "$AVD_NAME" -no-window -no-audio -no-snapshot -no-boot-anim \
    -wipe-data $ACCEL >"$LOG" 2>&1 &

i=0
while [ -z "$ANDROID_SERIAL" ]; do
    for serial in $("$ADB" devices | awk '/^emulator-/{print $1}'); do
        name=$("$ADB" -s "$serial" emu avd name 2>/dev/null | head -1 | tr -d '\r')
        if [ "$name" = "$AVD_NAME" ]; then
            ANDROID_SERIAL="$serial"
            export ANDROID_SERIAL
            break
        fi
    done
    [ -n "$ANDROID_SERIAL" ] && break
    i=$((i + 1))
    [ "$i" -gt 60 ] && fail "emulator $AVD_NAME never appeared in adb devices (see $LOG)"
    sleep 3
done
echo "    device: $ANDROID_SERIAL"

"$ADB" -s "$ANDROID_SERIAL" wait-for-device
i=0
while [ "$("$ADB" -s "$ANDROID_SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r\n')" != "1" ]; do
    i=$((i + 1))
    [ "$i" -gt 120 ] && fail "emulator $AVD_NAME did not finish booting"
    sleep 5
done

REL=$("$ADB" -s "$ANDROID_SERIAL" shell getprop ro.build.version.release | tr -d '\r\n')
API=$("$ADB" -s "$ANDROID_SERIAL" shell getprop ro.build.version.sdk | tr -d '\r\n')
echo "    booted: Android $REL (API $API)"

i=0
until "$ADB" -s "$ANDROID_SERIAL" shell pm list packages 2>/dev/null | grep -q "package:android"; do
    i=$((i + 1))
    [ "$i" -gt 40 ] && fail "package manager never came up"
    sleep 5
done

echo "==> installing $(basename "$APK_PATH")"
"$ADB" -s "$ANDROID_SERIAL" install -r "$APK_PATH"

echo "==> clearing logcat and launching com.retespice"
"$ADB" -s "$ANDROID_SERIAL" logcat -c || true
"$ADB" -s "$ANDROID_SERIAL" shell am start -W -n com.retespice/org.retespice.apk.ConnectionsActivity
sleep 4

PID=$("$ADB" -s "$ANDROID_SERIAL" shell ps 2>/dev/null | awk '/com\.retespice/{print $2; exit}')
if [ -z "$PID" ]; then
    "$ADB" -s "$ANDROID_SERIAL" logcat -d | tail -n 80
    fail "com.retespice process is not running after launch"
fi
echo "    running pid: $PID"

CRASH=$("$ADB" -s "$ANDROID_SERIAL" logcat -d | grep -E "FATAL EXCEPTION|AndroidRuntime:.*com\.retespice" || true)
if [ -n "$CRASH" ]; then
    echo "$CRASH"
    fail "fatal runtime error detected in logcat"
fi

if [ -n "$SHOT_PATH" ]; then
    echo "==> capturing screenshot to $SHOT_PATH"
    "$ADB" -s "$ANDROID_SERIAL" shell screencap -p /sdcard/retespice-shot.png >/dev/null 2>&1 || true
    "$ADB" -s "$ANDROID_SERIAL" pull /sdcard/retespice-shot.png "$SHOT_PATH" >/dev/null 2>&1 || true
fi

echo "==> smoke PASS on Android $REL (API $API)"
