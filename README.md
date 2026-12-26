<p align="center"><img src="docs/logo.svg" alt="Lumia Player logo" width="160"></p>

# Lumia Player

Lumia Player — lightweight anime-first video player with on-device AI enhancement, Direct Embed Bridge with adaptive learning, privacy shields, subtitle capture, and quality control. Plays local files, streams, and embeds natively.

Package: `bob.lumia.play` · Version 1.0.1 · Android 7.0+ (API 24), arm64-v8a

## Features

- **Embed playback** — paste an embed link or `<iframe>` and watch it in Lumia's native player, with full player controls.
- **Adaptive learning** — Lumia remembers how a site serves its videos, so the next one from the same site starts faster.
- **Privacy shields** — tracker blocking, fingerprint masking (generic User-Agent profiles, stripped device/cookie/client-hint headers), DNS-rebinding guard, https-only embed playback, clear-on-exit, no telemetry, no backup.
- **On-device AI enhancement** — Anime4K CNN restore/upscale shader chains (inbuilt models, no cloud, no downloads), tuned for weak GPUs, plus ambient mode.
- **Subtitles** — subtitle tracks from embed pages are picked up and shown natively; full ASS/SSA rendering via libass, external/sibling subtitles, charset detection.
- **Quality picker** — switch rendition any time from the main player, or leave it on Auto.
- **Broad stream compatibility** — HLS, DASH, MP4 and more, including streams served in unusual formats other players reject.
- **Player** — Media3/ExoPlayer with FFmpeg software-decoder fallback, PiP, background audio, gestures, seek preview, folder queue, skip-OP button, stable-volume DSP.
- **Faster — Zig backend** 😎 — the hot paths run on a native Zig backend, so Lumia stays fast and light even on weak hardware. Yes, Zig. We brag about it.
- **Lightweight** — ~5 MB APK, no Google Play services, no accounts.

## Download

Grab the APK from the [Releases](https://github.com/patrickStarBob/Lumia/releases) page.

## Build

Requirements: JDK 17, Android SDK (platform 36) + NDK, Zig 0.13+.

Native libraries build entirely from pinned upstream sources — Zig wraps
FFmpeg, libass, FriBidi, FreeType and HarfBuzz, and compiles the DSP.
No prebuilt `.so` ships in this repo:

```sh
bash native/build-all.sh        # fetch pinned sources (SHA-256 verified) + build .so files
./scripts/decode-icons.sh       # launcher icons (images only)
./gradlew :app:assembleRelease
./gradlew :app:testReleaseUnitTest
```

Release signing is opt-in via environment variables — no keystore or password is
committed to this repository:

```sh
export LUMIA_KEYSTORE=/path/to/your.keystore
export LUMIA_STORE_PASSWORD=...
export LUMIA_KEY_ALIAS=...
export LUMIA_KEY_PASSWORD=...
./gradlew :app:assembleRelease
```

Without those variables the release build is signed with the debug key (installable,
but not update-compatible with a properly signed release).

Native build details: see `native/README.md`. F-Droid recipe draft: `fdroid/bob.lumia.play.yml`.

## Licence

Apache-2.0 (see `LICENSE`). Third-party components (Media3, FFmpeg LGPL, libass,
FriBidi, FreeType, HarfBuzz, Anime4K shaders) keep their own licences — see
`app/src/main/assets/licences/NOTICES.txt`.
