Toolchain used for the native libraries (host: Linux aarch64, no NDK toolchain needed):
- Zig 0.14.1 (clang 19) as C/C++ compiler and linker.
- Android NDK r27c sysroot only (headers + API 24 stubs), fetched without the 650 MB zip:
  `python3 remote_zip.py https://dl.google.com/android/repository/android-ndk-r27c-linux.zip ndk-sysroot 'sysroot/usr/(include/(?!(x86_64|i686)-)|lib/(aarch64-linux-android|arm-linux-androideabi)/(24/|[^/]+\.(a|o)$))'`
  then symlink lib/<triple>/{libc,libdl,libm}.a into lib/<triple>/24/ (configure test links only).
- GNU make 4.4.1 built with zig cc; `nm` is a small pyelftools script; `strip` wraps `zig objcopy --strip-all`.
- *.wrapper files are the compiler wrappers (copy to tools/bin without the suffix).
- build_ffmpeg_zig.sh: FFmpeg 6.1.2 LGPL, shared, decoders only. ../build_native.sh: JNI + Zig DSP libs.
