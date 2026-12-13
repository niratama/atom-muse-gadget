#!/usr/bin/env bash
# JVM unit + interop test for W1: X25519 vectors, Noise proto/framing,
# and a full Noise XX handshake + encrypted echo against the SDK Linux
# Python reference responder (test-noise-responder.py).
# Needs a Python with `cryptography`: $NOISE_TEST_PYTHON, else
# /tmp/w1venv/bin/python, else python3. Exit 0 = all checks pass.
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
export KOTLINC_OPTS="-Dkotlin.daemon.enabled=false -Xmx512m"

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC="$APP_DIR/app/src/main/java/jp/poi/atomgadget"
OUT=/tmp/noise-test

if [ -n "${NOISE_TEST_PYTHON:-}" ]; then
  PY="$NOISE_TEST_PYTHON"
elif [ -x /tmp/w1venv/bin/python ]; then
  PY=/tmp/w1venv/bin/python
else
  PY=python3
fi

mkdir -p "$OUT"
"$HOME/tools/kotlinc/bin/kotlinc" \
  -jvm-target 1.8 \
  -d "$OUT/noise-test.jar" \
  "$SRC/X25519.kt" \
  "$SRC/NoiseXx.kt" \
  "$SRC/NoiseProto.kt" \
  "$SRC/WebSocketClient.kt" \
  "$APP_DIR/app/src/test/NoiseTest.kt"

java -cp "$OUT/noise-test.jar:$HOME/tools/kotlinc/lib/kotlin-stdlib.jar" \
  jp.poi.atomgadget.NoiseTestKt \
  "$PY" "$APP_DIR/test-noise-responder.py" \
  "$HOME/workspace/atom-gadget/muse-gadget-sdk/linux/src"
