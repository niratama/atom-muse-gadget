#!/usr/bin/env bash
# JVM smoke test: vendored lc3-kotlin (app/third_party/lc3-kotlin) in the
# exact shape PTT capture uses (160 samples -> 40-byte LC3 frame).
# No Android, no Bluetooth. Exit 0 = all checks pass.
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
export KOTLINC_OPTS="-Dkotlin.daemon.enabled=false -Xmx512m"

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
OUT=/tmp/lc3-test

mkdir -p "$OUT"
"$HOME/tools/kotlinc/bin/kotlinc" \
  -jvm-target 1.8 \
  -d "$OUT/lc3-test.jar" \
  "$APP_DIR"/third_party/lc3-kotlin/src/com/musegadgets/lc3/*.kt \
  "$APP_DIR/app/src/test/Lc3SmokeTest.kt"

java -cp "$OUT/lc3-test.jar:$HOME/tools/kotlinc/lib/kotlin-stdlib.jar" \
  jp.poi.atomgadget.Lc3SmokeTestKt
