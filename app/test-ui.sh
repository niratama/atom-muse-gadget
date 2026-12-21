#!/usr/bin/env bash
# JVM unit test for the 0.13.0 UI logic: chat history store
# (cap 16, encode/decode), reply frame size, brightness,
# screensaver and waking policies. No Android. Exit 0 = pass.
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
export KOTLINC_OPTS="-Dkotlin.daemon.enabled=false -Xmx512m"

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC="$APP_DIR/app/src/main/java/jp/poi/atomgadget"
OUT=/tmp/ui-test

mkdir -p "$OUT"
"$HOME/tools/kotlinc/bin/kotlinc" \
  -jvm-target 1.8 \
  -d "$OUT/ui-test.jar" \
  "$SRC/AvatarState.kt" \
  "$SRC/Resilience.kt" \
  "$SRC/UiState.kt" \
  "$SRC/HeadsetSpike.kt" \
  "$SRC/SystemTtsPrefs.kt" \
  "$SRC/SanottsPrefs.kt" \
  "$SRC/Pairing.kt" \
  "$APP_DIR/app/src/test/UiTest.kt"

java -cp "$OUT/ui-test.jar:$HOME/tools/kotlinc/lib/kotlin-stdlib.jar" \
  jp.poi.atomgadget.UiTestKt
