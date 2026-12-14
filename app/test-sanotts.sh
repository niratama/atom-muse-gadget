#!/usr/bin/env bash
# JVM unit test for the sanoTTS-jp spike (record 54): engine
# preference + sentence splitting. No Android.
# Exit 0 = all pass.
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
export KOTLINC_OPTS="-Dkotlin.daemon.enabled=false -Xmx512m"

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC="$APP_DIR/app/src/main/java/jp/poi/atomgadget"
OUT=/tmp/sanotts-test

mkdir -p "$OUT"
"$HOME/tools/kotlinc/bin/kotlinc" \
  -jvm-target 1.8 \
  -d "$OUT/sanotts-test.jar" \
  "$SRC/SanottsPrefs.kt" \
  "$APP_DIR/app/src/test/SanottsTest.kt"

java -cp "$OUT/sanotts-test.jar:$HOME/tools/kotlinc/lib/kotlin-stdlib.jar" \
  jp.poi.atomgadget.SanottsTestKt
