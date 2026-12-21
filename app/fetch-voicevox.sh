#!/usr/bin/env bash
# Fetch VOICEVOX core spike binaries into app/voicevox/ (gitignored).
# Versions pinned: core 0.17.1, voicevox_onnxruntime 1.23.2,
# 13.vvm (春歌ナナ/猫使アル/猫使ビィ), Open JTalk dict 1.11.
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)/voicevox"
mkdir -p "$DIR"
cd "$DIR"

dl() { # url file
  if [ -s "$2" ]; then echo "have $2"; else echo "fetch $2"; curl -sSfL -o "$2" "$1"; fi
}

# Java API AAR (inside java_packages.zip)
dl https://github.com/VOICEVOX/voicevox_core/releases/download/0.17.1/java_packages.zip java_packages.zip
if [ ! -s voicevoxcore-android-0.17.1.aar ]; then
  unzip -o -q -j java_packages.zip \
    'jp/hiroshiba/voicevoxcore/voicevoxcore-android/0.17.1/voicevoxcore-android-0.17.1.aar'
fi

# VOICEVOX ONNX Runtime (android arm64)
dl https://github.com/VOICEVOX/onnxruntime-builder/releases/download/voicevox_onnxruntime-1.23.2/voicevox_onnxruntime-android-arm64-1.23.2.tgz ort.tgz
if [ ! -s libvoicevox_onnxruntime.so ]; then
  tar --no-same-owner -xzf ort.tgz --strip-components=2 \
    voicevox_onnxruntime-android-arm64-1.23.2/lib/libvoicevox_onnxruntime.so
fi

# Voice model 13.vvm (猫使アル style 55/56/57, 猫使ビィ 58/59/60)
dl https://raw.githubusercontent.com/VOICEVOX/voicevox_vvm/main/vvms/13.vvm 13.vvm

# Open JTalk dictionary (GitHub mirror; SourceForge returns HTML here)
dl https://github.com/r9y9/open_jtalk/releases/download/v1.11.1/open_jtalk_dic_utf_8-1.11.tar.gz dict.tar.gz
if [ ! -d open_jtalk_dic_utf_8-1.11 ]; then tar --no-same-owner -xzf dict.tar.gz; fi

# AAR runtime deps (Maven Central)
dl https://repo1.maven.org/maven2/com/google/code/gson/gson/2.10.1/gson-2.10.1.jar gson-2.10.1.jar
dl https://repo1.maven.org/maven2/jakarta/validation/jakarta.validation-api/3.0.2/jakarta.validation-api-3.0.2.jar jakarta.validation-api-3.0.2.jar
dl https://repo1.maven.org/maven2/jakarta/annotation/jakarta.annotation-api/2.1.1/jakarta.annotation-api-2.1.1.jar jakarta.annotation-api-2.1.1.jar

ls -l "$DIR"
echo "voicevox assets ready in $DIR"
