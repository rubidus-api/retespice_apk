#!/bin/sh
# Requires an unsigned build and a single running emulator.
set -eu
RETESPICE_ROOT=$(pwd)
. scripts/env.sh
require_jdk
require_sdk
case "${1:-}" in ""|--benchmark) ;; *) exit 2 ;; esac
out=build/tests/android-video
mkdir -p "$out"
adb="$ANDROID_SDK_ROOT/platform-tools/adb"
"$JAVAC" -source 8 -target 8 -nowarn -cp "build/classes:build/classes-modern:$ANDROID_RES_JAR" -d "$out" tests/video/AndroidVideoTest.java
"$D8" --min-api 29 --lib "$ANDROID_RES_JAR" --classpath build/classes --classpath build/classes-modern --output "$out/test.jar" "$out"/org/retespice/apk/AndroidVideoTest*.class
remote="/data/local/tmp/retespice-video-$$"
"$adb" -e shell mkdir "$remote"
trap '"$adb" -e shell rm -f "$remote/test.jar" "$remote/client.apk"; "$adb" -e shell rmdir "$remote"' EXIT
"$adb" -e push "$out/test.jar" "$remote/test.jar"
"$adb" -e push "$(ls -t dist/*-unsigned.apk | head -1)" "$remote/client.apk"
"$adb" -e shell "CLASSPATH=$remote/test.jar:$remote/client.apk app_process /system/bin org.retespice.apk.AndroidVideoTest ${1:-}"
