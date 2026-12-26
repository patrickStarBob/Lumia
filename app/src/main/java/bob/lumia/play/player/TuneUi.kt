package bob.lumia.play.player

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import bob.lumia.play.TuneBench
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** "Tune for this GPU" (TuneBench from v0.8/0.9): ~10 s offscreen benchmark, table, copy/share, JSON in app files. */
@UnstableApi
@Composable
fun TuneDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var progress by remember { mutableStateOf("Benchmarking at 1280x720 (about 10 s). Playback is paused so the GPU is idle…") }
    var result by remember { mutableStateOf<TuneBench.Result?>(null) }
    var saved by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        PlayerHolder.player?.pause()
        val r = withContext(Dispatchers.Default) { TuneBench(ctx) { line -> progress = "Benchmarking at 1280x720…\n$line" }.run() }
        saved = withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(ctx.filesDir, "tune").apply { mkdirs() }
                val f = File(dir, "tune_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".json")
                f.writeText(r.json()); "Saved: " + f.absolutePath
            }.getOrDefault("(could not save JSON)")
        }
        result = r
    }
    val r = result
    AlertDialog(
        onDismissRequest = { if (r != null) onDismiss() },
        title = { Text(if (r == null) "Tune for this GPU" else "GPU tune results") },
        text = {
            SelectionContainer {
                Column(Modifier.verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) {
                    Text(if (r == null) progress else r.table() + "\n" + saved, fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 12.sp)
                }
            }
        },
        confirmButton = {
            if (r != null) Row {
                if (r.bestFetchMode >= 0 && r.bestFetchMode != bob.lumia.play.Settings.fetchMode.value) {
                    TextButton(onClick = { PlayerHolder.setFetchMode(r.bestFetchMode); Toast.makeText(ctx, "Fetch style set", Toast.LENGTH_SHORT).show() }) {
                        Text("Use " + LumiaModes.fetchLabel(r.bestFetchMode))
                    }
                }
                TextButton(onClick = { copy(ctx, r.table() + "\n" + r.json()) }) { Text("Copy") }
                TextButton(onClick = { share(ctx, r.table() + "\n" + r.json()) }) { Text("Share") }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
}

private fun copy(ctx: Context, s: String) {
    (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Lumia tune", s))
    Toast.makeText(ctx, "Copied table + JSON", Toast.LENGTH_SHORT).show()
}

private fun share(ctx: Context, s: String) {
    val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, "Lumia Player GPU tune").putExtra(Intent.EXTRA_TEXT, s)
    ctx.startActivity(Intent.createChooser(i, "Share tune results").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
