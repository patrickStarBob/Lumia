package bob.lumia.play.settings

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings as SysSettings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.filled.Check
import kotlinx.coroutines.launch
import androidx.media3.common.util.UnstableApi
import bob.lumia.play.BuildConfig
import bob.lumia.play.Settings
import bob.lumia.play.player.LumiaModes
import bob.lumia.play.player.PlayerHolder
import bob.lumia.play.player.TuneDialog
import bob.lumia.play.subs.SubCharset
import bob.lumia.play.embed.FingerprintProfile
import bob.lumia.play.embed.LearnedRules
import bob.lumia.play.embed.PrivacyShield
import bob.lumia.play.subs.SubtitleLoader

val SUB_COLORS = listOf(0xFFFFFFFF.toInt(), 0xFFFFEB3B.toInt(), 0xFF80DEEA.toInt(), 0xFFA5D6A7.toInt(), 0xFFFFCC80.toInt(), 0xFFF48FB1.toInt())
/** Preferred track languages (1.0-alpha3): ISO 639-1 code to name; "" = the device language. */
val LANGS = listOf("" to "Device language", "ja" to "Japanese", "en" to "English", "hi" to "Hindi", "ta" to "Tamil", "te" to "Telugu",
    "ko" to "Korean", "zh" to "Chinese", "es" to "Spanish", "fr" to "French", "de" to "German", "it" to "Italian", "pt" to "Portuguese", "ru" to "Russian", "ar" to "Arabic")

val DECODER_NAMES = listOf("Hardware first, software fallback", "Hardware only (MediaCodec)", "Software preferred (FFmpeg)")

