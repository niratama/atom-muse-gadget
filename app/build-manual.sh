#!/usr/bin/env bash
# Manual (Gradle-free) build for the M0 spike.
#
# Why: in this VM the Gradle daemon's loopback-TCP control channel is blocked
# by the sandbox network policy ("other_tcp" denied), so Gradle cannot run at
# all. This script performs the same steps directly:
#   kotlinc -> d8 -> aapt2 link -> zipalign -> apksigner (debug key)
# The Gradle project files are kept intact; on a machine where the Gradle
# daemon can run, `./gradlew assembleDebug` should work as usual.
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

# VOICEVOX spike (record 53): binaries live in app/voicevox/
# (gitignored, app/fetch-voicevox.sh). Fail early if absent.
VV="$APP_DIR/voicevox"
for f in voicevoxcore-android-0.17.1.aar libvoicevox_onnxruntime.so \
         13.vvm gson-2.10.1.jar jakarta.validation-api-3.0.2.jar \
         jakarta.annotation-api-2.1.1.jar; do
  if [ ! -s "$VV/$f" ]; then
    echo "missing $VV/$f — run app/fetch-voicevox.sh" >&2; exit 1
  fi
done
if [ ! -d "$VV/open_jtalk_dic_utf_8-1.11" ]; then
  echo "missing Open JTalk dict — run app/fetch-voicevox.sh" >&2; exit 1
fi
rm -rf "$BUILD/vv-aar" "$BUILD/assets" "$BUILD/lib"
mkdir -p "$BUILD/vv-aar" "$BUILD/assets" "$BUILD/lib/arm64-v8a"
unzip -o -q "$VV/voicevoxcore-android-0.17.1.aar" -d "$BUILD/vv-aar"
cp "$BUILD/vv-aar/jni/arm64-v8a/"*.so "$BUILD/lib/arm64-v8a/"
cp "$VV/libvoicevox_onnxruntime.so" "$BUILD/lib/arm64-v8a/"
# Stage assets: app assets + VOICEVOX model/dict (extracted
# to filesDir on first use; ~166MB on device).
cp -r "$APP_DIR/app/src/main/assets/." "$BUILD/assets/"
mkdir -p "$BUILD/assets/voicevox/dict"
cp "$VV/13.vvm" "$BUILD/assets/voicevox/13.vvm"
cp "$VV/open_jtalk_dic_utf_8-1.11/"* "$BUILD/assets/voicevox/dict/"

# 1) Kotlin -> JVM jar
"$HOME/tools/kotlinc/bin/kotlinc" \
  -classpath "$AJAR:$BUILD/vv-aar/classes.jar" -jvm-target 1.8 \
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
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/VoiceChat.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/AudioLevel.kt" \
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
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/VoicevoxPrefs.kt" \
  "$APP_DIR/app/src/main/java/jp/poi/atomgadget/VoicevoxTts.kt" \
  "$APP_DIR"/third_party/lc3-kotlin/src/com/musegadgets/lc3/*.kt

# 2) aapt2 compile resources (0.10.4: accessibility config +
#    strings; before this the app had no res/ at all), then
#    link (manifest + resources) -> base APK. No R class is
#    generated or referenced: code never touches R.
"$BT/aapt2" compile --dir "$APP_DIR/app/src/main/res" \
  -o "$BUILD/res.zip"
"$BT/aapt2" link -o "$BUILD/base.apk" \
  -I "$AJAR" \
  --manifest "$APP_DIR/app/src/main/AndroidManifest.xml" \
  -A "$BUILD/assets" \
  --min-sdk-version 28 --target-sdk-version 28 \
  --version-code 71 --version-name 0.17.0 \
  "$BUILD/res.zip"

# 3) dex
"$BT/d8" --min-api 28 --lib "$AJAR" \
  --output "$BUILD/dex" \
  "$BUILD/classes.jar" "$HOME/tools/kotlinc/lib/kotlin-stdlib.jar" \
  "$BUILD/vv-aar/classes.jar" \
  "$VV/gson-2.10.1.jar" \
  "$VV/jakarta.validation-api-3.0.2.jar" \
  "$VV/jakarta.annotation-api-2.1.1.jar"

# 4) package + align + sign. The debug keystore lives NEXT TO THIS SCRIPT
# (app/debug.keystore), not in /tmp: /tmp is per-environment and losing the
# key makes every later install fail with INSTALL_FAILED_UPDATE_INCOMPATIBLE
# (it cost us the 0.3.0 -> 0.3.1 update; see 06-M2-ADV.md). Keep it stable.
cp "$BUILD/base.apk" "$BUILD/app-unsigned.apk"
(cd "$BUILD" && zip -q -j app-unsigned.apk dex/classes*.dex)
# Native libs stored uncompressed so zipalign -p page-aligns
# them for direct mmap loading (extractNativeLibs default).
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
