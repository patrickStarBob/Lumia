# F-Droid — Lumia Player (`bob.lumia.play`)

Native libraries build entirely from pinned upstream sources with Zig:
`bash native/build-all.sh` (zig cc wraps FFmpeg 6.1.2 / libass 0.17.3 /
FriBidi 1.0.16 / FreeType 2.13.3 / HarfBuzz 10.1.0; `stablevol.zig` DSP).
No prebuilt `.so` or base64 native binary ships in the repo. Launcher icons
remain base64 images only (`scripts/decode-icons.sh`).

Recipe draft: `fdroid/bob.lumia.play.yml`. Validated 2026-12-27 by a clean
simulation (`~/workspace/lumia-fdroid-sim/`): tree copied without
`.gradle`/`build`/decoded icons/built `.so`, pinned source trees
pre-populated into `native/.deps/src` (libass un-patched to pristine first),
then decode-icons + `JOBS=2 bash native/build-all.sh` with proxies unset
(offline: `fetch-sources.sh` printed "have …" ×5, no network), then
`assembleRelease` + `testReleaseUnitTest`. Result: native OK (zig 0.13.0,
NDK r28c), APK 5,741,400 B debug-signed, versionCode 17 / 1.0.1,
compileSdk 36, arm64-v8a only, tests 66/66. Caveats: Gradle deps came from
the shared local cache (cold-cache download unproven on this VM), the
wrapper distribution download fails through this VM's proxy (local Gradle
8.13 used), and tarball trees were used — srclib git trees are unproven.

Recipe fixes made in that pass: native build moved `prebuild:` → `build:`
(scanning happens after prebuild and would flag the built `.so`/icons),
`subdir: app` dropped (Gradle root is the repo root), `ndk: r28c` added
with `ANDROID_NDK_HOME=$$NDK$$`, prebuild sed strips the debug-signing
fallback so the output is the unsigned APK F-Droid expects
(`output: …/app-release-unsigned.apk`), `AutoUpdateMode: Version` (no
pattern with `UpdateCheckMode: Tags`), `AntiFeatures: Tracking` declared
for Safe Browsing, srclib revs corrected to upstream git tags
(`ffmpeg@n6.1.2`, `fribidi@v1.0.16`, `freetype@VER-2-13-3`).

Remaining before MR:
1. Tag `v1.0.1` (versionCode 17); put the tag's full commit hash in the
   recipe `commit:` (F-Droid wants a hash, not a tag name). Confirm the
   Gradle wrapper jar is actually committed.
2. Screenshots in `fastlane/metadata/android/en-US/images/phoneScreenshots/`
   (currently empty; no emulator/KVM on the build VM, so capture on phone:
   Library, Embed, Stream, Studio/enhancement screens, portrait, no
   personal files/titles visible; player screen optional, landscape ok).
3. srclibs: the five named srclibs are not known to exist in fdroiddata —
   the MR must add `srclibs/*.yml` for them (or switch to git submodules),
   and building from git trees vs the SHA-pinned tarballs is unproven.
4. Zig provisioning: zig is not in the Debian archive, so
   `sudo: apt-get install zig` will not work; proven only with zig 0.13.0.
   Needs a buildserver package or an agreed srclib route — the main
   unresolved blocker. Confirm AGP 8.13.2 + compileSdk 36 on buildserver.
5. Expect reviewer questions: MANAGE_EXTERNAL_STORAGE (sibling subtitles),
   cleartext allowed in network_security_config (user streams/LAN),
   WebView Safe Browsing contacting Google (Tracking declared), embed
   playback to user-pasted sites, base64 launcher icons in
   `binary-assets/` (scanner may want plain PNGs committed instead),
   `docs/CHANGELOG.md` still has sniffer/cloned-headers wording.
6. F-Droid signs with its own key; no cross-update with GitHub APK unless
   reproducible-build verification is set up later.

MR: fork `fdroid/fdroiddata`, branch `bob.lumia.play`, add
`metadata/bob.lumia.play.yml`, `fdroid lint` + test build, MR
`New App: bob.lumia.play`.