@androidx.annotation.OptIn(UnstableApi::class)
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit, onLicences: () -> Unit, title: String = "Settings", showBack: Boolean = true) {
    val ctx = LocalContext.current
    var tune by remember { mutableStateOf(false) }
    Scaffold(contentWindowInsets = WindowInsets.systemBars.only(WindowInsetsSides.Horizontal), topBar = {
        TopAppBar(title = { Text(title) }, navigationIcon = { if (showBack) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } })
    }) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp)) {
            item { Header("Appearance") }
            item { ThemeGalleryGrid() }
            item { Choice("Mode (Material You and System default)", listOf("System", "Light", "Dark"), Settings.theme) }

            item { Header("Playback") }
            item { Toggle("Ambient mode", "Soft glow from the video's colours around the picture", Settings.ambient) }
            item { Toggle("Stable volume", "Evens out quiet dialogue and loud scenes", Settings.stableVolume) { PlayerHolder.stableVolume.enabled = it } }
            item { Toggle("Resume where you left off", null, Settings.resume) }
            item { Toggle("Background audio", "Keep playing when you leave the app", Settings.backgroundAudio) }
            item { Toggle("Picture-in-picture on home", null, Settings.autoPip) }
            item { Toggle("Seek bar thumbnails", "Local files only", Settings.seekPreview) }
            item { ChoiceInt("Double-tap seeks", listOf(5, 10, 15, 30), { "$it s" }, Settings.doubleTapSeconds) }
            item {
                val m by Settings.decoderMode.state.collectAsState()
                Picker("Decoder", DECODER_NAMES, m) { PlayerHolder.setDecoderMode(it) }
            }
            item { Toggle("Show stats overlay", null, Settings.showStats) }
            item { Toggle("Autoplay next video in the folder", "Shows an \"Up next\" countdown at the end", Settings.autoplayNext) }
            item { Toggle("Skip OP button", "Jumps ahead by the length below (anime openings)", Settings.skipButton) }
            item { SkipOpSlider() }
            item { Toggle("Frame step buttons", "One frame back / forward while paused", Settings.frameStep) }

            item { Header("Languages") }
            item {
                val a by Settings.prefAudioLang.state.collectAsState()
                Picker("Preferred audio language", LANGS.map { it.second }, LANGS.indexOfFirst { it.first == a }.coerceAtLeast(0)) {
                    Settings.prefAudioLang.set(LANGS[it].first); PlayerHolder.applyTrackPrefs()
                }
            }
            item {
                val t by Settings.prefSubLang.state.collectAsState()
                Picker("Preferred subtitle language", LANGS.map { it.second }, LANGS.indexOfFirst { it.first == t }.coerceAtLeast(0)) {
                    Settings.prefSubLang.set(LANGS[it].first); PlayerHolder.applyTrackPrefs()
                }
            }
            item { Toggle("Load same-name audio", "movie.m4a / movie.ja.mka next to movie.mkv (needs All files access)", Settings.audioAutoLoad) }

            item { Header("Gestures") }
            item { Toggle("Swipe left/right to seek", null, Settings.gestureSeek) }
            item { Toggle("Swipe on the left for brightness", null, Settings.gestureBrightness) }
            item { Toggle("Swipe on the right for volume", null, Settings.gestureVolume) }
            item { Toggle("Double-tap to seek", null, Settings.gestureDoubleTap) }
            item { Toggle("Long-press for 2x speed", null, Settings.gestureLongPress) }
            item { Toggle("Pinch to zoom", null, Settings.gesturePinch) }

            item { Header("Lumia enhancement") }
            item { Toggle("Lumia shader engine", "Off = plain hardware output, lowest power", Settings.lumiaEngine) { PlayerHolder.setEngine(it) } }
            item {
                val m by Settings.lumiaMode.state.collectAsState()
                Picker("Default mode", LumiaModes.list.map { it.name }, m) { PlayerHolder.setLumiaMode(it) }
            }
            item {
                val m by Settings.lumiaProc.state.collectAsState()
                Picker("AI size", LumiaModes.PROC_NAMES, m) { Settings.lumiaProc.set(it); PlayerHolder.applyChain() }
            }
            item { ListItem(headlineContent = { Text("Tune for this GPU") }, supportingContent = { Text("10 s benchmark, copy or share the table") }, modifier = Modifier.clickable { tune = true }) }

            item { Header("Subtitles") }
            item { SliderPref("Text size", Settings.subSize, 0.5f..2.5f) { "${(it * 100).toInt()}%" } }
            item { ColorPref() }
            item { Choice("Edge", listOf("None", "Outline", "Drop shadow"), Settings.subEdge) }
            item { SliderPref("Background", Settings.subBgOpacity, 0f..1f) { "${(it * 100).toInt()}%" } }
            item { SliderPref("Bottom margin", Settings.subBottom, 0f..0.3f) { "${(it * 100).toInt()}%" } }
            item {
                val r by Settings.assRenderer.state.collectAsState()
                Picker("ASS/SSA renderer", listOf("libass (full typesetting, fonts from MKV)", "basic (Media3)"), r) { PlayerHolder.setAssRenderer(it) }
            }
            item { SubFontPref() }
            item { Toggle("Override ASS/SSA styling", "Basic renderer only: these styles instead of the file's own", Settings.subOverrideAss) }
            item { Toggle("Show subtitles by default", "Picks a track in your language or an untagged one", Settings.subDefaultOn) { PlayerHolder.applyTrackPrefs() } }
            item {
                Toggle("Load same-name subtitles", "movie.srt / movie.en.ass next to movie.mkv", Settings.subAutoLoad)
                if (Build.VERSION.SDK_INT >= 30 && !SubtitleLoader.canReadSiblings()) {
                    Text("Needs “All files access” to read subtitle files next to your videos.", style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp))
                    TextButton(modifier = Modifier.padding(horizontal = 8.dp), onClick = {
                        runCatching { ctx.startActivity(Intent(SysSettings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + ctx.packageName))) }
                    }) { Text("Grant all files access") }
                }
            }
            item {
                val cs by Settings.subCharset.state.collectAsState()
                Picker("Text encoding (external files)", SubCharset.choices.map { if (it == "auto") "Auto-detect" else it }, SubCharset.choices.indexOf(cs).coerceAtLeast(0)) {
                    Settings.subCharset.set(SubCharset.choices[it])
                }
            }

            item { Header("Embed bridge & privacy shields") }
            item { Toggle("Auto-handoff to Lumia player", "Captured HLS/DASH plays natively with cloned headers", Settings.embedAutoHandoff) }
            item { Toggle("Fingerprint masking", "Generic User-Agent, no cookies, tracking/device headers stripped from stream requests", Settings.embedMasking) }
            item {
                val prof by Settings.embedProfile.state.collectAsState()
                Picker("Masking profile", FingerprintProfile.entries.map { it.label },
                    FingerprintProfile.entries.indexOf(FingerprintProfile.fromId(prof)).coerceAtLeast(0)) {
                    Settings.embedProfile.set(FingerprintProfile.entries[it].id)
                }
            }
            item { Toggle("Block trackers in embeds", "Analytics, ad and pop-under hosts get an empty response", Settings.embedBlockTrackers) }
            item { Toggle("Reduce fingerprinting", "Canvas noise, generic CPU/memory and screen size in embed pages", Settings.embedReduceFp) }
            item { Toggle("Block WebRTC", "Embed pages can't open peer connections (no local IP leak)", Settings.embedBlockWebRtc) }
            item { Toggle("Clear site data on exit", "Cookies, storage and cache of embed pages", Settings.embedClearOnExit) }
            item {
                LaunchedEffect(Unit) { LearnedRules.init(ctx) }
                val rules by LearnedRules.rules.collectAsState()
                Column {
                    ListItem(headlineContent = { Text("Learned embed rules (${rules.size})") },
                        supportingContent = { Text(if (rules.isEmpty())
                            "None yet. Rules are saved locally when the bridge captures a stream, and never leave this device."
                            else PrivacyShield.statsLine()) })
                    rules.forEach { rule ->
                        ListItem(headlineContent = { Text(rule.embedHost, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { Text("${rule.preferredFormat} via ${rule.cdnHostHint} · found ${rule.successCount}× · played ${rule.playSuccess}✓/${rule.playFailures}✗" +
                                (if (rule.hasEndpoint()) " · endpoint ${rule.endpointTemplate} (${rule.endpointSuccess}✓/${rule.endpointFailures}✗)" else "") +
                                (if (rule.sniffFirst() && !rule.endpointUsable()) " · sniff-first" else ""), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            trailingContent = { TextButton(onClick = { LearnedRules.forget(rule.embedHost) }) { Text("Forget") } })
                    }
                    if (rules.isNotEmpty()) TextButton(onClick = { LearnedRules.clearAll() },
                        modifier = Modifier.padding(horizontal = 16.dp)) { Text("Clear all learned rules") }
                }
            }

            item { Header("About") }
            item { ListItem(headlineContent = { Text("Lumia Player ${BuildConfig.VERSION_NAME}") }, supportingContent = { Text("Build ${BuildConfig.VERSION_CODE}") }) }
            item { ListItem(headlineContent = { Text("Licences") }, supportingContent = { Text("Open-source notices") }, modifier = Modifier.clickable { onLicences() }) }
        }
    }
    if (tune) TuneDialog { tune = false }
}

@Composable
fun Header(t: String) = Text(t, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 4.dp))

