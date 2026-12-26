package bob.lumia.play.player

import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import bob.lumia.play.Settings
import bob.lumia.play.settings.DECODER_NAMES
import bob.lumia.play.settings.SliderPref
import bob.lumia.play.settings.Toggle
import bob.lumia.play.subs.DelayedTextRenderer
import bob.lumia.play.subs.SubCharset
import java.util.Locale

data class TrackRow(val group: Tracks.Group, val index: Int, val label: String, val selected: Boolean, val supported: Boolean)

@UnstableApi
fun tracksOf(type: Int): List<TrackRow> {
    val p = PlayerHolder.player ?: return emptyList()
    val out = mutableListOf<TrackRow>()
    var n = 0
    for (g in p.currentTracks.groups) {
        if (g.type != type) continue
        val ext = if (type == C.TRACK_TYPE_AUDIO) PlayerHolder.externalAudioLabel(g.mediaTrackGroup.id) else null
        for (i in 0 until g.length) {
            n++
            val d = describe(g.getTrackFormat(i), n)
            out += TrackRow(g, i, if (ext != null) "$ext · " + d.substringAfter(" · ", d) else d, g.isTrackSelected(i), g.isTrackSupported(i))
        }
    }
    return out
}

private fun describe(f: Format, n: Int): String {
    val parts = mutableListOf<String>()
    parts += f.label ?: f.language?.let { Locale.forLanguageTag(it).displayName.ifEmpty { it } } ?: "Track $n"
    if (f.label != null && f.language != null && f.language != "und") parts += Locale.forLanguageTag(f.language!!).displayLanguage
    val mime = f.sampleMimeType ?: f.codecs ?: ""
    parts += when (mime) {
        MimeTypes.TEXT_SSA -> "ASS/SSA"; MimeTypes.APPLICATION_SUBRIP -> "SRT"; MimeTypes.TEXT_VTT -> "WebVTT"
        MimeTypes.APPLICATION_PGS -> "PGS (image)"; MimeTypes.APPLICATION_VOBSUB -> "VobSub (image)"; MimeTypes.APPLICATION_TTML -> "TTML"
        MimeTypes.APPLICATION_TX3G -> "tx3g"; MimeTypes.APPLICATION_CEA608, MimeTypes.APPLICATION_CEA708 -> "CC"
        else -> mime.substringAfter('/').uppercase(Locale.US)
    }
    if (f.channelCount > 0) parts += "${f.channelCount}ch"
    if ((f.selectionFlags and C.SELECTION_FLAG_FORCED) != 0) parts += "forced"
    return parts.filter { it.isNotBlank() }.joinToString(" · ")
}

@UnstableApi
private fun select(type: Int, row: TrackRow?) {
    val p = PlayerHolder.player ?: return
    val b = p.trackSelectionParameters.buildUpon()
    if (row == null) b.setTrackTypeDisabled(type, true)
    else {
        // the sheet's rows were read from the player at composition time; a rebuild (decoder
        // fallback, engine toggle) swaps the instance, and its track groups are not this player's.
        // Re-find the same group on the live player, and drop the tap if it no longer exists.
        val live = p.currentTracks.groups.firstOrNull {
            it.type == type && it.mediaTrackGroup.id == row.group.mediaTrackGroup.id && row.index < it.length
        } ?: return
        b.setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(live.mediaTrackGroup, row.index))
    }
    p.trackSelectionParameters = b.build()
    if (type == C.TRACK_TYPE_AUDIO) PlayerHolder.onAudioTrackChosen(row?.group?.mediaTrackGroup?.id)
}

/** One video rendition for the quality picker. */
data class QualityRow(val group: Tracks.Group, val index: Int, val label: String,
                      val selected: Boolean, val supported: Boolean, val height: Int, val bitrate: Int)

@UnstableApi
fun qualityRows(): List<QualityRow> {
    val p = PlayerHolder.player ?: return emptyList()
    val out = mutableListOf<QualityRow>()
    for (g in p.currentTracks.groups) {
        if (g.type != C.TRACK_TYPE_VIDEO) continue
        for (i in 0 until g.length) {
            val f = g.getTrackFormat(i)
            out += QualityRow(g, i, describeQuality(f), g.isTrackSelected(i), g.isTrackSupported(i),
                f.height, f.bitrate)
        }
    }
    return out.sortedWith(compareByDescending<QualityRow> { it.height }.thenByDescending { it.bitrate })
}

