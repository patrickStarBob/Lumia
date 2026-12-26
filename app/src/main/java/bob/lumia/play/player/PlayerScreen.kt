package bob.lumia.play.player

import android.content.Context
import android.graphics.Bitmap
import android.media.AudioManager
import android.os.SystemClock
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import bob.lumia.play.Settings
import bob.lumia.play.library.MediaRepo
import bob.lumia.play.subs.AssOverlayView
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Aspect modes: Media3 resize mode, or a forced aspect ratio inside FIT. */
data class AspectMode(val name: String, val resize: Int, val ratio: Float = 0f)
val ASPECTS = listOf(
    AspectMode("Fit", AspectRatioFrameLayout.RESIZE_MODE_FIT),
    AspectMode("Fill (crop)", AspectRatioFrameLayout.RESIZE_MODE_ZOOM),
    AspectMode("Stretch", AspectRatioFrameLayout.RESIZE_MODE_FILL),
    AspectMode("16:9", AspectRatioFrameLayout.RESIZE_MODE_FIT, 16f / 9f),
    AspectMode("4:3", AspectRatioFrameLayout.RESIZE_MODE_FIT, 4f / 3f),
    AspectMode("21:9", AspectRatioFrameLayout.RESIZE_MODE_FIT, 21f / 9f),
)

enum class Sheet { AUDIO, SUBS, SPEED, ASPECT, SLEEP, Lumia, MORE, QUALITY }

