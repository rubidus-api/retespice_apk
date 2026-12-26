#!/bin/sh
# Runs pure-Java core unit tests (zero third-party dependencies).
set -e

TZ=UTC
export TZ

ROOT=$(cd "$(dirname "$0")/.." && pwd)
. "$ROOT/scripts/env.sh"

require_jdk

OUT="$ROOT/build/test"
CLASSES="$OUT/classes"

rm -rf "$CLASSES"
mkdir -p "$CLASSES"

echo "==> compiling core unit tests, any warning about our own code fails"
find "$ROOT/vendor/reteget_tls/java" -name '*.java' | sort > "$OUT/vendor_sources.txt"
find "$ROOT/src/core/java" "$ROOT/tests/core/java" -name '*.java' | sort > "$OUT/test_sources.txt"

"$JAVAC" -source 8 -target 8 -nowarn -encoding UTF-8 -d "$CLASSES" @"$OUT/vendor_sources.txt"
"$JAVAC" \
    -source 8 -target 8 \
    -encoding UTF-8 \
    -Xlint:all,-options,-serial -Werror \
    -cp "$CLASSES" -d "$CLASSES" \
    @"$OUT/test_sources.txt"

echo "==> executing TestRunner"
(cd "$ROOT" && "$JAVA" -cp "$CLASSES" org.retespice.core.TestRunner)