private fun describeQuality(f: Format): String {
    val parts = mutableListOf<String>()
    parts += if (f.height > 0) "${f.height}p" else (f.label ?: "Video")
    if (f.width > 0 && f.height > 0) parts += "${f.width}×${f.height}"
    if (f.bitrate > 0) parts += if (f.bitrate >= 1_000_000)
        String.format(Locale.US, "%.1f Mb/s", f.bitrate / 1_000_000.0)
        else "${f.bitrate / 1000} kb/s"
    val codec = (f.codecs ?: f.sampleMimeType?.substringAfter('/'))?.uppercase(Locale.US)
    codec?.let { parts += when {
        it.startsWith("AVC") || it == "H264" -> "H.264"
        it.startsWith("HEV") || it.startsWith("HVC") || it == "H265" -> "H.265"
        it.startsWith("VP9") || it.startsWith("VP09") -> "VP9"
        it.startsWith("AV01") || it == "AV1" -> "AV1"
        else -> it.substringBefore('.')
    } }
    if (f.frameRate > 0) parts += "${f.frameRate.toInt()} fps"
    f.label?.takeIf { it.isNotBlank() && !it.equals(parts.firstOrNull(), true) }?.let { parts += it }
    return parts.joinToString(" · ")
}

/** True when no manual video override is set: adaptive (Auto) quality. */
@UnstableApi
fun qualityIsAuto(): Boolean {
    val p = PlayerHolder.player ?: return true
    return p.trackSelectionParameters.overrides.keys.none { it.type == C.TRACK_TYPE_VIDEO }
}

@UnstableApi
private fun selectQuality(row: QualityRow?) {
    val p = PlayerHolder.player ?: return
    val b = p.trackSelectionParameters.buildUpon()
        .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
        .setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
        .setMaxVideoBitrate(Int.MAX_VALUE)
    if (row == null) {
        b.clearOverridesOfType(C.TRACK_TYPE_VIDEO)   // Auto: adaptive again
    } else {
        // re-find the group on the live player (rebuild may have swapped the instance)
        val live = p.currentTracks.groups.firstOrNull {
            it.type == C.TRACK_TYPE_VIDEO && it.mediaTrackGroup.id == row.group.mediaTrackGroup.id &&
                row.index < it.length
        } ?: return
        b.setOverrideForType(TrackSelectionOverride(live.mediaTrackGroup, row.index))
    }
    p.trackSelectionParameters = b.build()
}

/**
 * Quality picker, reachable anytime from the player top bar: Auto (adaptive) plus every
 * video rendition the stream/container offers, highest first. A single-rendition source
 * still shows its one quality. Rows refresh while open (tracks arrive after prepare,
 * adaptive switches move the selected mark).
 */
@UnstableApi
@Composable
private fun QualitySheet() {
    var tick by remember { mutableIntStateOf(0) }
    val livePlayer by PlayerHolder.playerFlow.collectAsState()
    LaunchedEffect(livePlayer) { while (true) { kotlinx.coroutines.delay(1000); tick++ } }
    val rows = remember(tick, livePlayer) { qualityRows() }
    val auto = remember(tick, livePlayer) { qualityIsAuto() }
    Title("Quality")
    RadioRow("Auto (adaptive)" + rows.firstOrNull { it.selected }?.let { " · now ${it.label.substringBefore(" ·")}" }.orEmpty(),
        auto) { selectQuality(null); tick++ }
    if (rows.isEmpty()) Text("No video tracks yet", Modifier.padding(horizontal = 20.dp))
    rows.forEach { r ->
        RadioRow(r.label + if (!r.supported) " (not supported)" else "",
            !auto && r.selected, r.supported) { selectQuality(r); tick++ }
    }
    if (rows.size == 1) Text("This source offers a single quality.",
        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
}

@UnstableApi
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerSheet(s: Sheet, act: PlayerActivity, onDismiss: () -> Unit, onAspect: (Int) -> Unit, aspect: Int) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state) {
        LazyColumn(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            item {
                when (s) {
                    Sheet.QUALITY -> QualitySheet()
                    Sheet.AUDIO -> AudioSheet()
                    Sheet.SUBS -> SubsSheet()
                    Sheet.SPEED -> SpeedSheet()
                    Sheet.ASPECT -> Column { ASPECTS.forEachIndexed { i, a -> RadioRow(a.name, i == aspect) { onAspect(i); onDismiss() } } }
                    Sheet.SLEEP -> SleepSheet(onDismiss)
                    Sheet.Lumia -> LumiaSheet()
                    Sheet.MORE -> MoreSheet(act, onDismiss, aspect, onAspect)
                }
            }
        }
    }
}

