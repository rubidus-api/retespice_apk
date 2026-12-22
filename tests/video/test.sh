#!/bin/sh
set -eu
RETESPICE_ROOT=$(pwd)
. scripts/env.sh
require_jdk
require_sdk
out=build/tests/video
mkdir -p "$out"
"$JAVAC" -cp "$ANDROID_RES_JAR" -d "$out" src/android/java-modern/org/retespice/apk/MediaCodecModern.java
"$JAVAC" -cp "$out:$ANDROID_RES_JAR" -d "$out" tests/video/android/*/*.java tests/video/CodecBridgeTest.java
"$JAVA" -cp "$out:$ANDROID_RES_JAR" CodecBridgeTest
