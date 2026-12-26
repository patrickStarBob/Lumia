# F-Droid — Lumia Player (`bob.lumia.play`)

Native libraries build entirely from pinned upstream sources with Zig:
`bash native/build-all.sh` (zig cc wraps FFmpeg 6.1.2 / libass 0.17.3 /
FriBidi 1.0.16 / FreeType 2.13.3 / HarfBuzz 10.1.0; `stablevol.zig` DSP).
No prebuilt `.so` or base64 native binary ships in the repo. Launcher icons
remain base64 images only (`scripts/decode-icons.sh`).

Recipe draft: `fdroid/bob.lumia.play.yml` — srclibs pins the five upstream
trees, prebuild copies them into `native/.deps/src` and runs the Zig build
offline, then Gradle. Packager note: buildserver needs a `zig` compiler
(0.13+) plus NDK sysroot in prebuild.

Remaining before MR:
1. Tag `v1.0.1` (versionCode 17) on the commit with this build system.
2. Screenshots in `fastlane/metadata/android/en-US/images/phoneScreenshots/`.
3. Confirm buildserver zig availability / AGP 8.13.2 + compileSdk 36.
4. Expect reviewer questions: MANAGE_EXTERNAL_STORAGE, WebView Safe
   Browsing contacting Google, embed playback to user-pasted sites.
5. F-Droid signs with its own key; no cross-update with GitHub APK unless
   reproducible-build verification is set up later.

MR: fork `fdroid/fdroiddata`, branch `bob.lumia.play`, add
`metadata/bob.lumia.play.yml`, `fdroid lint` + test build, MR
`New App: bob.lumia.play`.
