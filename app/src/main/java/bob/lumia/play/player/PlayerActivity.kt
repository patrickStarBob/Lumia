package bob.lumia.play.player

import android.app.PictureInPictureParams
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import bob.lumia.play.Settings
import bob.lumia.play.ui.LumiaTheme

@UnstableApi
class PlayerActivity : ComponentActivity() {
    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_EMBED_FORMAT = "embed_format"   // set by the embed bridge: HLS/DASH/MP4/...
        const val EXTRA_EMBED_HOST = "embed_host"       // for learned-rule playback feedback
        // Captured subtitle files (parallel lists), token-gated only: signed subtitle URLs
        // must never be attachable by an external intent claiming an embed session.
        const val EXTRA_EMBED_SUB_URLS = "embed_sub_urls"
        const val EXTRA_EMBED_SUB_LABELS = "embed_sub_labels"
        const val EXTRA_EMBED_SUB_LANGS = "embed_sub_langs"
        const val EXTRA_EMBED_SUB_EXTS = "embed_sub_exts"
        const val EXTRA_INTERNAL_TOKEN = "internal_token"
        /** Rotate button state, remembered for the app session (not persisted). */
        var sessionRotate = RotateMode.AUTO

        // One-time in-process handoff token. This activity is exported (VIEW/BROWSABLE), so extras
        // alone prove nothing: any app or web page can attach embed_format/embed_host/title to an
        // intent and claim an embed session (strict shield, cloned headers, learned-rule feedback
        // for a host it names). Internal callers should mint a token here and pass it as
        // EXTRA_INTERNAL_TOKEN; it is consumed on first use and never leaves the process.
        @Volatile private var pendingInternalToken: String? = null
        fun mintInternalToken(): String =
            java.util.UUID.randomUUID().toString().also { pendingInternalToken = it }
        private fun consumeInternalToken(i: Intent?): Boolean {
            val given = runCatching { i?.getStringExtra(EXTRA_INTERNAL_TOKEN) }.getOrNull() ?: return false
            val pending = pendingInternalToken
            pendingInternalToken = null
            return pending != null && given == pending
        }
    }

    private var controller: ListenableFuture<MediaController>? = null
    val inPip = mutableStateOf(false)
    /** Auto = follow the video's shape; Landscape / Portrait = fixed (sensor-flipped). */
    val rotateMode = mutableStateOf(sessionRotate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PlayerHolder.onPlayerActivityCreated()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        hideSystemBars()
        PlayerHolder.init(this)
        PlayerHolder.obtain(this)
        lifecycleScope.launch {
            var prev: Player? = null
            PlayerHolder.playerFlow.collect { prev?.removeListener(playerListener); it?.addListener(playerListener); prev = it }
        }
        // orientation and PiP follow the display aspect, which is known on every decoder path (track Format,
        // VideoSize, or the Lumia pipeline's output); Media3 does not report onVideoSizeChanged with video effects
        lifecycleScope.launch { PlayerHolder.displayAspect.collect { applyOrientation(); updatePip() } }
        // binding the session service gives us the notification, lock-screen controls and background playback
        controller = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        handleIntent(intent)
        setContent { LumiaTheme(forceDark = true) { PlayerScreen(this, inPip.value, onExit = { exitPlayer() }) } }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            updatePip()
        }
    }

    fun applyOrientation() {
        if (isInPictureInPictureMode) return
        val want = orientationFor(rotateMode.value, PlayerHolder.displayAspect.value)
        if (requestedOrientation != want) requestedOrientation = want
    }

    /** Rotate button: Auto (follow video) -> Landscape -> Portrait -> Auto. */
    fun cycleRotation(): RotateMode {
        val m = rotateMode.value.next()
        rotateMode.value = m; sessionRotate = m
        applyOrientation()
        return m
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        val raw: Uri = i?.data ?: (if (i?.action == Intent.ACTION_SEND)
            runCatching { i.getStringExtra(Intent.EXTRA_TEXT) }.getOrNull()?.trim()?.let { Uri.parse(it) } else null) ?: return
        // exported activity: only content / file / http / https, and no file:// into our own private storage
        val uri = UriPolicy.sanitize(this, raw)
        if (uri == null) {
            android.widget.Toast.makeText(this, "Can't open this link", android.widget.Toast.LENGTH_LONG).show()
            if (PlayerHolder.currentUri == null) finish()
            return
        }
        // Who sent this? An internal caller either presents the one-time token above or sends an
        // explicit intent to this component. A browser VIEW/BROWSABLE or another app's implicit
        // VIEW is external: it may still play (that is the point of the intent filter), but its
        // extras are not trusted and it writes no URL history.
        // Residual gap, stated plainly: an explicit component can be forged by another app, so the
        // embed extras additionally require the in-process header vault to hold a captured session
        // for this stream — only our own embed bridge can populate that. The token is the complete
        // fix once the bridge adopts it; explicit+vault is what the current bridge already satisfies.
        val tokenOk = consumeInternalToken(i)
        val explicitOwn = i?.component?.packageName == packageName &&
            i.component?.className == PlayerActivity::class.java.name
        val internal = tokenOk || explicitOwn
        if (!internal && uri.scheme == "file" && !isSharedStoragePath(uri.path)) {
            // external file:// only from shared storage, never /data, /system or another app's dirs
            android.widget.Toast.makeText(this, "Can't open this link", android.widget.Toast.LENGTH_LONG).show()
            if (PlayerHolder.currentUri == null) finish()
            return
        }
        val claimedFormat = runCatching { i?.getStringExtra(EXTRA_EMBED_FORMAT) }.getOrNull()?.take(16)
        val vaultBacked = claimedFormat != null &&
            bob.lumia.play.embed.StreamHeaderVault.lookup(uri.toString()) != null
        val embedFormat = if (claimedFormat != null && (tokenOk || (explicitOwn && vaultBacked))) claimedFormat else null
        val embedHost = if (embedFormat != null)
            runCatching { i?.getStringExtra(EXTRA_EMBED_HOST) }.getOrNull()?.take(253) else null
        if (internal && embedFormat == null && (uri.scheme == "http" || uri.scheme == "https"))
            bob.lumia.play.Stores.addUrl(uri.toString())
        val title = if (internal) runCatching { i?.getStringExtra(EXTRA_TITLE) }.getOrNull()?.take(200) else null
        val embedSubs = if (tokenOk && embedFormat != null) {
            val urls = runCatching { i?.getStringArrayListExtra(EXTRA_EMBED_SUB_URLS) }.getOrNull().orEmpty()
            val labels = runCatching { i?.getStringArrayListExtra(EXTRA_EMBED_SUB_LABELS) }.getOrNull().orEmpty()
            val langs = runCatching { i?.getStringArrayListExtra(EXTRA_EMBED_SUB_LANGS) }.getOrNull().orEmpty()
            val exts = runCatching { i?.getStringArrayListExtra(EXTRA_EMBED_SUB_EXTS) }.getOrNull().orEmpty()
            urls.take(12).mapIndexedNotNull { idx, url ->
                val ext = exts.getOrNull(idx)?.lowercase()?.takeIf { it in setOf("vtt", "srt", "ass", "ssa", "ttml", "dfxp") }
                    ?: return@mapIndexedNotNull null
                val ok = bob.lumia.play.embed.EmbedInput.validate(url)
                    as? bob.lumia.play.embed.EmbedInput.Result.Ok ?: return@mapIndexedNotNull null
                bob.lumia.play.embed.CapturedSubtitle(ok.url,
                    labels.getOrNull(idx)?.take(60)?.ifBlank { null } ?: "Subtitles",
                    langs.getOrNull(idx)?.take(8)?.ifBlank { null }, ext, ok.host)
            }
        } else emptyList()
        PlayerHolder.open(this, uri, title, embed = embedFormat != null, embedFormat = embedFormat,
            embedHost = embedHost, embedSubtitles = embedSubs)
    }

    /** Shared-storage roots an external file:// may point into (UriPolicy already canonicalised the path). */
    private fun isSharedStoragePath(path: String?): Boolean {
        if (path.isNullOrEmpty()) return false
        val roots = listOf("/storage/emulated/", "/sdcard/", "/mnt/sdcard/", "/storage/self/primary/")
        if (roots.any { path.startsWith(it) }) return true
        // removable volume: /storage/XXXX-XXXX/...
        return Regex("^/storage/[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}/").containsMatchIn(path)
    }

    private fun hideSystemBars() {
        val c = WindowInsetsControllerCompat(window, window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideSystemBars() }

    override fun onStart() {
        super.onStart()
        PlayerHolder.player?.let { p ->
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false).build()
        }
    }

    override fun onStop() {
        super.onStop()
        PlayerHolder.saveResume()
        if (isInPictureInPictureMode) return
        val p = PlayerHolder.player ?: return
        if (Settings.backgroundAudio.value && p.playWhenReady && !isFinishing) {
            // audio only in the background: stop decoding video to save power
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
        } else p.pause()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT in 26..30 && Settings.autoPip.value && PlayerHolder.player?.isPlaying == true) enterPip()
    }

    fun enterPip() {
        if (Build.VERSION.SDK_INT >= 26) runCatching { enterPictureInPictureMode(pipParams()) }
    }

    private fun pipParams(): PictureInPictureParams {
        val a = PlayerHolder.displayAspect.value
        val r = if (a > 0f) Rational((a * 1000).toInt().coerceAtLeast(1), 1000) else Rational(16, 9)
        val clamped = when {
            r.toFloat() > 2.39f -> Rational(239, 100)
            r.toFloat() < 0.42f -> Rational(42, 100)
            else -> r
        }
        val b = PictureInPictureParams.Builder().setAspectRatio(clamped)
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(Settings.autoPip.value && PlayerHolder.player?.isPlaying == true).setSeamlessResizeEnabled(true)
        return b.build()
    }

    private fun updatePip() { if (Build.VERSION.SDK_INT >= 26) runCatching { setPictureInPictureParams(pipParams()) } }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip.value = isInPictureInPictureMode
        if (!isInPictureInPictureMode) applyOrientation()
        // PiP closed with the X: the activity is stopped and not visible -> pause unless background audio
        if (!isInPictureInPictureMode && lifecycle.currentState == androidx.lifecycle.Lifecycle.State.CREATED && !Settings.backgroundAudio.value) PlayerHolder.player?.pause()
    }

    fun exitPlayer() {
        PlayerHolder.stopAndClear()
        finish()
    }

    override fun onDestroy() {
        PlayerHolder.onPlayerActivityDestroyed()
        PlayerHolder.player?.removeListener(playerListener)
        controller?.let { MediaController.releaseFuture(it) }
        controller = null
        super.onDestroy()
    }
}
