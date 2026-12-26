package bob.lumia.play.subs

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.util.Log
import bob.lumia.play.Settings
import java.io.File

/**
 * 1.0-alpha5 default subtitle font. Used by Media3 text subtitles (CaptionStyleCompat typeface) and by libass as
 * its default family: libass only falls back to it when the font a style names is not found, so the fonts named in
 * ASS styles always win.
 */
object SubFont {
    const val SYSTEM = 0
    const val SANS = 1
    const val SERIF = 2
    const val MONO = 3
    const val FILE = 4
    val NAMES = listOf("System default", "Sans", "Serif", "Monospace", "Font file (.ttf/.otf)")
    /** Font files above this size are refused (CJK fonts are ~20 MB). */
    const val MAX_BYTES = 40L shl 20

    /** libass family for a setting: the generic names map to Android fonts in ass_android_fonts.c. */
    fun libassFamily(mode: Int, fileFamily: String): String = when (mode) {
        SERIF -> "serif"
        MONO -> "monospace"
        FILE -> fileFamily.ifEmpty { "sans-serif" }
        else -> "sans-serif"
    }

    @Volatile private var cached: Pair<String, Typeface?>? = null

    /** Typeface for Media3's CaptionStyle; null = Media3's own default. */
    fun typeface(): Typeface? {
        val mode = Settings.subFont.value
        val path = Settings.subFontFile.value
        val key = "$mode:$path"
        cached?.let { if (it.first == key) return it.second }
        val tf = when (mode) {
            SANS -> Typeface.SANS_SERIF
            SERIF -> Typeface.SERIF
            MONO -> Typeface.MONOSPACE
            FILE -> runCatching { File(path).takeIf { it.isFile }?.let { Typeface.createFromFile(it) } }.getOrNull()
            else -> null
        }
        cached = key to tf
        return tf
    }

    /**
     * Copies a font the user picked through SAF into app storage (files/fonts/) and makes it the default.
     * Returns null on success, or a short error. Runs on an IO thread.
     */
    fun import(ctx: Context, uri: Uri): String? {
        val cr = ctx.contentResolver
        val bytes = runCatching {
            cr.openInputStream(uri)?.use { ins ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = ins.read(buf); if (n < 0) break
                    total += n; if (total > MAX_BYTES) return "Font file is too large (max 40 MB)"
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }.getOrNull() ?: return "Can't read this file"
        val kind = FontFile.sniff(bytes) ?: return "Not a TrueType/OpenType font"
        val family = FontFile.familyName(bytes) ?: return "The font has no family name"
        val dir = File(ctx.filesDir, "fonts").apply { mkdirs() }
        // Validate the new font completely BEFORE touching the old one: write to a temp file in the
        // same directory, prove Android can load it, then atomically rename it into place. Any failure
        // leaves the previously picked font (and the settings pointing at it) intact.
        val ext = if (kind == FontFile.Kind.OTF) ".otf" else ".ttf"
        val tmp = runCatching { File.createTempFile("subdefault_tmp_", ext, dir) }.getOrNull()
            ?: return "Can't save the font"
        try {
            runCatching { tmp.outputStream().use { it.write(bytes); it.flush() } }
                .onFailure { return "Can't save the font" }
            if (runCatching { Typeface.createFromFile(tmp) }.getOrNull() == null) return "Android can't load this font"
            val f = File(dir, "subdefault_" + System.nanoTime() + ext)
            if (!tmp.renameTo(f)) return "Can't save the font"
            Settings.subFontFile.set(f.absolutePath)
            Settings.subFontFamily.set(family)
            Settings.subFont.set(FILE)
            cached = null
            // One picked font at a time: only now that the new one is live, remove the older ones.
            dir.listFiles()?.forEach { if (it.name.startsWith("subdefault") && it.absolutePath != f.absolutePath) it.delete() }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
        Log.i("Lumia", "default subtitle font: $family (${bytes.size} bytes)")
        AssEngine.applyDefaultFont()
        return null
    }
}

/** TrueType/OpenType header and name-table reading (pure, unit-tested). */
object FontFile {
    enum class Kind { TTF, OTF, TTC }

    private fun u16(b: ByteArray, o: Int): Int = if (o < 0 || o + 2 > b.size) -1 else ((b[o].toInt() and 255) shl 8) or (b[o + 1].toInt() and 255)
    private fun u32(b: ByteArray, o: Int): Long = if (o < 0 || o + 4 > b.size) -1 else
        ((b[o].toLong() and 255) shl 24) or ((b[o + 1].toLong() and 255) shl 16) or ((b[o + 2].toLong() and 255) shl 8) or (b[o + 3].toLong() and 255)

    fun sniff(b: ByteArray): Kind? = when (u32(b, 0)) {
        0x00010000L, 0x74727565L /* 'true' */ -> Kind.TTF
        0x4F54544FL /* 'OTTO' */ -> Kind.OTF
        0x74746366L /* 'ttcf' */ -> Kind.TTC
        else -> null
    }

    /**
     * Family name (name ID 1) the way libass matches it: Windows platform (3) names first, US English preferred,
     * then Unicode (0), then Macintosh Roman (1). For a collection (.ttc) the first font is read.
     */
    fun familyName(b: ByteArray): String? {
        var base = 0
        when (sniff(b) ?: return null) {
            Kind.TTC -> { val o = u32(b, 12); if (o <= 0 || o >= b.size) return null; base = o.toInt() }
            else -> {}
        }
        val numTables = u16(b, base + 4); if (numTables <= 0 || numTables > 512) return null
        var nameOff = -1L; var nameLen = -1L
        for (i in 0 until numTables) {
            val r = base + 12 + i * 16
            if (u32(b, r) == 0x6E616D65L /* 'name' */) { nameOff = u32(b, r + 8); nameLen = u32(b, r + 12); break }
        }
        if (nameOff < 0 || nameLen < 6 || nameOff + nameLen > b.size) return null
        val t = nameOff.toInt()
        val count = u16(b, t + 2); val strOff = u16(b, t + 4)
        if (count <= 0 || count > 4096 || strOff < 0) return null   // crafted name tables must not spin
        var best: String? = null; var bestRank = Int.MAX_VALUE
        for (i in 0 until count) {
            val r = t + 6 + i * 12
            if (r + 12 > t + nameLen) break
            val platform = u16(b, r); val enc = u16(b, r + 2); val lang = u16(b, r + 4); val nameId = u16(b, r + 6)
            val len = u16(b, r + 8); val off = u16(b, r + 10)
            if (nameId != 1 || len <= 0) continue
            val s = t + strOff + off
            if (s < 0 || s + len > b.size) continue
            val rank = when {
                platform == 3 && lang == 0x409 -> 0
                platform == 3 -> 1
                platform == 0 -> 2
                platform == 1 && enc == 0 -> 3
                else -> continue
            }
            if (rank >= bestRank) continue
            val text = if (platform == 1) String(b, s, len, Charsets.ISO_8859_1) else String(b, s, len, Charsets.UTF_16BE)
            val clean = text.trim().filter { it >= ' ' }
            if (clean.isNotEmpty()) { best = clean.take(120); bestRank = rank }
        }
        return best
    }
}