@UnstableApi
@Composable
fun PlayerScreen(act: PlayerActivity, inPip: Boolean, onExit: () -> Unit) {
    val ctx = LocalContext.current
    val player by PlayerHolder.playerFlow.collectAsState()
    val scope = rememberCoroutineScope()

    // ---- player state. isPlaying / buffering / duration change rarely and come from listener events; the position is
    // polled every 250 ms into its own state object that only the seek row reads, so the rest of the screen does not
    // recompose four times a second (1.0-alpha2 latency fix).
    var isPlaying by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(false) }
    var dur by remember { mutableLongStateOf(0L) }
    val clock = remember { PositionState() }
    val videoAspect by PlayerHolder.displayAspect.collectAsState()
    val surfaceGen by PlayerHolder.surfaceGen.collectAsState()
    DisposableEffect(player) {
        val p = player
        val l = object : Player.Listener {
            override fun onEvents(pl: Player, events: Player.Events) {
                isPlaying = pl.isPlaying; buffering = pl.playbackState == Player.STATE_BUFFERING
                dur = pl.duration.coerceAtLeast(0)
            }
        }
        p?.let { isPlaying = it.isPlaying; buffering = it.playbackState == Player.STATE_BUFFERING; dur = it.duration.coerceAtLeast(0); it.addListener(l) }
        onDispose { p?.removeListener(l) }
    }
    LaunchedEffect(player, inPip) {
        while (true) {
            player?.let { clock.pos = it.currentPosition; clock.buf = it.bufferedPosition }
            delay(if (inPip) 1000 else 250)
        }
    }

    // ---- UI state
    var controls by remember { mutableStateOf(true) }
    var lastTouch by remember { mutableLongStateOf(SystemClock.uptimeMillis()) }
    var locked by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    var aspect by remember { mutableIntStateOf(0) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var hint by remember { mutableStateOf<String?>(null) }
    var hintJob by remember { mutableStateOf<Job?>(null) }
    var seekPreviewMs by remember { mutableStateOf<Long?>(null) }
    var dragging by remember { mutableStateOf(false) }
    val showStats by Settings.showStats.state.collectAsState()
    val ambientOn by Settings.ambient.state.collectAsState()
    val error by PlayerHolder.error.collectAsState()
    val title by PlayerHolder.title.collectAsState()

    fun touch() { lastTouch = SystemClock.uptimeMillis() }
    fun flash(s: String) { hint = s; hintJob?.cancel(); hintJob = scope.launch { delay(900); hint = null } }
    LaunchedEffect(controls, lastTouch, isPlaying, sheet, dragging) {
        if (controls && isPlaying && sheet == null && !dragging) { delay(3500); controls = false }
    }
    BackHandler(enabled = locked) { flash("Screen locked") }
    BackHandler(enabled = !locked && !inPip) { onExit() }

    // ---- the video view. A new PlayerView (and so a new SurfaceView) for every player rebuild: a Surface that the
    // FFmpeg path drew into stays connected as a CPU producer, and EGL can't attach to it (EGL_BAD_ALLOC 0x3003).
    val pv = remember(surfaceGen) {
        PlayerView(ctx).apply {
            useController = false
            setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            setKeepContentOnPlayerReset(true)
            setEnableComposeSurfaceSyncWorkaround(true)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
    }
    // libass overlay: inside the content frame, so it always covers exactly the video's rectangle (also in PiP)
    val assOverlay = remember(pv) {
        AssOverlayView(ctx).also { v ->
            pv.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame)
                ?.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }
    LaunchedEffect(assOverlay, inPip) { assOverlay.pip = inPip }
    // the player outlives this screen (background audio): unhook the view so it can't leak the Activity
    DisposableEffect(pv) { onDispose { if (pv.player !== PlayerHolder.playerFlow.value) pv.player = null } }
    val currentPv by rememberUpdatedState(pv)
    DisposableEffect(Unit) { onDispose { currentPv.player = null } }  // leaving screen: unhook for real
    // subtitle style from settings
    val subSize by Settings.subSize.state.collectAsState()
    val subColor by Settings.subColor.state.collectAsState()
    val subEdge by Settings.subEdge.state.collectAsState()
    val subBg by Settings.subBgOpacity.state.collectAsState()
    val subBottom by Settings.subBottom.state.collectAsState()
    val subOverride by Settings.subOverrideAss.state.collectAsState()
    val subFont by Settings.subFont.state.collectAsState()
    val subFontFile by Settings.subFontFile.state.collectAsState()
    LaunchedEffect(pv, subSize, subColor, subEdge, subBg, subBottom, subOverride, inPip, subFont, subFontFile) {
        pv.subtitleView?.let { sv ->
            sv.setApplyEmbeddedStyles(!subOverride)
            sv.setApplyEmbeddedFontSizes(!subOverride)
            sv.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * subSize * (if (inPip) 1.6f else 1f))
            sv.setBottomPaddingFraction(if (inPip) 0.04f else subBottom)
            val edge = when (subEdge) { 1 -> CaptionStyleCompat.EDGE_TYPE_OUTLINE; 2 -> CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW; else -> CaptionStyleCompat.EDGE_TYPE_NONE }
            sv.setStyle(CaptionStyleCompat(subColor, android.graphics.Color.argb((subBg * 255).toInt(), 0, 0, 0), android.graphics.Color.TRANSPARENT,
                edge, android.graphics.Color.BLACK, bob.lumia.play.subs.SubFont.typeface()))
        }
    }
    LaunchedEffect(pv, aspect, videoAspect) {
        val a = ASPECTS[aspect]
        pv.resizeMode = a.resize
        if (a.ratio > 0f) (pv.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame))?.setAspectRatio(a.ratio)
        else if (videoAspect > 0f) (pv.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame))?.setAspectRatio(videoAspect)
    }
    LaunchedEffect(pv, zoom) { pv.videoSurfaceView?.let { it.scaleX = zoom; it.scaleY = zoom } }

    // ---- seek bar thumbnails
    val uri = PlayerHolder.currentUri
    val seekPreviewOn by Settings.seekPreview.state.collectAsState()
    val preview = remember(uri, seekPreviewOn) { if (uri != null && seekPreviewOn) SeekPreview(ctx.applicationContext, uri) else null }
    // closed on its own thread, not in the composition scope (which is already cancelled when this runs)
    DisposableEffect(preview) { onDispose { preview?.closeAsync() } }
    var previewBmp by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(seekPreviewMs) { val ms = seekPreviewMs; previewBmp = if (ms != null && preview?.supported == true) preview.frameAt(ms) else null }

    // ---- gestures
    val audio = remember { ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val gSeek by Settings.gestureSeek.state.collectAsState()
    val gBright by Settings.gestureBrightness.state.collectAsState()
    val gVol by Settings.gestureVolume.state.collectAsState()
    val gDouble by Settings.gestureDoubleTap.state.collectAsState()
    val gLong by Settings.gestureLongPress.state.collectAsState()
    val gPinch by Settings.gesturePinch.state.collectAsState()
    val dtSec by Settings.doubleTapSeconds.state.collectAsState()
    val sink = remember(player, gSeek, gBright, gVol, gPinch) {
        object : GestureSink {
            var seekStart = 0L; var seekTarget = 0L; var volAcc = 0f
            override fun onHorizontalStart() { if (gSeek) { seekStart = player?.currentPosition ?: 0; seekTarget = seekStart; dragging = true } }
            override fun onHorizontalDrag(dxFraction: Float) {
                if (!gSeek) return
                val d = dur.coerceAtLeast(1)
                // full width = 90 s, or the whole video if shorter
                seekTarget = (seekStart + (dxFraction * minOf(90_000L, d)).toLong()).coerceIn(0, d)
                val delta = (seekTarget - seekStart) / 1000
                hint = (if (delta >= 0) "+" else "") + delta + " s  ·  " + MediaRepo.formatDuration(seekTarget)
                seekPreviewMs = seekTarget
            }
            override fun onHorizontalEnd() { if (gSeek) { player?.seekTo(seekTarget); hint = null; seekPreviewMs = null; dragging = false } }
            override fun onVerticalStart(leftSide: Boolean) { volAcc = 0f }
            override fun onVerticalDrag(leftSide: Boolean, dyFraction: Float) {
                if (leftSide && gBright) {
                    val lp = act.window.attributes
                    val cur = if (lp.screenBrightness < 0) 0.5f else lp.screenBrightness
                    lp.screenBrightness = (cur + dyFraction * 1.2f).coerceIn(0.01f, 1f)
                    act.window.attributes = lp
                    flash("Brightness " + (lp.screenBrightness * 100).toInt() + "%")
                } else if (!leftSide && gVol) {
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    volAcc += dyFraction * max * 1.2f
                    val steps = volAcc.toInt()
                    if (steps != 0) {
                        volAcc -= steps
                        val v = (audio.getStreamVolume(AudioManager.STREAM_MUSIC) + steps).coerceIn(0, max)
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
                    }
                    flash("Volume " + audio.getStreamVolume(AudioManager.STREAM_MUSIC) + " / " + max)
                }
            }
            override fun onPinch(zoomDelta: Float) {
                if (!gPinch) return
                zoom = (zoom * zoomDelta).coerceIn(1f, 4f)
                flash("Zoom " + String.format("%.1fx", zoom))
            }
            override fun onPinchEnd() { if (zoom < 1.05f) zoom = 1f }
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AmbientGlow({ pv.videoSurfaceView as? SurfaceView }, active = ambientOn && isPlaying && !inPip && aspect == 0 && zoom == 1f)
        key(pv) { AndroidView(factory = { pv.apply { if (this.player !== player) this.player = player } },
            update = { if (it.player !== player) it.player = player }, modifier = Modifier.fillMaxSize()) }
        // Sponge phone bug: PlayerView not pointed at the (rebuilt) player -> black/no player.
        // Re-point explicitly whenever player or view identity changes, after any old-view dispose.
        LaunchedEffect(pv, player) { if (pv.player !== player) pv.player = player }

        if (!inPip) {
            // touch layer: taps (show/hide, double-tap seek, long-press 2x) + swipes/pinch
            Box(
                Modifier.fillMaxSize()
                    .pointerInput(locked, gDouble, gLong, dtSec, player) {
                        detectTapGestures(
                            onTap = { touch(); controls = !controls },
                            onDoubleTap = { o ->
                                if (locked) { controls = !controls; return@detectTapGestures }
                                val p = player ?: return@detectTapGestures
                                if (!gDouble) { if (p.isPlaying) p.pause() else p.play(); return@detectTapGestures }
                                val third = size.width / 3f
                                when {
                                    o.x < third -> { p.seekTo((p.currentPosition - dtSec * 1000L).coerceAtLeast(0)); flash("« $dtSec s") }
                                    o.x > 2 * third -> { p.seekTo(p.currentPosition + dtSec * 1000L); flash("$dtSec s »") }
                                    else -> if (p.isPlaying) p.pause() else p.play()
                                }
                            },
                            onPress = {
                                if (locked || !gLong) return@detectTapGestures
                                val p = player ?: return@detectTapGestures
                                val job = scope.launch {
                                    delay(500)
                                    val old = p.playbackParameters.speed
                                    p.setPlaybackSpeed(2f); hint = "2x ▶▶"
                                    try { awaitCancellationSafe() } finally { p.setPlaybackSpeed(old); hint = null }
                                }
                                tryAwaitRelease()
                                job.cancel()
                            },
                        )
                    }
                    .playerDragGestures(!locked, sink)
            )
        }

        // centre hint (seek, volume, brightness, 2x)
        hint?.let { h ->
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                previewBmp?.takeIf { dragging }?.let {
                    Image(it.asImageBitmap(), null, Modifier.size(192.dp, 108.dp).clip(RoundedCornerShape(8.dp)))
                    Spacer(Modifier.height(6.dp))
                }
                Text(h, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.background(Color(0x99000000), RoundedCornerShape(12.dp)).padding(horizontal = 16.dp, vertical = 8.dp))
            }
        }
        if (buffering && !inPip) CircularProgressIndicator(Modifier.align(Alignment.Center).size(48.dp), color = Color.White)

        if (showStats && !inPip) StatsOverlay(Modifier.align(Alignment.TopStart).padding(top = 64.dp, start = 12.dp))
        val recovering by PlayerHolder.recovering.collectAsState()
        if (error == null && !inPip) recovering?.let { r ->
            Text(r, color = Color.White, fontSize = 12.sp, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 120.dp)
                .background(Color(0x99000000), RoundedCornerShape(8.dp)).padding(8.dp))
        }
        error?.let { e ->
            if (!inPip) Text(e, color = Color.White, fontSize = 12.sp, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 120.dp)
                .background(Color(0xCCB00020), RoundedCornerShape(8.dp)).padding(8.dp))
        }

        // ---- "Up next" (autoplay next video in the folder)
        val upNext by PlayerHolder.upNext.collectAsState()
        upNext?.let { u ->
            if (!inPip) Card(Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 96.dp).widthIn(max = 320.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xE6202020))) {
                Column(Modifier.padding(12.dp)) {
                    Text("Up next in ${u.secondsLeft} s", color = Color(0xFFBBBBBB), fontSize = 12.sp)
                    Text(u.name, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { PlayerHolder.cancelUpNext() }) { Text("Cancel") }
                        Button(onClick = { PlayerHolder.upNextNow() }) { Text("Play now") }
                    }
                }
            }
        }

        // ---- controls
        // the overlay draws in its own hardware layer: the seek bar ticking does not redraw the rest
        if (!inPip) AnimatedVisibility(controls, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.graphicsLayer()) {
            if (locked) {
                Box(Modifier.fillMaxSize()) {
                    FilledTonalIconButton(onClick = { locked = false; touch(); flash("Unlocked") }, modifier = Modifier.align(Alignment.CenterStart).padding(24.dp)) {
                        Icon(Icons.Default.LockOpen, "Unlock")
                    }
                }
            } else Box(Modifier.fillMaxSize()) {
                // scrims
                Box(Modifier.fillMaxWidth().height(120.dp).align(Alignment.TopCenter).background(Brush.verticalGradient(listOf(Color(0xAA000000), Color.Transparent))))
                Box(Modifier.fillMaxWidth().height(160.dp).align(Alignment.BottomCenter).background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000)))))
                // top bar
                Row(Modifier.fillMaxWidth().align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)).padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onExit) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White) }
                    Text(title, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TopIcon(Icons.Default.HighQuality, "Quality") { sheet = Sheet.QUALITY; touch() }
                    TopIcon(Icons.Default.AutoAwesome, "Lumia") { sheet = Sheet.Lumia; touch() }
                    TopIcon(Icons.Default.Audiotrack, "Audio") { sheet = Sheet.AUDIO; touch() }
                    TopIcon(Icons.Default.Subtitles, "Subtitles") { sheet = Sheet.SUBS; touch() }
                    TopIcon(Icons.Default.MoreVert, "More") { sheet = Sheet.MORE; touch() }
                }
                // centre transport
                val qIdx by PlayerHolder.queueIndex.collectAsState()
                val queue by PlayerHolder.queue.collectAsState()
                val stepOn by Settings.frameStep.state.collectAsState()
                Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    if (qIdx >= 0 && queue.size > 1) RoundIcon(Icons.Default.SkipPrevious, "Previous video", 36.dp, enabled = qIdx > 0) { PlayerHolder.playPrev(); touch() }
                    if (stepOn && !isPlaying) RoundIcon(Icons.Default.ChevronLeft, "Previous frame", 36.dp) { PlayerHolder.frameStep(-1); touch() }
                    RoundIcon(Icons.Default.Replay10, "Back 10 s", 48.dp) { player?.let { it.seekTo((it.currentPosition - 10_000).coerceAtLeast(0)) }; touch() }
                    RoundIcon(if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, "Play/pause", 68.dp, accent = true) {
                        player?.let { if (it.isPlaying) it.pause() else { if (it.playbackState == Player.STATE_ENDED) it.seekTo(0); it.play() } }; touch()
                    }
                    RoundIcon(Icons.Default.Forward10, "Forward 10 s", 48.dp) { player?.let { it.seekTo(it.currentPosition + 10_000) }; touch() }
                    if (stepOn && !isPlaying) RoundIcon(Icons.Default.ChevronRight, "Next frame", 36.dp) { PlayerHolder.frameStep(1); touch() }
                    if (qIdx >= 0 && queue.size > 1) RoundIcon(Icons.Default.SkipNext, "Next video", 36.dp, enabled = qIdx < queue.size - 1) { PlayerHolder.playNext(); touch() }
                }
                // bottom: seek bar + tools
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)).padding(horizontal = 12.dp, vertical = 4.dp)) {
                    SeekRow(clock, dur, previewBmp,
                        onDrag = { dragging = true; seekPreviewMs = it.toLong(); touch() },
                        onSeek = { v -> player?.seekTo(v.toLong()); dragging = false; seekPreviewMs = null })
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        ToolIcon(Icons.Default.Lock, "Lock") { locked = true; touch() }
                        ToolIcon(Icons.Default.AspectRatio, ASPECTS[aspect].name) { aspect = (aspect + 1) % ASPECTS.size; zoom = 1f; flash(ASPECTS[aspect].name); touch() }
                        ToolIcon(Icons.Default.Speed, speedLabel(player?.playbackParameters?.speed ?: 1f)) { sheet = Sheet.SPEED; touch() }
                        val rot = act.rotateMode.value
                        ToolIcon(when (rot) {
                            RotateMode.AUTO -> Icons.Default.ScreenRotation
                            RotateMode.LANDSCAPE -> Icons.Default.StayCurrentLandscape
                            RotateMode.PORTRAIT -> Icons.Default.StayCurrentPortrait
                        }, rot.label) { flash(act.cycleRotation().label); touch() }
                        ToolIcon(Icons.Default.Bedtime, "Sleep") { sheet = Sheet.SLEEP; touch() }
                        val skipOn by Settings.skipButton.state.collectAsState()
                        val skipSec by Settings.skipSeconds.state.collectAsState()
                        // 1.0-alpha5: "Skip OP", length from the Settings slider (30..150 s), theme accent
                        if (skipOn) FilledTonalButton(onClick = { val s = bob.lumia.play.SkipOp.clamp(skipSec); PlayerHolder.skipForward(s); flash("Skip OP +$s s »"); touch() },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp), modifier = Modifier.align(Alignment.CenterVertically),
                            colors = ButtonDefaults.filledTonalButtonColors(containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                                contentColor = MaterialTheme.colorScheme.onPrimary)) {
                            Text("Skip OP", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        }
                        ToolIcon(Icons.Default.PictureInPictureAlt, "PiP") { act.enterPip() }
                    }
                }
            }
        }
    }

    sheet?.let { s -> PlayerSheet(s, act, onDismiss = { sheet = null; touch() }, onAspect = { aspect = it; zoom = 1f }, aspect = aspect) }
}

