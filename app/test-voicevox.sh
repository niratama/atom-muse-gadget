#!/usr/bin/env bash
# JVM unit test for VOICEVOX spike pure logic (record 53).
set -euo pipefail
export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
export KOTLINC_OPTS="-Dkotlin.daemon.enabled=false -Xmx512m"
APP_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC="$APP_DIR/app/src/main/java/jp/poi/atomgadget"
OUT=/tmp/voicevox-test
mkdir -p "$OUT"
"$HOME/tools/kotlinc/bin/kotlinc" -jvm-target 1.8 \
  -d "$OUT/voicevox-test.jar" \
  "$SRC/VoicevoxPrefs.kt" \
  "$APP_DIR/app/src/test/VoicevoxTest.kt"
java -cp "$OUT/voicevox-test.jar:$HOME/tools/kotlinc/lib/kotlin-stdlib.jar" \
  jp.poi.atomgadget.VoicevoxTestKt
