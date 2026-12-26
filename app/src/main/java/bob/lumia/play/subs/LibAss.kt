package bob.lumia.play.subs

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import bob.lumia.play.Settings
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/** JNI entry points of liblumiaass.so (libass + FreeType + HarfBuzz, FriBidi in libfribidi.so). See native/libass. */
object LibAss {
    val loaded: Boolean by lazy {
        runCatching { System.loadLibrary("fribidi"); System.loadLibrary("lumiaass"); true }
            .onFailure { Log.w("Lumia", "libass not available, using Media3's basic ASS renderer", it) }.getOrDefault(false)
    }
    @JvmStatic external fun nCreate(): Long
    @JvmStatic external fun nRelease(h: Long)
    @JvmStatic external fun nAddFont(h: Long, name: String?, data: ByteArray)
    @JvmStatic external fun nNewTrack(h: Long, header: ByteArray?): Boolean
    @JvmStatic external fun nChunk(h: Long, data: ByteArray, off: Int, len: Int, startMs: Long, durMs: Long)
    @JvmStatic external fun nLoadScript(h: Long, data: ByteArray): Boolean
    @JvmStatic external fun nClear(h: Long)
    @JvmStatic external fun nSetSize(h: Long, w: Int, hh: Int, storageW: Int, storageH: Int, fontScale: Float)
    @JvmStatic external fun nRender(h: Long, timeMs: Long): Int
    @JvmStatic external fun nBlit(h: Long, bmp: Bitmap): Boolean
    @JvmStatic external fun nInvalidate(h: Long)
    @JvmStatic external fun nFontCount(): Int
    @JvmStatic external fun nPrewarm()
    @JvmStatic external fun nVersion(): String
    /** 1.0-alpha5: default (fallback) family; the font a style names always wins. */
    @JvmStatic external fun nSetDefaultFamily(h: Long, family: String?)
}

/**
 * The app's one libass instance. Fed by [AssRenderer] (playback thread) and by MKV font attachments (IO thread);
 * drawn by [AssOverlayView] (UI thread) through a render thread. Lives for the process.
 *
 * Fonts added to libass can never be removed from a library, so they are accounted here by content hash and
 * capped: when a new batch would exceed the cap (or a clear finds the library over the high watermark) the
 * native engine is released and recreated, replaying the current track (header/script + fed chunks) so a cap
 * hit mid-track does not lose subtitles. Font decisions are made when the queued task executes on the libass
 * thread, in queue order, so dedupe never runs against fonts a queued recreate is about to drop. Every track
 * operation is tagged with the generation that queued it, so a stale clear/failure cannot kill a newer track,
 * and queued operations resolve the native handle at execution time (never a captured, possibly released,
 * handle). Only the handle swap and the UI-thread blit hold [lock]; native work itself runs outside it, so
 * the blit never waits for a render and can never touch a freed handle.
 */
object AssEngine {
    /** libass is the default ASS renderer; "basic" = Media3's own SSA decoder (fallback toggle in Settings). */
    fun enabled(): Boolean = Settings.assRenderer.value == 0 && LibAss.loaded

    // Attached-font budget. One MKV may carry 64 fonts / 96 MB (MkvAttachments); the cap matches that, so a
    // single file always fits and accumulation across files is what triggers a recreate.
    private const val MAX_FONT_COUNT = 64
    private const val MAX_FONT_BYTES = 96L shl 20
    private const val MAX_TOTAL_FONT_BYTES = 128L shl 20   // attached + the user's default font file
    // On clear, only pay a recreate (and lose fonts a same-file re-enable would reuse) past this watermark.
    private const val CLEAR_RECREATE_BYTES = 64L shl 20
    private const val CLEAR_RECREATE_COUNT = 48
    private const val MAX_PENDING_CHUNKS = 1024
    private const val MAX_PENDING_CHUNK_BYTES = 8L shl 20
    private const val MAX_HISTORY_CHUNKS = 8192
    private const val MAX_HISTORY_BYTES = 16L shl 20
    private const val MAX_RETAINED_SCRIPT = 16 shl 20

