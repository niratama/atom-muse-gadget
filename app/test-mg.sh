#!/bin/sh
# JVM validation of MgProtocol.kt against the SDK's official test vectors.
# Compiles MgProtocol.kt + Pairing.kt (MiniJson) + MgVectorTest.kt with the
# local kotlinc and runs the three suites. No Android APIs are involved.
set -eu
export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
APP_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC="$APP_DIR/app/src/main/java/jp/poi/atomgadget"
VECTORS="$APP_DIR/../muse-gadget-sdk/protocols/test-vectors"
BUILD=/tmp/mgtest
mkdir -p "$BUILD"
"$HOME/tools/kotlinc/bin/kotlinc" \
  -jvm-target 1.8 \
  -d "$BUILD/mg-test.jar" \
  "$SRC/MgProtocol.kt" "$SRC/Pairing.kt" \
  "$APP_DIR/app/src/test/MgVectorTest.kt"
java -cp "$BUILD/mg-test.jar:$HOME/tools/kotlinc/lib/kotlin-stdlib.jar" \
  jp.poi.atomgadget.MgVectorTestKt "$VECTORS"
