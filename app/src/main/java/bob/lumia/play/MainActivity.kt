package bob.lumia.play

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import bob.lumia.play.library.LibraryScreen
import bob.lumia.play.player.PlayerActivity
import bob.lumia.play.settings.LicencesScreen
import bob.lumia.play.settings.SettingsScreen
import bob.lumia.play.ui.LumiaTheme
import bob.lumia.play.ui.EmbedHomeScreen
import bob.lumia.play.ui.StreamHomeScreen

/** Bottom-nav destinations, like nocturne's bar: Library / Stream / Embed / Studio. */
private enum class HomeTab(val label: String, val icon: ImageVector) {
    Library("Library", Icons.Default.VideoLibrary),
    Stream("Stream", Icons.Default.Wifi),
    Embed("Embed", Icons.Default.Language),
    Studio("Studio", Icons.Default.Tune),
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            LumiaTheme {
                Surface(Modifier.fillMaxSize()) {
                    var tab by rememberSaveable { mutableStateOf(HomeTab.Library.name) }
                    var licences by rememberSaveable { mutableStateOf(false) }
                    val current = HomeTab.entries.firstOrNull { it.name == tab } ?: HomeTab.Library
                    BackHandler(enabled = licences || current != HomeTab.Library) {
                        if (licences) licences = false else tab = HomeTab.Library.name
                    }
                    val open: (Uri, String?) -> Unit = { uri, title ->
                        startActivity(Intent(this, PlayerActivity::class.java).setData(uri)
                            .putExtra(PlayerActivity.EXTRA_TITLE, title)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    }
                    // Horizontal insets only: inner TopAppBars / home screens pad the status bar
                    // themselves and NavigationBar pads the system nav bar. Padding them here too
                    // (Scaffold default) double-counted both -> empty black bars top and bottom.
                    Scaffold(
                        contentWindowInsets = WindowInsets.systemBars.only(WindowInsetsSides.Horizontal),
                        bottomBar = {
                            NavigationBar {
                                HomeTab.entries.forEach { t ->
                                    NavigationBarItem(
                                        selected = current == t && !licences,
                                        onClick = { licences = false; tab = t.name },
                                        icon = { Icon(t.icon, t.label) },
                                        label = { Text(t.label) },
                                    )
                                }
                            }
                        },
                    ) { pad ->
                        Surface(Modifier.padding(pad).fillMaxSize()) {
                            when {
                                licences -> LicencesScreen(onBack = { licences = false })
                                current == HomeTab.Stream -> StreamHomeScreen(onOpen = open)
                                current == HomeTab.Embed -> EmbedHomeScreen()
                                current == HomeTab.Studio -> SettingsScreen(
                                    onBack = { tab = HomeTab.Library.name },
                                    onLicences = { licences = true },
                                    title = "Studio", showBack = false,
                                )
                                else -> LibraryScreen(onOpen = open)
                            }
                        }
                    }
                }
            }
        }
    }
}