@Composable
private fun Title(t: String) = Text(t, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(start = 20.dp, top = 4.dp, bottom = 8.dp))

@Composable
fun RadioRow(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(horizontal = 12.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick, enabled = enabled)
        Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@UnstableApi
@Composable
private fun AudioSheet() {
    var tick by remember { mutableIntStateOf(0) }
    val livePlayer by PlayerHolder.playerFlow.collectAsState()
    val rows = remember(tick, livePlayer) { tracksOf(C.TRACK_TYPE_AUDIO) }
    Title("Audio track")
    if (rows.isEmpty()) Text("No audio tracks", Modifier.padding(horizontal = 20.dp))
    rows.forEach { r -> RadioRow(r.label + if (!r.supported) " (not supported)" else "", r.selected, r.supported) { select(C.TRACK_TYPE_AUDIO, r); tick++ } }
    val ctx = LocalContext.current
    val ext by PlayerHolder.externalAudioLabels.collectAsState()
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) PlayerHolder.addExternalAudio(ctx, u) { msg -> Toast.makeText(ctx.applicationContext, msg, Toast.LENGTH_LONG).show(); tick++ }
    }
    Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { pick.launch(arrayOf("audio/*", "video/x-matroska", "application/octet-stream", "*/*")) }) {
            Icon(Icons.Default.FileOpen, null); Spacer(Modifier.width(6.dp)); Text("Load audio file")
        }
        if (ext.isNotEmpty()) TextButton(onClick = { PlayerHolder.removeExternalAudio(); tick++ }) { Text("Remove external") }
    }
    if (ext.isNotEmpty()) {
        Text("External: " + ext.joinToString(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 20.dp))
        val delay by PlayerHolder.audioDelayMs.collectAsState()
        Text("Audio sync (external tracks)", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            FilledTonalButton(onClick = { PlayerHolder.setAudioDelay(delay - 500) }) { Text("-0.5s") }
            IconButton(onClick = { PlayerHolder.setAudioDelay(delay - 50) }) { Icon(Icons.Default.Remove, "-50 ms") }
            Text((if (delay > 0) "+" else "") + delay + " ms", modifier = Modifier.width(96.dp), style = MaterialTheme.typography.titleMedium,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            IconButton(onClick = { PlayerHolder.setAudioDelay(delay + 50) }) { Icon(Icons.Default.Add, "+50 ms") }
            FilledTonalButton(onClick = { PlayerHolder.setAudioDelay(delay + 500) }) { Text("+0.5s") }
            TextButton(onClick = { PlayerHolder.setAudioDelay(0) }) { Text("Reset") }
        }
        Text("+ plays the audio later, - earlier. Remembered for this video.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 20.dp))
    }
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    Toggle("Stable volume", "Evens out quiet dialogue and loud scenes", Settings.stableVolume) { PlayerHolder.stableVolume.enabled = it }
}

@UnstableApi
@Composable
private fun SubsSheet() {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val livePlayer by PlayerHolder.playerFlow.collectAsState()
    val rows = remember(tick, livePlayer) { tracksOf(C.TRACK_TYPE_TEXT) }
    val off = remember(tick, livePlayer) { PlayerHolder.player?.trackSelectionParameters?.disabledTrackTypes?.contains(C.TRACK_TYPE_TEXT) == true || rows.none { it.selected } }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) PlayerHolder.addExternalSubtitle(ctx, u) { msg -> Toast.makeText(ctx.applicationContext, msg, Toast.LENGTH_LONG).show(); tick++ }
    }
    var delayMs by remember { mutableLongStateOf(DelayedTextRenderer.delayUs / 1000) }
    val ext by PlayerHolder.externalSubLabels.collectAsState()
    val cs by Settings.subCharset.state.collectAsState()
    val detected by PlayerHolder.lastCharset.collectAsState()
    var csOpen by remember { mutableStateOf(false) }

    Title("Subtitles")
    RadioRow("Off", off) { select(C.TRACK_TYPE_TEXT, null); tick++ }
    rows.forEach { r -> RadioRow(r.label + if (!r.supported) " (not supported)" else "", r.selected && !off, r.supported) { select(C.TRACK_TYPE_TEXT, r); tick++ } }
    Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        OutlinedButton(onClick = { pick.launch(arrayOf("*/*")) }) { Icon(Icons.Default.FileOpen, null); Spacer(Modifier.width(6.dp)); Text("Load subtitle file") }
    }
    if (ext.isNotEmpty()) Text("External: " + ext.joinToString(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 20.dp))
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    Text("Sync (delay)", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 20.dp))
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        fun set(ms: Long) { delayMs = ms.coerceIn(-60_000, 60_000); DelayedTextRenderer.delayUs = delayMs * 1000 }
        FilledTonalButton(onClick = { set(delayMs - 500) }) { Text("-0.5s") }
        IconButton(onClick = { set(delayMs - 50) }) { Icon(Icons.Default.Remove, "-50 ms") }
        Text((if (delayMs > 0) "+" else "") + delayMs + " ms", modifier = Modifier.width(96.dp), style = MaterialTheme.typography.titleMedium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        IconButton(onClick = { set(delayMs + 50) }) { Icon(Icons.Default.Add, "+50 ms") }
        FilledTonalButton(onClick = { set(delayMs + 500) }) { Text("+0.5s") }
        TextButton(onClick = { set(0) }) { Text("Reset") }
    }
    Text("+ shows subtitles later, - earlier", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 20.dp))
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    ListItem(
        headlineContent = { Text("Text encoding (external files)") },
        supportingContent = { Text((if (cs == "auto") "Auto-detect" else cs) + if (detected.isNotEmpty() && cs == "auto") " → $detected" else "") },
        modifier = Modifier.clickable { csOpen = !csOpen },
    )
    if (csOpen) SubCharset.choices.forEach { c ->
        RadioRow(if (c == "auto") "Auto-detect" else c, c == cs) { csOpen = false; PlayerHolder.recodeExternalSubs(c) }
    }
    val assR by Settings.assRenderer.state.collectAsState()
    Text("ASS/SSA renderer", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
    Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(assR == 0, { PlayerHolder.setAssRenderer(0); tick++ }, { Text("libass (full)") }, enabled = bob.lumia.play.subs.LibAss.loaded)
        FilterChip(assR == 1, { PlayerHolder.setAssRenderer(1); tick++ }, { Text("basic") })
    }
    Toggle("Override ASS/SSA styling", "Basic renderer only: your style instead of the file's", Settings.subOverrideAss)
    SliderPref("Text size", Settings.subSize, 0.5f..2.5f) { "${(it * 100).toInt()}%" }
    SliderPref("Bottom margin", Settings.subBottom, 0f..0.3f) { "${(it * 100).toInt()}%" }
}

