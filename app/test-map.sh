#!/usr/bin/env bash
# JVM unit test for 0.20.36 OSM map (record 142):
# Web Mercator conversions, viewport tiles, radius
# scale, cache eviction choice, display.map params.
# No Android. Exit 0 = all pass.
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
export KOTLINC_OPTS="-Dkotlin.daemon.enabled=false -Xmx512m"

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC="$APP_DIR/app/src/main/java/jp/poi/atomgadget"
OUT=/tmp/map-test

mkdir -p "$OUT"
"$HOME/tools/kotlinc/bin/kotlinc" \
  -jvm-target 1.8 \
  -d "$OUT/map-test.jar" \
  "$SRC/OsmMap.kt" \
  "$APP_DIR/app/src/test/MapTest.kt"

java -cp "$OUT/map-test.jar:$HOME/tools/kotlinc/lib/kotlin-stdlib.jar" \
  jp.poi.atomgadget.MapTestKt