@Composable
fun Toggle(title: String, sub: String?, pref: Settings.Pref<Boolean>, onChange: (Boolean) -> Unit = {}) {
    val v by pref.state.collectAsState()
    ListItem(
        modifier = Modifier.clickable { pref.set(!v); onChange(!v) },
        headlineContent = { Text(title) },
        supportingContent = sub?.let { { Text(it) } },
        trailingContent = { Switch(v, { pref.set(it); onChange(it) }) },
    )
}

@Composable
fun Choice(title: String, options: List<String>, pref: Settings.Pref<Int>) {
    val v by pref.state.collectAsState()
    Picker(title, options, v) { pref.set(it) }
}

@Composable
fun <T> ChoiceInt(title: String, options: List<T>, label: (T) -> String, pref: Settings.Pref<T>) {
    val v by pref.state.collectAsState()
    Picker(title, options.map(label), options.indexOf(v).coerceAtLeast(0)) { pref.set(options[it]) }
}

@Composable
fun Picker(title: String, options: List<String>, selected: Int, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ListItem(
        modifier = Modifier.clickable { open = true },
        headlineContent = { Text(title) },
        supportingContent = { Text(options.getOrElse(selected) { "" }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
    )
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(title) },
        text = {
            LazyColumn {
                items(options.size) { i ->
                    Row(Modifier.fillMaxWidth().clickable { onPick(i); open = false }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(i == selected, { onPick(i); open = false })
                        Text(options[i])
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } },
    )
}

@Composable
fun SliderPref(title: String, pref: Settings.Pref<Float>, range: ClosedFloatingPointRange<Float>, label: (Float) -> String) {
    val v by pref.state.collectAsState()
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row { Text(title, Modifier.weight(1f)); Text(label(v), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Slider(v, { pref.set(it) }, valueRange = range)
    }
}

@Composable
fun ColorPref() {
    val v by Settings.subColor.state.collectAsState()
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text("Text colour")
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SUB_COLORS.forEach { c ->
                Box(Modifier.size(32.dp).background(Color(c), CircleShape)
                    .border(if (c == v) 3.dp else 1.dp, if (c == v) MaterialTheme.colorScheme.primary else Color.Gray, CircleShape)
                    .clickable { Settings.subColor.set(c) })
            }
        }
    }
}

// ---- 1.0-alpha5

@Composable
fun SkipOpSlider() {
    val v by Settings.skipSeconds.state.collectAsState()
    val cur = bob.lumia.play.SkipOp.clamp(v)
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row { Text("Skip OP length", Modifier.weight(1f)); Text("$cur s", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Slider(cur.toFloat(), { Settings.skipSeconds.set(bob.lumia.play.SkipOp.fromSlider(it)) },
            valueRange = bob.lumia.play.SkipOp.MIN.toFloat()..bob.lumia.play.SkipOp.MAX.toFloat(),
            steps = (bob.lumia.play.SkipOp.MAX - bob.lumia.play.SkipOp.MIN) / bob.lumia.play.SkipOp.STEP - 1)
    }
}

@Composable
fun SubFontPref() {
    val ctx = LocalContext.current
    val mode by Settings.subFont.state.collectAsState()
    val family by Settings.subFontFamily.state.collectAsState()
    val file by Settings.subFontFile.state.collectAsState()
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    val pick = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) scope.launch {
            error = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { bob.lumia.play.subs.SubFont.import(ctx.applicationContext, u) }
        }
    }
    val names = bob.lumia.play.subs.SubFont.NAMES
    val label = if (mode == bob.lumia.play.subs.SubFont.FILE && family.isNotEmpty()) "Font file: $family" else names.getOrElse(mode) { names[0] }
    Picker("Default subtitle font", names.dropLast(1) + "Pick a font file (.ttf/.otf)…", mode.coerceIn(0, names.size - 1)) { i ->
        if (i == bob.lumia.play.subs.SubFont.FILE) pick.launch(arrayOf("font/ttf", "font/otf", "font/sfnt", "application/x-font-ttf",
            "application/x-font-otf", "application/vnd.ms-opentype", "application/font-sfnt", "application/octet-stream"))
        else { Settings.subFont.set(i); bob.lumia.play.subs.AssEngine.applyDefaultFont() }
    }
    Text(label + " · used when a subtitle doesn't name a font (ASS fonts named in the file still win)",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
    if (mode == bob.lumia.play.subs.SubFont.FILE && file.isNotEmpty() && !java.io.File(file).isFile)
        Text("The picked font file is missing; pick it again.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp))
    error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp)) }
}

