#!/bin/sh
# Requires an unsigned build and one running emulator, or its serial in ANDROID_SERIAL.
# TEST_CLASS picks the test: AndroidVideoTest (default), AndroidSessionTest or AndroidGlTest.
set -eu
RETESPICE_ROOT=$(pwd)
. scripts/env.sh
require_jdk
require_sdk
cls=${TEST_CLASS:-AndroidVideoTest}
one=-e; [ -z "${ANDROID_SERIAL:-}" ] || one="-s $ANDROID_SERIAL"
case "${1:-}" in ""|--benchmark) ;; *) exit 2 ;; esac
out=build/tests/$cls
mkdir -p "$out"
adb="$ANDROID_SDK_ROOT/platform-tools/adb"
"$JAVAC" -source 8 -target 8 -nowarn -cp "build/classes:build/classes-modern:$ANDROID_RES_JAR" -d "$out" tests/video/$cls.java
"$D8" --min-api 21 --lib "$ANDROID_RES_JAR" --classpath build/classes --classpath build/classes-modern --output "$out/test.jar" "$out"/org/retespice/apk/"$cls"*.class
remote="/data/local/tmp/retespice-video-$$"
"$adb" $one shell mkdir "$remote"
trap '"$adb" $one shell rm -f "$remote/test.jar" "$remote/client.apk"; "$adb" $one shell rmdir "$remote"' EXIT
"$adb" $one push "$out/test.jar" "$remote/test.jar"
"$adb" $one push "$(ls -t dist/*-unsigned.apk | head -1)" "$remote/client.apk"
"$adb" $one shell "CLASSPATH=$remote/test.jar:$remote/client.apk app_process /system/bin org.retespice.apk.$cls ${1:-}"
