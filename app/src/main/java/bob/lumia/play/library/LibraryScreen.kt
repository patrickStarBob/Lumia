package bob.lumia.play.library

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import bob.lumia.play.Stores
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val SORTS = listOf("Newest", "Name", "Size", "Duration")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(onOpen: (Uri, String?) -> Unit) {
    val ctx = LocalContext.current
    val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE
    var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED) }
    val askPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    var videos by remember { mutableStateOf<List<Video>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(granted, reload) {
        if (granted) { loading = true; videos = withContext(Dispatchers.IO) { MediaRepo.query(ctx) }; loading = false }
    }
    LaunchedEffect(Unit) { if (!granted) askPerm.launch(perm) }

    var tab by rememberSaveable { mutableIntStateOf(0) }
    var folder by rememberSaveable { mutableStateOf<String?>(null) }
    var searching by remember { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableIntStateOf(0) }
    var sortMenu by remember { mutableStateOf(false) }
    var moreMenu by remember { mutableStateOf(false) }
    val recents by Stores.recents.collectAsState()
    val openDoc = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) {
            runCatching { ctx.contentResolver.takePersistableUriPermission(u, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            onOpen(u, null)
        }
    }

    BackHandler(enabled = folder != null || searching) { if (searching) { searching = false; query = "" } else folder = null }

    fun sorted(l: List<Video>): List<Video> {
        val f = if (query.isBlank()) l else l.filter { it.name.contains(query, true) || it.folder.contains(query, true) }
        return when (sort) {
            1 -> f.sortedBy { it.name.lowercase() }
            2 -> f.sortedByDescending { it.size }
            3 -> f.sortedByDescending { it.durationMs }
            else -> f.sortedByDescending { it.dateAdded }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets.systemBars.only(WindowInsetsSides.Horizontal),
        topBar = {
            TopAppBar(
                navigationIcon = { if (folder != null) IconButton(onClick = { folder = null }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                title = {
                    if (searching) OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text("Search videos") }, modifier = Modifier.fillMaxWidth())
                    else Text(folder?.substringAfterLast('/') ?: "Lumia Player", maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                actions = {
                    IconButton(onClick = { searching = !searching; if (!searching) query = "" }) { Icon(if (searching) Icons.Default.Close else Icons.Default.Search, "Search") }
                    Box {
                        IconButton(onClick = { sortMenu = true }) { Icon(Icons.AutoMirrored.Filled.Sort, "Sort") }
                        DropdownMenu(sortMenu, { sortMenu = false }) {
                            SORTS.forEachIndexed { i, s -> DropdownMenuItem(text = { Text(s) }, onClick = { sort = i; sortMenu = false },
                                leadingIcon = { if (i == sort) Icon(Icons.Default.Check, null) }) }
                        }
                    }
                    Box {
                        IconButton(onClick = { moreMenu = true }) { Icon(Icons.Default.MoreVert, "More") }
                        DropdownMenu(moreMenu, { moreMenu = false }) {
                            DropdownMenuItem(text = { Text("Open file…") }, leadingIcon = { Icon(Icons.Default.FileOpen, null) },
                                onClick = { moreMenu = false; openDoc.launch(arrayOf("video/*", "audio/*", "application/octet-stream")) })
                            DropdownMenuItem(text = { Text("Refresh") }, leadingIcon = { Icon(Icons.Default.Refresh, null) }, onClick = { moreMenu = false; reload++ })
                        }
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (folder == null) {
                TabRow(selectedTabIndex = tab) {
                    listOf("Folders", "Videos", "Recent").forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) }) }
                }
            }
            if (!granted && tab != 2) {
                Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.VideoLibrary, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(12.dp))
                    Text("Allow access to your videos to browse them here.", style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = { askPerm.launch(perm) }) { Text("Allow access") }
                    TextButton(onClick = { openDoc.launch(arrayOf("video/*")) }) { Text("Or open a single file") }
                }
                return@Column
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            when {
                folder != null -> VideoList(sorted(videos.filter { it.folderPath == folder }), recents, onOpen)
                tab == 0 && query.isBlank() -> FolderList(MediaRepo.folders(videos)) { folder = it }
                tab == 0 || tab == 1 -> VideoList(sorted(videos), recents, onOpen)
                else -> RecentList(recents.filter { query.isBlank() || it.title.contains(query, true) }, onOpen)
            }
        }
    }
}

@Composable
private fun FolderList(folders: List<Folder>, onClick: (String) -> Unit) {
    if (folders.isEmpty()) { Empty("No videos found"); return }
    LazyColumn(Modifier.fillMaxSize()) {
        items(folders, key = { it.path }) { f ->
            ListItem(
                modifier = Modifier.clickable { onClick(f.path) },
                leadingContent = { Icon(Icons.Default.Folder, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary) },
                headlineContent = { Text(f.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                supportingContent = { Text("${f.videos.size} video" + (if (f.videos.size == 1) "" else "s") + " · " + MediaRepo.formatSize(f.videos.sumOf { it.size }), maxLines = 1) },
            )
        }
    }
}

@Composable
private fun VideoList(list: List<Video>, recents: List<Stores.Entry>, onOpen: (Uri, String?) -> Unit) {
    if (list.isEmpty()) { Empty("Nothing here"); return }
    val progress = remember(recents) { recents.associate { it.uri to (if (it.durationMs > 0) it.positionMs.toFloat() / it.durationMs else 0f) } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 88.dp)) {
        items(list, key = { it.id }) { v ->
            Row(Modifier.fillMaxWidth().clickable { onOpen(v.uri, v.name) }.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Thumb(v, progress[v.uri.toString()] ?: 0f)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(v.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                    val res = if (v.height > 0) "${minOf(v.width, v.height)}p · " else ""
                    Text(res + MediaRepo.formatSize(v.size) + " · " + v.folder, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun Thumb(v: Video, progress: Float) {
    val ctx = LocalContext.current
    val bmp by produceState<Bitmap?>(null, v.id) { value = withContext(Dispatchers.IO) { MediaRepo.thumbnail(ctx, v) } }
    Box(Modifier.size(128.dp, 72.dp).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
        bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            ?: Icon(Icons.Default.Movie, null, Modifier.align(Alignment.Center), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(MediaRepo.formatDuration(v.durationMs), color = Color.White, fontSize = 11.sp,
            modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp).background(Color(0xAA000000), RoundedCornerShape(4.dp)).padding(horizontal = 4.dp))
        if (progress > 0.01f) LinearProgressIndicator(progress = { progress }, modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp))
    }
}

@Composable
private fun RecentList(list: List<Stores.Entry>, onOpen: (Uri, String?) -> Unit) {
    if (list.isEmpty()) { Empty("Videos you play show up here"); return }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 88.dp)) {
        items(list, key = { it.uri }) { e ->
            ListItem(
                modifier = Modifier.clickable { onOpen(Uri.parse(e.uri), e.title.ifEmpty { null }) },
                leadingContent = { Icon(if (e.uri.startsWith("http")) Icons.Default.Language else Icons.Default.History, null) },
                headlineContent = { Text(e.title.ifEmpty { e.uri }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                supportingContent = {
                    Column {
                        Text(MediaRepo.formatDuration(e.positionMs) + " / " + MediaRepo.formatDuration(e.durationMs), style = MaterialTheme.typography.bodySmall)
                        if (e.durationMs > 0) LinearProgressIndicator(progress = { e.positionMs.toFloat() / e.durationMs }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                    }
                },
                trailingContent = { IconButton(onClick = { Stores.remove(e.uri) }) { Icon(Icons.Default.Close, "Remove") } },
            )
        }
    }
}

@Composable
private fun Empty(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}
