#!/usr/bin/env bash
# JVM unit test for the headset spike: HeadsetSpike.kt pure logic
# (keycode naming, press tracking). No Android. Exit 0 = all pass.
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
export KOTLINC_OPTS="-Dkotlin.daemon.enabled=false -Xmx512m"

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC="$APP_DIR/app/src/main/java/jp/poi/atomgadget"
OUT=/tmp/headset-test

mkdir -p "$OUT"
"$HOME/tools/kotlinc/bin/kotlinc" \
  -jvm-target 1.8 \
  -d "$OUT/headset-test.jar" \
  "$SRC/HeadsetSpike.kt" \
  "$SRC/BeepTone.kt" \
  "$APP_DIR/app/src/test/HeadsetTest.kt"

java -cp "$OUT/headset-test.jar:$HOME/tools/kotlinc/lib/kotlin-stdlib.jar" \
  jp.poi.atomgadget.HeadsetTestKt
