#!/usr/bin/env bash
# JVM unit test: Pairing.kt against the SDK's published v5 vectors.
# No Android, no Bluetooth. Exit 0 = all vectors pass.
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
export KOTLINC_OPTS="-Dkotlin.daemon.enabled=false -Xmx512m"

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
VECTORS="${1:-$HOME/workspace/atom-gadget/muse-gadget-sdk/esp32/tests/vectors/link_pairing_v5.json}"
OUT=/tmp/pairing-test

mkdir -p "$OUT"
"$HOME/tools/kotlinc/bin/kotlinc" \
  -jvm-target 1.8 \
  -d "$OUT/pairing-test.jar" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/Pairing.kt" \
  "$APP_DIR/app/src/test/PairingVectorTest.kt"

java -cp "$OUT/pairing-test.jar:$HOME/tools/kotlinc/lib/kotlin-stdlib.jar" \
  jp.poi.atomgadget.PairingVectorTestKt "$VECTORS"
