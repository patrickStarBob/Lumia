# Lumia Player 1.0-alpha (versionCode 10)

Native Android player: Kotlin + Jetpack Compose (Material 3, Material You, dark/light), Media3 1.5.1 ExoPlayer,
MediaSessionService, PiP, FFmpeg software fallback, Zig DSP. Grown from Lumia Player 0.9-test (left untouched in ../app).

applicationId `bob.lumia.play` (new), so it installs next to the 0.9 test build (`bob.lumia.play`).

## Layout
- `app/src/main/java/bob/lumia/play/`
  - `MainActivity.kt` library / settings / licences; `library/` MediaStore browser, stream dialog
  - `player/` PlayerActivity (PiP, rotation, background), PlayerScreen (Compose UI, gestures), PlayerSheets (menus),
    PlayerHolder (one shared ExoPlayer, decoder fallback, Lumia effect, resume, sleep), PlaybackService (MediaSession),
    LumiaRenderersFactory, Ambient.kt, SeekPreview.kt, TuneUi.kt, Lumia.kt (modes + Auto by source fps)
  - `subs/` SubCharset (encoding detection), SubtitleLoader (external + same-name), DelayedTextRenderer (sync)
  - `audio/` StableVolumeProcessor (Media3 AudioProcessor) + ZigDsp (JNI)
  - `ShaderChainEffect.java`, `MpvHookShader.java`, `TuneBench.java`, `FpsMeter.java`: the v0.9 Lumia pipeline, unchanged
- `app/src/main/java/androidx/media3/decoder/ffmpeg/`: Media3 FFmpeg audio extension (Apache-2.0, copied from 1.5.1,
  FfmpegLibrary.java modified) + our LumiaFfmpegVideoDecoder / LumiaFfmpegVideoRenderer
- `native/zig/stablevol.zig`: stable-volume DSP in Zig (JNI, no libc). `zig test stablevol.zig` runs its unit test.
- `native/ffmpeg/`: ffmpeg_jni.cc (Media3, audio) + lumia_ffvideo.c (ours: video decode + ANativeWindow YV12 render)
- `native/build_native.sh`: builds all .so into app/src/main/jniLibs with Zig.
- `build_ffmpeg_zig.sh` (copy of tools/build_ffmpeg_zig.sh): LGPL FFmpeg 6.1.2, shared libs, decoders only.

## Build
1. FFmpeg: `tools/build_ffmpeg_zig.sh` (needs tools/zig-aarch64-linux-0.14.1, tools/ndk-sysroot = NDK r27c sysroot,
   tools/bin wrappers: make, nm (pyelftools), strip, ar, ranlib, *-android-cc).
2. Native: `native/build_native.sh`
3. APK: `./gbuild.sh :app:assembleRelease /tmp/log` (release = R8 + resource shrinking, test-key signed).

## Software decoder coverage (FFmpeg 6.1.2, LGPL, no GPL parts)
- Audio (Media3 FfmpegAudioRenderer): AAC, MP3/MP2, AC-3, E-AC-3 (incl. JOC as plain E-AC-3), DTS core (DTS-HD as core),
  TrueHD/MLP, FLAC, ALAC, Vorbis, Opus, AMR-NB/WB, G.711 µ/A-law.
- Video (our LumiaFfmpegVideoRenderer): H.264, HEVC (8 and 10-bit; 10-bit is shown as 8-bit), VP8, VP9 (profile 0/2),
  MPEG-4 Part 2 (DivX/Xvid), MPEG-2, MPEG-1, H.263. Not covered: AV1 (needs dav1d), VC-1, ProRes, any DRM.
- Lumia shaders only run on the MediaCodec path; with software video they are off (the menu says so).
- Decoder modes: hardware first with software fallback (default: FFmpeg renderers after MediaCodec; on a decoder
  init/decode error the player is rebuilt with FFmpeg preferred and resumes at the same position), hardware only,
  software preferred.

