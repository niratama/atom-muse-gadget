#!/usr/bin/env bash
# JVM unit test for 0.15.0 camera: photo sizing/rotation
# decisions and the send_image payload shape. No Android.
# Exit 0 = all pass.
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
export KOTLINC_OPTS="-Dkotlin.daemon.enabled=false -Xmx512m"

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC="$APP_DIR/app/src/main/java/jp/poi/atomgadget"
OUT=/tmp/camera-test

mkdir -p "$OUT"
"$HOME/tools/kotlinc/bin/kotlinc" \
  -jvm-target 1.8 \
  -d "$OUT/camera-test.jar" \
  "$SRC/Pairing.kt" \
  "$SRC/AvatarState.kt" \
  "$SRC/Resilience.kt" \
  "$SRC/UiState.kt" \
  "$SRC/HeadsetSpike.kt" \
  "$SRC/SystemTtsPrefs.kt" \
  "$SRC/SanottsPrefs.kt" \
  "$SRC/CameraPhoto.kt" \
  "$SRC/X25519.kt" \
  "$SRC/NoiseXx.kt" \
  "$SRC/NoiseProto.kt" \
  "$SRC/VmFile.kt" \
  "$SRC/MediaRef.kt" \
  "$SRC/VoiceChat.kt" \
  "$APP_DIR/app/src/test/CameraTest.kt"

java -cp "$OUT/camera-test.jar:$HOME/tools/kotlinc/lib/kotlin-stdlib.jar" \
  jp.poi.atomgadget.CameraTestKt
