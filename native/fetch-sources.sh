#!/bin/bash
# Fetch pinned upstream native sources, verify SHA-256, extract to native/.deps/src.
# Offline / F-Droid: pre-populate $LUMIA_NATIVE_SRC_DIR with the extracted trees
# (ffmpeg-6.1.2, libass-0.17.3, fribidi-1.0.16, freetype-2.13.3, harfbuzz-10.1.0)
# or set LUMIA_NATIVE_TARBALL_DIR to a directory holding the pinned tarballs.
set -eu
HERE=$(cd "$(dirname "$0")"; pwd)
SRC=${LUMIA_NATIVE_SRC_DIR:-$HERE/.deps/src}
DL=${LUMIA_NATIVE_TARBALL_DIR:-$HERE/.deps/downloads}
mkdir -p "$SRC" "$DL"

# name|url|sha256
SOURCES="
ffmpeg-6.1.2|https://ffmpeg.org/releases/ffmpeg-6.1.2.tar.xz|3b624649725ecdc565c903ca6643d41f33bd49239922e45c9b1442c63dca4e38
libass-0.17.3|https://github.com/libass/libass/releases/download/0.17.3/libass-0.17.3.tar.xz|eae425da50f0015c21f7b3a9c7262a910f0218af469e22e2931462fed3c50959
fribidi-1.0.16|https://github.com/fribidi/fribidi/releases/download/v1.0.16/fribidi-1.0.16.tar.xz|1b1cde5b235d40479e91be2f0e88a309e3214c8ab470ec8a2744d82a5a9ea05c
freetype-2.13.3|https://download.savannah.gnu.org/releases/freetype/freetype-2.13.3.tar.xz|0550350666d427c74daeb85d5ac7bb353acba5f76956395995311a9c6f063289
harfbuzz-10.1.0|https://github.com/harfbuzz/harfbuzz/releases/download/10.1.0/harfbuzz-10.1.0.tar.xz|6ce3520f2d089a33cef0fc48321334b8e0b72141f6a763719aaaecd2779ecb82
"
echo "$SOURCES" | while IFS='|' read -r name url sha; do
  [ -n "$name" ] || continue
  if [ -d "$SRC/$name" ]; then echo "have $name"; continue; fi
  tarball="$DL/$name.tar.xz"
  if [ ! -f "$tarball" ]; then
    echo "fetch $url"
    curl -fL --retry 3 -o "$tarball.tmp" "$url"
    mv "$tarball.tmp" "$tarball"
  fi
  echo "$sha  $tarball" | sha256sum -c -
  tar -xJf "$tarball" -C "$SRC"
  echo "extracted $name"
done
echo "sources in $SRC"