    /** Guards state/registry and the handle swap vs the blit. Never held across native render/add work. */
    private val lock = Any()
    @Volatile private var h = 0L
    /** A libass track is selected and loaded: the overlay draws it. */
    @Volatile var active = false; private set
    /** Bumped whenever the track changes, so the overlay re-renders even when the clock did not move. */
    val generation = AtomicInteger()
    /** Bumped on every track begin/load/clear; queued ops from an older generation are stale and dropped. */
    private val trackGen = AtomicInteger()
    /** Bumped whenever the native engine is (re)created; the overlay re-sets size and only blits its own epoch. */
    private val engineEpoch = AtomicInteger()
    fun epoch(): Int = engineEpoch.get()

    // Font registry (guarded by lock, mutated on the libass thread at task execution).
    private val fontHashes = HashSet<String>()
    private var fontBytes = 0L
    private var defaultFontKey = ""
    private var defaultFontHash: String? = null
    private var defaultFontBytes = 0L
    private var defaultInEngine = false
    private var defaultGen = 0
    /** Fonts could not be dropped yet (e.g. default font swapped mid-track): recreate at the next clear. */
    private var pendingRecreate = false
    /** The current script carried a [Fonts] section: its fonts live in the library until a recreate. */
    private var scriptFonts = false

    // Replay state for a recreate mid-track (guarded by lock).
    private var embeddedTrack = false
    private var lastHeader: ByteArray? = null
    private var lastScript: ByteArray? = null
    private class ChunkRec(val data: ByteArray, val off: Int, val len: Int, val startMs: Long, val durMs: Long)
    private val history = ArrayDeque<ChunkRec>()
    private var historyBytes = 0L

    // Pending chunk tasks (guarded by lock), oldest first, for backpressure and stale-drop.
    private val pendingChunks = ArrayDeque<Pair<Runnable, Int>>()
    private var pendingChunkBytes = 0L

    private val thread by lazy { HandlerThread("lumia-libass").apply { start() } }
    val handler: Handler by lazy { Handler(thread.looper) }

    fun handle(): Long {
        synchronized(lock) {
            if (h == 0L && LibAss.loaded) {
                h = LibAss.nCreate()
                if (h != 0L) {
                    engineEpoch.incrementAndGet()
                    handler.post { LibAss.nPrewarm() }     // system font scan off the playback and UI threads
                    applyDefaultFont()
                }
            }
            return h
        }
    }

    private fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    /**
     * Release + recreate the native engine. Libass thread only, [lock] NOT held: it is taken only for the
     * swap itself (excluding the UI blit), then the current track is replayed outside it. The caller has
     * already put the font registry into its post-recreate state; the default font is re-applied.
     */
    private fun recreate(replay: Boolean) {
        val script: ByteArray?; val header: ByteArray?; val chunks: List<ChunkRec>; val embedded: Boolean
        val newH: Long
        synchronized(lock) {
            val old = h; h = 0L
            if (old != 0L) LibAss.nRelease(old)
            defaultFontKey = ""; defaultInEngine = false
            // defaultFontHash/defaultFontBytes stay as a reservation: applyDefaultFont re-adds the same file.
            pendingRecreate = false; scriptFonts = false
            newH = if (LibAss.loaded) LibAss.nCreate() else 0L
            h = newH
            engineEpoch.incrementAndGet()
            generation.incrementAndGet()
            if (newH == 0L) active = false
            script = lastScript; header = lastHeader; embedded = embeddedTrack
            chunks = if (replay && active) ArrayList(history) else emptyList()
        }
        if (newH == 0L) return
        applyDefaultFont()
        if (!replay) return
        synchronized(lock) { if (!active) return }
        if (script != null) {
            if (!LibAss.nLoadScript(newH, script)) synchronized(lock) { if (h == newH) active = false }
            else if (hasFontsSection(script)) synchronized(lock) { scriptFonts = true }
        } else if (embedded) {
            if (!LibAss.nNewTrack(newH, header)) synchronized(lock) { if (h == newH) active = false }
            else for (c in chunks) LibAss.nChunk(newH, c.data, c.off, c.len, c.startMs, c.durMs)
        }
        generation.incrementAndGet()
    }

