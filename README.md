<p align="center"><img src="docs/logo.svg" alt="Lumia Player logo" width="160"></p>

# Lumia Player

Lumia Player — lightweight anime-first video player with on-device AI enhancement, Direct Embed Bridge with adaptive learning, privacy shields, subtitle capture, and quality control. Plays local files, streams, and embeds natively.

Package: `bob.lumia.play` · Version 1.0.0 · Android 7.0+ (API 24), arm64-v8a

## Features

- **Direct Embed Bridge** — paste an embed link or `<iframe>`; Lumia resolves or sniffs the direct HLS/DASH/MP4 stream and plays it in the native player, with cloned headers. The sniffer stops as soon as the native player opens.
- **Adaptive learning** — Lumia learns how each embed host resolves its streams (endpoint pattern included), so the next video from the same host plays directly. Sniffing stays as the fallback.
- **Privacy shields** — tracker blocking, fingerprint masking (generic User-Agent profiles, stripped device/cookie/client-hint headers), DNS-rebinding guard, https-only embed playback, clear-on-exit, no telemetry, no backup.
- **On-device AI enhancement** — Anime4K CNN restore/upscale shader chains (inbuilt models, no cloud, no downloads), tuned for weak GPUs, plus ambient mode.
- **Subtitle capture** — subtitles fetched by an embed page are captured and side-loaded in the native player; full ASS/SSA rendering via libass, external/sibling subtitles, charset detection.
- **Quality picker** — switch rendition any time from the main player, or leave it on Auto.
- **Disguised-stream support** — PNG/JPEG/GIF/WebP-wrapped segments, fake extensions, junk prefixes, gzip and XOR-obfuscated TS are unwrapped transparently.
- **Player** — Media3/ExoPlayer with FFmpeg software-decoder fallback, PiP, background audio, gestures, seek preview, folder queue, skip-OP button, stable-volume DSP.
- **Lightweight** — ~5 MB APK, no Google Play services, no accounts.

## Download

Grab the APK from the [Releases](https://github.com/patrickStarBob/Lumia/releases) page.

## Build

Requirements: JDK 17, Android SDK (platform 36), Gradle 8.13.

Binary assets (prebuilt native libraries and launcher icons) are stored base64-encoded
(`*.b64`) so the repository stays text-only; decode them first:

```sh
./scripts/decode-binaries.sh
./gbuild.sh :app:assembleRelease
./gbuild.sh :app:testReleaseUnitTest
```

Release signing is opt-in via environment variables — no keystore or password is
committed to this repository:

```sh
export LUMIA_KEYSTORE=/path/to/your.keystore
export LUMIA_STORE_PASSWORD=...
export LUMIA_KEY_ALIAS=...
export LUMIA_KEY_PASSWORD=...
./gbuild.sh :app:assembleRelease
```

Without those variables the release build is signed with the debug key (installable,
but not update-compatible with a properly signed release).

Native sources live in `native/` (FFmpeg glue, libass JNI, Zig DSP); the shipped
`.so` files are prebuilt for arm64-v8a. armeabi-v7a uses guarded fallbacks.

## Licence

Apache-2.0 (see `LICENSE`). Third-party components (Media3, FFmpeg LGPL, libass,
FriBidi, FreeType, HarfBuzz, Anime4K shaders) keep their own licences — see
`app/src/main/assets/licences/NOTICES.txt`.
