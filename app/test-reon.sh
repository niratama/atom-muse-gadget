#!/usr/bin/env bash
# JVM unit test for REON Tag (0.18.14 spike +
# 0.18.15 reon.tag.read + 0.18.16 corrected layout):
# XOR decode, format 5/7/8 battery/address,
# temperature/humidity int16 LE/100 at +3/+5, light
# raw +7, accel raw +8..10, masked address/hex,
# invoke payload.
# No Android. Exit 0 = all pass.
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
export KOTLINC_OPTS="-Dkotlin.daemon.enabled=false -Xmx512m"

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC="$APP_DIR/app/src/main/java/jp/poi/atomgadget"
OUT=/tmp/reon-test

mkdir -p "$OUT"
"$HOME/tools/kotlinc/bin/kotlinc" \
  -jvm-target 1.8 \
  -d "$OUT/reon-test.jar" \
  "$SRC/ReonTag.kt" \
  "$APP_DIR/app/src/test/ReonTest.kt"

java -cp "$OUT/reon-test.jar:$HOME/tools/kotlinc/lib/kotlin-stdlib.jar" \
  jp.poi.atomgadget.ReonTestKt
