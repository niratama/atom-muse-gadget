#!/usr/bin/env bash
# Fetch sanoTTS-jp spike binaries (record 54) into app/sanotts/
# (gitignored: model weights are LicenseRef-sanoTTS-jp-Model-1.0,
# dictionary 13.7MB; neither belongs in git).
#
#   sanoTTS-jp-arduino.zip  v1.2.0  C99 core + G2P + Open JTalk (MIT)
#   saanotts-jp-v4-int8.bin v1.0.0  int8 weights, 654,032 B
#   k1-dict-438750.bin      v1.0.0  kanji dictionary, 13,702,320 B
#
# Record 83 #24: every download is verified (size +
# pinned SHA-256) against the .tmp file BEFORE it is
# moved into place, and a failed verification deletes
# the .tmp — a corrupt download can no longer land on
# the real path and get packaged by build-manual.sh
# (which only checks non-empty). An existing file is
# trusted only if it still matches size + SHA-256.
# The pinned hashes are those of the release assets as
# first fetched and built with on 2026-12-14.
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
DST="$APP_DIR/sanotts"
mkdir -p "$DST"
cd "$DST"

verify() { # file expected_bytes expected_sha256
  [ -s "$1" ] || return 1
  [ "$(stat -c%s "$1")" = "$2" ] || return 1
  [ "$(sha256sum "$1" | cut -d' ' -f1)" = "$3" ] || return 1
}

dl() { # name url expected_bytes expected_sha256
  if verify "$1" "$3" "$4"; then
    echo "have $1 ($3 B, sha256 ok)"; return
  fi
  echo "fetch $1"
  rm -f "$1.tmp"
  if ! curl -fL -o "$1.tmp" "$2"; then
    rm -f "$1.tmp"
    echo "download failed: $1" >&2; exit 1
  fi
  if ! verify "$1.tmp" "$3" "$4"; then
    echo "verify failed: $1 got $(stat -c%s "$1.tmp") B" \
      "sha256 $(sha256sum "$1.tmp" | cut -d' ' -f1)," \
      "want $3 B sha256 $4" >&2
    rm -f "$1.tmp"
    exit 1
  fi
  mv "$1.tmp" "$1"
}

dl sanoTTS-jp-arduino.zip \
  https://github.com/ayutaz/sanoTTS-jp/releases/download/v1.2.0/sanoTTS-jp-arduino.zip \
  308005 \
  22bf7fcff83db63d1cbc677e12415c40c955cdbee9c8088539855fd07b0724c6
dl saanotts-jp-v4-int8.bin \
  https://github.com/ayutaz/sanoTTS-jp/releases/download/v1.0.0/saanotts-jp-v4-int8.bin \
  654032 \
  a1eb6b0812e2ad2a228836088a3e34160cb66731492fb957a5891605db2fa1b6
dl k1-dict-438750.bin \
  https://github.com/ayutaz/sanoTTS-jp/releases/download/v1.0.0/k1-dict-438750.bin \
  13702320 \
  f162c922074d76817298b34d8a8fd35f7d195f38540303485a76c956b5d84877

rm -rf src
mkdir -p src
unzip -o -q sanoTTS-jp-arduino.zip -d src
# Flatten SanoTTS-jp/src -> src/ (core/, sanotts_config.h, ...)
mv src/SanoTTS-jp/src/* src/
mv src/SanoTTS-jp/NOTICE.txt src/SanoTTS-jp/LICENSE src/ 2>/dev/null || true
rm -rf src/SanoTTS-jp
echo "sanotts ready: $(du -sh "$DST" | cut -f1) in $DST"
