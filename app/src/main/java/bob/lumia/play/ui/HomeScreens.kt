package bob.lumia.play.ui

import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import bob.lumia.play.Settings
import bob.lumia.play.Stores
import bob.lumia.play.embed.EmbedActivity
import bob.lumia.play.embed.EmbedInput
import bob.lumia.play.embed.LearnedRules
import bob.lumia.play.player.StreamType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Bottom-nav home views (alpha6): Embed and Stream are their own destinations, like nocturne's
 * Library / Stream / Embed / Studio bar, instead of dialogs hiding over the library.
 * The embed view is only the front door — paste, toggles, Resolve/Sniff — the bridge itself
 * (resolve, sniffer, handoff, shields) still runs in [EmbedActivity].
 */
@Composable
fun EmbedHomeScreen() {
    val ctx = LocalContext.current
    var text by rememberSaveable { mutableStateOf("") }
    val result = remember(text) { if (text.isBlank()) null else EmbedInput.parse(text) }
    val ok = result as? EmbedInput.Result.Ok
    LaunchedEffect(Unit) { LearnedRules.init(ctx) }
    val rules by LearnedRules.rules.collectAsState()
    val matched = remember(ok, rules) { ok?.let { o -> rules.firstOrNull { it.embedHost.equals(o.host, ignoreCase = true) } } }
    val autoHandoff by Settings.embedAutoHandoff.state.collectAsState()
    val animeTuning by Settings.lumiaEngine.state.collectAsState()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Direct Embed Bridge", style = MaterialTheme.typography.headlineLarge)
                Text("Captures HLS/DASH playlists with matching masked CDN headers",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(14.dp)) {
                Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(Icons.Default.Shield, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(14.dp))
                    Text(if (rules.isNotEmpty()) "${rules.size} LEARNED" else "PRIVATE",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Code, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text("Embed URL or <iframe>", style = MaterialTheme.typography.titleMedium)
                    }
                    matched?.let { rule ->
                        Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(8.dp)) {
                            Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Icon(Icons.Default.AutoMode, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(13.dp))
                                Text("Learned · ${rule.preferredFormat}" + if (rule.hasEndpoint()) " · endpoint" else "",
                                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = text, onValueChange = { text = it },
                    label = { Text("Paste HTTPS embed link or iframe tag") },
                    minLines = 2, maxLines = 4, modifier = Modifier.fillMaxWidth(),
                    isError = result is EmbedInput.Result.Error,
                    supportingText = {
                        when (result) {
                            is EmbedInput.Result.Error -> Text(result.message, color = MaterialTheme.colorScheme.error)
                            is EmbedInput.Result.Ok -> Text("Opens " + result.host)
                            null -> {}
                        }
                    },
                )

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Auto-handoff HLS / DASH to Media3", style = MaterialTheme.typography.bodySmall)
                        Text("Clones masked CDN headers, shuts down embed, plays natively",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = autoHandoff, onCheckedChange = { Settings.embedAutoHandoff.set(it) })
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Anime Tuning mode", style = MaterialTheme.typography.bodySmall)
                        Text("Lumia shader enhancement for the native player",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = animeTuning, onCheckedChange = { Settings.lumiaEngine.set(it) })
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = { ok?.let { EmbedActivity.start(ctx, it.url) } }, enabled = ok != null,
                        modifier = Modifier.weight(1f).height(50.dp)) {
                        Icon(Icons.Default.RocketLaunch, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Resolve Stream")
                    }
                    OutlinedButton(onClick = { ok?.let { EmbedActivity.start(ctx, it.url, sniff = true) } }, enabled = ok != null,
                        modifier = Modifier.height(50.dp)) {
                        Text("Sniff")
                    }
                }
            }
        }

        Text("Resolve tries the learned endpoint first, then static extraction; the sandboxed sniffer is the fallback " +
            "when the page hides its stream. Trackers are blocked, headers are masked, and learned rules stay on this device.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Stream destination: direct HLS/DASH/file URL, type detection and history (was the library dialog). */
@Composable
fun StreamHomeScreen(onOpen: (Uri, String?) -> Unit) {
    var url by rememberSaveable { mutableStateOf("") }
    val history by Stores.urlHistory.collectAsState()
    val scope = rememberCoroutineScope()
    var detecting by remember { mutableStateOf(false) }
    var detected by remember { mutableStateOf<StreamType.Result?>(null) }
    val byExt = remember(url) { StreamType.fromExtension(url.trim()) }
    val animeTuning by Settings.lumiaEngine.state.collectAsState()

    fun play(u: String) {
        if (detected != null) { Stores.addUrl(u); onOpen(Uri.parse(u), null); return }
        detecting = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { StreamType.detect(u) }
            detected = r; detecting = false
            Stores.addUrl(u); Stores.setStreamKind(u, StreamType.encode(r))
            kotlinx.coroutines.delay(600)   // let the detected type show for a moment
            onOpen(Uri.parse(u), null)
        }
    }

    Column(
        Modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column {
            Text("Network Stream", style = MaterialTheme.typography.headlineLarge)
            Text("Play an HLS, DASH or direct file URL in the native player",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(url, { url = it; detected = null }, label = { Text("HLS, DASH or file URL") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                val typeText = when {
                    detecting -> "Detecting stream type…"
                    detected != null -> "Type: " + detected!!.line()
                    url.isBlank() -> null
                    byExt != StreamType.Kind.UNKNOWN -> "Type: " + StreamType.Result(byExt, "extension").line()
                    else -> "Type: checked when you press Play"
                }
                typeText?.let {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (detecting) { CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp); Spacer(Modifier.width(6.dp)) }
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Anime Tuning mode", style = MaterialTheme.typography.bodySmall)
                    Switch(checked = animeTuning, onCheckedChange = { Settings.lumiaEngine.set(it) })
                }
                Button(onClick = { play(url.trim()) }, enabled = url.isNotBlank() && !detecting,
                    modifier = Modifier.fillMaxWidth().height(50.dp)) {
                    Icon(Icons.Default.PlayArrow, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Play")
                }
            }
        }
        if (history.isNotEmpty()) {
            Text("History", style = MaterialTheme.typography.titleMedium)
            LazyColumn(Modifier.weight(1f)) {
                items(history, key = { it }) { h ->
                    Row(Modifier.fillMaxWidth().clickable { url = h; detected = StreamType.decode(Stores.streamKind(h)) }
                        .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Language, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(8.dp))
                        Text(h, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                        IconButton(onClick = { Stores.removeUrl(h) }, Modifier.size(32.dp)) {
                            Icon(Icons.Default.Close, "Remove", Modifier.size(16.dp))
                        }
                    }
                }
            }
        }
    }
}
