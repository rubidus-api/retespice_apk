#!/bin/sh
# Builds the ReteSpice APK using Android SDK command-line tools only (no Gradle, no AndroidX, no NDK).
#
#   scripts/build.sh              debug-signed APK in dist/
#   scripts/build.sh --release    release-signed APK (requires RETESPICE_KEYSTORE & PASS)
#   scripts/build.sh --unsigned   aligned unsigned APK for reproducible build comparison

set -e

TZ=UTC
export TZ

ROOT=$(cd "$(dirname "$0")/.." && pwd)
. "$ROOT/scripts/env.sh"

require_jdk
require_sdk

MANIFEST="$ROOT/src/android/AndroidManifest.xml"
MIN_SDK=$(sed -n 's/.*android:minSdkVersion="\([^"]*\)".*/\1/p' "$MANIFEST")
TARGET_SDK=$(sed -n 's/.*android:targetSdkVersion="\([^"]*\)".*/\1/p' "$MANIFEST")
VERSION=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$MANIFEST")
[ -n "$MIN_SDK" ] || fail "cannot read minSdkVersion from the manifest"
[ -n "$TARGET_SDK" ] || fail "cannot read targetSdkVersion from the manifest"
[ -n "$VERSION" ] || fail "cannot read versionName from the manifest"
grep -q "String VERSION = \"$VERSION\";" "$ROOT/src/core/java/org/retespice/core/Version.java" \
    || fail "Version.java does not say $VERSION like the manifest"

MODE=debug
case "${1:-}" in
    "")         MODE=debug ;;
    --release)  MODE=release ;;
    --unsigned) MODE=unsigned ;;
    *)          fail "unknown option: $1 (expected --release or --unsigned)" ;;
esac

: "${RETESPICE_JDK_MAJOR:=21}"
if [ "$MODE" = "release" ] && [ "$RETESPICE_JDK_MAJOR" != "any" ]; then
    have=$("$JAVAC" -version 2>&1 | sed -n 's/^javac \([0-9][0-9]*\).*/\1/p')
    [ "$have" = "$RETESPICE_JDK_MAJOR" ] || fail \
        "--release needs JDK $RETESPICE_JDK_MAJOR, found ${have:-unknown} at $JAVA_HOME (RETESPICE_JDK_MAJOR=any to override)"
fi

OUT="$ROOT/build"
GEN="$OUT/gen"
CLASSES="$OUT/classes"
MODERN_CLASSES="$OUT/classes-modern"
DEX="$OUT/dex"
FLAT="$OUT/res"
STAGE="$OUT/dist"

rm -rf "$GEN" "$CLASSES" "$MODERN_CLASSES" "$DEX" "$FLAT" "$STAGE"
mkdir -p "$GEN" "$CLASSES" "$MODERN_CLASSES" "$DEX" "$FLAT" "$STAGE" "$ROOT/dist"

echo "==> aapt2 compile"
find "$ROOT/src/android/res" -type f | sort | while read -r res; do
    "$AAPT2" compile -o "$FLAT" "$res"
done