private suspend fun awaitCancellationSafe() { kotlinx.coroutines.awaitCancellation() }

/** Playback position, written by the 250 ms poll; read only by SeekRow. */
@Stable
class PositionState {
    var pos by mutableLongStateOf(0L)
    var buf by mutableLongStateOf(0L)
}

@Composable
private fun SeekRow(clock: PositionState, dur: Long, previewBmp: Bitmap?, onDrag: (Float) -> Unit, onSeek: (Float) -> Unit) {
    var dragPos by remember { mutableStateOf<Float?>(null) }
    val max = maxOf(1f, dur.toFloat())
    if (dragPos != null && previewBmp != null) {
        val frac = (dragPos ?: 0f) / max
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val x = (maxWidth - 160.dp) * frac
            Column(Modifier.offset(x = x), horizontalAlignment = Alignment.CenterHorizontally) {
                Image(previewBmp.asImageBitmap(), null, Modifier.size(160.dp, 90.dp).clip(RoundedCornerShape(6.dp)))
                Text(MediaRepo.formatDuration((dragPos ?: 0f).toLong()), color = Color.White, fontSize = 12.sp)
            }
        }
    }
    // the text only changes once a second: derivedStateOf keeps the 250 ms position ticks from recomposing it
    val shownSec by remember { derivedStateOf { ((dragPos?.toLong() ?: clock.pos) / 1000) } }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(MediaRepo.formatDuration(shownSec * 1000), color = Color.White, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        Slider(
            value = (dragPos ?: clock.pos.toFloat()).coerceIn(0f, max),
            onValueChange = { dragPos = it; onDrag(it) },
            onValueChangeFinished = { dragPos?.let(onSeek); dragPos = null },
            valueRange = 0f..max,
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
            colors = SliderDefaults.colors(inactiveTrackColor = Color(0x55FFFFFF)),
        )
        Text(MediaRepo.formatDuration(dur), color = Color.White, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun TopIcon(icon: ImageVector, desc: String, onClick: () -> Unit) =
    IconButton(onClick = onClick) { Icon(icon, desc, tint = Color.White) }

@Composable
private fun RoundIcon(icon: ImageVector, desc: String, size: androidx.compose.ui.unit.Dp, enabled: Boolean = true, accent: Boolean = false, onClick: () -> Unit) {
    // 1.0-alpha5: the play/pause button carries the theme's primary accent
    val bg = if (accent) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f) else Color(0x55000000)
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(size + 16.dp).background(bg, CircleShape)) {
        Icon(icon, desc, tint = if (enabled) Color.White else Color(0x66FFFFFF), modifier = Modifier.size(size))
    }
}