@UnstableApi
@Composable
private fun SpeedSheet() {
    val livePlayer by PlayerHolder.playerFlow.collectAsState()
    var sp by remember(livePlayer) { mutableFloatStateOf(PlayerHolder.player?.playbackParameters?.speed ?: 1f) }
    fun apply(v: Float) { sp = v; PlayerHolder.player?.setPlaybackSpeed(v) }
    Title("Speed: " + speedLabel(sp))
    val presets = listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f)
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        presets.take(5).forEach { v -> FilterChip(sp == v, { apply(v) }, { Text(speedLabel(v)) }) }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        presets.drop(5).forEach { v -> FilterChip(sp == v, { apply(v) }, { Text(speedLabel(v)) }) }
    }
    Slider(sp, { apply(Math.round(it * 20) / 20f) }, valueRange = 0.25f..4f, modifier = Modifier.padding(horizontal = 20.dp))
}

@UnstableApi
@Composable
private fun SleepSheet(onDismiss: () -> Unit) {
    val at by PlayerHolder.sleepAt.collectAsState()
    Title(when {
        at == -1L -> "Sleep: at the end of this video"
        at > 0 -> "Sleep in " + ((at - SystemClock.elapsedRealtime()) / 60000 + 1) + " min"
        else -> "Sleep timer"
    })
    RadioRow("Off", at == 0L) { PlayerHolder.sleepAt.value = 0; onDismiss() }
    listOf(15, 30, 45, 60, 90, 120).forEach { m -> RadioRow("$m minutes", false) { PlayerHolder.sleepAt.value = SystemClock.elapsedRealtime() + m * 60_000L; onDismiss() } }
    RadioRow("End of this video", at == -1L) { PlayerHolder.sleepAt.value = -1; onDismiss() }
}