## 1.0-alpha2 (versionCode 11)
- Rotation / ambient on the hardware (Lumia effects) path: Media3 1.5.1 never calls onVideoSizeChanged when video effects
  are set (MediaCodecVideoRenderer's VideoSink listener is a no-op), so the shape now comes from the track Format
  (width, height, pixel ratio, rotationDegrees) and from the Lumia pipeline's configured output size
  (`PlayerHolder.displayAspect`). Ambient on the Lumia path samples the shader output: 64x36 draw + async PBO read on the
  GL thread every 250 ms (`ShaderChainEffect.setAmbientSampling`), PixelCopy (background thread) otherwise.
- Decoder switch SW -> HW/Auto: every player rebuild gets a NEW PlayerView/SurfaceView (`PlayerHolder.surfaceGen`),
  in the order of `runRebuild()` (PlayerLogic.kt): detach surface, release old player + effects, new surface, build,
  restore position. The FFmpeg path's ANativeWindow CPU connection stays on a Surface for its whole life, which made
  eglCreateWindowSurface fail with EGL_BAD_ALLOC (0x3003).
- Errors: full cause chain (class names, codec name + diagnostics, Lumia state, top stack frame) in logcat (tag Lumia) and
  in the stats overlay; transient errors retry silently first (`RetryPolicy`). Release keeps Media3 class names and
  line numbers; `mapping.txt` is saved next to each APK in out/.
- Rotate button: Auto (follow video) / Landscape / Portrait, kept for the app session.
- Unit tests: `./gbuild.sh :app:testReleaseUnitTest /tmp/log` (PlayerLogicTest).
- Audit: allowBackup=false + data extraction rules, network security config, PlaybackService accepts only own/trusted
  controllers, VIEW intents validated (UriPolicy), JNI bounds checks in Zig + FFmpeg glue, subtitle size cap (16 MB),
  EmojiCompat auto-init removed (it can fetch a font through Play Services), LeakCanary in debug builds only.

## 1.0-alpha3 (versionCode 12)
- **Source fps (bug fix)**: `player/SourceFps.kt` (+ `FpsProbe.kt`, `InputPtsTap.kt`). Order: Format.frameRate → container
  (MediaExtractor KEY_FRAME_RATE / MediaMetadataRetriever frame count ÷ duration / CAPTURE_FRAMERATE) → ffprobe (no
  libavformat shipped: tier empty) → HLS FRAME-RATE / DASH @frameRate → median of decoder *input* PTS deltas (first 32
  samples). Output/render timing is never used. Auto starts on Mali 60 v2 and switches once (AutoChainLatch) if the
  source is ≤ 31 fps. Stats: `src fps 59.94 (container)`.
- **External audio**: `ExternalAudio.kt`, `OffsetMediaSource.java` (own offset period), `DtsFileExtractor.kt` (raw .dts),
  MergingMediaSource in `PlayerHolder.setSource()`. Same-name auto-load, picker, ±50 ms / ±0.5 s delay (applied by a
  re-prepare 0.6 s after the last tap), per-video memory in `Stores.videoPrefs`.
- **libass**: `native/libass/` (build_libass.sh, lumia_ass_jni.c, ass_android_fonts.c), `subs/LibAss.kt` (AssEngine),
  `subs/AssRenderer.kt`, `subs/AssOverlayView.kt`, `subs/MkvAttachments.kt`. Subtitles are no longer parsed during
  extraction; Media3's TextRenderer runs its legacy decoder path for everything libass does not take.
  ASS renderer setting: libass (default) / basic.
- **Extras**: folder queue + autoplay "Up next" (`FolderQueue.kt`), skip +85 s button, preferred audio/subtitle
  languages, frame step (`frameStepTarget` in PlayerLogic.kt).
- Unit tests: `Alpha3Test.kt`, `DtsExtractorTest.kt`, `PlayerLogicTest.kt`.

## 1.0-alpha4 (versionCode 13)
- Source fps: decoder-input PTS median (first 32 samples) is always measured; if it differs from the best metadata
  value by more than 10%, PTS wins and Auto re-picks the chain once (>31 fps Mali 60 v2, <=31 Mali HQ). Metadata could
  win outright before, because PTS was the last tier. CAPTURE_FRAMERATE removed; MediaExtractor KEY_FRAME_RATE
  ("container") and MMR frame count / duration ("frames/dur") are separate tiers, both checked by PTS. The MediaCodec tap
  moved to shouldSkipDecoderInputBuffer (sees every sample, before Media3 skips pre-seek non-reference frames).
  Stats: "src fps X (tier) · pts Y · <each metadata tier> Z".
- Per-pass fixes (FBO invalidate + VBO/VAO quad + state off) are one option, off by default on Mali (John's v0.9 Tune:
  no gain), on for other GPUs until set. New pref key "passFixes". NEAREST unchanged.

## 1.0-alpha5 (versionCode 14)
- **Theme gallery** (`ui/ThemeGallery.kt`, `ui/Theme.kt`, Settings → Appearance): 10 themes of three colours each
  (primary accent, secondary accent, background) with a tag: Obsidian Amber (Cinema), Minimal Slate (Minimal), Paper
  Editorial (Light), Cyber Matrix (Futuristic), Sakura Night (Anime), Midnight Cyan (Futuristic), Emerald Studio
  (Studio), Solar Sunset (Anime), Synth Violet (Futuristic), Nordic Ice (Light); plus Material You (dynamic, Android 12+)
  and System default (Lumia violet), which follow the Mode setting (system/light/dark). `ThemePalette.build()` derives every
  M3 role (containers, surface steps, outline, inverse, error) with WCAG contrast floors (text >= 7:1, accents >= 3:1,
  on-colours >= 4.5:1). Player and embed screen use the dark variant (a light theme gets a dark tinted surface, same
  accents); play button, Skip OP and seek bar use the theme's primary. Pref key `themeId` ("" = follow the alpha4
  "dynamicColor" switch). Own palette and code; only the names came from John's screenshot.