@Composable
private fun ToolIcon(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clip(RoundedCornerShape(8.dp))) {
        IconButton(onClick = onClick) { Icon(icon, label, tint = Color.White) }
    }
}

@UnstableApi
@Composable
fun StatsOverlay(modifier: Modifier) {
    var text by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        var lastFrames = 0L; var lastDropped = 0
        while (true) {
            val p: ExoPlayer? = PlayerHolder.player
            if (p != null) {
                val dc = p.videoDecoderCounters
                val frames = dc?.renderedOutputBufferCount?.toLong() ?: 0L
                val fps = frames - lastFrames; lastFrames = frames
                val droppedTotal = dc?.droppedBufferCount ?: 0
                val dropped = maxOf(0, droppedTotal - lastDropped); lastDropped = droppedTotal
                // source fps from the source only (1.0-alpha3); the output-side meters are shown separately
                val src = PlayerHolder.sourceFpsLine.value
                val outMeasured = if (PlayerHolder.effectFps > 0) PlayerHolder.effectFps else PlayerHolder.playerFps.fps()
                val vf = p.videoFormat; val af = p.audioFormat
                val sv = PlayerHolder.stableVolume
                text = buildString {
                    append(PlayerHolder.lumiaLabel.value).append("  |  ").append(PlayerHolder.pipeline.value.ifEmpty { "-" }).append('\n')
                    append(src).append("  |  ").append("$fps fps out").append(if (outMeasured > 0) String.format(" (%.1f)", outMeasured) else "")
                        .append(", $dropped dropped/s, buffer ${p.totalBufferedDuration / 1000}s\n")
                    if (PlayerHolder.streamTypeLine.value.isNotEmpty()) append(PlayerHolder.streamTypeLine.value).append('\n')
                    append("Video: ").append(vf?.let { "${it.sampleMimeType} ${it.width}x${it.height}" } ?: "-").append(" · ").append(PlayerHolder.videoDecoderName.value).append('\n')
                    append("Audio: ").append(af?.let { "${it.sampleMimeType} ${it.channelCount}ch ${it.sampleRate}Hz" } ?: "-").append(" · ").append(PlayerHolder.audioDecoderName.value).append('\n')
                    append("Subs: ").append(if (bob.lumia.play.subs.AssEngine.active) "libass (" + bob.lumia.play.subs.AssEngine.status() + ")" else if (Settings.assRenderer.value == 0) "Media3 (libass idle)" else "Media3 basic ASS").append('\n')
                    if (PlayerHolder.externalAudioLabels.value.isNotEmpty()) append("Ext audio: ").append(PlayerHolder.externalAudioLabels.value.size).append(", delay ").append(PlayerHolder.audioDelayMs.value).append(" ms\n")
                    append("Stable volume: ").append(if (sv.enabled) String.format("%+.1f dB (%s)", sv.currentGainDb, if (sv.usingZig) "Zig" else "Kotlin") else "off").append('\n')
                    append("GPU: ").append(PlayerHolder.gpuName.value.ifEmpty { "(starts with an effect)" }).append("  |  SoC: ").append(LumiaModes.socName())
                    if (PlayerHolder.gpuLine.value.isNotEmpty()) append('\n').append(PlayerHolder.gpuLine.value)
                    if (PlayerHolder.lastError.value.isNotEmpty()) append("\nLast error: ").append(PlayerHolder.lastError.value.take(400))
                }
            }
            delay(1000)
        }
    }
    Text(text, color = Color.White, fontSize = 10.sp, lineHeight = 12.sp, fontFamily = FontFamily.Monospace,
        modifier = modifier.background(Color(0x99000000), RoundedCornerShape(6.dp)).padding(6.dp))
}

fun speedLabel(s: Float): String = (if (s == s.toInt().toFloat()) s.toInt().toString() else ("%.2f".format(s)).trimEnd('0').trimEnd('.')) + "x"