@UnstableApi
@Composable
private fun LumiaSheet() {
    val mode by Settings.lumiaMode.state.collectAsState()
    val proc by Settings.lumiaProc.state.collectAsState()
    val fetch by Settings.fetchMode.state.collectAsState()
    val engine by Settings.lumiaEngine.state.collectAsState()
    val sw by PlayerHolder.softwareActive.collectAsState()
    val label by PlayerHolder.lumiaLabel.collectAsState()
    var tune by remember { mutableStateOf(false) }
    Title("Lumia enhancement")
    Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 20.dp))
    if (sw) Text("Software (FFmpeg) decoding is active: shaders only run on hardware decoding.", color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
    Toggle("Lumia shader engine", "Off = plain hardware output (re-opens the video)", Settings.lumiaEngine) { PlayerHolder.setEngine(it) }
    if (engine && !sw) {
        LumiaModes.list.forEachIndexed { i, m -> RadioRow(m.name, i == mode) { PlayerHolder.setLumiaMode(i) } }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text("AI size", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 20.dp))
        LumiaModes.PROC_NAMES.forEachIndexed { i, n -> RadioRow(n, i == proc) { Settings.lumiaProc.set(i); PlayerHolder.applyChain() } }
        Text("Fetch style", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            LumiaModes.FETCH_LABELS.forEachIndexed { i, n -> FilterChip(fetch == i, { PlayerHolder.setFetchMode(i) }, { Text(n) }) }
        }
        Toggle("Per-pass fixes", "Invalidate + VAO quad + state off (v0.9); off by default on Mali", Settings.invalidate) { PlayerHolder.setPassOptions() }
        Toggle("NEAREST intermediates", "Identical output, fewer filter ops (v0.9)", Settings.nearest) { PlayerHolder.setPassOptions() }
    }
    Toggle("Stats overlay", "fps, drops, GPU ms per pass, decoders", Settings.showStats)
    ListItem(headlineContent = { Text("Tune for this GPU") }, supportingContent = { Text("10 s benchmark (pauses playback)") },
        leadingContent = { Icon(Icons.Default.Tune, null) }, modifier = Modifier.clickable { tune = true })
    if (tune) TuneDialog { tune = false }
}

@UnstableApi
@Composable
private fun MoreSheet(act: PlayerActivity, onDismiss: () -> Unit, aspect: Int, onAspect: (Int) -> Unit) {
    val dm by Settings.decoderMode.state.collectAsState()
    val vdec by PlayerHolder.videoDecoderName.collectAsState()
    val adec by PlayerHolder.audioDecoderName.collectAsState()
    Title("More")
    Toggle("Ambient mode", "Glow from the video's colours", Settings.ambient)
    Toggle("Stable volume", null, Settings.stableVolume) { PlayerHolder.stableVolume.enabled = it }
    Toggle("Background audio", "Keep playing when you leave the app", Settings.backgroundAudio)
    Toggle("Picture-in-picture on home", null, Settings.autoPip)
    Toggle("Stats overlay", null, Settings.showStats)
    Toggle("Autoplay next in folder", "\"Up next\" countdown at the end of a video", Settings.autoplayNext)
    Toggle("Skip OP button", "Jumps " + bob.lumia.play.SkipOp.clamp(Settings.skipSeconds.value) + " s (anime openings), length in Settings", Settings.skipButton)
    Toggle("Frame step buttons", "◀ ▶ one frame while paused", Settings.frameStep)
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    Text("Decoder", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 20.dp))
    DECODER_NAMES.forEachIndexed { i, n -> RadioRow(n, i == dm) { PlayerHolder.setDecoderMode(i) } }
    Text("In use: video " + vdec.ifEmpty { "-" } + ", audio " + adec.ifEmpty { "-" }, style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    Text("Aspect ratio", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 20.dp))
    ASPECTS.forEachIndexed { i, a -> RadioRow(a.name, i == aspect) { onAspect(i) } }
    ListItem(headlineContent = { Text("Picture-in-picture now") }, leadingContent = { Icon(Icons.Default.PictureInPictureAlt, null) },
        modifier = Modifier.clickable { onDismiss(); act.enterPip() })
}
