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
BUILD=/tmp/m0build
OUT="$APP_DIR/atomgadget-m0-debug.apk"

mkdir -p "$BUILD/dex"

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
  -A "$APP_DIR/app/src/main/assets" \
  --min-sdk-version 28 --target-sdk-version 28 \
  --version-code 69 --version-name 0.16.2 \
  "$BUILD/res.zip"

# 3) dex
"$BT/d8" --min-api 28 --lib "$AJAR" \
  --output "$BUILD/dex" \
  "$BUILD/classes.jar" "$HOME/tools/kotlinc/lib/kotlin-stdlib.jar"

# 4) package + align + sign. The debug keystore lives NEXT TO THIS SCRIPT
# (app/debug.keystore), not in /tmp: /tmp is per-environment and losing the
# key makes every later install fail with INSTALL_FAILED_UPDATE_INCOMPATIBLE
# (it cost us the 0.3.0 -> 0.3.1 update; see 06-M2-ADV.md). Keep it stable.
cp "$BUILD/base.apk" "$BUILD/app-unsigned.apk"
(cd "$BUILD" && zip -q -j app-unsigned.apk dex/classes.dex)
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
