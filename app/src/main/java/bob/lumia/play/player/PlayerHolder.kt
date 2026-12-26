package bob.lumia.play.player

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Format
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import bob.lumia.play.embed.ShieldedHttp
import bob.lumia.play.embed.StreamHeaderVault
import bob.lumia.play.embed.CapturedSubtitle
import bob.lumia.play.embed.LearnedRules
import bob.lumia.play.embed.PrivacyShield
import bob.lumia.play.FpsMeter
import bob.lumia.play.Settings
import bob.lumia.play.ShaderChainEffect
import bob.lumia.play.Stores
import bob.lumia.play.audio.StableVolumeProcessor
import bob.lumia.play.subs.AssEngine
import bob.lumia.play.subs.MkvAttachments
import bob.lumia.play.subs.SubtitleLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * One ExoPlayer for the whole app, shared by PlayerActivity (video surface, UI) and PlaybackService (media session,
 * notification, lock screen, background audio). Holds the Lumia effect, the stable-volume processor and the
 * decoder-fallback logic.
 */
@UnstableApi
object PlayerHolder {
    val playerFlow = MutableStateFlow<ExoPlayer?>(null)
    val player: ExoPlayer? get() = playerFlow.value

    val stableVolume = StableVolumeProcessor()
    private var effect: ShaderChainEffect? = null
    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())

    // current item
    var currentUri: Uri? = null; private set
    val title = MutableStateFlow("")
    private val extSubs = mutableListOf<MediaItem.SubtitleConfiguration>()
    val externalSubLabels = MutableStateFlow<List<String>>(emptyList())

    // decoder state
    /** True while this item runs with FFmpeg preferred (forced by setting, or after a hardware failure). */
    val softwareActive = MutableStateFlow(false)
    private var swFallbackForItem = false
    val videoDecoderName = MutableStateFlow("")
    val audioDecoderName = MutableStateFlow("")
    /** Red error text for the UI: only for errors that did not recover. */
    val error = MutableStateFlow<String?>(null)
    /** Grey "recovering" note while a transient error is being retried (second retry on). */
    val recovering = MutableStateFlow<String?>(null)
    /** Last error with its full cause chain (also in logcat, tag Lumia, and in the stats overlay). */
    val lastError = MutableStateFlow("")
    private val retry = RetryPolicy()

    /** Display aspect (w/h) of the current video, 0 = unknown. Fed from the track Format, VideoSize and the Lumia output. */
    val displayAspect = MutableStateFlow(0f)
    private var aspectFromEffect = false
    /** rotationDegrees of the current video Format: with a rotated source the Lumia output shape is not trusted. */
    private var formatRotation = 0
    /** Bumped on every player rebuild: the UI creates a fresh SurfaceView for the new player (see runRebuild). */
    val surfaceGen = MutableStateFlow(0)

    // Lumia state (shown in stats and the Lumia menu)
    val lumiaLabel = MutableStateFlow("")
    val pipeline = MutableStateFlow("")
    val gpuLine = MutableStateFlow("")
    val gpuName = MutableStateFlow("")
    /** Output-side rate measured by the Lumia effect: stats only, never used to pick a chain (1.0-alpha3 fps bug). */
    @Volatile var effectFps = 0f
    /** Rendered-frame rate (VideoFrameMetadataListener): stats only, never used to pick a chain. */
    val playerFps = FpsMeter()
    /** Source fps of the current item, from the source only (format, container, manifest, decoder input PTS). */
    val sourceFps = SourceFpsResolver()
    private val autoLatch = AutoChainLatch()
    val sourceFpsLine = MutableStateFlow(SourceFpsResolver.statsLine(null))
    /** 1.0-alpha5: "Stream: HLS (content-type)" for network URLs, "" for local files. */
    val streamTypeLine = MutableStateFlow("")
    private var streamType: StreamType.Result? = null
    /** True while the current item came from the embed bridge: strict shield (https + DNS guard + cloned headers). */
    var embedSession = false; private set
    private var embedHost: String? = null
    private var embedFormat: String? = null
    private var embedFeedbackSent = false
    private var itemSerial = 0
    // PlayerActivity instances alive (refcounted: rotation creates the new one before destroying
    // the old). PlaybackService consults this so its onDestroy never releases the player under a UI.
    @Volatile private var activityRefs = 0
    val hasLiveActivity: Boolean get() = activityRefs > 0
    fun onPlayerActivityCreated() { activityRefs++ }
    fun onPlayerActivityDestroyed() { if (activityRefs > 0) activityRefs-- }
    // async per-item work, cancelled/replaced when the item changes or playback stops
    private var fontsJob: kotlinx.coroutines.Job? = null
    private var siblingsJob: kotlinx.coroutines.Job? = null
    private var embedSubsJob: kotlinx.coroutines.Job? = null
    // embed-captured subtitles vs sibling/manual externals: both publish into extSubs,
    // neither load may overwrite the other (they race at open)
    private var embedSubResult: ExtResult? = null
    private var externalSubResult: ExtResult? = null
    private var currentEmbedSubUrls: List<String> = emptyList()
    private var extAudioJob: kotlinx.coroutines.Job? = null
    // delayed callbacks that must not fire into a later item (see scheduleRebuild / retry)
    private var pendingRebuild: Runnable? = null
    private var pendingRetry: Runnable? = null
    private var seekParamsBeforeStep: androidx.media3.exoplayer.SeekParameters? = null
    private var autoApplied: List<String>? = null
    private var boxLong = 1920
    private var boxShort = 1080

    // sleep timer: 0 = off, -1 = end of current video, else elapsedRealtime deadline
    val sleepAt = MutableStateFlow(0L)

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        val (l, s) = LumiaModes.displayBox(app); boxLong = l; boxShort = s
        InputPtsTap.sink = { pts -> if (sourceFps.onInputSample(pts)) main.post { onSourceFpsChanged() } }
        main.post(tick)
    }

    fun obtain(ctx: Context): ExoPlayer {
        init(ctx)
        player?.let { return it }
        return build(Settings.decoderMode.value == 2)
    }

    private fun extMode(forceSw: Boolean) = when {
        forceSw -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
        Settings.decoderMode.value == 1 -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
        else -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
    }

    private fun bigBuffer() = DefaultLoadControl.Builder()
        .setBufferDurationsMs(30_000, 90_000, 2_000, 5_000)   // v0.7 settings: min 30 s, max 90 s
        .setTargetBufferBytes(160 * 1024 * 1024)
        .setPrioritizeTimeOverSizeThresholds(true)
        .setBackBuffer(30_000, true)
        .build()

    private fun build(forceSw: Boolean): ExoPlayer {
        // subtitles stay raw in the sample stream (libass needs the ASS events); TextRenderer decodes the rest (legacy path)
        @Suppress("DEPRECATION")
        // PNG-disguised TS segments (VidZee) unwrapped for every source; passthrough otherwise
        val msf = DefaultMediaSourceFactory(PngTsUnwrapDataSource.factory(DefaultDataSource.Factory(app)))
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(8))
            .experimentalParseSubtitlesDuringExtraction(false)
        mediaSourceFactory = msf
        val p = ExoPlayer.Builder(app, LumiaRenderersFactory(app, extMode(forceSw), stableVolume))
            .setLoadControl(bigBuffer())
            .setMediaSourceFactory(msf)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000)
            .setWakeMode(C.WAKE_MODE_LOCAL)   // CPU stays awake while playing (background audio, screen off)
            .build()
        softwareActive.value = forceSw
        stableVolume.enabled = Settings.stableVolume.value
        applyTrackPrefs(p)
        installEffect(p, forceSw)
        p.setVideoFrameMetadataListener { ptsUs, _, _, _ -> playerFps.onFrame(ptsUs) }
        p.addListener(listener)
        p.addAnalyticsListener(analytics)
        playerFlow.value = p
        main.removeCallbacks(tick); main.post(tick)
        return p
    }

    private var mediaSourceFactory: DefaultMediaSourceFactory? = null
    private var effectRef: ShaderChainEffect? = null
    private var ambientWanted = false

    /** Ambient mode on the Lumia path samples the shader output on the GL thread (see ShaderChainEffect). */
    fun setAmbientSampling(on: Boolean) { ambientWanted = on; effect?.setAmbientSampling(on) }
    fun ambientSample(): IntArray? = effect?.ambientSample(1000)

    private fun installEffect(p: ExoPlayer, sw: Boolean) {
        if (!Settings.lumiaEngine.value || sw) { effect = null; effectRef = null; p.setVideoEffects(emptyList()); lumiaLabel.value = if (sw) "Lumia off (software decoding)" else "Lumia engine off"; return }
        val files = filesFor(Settings.lumiaMode.value)
        autoApplied = if (Settings.lumiaMode.value == LumiaModes.MODE_AUTO) files else null
        val self = arrayOfNulls<ShaderChainEffect>(1)
        val e = LumiaModes.makeEffect(files, procCap(), boxLong, boxShort, object : ShaderChainEffect.StatsListener {
            override fun onConfigured(inW: Int, inH: Int, procW: Int, procH: Int, outW: Int, outH: Int, activePasses: Int, glVersion: String?, glRenderer: String?) {
                gpuName.value = glRenderer ?: "?"
                // alpha4: per-pass fixes default OFF on Mali (no gain in John's v0.9 Tune); other GPUs keep them on
                if (glRenderer != null && !glRenderer.contains("Mali", ignoreCase = true)) main.post {
                    if (!Settings.invalidate.value && !Settings.invalidate.isUserSet()) { Settings.invalidate.setDefault(true); setPassOptions() }
                }
                pipeline.value = "${inW}x$inH > AI ${procW}x$procH > ${outW}x$outH, $activePasses passes, " + LumiaModes.fetchLabel(Settings.fetchMode.value)
                // GL thread: the real output shape of the Lumia pipeline (rotation and pixel aspect already applied)
                if (outW > 0 && outH > 0) main.post { if (effect != null && effect === self[0] && formatRotation % 180 == 0) { aspectFromEffect = true; displayAspect.value = outW.toFloat() / outH } }
            }
            override fun onTimings(summary: String) { gpuLine.value = summary }
            override fun onSourceFps(fps: Float) { effectFps = fps }
        })
        self[0] = e
        effect = e; effectRef = e
        e.setAmbientSampling(ambientWanted)
        p.setVideoEffects(listOf<Effect>(e))
    }

    fun applyTrackPrefs(target: ExoPlayer? = null) {
        val p = target ?: player ?: return
        val dev = Locale.getDefault().language
        val b = p.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage(Settings.prefAudioLang.value.ifEmpty { dev })
        if (Settings.subDefaultOn.value) b.setPreferredTextLanguage(Settings.prefSubLang.value.ifEmpty { dev }).setSelectUndeterminedTextLanguage(true)
        else b.setPreferredTextLanguage(null)
        p.trackSelectionParameters = b.build()
    }

    // ------------------------------------------------------------------ Lumia
    /** Source frame rate (0 = unknown). Source-side only: see SourceFps.kt for the order and the bug it fixes. */
    fun currentSourceFps(): Float = sourceFps.best()?.first ?: 0f

    private fun offerFps(src: FpsSource, fps: Float?) { if (sourceFps.offer(src, fps)) onSourceFpsChanged() }

    private fun onSourceFpsChanged() {
        sourceFpsLine.value = sourceFps.statsLine()
        if (effect != null && Settings.lumiaMode.value == LumiaModes.MODE_AUTO) {
            val want = filesFor(LumiaModes.MODE_AUTO)
            if (want != autoApplied) { autoApplied = want; effect?.setChain(want, procCap()); gpuLine.value = "" }
        }
    }

    /** Container probe (MediaExtractor / MediaMetadataRetriever) on a background thread. */
    private fun probeContainerFps(uri: Uri) {
        val serial = itemSerial
        uiScope.launch {
            val f = withContext(Dispatchers.IO) { runCatching { FpsProbe.container(app, uri) }.getOrNull() }
            if (serial == itemSerial) f?.forEach { (src, v) -> offerFps(src, v) }
        }
    }

    private fun procCap(): Int = LumiaModes.PROC_CAPS[Settings.lumiaProc.value.coerceIn(0, LumiaModes.PROC_CAPS.lastIndex)]

    fun filesFor(modeIn: Int): List<String> {
        val mode = modeIn.coerceIn(0, LumiaModes.list.lastIndex)
        if (mode == LumiaModes.MODE_AUTO) {
            val vf = player?.videoFormat
            val srcShort = if (vf != null && vf.width > 0 && vf.height > 0) minOf(vf.width, vf.height) else 0
            val best = sourceFps.best()
            val hq = autoLatch.hqFor(best?.first ?: 0f, sourceFps.ptsFinal())
            val (f, label) = LumiaModes.autoFiles(hq, best?.first ?: 0f, best?.second?.tag, srcShort, boxShort)
            lumiaLabel.value = label
            return f
        }
        lumiaLabel.value = LumiaModes.list[mode].name
        return LumiaModes.list[mode].files
    }

    fun setLumiaMode(mode: Int) {
        Settings.lumiaMode.set(mode.coerceIn(0, LumiaModes.list.lastIndex))
        applyChain()
    }

    fun applyChain() {
        val e = effect ?: return
        val f = filesFor(Settings.lumiaMode.value)
        autoApplied = if (Settings.lumiaMode.value == LumiaModes.MODE_AUTO) f else null
        e.setChain(f, procCap())
        gpuLine.value = ""
    }

    fun setPassOptions() { effect?.setPassOptions(Settings.invalidate.value, Settings.nearest.value); gpuLine.value = "" }
    fun setFetchMode(m: Int) { val c = m.coerceIn(0, LumiaModes.FETCH_LABELS.lastIndex); Settings.fetchMode.set(c); effect?.setFetchMode(c); gpuLine.value = "" }

    /**
     * One coalesced delayed rebuild: a newer request replaces the pending one instead of queueing a
     * second player teardown behind it. [onlySerial] pins the rebuild to the item that asked for it
     * (decoder fallback): if another item opened meanwhile, the rebuild is dropped rather than
     * rebuilding the new item in software. Settings-driven rebuilds pass null — they apply to
     * whatever is playing when they fire. Play/pause is read at fire time, so a pause during the
     * delay is honoured.
     */
    private fun scheduleRebuild(delayMs: Long, forceSw: Boolean, onlySerial: Int?) {
        pendingRebuild?.let { main.removeCallbacks(it) }
        val r = Runnable {
            pendingRebuild = null
            if (onlySerial != null && onlySerial != itemSerial) return@Runnable
            if (player == null) return@Runnable
            rebuildKeepPosition(forceSw)
        }
        pendingRebuild = r
        main.postDelayed(r, delayMs)
    }

    private fun cancelPendingCallbacks() {
        pendingRebuild?.let { main.removeCallbacks(it) }; pendingRebuild = null
        pendingRetry?.let { main.removeCallbacks(it) }; pendingRetry = null
    }

    /** Turning the engine on/off needs the effect installed or removed: rebuild the player and keep the position. */
    fun setEngine(on: Boolean) {
        Settings.lumiaEngine.set(on)
        // keep a pending decoder-fallback's software switch if this replaces it in the coalesce slot
        scheduleRebuild(60, softwareActive.value || swFallbackForItem, onlySerial = null)
    }

    val hasEffect: Boolean get() = effect != null

    // ------------------------------------------------------------------ open / rebuild
    fun open(ctx: Context, uri: Uri, displayTitle: String?, embed: Boolean = false, embedFormat: String? = null, embedHost: String? = null,
             embedSubtitles: List<CapturedSubtitle> = emptyList()) {
        init(ctx)
        // Same URI already loaded: decide before mutating any session state. An identical re-open
        // (notification tap, re-tap in recents) just resumes — from 0 when it had ended. A differing
        // embed session or title is a different presentation of the file and gets a full open below;
        // the old code flipped embedSession/vault first and then returned, corrupting the live item.
        val existing = player
        if (uri == currentUri && existing != null && existing.mediaItemCount > 0) {
            val sameSession = embed == embedSession &&
                (!embed || (embedFormat == this.embedFormat && embedHost == this.embedHost &&
                    embedSubtitles.map { it.url } == currentEmbedSubUrls))
            val sameTitle = displayTitle == null || displayTitle == title.value
            if (sameSession && sameTitle) {
                cancelUpNext()
                if (existing.playbackState == Player.STATE_ENDED) existing.seekTo(0)
                existing.playWhenReady = true
                existing.play()
                return
            }
        }
        embedSession = embed; this.embedHost = embedHost; this.embedFormat = embedFormat; embedFeedbackSent = false
        if (embed) LearnedRules.init(ctx)
        if (!embed) StreamHeaderVault.clear()
        val p = obtain(ctx)
        saveResume()
        // a new item starts on the user's decoder preference again
        if (swFallbackForItem && Settings.decoderMode.value != 2) { swFallbackForItem = false; rebuild(false, keepPosition = false) }
        val pl = player ?: p
        cancelUpNext()
        restoreSeekParams()
        pendingRetry?.let { main.removeCallbacks(it) }; pendingRetry = null
        delayJob?.cancel(); delayJob = null
        fontsJob?.cancel(); siblingsJob?.cancel(); extAudioJob?.cancel(); embedSubsJob?.cancel()
        currentUri = uri
        extSubs.clear(); extSources.clear(); externalSubLabels.value = emptyList()
        embedSubResult = null; externalSubResult = null; currentEmbedSubUrls = embedSubtitles.map { it.url }
        bob.lumia.play.subs.DelayedTextRenderer.delayUs = 0
        val name = displayTitle ?: SubtitleLoader.displayName(app, uri)
        title.value = name
        error.value = null; recovering.value = null; retry.onNewItem(); effectFps = 0f; playerFps.reset()
        itemSerial++; val serial = itemSerial
        sourceFps.reset(); autoLatch.reset(); sourceFpsLine.value = SourceFpsResolver.statsLine(null)
        extAudio.clear(); externalAudioLabels.value = emptyList(); pendingAudioChild = -1; pendingSelectId = null
        val vp = Stores.videoPrefs(uri.toString())
        audioDelayMs.value = vp.audioDelayMs
        displayAspect.value = 0f; aspectFromEffect = false; formatRotation = 0
        // 1.0-alpha5: the type found by the stream dialog (remembered for history URLs), else by extension
        val us = uri.toString()
        streamType = if (embed && embedFormat != null) StreamType.Result(
            when (embedFormat) { "HLS" -> StreamType.Kind.HLS; "DASH" -> StreamType.Kind.DASH; else -> StreamType.Kind.PROGRESSIVE },
            "embed bridge")
        else if (uri.scheme == "http" || uri.scheme == "https")
            StreamType.decode(Stores.streamKind(us)) ?: StreamType.fromExtension(us).let { k ->
                StreamType.Result(if (k == StreamType.Kind.UNKNOWN) StreamType.Kind.PROGRESSIVE else k, if (k == StreamType.Kind.UNKNOWN) "default" else "extension")
            } else null
        streamTypeLine.value = streamType?.let { "Stream: " + it.line() } ?: ""
        setSource(pl, uri, C.TIME_UNSET)
        pl.prepare()
        probeContainerFps(uri)
        loadQueue(uri, name)
        loadMkvFonts(uri, name, serial)
        // Sibling subtitles / remembered external audio used to be scanned and decoded synchronously
        // here, on the main thread, before first frame. They now load in the background and
        // re-prepare at the current position when they land (itemSerial-guarded).
        loadSiblingsAsync(serial, uri)
        if (embed && embedSubtitles.isNotEmpty()) loadEmbedSubtitlesAsync(serial, uri, embedSubtitles)
        restoreExternalAudioAsync(serial, uri, vp)
        val resume = if (Settings.resume.value) Stores.get(uri.toString())?.positionMs ?: 0L else 0L
        if (resume > 0) pl.seekTo(resume)
        pl.playWhenReady = true
        applyChain()
    }

    private fun buildItem(uri: Uri): MediaItem {
        val s = uri.toString().lowercase(Locale.US).substringBefore('?')
        val b = MediaItem.Builder().setUri(uri)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title.value).setDisplayTitle(title.value).build())
            .setSubtitleConfigurations(extSubs.toList())
        val st = streamType
        if (st != null && uri == currentUri) StreamType.mimeFor(st)?.let { b.setMimeType(it) }
        else when {
            s.endsWith(".m3u8") || s.endsWith(".m3u") || s.contains(".m3u8.") ->
                b.setMimeType(MimeTypes.APPLICATION_M3U8)
            s.endsWith(".mpd") || s.contains(".mpd.") -> b.setMimeType(MimeTypes.APPLICATION_MPD)
        }
        return b.build()
    }

    private data class ExtSrc(val uri: Uri, val name: String)
    private val extSources = mutableListOf<ExtSrc>()
    val lastCharset = MutableStateFlow("")

    /** Same-name subtitle files next to the video, found and decoded off the main thread. */
    private fun loadSiblingsAsync(serial: Int, uri: Uri) {
        if (!Settings.subAutoLoad.value) return
        siblingsJob?.cancel()
        siblingsJob = uiScope.launch {
            val found = withContext(Dispatchers.IO) {
                if (!SubtitleLoader.canReadSiblings()) emptyList()
                else SubtitleLoader.findSiblings(app, uri).take(8).map { ExtSrc(Uri.fromFile(it), it.name) }
            }
            if (serial != itemSerial || uri != currentUri || found.isEmpty()) return@launch
            // a subtitle the user loaded manually while this ran stays, and stays selected (last)
            val manual = extSources.filter { m -> found.none { it.uri == m.uri } }
            val merged = found + manual
            extSources.clear(); extSources += merged
            val cs = Settings.subCharset.value
            val r = withContext(Dispatchers.IO) { readExternal(merged, cs, selectLast = manual.isNotEmpty()) }
            val p = player
            if (serial != itemSerial || uri != currentUri || p == null || r.configs.isEmpty()) return@launch
            applyExternal(r); reprepare(p, uri)
        }
    }

    private class ExtResult(val configs: List<MediaItem.SubtitleConfiguration>, val labels: List<String>, val charset: String?, val last: String?, val selectId: String?)

    /** Reads and decodes every external subtitle of this item (file IO + charset detection: call off the main thread). */
    private fun readExternal(sources: List<ExtSrc>, cs: String, selectLast: Boolean): ExtResult {
        val configs = mutableListOf<MediaItem.SubtitleConfiguration>(); val labels = mutableListOf<String>()
        var last: String? = null; var charset: String? = null; var selId: String? = null
        sources.forEachIndexed { i, src ->
            val sel = if (selectLast) i == sources.lastIndex else i == 0
            runCatching { SubtitleLoader.load(app, src.uri, src.name, cs, select = sel) }
                .onFailure { Log.w("Lumia", "external subtitle skipped: " + redactUrls(it.message ?: it.javaClass.simpleName)) }
                .getOrNull()?.let {
                    configs += it.config; labels += it.label; charset = it.charset; last = it.label
                    if (sel) selId = it.config.id
                }
        }
        return ExtResult(configs, labels, charset, last, selId)
    }

    private fun applyExternal(r: ExtResult) {
        externalSubResult = r
        r.charset?.let { lastCharset.value = it }
        publishExtSubs()
    }

    /** extSubs = embed-captured + sibling/manual externals, whichever loaded first. */
    private fun publishExtSubs() {
        val embed = embedSubResult; val ext = externalSubResult
        extSubs.clear()
        embed?.let { extSubs += it.configs }
        ext?.let { extSubs += it.configs }
        externalSubLabels.value = (embed?.labels.orEmpty()) + (ext?.labels.orEmpty())
        pendingSelectId = ext?.selectId ?: embed?.selectId
    }

    /**
     * Subtitles captured from the embed page: fetched through the strict shield (https,
     * public-host DNS guard, cloned Referer/Origin for vault-bound hosts, no cookies),
     * charset-decoded into the cache, side-loaded at the current position. Video starts
     * immediately; subtitles land when fetched. Preferred language is selected first.
     */
    private fun loadEmbedSubtitlesAsync(serial: Int, uri: Uri, subs: List<CapturedSubtitle>) {
        embedSubsJob?.cancel()
        embedSubsJob = uiScope.launch {
            val cs = Settings.subCharset.value
            val pref = Settings.prefSubLang.value.ifEmpty { Locale.getDefault().language }
            val selectIdx = subs.indexOfFirst { it.language == pref }.takeIf { it >= 0 } ?: 0
            val r = withContext(Dispatchers.IO) {
                val configs = mutableListOf<MediaItem.SubtitleConfiguration>()
                val labels = mutableListOf<String>()
                var charset: String? = null; var selId: String? = null
                subs.forEachIndexed { i, sub ->
                    runCatching {
                        if (!PrivacyShield.validateRemoteUrl(sub.url)) return@runCatching null
                        val req = okhttp3.Request.Builder().url(sub.url)
                            .header("Accept", "text/vtt, application/x-subrip, text/plain, */*;q=0.8").get().build()
                        val call = ShieldedHttp.client(strictEmbed = true).newCall(req)
                        call.timeout().timeout(15, java.util.concurrent.TimeUnit.SECONDS)
                        call.execute().use { resp ->
                            if (!resp.isSuccessful) null
                            else resp.body?.byteStream()?.use { SubtitleLoader.readCapped(it, SubtitleLoader.MAX_BYTES) }
                        }?.let { bytes ->
                            val name = sub.label.filter { it.isLetterOrDigit() || it in " ._-" }
                                .trim().ifBlank { "subtitle" } + "." + sub.ext
                            SubtitleLoader.loadBytes(app, bytes, name, cs, select = i == selectIdx,
                                sourceKey = sub.url, language = sub.language)
                        }
                    }.onFailure { Log.w("Lumia", "embed subtitle skipped: " + redactUrls(it.message ?: it.javaClass.simpleName)) }
                        .getOrNull()?.let {
                            configs += it.config; labels += it.label; charset = it.charset
                            if (i == selectIdx) selId = it.config.id
                        }
                }
                ExtResult(configs, labels, charset, labels.lastOrNull(), selId)
            }
            val p = player
            if (serial != itemSerial || uri != currentUri || p == null || r.configs.isEmpty()) return@launch
            embedSubResult = r
            r.charset?.let { lastCharset.value = it }
            publishExtSubs(); reprepare(p, uri)
        }
    }

    private val uiScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)

    /** Adds an external subtitle file and re-prepares the item at the same position (Media3 can't add tracks live).
     *  The file is read and decoded on a background thread; [done] gets the message for the user on the main thread. */
    fun addExternalSubtitle(ctx: Context, sub: Uri, done: (String) -> Unit) {
        val uri = currentUri ?: return done("No video playing")
        val name = SubtitleLoader.displayName(ctx, sub)
        if (SubtitleLoader.mimeFor(name.substringAfterLast('.', "")) == null) return done("Unsupported subtitle file: $name (SRT, ASS/SSA, VTT, TTML)")
        runCatching { ctx.contentResolver.takePersistableUriPermission(sub, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        extSources.removeAll { it.uri == sub }
        extSources += ExtSrc(sub, name)
        val sources = extSources.toList(); val cs = Settings.subCharset.value; val serial = itemSerial
        uiScope.launch {
            val r = withContext(Dispatchers.IO) { readExternal(sources, cs, selectLast = true) }
            val p = player
            if (serial != itemSerial || uri != currentUri || p == null) return@launch
            if (r.last == null) { done("Could not read $name (too big or not a subtitle file)"); return@launch }
            applyExternal(r); reprepare(p, uri); done("Loaded ${r.last}")
        }
    }

    /** Re-decodes the external subtitles with another charset ("auto" = detect), off the main thread. */
    fun recodeExternalSubs(cs: String) {
        Settings.subCharset.set(cs)
        val uri = currentUri ?: return
        if (extSources.isEmpty()) return
        val sources = extSources.toList(); val serial = itemSerial
        uiScope.launch {
            val r = withContext(Dispatchers.IO) { readExternal(sources, cs, selectLast = true) }
            val p = player
            if (serial != itemSerial || uri != currentUri || p == null) return@launch
            applyExternal(r); reprepare(p, uri)
        }
    }

    private fun reprepare(p: ExoPlayer, uri: Uri) {
        val pos = p.currentPosition; val pwr = p.playWhenReady
        setSource(p, uri, pos)
        p.prepare(); p.playWhenReady = pwr
    }

    private var pendingSelectId: String? = null

    /** Rebuild in the order of runRebuild(): detach surface, release old player + effects, new surface, new player. */
    private fun rebuild(forceSw: Boolean, keepPosition: Boolean) {
        val uri = currentUri
        runRebuild(object : RebuildOps {
            override fun captureState(): Triple<Long, Boolean, Boolean> {
                val o = player
                return Triple(o?.currentPosition ?: 0L, o?.playWhenReady ?: false, uri != null && (o?.mediaItemCount ?: 0) > 0)
            }
            override fun detachSurface() { player?.clearVideoSurface() }
            override fun releaseOld() {
                player?.let { it.removeListener(listener); it.removeAnalyticsListener(analytics); it.release() }
                effect?.setAmbientSampling(false)
                effect = null; effectRef = null
                playerFlow.value = null
            }
            override fun newSurface() { surfaceGen.value = surfaceGen.value + 1 }
            override fun buildNew() { build(forceSw) }
            override fun restore(positionMs: Long, playWhenReady: Boolean) {
                val p = player ?: return
                setSource(p, uri ?: return, positionMs); p.prepare(); p.playWhenReady = playWhenReady
            }
        }, keepPosition)
        aspectFromEffect = false   // the new pipeline reports its own output shape when it configures
    }

    fun rebuildKeepPosition(forceSw: Boolean) { if (player != null) rebuild(forceSw, keepPosition = true) }

    /** Called from a menu: the rebuild is posted so the tap, ripple and sheet close are not blocked by it. */
    fun setDecoderMode(mIn: Int) {
        val m = mIn.coerceIn(0, 2)
        Settings.decoderMode.set(m); swFallbackForItem = false
        scheduleRebuild(60, m == 2, onlySerial = null)
    }

    fun saveResume() {
        val p = player ?: return
        val u = currentUri ?: return
        if (p.duration > 0 && p.currentPosition > 0) Stores.save(u.toString(), title.value, p.currentPosition, p.duration)
    }

    /**
     * Everything tied to the current item/session, cleared on stop and on release: the up-next
     * countdown (it would otherwise open the next episode after the user exited), queue, external
     * subtitle/audio lists, embed session + header vault, pending retry/rebuild/delay work and the
     * per-item async loads. itemSerial is bumped so any load already in flight drops its result.
     */
    private fun clearSessionState() {
        cancelUpNext()
        cancelPendingCallbacks()
        delayJob?.cancel(); delayJob = null
        fontsJob?.cancel(); fontsJob = null
        siblingsJob?.cancel(); siblingsJob = null
        embedSubsJob?.cancel(); embedSubsJob = null
        extAudioJob?.cancel(); extAudioJob = null
        itemSerial++
        queue.value = emptyList(); queueIndex.value = -1
        extSubs.clear(); extSources.clear(); externalSubLabels.value = emptyList()
        embedSubResult = null; externalSubResult = null; currentEmbedSubUrls = emptyList()
        extAudio.clear(); externalAudioLabels.value = emptyList(); pendingAudioChild = -1
        pendingSelectId = null
        embedSession = false; embedHost = null; embedFormat = null; embedFeedbackSent = false
        StreamHeaderVault.clear()
        shieldedFactory = null; shieldedStrict = null
        seekParamsBeforeStep?.let { saved -> player?.setSeekParameters(saved) }
        seekParamsBeforeStep = null
        currentUri = null
        title.value = ""
        error.value = null; recovering.value = null
        sleepAt.value = 0
    }

    fun stopAndClear() {
        saveResume()
        player?.let { it.stop(); it.clearMediaItems() }
        clearSessionState()
    }

    fun releaseAll() {
        saveResume()
        player?.let { it.removeListener(listener); it.removeAnalyticsListener(analytics); it.release() }
        playerFlow.value = null; effect = null; effectRef = null
        clearSessionState()
    }

    /**
     * URLs out of log lines: scheme + host only, never userinfo, path or query (signed stream URLs
     * carry tokens there), and no local file paths. The full error chain stays in [lastError] for
     * the on-screen stats, which only the user sees.
     */
    private fun redactUrls(s: String): String = s
        .replace(Regex("\\bfile:/[^\\s]*"), "file:/…")
        .replace(Regex("\\b(https?|content)://(?:[^/@\\s]+@)?([^/\\s?#]+)[^\\s]*")) { m ->
            m.groupValues[1] + "://" + m.groupValues[2] + "/…"
        }

    // ------------------------------------------------------------------ listeners
    private fun isDecoderError(e: PlaybackException) = e.errorCode in setOf(
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED, PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES)

    /** Full cause chain with decoder name, codec diagnostics and the renderer's format. */
    private fun describe(e: PlaybackException): String {
        val extra = mutableListOf<String>()
        if (e is ExoPlaybackException && e.type == ExoPlaybackException.TYPE_RENDERER) {
            extra += "renderer " + (e.rendererName ?: "?") + " " + (e.rendererFormat?.let { "${it.sampleMimeType} ${it.width}x${it.height}" } ?: "")
        }
        var c: Throwable? = e.cause
        while (c != null) {
            when (c) {
                is MediaCodecDecoderException -> extra += "codec " + (c.codecInfo?.name ?: "?") + (c.diagnosticInfo?.let { " diag $it" } ?: "") + (if (c.errorCode != 0) " err ${c.errorCode}" else "")
                is MediaCodecRenderer.DecoderInitializationException -> extra += "init " + (c.codecInfo?.name ?: "?") + (c.diagnosticInfo?.let { " diag $it" } ?: "")
            }
            c = c.cause
        }
        extra += "decoder " + videoDecoderName.value.ifEmpty { "?" } + (if (effect != null) ", Lumia on" else ", Lumia off") + (if (softwareActive.value) ", sw" else "")
        return describeCauseChain(e.errorCodeName, e.cause, extra)
    }

    private fun restoreSeekParams() {
        val saved = seekParamsBeforeStep ?: return
        seekParamsBeforeStep = null
        player?.setSeekParameters(saved)
    }

    private val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady) restoreSeekParams()
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) restoreSeekParams()
        }

        override fun onPlayerError(e: PlaybackException) {
            val full = describe(e)
            // no throwable: its message chain can embed the full signed URL; describe() already has it
            Log.e("Lumia", "playback error: " + redactUrls(full))
            lastError.value = full
            if (isDecoderError(e) && Settings.decoderMode.value == 0 && !softwareActive.value && !swFallbackForItem) {
                swFallbackForItem = true
                Toast.makeText(app, "Hardware decoder failed (" + shortCause(full) + "), retrying with software (FFmpeg)", Toast.LENGTH_LONG).show()
                scheduleRebuild(0, forceSw = true, onlySerial = itemSerial)
                return
            }
            if (!isDecoderError(e)) {
                when (val d = retry.onError(SystemClock.elapsedRealtime())) {
                    is RetryPolicy.Decision.Retry -> {
                        // a transient error: the player keeps its position; re-prepare silently, tell the user only if it repeats
                        if (d.showToUser) recovering.value = "Recovering playback (" + shortCause(full) + ", try ${d.attempt}/5)"
                        val p = player
                        val serial = itemSerial
                        val wasPlayWhenReady = p?.playWhenReady == true
                        pendingRetry?.let { main.removeCallbacks(it) }
                        val r = Runnable {
                            pendingRetry = null
                            val cur = player
                            // a different item (or a rebuilt player, or a stop) since the error:
                            // this retry must not prepare/play whatever is loaded now, and a user
                            // pause during the backoff must not be overridden by play()
                            if (serial != itemSerial || cur == null || cur !== p || currentUri == null) return@Runnable
                            cur.prepare()
                            if (wasPlayWhenReady && cur.playWhenReady) cur.play()
                        }
                        pendingRetry = r
                        main.postDelayed(r, d.delayMs)
                        return
                    }
                    RetryPolicy.Decision.GiveUp -> Unit
                }
            }
            recovering.value = null
            if (embedSession && !embedFeedbackSent) { embedFeedbackSent = true; embedHost?.let { LearnedRules.recordPlayback(it, false) } }
            error.value = "Error: " + shortCause(full)
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_READY) {
                retry.onReady(SystemClock.elapsedRealtime()); error.value = null; recovering.value = null
                if (embedSession && !embedFeedbackSent) { embedFeedbackSent = true; embedHost?.let { LearnedRules.recordPlayback(it, true) } }
            }
            if (state == Player.STATE_ENDED) {
                currentUri?.let { Stores.save(it.toString(), title.value, 0, player?.duration ?: 0) }
                val sleeping = sleepAt.value == -1L
                if (sleeping) sleepAt.value = 0
                if (!sleeping && Settings.autoplayNext.value) startUpNext()
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            // only the plain MediaCodec / FFmpeg paths report this; with video effects Media3 1.5.1 never calls it
            if (aspectFromEffect && effect != null) return
            val a = displayAspectOf(videoSize.width, videoSize.height, videoSize.pixelWidthHeightRatio, 0)
            if (a > 0f) displayAspect.value = a
        }

        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            player?.currentManifest?.let { offerFps(FpsSource.MANIFEST, FpsProbe.manifest(it, player?.videoFormat)) }
        }

        override fun onTracksChanged(tracks: Tracks) {
            for (g in tracks.groups) if (g.type == C.TRACK_TYPE_VIDEO) for (i in 0 until g.length) if (g.isTrackSelected(i)) offerFps(FpsSource.FORMAT, g.getTrackFormat(i).frameRate)
            selectPendingExternalAudio(tracks)
            // the selected video track's Format gives the shape before the first frame, on every decoder path
            if (displayAspect.value <= 0f) {
                for (g in tracks.groups) if (g.type == C.TRACK_TYPE_VIDEO) for (i in 0 until g.length) if (g.isTrackSelected(i)) {
                    val f = g.getTrackFormat(i)
                    formatRotation = maxOf(0, f.rotationDegrees)
                    val a = displayAspectOf(f.width, f.height, f.pixelWidthHeightRatio, f.rotationDegrees)
                    if (a > 0f) displayAspect.value = a
                }
            }
            val id = pendingSelectId ?: return
            val p = player ?: return
            for (g in tracks.groups) {
                if (g.type != C.TRACK_TYPE_TEXT) continue
                for (i in 0 until g.length) if (g.getTrackFormat(i).id?.contains(id) == true) {
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(androidx.media3.common.TrackSelectionOverride(g.mediaTrackGroup, i)).build()
                    pendingSelectId = null
                    return
                }
            }
        }
    }

    private val analytics = object : AnalyticsListener {
        override fun onVideoDecoderInitialized(t: AnalyticsListener.EventTime, name: String, initializedTimestampMs: Long, initializationDurationMs: Long) { videoDecoderName.value = name }
        override fun onVideoInputFormatChanged(t: AnalyticsListener.EventTime, format: Format, reuse: DecoderReuseEvaluation?) {
            offerFps(FpsSource.FORMAT, format.frameRate)
            formatRotation = maxOf(0, format.rotationDegrees)
            if (aspectFromEffect && effect != null) return
            val a = displayAspectOf(format.width, format.height, format.pixelWidthHeightRatio, format.rotationDegrees)
            if (a > 0f) displayAspect.value = a
        }
        override fun onAudioDecoderInitialized(t: AnalyticsListener.EventTime, name: String, initializedTimestampMs: Long, initializationDurationMs: Long) { audioDecoderName.value = name }
    }

    // follows the source in Auto mode, runs the sleep timer
    private val tick = object : Runnable {
        override fun run() {
            val p = player ?: return   // no player: stop ticking; build() restarts the tick

            if (p != null && effect != null && Settings.lumiaMode.value == LumiaModes.MODE_AUTO && p.videoFormat != null) {
                val want = filesFor(LumiaModes.MODE_AUTO)
                if (want != autoApplied) { autoApplied = want; effect?.setChain(want, procCap()); gpuLine.value = "" }
            }
            val s = sleepAt.value
            if (s > 0 && SystemClock.elapsedRealtime() >= s) { p?.pause(); sleepAt.value = 0 }
            if (s == -1L && p != null && p.duration > 0 && p.currentPosition >= p.duration - 600) { p.pause(); sleepAt.value = 0 }
            if (p != null && p.isPlaying && (SystemClock.elapsedRealtime() / 1000) % 10 == 0L) saveResume()
            main.postDelayed(this, 1000)
        }
    }


    // ------------------------------------------------------------------ source (video + external audio)
    data class ExtAudio(val uri: Uri, val name: String)
    private val extAudio = mutableListOf<ExtAudio>()
    val externalAudioLabels = MutableStateFlow<List<String>>(emptyList())
    /** Delay of the external audio tracks, ms (+ = audio later). Remembered per video. */
    val audioDelayMs = MutableStateFlow(0L)
    /** MergingMediaSource child index of an external audio track to select once the tracks are known (-1 = none). */
    private var pendingAudioChild = -1
    private var delayJob: kotlinx.coroutines.Job? = null

    private var shieldedFactory: DefaultMediaSourceFactory? = null
    private var shieldedStrict: Boolean? = null

    /** Media source factory for network items: shielded OkHttp (masking; strict for embed sessions). */
    private fun networkFactory(uri: Uri): DefaultMediaSourceFactory? {
        if (uri.scheme != "http" && uri.scheme != "https") return mediaSourceFactory
        if (!embedSession && !Settings.embedMasking.value) return mediaSourceFactory
        if (shieldedFactory == null || shieldedStrict != embedSession) {
            val http = OkHttpDataSource.Factory(ShieldedHttp.client(embedSession))
            @Suppress("DEPRECATION")
            shieldedFactory = DefaultMediaSourceFactory(
                PngTsUnwrapDataSource.factory(DefaultDataSource.Factory(app, http)))
                .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(8))
                .experimentalParseSubtitlesDuringExtraction(false)
            shieldedStrict = embedSession
        }
        return shieldedFactory
    }

    /** The item's source: the video (with its subtitle configurations), merged with each external audio file. */
    private fun setSource(p: ExoPlayer, uri: Uri, positionMs: Long) {
        val item = buildItem(uri)
        val msf = networkFactory(uri)
        if (extAudio.isEmpty() || msf == null) {
            if (positionMs == C.TIME_UNSET) p.setMediaItem(item) else p.setMediaItem(item, positionMs)
            return
        }
        val main = msf.createMediaSource(item)
        val prog = androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(androidx.media3.datasource.DefaultDataSource.Factory(app), DtsFileExtractor.factory())
        val off = audioDelayMs.value * 1000
        val audios = extAudio.map { OffsetMediaSource(prog.createMediaSource(MediaItem.fromUri(it.uri)), off) }
        val merged = androidx.media3.exoplayer.source.MergingMediaSource(main, *audios.toTypedArray())
        if (positionMs == C.TIME_UNSET) p.setMediaSource(merged) else p.setMediaSource(merged, positionMs)
    }

    private fun publishExtAudio() { externalAudioLabels.value = extAudio.map { it.name } }

    /**
     * Remembered external audio of this video (still readable) and same-name files next to it.
     * Probing readability and scanning the folder is IO, so it runs in the background and
     * re-prepares at the current position when it lands (itemSerial-guarded).
     */
    private fun restoreExternalAudioAsync(serial: Int, uri: Uri, vp: Stores.VideoPrefs) {
        extAudioJob?.cancel()
        extAudioJob = uiScope.launch {
            val restored = withContext(Dispatchers.IO) {
                val out = mutableListOf<ExtAudio>()
                for (u in vp.extAudio) {
                    val au = Uri.parse(u)
                    val ok = runCatching { app.contentResolver.openFileDescriptor(au, "r")?.close(); true }.getOrDefault(false)
                    if (ok && out.none { it.uri == au }) out += ExtAudio(au, SubtitleLoader.displayName(app, au))
                }
                if (Settings.audioAutoLoad.value && SubtitleLoader.canReadSiblings()) {
                    SubtitleLoader.pathOf(app, uri)?.let { path ->
                        for (f in ExternalAudio.siblings(File(path))) {
                            val au = Uri.fromFile(f)
                            if (out.none { it.uri == au }) out += ExtAudio(au, f.name)
                        }
                    }
                }
                out
            }
            if (serial != itemSerial || uri != currentUri || restored.isEmpty()) return@launch
            // keep anything the user added manually meanwhile, after the restored tracks so the
            // remembered selection index still points at the same restored track
            val manual = extAudio.toList()
            val userPending = pendingAudioChild
            val merged = restored + manual.filter { m -> restored.none { it.uri == m.uri } }
            extAudio.clear(); extAudio += merged
            pendingAudioChild = when {
                userPending in 1..manual.size ->
                    merged.indexOfFirst { it.uri == manual[userPending - 1].uri } + 1
                vp.extAudioSelected in 1..restored.size -> vp.extAudioSelected
                else -> -1
            }
            publishExtAudio()
            player?.let { reprepare(it, uri) }
        }
    }

    private fun saveVideoPrefs(selectedChild: Int? = null) {
        val u = currentUri ?: return
        val old = Stores.videoPrefs(u.toString())
        val manual = extAudio.filter { it.uri.scheme == "content" }.map { it.uri.toString() }
        Stores.saveVideoPrefs(u.toString(), Stores.VideoPrefs(audioDelayMs.value, manual, selectedChild ?: old.extAudioSelected))
    }

    /** Adds an external audio file and re-prepares at the same position; the new track is selected. */
    fun addExternalAudio(ctx: Context, au: Uri, done: (String) -> Unit) {
        val uri = currentUri ?: return done("No video playing")
        val name = SubtitleLoader.displayName(ctx, au)
        if (!ExternalAudio.isAudioName(name)) return done("Unsupported audio file: $name (" + ExternalAudio.EXTS.joinToString("/") + ")")
        runCatching { ctx.contentResolver.takePersistableUriPermission(au, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        if (extAudio.none { it.uri == au }) extAudio += ExtAudio(au, name)
        pendingAudioChild = extAudio.indexOfFirst { it.uri == au } + 1
        publishExtAudio(); saveVideoPrefs(pendingAudioChild)
        val p = player ?: return
        if (uri == currentUri) { reprepare(p, uri); done("Loaded $name") }
    }

    fun removeExternalAudio() {
        val uri = currentUri ?: return
        extAudioJob?.cancel(); extAudioJob = null
        extAudio.clear(); publishExtAudio(); audioDelayMs.value = 0; saveVideoPrefs(-1)
        player?.let { reprepare(it, uri) }
    }

    /** Audio delay of the external tracks (± 50 ms / ± 0.5 s buttons). Applied by a re-prepare after taps settle. */
    fun setAudioDelay(ms: Long) {
        audioDelayMs.value = ExternalAudio.clampDelay(ms)
        saveVideoPrefs()
        delayJob?.cancel()
        val serial = itemSerial
        delayJob = uiScope.launch {
            kotlinx.coroutines.delay(600)
            val p = player; val u = currentUri
            if (serial == itemSerial && p != null && u != null && extAudio.isNotEmpty()) {
                // keep the selected external track selected across the re-prepare
                val sel = selectedAudioChild()
                if (sel > 0) pendingAudioChild = sel
                reprepare(p, u)
            }
        }
    }

    /** MergingMediaSource child of the selected audio track (0 = the video file itself). */
    fun selectedAudioChild(): Int {
        val p = player ?: return 0
        for (g in p.currentTracks.groups) if (g.type == C.TRACK_TYPE_AUDIO && g.isSelected) return maxOf(0, ExternalAudio.childIndexOf(g.mediaTrackGroup.id))
        return 0
    }

    /** The user picked an audio track: remember whether it was an external one. */
    fun onAudioTrackChosen(groupId: String?) {
        val c = ExternalAudio.childIndexOf(groupId)
        if (extAudio.isNotEmpty()) saveVideoPrefs(if (c >= 1) c else -1)
    }

    /** Label for an audio track group of the merged source, or null for the video's own tracks. */
    fun externalAudioLabel(groupId: String?): String? {
        val c = ExternalAudio.childIndexOf(groupId)
        return if (c >= 1 && c <= extAudio.size) "External: " + extAudio[c - 1].name else null
    }

    private fun selectPendingExternalAudio(tracks: Tracks) {
        val want = pendingAudioChild; if (want < 1) return
        val p = player ?: return
        for (g in tracks.groups) if (g.type == C.TRACK_TYPE_AUDIO && ExternalAudio.childIndexOf(g.mediaTrackGroup.id) == want && g.isSupported) {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .setOverrideForType(androidx.media3.common.TrackSelectionOverride(g.mediaTrackGroup, 0)).build()
            pendingAudioChild = -1
            return
        }
    }

    // ------------------------------------------------------------------ libass
    /** Fonts attached to an MKV, for libass (read once per item on a background thread). */
    private fun loadMkvFonts(uri: Uri, name: String, serial: Int = itemSerial) {
        if (!AssEngine.enabled() || !MkvAttachments.isMatroska(name.ifEmpty { uri.lastPathSegment ?: "" })) return
        if (uri.scheme != "content" && uri.scheme != "file") return
        fontsJob?.cancel()
        fontsJob = uiScope.launch(Dispatchers.IO) {
            val fonts = runCatching { if (uri.scheme == "file") MkvAttachments.read(File(uri.path ?: "")) else MkvAttachments.read(app, uri) }.getOrDefault(emptyList())
            // a slow read for the previous item must not install its fonts into this one
            if (serial == itemSerial && uri == currentUri && fonts.isNotEmpty()) AssEngine.addFonts(fonts)
        }
    }

    /** ASS renderer: 0 = libass, 1 = basic (Media3). Re-prepares so the track selector re-asks the renderers. */
    fun setAssRenderer(v: Int) {
        if (Settings.assRenderer.value == v) return
        Settings.assRenderer.set(v)
        if (v != 0) AssEngine.clear()
        val p = player ?: return; val u = currentUri ?: return
        currentUri?.let { if (v == 0) loadMkvFonts(it, title.value) }
        reprepare(p, u)
    }

    // ------------------------------------------------------------------ folder queue, up next
    val queue = MutableStateFlow<List<FolderQueue.Entry>>(emptyList())
    val queueIndex = MutableStateFlow(-1)
    data class UpNext(val name: String, val secondsLeft: Int)
    val upNext = MutableStateFlow<UpNext?>(null)
    private var upNextRunnable: Runnable? = null

    private fun loadQueue(uri: Uri, name: String) {
        queue.value = emptyList(); queueIndex.value = -1
        if (uri.scheme != "content" && uri.scheme != "file") return
        val serial = itemSerial
        uiScope.launch {
            val q = withContext(Dispatchers.IO) { runCatching { FolderQueue.build(app, uri) }.getOrDefault(emptyList()) }
            if (serial != itemSerial) return@launch
            val i = FolderQueue.indexOf(q, uri, name)
            if (i >= 0) { queue.value = q; queueIndex.value = i }
        }
    }

    fun hasNext() = queueIndex.value >= 0 && queueIndex.value < queue.value.size - 1
    fun hasPrev() = queueIndex.value > 0

    fun playNext() { val i = queueIndex.value; if (hasNext()) openEntry(queue.value[i + 1]) }
    fun playPrev() { val i = queueIndex.value; if (hasPrev()) openEntry(queue.value[i - 1]) }

    private fun openEntry(e: FolderQueue.Entry) {
        cancelUpNext()
        saveResume()
        open(app, e.uri, e.name)
    }

    private fun startUpNext() {
        if (!hasNext() || upNext.value != null) return
        val next = queue.value[queueIndex.value + 1]
        val serial = itemSerial
        var left = 5
        upNext.value = UpNext(next.name, left)
        val r = object : Runnable {
            override fun run() {
                if (upNext.value == null) return
                if (serial != itemSerial || !hasNext() || queue.value[queueIndex.value + 1] != next) { cancelUpNext(); return }
                left--
                if (left <= 0) { upNext.value = null; openEntry(next) } else { upNext.value = UpNext(next.name, left); main.postDelayed(this, 1000) }
            }
        }
        upNextRunnable = r
        main.postDelayed(r, 1000)
    }

    fun upNextNow() { if (upNext.value != null && hasNext()) { cancelUpNext(); playNext() } }
    fun cancelUpNext() { upNextRunnable?.let { main.removeCallbacks(it) }; upNextRunnable = null; upNext.value = null }

    // ------------------------------------------------------------------ skip, frame step
    fun skipForward(seconds: Int) { val p = player ?: return; p.seekTo((p.currentPosition + seconds * 1000L).let { if (p.duration > 0) minOf(it, p.duration - 500) else it }) }

    /** One frame back or forward while paused: an exact seek to the neighbouring frame's start (source fps, else 30). */
    fun frameStep(dir: Int) {
        val p = player ?: return
        if (p.isPlaying) p.pause()
        val fps = currentSourceFps().takeIf { it > 0 } ?: 30f
        val target = frameStepTarget(p.currentPosition, fps, dir)
        // EXACT is for this step only: remember the user's parameters and restore them when the
        // seek lands (onPositionDiscontinuity) or playback resumes, instead of leaving every
        // later seek exact (slow, keyframe-unfriendly) for the rest of the session
        if (seekParamsBeforeStep == null) seekParamsBeforeStep = p.seekParameters
        p.setSeekParameters(androidx.media3.exoplayer.SeekParameters.EXACT)
        p.seekTo(target.coerceIn(0, if (p.duration > 0) p.duration else Long.MAX_VALUE))
    }

    fun cacheDirForSubs(): File = File(app.cacheDir, "subs")
}
