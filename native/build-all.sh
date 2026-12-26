#!/bin/bash
# Lumia native build — everything from source, Zig wraps it all:
#   FFmpeg 6.1.2 (LGPL shared decoders) + JNI glue   -> libavcodec/libavutil/libswresample/libffmpegJNI
#   FriBidi 1.0.16 (LGPL shared)                     -> libfribidi
#   libass 0.17.3 + FreeType 2.13.3 + HarfBuzz 10.1.0 (static inside) + JNI -> liblumiaass
#   stablevol.zig (Zig DSP)                          -> liblumiadsp
# Compiler is `zig cc` / `zig c++` (clang) against the Android NDK sysroot (API 24, arm64-v8a).
# No prebuilt .so is shipped in the repo; this script is the only way they are made.
#
# Env:
#   ZIG                    zig binary (default: zig on PATH)
#   ANDROID_NDK_HOME|NDK   NDK root (default: $ANDROID_HOME/ndk/* newest, else ~/android-tools/sdk/ndk/*)
#   LUMIA_NATIVE_SRC_DIR   extracted pinned sources (default native/.deps/src; fetched if missing)
#   LUMIA_NATIVE_WORK      build dir (default native/.deps/build)
#   LUMIA_JNILIBS          output dir (default app/src/main/jniLibs)
#   JOBS                   parallel jobs (default 2; keep low on small builders)
set -eu
HERE=$(cd "$(dirname "$0")"; pwd); ROOT=$(cd "$HERE/.."; pwd)
export ZIG=${ZIG:-zig}
command -v "$ZIG" >/dev/null || { echo "zig not found (set ZIG=)"; exit 1; }
NDK=${ANDROID_NDK_HOME:-${NDK:-}}
if [ -z "$NDK" ]; then
  for d in "${ANDROID_HOME:-$HOME/android-tools/sdk}"/ndk/* "$HOME/android-tools/sdk/ndk/"*; do
    [ -d "$d/toolchains/llvm" ] && NDK=$d
  done
fi
[ -n "$NDK" ] && [ -d "$NDK/toolchains/llvm" ] || { echo "Android NDK not found (set ANDROID_NDK_HOME=)"; exit 1; }
export NDK
export LUMIA_NATIVE_SRC_DIR=${LUMIA_NATIVE_SRC_DIR:-$HERE/.deps/src}
export LUMIA_NATIVE_WORK=${LUMIA_NATIVE_WORK:-$HERE/.deps/build}
export LUMIA_JNILIBS=${LUMIA_JNILIBS:-$ROOT/app/src/main/jniLibs}
export JOBS=${JOBS:-2}
mkdir -p "$LUMIA_NATIVE_WORK/bin" "$LUMIA_JNILIBS/arm64-v8a"

# --- zig cc wrappers pinned to NDK sysroot, API 24, arm64
SYSROOT=$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot
[ -d "$SYSROOT" ] || SYSROOT=$(echo "$NDK"/toolchains/llvm/prebuilt/*/sysroot)
cat > "$LUMIA_NATIVE_WORK/libc-aarch64.txt" <<EOF
include_dir=$SYSROOT/usr/include
sys_include_dir=$SYSROOT/usr/include/aarch64-linux-android
crt_dir=$SYSROOT/usr/lib/aarch64-linux-android/24
msvc_lib_dir=
kernel32_lib_dir=
gcc_dir=
EOF
for pair in "aarch64-android-cc:cc" "aarch64-android-cxx:c++"; do
  name=${pair%%:*}; mode=${pair##*:}
  cat > "$LUMIA_NATIVE_WORK/bin/$name" <<EOF
#!/bin/sh
export ZIG_LIBC=$LUMIA_NATIVE_WORK/libc-aarch64.txt
exec $ZIG $mode -fno-sanitize=all -target aarch64-linux-android --sysroot=$SYSROOT -L$SYSROOT/usr/lib/aarch64-linux-android/24 -L$SYSROOT/usr/lib/aarch64-linux-android "\$@"
EOF
  chmod +x "$LUMIA_NATIVE_WORK/bin/$name"
done
cat > "$LUMIA_NATIVE_WORK/bin/lumia-strip" <<EOF
#!/bin/sh
for f in "\$@"; do case "\$f" in -*) continue;; esac
  $ZIG objcopy --strip-all "\$f" "\$f.strip.tmp" && mv "\$f.strip.tmp" "\$f"; done
EOF
chmod +x "$LUMIA_NATIVE_WORK/bin/lumia-strip"
export PATH="$LUMIA_NATIVE_WORK/bin:$PATH"
echo "zig: $($ZIG version)  ndk: $NDK"

bash "$HERE/fetch-sources.sh"
bash "$HERE/toolchain/build_ffmpeg_zig.sh"
bash "$HERE/libass/build_libass.sh"
bash "$HERE/build_native.sh"
echo "== native libs"; ls -la "$LUMIA_JNILIBS/arm64-v8a"
