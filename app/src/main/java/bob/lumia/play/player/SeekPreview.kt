package bob.lumia.play.player

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/** Seek-bar thumbnails for local files: nearest sync frame, 160 px wide, cached per 2-second bucket. */
class SeekPreview(private val ctx: Context, private val uri: Uri) {
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "lumia-seekpreview") }
    private val io = exec.asCoroutineDispatcher()
    private var mmr: MediaMetadataRetriever? = null
    /** LRU bounded by bytes (2 MB, about 140 thumbnails of 160x90). */
    private val cache = object : LruCache<Long, Bitmap>(2 * 1024 * 1024) { override fun sizeOf(key: Long, value: Bitmap) = value.byteCount }
    @Volatile private var closed = false
    /** Buckets that produced no frame (or a retriever that would not open): never retried for this item. */
    private val noFrame = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Long, Boolean>())
    @Volatile private var openFailed = false
    val supported = uri.scheme == "file" || uri.scheme == "content"

    suspend fun frameAt(ms: Long): Bitmap? {
        if (!supported || closed || openFailed) return null
        val bucket = ms.coerceAtLeast(0) / 2000
        cache.get(bucket)?.let { return it }
        if (bucket in noFrame) return null
        // closeAsync() may shut the executor down between the check above and dispatch: a rejected
        // task must read as "no thumbnail", not crash the seek bar.
        return runCatching {
            withContext(io) {
            runCatching {
                if (closed) return@runCatching null
                val r = mmr ?: MediaMetadataRetriever().also { m ->
                    try { m.setDataSource(ctx, uri) } catch (t: Throwable) { m.release(); openFailed = true; throw t }
                    mmr = m
                }
                val us = bucket * 2_000_000L
                val b = if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 90)
                    else r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { full ->
                        Bitmap.createScaledBitmap(full, 160, maxOf(1, 160 * full.height / maxOf(1, full.width)), true).also { if (it !== full) full.recycle() }
                    }
                if (b != null) cache.put(bucket, b) else rememberNoFrame(bucket)
                b
            }.getOrElse { if (it is CancellationException) throw it; rememberNoFrame(bucket); null }
            }
        }.getOrElse { if (it is CancellationException) throw it; null }
    }

    private fun rememberNoFrame(bucket: Long) {
        if (noFrame.size > 512) noFrame.clear()
        noFrame += bucket
    }

    /** Releases the retriever on its own thread, then stops the thread. Safe to call from onDispose. */
    fun closeAsync() {
        closed = true
        runCatching { exec.execute { runCatching { mmr?.release() }; mmr = null; cache.evictAll(); noFrame.clear() } }
        exec.shutdown()
    }
}
