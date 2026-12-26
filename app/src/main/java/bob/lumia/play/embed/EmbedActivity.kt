package bob.lumia.play.embed

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Rational
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import bob.lumia.play.Settings
import bob.lumia.play.player.PlayerActivity
import bob.lumia.play.ui.LumiaTheme
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Embed mode, swapped in alpha6 for nocturne's Direct Embed Bridge: the embed page is first resolved
 * statically (no JS, shielded fetch, see [EmbedBridge]); direct HLS/DASH/MP4 streams play in the native
 * Lumia player. When the page exposes nothing static, this sandboxed WebView sniffs its network requests
 * and hands captured playlists to the native player with cloned Referer/Origin/User-Agent
 * headers ([StreamHeaderVault]), learning a local domain rule for next time. Capture is
 * continuous: changing server inside the embed's own player captures the new server's
 * stream too (newest first, see [SniffCapture]), not just the first one fetched.
 * Auto-handoff can be turned
 * off, and the page can still be played here with Lumia controls as a fallback.
 * Privacy shields: Lumia's WebView shields (tracker blocklist, private-host blocking in every sub-request,
 * fingerprint noise, WebRTC/camera/mic/geolocation denied, third-party cookies off, no file/content
 * access, Safe Browsing, no HTTP cache, storage cleared on exit) plus nocturne's native-request shields
 * (masked UA profile, header stripping, no cookies, DNS-rebinding guard — see [PrivacyShield]).
 * Safe Browsing stays always on: there is no user setting for it in Settings, so nothing to respect yet
 * (note: it is the one shield that may talk to Google's Safe Browsing service).
 * DRM (protected media id) is granted only to the embed's own origin host; every other origin is denied.
 */
class EmbedActivity : ComponentActivity() {
    companion object {
        const val EXTRA_URL = "embed_url"
        const val EXTRA_SNIFF = "embed_sniff"   // Embed home "Sniff" button: go straight to the sandboxed sniffer
        private const val MAX_FRAMES = 32
        private const val TAG = "Lumia-Embed"
        /** Random per app process: the fingerprint noise is stable within a session, different across sessions. */
        private val SESSION_SEED = java.security.SecureRandom().nextInt()

        fun start(ctx: Context, url: String, sniff: Boolean = false) {
            ctx.startActivity(Intent(ctx, EmbedActivity::class.java).putExtra(EXTRA_URL, url).putExtra(EXTRA_SNIFF, sniff))
        }
    }

    lateinit var webView: WebView; private set
    // @Volatile: shouldInterceptRequest runs on a WebView IO thread and must never touch view.url
    // (UI-thread only) or race the UI thread's navigation state.
    @Volatile var host = ""; private set
    @Volatile private var origin = ""
    @Volatile private var currentPageUrl = ""   // last main-frame URL, updated onPageStarted/Finished
    @Volatile private var sniffingActive = false // mirror of [sniffing] for the intercept thread
    private val main = Handler(Looper.getMainLooper())
    // Monotonic embed generation: bumped on every new intent / finish / destroy. Async work
    // (resolve job, cookie-clear callback, capture post) captures the token and drops its result
    // if a newer embed has taken over, so a stale resolve can never play over the current page.
    private val generation = java.util.concurrent.atomic.AtomicLong(0)
    private val sniffGeneration = java.util.concurrent.atomic.AtomicLong(0)
    @Volatile private var resolveJob: Job? = null
    private val handedOff = java.util.concurrent.atomic.AtomicBoolean(false)

    // ---- UI state (read by EmbedScreen)
    val blocked = mutableIntStateOf(0)
    val status = mutableStateOf(EmbedControlLogic.Status.SEARCHING)
    val playing = mutableStateOf(false)
    val posSec = mutableFloatStateOf(0f)
    val durSec = mutableFloatStateOf(-1f)
    val rate = mutableFloatStateOf(1f)
    val fullscreen = mutableStateOf(false)
    val customView = mutableStateOf<View?>(null)
    val inPip = mutableStateOf(false)
    val progress = mutableIntStateOf(0)
    val notice = mutableStateOf<String?>(null)
    val pageTitle = mutableStateOf("")
    val loadStartedAt = mutableLongStateOf(0L)
    var bridgeSupported = false; private set
    // ---- Direct Embed Bridge state
    @Volatile var pageUrl = ""; private set
    val resolving = mutableStateOf(false)
    val result = mutableStateOf<ExtractionResult?>(null)
    /** Every distinct stream sniffed this session, newest first (server changes included). */
    val capturedStreams = mutableStateOf<List<CapturedStream>>(emptyList())
    /** Every distinct subtitle file captured this session, newest first (languages included). */
    val capturedSubtitles = mutableStateOf<List<CapturedSubtitle>>(emptyList())
    val sniffing = mutableStateOf(false)
    val learnedRule = mutableStateOf<LearnedRule?>(null)
    // Exact stream URLs already posted from the intercept thread this sniff session: live
    // playlist reloads / MP4 range repeats must not flood the main thread. A rotated signed
    // query is a different URL, so it still posts and silently refreshes the captured card.
    private val seenStreamUrls: MutableSet<String> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())
    private val seenSubtitleUrls: MutableSet<String> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())
    // Auto-handoff grace: subtitle files are often fetched just after the stream manifest,
    // so an auto-handoff waits briefly to collect them instead of blanking the page first.
    private var pendingAutoHandoff: Runnable? = null
    private var autoHandoffDeadlineMs = 0L
    // Resolver-endpoint pattern seen while sniffing (intercept thread writes, main thread reads
    // at capture): the last same-site GET carrying this video's id before the stream request.
    @Volatile private var pendingEndpointTemplate = ""
    var docStartSupported = false; private set

    private val blockedCounter = AtomicInteger()
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private val frames = HashMap<JavaScriptReplyProxy, EmbedControlLogic.FrameState>()
    private var privacyScript: ScriptHandler? = null
    private var controlScript: ScriptHandler? = null
    private var mainFrameXo = 0

    private fun setSniffing(on: Boolean) { sniffingActive = on; sniffing.value = on }

    /** New embed takes over: invalidate every pending async result and cancel the resolve job. */
    private fun nextGeneration(): Long {
        val g = generation.incrementAndGet()
        sniffGeneration.incrementAndGet()
        resolveJob?.cancel(); resolveJob = null
        return g
    }

    private fun isCurrent(token: Long, hostSnapshot: String? = null): Boolean =
        token == generation.get() && !isDestroyed && !isFinishing &&
            (hostSnapshot == null || hostSnapshot == host)

    /** Adopt a validated main-frame URL as the current page (host/pageUrl/origin/currentPageUrl). */
    private fun adoptPageUrl(ok: EmbedInput.Result.Ok) {
        host = ok.host; origin = ok.origin; pageUrl = ok.url; currentPageUrl = ok.url
    }

    /** Full UI/bridge state reset for a replacement embed (same-origin onNewIntent). */
    private fun resetEmbedState() {
        frames.clear(); mainFrameXo = 0
        runCatching { customCallback?.onCustomViewHidden() }
        customCallback = null; customView.value = null; fullscreen.value = false
        result.value = null; capturedStreams.value = emptyList(); capturedSubtitles.value = emptyList(); resolving.value = false; setSniffing(false)
        seenStreamUrls.clear(); seenSubtitleUrls.clear(); cancelAutoHandoff(); handedOff.set(false)
        pendingEndpointTemplate = ""
        pageTitle.value = ""; progress.intValue = 0; notice.value = null
        playing.value = false; posSec.floatValue = 0f; durSec.floatValue = -1f; rate.floatValue = 1f
        status.value = EmbedControlLogic.Status.SEARCHING
        blockedCounter.set(0); blocked.intValue = 0
        loadStartedAt.longValue = System.currentTimeMillis()
    }

    /**
     * Auto-play (no user tap) is stricter than a manual tap: https on the default port only
     * (explicit non-443 ports need a tap), and when a learned rule knows the CDN, the stream
     * host must match that CDN (or its alt). With no learned CDN there is nothing to verify
     * against, so a first capture may still auto-hand-off when the user enabled it.
     */
    private fun autoPlayAllowed(stream: ExtractedStream, ignoreLearnedCdn: Boolean = false): Boolean {
        val u = runCatching { java.net.URI(stream.url) }.getOrNull() ?: return false
        if (!"https".equals(u.scheme, true)) return false
        if (u.port != -1 && u.port != 443) return false
        if (ignoreLearnedCdn) return true
        val rule = learnedRule.value ?: return true
        val hints = listOf(rule.cdnHostHint, rule.altCdnHint).filter { it.isNotEmpty() }
        if (hints.isEmpty()) return true
        val sh = stream.host.lowercase()
        return hints.any { sh == it.lowercase() || Site.registrable(sh) == Site.registrable(it) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val parsed = EmbedInput.validate(intent.getStringExtra(EXTRA_URL) ?: "")
        if (parsed !is EmbedInput.Result.Ok) {
            android.widget.Toast.makeText(this, (parsed as? EmbedInput.Result.Error)?.message ?: "Can't open this embed", android.widget.Toast.LENGTH_LONG).show()
            finish(); return
        }
        host = parsed.host; origin = parsed.origin; pageUrl = parsed.url; currentPageUrl = parsed.url
        StreamHeaderVault.clear()   // entering a new embed: never reuse a previous embed's cloned headers
        LearnedRules.init(this)
        learnedRule.value = LearnedRules.findByHost(host)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        webView = createWebView()
        setContent { LumiaTheme(forceDark = true) { EmbedScreen(this) } }
        loadStartedAt.longValue = System.currentTimeMillis()
        main.post(ticker)
        // Bridge first: static extraction needs no page load (no JS, no trackers). The sandboxed
        // sniffer only loads the page when extraction finds nothing or the user asks for it.
        // Clear-on-exit also clears on the way in (cookies + storage), so a previous session that
        // ended without the exit clear (crash/kill) cannot leak into this embed.
        if (Settings.embedClearOnExit.value) clearWebData(webView, cookies = true)
        startEmbedFlow(intent.getBooleanExtra(EXTRA_SNIFF, false))
    }

    /**
     * Entry order for a (possibly learned) host: learned endpoint pattern first (resolve the
     * new video directly, no page load), then static extraction, sniffer only as fallback.
     * A dynamic host with no usable endpoint keeps its sniff-first shortcut.
     */
    private fun startEmbedFlow(forceSniff: Boolean = false) {
        if (forceSniff) { startSniff(); return }
        val rule = learnedRule.value
        if (rule?.endpointUsable() == true) resolve()
        else if (rule?.sniffFirst() == true) startSniff()
        else resolve()
    }

    /** singleTask: a second embed opened from the library replaces the current page. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val parsed = EmbedInput.validate(intent.getStringExtra(EXTRA_URL) ?: "") as? EmbedInput.Result.Ok ?: return
        if (parsed.origin != origin) {
            // the bridge and its script are bound to the first page's origin: start over for another site
            nextGeneration()   // stale resolve/capture/cookie callbacks die with the old embed
            finish(); start(this, parsed.url, intent.getBooleanExtra(EXTRA_SNIFF, false)); return
        }
        // Same origin: the old page must not keep running (or capturing) under the new embed.
        nextGeneration()
        setIntent(intent)
        if (::webView.isInitialized) { webView.stopLoading(); webView.loadUrl("about:blank") }
        currentPageUrl = ""
        StreamHeaderVault.clear()
        adoptPageUrl(parsed)
        learnedRule.value = LearnedRules.findByHost(host)
        resetEmbedState()
        if (Settings.embedClearOnExit.value && ::webView.isInitialized) clearWebData(webView, cookies = true)
        startEmbedFlow(intent.getBooleanExtra(EXTRA_SNIFF, false))   // same entry order as onCreate
    }

    override fun finish() {
        nextGeneration()   // nothing async may apply a result / play / load after we start finishing
        super.finish()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        val wv = WebView(this)
        wv.setBackgroundColor(android.graphics.Color.BLACK)
        val s = wv.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true                       // players keep settings in localStorage (cleared on exit)
        s.mediaPlaybackRequiresUserGesture = false       // so the native Play button can start the page's video
        s.allowFileAccess = false
        s.allowContentAccess = false
        @Suppress("DEPRECATION") run {
            s.allowFileAccessFromFileURLs = false; s.allowUniversalAccessFromFileURLs = false
            s.saveFormData = false   // embed pages never get form data saved/autofilled
        }
        s.setGeolocationEnabled(false)
        s.javaScriptCanOpenWindowsAutomatically = false
        s.setSupportMultipleWindows(true)                // + onCreateWindow = false: pop-ups are dropped, not opened in place
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        s.builtInZoomControls = false
        s.cacheMode = WebSettings.LOAD_NO_CACHE   // nocturne sandbox: nothing of the page stays on disk
        // User-Agent: the masked profile (same UA the native player will clone), or WebView default
        if (Settings.embedMasking.value) s.userAgentString = FingerprintProfile.current().userAgent
        // Safe Browsing: always on (no user setting exists to respect; see class doc note)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) WebSettingsCompat.setSafeBrowsingEnabled(s, true)
        else if (Build.VERSION.SDK_INT >= 26) s.safeBrowsingEnabled = true
        if (WebViewFeature.isFeatureSupported(WebViewFeature.START_SAFE_BROWSING)) WebViewCompat.startSafeBrowsing(applicationContext, null)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, false)
        wv.webViewClient = client
        wv.webChromeClient = chrome
        wv.setDownloadListener { _, _, _, _, _ -> notice("Downloads are off in Embed mode") }

        docStartSupported = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        bridgeSupported = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        if (bridgeSupported) {
            // The bridge object exists only in frames whose origin is the embed's own: the top frame and its
            // same-origin iframes. Cross-origin iframes never see it.
            WebViewCompat.addWebMessageListener(wv, EmbedScripts.BRIDGE, setOf(origin)) { _, message, _, isMainFrame, reply ->
                onFrameMessage(message.data ?: return@addWebMessageListener, isMainFrame, reply)
            }
            if (docStartSupported) controlScript = WebViewCompat.addDocumentStartJavaScript(wv, EmbedScripts.CONTROL, setOf(origin))
        }
        installPrivacyScript(wv)
        return wv
    }

    private fun installPrivacyScript(wv: WebView) {
        privacyScript?.remove(); privacyScript = null
        if (!docStartSupported) return
        val fp = Settings.embedReduceFp.value; val rtc = Settings.embedBlockWebRtc.value
        if (!fp && !rtc) return
        privacyScript = WebViewCompat.addDocumentStartJavaScript(wv, EmbedScripts.privacy(SESSION_SEED, fp, rtc), setOf("*"))
    }

    /** A privacy toggle changed: re-register the document-start script and reload. */
    fun privacyChanged() {
        installPrivacyScript(webView)
        reload()
    }

    fun reload() { startSniff() }

    // ---- Direct Embed Bridge

    /**
     * Direct resolve, in order: learned endpoint pattern (new video id substituted into the
     * resolver the page used last time — no page load, no JS), then static extraction; the
     * sniffer runs only when neither resolves. On success list streams (auto-play into the
     * native player when the learned rule is trusted and the CDN matches).
     * Generation-guarded: a result that lands after a new intent / finish / manual sniff is dropped
     * whole (no result, no recordStaticFail, no startSniff, no playStream for the stale embed).
     * recordSuccess is NOT called here: extraction alone does not earn a learned rule — that happens
     * in [playStream] when playback is actually handed off (recordPlayback then confirms/demotes).
     */
    fun resolve() {
        if (resolving.value || isDestroyed || isFinishing || handedOff.get()) return
        val token = generation.get()
        val hostSnapshot = host
        val pageSnapshot = pageUrl
        val ruleSnapshot = learnedRule.value
        resolving.value = true; result.value = null; capturedStreams.value = emptyList(); capturedSubtitles.value = emptyList()
        seenStreamUrls.clear(); seenSubtitleUrls.clear(); cancelAutoHandoff(); pendingEndpointTemplate = ""
        resolveJob?.cancel()
        resolveJob = lifecycleScope.launch {
            try {
                // 1) Learned endpoint pattern: resolve this video directly, sniff only on failure.
                if (ruleSnapshot?.endpointUsable() == true) {
                    val er = EmbedBridge.resolveViaEndpoint(pageSnapshot, ruleSnapshot)
                    if (!isCurrent(token, hostSnapshot) || handedOff.get()) return@launch
                    if (er is ExtractionResult.Success && er.streams.isNotEmpty()) {
                        LearnedRules.recordEndpointResult(hostSnapshot, ok = true)
                        learnedRule.value = LearnedRules.findByHost(hostSnapshot)
                        resolving.value = false
                        result.value = er
                        if (er.subtitles.isNotEmpty()) capturedSubtitles.value = er.subtitles
                        val top = er.streams.first()
                        // The learned endpoint resolving is the learning working: with
                        // auto-handoff on (the default) play directly. The old extra gates
                        // (playback-trust score + stream host must match the learned CDN)
                        // meant a successful learned resolve still stopped at "tap Play"
                        // whenever the CDN rotated or trust had not accrued yet, which read
                        // as learning never working. https/default-port still required.
                        if (Settings.embedAutoHandoff.value && autoPlayAllowed(top, ignoreLearnedCdn = true)) {
                            notice("Learned endpoint ${ruleSnapshot.embedHost} (${top.formatLabel}) — playing directly")
                            playStreamInternal(top, pageSnapshot, token, hostSnapshot = null)
                        } else {
                            notice("Resolved via learned endpoint (${top.formatLabel}) — tap Play")
                        }
                        return@launch
                    }
                    // Endpoint could not resolve this video: demote it and fall back — unless
                    // the template simply does not fit this link's shape, which is not the
                    // endpoint failing and must not park the pattern for other videos.
                    if ((er as? ExtractionResult.NoDirectStream)?.endpointMismatch != true)
                        LearnedRules.recordEndpointResult(hostSnapshot, ok = false)
                    learnedRule.value = LearnedRules.findByHost(hostSnapshot)
                    notice("Learned endpoint couldn't resolve this video — falling back")
                    if (ruleSnapshot.sniffFirst()) {
                        resolving.value = false
                        startSniffInternal(pageSnapshot, token, hostSnapshot)
                        return@launch
                    }
                }
                // 2) Static extraction of the page HTML.
                val r = EmbedBridge.extractDirectStreams(pageSnapshot, ruleSnapshot)
                if (!isCurrent(token, hostSnapshot) || handedOff.get()) return@launch
                resolving.value = false
                result.value = r
                if (r is ExtractionResult.Success && r.subtitles.isNotEmpty())
                    capturedSubtitles.value = r.subtitles
                when (r) {
                    is ExtractionResult.Success -> {
                        // re-validate the redirect target before adopting it as the page
                        val finalOk = EmbedInput.validate(r.resolvedPageUrl) as? EmbedInput.Result.Ok
                        if (finalOk != null) adoptPageUrl(finalOk)
                        val top = r.streams.firstOrNull()
                        if (top != null && ruleSnapshot != null && finalOk != null) {
                            if (Settings.embedAutoHandoff.value && autoPlayAllowed(top, ignoreLearnedCdn = true)) {
                                notice("Matched ${ruleSnapshot.embedHost} (${top.formatLabel}) — playing directly")
                                playStreamInternal(top, r.resolvedPageUrl, token, hostSnapshot = null)
                            } else {
                                notice("Matched ${ruleSnapshot.embedHost} (${top.formatLabel}) — tap Play to confirm this stream")
                            }
                        }
                    }
                    is ExtractionResult.NoDirectStream -> {
                        LearnedRules.recordStaticFail(hostSnapshot)
                        val finalOk = EmbedInput.validate(r.resolvedPageUrl) as? EmbedInput.Result.Ok
                        // sniff the validated redirect target; an unsafe final URL falls back to the pasted page
                        startSniffInternal(finalOk?.url ?: pageSnapshot, token, hostSnapshot)
                    }
                    is ExtractionResult.Error -> {
                        LearnedRules.recordStaticFail(hostSnapshot)
                        startSniffInternal(pageSnapshot, token, hostSnapshot)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (token == generation.get()) resolving.value = false
            }
        }
    }

    /** Load the embed page in the sandbox and watch for its stream requests (manual/reload entry). */
    fun startSniff(url: String = pageUrl) {
        if (isDestroyed || isFinishing) return
        // A manual sniff/reload supersedes any in-flight resolve for this embed.
        val token = nextGeneration()
        resolving.value = false
        startSniffInternal(url, token, hostSnapshot = null)
    }

    private fun startSniffInternal(url: String, token: Long, hostSnapshot: String?) {
        if (!isCurrent(token, hostSnapshot) || handedOff.get()) return
        // Re-validate before loadUrl: https + public literal host only, whatever extraction returned.
        val ok = EmbedInput.validate(url) as? EmbedInput.Result.Ok ?: run {
            setSniffing(false); notice("Blocked an unsafe embed address"); return
        }
        // Programmatic load of a validated redirect target adopts it as the page, even cross-site;
        // in-page cross-site navigation is blocked in shouldOverrideUrlLoading instead.
        adoptPageUrl(ok)
        val sniffToken = sniffGeneration.incrementAndGet()
        seenStreamUrls.clear(); seenSubtitleUrls.clear(); capturedStreams.value = emptyList(); capturedSubtitles.value = emptyList(); cancelAutoHandoff(); setSniffing(true)
        pendingEndpointTemplate = ""
        frames.clear(); loadStartedAt.longValue = System.currentTimeMillis(); status.value = EmbedControlLogic.Status.SEARCHING
        if (Settings.embedMasking.value) webView.settings.userAgentString = FingerprintProfile.current().userAgent
        else webView.settings.userAgentString = WebSettings.getDefaultUserAgent(this)
        if (Settings.embedClearOnExit.value) {
            // Cookie-clear race: the callback may land after a new intent/finish/stop — only the
            // generation that asked for the clear may load its page afterwards.
            CookieManager.getInstance().removeAllCookies {
                if (isCurrent(token) && sniffToken == sniffGeneration.get() && sniffingActive) webView.loadUrl(ok.url)
            }
        } else if (isCurrent(token) && sniffToken == sniffGeneration.get()) webView.loadUrl(ok.url)
    }

    /**
     * Stop the sniffer AND the page's playback, immediately. Called on handoff to the native
     * player (and by the Stop Sniffer button): the embed page must not keep playing video/audio
     * in the background behind the player, competing for bandwidth and the decoder.
     * The bridge pause + PAUSE_ALL_MEDIA only reach same-origin frames — the usual embed player
     * sits in a cross-origin iframe neither can script, and WebView.onPause() does not reliably
     * stop its media — so the definitive stop is navigating to about:blank, which tears down
     * every frame's document and media element. Captured/resolved streams and the page URL are
     * kept, so coming back from the player can Play again or re-Sniff/Resolve for a retry.
     */
    fun stopSniff() {
        cancelAutoHandoff()
        sniffGeneration.incrementAndGet()   // pending cookie-clear loads / captures are dropped
        setSniffing(false)
        command(EmbedControlLogic.cmd("pause"))   // best effort: same-origin video frame, before frames clear
        playing.value = false
        status.value = EmbedControlLogic.Status.SEARCHING
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        frames.clear()
        if (customView.value != null) exitCustomView()   // HTML5 element-fullscreen must not outlive the page
        if (fullscreen.value) setFullscreen(false)
        if (::webView.isInitialized && !isDestroyed) {
            runCatching { webView.evaluateJavascript(EmbedScripts.PAUSE_ALL_MEDIA, null) }
            webView.stopLoading()
            webView.loadUrl("about:blank")
        }
        currentPageUrl = ""
    }

    private fun onCaptured(
        embedPageUrl: String, stream: ExtractedStream, requestHeaders: Map<String, String>,
        token: Long, sniffToken: Long, hostSnapshot: String,
    ) {
        if (!isCurrent(token) || !Site.same(hostSnapshot, host) || sniffToken != sniffGeneration.get() ||
            !sniffingActive || handedOff.get()) return
        // the capture must belong to the page we think is loaded (same site as the current host)
        val pageHost = EmbedBridge.hostOf(embedPageUrl)
        if (pageHost.isEmpty() || !Site.same(pageHost, host)) return
        val headerMode = when {
            requestHeaders.keys.any { it.equals("origin", true) } -> "referer+origin"
            requestHeaders.keys.any { it.equals("referer", true) } -> "referer"
            else -> "none"
        }
        // No recordSuccess yet: a captured-but-never-played stream must not teach/trust a rule.
        // playStream records it when the user (or auto-handoff) actually hands it to the player.
        // The resolver endpoint seen before this capture is learned with it, so the next
        // video on this host can resolve directly without sniffing.
        // Not consumed: the first capture (or a token-refresh/server change) must not eat
        // the pattern before the stream the user actually plays is handed off. A newer
        // resolver candidate overwrites it; resetEmbedState/resolve clears it per embed.
        val entry = CapturedStream(stream, headerMode, pendingEndpointTemplate, embedPageUrl)
        val firstCapture = capturedStreams.value.isEmpty()
        val merged = SniffCapture.merge(capturedStreams.value, entry)
        capturedStreams.value = merged.list
        when (merged.outcome) {
            // Exact repeat (playlist reload): nothing changed, stay silent.
            SniffCapture.Outcome.DUPLICATE -> return
            // Same stream, rotated signed token: card already updated in place, stay silent.
            // Refresh the header vault only if this is still the newest capture, so a stale
            // server's playlist reload cannot rebind headers away from the current server.
            SniffCapture.Outcome.REFRESHED -> {
                if (merged.list.firstOrNull()?.stream?.url == stream.url)
                    storeScopedHeaders(embedPageUrl, stream, requestHeaders)
                return
            }
            SniffCapture.Outcome.ADDED -> Unit
        }
        storeScopedHeaders(embedPageUrl, stream, requestHeaders)
        if (Settings.embedAutoHandoff.value) {
            if (autoPlayAllowed(stream)) {
                // Brief grace so subtitle files fetched right after the manifest are
                // captured and side-loaded too; a manual Play tap skips the wait.
                notice("Captured ${stream.formatLabel} stream — collecting subtitles…")
                scheduleAutoHandoff(stream, embedPageUrl, token, hostSnapshot)
            } else {
                // non-443 port or a CDN the learned rule does not know: manual tap still allowed
                notice(if (firstCapture) "Captured ${stream.formatLabel} playlist — tap Play to confirm this stream"
                    else "New ${stream.formatLabel} stream captured (${stream.host}) — tap Play to confirm this stream")
            }
        } else notice(if (firstCapture) "Captured ${stream.formatLabel} playlist from sandbox"
            else "New ${stream.formatLabel} stream captured (${stream.host}) — tap Play")
    }

    private fun onSubtitleCaptured(sub: CapturedSubtitle, token: Long, sniffToken: Long, hostSnapshot: String) {
        if (!isCurrent(token) || !Site.same(hostSnapshot, host) || sniffToken != sniffGeneration.get() ||
            !sniffingActive || handedOff.get()) return
        val (list, outcome) = SniffCapture.mergeSubtitles(capturedSubtitles.value, sub)
        capturedSubtitles.value = list
        if (outcome != SniffCapture.Outcome.ADDED) return
        if (list.size == 1) notice("Subtitle captured (${sub.label}) — will play in Lumia")
        // A subtitle landing during the auto-handoff grace extends it a little (more
        // languages may follow), bounded by the deadline set at schedule time.
        pendingAutoHandoff?.let { r ->
            main.removeCallbacks(r)
            val delay = minOf(700L, autoHandoffDeadlineMs - System.currentTimeMillis())
            if (delay > 0) main.postDelayed(r, delay) else main.post(r)
        }
    }

    private fun scheduleAutoHandoff(stream: ExtractedStream, embedPageUrl: String, token: Long, hostSnapshot: String) {
        cancelAutoHandoff()
        autoHandoffDeadlineMs = System.currentTimeMillis() + 3000L
        val r = Runnable {
            pendingAutoHandoff = null
            if (isCurrent(token) && sniffingActive && !handedOff.get())
                playStreamInternal(stream, embedPageUrl, token, hostSnapshot)
        }
        pendingAutoHandoff = r
        main.postDelayed(r, 1200L)
    }

    private fun cancelAutoHandoff() {
        pendingAutoHandoff?.let { main.removeCallbacks(it) }
        pendingAutoHandoff = null
    }

    /** Clone only Referer/Origin/UA/Accept-Language for the native player; never cookies or ids. */
    private fun storeScopedHeaders(embedPageUrl: String, stream: ExtractedStream, intercepted: Map<String, String> = emptyMap()) {
        val profile = FingerprintProfile.current()
        val embedOrigin = runCatching { val u = java.net.URI(embedPageUrl); "${u.scheme}://${u.host}" }.getOrNull()
        val rawReferer = intercepted.entries.firstOrNull { it.key.equals("referer", true) }?.value
        val referer = rawReferer?.takeIf { EmbedInput.validate(it) is EmbedInput.Result.Ok }
            ?: embedPageUrl.takeIf { EmbedInput.validate(it) is EmbedInput.Result.Ok } ?: embedOrigin
        val rawOrigin = intercepted.entries.firstOrNull { it.key.equals("origin", true) }?.value
        val originH = rawOrigin?.takeIf { EmbedInput.validate(it) is EmbedInput.Result.Ok } ?: embedOrigin
        val ua = if (Settings.embedMasking.value) profile.userAgent else WebSettings.getDefaultUserAgent(this)
        StreamHeaderVault.store(stream.url, ScopedStreamHeaders(ua, profile.acceptLanguage, referer, originH))
    }

    /** Hand a resolved/captured stream to the native Lumia player (manual tap entry). */
    fun playStream(stream: ExtractedStream, embedPageUrl: String = pageUrl) =
        playStreamInternal(stream, embedPageUrl, generation.get(), hostSnapshot = null)

    private fun playStreamInternal(
        stream: ExtractedStream, embedPageUrl: String, token: Long, hostSnapshot: String?,
    ) {
        if (!isCurrent(token) || (hostSnapshot != null && !Site.same(hostSnapshot, host))) return
        if (EmbedInput.validate(stream.url) !is EmbedInput.Result.Ok) {
            notice("Blocked an unsafe stream address"); return
        }
        if (!handedOff.compareAndSet(false, true)) return   // one handoff only, however it was triggered
        cancelAutoHandoff()   // manual tap / grace expiry: no second handoff may follow
        // Playing an earlier server's captured card rebinds the header vault to its host: a
        // newer capture replaced the vault session since. The newest capture's vault session
        // (cloned from its actual request headers) is left untouched.
        // Exact URL first; a rotated signed token refreshes the card in place, so the
        // stream object handed off may no longer match any card exactly — fall back to the
        // newest capture rather than losing its learned endpoint template entirely.
        val capturedEntry = capturedStreams.value.firstOrNull { it.stream.url == stream.url }
            ?: capturedStreams.value.firstOrNull()
        if (capturedStreams.value.firstOrNull()?.stream?.url != stream.url)
            storeScopedHeaders(capturedEntry?.embedPageUrl ?: embedPageUrl, stream)
        val title = pageTitle.value.ifEmpty { "${stream.host} (${stream.formatLabel})" }
        val embedHost = EmbedBridge.hostOf(embedPageUrl).ifEmpty { host }
        // Captured subtitles ride along (token-gated in PlayerActivity): bind their hosts
        // into the header vault so the player's shielded fetch clones Referer/Origin for them.
        val subs = capturedSubtitles.value
        subs.forEach { StreamHeaderVault.bindHost(it.url) }
        val started = runCatching {
            startActivity(Intent(this, PlayerActivity::class.java)
                .setData(Uri.parse(stream.url))
                .putExtra(PlayerActivity.EXTRA_TITLE, title)
                .putExtra(PlayerActivity.EXTRA_EMBED_FORMAT, stream.formatLabel)
                .putExtra(PlayerActivity.EXTRA_EMBED_HOST, embedHost)
                .putStringArrayListExtra(PlayerActivity.EXTRA_EMBED_SUB_URLS, ArrayList(subs.map { it.url }))
                .putStringArrayListExtra(PlayerActivity.EXTRA_EMBED_SUB_LABELS, ArrayList(subs.map { it.label }))
                .putStringArrayListExtra(PlayerActivity.EXTRA_EMBED_SUB_LANGS, ArrayList(subs.map { it.language ?: "" }))
                .putStringArrayListExtra(PlayerActivity.EXTRA_EMBED_SUB_EXTS, ArrayList(subs.map { it.ext }))
                .putExtra(PlayerActivity.EXTRA_INTERNAL_TOKEN, PlayerActivity.mintInternalToken()))
        }.isSuccess
        if (!started) {
            handedOff.set(false)
            notice("Couldn't open the Lumia player")
            return
        }
        // Player is opening: shut the sniffer page down now, not in onStop — its video must
        // not keep playing (audio/bandwidth/decoder) behind the native player. Only after a
        // successful start, so a failed handoff leaves the embed page alive for retry.
        stopSniff()
        // Playback is actually being handed off: now (not at extraction/capture) learn the rule.
        val hm = capturedEntry?.headerMode?.ifEmpty { "referer+origin" } ?: "referer+origin"
        LearnedRules.recordSuccess(embedHost, stream, hm, Settings.embedProfile.value,
            // endpoint-resolved is not a static success: the page HTML is still dynamic,
            // so sniff-first learning stays; the endpoint is tried before either anyway
            staticSuccess = capturedEntry == null && stream.sourceHint != "Learned Endpoint",
            endpointTemplate = capturedEntry?.endpointTemplate ?: "")
        learnedRule.value = LearnedRules.findByHost(embedHost)
        // Deliberately no finish(): if the player can't play / bounces, back lands here
        // (retry another stream) instead of home. The page itself is already blanked by
        // stopSniff() above; captured/resolved streams stay for Play-again, Sniff/Resolve
        // reloads the page. onResume re-arms handedOff.
    }

    // ---- requests

    private val client = object : WebViewClient() {
        // Runs on a WebView IO thread: only @Volatile state (host/pageUrl/currentPageUrl/
        // sniffingActive) and atomics are touched here — never view.url or Compose state.
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val h = request.url.host ?: return null
            val hostSnapshot = host
            // local / private literal hosts are never reachable from an embed
            if (bob.lumia.play.player.UriPolicy.isLocalHost(h)) return empty()
            if (Settings.embedBlockTrackers.value && TrackerBlocklist.isBlocked(h) && !Site.same(h, hostSnapshot)) {
                val n = blockedCounter.incrementAndGet()
                val token = generation.get()
                main.post { if (!isDestroyed && token == generation.get()) blocked.intValue = n }
                return empty()
            }
            // Sandbox sniffer: every distinct playable playlist/file the page requests is captured
            // for Media3 — continuously, so a server change inside the embed player captures the
            // new server's stream too. Exact repeats are dropped here; signed-token refreshes
            // and distinct streams post to the main thread, where SniffCapture merges them.
            // Before that, remember the page's own resolver call (same-site GET carrying this
            // video's id) as an endpoint pattern: next video on this host resolves through it
            // directly, no sniff. Last candidate before capture wins; pure check, volatile write.
            if (sniffingActive) {
                val detected = EmbedBridge.classifyPlayableRequestUrl(request.url.toString())
                if (detected == null && !request.isForMainFrame) {
                    val page = currentPageUrl.takeIf { EmbedInput.validate(it) is EmbedInput.Result.Ok } ?: pageUrl
                    EmbedBridge.endpointTemplateFor(page, request.url.toString(),
                        request.method ?: "GET", request.requestHeaders?.toMap().orEmpty())
                        ?.let { pendingEndpointTemplate = it }
                    // Subtitle files the page fetches (.vtt/.srt/.ass/…): capture continuously
                    // like streams, so languages and server changes all side-load in Lumia.
                    val sub = EmbedBridge.classifySubtitleRequestUrl(request.url.toString())
                    if (sub != null && markSubtitleSeen(sub.url)) {
                        val token = generation.get()
                        val sniffToken = sniffGeneration.get()
                        main.post {
                            if (!isDestroyed) onSubtitleCaptured(sub, token, sniffToken, hostSnapshot)
                        }
                    }
                }
                if (detected != null && markStreamSeen(detected.url)) {
                    val headers = request.requestHeaders?.toMap().orEmpty()
                    val page = currentPageUrl.takeIf { EmbedInput.validate(it) is EmbedInput.Result.Ok } ?: pageUrl
                    val token = generation.get()
                    val sniffToken = sniffGeneration.get()
                    main.post {
                        if (!isDestroyed) onCaptured(page, detected, headers, token, sniffToken, hostSnapshot)
                    }
                }
            }
            return null   // everything else goes out exactly as the page asked
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!request.isForMainFrame) return false
            val u = request.url
            // Full re-validation (https, no userinfo, public literal host), not just the scheme.
            val ok = EmbedInput.validate(u.toString()) as? EmbedInput.Result.Ok ?: run {
                notice("Blocked a link that leaves the page (" + (u.scheme ?: "?") + ")"); return true
            }
            // Cross-site main-frame navigation/redirects (gesture, script or server) are blocked:
            // the bridge, learned rule and tracker exemption are bound to this embed's site, so the
            // page may only move within it. Same-site moves adopt the new host/pageUrl/origin.
            if (!Site.same(ok.host, host)) { notice("Blocked a redirect to ${ok.host}"); return true }
            adoptPageUrl(ok)
            return false
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            frames.clear(); mainFrameXo = 0
            loadStartedAt.longValue = System.currentTimeMillis()
            status.value = EmbedControlLogic.Status.SEARCHING
            syncMainFrameUrl(view, url)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (!syncMainFrameUrl(view, url)) return
            pageTitle.value = view.title.orEmpty()
            // old WebView without document-start scripts: inject the controls into the top frame now
            if (bridgeSupported && !docStartSupported) view.evaluateJavascript(EmbedScripts.CONTROL, null)
        }

        /**
         * Keep host/pageUrl/origin/currentPageUrl in step with the real main frame (server
         * redirects never pass shouldOverrideUrlLoading). A cross-site or unsafe landing is
         * stopped and blanked instead of adopted. Returns false when the page was rejected.
         */
        private fun syncMainFrameUrl(view: WebView, url: String?): Boolean {
            if (url.isNullOrEmpty() || url == "about:blank") { currentPageUrl = ""; return true }
            val ok = EmbedInput.validate(url) as? EmbedInput.Result.Ok
            if (ok == null || !Site.same(ok.host, host)) {
                if (!isDestroyed) {
                    notice("Blocked a redirect to " + (ok?.host ?: "an unsafe address"))
                    view.stopLoading(); view.loadUrl("about:blank")
                }
                currentPageUrl = ""
                return false
            }
            adoptPageUrl(ok)
            return true
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            Log.w(TAG, "WebView renderer gone (crash=${detail.didCrash()})")
            notice("The page crashed"); finish()
            return true
        }
    }

    private fun empty() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

    /** Intercept-thread dedupe: true the first time an exact stream URL is seen this sniff session. */
    private fun markStreamSeen(url: String): Boolean {
        if (seenStreamUrls.size > 512) seenStreamUrls.clear()   // hostile page: bound the set, main thread still dedupes
        return seenStreamUrls.add(url)
    }

    private fun markSubtitleSeen(url: String): Boolean {
        if (seenSubtitleUrls.size > 512) seenSubtitleUrls.clear()
        return seenSubtitleUrls.add(url)
    }

    // ---- page UI hooks

    private val chrome = object : WebChromeClient() {
        override fun onPermissionRequest(request: PermissionRequest) {
            // DRM (protected media id) is granted only to the embed's own origin host — a
            // cross-origin iframe/ad must not get a persistent media identifier. Camera,
            // microphone (WebRTC capture) and MIDI are always denied.
            val drm = request.resources.filter { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }
            val reqOrigin = request.origin
            val embedPort = runCatching { java.net.URI(origin).port }.getOrDefault(-1)
            val ownOrigin = drm.isNotEmpty() && "https".equals(reqOrigin?.scheme, true) &&
                reqOrigin?.host?.lowercase() == host &&
                (reqOrigin.port == -1 || reqOrigin.port == 443 || reqOrigin.port == embedPort)
            runOnUiThread {
                runCatching {
                    if (ownOrigin && !isDestroyed) request.grant(drm.toTypedArray()) else request.deny()
                }
            }
        }
        override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback) { callback.invoke(origin, false, false) }
        override fun onShowFileChooser(webView: WebView?, filePathCallback: ValueCallback<Array<Uri>>?, fileChooserParams: FileChooserParams?): Boolean {
            filePathCallback?.onReceiveValue(null); return true
        }
        override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean {
            notice("Blocked a pop-up"); return false
        }
        override fun onProgressChanged(view: WebView?, newProgress: Int) { if (!isDestroyed) progress.intValue = newProgress }
        override fun onReceivedTitle(view: WebView?, title: String?) { if (!isDestroyed) pageTitle.value = title.orEmpty() }
        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (isDestroyed || customView.value != null) { callback.onCustomViewHidden(); return }
            customView.value = view; customCallback = callback
            applyWindowMode()
        }
        override fun onHideCustomView() {
            customView.value = null; customCallback = null
            applyWindowMode()
        }
        override fun getDefaultVideoPoster(): Bitmap? = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    }

    fun exitCustomView() {
        if (isDestroyed) { customView.value = null; customCallback = null; return }
        customCallback?.onCustomViewHidden() ?: run { customView.value = null; applyWindowMode() }
    }

    // ---- bridge (main thread)

    private fun onFrameMessage(data: String, isMainFrame: Boolean, reply: JavaScriptReplyProxy) {
        if (isDestroyed || data.length > 1024) return
        val o = runCatching { JSONObject(data) }.getOrNull() ?: return
        if (o.optString("t") != "s") return
        val xo = o.optInt("x", 0).coerceIn(0, 1000)
        if (isMainFrame) mainFrameXo = xo
        // Cap the frame map: a page spawning endless same-origin iframes must not grow it forever.
        if (reply !in frames && frames.size >= MAX_FRAMES) {
            val stale = EmbedControlLogic.dropStale(frames, System.currentTimeMillis())
            if (stale.size != frames.size) { frames.clear(); frames.putAll(stale) }
            if (frames.size >= MAX_FRAMES) {
                frames.minByOrNull { it.value.seenAtMs }?.key?.let { frames.remove(it) }
            }
        }
        frames[reply] = EmbedControlLogic.FrameState(
            hasVideo = o.optInt("v") == 1, playing = o.optInt("p") == 1,
            posSec = o.optDouble("c", 0.0).takeIf { it.isFinite() } ?: 0.0,
            durSec = o.optDouble("d", -1.0).takeIf { it.isFinite() } ?: -1.0,
            rate = o.optDouble("r", 1.0).takeIf { it.isFinite() } ?: 1.0,
            crossOriginFrames = xo, isMain = isMainFrame, seenAtMs = System.currentTimeMillis())
        refreshState()
    }

    private fun refreshState() {
        if (isDestroyed) return
        val now = System.currentTimeMillis()
        val live = EmbedControlLogic.dropStale(frames, now)
        if (live.size != frames.size) { frames.clear(); frames.putAll(live) }
        val k = EmbedControlLogic.pick(frames)
        val st = k?.let { frames[it] }
        status.value = EmbedControlLogic.status(st != null, bridgeSupported, now - loadStartedAt.longValue)
        if (st != null) {
            playing.value = st.playing; posSec.floatValue = st.posSec.toFloat(); durSec.floatValue = st.durSec.toFloat(); rate.floatValue = st.rate.toFloat()
        } else playing.value = false
        updatePip()
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (isDestroyed) return
            refreshState(); main.postDelayed(this, 1000)
        }
    }

    /** Sends a command to the frame that holds the video. */
    fun command(json: String) {
        if (isDestroyed) return
        val k = EmbedControlLogic.pick(frames) ?: return
        runCatching { k.postMessage(json) }
    }

    fun togglePlay() = command(EmbedControlLogic.cmd("toggle"))
    fun seekBy(sec: Double) {
        // optimistic position so the label moves at once
        val target = EmbedControlLogic.seekTarget(posSec.floatValue.toDouble(), durSec.floatValue.toDouble(), sec)
        posSec.floatValue = target.toFloat()
        command(EmbedControlLogic.cmd("seekBy", sec))
    }
    fun setRate(r: Float) { rate.floatValue = r; command(EmbedControlLogic.cmd("rate", r.toDouble())) }
    fun skipOp() = seekBy(bob.lumia.play.SkipOp.clamp(Settings.skipSeconds.value).toDouble())
    /** The page's own element fullscreen (may need a tap on the page on some sites); ours is [setFullscreen]. */
    fun pageFullscreen() = command(EmbedControlLogic.cmd("fs"))

    fun notice(text: String) {
        main.post {
            if (isDestroyed) return@post
            notice.value = text; main.removeCallbacks(clearNotice); main.postDelayed(clearNotice, 3500)
        }
    }
    private val clearNotice = Runnable { if (!isDestroyed) notice.value = null }

    // ---- window: fullscreen, rotation, PiP

    fun setFullscreen(on: Boolean) { fullscreen.value = on; applyWindowMode() }

    fun applyWindowMode() {
        val full = fullscreen.value || customView.value != null
        if (!isInPictureInPictureMode) {
            val want = if (full) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            if (requestedOrientation != want) requestedOrientation = want
        }
        val c = WindowInsetsControllerCompat(window, window.decorView)
        if (full) {
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
        } else c.show(WindowInsetsCompat.Type.systemBars())
        if (playing.value) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    fun enterPip() {
        if (Build.VERSION.SDK_INT >= 26) runCatching { enterPictureInPictureMode(pipParams()) }
    }

    private fun pipParams(): PictureInPictureParams {
        val b = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9))
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(Settings.autoPip.value && playing.value).setSeamlessResizeEnabled(true)
        return b.build()
    }

    private var lastPipPlaying: Boolean? = null
    private fun updatePip() {
        if (playing.value) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT < 26 || lastPipPlaying == playing.value) return
        lastPipPlaying = playing.value
        runCatching { setPictureInPictureParams(pipParams()) }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT in 26..30 && Settings.autoPip.value && playing.value) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip.value = isInPictureInPictureMode
        if (!isInPictureInPictureMode) applyWindowMode()
    }

    override fun onResume() { super.onResume(); handedOff.set(false); if (::webView.isInitialized) webView.onResume() }

    override fun onStop() {
        super.onStop()
        if (!::webView.isInitialized || isInPictureInPictureMode) return
        // Handed off to the native player: belt-and-braces repeat of the handoff shutdown
        // (idempotent), in case the blank navigation had not committed before we stopped.
        if (handedOff.get()) stopSniff()
        // no background playback for embeds: pause the page's video and the WebView
        command(EmbedControlLogic.cmd("pause"))
        webView.onPause()
    }

    override fun onDestroy() {
        nextGeneration()   // cancel resolve + invalidate capture/cookie callbacks before teardown
        sniffingActive = false
        main.removeCallbacksAndMessages(null)
        if (::webView.isInitialized) {
            frames.clear()
            // hide any element-fullscreen custom view and drop every callback into this activity
            runCatching { customCallback?.onCustomViewHidden() }
            customCallback = null; customView.value = null
            controlScript?.remove(); privacyScript?.remove()
            controlScript = null; privacyScript = null
            if (bridgeSupported) runCatching {
                WebViewCompat.removeWebMessageListener(webView, EmbedScripts.BRIDGE)
            }
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.setDownloadListener(null)
            webView.webViewClient = WebViewClient()
            webView.webChromeClient = null
            if (isFinishing && Settings.embedClearOnExit.value) clearWebData(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    /** Cookies, localStorage/IndexedDB, cache, history and form data of every site the WebView visited. */
    private fun clearWebData(wv: WebView?, cookies: Boolean = true) {
        runCatching {
            if (cookies) { CookieManager.getInstance().removeAllCookies(null); CookieManager.getInstance().flush() }
            WebStorage.getInstance().deleteAllData()
            wv?.clearCache(true); wv?.clearHistory(); wv?.clearFormData()
        }.onFailure { Log.w(TAG, "clear web data", it) }
    }
}
