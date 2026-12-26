#!/bin/bash
# Builds the app's native libs with Zig (clang 19) against the NDK r27c sysroot:
#   libffmpegJNI.so  = Media3 ffmpeg_jni.cc (audio) + lumia_ffvideo.c (video), linked dynamically to FFmpeg (LGPL)
#   libavcodec.so libavutil.so libswresample.so  (from tools/build_ffmpeg_zig.sh)
#   liblumiadsp.so     = stable-volume DSP written in Zig (JNI)
set -e
T=/workspace/work/lumia/tools; export PATH=$T/bin:$PATH
HERE=$(cd $(dirname $0); pwd); OUT=$HERE/../app/src/main/jniLibs; Z=$T/zig-aarch64-linux-0.14.1/zig
for abi in arm64-v8a armeabi-v7a; do
  if [ $abi = arm64-v8a ]; then CC=aarch64-android-cc; CXX=aarch64-android-cxx; ZT=aarch64-linux-android; ZC=""; else CC=armv7-android-cc; CXX=armv7-android-cxx; ZT=arm-linux-androideabi; ZC="-mcpu=generic+v7a+neon+vfp3"; fi
  FF=$T/ffmpeg-out/$abi; mkdir -p $OUT/$abi; B=/tmp/lumianative-$abi; mkdir -p $B
  $CC -O2 -fPIC -I$FF/include -c $HERE/ffmpeg/lumia_ffvideo.c -o $B/lumia_ffvideo.o
  $CXX -O2 -fPIC -fno-exceptions -fno-rtti -I$FF/include -c $HERE/ffmpeg/ffmpeg_jni.cc -o $B/ffmpeg_jni.o
  $CC -shared -fPIC -o $OUT/$abi/libffmpegJNI.so $B/ffmpeg_jni.o $B/lumia_ffvideo.o -L$FF/lib -lavcodec -lavutil -lswresample -llog -landroid -Wl,-Bsymbolic -Wl,-z,max-page-size=16384 -Wl,--gc-sections
  for l in avcodec avutil swresample; do cp $FF/lib/lib$l.so $OUT/$abi/; done
  (cd $B && $Z build-lib -dynamic -O ReleaseFast -target $ZT $ZC -fPIC -fstrip -fsingle-threaded -fno-unwind-tables --name lumiadsp $HERE/zig/stablevol.zig -femit-bin=$OUT/$abi/liblumiadsp.so)
  rm -f $OUT/$abi/*.o; strip $OUT/$abi/*.so
done
ls -la $OUT/*