private data class ThemeCard(val id: String, val name: String, val tag: String, val dots: List<Color>, val bg: Color, val fg: Color)

/** 2-column gallery: three colour dots, name, tag chip; the selected card has an outline. */
@Composable
fun ThemeGalleryGrid() {
    val ctx = LocalContext.current
    val stored by Settings.themeId.state.collectAsState()
    val dyn by Settings.dynamicColor.state.collectAsState()
    val current = bob.lumia.play.ui.ThemeGallery.resolve(stored, dyn, Build.VERSION.SDK_INT)
    val cards = remember {
        val l = mutableListOf<ThemeCard>()
        if (Build.VERSION.SDK_INT >= 31) {
            val d = androidx.compose.material3.dynamicDarkColorScheme(ctx)
            l += ThemeCard(bob.lumia.play.ui.ThemeGallery.DYNAMIC, "Material You (dynamic)", "System", listOf(d.primary, d.secondary, d.tertiary), d.surface, d.onSurface)
        }
        l += ThemeCard(bob.lumia.play.ui.ThemeGallery.SYSTEM, "System default", "System", listOf(Color(0xFFB9A6FF), Color(0xFF8FD3FF), Color(0xFF1C1B1F)), Color(0xFF1C1B1F), Color.White)
        bob.lumia.play.ui.ThemeGallery.themes.forEach { t ->
            val p = bob.lumia.play.ui.ThemePalette.build(t)
            l += ThemeCard(t.id, t.name, t.tag, listOf(Color(t.primary), Color(t.secondary), Color(t.background)), Color(p.surfaceContainer), Color(p.onSurface))
        }
        l
    }
    Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Theme", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 4.dp))
        cards.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { c ->
                    val sel = c.id == current
                    Card(
                        onClick = {
                            Settings.themeId.set(c.id)
                            if (c.id == bob.lumia.play.ui.ThemeGallery.DYNAMIC) Settings.dynamicColor.set(true)
                            else if (c.id == bob.lumia.play.ui.ThemeGallery.SYSTEM) Settings.dynamicColor.set(false)
                        },
                        modifier = Modifier.weight(1f),
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = c.bg, contentColor = c.fg),
                        border = if (sel) androidx.compose.foundation.BorderStroke(3.dp, MaterialTheme.colorScheme.primary)
                                 else androidx.compose.foundation.BorderStroke(1.dp, c.fg.copy(alpha = 0.15f)),
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                c.dots.forEach { d -> Box(Modifier.size(18.dp).background(d, CircleShape).border(1.dp, c.fg.copy(alpha = 0.35f), CircleShape)) }
                                Spacer(Modifier.weight(1f))
                                if (sel) Icon(androidx.compose.material.icons.Icons.Default.Check, "Selected", Modifier.size(18.dp), tint = c.dots[0])
                            }
                            Spacer(Modifier.height(10.dp))
                            Text(c.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.height(6.dp))
                            Text(c.tag, style = MaterialTheme.typography.labelSmall, color = c.dots[0],
                                modifier = Modifier.border(1.dp, c.dots[0].copy(alpha = 0.6f), androidx.compose.foundation.shape.RoundedCornerShape(50))
                                    .padding(horizontal = 8.dp, vertical = 2.dp))
                        }
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}
