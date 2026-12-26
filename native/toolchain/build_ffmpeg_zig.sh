#!/bin/bash
# Builds LGPL FFmpeg (shared libs, decoders only) for arm64-v8a and armeabi-v7a with Zig + NDK r27c sysroot.
set -e
T=/workspace/work/lumia/tools; export PATH=$T/bin:$PATH
SRC=$T/ffmpeg-6.1.2; OUT=$T/ffmpeg-out
DEC="aac aac_latm mp3 mp3float mp2 mp2float ac3 eac3 dca truehd mlp flac alac vorbis opus amrnb amrwb pcm_mulaw pcm_alaw h264 hevc vp8 vp9 mpeg4 mpeg2video mpeg1video h263"
for abi in arm64-v8a armeabi-v7a; do
  if [ $abi = arm64-v8a ]; then CC=aarch64-android-cc; ARCH=aarch64; CPU=armv8-a; EX=""; else CC=armv7-android-cc; ARCH=arm; CPU=armv7-a; EX="--enable-neon"; fi
  B=$T/ffbuild-$abi; rm -rf $B; mkdir -p $B; cd $B
  OPTS="--prefix=$OUT/$abi --target-os=android --arch=$ARCH --enable-cross-compile --cc=$CC --cxx=${CC%cc}cxx --ld=$CC --nm=nm --ar=ar --ranlib=ranlib --strip=strip --pkg-config=false \
   --enable-shared --disable-static --disable-stripping --disable-doc --disable-programs --disable-everything --disable-avdevice --disable-avformat --disable-swscale --disable-postproc --disable-avfilter --disable-symver \
   --enable-swresample --disable-v4l2-m2m --disable-vulkan --disable-mediacodec --disable-jni --disable-debug --enable-pic --enable-small --extra-cflags=-O2 $EX"
  for d in $DEC; do OPTS="$OPTS --enable-decoder=$d"; done
  echo "== $abi configure"; $SRC/configure $OPTS > configure.out 2>&1 || { tail -n 30 config.log; exit 1; }
  if [ $abi = armeabi-v7a ]; then  # clang 19 (zig 0.14) backend crash in libavcodec/neon/mpegvideo.c: drop the NEON-intrinsics file (MPEG-4/H.263 dequant only; asm NEON stays)
    sed -i "s/#define HAVE_INTRINSICS_NEON 1/#define HAVE_INTRINSICS_NEON 0/" config.h; sed -i "s/^HAVE_INTRINSICS_NEON=yes/!HAVE_INTRINSICS_NEON=yes/" ffbuild/config.mak; sed -i "s/^INTRINSICS=neon/INTRINSICS=none/" ffbuild/config.mak; fi
  grep -E "^(License|Enabled decoders)" -A3 configure.out | head -20
  echo "== $abi make"; make -j2 > make.out 2>&1 || { tail -n 40 make.out; exit 1; }
  make install > install.out 2>&1
  echo "== $abi done"; ls -la $OUT/$abi/lib
done
echo ALLDONE
