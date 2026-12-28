#!/usr/bin/env bash
# Manual (Gradle-free) build for the M0 spike.
#
# Why: in this VM the Gradle daemon's loopback-TCP control channel is blocked
# by the sandbox network policy ("other_tcp" denied), so Gradle cannot run at
# all. This script performs the same steps directly:
#   kotlinc -> d8 -> aapt2 link -> zipalign -> apksigner (debug key)
# The Gradle project files are kept in sync as far as they go
# (record 83 #24: version, lc3-kotlin sources, sanotts assets),
# but there is no gradlew wrapper and no CMake/NDK config, so
# Gradle cannot build libsanotts.so and is NOT a working
# alternative build. This script is the canonical build;
# keep --version-code/--version-name below in sync with
# app/app/build.gradle.kts when bumping.
set -euo pipefail

export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
export KOTLINC_OPTS="-Dkotlin.daemon.enabled=false -Xmx512m"

SDK="$HOME/tools/android-sdk"
BT="$SDK/build-tools/34.0.0"
AJAR="$SDK/platforms/android-34/android.jar"
APP_DIR="$(cd "$(dirname "$0")" && pwd)"
BUILD="$APP_DIR/.manual-build"
OUT="$APP_DIR/atomgadget-m0-debug.apk"

mkdir -p "$BUILD/dex"

# sanoTTS-jp spike (record 54): core + weights + dictionary
# live in app/sanotts/ (gitignored, app/fetch-sanotts.sh).
ST="$APP_DIR/sanotts"
for f in saanotts-jp-v4-int8.bin k1-dict-438750.bin \
         src/core/saanotts.c src/sanotts_config.h; do
  if [ ! -s "$ST/$f" ]; then
    echo "missing $ST/$f — run app/fetch-sanotts.sh" >&2; exit 1
  fi
done
rm -rf "$BUILD/assets" "$BUILD/lib"
mkdir -p "$BUILD/assets" "$BUILD/lib/arm64-v8a"
cp -r "$APP_DIR/app/src/main/assets/." "$BUILD/assets/"
mkdir -p "$BUILD/assets/sanotts"
cp "$ST/saanotts-jp-v4-int8.bin" "$BUILD/assets/sanotts/model.bin"
cp "$ST/k1-dict-438750.bin" "$BUILD/assets/sanotts/dict.bin"
cp "$ST/src/NOTICE.txt" "$BUILD/assets/sanotts/NOTICE.txt"

# Native lib: C99 core + G2P + vendored Open JTalk, minus the
# ESP32 partition loaders (saan_dict/saan_model*) and PSRAM
# heap (oj_heap_psram); our JNI shim mmaps files instead.
# SAAN_INT8_ACT=1 = W8A8 lane (ESP32 also uses PIE SIMD,
# which arm64 does not have; NEON auto-vectorization only).
NDK="$HOME/tools/android-ndk-r27"
CLANG="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android28-clang"
# shellcheck disable=SC2046
"$CLANG" -O2 -std=gnu99 -fPIC -shared \
  -DSAAN_INT8_ACT=1 \
  -DSAAN_PORT_HEADER='"saan_port_android.h"' \
  -I"$APP_DIR/app/src/main/cpp" -I"$ST/src" \
  -o "$BUILD/lib/arm64-v8a/libsanotts.so" \
  "$APP_DIR/app/src/main/cpp/sanotts_jni.c" \
  $(ls "$ST"/src/core/*.c "$ST"/src/core/openjtalk/*.c \
     | grep -v -e saan_dict.c -e saan_model.c \
               -e saan_model_rodata.c -e oj_heap_psram.c) \
  -lm -llog
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" \
  "$BUILD/lib/arm64-v8a/libsanotts.so"

# 1) Kotlin -> JVM jar
"$HOME/tools/kotlinc/bin/kotlinc" \
  -classpath "$AJAR" -jvm-target 1.8 \
  -d "$BUILD/classes.jar" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/MainActivity.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/GadgetRuntime.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/GadgetService.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/Pairing.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/MgProtocol.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/X25519.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/NoiseXx.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/NoiseProto.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/WebSocketClient.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/WifiSession.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/VmFile.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/MediaRef.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/MarkdownLite.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/VoiceChat.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/AudioLevel.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/AecProbe.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/BeepTone.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/Resilience.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/BootReceiver.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/HeadsetSpike.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/HeadsetKeyService.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/AvatarState.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/UiState.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/CameraPhoto.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/CameraCapture.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/DeviceGuide.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/DeviceLocation.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/LocationFetcher.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/SanottsPrefs.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/SystemTtsPrefs.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/SanottsTts.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/NfcTag.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/Geofence.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/OsmMap.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/OsmMapView.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/LedCommand.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/GeofenceMonitor.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/Alarm.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/AlarmScheduler.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/AlarmReceiver.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/ReonTag.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/ReonTagMonitor.kt" \
  "$APP_DIR"/third_party/lc3-kotlin/src/com/musegadgets/lc3/*.kt

# 2) aapt2 compile resources (0.10.4: accessibility config +
#    strings; before this the app had no res/ at all), then
#    link (manifest + resources) -> base APK. No R class is
#    generated or referenced: code never touches R (the
#    Material icon drawables, 0.18.5, are resolved by name
#    via Resources.getIdentifier).
"$BT/aapt2" compile --dir "$APP_DIR/app/src/main/res" \
  -o "$BUILD/res.zip"
"$BT/aapt2" link -o "$BUILD/base.apk" \
  -I "$AJAR" \
  --manifest "$APP_DIR/app/src/main/AndroidManifest.xml" \
  -A "$BUILD/assets" \
  --min-sdk-version 28 --target-sdk-version 28 \
  --version-code 152 --version-name 0.20.45 \
  "$BUILD/res.zip"

# 3) dex
"$BT/d8" --min-api 28 --lib "$AJAR" \
  --output "$BUILD/dex" \
  "$BUILD/classes.jar" "$HOME/tools/kotlinc/lib/kotlin-stdlib.jar"

# 4) package + align + sign. The debug keystore lives NEXT TO THIS SCRIPT
# (app/debug.keystore), not in /tmp: /tmp is per-environment and losing the
# key makes every later install fail with INSTALL_FAILED_UPDATE_INCOMPATIBLE
# (it cost us the 0.3.0 -> 0.3.1 update; see 006-M2-ADV.md). Keep it stable.
cp "$BUILD/base.apk" "$BUILD/app-unsigned.apk"
(cd "$BUILD" && zip -q -j app-unsigned.apk dex/classes.dex)
# Native lib stored uncompressed for direct mmap loading.
(cd "$BUILD" && zip -q -0 -r app-unsigned.apk lib)
"$BT/zipalign" -f -p 4 "$BUILD/app-unsigned.apk" "$BUILD/app-aligned.apk"
KS="$APP_DIR/debug.keystore"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" \
    -storepass android -keypass android -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US"
fi
"$BT/apksigner" sign --ks "$KS" \
  --ks-pass pass:android --key-pass pass:android \
  --out "$OUT" "$BUILD/app-aligned.apk"

echo "built: $OUT"