    private fun hasFontsSection(data: ByteArray): Boolean {
        val needle = "[fonts]".toByteArray(Charsets.US_ASCII)
        outer@ for (i in 0..data.size - needle.size) {
            if (data[i] != '['.code.toByte()) continue
            for (j in needle.indices) {
                var c = data[i + j].toInt(); if (c in 'A'.code..'Z'.code) c += 32
                if (c != needle[j].toInt()) continue@outer
            }
            return true
        }
        return false
    }

    private fun dropPendingChunksLocked() {
        for ((r, _) in pendingChunks) handler.removeCallbacks(r)
        pendingChunks.clear(); pendingChunkBytes = 0L
    }

    // Every libass call except the UI thread's blit runs on the libass thread, in order, so the playback thread
    // that feeds events never waits for a render (or for the first font scan).
    fun beginEmbedded(header: ByteArray?) {
        if (handle() == 0L) return
        val gen: Int
        synchronized(lock) {
            gen = trackGen.incrementAndGet()
            active = true
            embeddedTrack = true; lastHeader = header?.copyOf(); lastScript = null
            history.clear(); historyBytes = 0L
            dropPendingChunksLocked()
        }
        handler.post {
            val hh = synchronized(lock) { if (gen != trackGen.get()) return@post; h }
            if (hh == 0L || !LibAss.nNewTrack(hh, header)) {
                synchronized(lock) { if (gen == trackGen.get()) active = false }
            }
            generation.incrementAndGet()
        }
    }

    fun chunk(data: ByteArray, off: Int, len: Int, startMs: Long, durMs: Long) {
        if (len <= 0 || off < 0 || off > data.size - len) return
        synchronized(lock) {
            if (h == 0L || !active) return
            val gen = trackGen.get()
            // Remember for replay after a recreate; oldest (already shown) events go first past the cap.
            history.addLast(ChunkRec(data, off, len, startMs, durMs)); historyBytes += len
            while (history.size > MAX_HISTORY_CHUNKS || historyBytes > MAX_HISTORY_BYTES) {
                historyBytes -= history.removeFirst().len
            }
            lateinit var task: Runnable
            task = Runnable {
                val hh = synchronized(lock) {
                    val it = pendingChunks.iterator()
                    while (it.hasNext()) { val e = it.next(); if (e.first === task) { it.remove(); pendingChunkBytes -= e.second; break } }
                    if (gen != trackGen.get() || !active) return@Runnable
                    h
                }
                if (hh == 0L) return@Runnable
                LibAss.nChunk(hh, data, off, len, startMs, durMs)
                generation.incrementAndGet()
            }
            // Backpressure: a renderer reading far ahead must not queue unbounded dialogue. Drop the
            // oldest pending chunks (earliest times, likeliest already past) to stay under the cap.
            while (pendingChunks.isNotEmpty() &&
                (pendingChunks.size >= MAX_PENDING_CHUNKS || pendingChunkBytes + len > MAX_PENDING_CHUNK_BYTES)) {
                val stale = pendingChunks.removeFirst()
                handler.removeCallbacks(stale.first)
                pendingChunkBytes -= stale.second
            }
            pendingChunks.addLast(task to len); pendingChunkBytes += len
            handler.post(task)
        }
    }

    fun loadScript(data: ByteArray) {
        if (handle() == 0L) return
        val gen: Int
        synchronized(lock) {
            gen = trackGen.incrementAndGet()
            active = true
            embeddedTrack = false; lastHeader = null
            lastScript = if (data.size <= MAX_RETAINED_SCRIPT) data else null
            history.clear(); historyBytes = 0L
            dropPendingChunksLocked()
        }
        handler.post {
            val hh = synchronized(lock) { if (gen != trackGen.get()) return@post; h }
            if (hh == 0L || !LibAss.nLoadScript(hh, data)) {
                synchronized(lock) { if (gen == trackGen.get()) active = false }
            } else if (hasFontsSection(data)) synchronized(lock) { if (gen == trackGen.get()) scriptFonts = true }
            generation.incrementAndGet()
        }
    }

