#!/usr/bin/env bash
# Fetch sanoTTS-jp spike binaries (record 54) into app/sanotts/
# (gitignored: model weights are LicenseRef-sanoTTS-jp-Model-1.0,
# dictionary 13.7MB; neither belongs in git).
#
#   sanoTTS-jp-arduino.zip  v1.2.0  C99 core + G2P + Open JTalk (MIT)
#   saanotts-jp-v4-int8.bin v1.0.0  int8 weights, 654,032 B
#   k1-dict-438750.bin      v1.0.0  kanji dictionary, 13,702,320 B
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
DST="$APP_DIR/sanotts"
mkdir -p "$DST"
cd "$DST"

dl() { # name url expected_bytes
  if [ -s "$1" ] && [ "$(stat -c%s "$1")" = "$3" ]; then
    echo "have $1 ($3 B)"; return
  fi
  echo "fetch $1"
  curl -fL -o "$1.tmp" "$2"
  mv "$1.tmp" "$1"
  got="$(stat -c%s "$1")"
  if [ "$got" != "$3" ]; then
    echo "size mismatch: $1 got $got want $3" >&2; exit 1
  fi
}

dl sanoTTS-jp-arduino.zip \
  https://github.com/ayutaz/sanoTTS-jp/releases/download/v1.2.0/sanoTTS-jp-arduino.zip \
  308005
dl saanotts-jp-v4-int8.bin \
  https://github.com/ayutaz/sanoTTS-jp/releases/download/v1.0.0/saanotts-jp-v4-int8.bin \
  654032
dl k1-dict-438750.bin \
  https://github.com/ayutaz/sanoTTS-jp/releases/download/v1.0.0/k1-dict-438750.bin \
  13702320

rm -rf src
mkdir -p src
unzip -o -q sanoTTS-jp-arduino.zip -d src
# Flatten SanoTTS-jp/src -> src/ (core/, sanotts_config.h, ...)
mv src/SanoTTS-jp/src/* src/
mv src/SanoTTS-jp/NOTICE.txt src/SanoTTS-jp/LICENSE src/ 2>/dev/null || true
rm -rf src/SanoTTS-jp
echo "sanotts ready: $(du -sh "$DST" | cut -f1) in $DST"
