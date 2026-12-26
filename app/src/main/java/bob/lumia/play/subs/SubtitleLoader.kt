package bob.lumia.play.subs

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import java.io.File
import java.security.MessageDigest

/** Loads external subtitles: converts to UTF-8 in the cache, maps the extension to a Media3 MIME type. */
object SubtitleLoader {
    val EXTS = setOf("srt", "ass", "ssa", "vtt", "ttml", "dfxp")

    data class Loaded(val config: MediaItem.SubtitleConfiguration, val label: String, val charset: String)

    fun mimeFor(ext: String): String? = when (ext.lowercase()) {
        "srt" -> MimeTypes.APPLICATION_SUBRIP
        "ass", "ssa" -> MimeTypes.TEXT_SSA
        "vtt" -> MimeTypes.TEXT_VTT
        "ttml", "dfxp" -> MimeTypes.APPLICATION_TTML
        else -> null
    }

    fun displayName(ctx: Context, uri: Uri): String {
        if (uri.scheme == "content") runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0) ?: "subtitle"
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "subtitle"
    }

    /** Reads [uri], decodes with [forcedCharset] or detection, writes a UTF-8 copy and returns a SubtitleConfiguration. */
    fun load(ctx: Context, uri: Uri, name: String, forcedCharset: String, select: Boolean): Loaded? {
        // untrusted input: cap the size (real subtitle files are < 2 MB; 16 MB covers long ASS karaoke files)
        val stream = (if (uri.scheme == "file") File(uri.path ?: return null).inputStream() else ctx.contentResolver.openInputStream(uri)) ?: return null
        val bytes = stream.use { readCapped(it, MAX_BYTES) } ?: return null
        return loadBytes(ctx, bytes, name, forcedCharset, select, uri.toString())
    }

    /**
     * Same as [load] for bytes already fetched (embed-captured subtitles, shielded download):
     * charset-decodes, writes the UTF-8 cache copy, returns the configuration. [sourceKey]
     * (the subtitle URL) feeds the content hash; [language] overrides the filename guess.
     */
    fun loadBytes(ctx: Context, bytes: ByteArray, name: String, forcedCharset: String,
                  select: Boolean, sourceKey: String, language: String? = null): Loaded? {
        val ext = name.substringAfterLast('.', "").lowercase()
        val mime = mimeFor(ext) ?: return null
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return null
        val (text, cs) = SubCharset.decode(bytes, forcedCharset)
        val dir = File(ctx.cacheDir, "subs").apply { mkdirs() }
        // Strong content hash in the name: same source with changed content (or a hashCode
        // collision) must never serve a stale/wrong cached subtitle.
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(sourceKey.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(forcedCharset.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(bytes)
        val out = File(dir, "s_" + digest.digest().joinToString("") { "%02x".format(it) } + "." + ext)
        if (!writeAtomically(out, text.toByteArray(Charsets.UTF_8))) return null
        registerInUse(out)
        pruneCache(dir)
        val base = name.substringBeforeLast('.')
        val lang = language?.takeIf { it.isNotBlank() } ?: guessLang(base)
        val label = base.takeLast(40) + " (" + ext.uppercase() + (if (cs != "UTF-8") ", $cs" else "") + ")"
        val cfg = MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(out))
            .setMimeType(mime)
            .setLabel(label)
            .setLanguage(lang)
            .setId("ext:" + out.name)
            .setSelectionFlags(if (select) C.SELECTION_FLAG_DEFAULT else 0)
            .build()
        return Loaded(cfg, label, cs)
    }

    const val MAX_BYTES = 16 * 1024 * 1024

    /** Reads at most [max] bytes; null when the stream is bigger. */
    fun readCapped(input: java.io.InputStream, max: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return out.toByteArray()
            if (out.size() + n > max) return null
            out.write(buf, 0, n)
        }
    }

    /** Write via a temp file in the same directory + rename, so a reader never sees a partial subtitle. */
    private fun writeAtomically(out: File, bytes: ByteArray): Boolean = runCatching {
        val tmp = File.createTempFile("s_", ".tmp", out.parentFile)
        try {
            tmp.outputStream().use { it.write(bytes); it.flush() }
            if (tmp.renameTo(out)) true
            else {
                // Rename over an existing file can fail on some filesystems; the temp copy is complete,
                // so replacing then renaming still never exposes a partial file under the final name
                // to a *new* opener (an already-open reader keeps its inode either way).
                if (out.exists() && !out.delete()) false else tmp.renameTo(out)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }.getOrDefault(false)

    // Files handed to the player this process (newest last, bounded): prune must never delete a
    // subtitle that may still be open/selected, however old or however many newer files exist.
    private val inUse = LinkedHashSet<String>()

    private fun registerInUse(f: File) {
        synchronized(inUse) {
            inUse.remove(f.absolutePath)
            inUse.add(f.absolutePath)
            while (inUse.size > 40) inUse.remove(inUse.first())
        }
    }

    /**
     * Keeps the UTF-8 subtitle cache small: newest 40 files, nothing older than 14 days — but never a
     * file in use this process and never one touched in the last hour (a just-loaded subtitle whose
     * registration raced, or one another player instance may have open).
     */
    private fun pruneCache(dir: File) = runCatching {
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: return@runCatching
        val now = System.currentTimeMillis()
        val old = now - 14L * 24 * 3600 * 1000
        val recent = now - 3600_000L
        val keep = synchronized(inUse) { HashSet(inUse) }
        files.forEachIndexed { i, f ->
            if ((i >= 40 || f.lastModified() < old) && f.absolutePath !in keep && f.lastModified() < recent) f.delete()
        }
    }

    private fun guessLang(base: String): String? {
        val tag = base.substringAfterLast('.', "").lowercase()
        return if (tag.length in 2..3 && tag.all { it.isLetter() }) tag else null
    }

    /** Filesystem path of the video when we can find one (file://, or MediaStore's DATA column). */
    fun pathOf(ctx: Context, uri: Uri): String? {
        if (uri.scheme == "file") return uri.path
        if (uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY) runCatching {
            @Suppress("DEPRECATION")
            ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0)
            }
        }
        return null
    }

    fun canReadSiblings(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else true

    /** Same-name subtitles next to the video (movie.srt, movie.en.ass, ...). Needs "All files access" on Android 11+. */
    fun findSiblings(ctx: Context, video: Uri): List<File> {
        val path = pathOf(ctx, video) ?: return emptyList()
        val f = File(path)
        val dir = f.parentFile ?: return emptyList()
        val base = f.nameWithoutExtension
        return runCatching {
            // Boundary match only: movie.srt / movie.en.ass / movie-en.srt belong to movie.mkv;
            // movie2.srt and moviefilm.srt (mere prefix) do not.
            dir.listFiles { x ->
                if (!x.isFile || x.extension.lowercase() !in EXTS) false
                else {
                    val stem = x.nameWithoutExtension
                    stem == base || stem.startsWith("$base.") || stem.startsWith("$base-")
                }
            }?.sortedBy { it.name } ?: emptyList()
        }.getOrDefault(emptyList())
    }
}
