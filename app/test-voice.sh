#!/usr/bin/env bash
# JVM unit test for W3: WAV wrapping, voice-memo payload shape, and
# ChatTurnTracker reply routing. No Android. Exit 0 = all pass.
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
export KOTLINC_OPTS="-Dkotlin.daemon.enabled=false -Xmx512m"

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC="$APP_DIR/app/src/main/java/jp/poi/atomgadget"
OUT=/tmp/voice-test

mkdir -p "$OUT"
"$HOME/tools/kotlinc/bin/kotlinc" \
  -jvm-target 1.8 \
  -d "$OUT/voice-test.jar" \
  "$SRC/Pairing.kt" \
  "$SRC/AvatarState.kt" \
  "$SRC/UiState.kt" \
  "$SRC/HeadsetSpike.kt" \
  "$SRC/SystemTtsPrefs.kt" \
  "$SRC/SanottsPrefs.kt" \
  "$SRC/CameraPhoto.kt" \
  "$SRC/VoiceChat.kt" \
  "$SRC/AudioLevel.kt" \
  "$SRC/X25519.kt" \
  "$SRC/NoiseXx.kt" \
  "$SRC/NoiseProto.kt" \
  "$SRC/WebSocketClient.kt" \
  "$SRC/Resilience.kt" \
  "$SRC/MgProtocol.kt" \
  "$SRC/WifiSession.kt" \
  "$SRC/VmFile.kt" \
  "$SRC/MediaRef.kt" \
  "$SRC/MarkdownLite.kt" \
  "$APP_DIR/app/src/test/VoiceChatTest.kt"

java -cp "$OUT/voice-test.jar:$HOME/tools/kotlinc/lib/kotlin-stdlib.jar" \
  jp.poi.atomgadget.VoiceChatTestKt
