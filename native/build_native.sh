#!/bin/bash
# JNI glue + Zig DSP, arm64-v8a, zig cc / zig build-lib. Run via build-all.sh.
#   libffmpegJNI.so = ffmpeg_jni.cc + lumia_ffvideo.c, dynamically linked to FFmpeg (LGPL)
#   liblumiadsp.so  = stablevol.zig
set -eu
HERE=$(cd "$(dirname "$0")"; pwd)
WORK=${LUMIA_NATIVE_WORK:-$HERE/.deps/build}
OUT=${LUMIA_JNILIBS:-$HERE/../app/src/main/jniLibs}
FF=$WORK/ffmpeg-out/arm64-v8a; B=$WORK/jni-arm64-v8a
mkdir -p "$OUT/arm64-v8a" "$B"
aarch64-android-cc -O2 -fPIC -I"$FF/include" -c "$HERE/ffmpeg/lumia_ffvideo.c" -o "$B/lumia_ffvideo.o"
aarch64-android-cxx -O2 -fPIC -fno-exceptions -fno-rtti -I"$FF/include" -c "$HERE/ffmpeg/ffmpeg_jni.cc" -o "$B/ffmpeg_jni.o"
aarch64-android-cc -shared -fPIC -o "$OUT/arm64-v8a/libffmpegJNI.so" "$B/ffmpeg_jni.o" "$B/lumia_ffvideo.o" \
  -L"$FF/lib" -lavcodec -lavutil -lswresample -llog -landroid \
  -Wl,-Bsymbolic -Wl,-z,max-page-size=16384 -Wl,--gc-sections
for l in avcodec avutil swresample; do cp "$FF/lib/lib$l.so" "$OUT/arm64-v8a/"; done
(cd "$B" && "${ZIG:-zig}" build-lib -dynamic -O ReleaseFast -target aarch64-linux-android \
  -fPIC -fstrip -fsingle-threaded -fno-unwind-tables --name lumiadsp \
  "$HERE/zig/stablevol.zig" -femit-bin="$OUT/arm64-v8a/liblumiadsp.so")
lumia-strip "$OUT/arm64-v8a/libffmpegJNI.so" "$OUT/arm64-v8a/libavcodec.so" \
  "$OUT/arm64-v8a/libavutil.so" "$OUT/arm64-v8a/libswresample.so" "$OUT/arm64-v8a/liblumiadsp.so"
rm -f "$OUT/arm64-v8a"/*.o
ls -la "$OUT/arm64-v8a"