- **Skip OP**: the +85 s button is now "Skip OP"; Settings slider 30..150 s (step 5, default 85), same key `skipSeconds`.
- **Default subtitle font** (`subs/SubFont.kt`): System default / Sans / Serif / Monospace / a picked .ttf/.otf (SAF,
  copied to files/fonts/, max 40 MB, family name read from the font's name table by `FontFile`). Media3 text subtitles:
  CaptionStyleCompat typeface. libass: new JNI `nSetDefaultFamily` (native/libass/lumia_ass_jni.c, libs rebuilt) sets
  libass's default family, which libass only uses when the family an ASS style names is not found, so ASS style fonts
  are never overridden. A picked file is added to libass as a memory font and named by its family.
- **Embed mode** (`embed/`; FAB "Embed" next to "Stream URL"): paste an https link or an `<iframe>` tag; `EmbedInput`
  takes the src (entities decoded), https only, no credentials, and `UriPolicy.isLocalHost` rejects loopback/private/
  link-local/CGNAT/multicast IPv4 (every Chromium form: hex, octal, short, integer), IPv6 loopback/ULA/link-local/
  mapped/NAT64 and local names. `EmbedActivity` (not exported, own task, PiP) loads it in a WebView: the page plays its
  own video with its own requests. Nothing extracts stream URLs, nothing goes to Media3, headers and User-Agent are
  untouched, nothing is remembered per domain.
  Privacy: third-party cookies off; `TrackerBlocklist` (~150 analytics/ad/pop-under hosts, parent-domain match, not
  applied to the page's own site) answered with an empty response in shouldInterceptRequest, counted as "Blocked N
  trackers"; literal private/loopback hosts blocked the same way; camera/mic/MIDI permission requests denied
  (protected-media ID granted so DRM plays as the page allows), geolocation denied, no file chooser, no file/content
  access, mixed content never, pop-ups dropped, script redirects of the top page to another site without a tap blocked;
  Safe Browsing on; site data cleared on exit (toggle). Document-start script in all frames
  (`WebViewCompat.addDocumentStartJavaScript`): optional WebRTC removal (RTCPeerConnection etc.) and optional "reduce
  fingerprinting" (per-site noise on 2D canvas readback, hardwareConcurrency 4, deviceMemory 4, screen = viewport).
  Lumia controls: `EmbedScripts.CONTROL` runs in the top frame and same-origin iframes only and talks to the app through
  an origin-bound bridge (`WebViewCompat.addWebMessageListener`, allowed origin = the embed's origin, so cross-origin
  frames never get it); it finds the playing `<video>` and applies play/pause, ±10 s, double-tap ±N s (fullscreen),
  speed, Skip OP and requestFullscreen. No reachable video within 6 s → "Controls unavailable for this embed; use the
  page's own player", and the page still plays. Full screen: our box fullscreen (landscape, gestures, "Touch page"
  hands touches back to the page) and the page's own fullscreen through onShowCustomView (landscape).
- Dependency: androidx.webkit 1.12.1 (Apache-2.0, in NOTICES). Unit tests: `Alpha5Test.kt` (14 new; 43 total).
- **Stream type auto-detection** (`player/StreamType.kt`, stream URL dialog only: URLs the user types or pastes):
  extension first (.m3u8 → HLS, .mpd → DASH, .ism / .ism/Manifest → SmoothStreaming when
  media3-exoplayer-smoothstreaming is present (it is not a dependency today, so it plays as progressive), known media
  extensions → progressive). No clear extension: one HEAD request, then GET `Range: bytes=0-1023` if HEAD fails or gives
  nothing useful; Content-Type application/vnd.apple.mpegurl, application/x-mpegURL, audio/mpegurl → HLS;
  application/dash+xml → DASH; video/*, audio/* → progressive (its MIME is passed on). Still unclear: first bytes
  (#EXTM3U → HLS, <MPD → DASH), else progressive. Platform default User-Agent, no other headers. The result goes into
  `MediaItem.setMimeType`, shows in the dialog ("Type: HLS (content-type)") and in the stats overlay ("Stream: ...") and is
  remembered for URL-history entries. Embed mode never hands anything to Media3.

## 1.0-alpha6 (versionCode 15) — nocturne embed swap + privacy shields
- **Embed feature swapped**: alpha5's WebView-only embed mode is replaced by nocturne's **Direct Embed
  Bridge** (`embed/EmbedBridge.kt`, ported from nocturne's `EmbedStreamExtractor` + learned-domain rules).
  Paste an https link or `<iframe>`: the page is resolved statically first (shielded fetch, no JS run,
  2 MiB cap; og:video / `<video>` / JSON / JS / data-attribute / raw manifest URLs), and direct
  HLS/DASH/MP4/WebM/MKV streams play in the native Lumia player. When the page exposes nothing static, the
  sandboxed WebView embed playback watches its network requests and hands the first captured playlist to the
  native player with the session Referer/Origin/User-Agent headers (`StreamHeaderVault`, in-memory only).
  Auto-handoff toggle; the page can still be played in the sandbox with Lumia controls as a fallback.
- **Adaptive learning** (local only, Settings → Embed bridge & privacy shields, forget/clear there):
  per embed parent-domain rule — preferred format, primary+alt CDN hosts, generalized path hint
  (id-like segments become `*`, signed URLs are never stored), header mode, masking profile.
  Learned matches auto-play while playback is not failing; player READY/error feedback confirms or
  demotes a rule; hosts whose static extraction keeps failing go embed-playback-first (retested weekly).
- **Privacy shields**: Lumia already had the WebView side (tracker blocklist, private-host blocking,
  fingerprint noise, WebRTC block, third-party cookies off, clear-on-exit, no backup, no telemetry).
  Alpha6 adds nocturne's native-request side (`embed/PrivacyShield.kt`): fingerprint masking with
  generic UA profiles (Firefox desktop / Minimal / Chrome neutral), cookie + Client-Hints +
  X-Requested-With + X-Android-*/device/session header stripping, Referer/Origin stripped on generic
  streams and kept only for embed sessions, no-cookie/no-cache OkHttp, and a DNS-rebinding guard
  (public name must not resolve private) on every embed request. Masking also applies to pasted stream
  URLs (toggle in Settings; LAN/http user streams still work). Embed playback is https-only.
- **Signing**: the alpha5 test key was not in the source zip. Alpha6 is signed with a NEW key
  48:3E:2D:A2:BA:31:82:D4:0C:30:57:9E:7F:43:E3:D9:A9:D1:BA:4D:37:9F:EF:90:66:53:8E:3F:E2:B7:EA:E7).
- **Native libs rebuilt** (the zip had no jniLibs), arm64-v8a only: FFmpeg 6.1.2 LGPL decoders-only
  (libavcodec/libavutil/libswresample + libffmpegJNI), libass 0.17.3 + FriBidi (liblumiaass/libfribidi),
  Zig stable-volume DSP (liblumiadsp). armeabi-v7a installs without native libs and falls back to
  MediaCodec/basic ASS/no Zig DSP, as the code already guards.
- Build here: AGP 8.13.2, compileSdk 36 (targetSdk stays 35), Gradle 8.13, JDK 17 (`./gbuild.sh`).
- Dependencies added: media3-datasource-okhttp 1.5.1, okhttp 4.12.0 (Apache-2.0).
- Unit tests: `Alpha6Test.kt` (bridge classification, shield headers/validation, profiles, path hints).
