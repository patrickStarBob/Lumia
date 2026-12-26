package bob.lumia.play.embed

import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import bob.lumia.play.Settings
import bob.lumia.play.SkipOp
import bob.lumia.play.library.MediaRepo
import bob.lumia.play.player.speedLabel
import kotlinx.coroutines.delay

const val CONTROLS_UNAVAILABLE = "Controls unavailable for this embed; use the page's own player"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EmbedScreen(act: EmbedActivity) {
    val full = act.fullscreen.value
    val custom = act.customView.value
    val pip = act.inPip.value
    val boxFull = full || pip
    BackHandler {
        when {
            custom != null -> act.exitCustomView()
            full -> act.setFullscreen(false)
            else -> act.finish()
        }
    }
    Box(Modifier.fillMaxSize().background(if (boxFull) Color.Black else MaterialTheme.colorScheme.background)) {
        Column(Modifier.fillMaxSize()) {
            if (!boxFull) EmbedTopBar(act)
            // the one WebView stays at this call site in every mode (only its size changes), so it is never re-parented
            Box(if (boxFull) Modifier.fillMaxWidth().weight(1f) else Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black)) {
                AndroidView(factory = { act.webView.also { (it.parent as? ViewGroup)?.removeView(it) } }, modifier = Modifier.fillMaxSize())
                if (full && !pip) FullscreenOverlay(act)
            }
            if (!boxFull) {
                val p = act.progress.intValue
                if (p in 1..99) LinearProgressIndicator(progress = { p / 100f }, modifier = Modifier.fillMaxWidth())
                BridgePanel(act, Modifier.weight(1f))
            }
        }
        if (custom != null) {
            AndroidView(
                factory = { ctx -> FrameLayout(ctx).apply { setBackgroundColor(android.graphics.Color.BLACK) } },
                update = { fl ->
                    if (fl.childCount == 0 || fl.getChildAt(0) !== custom) {
                        fl.removeAllViews(); (custom.parent as? ViewGroup)?.removeView(custom)
                        fl.addView(custom, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
        act.notice.value?.let { n ->
            if (!pip) Text(n, color = Color.White, fontSize = 13.sp,
                modifier = Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(bottom = 24.dp)
                    .background(Color(0xCC000000), RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 8.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EmbedTopBar(act: EmbedActivity) {
    var menu by remember { mutableStateOf(false) }
    TopAppBar(
        navigationIcon = { IconButton(onClick = { act.finish() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
        title = {
            Column {
                Text(act.pageTitle.value.ifEmpty { act.host }, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Lock, null, Modifier.size(12.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(" " + act.host, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        actions = {
            BlockedChip(act.blocked.intValue)
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Text("Reload") }, leadingIcon = { Icon(Icons.Default.Refresh, null) }, onClick = { menu = false; act.reload() })
                    PrefItem("Reduce fingerprinting", Settings.embedReduceFp, enabled = act.docStartSupported) { menu = false; act.privacyChanged() }
                    PrefItem("Block WebRTC", Settings.embedBlockWebRtc, enabled = act.docStartSupported) { menu = false; act.privacyChanged() }
                    PrefItem("Clear site data on exit", Settings.embedClearOnExit) { menu = false }
                    PrefItem("Auto-handoff to Lumia player", Settings.embedAutoHandoff) { menu = false }
                    PrefItem("Fingerprint masking", Settings.embedMasking) { menu = false; act.reload() }
                    PrefItem("Block trackers", Settings.embedBlockTrackers) { menu = false }
                }
            }
        },
    )
}

@Composable
private fun PrefItem(title: String, pref: Settings.Pref<Boolean>, enabled: Boolean = true, after: () -> Unit) {
    val v by pref.state.collectAsState()
    DropdownMenuItem(enabled = enabled, text = { Text(if (enabled) title else "$title (needs a newer WebView)") },
        leadingIcon = { Checkbox(checked = v && enabled, onCheckedChange = null) },
        onClick = { pref.set(!v); after() })
}

@Composable
private fun BlockedChip(n: Int) {
    AssistChip(onClick = {}, label = { Text("Blocked $n tracker" + if (n == 1) "" else "s", fontSize = 12.sp) },
        leadingIcon = { Icon(Icons.Default.Shield, null, Modifier.size(16.dp)) }, modifier = Modifier.padding(end = 4.dp))
}

@Composable
private fun BridgePanel(act: EmbedActivity, modifier: Modifier) {
    val resolving = act.resolving.value
    val result = act.result.value
    val capturedStreams = act.capturedStreams.value
    val sniffing = act.sniffing.value
    val autoHandoff by Settings.embedAutoHandoff.state.collectAsState()
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Shield, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text("Direct Embed Bridge", style = MaterialTheme.typography.titleMedium)
                Text("Captures HLS/DASH playlists with cloned headers, plays natively in Lumia",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            act.learnedRule.value?.let { rule ->
                AssistChip(onClick = {}, label = { Text(
                    "Learned · ${rule.preferredFormat}" + (if (rule.hasEndpoint()) " · endpoint" else ""),
                    fontSize = 12.sp) })
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Auto-handoff to Lumia player", style = MaterialTheme.typography.bodyMedium)
                Text("Clones masked CDN headers, shuts down the embed, plays natively",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = autoHandoff, onCheckedChange = { Settings.embedAutoHandoff.set(it) })
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = { act.resolve() }, enabled = !resolving, modifier = Modifier.weight(1f).height(48.dp)) {
                if (resolving) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)); Text("Resolving…") }
                else { Icon(Icons.Default.RocketLaunch, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Resolve Stream") }
            }
            OutlinedButton(onClick = { if (sniffing) act.stopSniff() else act.startSniff() }, enabled = !resolving, modifier = Modifier.height(48.dp)) {
                Text(if (sniffing) "Stop Sniffer" else "Sniff")
            }
        }
        if (resolving) Text("Resolving the embed page without running its scripts…",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (capturedStreams.isNotEmpty()) {
            // Continuous capture, newest first: changing server inside the embed player adds
            // the new server's stream here instead of being ignored after the first fetch.
            Text("Captured streams (${capturedStreams.size} · newest first · headers synced)",
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            capturedStreams.forEach { entry -> StreamCard(entry.stream) { act.playStream(entry.stream) } }
        }
        val capturedSubtitles = act.capturedSubtitles.value
        if (capturedSubtitles.isNotEmpty()) {
            Text("Captured subtitles (${capturedSubtitles.size} · side-loaded in Lumia player)",
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            capturedSubtitles.forEach { sub ->
                Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Default.Subtitles, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            Text(sub.label + (sub.language?.let { " · $it" } ?: ""),
                                style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${sub.ext.uppercase()} · ${sub.host}", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        when (result) {
            is ExtractionResult.Success -> {
                Text("Direct Server Streams (${result.streams.size})", style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary)
                result.streams.forEach { stream -> StreamCard(stream) { act.playStream(stream, result.resolvedPageUrl) } }
            }
            is ExtractionResult.NoDirectStream -> Text(result.reason, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            is ExtractionResult.Error -> Text(result.message, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error)
            null -> {}
        }
        if (sniffing) {
            Text("Sandboxed Playlist Sniffer · blocked ${act.blocked.intValue} trackers · ${PrivacyShield.statsLine()}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            PageControls(act)
        }
        Text("Trackers and ads on the built-in list are blocked, third-party cookies are off, camera, microphone " +
            "and location are denied" + (if (Settings.embedClearOnExit.value) ", and site data is cleared when you leave." else ".") +
            " Native playback sends a masked User-Agent and no cookies; learned domain rules stay on this device (Settings → Embed).",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun StreamCard(stream: ExtractedStream, onPlay: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onPlay)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(8.dp)) {
                Text(stream.formatLabel, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(stream.host, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // never show the full signed URL: query/fragment (tokens) are redacted
                Text("${stream.sourceHint} · ${redactedStreamUrl(stream.url)}", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Button(onClick = onPlay) {
                Icon(Icons.Default.PlayArrow, "Play directly", Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Play")
            }
        }
    }
}

/** Stream URL safe to display: scheme/host/path only, signed query and fragment redacted. */
private fun redactedStreamUrl(url: String): String {
    val base = url.substringBefore('?').substringBefore('#')
    return if ('?' in url || '#' in url) "$base?…" else base
}

/** Fallback: play the page's own video here, with Lumia controls when reachable. */
@Composable
private fun PageControls(act: EmbedActivity) {
    val st = act.status.value
    when (st) {
        EmbedControlLogic.Status.SEARCHING -> Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp))
            Text("Looking for the page's video…", style = MaterialTheme.typography.bodyMedium)
        }
        EmbedControlLogic.Status.UNAVAILABLE -> Text(CONTROLS_UNAVAILABLE, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        EmbedControlLogic.Status.AVAILABLE -> Text("Lumia controls · " + timeLine(act), style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
    }
    val on = st == EmbedControlLogic.Status.AVAILABLE
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        PanelIcon(Icons.Default.Replay10, "Back 10 s", on) { act.seekBy(-10.0) }
        FilledIconButton(onClick = { act.togglePlay() }, enabled = on, modifier = Modifier.size(56.dp)) {
            Icon(if (act.playing.value) Icons.Default.Pause else Icons.Default.PlayArrow, "Play/pause", Modifier.size(32.dp))
        }
        PanelIcon(Icons.Default.Forward10, "Forward 10 s", on) { act.seekBy(10.0) }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
        val skipOn by Settings.skipButton.state.collectAsState()
        if (skipOn) FilledTonalButton(onClick = { act.skipOp() }, enabled = on) { Text("Skip OP") }
        SpeedButton(act, on, Color.Unspecified)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
        OutlinedButton(onClick = { act.setFullscreen(true) }) { Icon(Icons.Default.Fullscreen, null); Spacer(Modifier.width(6.dp)); Text("Full screen") }
        OutlinedButton(onClick = { act.enterPip() }) { Icon(Icons.Default.PictureInPictureAlt, null); Spacer(Modifier.width(6.dp)); Text("PiP") }
    }
}

private fun timeLine(act: EmbedActivity): String {
    val pos = (act.posSec.floatValue * 1000).toLong()
    val dur = act.durSec.floatValue
    return MediaRepo.formatDuration(pos) + (if (dur > 0) " / " + MediaRepo.formatDuration((dur * 1000).toLong()) else " · live") +
        (if (act.rate.floatValue != 1f) " · " + speedLabel(act.rate.floatValue) else "")
}

@Composable
private fun PanelIcon(icon: ImageVector, desc: String, enabled: Boolean, onClick: () -> Unit) =
    FilledTonalIconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp)) { Icon(icon, desc) }

@Composable
private fun SpeedButton(act: EmbedActivity, enabled: Boolean, tint: Color) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, enabled = enabled) {
            Icon(Icons.Default.Speed, null, tint = if (tint == Color.Unspecified) LocalContentColor.current else tint)
            Spacer(Modifier.width(4.dp))
            Text(speedLabel(act.rate.floatValue), color = if (tint == Color.Unspecified) Color.Unspecified else tint)
        }
        DropdownMenu(open, { open = false }) {
            EmbedControlLogic.SPEEDS.forEach { s ->
                DropdownMenuItem(text = { Text(speedLabel(s)) }, onClick = { act.setRate(s); open = false },
                    leadingIcon = { if (s == act.rate.floatValue) Icon(Icons.Default.Check, null) })
            }
        }
    }
}

/** Box fullscreen: double-tap left/right seeks, a tap shows the controls; "Touch page" hands touches to the page. */
@Composable
private fun FullscreenOverlay(act: EmbedActivity) {
    val on = act.status.value == EmbedControlLogic.Status.AVAILABLE
    var touchPage by remember { mutableStateOf(false) }
    var controls by remember { mutableStateOf(true) }
    var poke by remember { mutableIntStateOf(0) }
    var hint by remember { mutableStateOf<String?>(null) }
    val n by Settings.doubleTapSeconds.state.collectAsState()
    LaunchedEffect(controls, poke) { if (controls) { delay(3500); controls = false } }
    LaunchedEffect(hint) { if (hint != null) { delay(700); hint = null } }
    val gestures = on && !touchPage
    Box(Modifier.fillMaxSize()) {
        if (gestures) Box(Modifier.fillMaxSize().pointerInput(n) {
            detectTapGestures(
                onTap = { controls = !controls; poke++ },
                onDoubleTap = { o ->
                    val fwd = o.x > size.width / 2f
                    act.seekBy(if (fwd) n.toDouble() else -n.toDouble())
                    hint = if (fwd) "+$n s »" else "« −$n s"
                },
            )
        })
        hint?.let { Text(it, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.align(Alignment.Center).background(Color(0x99000000), RoundedCornerShape(12.dp)).padding(horizontal = 16.dp, vertical = 8.dp)) }
        // with touches going to the page there is no tap to bring the bar back: keep a small handle visible
        val showBar = controls || !gestures
        AnimatedVisibility(showBar, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize()) {
                Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().background(Color(0x88000000))
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)).padding(4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { act.setFullscreen(false) }) { Icon(Icons.Default.FullscreenExit, "Exit full screen", tint = Color.White) }
                    Text(act.host, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text("Blocked ${act.blocked.intValue}", color = Color(0xFFCCCCCC), fontSize = 12.sp, modifier = Modifier.padding(horizontal = 8.dp))
                    if (on) FilterChip(selected = touchPage, onClick = { touchPage = !touchPage; poke++ },
                        label = { Text("Touch page", color = Color.White, fontSize = 12.sp) },
                        leadingIcon = { Icon(Icons.Default.TouchApp, null, tint = Color.White, modifier = Modifier.size(16.dp)) })
                    IconButton(onClick = { act.enterPip() }) { Icon(Icons.Default.PictureInPictureAlt, "PiP", tint = Color.White) }
                }
                if (!on && act.status.value == EmbedControlLogic.Status.UNAVAILABLE && controls)
                    Text(CONTROLS_UNAVAILABLE, color = Color.White, fontSize = 12.sp, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp)
                        .background(Color(0x99000000), RoundedCornerShape(8.dp)).padding(8.dp))
                if (on && controls) {
                    Row(Modifier.align(Alignment.Center), horizontalArrangement = Arrangement.spacedBy(28.dp), verticalAlignment = Alignment.CenterVertically) {
                        OverlayIcon(Icons.Default.Replay10, "Back 10 s", 40.dp) { act.seekBy(-10.0); poke++ }
                        IconButton(onClick = { act.togglePlay(); poke++ }, modifier = Modifier.size(80.dp)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.55f), CircleShape)) {
                            Icon(if (act.playing.value) Icons.Default.Pause else Icons.Default.PlayArrow, "Play/pause", tint = Color.White, modifier = Modifier.size(56.dp))
                        }
                        OverlayIcon(Icons.Default.Forward10, "Forward 10 s", 40.dp) { act.seekBy(10.0); poke++ }
                    }
                    Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color(0x88000000))
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)).padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(timeLine(act), color = Color.White, fontSize = 12.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
                        val skipOn by Settings.skipButton.state.collectAsState()
                        if (skipOn) FilledTonalButton(onClick = { act.skipOp(); hint = "Skip OP +${SkipOp.clamp(Settings.skipSeconds.value)} s »"; poke++ },
                            colors = ButtonDefaults.filledTonalButtonColors(containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                                contentColor = MaterialTheme.colorScheme.onPrimary)) { Text("Skip OP", fontWeight = FontWeight.SemiBold) }
                        SpeedButton(act, true, Color.White)
                        IconButton(onClick = { act.pageFullscreen(); poke++ }) { Icon(Icons.Default.OpenInFull, "Page full screen", tint = Color.White) }
                    }
                }
            }
        }
    }
}

@Composable
private fun OverlayIcon(icon: ImageVector, desc: String, size: androidx.compose.ui.unit.Dp, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(size + 16.dp).background(Color(0x55000000), CircleShape)) {
        Icon(icon, desc, tint = Color.White, modifier = Modifier.size(size))
    }
}