    fun clear() {
        val gen: Int
        val recreatePlanned: Boolean
        synchronized(lock) {
            gen = trackGen.incrementAndGet()
            active = false
            embeddedTrack = false; lastHeader = null; lastScript = null
            history.clear(); historyBytes = 0L
            dropPendingChunksLocked()
            // Decide now (a newer track's scriptFonts must not trigger this clear's recreate), reset the
            // registry at execution (font tasks queued either side of this one then account correctly).
            recreatePlanned = h != 0L && (pendingRecreate || scriptFonts ||
                fontBytes > CLEAR_RECREATE_BYTES || fontHashes.size > CLEAR_RECREATE_COUNT ||
                fontBytes + defaultFontBytes > MAX_TOTAL_FONT_BYTES)
        }
        handler.post {
            if (recreatePlanned) {
                synchronized(lock) { fontHashes.clear(); fontBytes = 0L }
                // If a newer track already began, replay it into the fresh engine; else just shed fonts.
                recreate(replay = synchronized(lock) { active })
            } else {
                val hh = synchronized(lock) { if (gen != trackGen.get()) return@post; h }
                // Stale clear for a replaced track does nothing: the new track owns the engine.
                if (hh != 0L) { LibAss.nClear(hh); generation.incrementAndGet() }
            }
        }
    }

    /**
     * Fonts attached to an MKV (or anything else libass should know). Deduped by content hash, capped in
     * count and bytes; a batch that would exceed the cap recreates the engine first (replaying the track).
     */
    fun addFonts(list: List<Pair<String, ByteArray>>) {
        if (handle() == 0L) return
        val hashed = list.filter { it.second.isNotEmpty() && it.second.size <= MAX_FONT_BYTES }
            .map { Triple(it.first, it.second, sha256(it.second)) }
        if (hashed.isEmpty()) return
        handler.post {
            var fresh: List<Triple<String, ByteArray, String>> = emptyList()
            var recreate = false
            synchronized(lock) {
                val seen = HashSet<String>()
                var candidates = hashed.filter { seen.add(it.third) && it.third !in fontHashes }
                val candBytes = candidates.sumOf { it.second.size.toLong() }
                if (fontHashes.size + candidates.size > MAX_FONT_COUNT ||
                    fontBytes + candBytes > MAX_FONT_BYTES ||
                    fontBytes + defaultFontBytes + candBytes > MAX_TOTAL_FONT_BYTES) {
                    recreate = true
                    // After the recreate only this batch (trimmed to the cap) plus the default font remain.
                    val kept = ArrayList<Triple<String, ByteArray, String>>()
                    var keptBytes = 0L
                    for (c in candidates) {
                        if (kept.size >= MAX_FONT_COUNT || keptBytes + c.second.size > MAX_FONT_BYTES) continue
                        kept += c; keptBytes += c.second.size
                    }
                    candidates = kept
                    fontHashes.clear(); fontBytes = 0L
                }
                fresh = candidates
                for (c in fresh) { fontHashes += c.third; fontBytes += c.second.size }
            }
            if (fresh.isEmpty() && !recreate) return@post
            if (recreate) recreate(replay = true)
            val hh = h; if (hh == 0L) return@post
            for ((name, data, _) in fresh) LibAss.nAddFont(hh, name, data)
            generation.incrementAndGet()
            Log.i("Lumia", "libass: ${fresh.size} attached fonts" + if (recreate) " (engine recreated, font cap)" else "")
        }
    }

    /** Overlay size/storage/scale, applied on the libass thread against the then-current engine. */
    fun setSize(w: Int, hh: Int, storageW: Int, storageH: Int, fontScale: Float) {
        handler.post {
            val cur = h; if (cur == 0L) return@post
            LibAss.nSetSize(cur, w, hh, storageW, storageH, fontScale)
            LibAss.nInvalidate(cur)
        }
    }