echo "==> aapt2 link (against android-$ANDROID_RES_API, minSdk $MIN_SDK, targetSdk $TARGET_SDK)"
"$AAPT2" link \
    -I "$ANDROID_RES_JAR" \
    --manifest "$MANIFEST" \
    --java "$GEN" \
    --custom-package org.retespice.apk \
    --min-sdk-version "$MIN_SDK" \
    --target-sdk-version "$TARGET_SDK" \
    --no-version-vectors \
    -o "$STAGE/resources.apk" \
    "$FLAT"/*.flat

if find "$ROOT/src/android/java-modern" -name '*.java' 2>/dev/null | grep -q .; then
    echo "==> javac pass 1: modern (source/target 8, against android-$ANDROID_RES_API)"
    find "$ROOT/src/android/java-modern" -name '*.java' | sort > "$OUT/sources-modern.txt"
    "$JAVAC" \
        -source 8 -target 8 \
        -bootclasspath "$ANDROID_RES_JAR" \
        -classpath "$ANDROID_RES_JAR" \
        -encoding UTF-8 \
        -nowarn \
        -d "$MODERN_CLASSES" \
        @"$OUT/sources-modern.txt"
fi

echo "==> javac pass 2: floor + core + vendored TLS (source/target 8, against android-$ANDROID_COMPILE_API)"
find "$ROOT/src/core/java" "$ROOT/vendor/reteget_tls/java" "$ROOT/src/android/java" "$GEN" -name '*.java' | sort > "$OUT/sources.txt"
"$JAVAC" \
    -source 8 -target 8 \
    -bootclasspath "$ANDROID_JAR" \
    -classpath "$ANDROID_JAR:$MODERN_CLASSES" \
    -encoding UTF-8 \
    -nowarn \
    -d "$CLASSES" \
    @"$OUT/sources.txt"

echo "==> api-check (minSdk $MIN_SDK)"
python3 "$ROOT/scripts/api-check.py" "$ANDROID_API_VERSIONS" "$MIN_SDK" "$CLASSES"

echo "==> d8 (min-api $MIN_SDK)"
find "$CLASSES" "$MODERN_CLASSES" -name '*.class' | sort > "$OUT/classes.txt"
"$D8" \
    --release \
    --min-api "$MIN_SDK" \
    --lib "$ANDROID_JAR" \
    --output "$DEX" \
    @"$OUT/classes.txt"
[ -f "$DEX/classes2.dex" ] && fail "multiple dex files: the app must stay single-dex"

echo "==> package"
cp "$STAGE/resources.apk" "$STAGE/unsigned.apk"
python3 "$ROOT/scripts/add-to-zip.py" "$STAGE/unsigned.apk" "$DEX/classes.dex" classes.dex

echo "==> zipalign (4-byte boundary, page-aligned)"
"$ZIPALIGN" -f -p 4 "$STAGE/unsigned.apk" "$STAGE/aligned.apk"

if [ "$MODE" = "unsigned" ]; then
    APK="$ROOT/dist/retespice-$VERSION-unsigned.apk"
    cp "$STAGE/aligned.apk" "$APK"
    echo
    echo "built $(basename "$APK") ($(wc -c < "$APK") bytes), unsigned on purpose"
    exit 0
fi

if [ "$MODE" = "release" ]; then
    [ -n "${RETESPICE_KEYSTORE:-}" ] || fail "--release needs RETESPICE_KEYSTORE"
    KEYSTORE="$RETESPICE_KEYSTORE"
    KEY_ALIAS="${RETESPICE_KEY_ALIAS:-retespice}"
    STOREPASS="${RETESPICE_KEYSTORE_PASS:?RETESPICE_KEYSTORE_PASS is not set}"
    SUFFIX=""
else
    KEYSTORE="$OUT/dev.keystore"
    KEY_ALIAS="retespice-dev"
    STOREPASS="retespice"
    SUFFIX="-debug"
    if [ ! -f "$KEYSTORE" ]; then
        echo "==> creating local development key (build/dev.keystore, not for release)"
        RETESPICE_SIGN_PASS="$STOREPASS" "$KEYTOOL" -genkeypair -v \
            -keystore "$KEYSTORE" \
            -alias "$KEY_ALIAS" \
            -keyalg RSA -keysize 2048 -validity 10000 \
            -storepass:env RETESPICE_SIGN_PASS -keypass:env RETESPICE_SIGN_PASS \
            -dname "CN=ReteSpice development, OU=dev, O=ReteSpice, C=US" >/dev/null 2>&1
    fi
fi

APK="$ROOT/dist/retespice-$VERSION$SUFFIX.apk"

echo "==> apksigner (v1 + v2 + v3, alignment preserved)"
# In the environment: every user of the computer can read the arguments of a process.
RETESPICE_SIGN_PASS="$STOREPASS" "$APKSIGNER" sign \
    --ks "$KEYSTORE" \
    --ks-key-alias "$KEY_ALIAS" \
    --ks-pass env:RETESPICE_SIGN_PASS \
    --key-pass env:RETESPICE_SIGN_PASS \
    --min-sdk-version "$MIN_SDK" \
    --v1-signing-enabled true \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --alignment-preserved \
    --out "$APK" \
    "$STAGE/aligned.apk"

echo "==> verify signature"
"$APKSIGNER" verify --min-sdk-version "$MIN_SDK" --verbose "$APK" | sed 's/^/    /'

echo
echo "built $(basename "$APK") ($(wc -c < "$APK") bytes)"
