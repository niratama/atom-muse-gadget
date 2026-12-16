#!/usr/bin/env bash
# JVM unit test for 0.18.13 alarms: registry
# round-trip, invoke-params parsing, stale prune,
# snooze, payloads, masked logs.
# No Android. Exit 0 = all pass.
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
export KOTLINC_OPTS="-Dkotlin.daemon.enabled=false -Xmx512m"

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC="$APP_DIR/app/src/main/java/jp/poi/atomgadget"
OUT=/tmp/alarm-test

mkdir -p "$OUT"
"$HOME/tools/kotlinc/bin/kotlinc" \
  -jvm-target 1.8 \
  -d "$OUT/alarm-test.jar" \
  "$SRC/Alarm.kt" \
  "$APP_DIR/app/src/test/AlarmTest.kt"

java -cp "$OUT/alarm-test.jar:$HOME/tools/kotlinc/lib/kotlin-stdlib.jar" \
  jp.poi.atomgadget.AlarmTestKt