    /** Renders [timeMs] on the libass thread; [cb] gets (nRender result, engine epoch) on that thread. */
    fun requestRender(timeMs: Long, cb: (Int, Int) -> Unit) {
        handler.post {
            val cur = h
            val r = if (cur == 0L || !active) -1 else LibAss.nRender(cur, timeMs)
            cb(r, engineEpoch.get())
        }
    }

    /**
     * UI thread: copy the changed rows of epoch [ep] into [bmp]. False if the engine was recreated since
     * that render (the rows belong to a released handle) or the native blit is busy/size-mismatched.
     */
    fun blit(bmp: Bitmap, ep: Int): Boolean = synchronized(lock) {
        val cur = h
        cur != 0L && ep == engineEpoch.get() && !bmp.isRecycled && LibAss.nBlit(cur, bmp)
    }

    /**
     * 1.0-alpha5: the default subtitle font setting as libass's default family. A picked font file is added to
     * libass (once per content) and named by its family. Only used when the family an ASS style names is not found.
     */
    fun applyDefaultFont() {
        if (h == 0L) return
        val mode = Settings.subFont.value
        val path = Settings.subFontFile.value
        val family = SubFont.libassFamily(mode, Settings.subFontFamily.value)
        val gen = synchronized(lock) { ++defaultGen }
        handler.post {
            runCatching {
                synchronized(lock) { if (gen != defaultGen || h == 0L) return@post }
                if (mode != SubFont.FILE) {
                    val hh = h; if (hh != 0L) LibAss.nSetDefaultFamily(hh, family)
                    generation.incrementAndGet(); return@post
                }
                val f = java.io.File(path)
                if (!f.isFile || f.length() !in 1..SubFont.MAX_BYTES) {
                    val hh = h; if (hh != 0L) LibAss.nSetDefaultFamily(hh, "sans-serif")
                    generation.incrementAndGet(); return@post
                }
                val needRead = synchronized(lock) { defaultFontKey != path || !defaultInEngine }
                if (needRead) {
                    val bytes = f.readBytes()
                    val hash = sha256(bytes)
                    var action = 0   // 0 = already present, 1 = add, 2 = recreate then re-apply
                    synchronized(lock) {
                        if (gen != defaultGen) return@post
                        when {
                            hash in fontHashes -> {
                                // Already present as an attached font; keep the byte reservation so a
                                // later recreate re-adding it still counts against the total cap.
                                defaultFontHash = hash; defaultFontBytes = bytes.size.toLong(); defaultInEngine = true
                            }
                            defaultInEngine && hash == defaultFontHash -> Unit
                            defaultInEngine && defaultFontHash != null && !active -> action = 2
                            else -> {
                                if (defaultInEngine && defaultFontHash != null && defaultFontHash != hash) {
                                    // Mid-track swap: the old file stays in the library until the next clear.
                                    pendingRecreate = true
                                    defaultFontBytes += bytes.size
                                } else {
                                    // Not in the engine (fresh or just recreated): replace the reservation.
                                    defaultFontBytes = bytes.size.toLong()
                                }
                                defaultFontHash = hash; defaultInEngine = true; action = 1
                            }
                        }
                        if (action != 2) defaultFontKey = path
                    }
                    if (action == 2) {
                        // Drop the previous default font (and everything else) and re-apply from settings.
                        synchronized(lock) { fontHashes.clear(); fontBytes = 0L }
                        recreate(replay = false)
                        return@post
                    }
                    if (action == 1) {
                        val hh = h; if (hh == 0L) return@post
                        LibAss.nAddFont(hh, "lumia-default-" + f.name, bytes)
                    }
                }
                val hh = h; if (hh != 0L) LibAss.nSetDefaultFamily(hh, family)
                generation.incrementAndGet()
            }.onFailure { Log.w("Lumia", "libass default font", it) }
        }
    }

    fun status(): String = if (!LibAss.loaded) "libass not loaded" else runCatching { LibAss.nVersion() + ", " + LibAss.nFontCount() + " system faces" }.getOrDefault("libass")
}
