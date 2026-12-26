package bob.lumia.play.library

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.content.ComponentCallbacks2
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size

data class Video(
    val id: Long, val uri: Uri, val name: String, val folder: String, val folderPath: String,
    val durationMs: Long, val size: Long, val dateAdded: Long, val width: Int, val height: Int,
)

data class Folder(val path: String, val name: String, val videos: List<Video>)

/** Local videos from MediaStore. */
object MediaRepo {
    fun query(ctx: Context): List<Video> {
        val col = if (Build.VERSION.SDK_INT >= 29) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL) else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        @Suppress("DEPRECATION")
        val proj = mutableListOf(
            MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE, MediaStore.Video.Media.DATE_ADDED, MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT, MediaStore.Video.Media.BUCKET_DISPLAY_NAME, MediaStore.Video.Media.DATA,
        )
        if (Build.VERSION.SDK_INT >= 29) proj += MediaStore.Video.Media.RELATIVE_PATH
        val out = ArrayList<Video>()
        runCatching {
            ctx.contentResolver.query(col, proj.toTypedArray(), null, null, MediaStore.Video.Media.DATE_ADDED + " DESC")?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val iName = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val iDur = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val iSize = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val iDate = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
                val iW = c.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH)
                val iH = c.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT)
                val iB = c.getColumnIndexOrThrow(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                @Suppress("DEPRECATION") val iData = c.getColumnIndex(MediaStore.Video.Media.DATA)
                val iRel = if (Build.VERSION.SDK_INT >= 29) c.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH) else -1
                while (c.moveToNext()) {
                    val id = c.getLong(iId)
                    val data = if (iData >= 0) c.getString(iData) else null
                    val rel = if (iRel >= 0) c.getString(iRel) else null
                    val folderPath = data?.substringBeforeLast('/') ?: rel ?: (c.getString(iB) ?: "")
                    out += Video(
                        id, ContentUris.withAppendedId(col, id), c.getString(iName) ?: "video", c.getString(iB) ?: folderPath.substringAfterLast('/'),
                        folderPath, c.getLong(iDur), c.getLong(iSize), c.getLong(iDate), c.getInt(iW), c.getInt(iH),
                    )
                }
            }
        }
        return out
    }

    fun folders(videos: List<Video>): List<Folder> =
        videos.groupBy { it.folderPath }.map { (p, v) -> Folder(p, v.first().folder.ifEmpty { p.substringAfterLast('/') }, v) }
            .sortedBy { it.name.lowercase() }

    // Thumbnail cache sized as a fraction of the heap (1/8, clamped), not a fixed 24 MB on small-heap phones.
    private val thumbs = object : LruCache<Long, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8).coerceIn(8L shl 20, 32L shl 20).toInt()
    ) {
        override fun sizeOf(key: Long, value: Bitmap) = value.byteCount
    }

    /** Memory pressure from LumiaApp (ComponentCallbacks2): shrink or drop the thumbnail cache. */
    fun trimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> thumbs.evictAll()
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> thumbs.trimToSize(thumbs.maxSize() / 2)
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> thumbs.trimToSize(thumbs.maxSize() * 3 / 4)
        }
    }

    fun evictThumbnails() = thumbs.evictAll()

    fun thumbnail(ctx: Context, v: Video): Bitmap? {
        thumbs.get(v.id)?.let { return it }
        val b = runCatching {
            if (Build.VERSION.SDK_INT >= 29) ctx.contentResolver.loadThumbnail(v.uri, Size(320, 180), null)
            else @Suppress("DEPRECATION") MediaStore.Video.Thumbnails.getThumbnail(ctx.contentResolver, v.id, MediaStore.Video.Thumbnails.MINI_KIND, null)
        }.getOrNull()
        if (b != null) thumbs.put(v.id, b)
        return b
    }

    fun formatDuration(ms: Long): String {
        if (ms <= 0) return "--:--"
        val s = ms / 1000; val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, sec) else String.format("%d:%02d", m, sec)
    }

    fun formatSize(b: Long): String = when {
        b >= 1L shl 30 -> String.format("%.2f GB", b / (1L shl 30).toDouble())
        b >= 1L shl 20 -> String.format("%.0f MB", b / (1L shl 20).toDouble())
        else -> String.format("%d KB", b / 1024)
    }
}
