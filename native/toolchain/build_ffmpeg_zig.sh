#!/bin/bash
# FFmpeg 6.1.2 LGPL shared decoders-only, arm64-v8a, zig cc + NDK sysroot.
# Normally run via ../build-all.sh (sets ZIG/NDK/SRC/WORK and the cc wrappers).
set -eu
HERE=$(cd "$(dirname "$0")"; pwd)
SRC=${LUMIA_NATIVE_SRC_DIR:-$HERE/../.deps/src}/ffmpeg-6.1.2
WORK=${LUMIA_NATIVE_WORK:-$HERE/../.deps/build}
OUT=$WORK/ffmpeg-out/arm64-v8a; B=$WORK/ffbuild-arm64-v8a
CC=aarch64-android-cc; CXX=aarch64-android-cxx
DEC="aac aac_latm mp3 mp3float mp2 mp2float ac3 eac3 dca truehd mlp flac alac vorbis opus amrnb amrwb pcm_mulaw pcm_alaw h264 hevc vp8 vp9 mpeg4 mpeg2video mpeg1video h263"
rm -rf "$B"; mkdir -p "$B" "$OUT"; cd "$B"
OPTS="--prefix=$OUT --target-os=android --arch=aarch64 --enable-cross-compile --cc=$CC --cxx=$CXX --ld=$CC --nm=${NM:-nm} --ar=${AR:-ar} --ranlib=${RANLIB:-ranlib} --strip=lumia-strip --pkg-config=false --enable-shared --disable-static --disable-stripping --disable-doc --disable-programs --disable-everything --disable-avdevice --disable-avformat --disable-swscale --disable-postproc --disable-avfilter --disable-symver --enable-swresample --disable-v4l2-m2m --disable-vulkan --disable-mediacodec --disable-jni --disable-debug --enable-pic --enable-small --extra-cflags=-O2 --extra-ldflags=-Wl,-z,max-page-size=16384"
for d in $DEC; do OPTS="$OPTS --enable-decoder=$d"; done
echo "== ffmpeg configure"
# shellcheck disable=SC2086
"$SRC/configure" $OPTS > configure.out 2>&1 || { tail -n 40 ffbuild/config.log; exit 1; }
grep -E "^(License|Enabled decoders)" -A3 configure.out | head -20
echo "== ffmpeg make -j${JOBS:-2}"
make -j"${JOBS:-2}" > make.out 2>&1 || { tail -n 40 make.out; exit 1; }
make install > install.out 2>&1
ls -la "$OUT/lib"
echo FFDONE
