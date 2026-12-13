#!/usr/bin/env bash
# JVM unit test for W4: Resilience.kt decision logic (boot gate,
# adapter recovery, capture abort, network follow, PTT indicator).
# No Android. Exit 0 = all pass.
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
export KOTLINC_OPTS="-Dkotlin.daemon.enabled=false -Xmx512m"

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC="$APP_DIR/app/src/main/java/jp/poi/atomgadget"
OUT=/tmp/w4-test

mkdir -p "$OUT"
"$HOME/tools/kotlinc/bin/kotlinc" \
  -jvm-target 1.8 \
  -d "$OUT/w4-test.jar" \
  "$SRC/Resilience.kt" \
  "$APP_DIR/app/src/test/W4Test.kt"

java -cp "$OUT/w4-test.jar:$HOME/tools/kotlinc/lib/kotlin-stdlib.jar" \
  jp.poi.atomgadget.W4TestKt
