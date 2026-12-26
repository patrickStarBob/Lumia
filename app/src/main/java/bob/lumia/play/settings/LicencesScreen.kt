package bob.lumia.play.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LicencesScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val text = remember { runCatching { ctx.assets.open("licences/NOTICES.txt").bufferedReader().use { it.readText() } }.getOrDefault("Notices missing") }
    Scaffold(contentWindowInsets = WindowInsets.systemBars.only(WindowInsetsSides.Horizontal), topBar = {
        TopAppBar(title = { Text("Licences") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } })
    }) { pad ->
        Text(text, Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(16.dp), style = MaterialTheme.typography.bodySmall)
    }
}
