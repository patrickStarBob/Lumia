# Lumia native build — Zig wraps everything 😎

No prebuilt `.so` ships in this repository. One script builds all native
libraries from pinned upstream sources, with Zig as the compiler:

```sh
# needs: zig 0.13+ on PATH (or ZIG=/path/to/zig), Android NDK (ANDROID_NDK_HOME)
bash native/build-all.sh
```

What it builds (arm64-v8a, API 24, 16 KB page size):

| Library | Source | Licence |
|---|---|---|
| `libavcodec.so`, `libavutil.so`, `libswresample.so` | FFmpeg 6.1.2, decoders only, shared | LGPL-2.1+ |
| `libffmpegJNI.so` | `native/ffmpeg/` glue, dynamically linked to FFmpeg | Apache-2.0 |
| `libfribidi.so` | FriBidi 1.0.16, shared | LGPL-2.1+ |
| `liblumiaass.so` | libass 0.17.3 + FreeType 2.13.3 + HarfBuzz 10.1.0 static inside, `native/libass/` JNI + Android font provider | ISC / FTL / MIT |
| `liblumiadsp.so` | `native/zig/stablevol.zig` stable-volume DSP | Apache-2.0 |

How: `fetch-sources.sh` downloads the five pinned tarballs and verifies
SHA-256 (offline: pre-populate `LUMIA_NATIVE_SRC_DIR` with the extracted
trees — that's what the F-Droid recipe's `srclibs:` does). `build-all.sh`
generates `zig cc`/`zig c++` wrappers against the NDK sysroot, then runs
FFmpeg's configure/make, the libass source-list build, the JNI glue and
`zig build-lib` for the DSP. Output lands in `app/src/main/jniLibs/arm64-v8a/`
(gitignored).

Env knobs: `ZIG`, `ANDROID_NDK_HOME`, `LUMIA_NATIVE_SRC_DIR`,
`LUMIA_NATIVE_TARBALL_DIR`, `LUMIA_NATIVE_WORK`, `LUMIA_JNILIBS`, `JOBS`.
