package bob.lumia.play.subs

import android.content.Context
import android.net.Uri
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Reads the font attachments of a Matroska file (Segment > Attachments > AttachedFile), which Media3's extractor
 * ignores and libass needs for typeset anime subtitles. Our own small EBML walker: it follows the SeekHead to the
 * Attachments element (often at the end of the file) and otherwise scans the top level up to the first Cluster.
 * Untrusted input: every size is bounds-checked, at most 64 fonts and 96 MB in total are read.
 */
object MkvAttachments {
    private const val ID_EBML = 0x1A45DFA3L
    private const val ID_SEGMENT = 0x18538067L
    private const val ID_SEEKHEAD = 0x114D9B74L
    private const val ID_SEEK = 0x4DBBL
    private const val ID_SEEKID = 0x53ABL
    private const val ID_SEEKPOS = 0x53ACL
    private const val ID_CLUSTER = 0x1F43B675L
    private const val ID_ATTACHMENTS = 0x1941A469L
    private const val ID_ATTACHEDFILE = 0x61A7L
    private const val ID_FILENAME = 0x466EL
    private const val ID_MIME = 0x4660L
    private const val ID_DATA = 0x465CL
    private const val MAX_FONT = 32 * 1024 * 1024
    private const val MAX_TOTAL = 96L * 1024 * 1024

    fun isMatroska(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("mkv", "mka", "mks", "webm")

    fun read(ctx: Context, uri: Uri): List<Pair<String, ByteArray>> = runCatching {
        val pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: return emptyList()
        pfd.use { FileInputStream(it.fileDescriptor).channel.use { ch -> Reader(ch).fonts() } }
    }.getOrDefault(emptyList())

    /** Same, from a plain file (unit tests, file:// URIs). */
    fun read(file: java.io.File): List<Pair<String, ByteArray>> = runCatching {
        FileInputStream(file).channel.use { ch -> Reader(ch).fonts() }
    }.getOrDefault(emptyList())

    fun isFont(name: String, mime: String): Boolean {
        val m = mime.lowercase(); val n = name.lowercase()
        return m.contains("font") || m.contains("truetype") || m.contains("opentype") ||
            n.endsWith(".ttf") || n.endsWith(".otf") || n.endsWith(".ttc") || n.endsWith(".otc")
    }

    /** EBML variable-length integer: (value, length). For IDs the marker bit is kept. */
    fun vint(b: ByteArray, off: Int, keepMarker: Boolean): Pair<Long, Int>? {
        if (off < 0 || off >= b.size) return null
        val first = b[off].toInt() and 0xFF
        if (first == 0) return null
        var len = 1; var mask = 0x80
        while (first and mask == 0) { len++; mask = mask shr 1 }
        if (len > 8 || off + len > b.size) return null
        var v = (if (keepMarker) first else first and (mask - 1)).toLong()
        for (i in 1 until len) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
        return v to len
    }

    private class Reader(val ch: FileChannel) {
        val size = ch.size()
        val out = ArrayList<Pair<String, ByteArray>>()
        var total = 0L

        fun readAt(pos: Long, n: Int): ByteArray? {
            if (pos < 0 || n < 0 || pos + n > size) return null
            val buf = ByteBuffer.allocate(n)
            var p = pos
            while (buf.hasRemaining()) { val r = ch.read(buf, p); if (r <= 0) return null; p += r }
            return buf.array()
        }

        /** Element header at [pos]: (id, dataSize or -1 for unknown, headerLength). */
        fun header(pos: Long): Triple<Long, Long, Int>? {
            val b = readAt(pos, minOf(12L, size - pos).toInt()) ?: return null
            val (id, il) = vint(b, 0, true) ?: return null
            val (sz, sl) = vint(b, il, false) ?: return null
            val unknown = sz == (1L shl (7 * sl)) - 1
            return Triple(id, if (unknown) -1 else sz, il + sl)
        }

        fun fonts(): List<Pair<String, ByteArray>> {
            val h0 = header(0) ?: return out
            if (h0.first != ID_EBML || h0.second < 0) return out
            val segPos = h0.third + h0.second
            val seg = header(segPos) ?: return out
            if (seg.first != ID_SEGMENT) return out
            val segData = segPos + seg.third
            val segEnd = if (seg.second < 0) size else minOf(size, segData + seg.second)
            var pos = segData
            var seekTarget = -1L
            var guard = 0
            while (pos < segEnd && guard++ < 4096) {
                val e = header(pos) ?: break
                val data = pos + e.third
                when (e.first) {
                    ID_ATTACHMENTS -> { if (e.second > 0) attachments(data, minOf(segEnd, data + e.second)); return out }
                    ID_SEEKHEAD -> if (e.second in 1..65536) seekTarget = seekHead(data, e.second.toInt(), segData)
                    ID_CLUSTER -> break
                }
                if (e.second < 0 || e.second > segEnd - data) break
                val next = data + e.second
                if (next <= pos) break
                pos = next
            }
            if (seekTarget in segData until segEnd) {
                val e = header(seekTarget)
                if (e != null && e.first == ID_ATTACHMENTS && e.second > 0) attachments(seekTarget + e.third, minOf(segEnd, seekTarget + e.third + e.second))
            }
            return out
        }

        fun seekHead(data: Long, len: Int, segData: Long): Long {
            val b = readAt(data, len) ?: return -1
            var p = 0
            var guard = 0
            while (p < b.size && guard++ < 4096) {
                val (id, il) = vint(b, p, true) ?: return -1
                val (sz, sl) = vint(b, p + il, false) ?: return -1
                val d = p + il + sl
                if (d + sz > b.size) return -1
                if (id == ID_SEEK) {
                    var q = d; var sid = -1L; var spos = -1L
                    var innerGuard = 0
                    while (q < d + sz && innerGuard++ < 64) {
                        val (cid, cil) = vint(b, q, true) ?: break
                        val (csz, csl) = vint(b, q + cil, false) ?: break
                        val cd = q + cil + csl
                        if (cd + csz > d + sz || csz > 8) break
                        var v = 0L; for (i in 0 until csz.toInt()) v = (v shl 8) or (b[cd + i].toLong() and 0xFF)
                        if (cid == ID_SEEKID) sid = v else if (cid == ID_SEEKPOS) spos = v
                        val nextQ = (cd + csz).toInt()
                        if (nextQ <= q) break
                        q = nextQ
                    }
                    if (sid == ID_ATTACHMENTS && spos >= 0) return segData + spos
                }
                val nextP = (d + sz).toInt()
                if (nextP <= p) return -1
                p = nextP
            }
            return -1
        }

        fun attachments(start: Long, end: Long) {
            var pos = start
            var guard = 0
            // Element-count cap: a crafted file of millions of tiny elements must not spin the walker.
            while (pos < end && out.size < 64 && guard++ < 4096) {
                val e = header(pos) ?: return
                if (e.second < 0) return
                val data = pos + e.third
                if (data > end || e.second > end - data) return
                if (e.first == ID_ATTACHEDFILE) file(data, data + e.second)
                val next = data + e.second
                if (next <= pos) return
                pos = next
            }
        }

        fun file(start: Long, end: Long) {
            var pos = start; var name = ""; var mime = ""; var dataPos = -1L; var dataLen = 0L
            var guard = 0
            while (pos < end && guard++ < 1024) {
                val e = header(pos) ?: return
                if (e.second < 0) return
                val d = pos + e.third
                if (d > end || e.second > end - d) return
                when (e.first) {
                    ID_FILENAME -> if (e.second in 1..1024) name = String(readAt(d, e.second.toInt()) ?: return, Charsets.UTF_8).trimEnd('\u0000')
                    ID_MIME -> if (e.second in 1..256) mime = String(readAt(d, e.second.toInt()) ?: return, Charsets.US_ASCII).trimEnd('\u0000')
                    ID_DATA -> { dataPos = d; dataLen = e.second }
                }
                val next = d + e.second
                if (next <= pos) return
                pos = next
            }
            if (dataPos < 0 || dataLen <= 0 || dataLen > MAX_FONT || total + dataLen > MAX_TOTAL || !isFont(name, mime)) return
            val bytes = readAt(dataPos, dataLen.toInt()) ?: return
            total += dataLen
            out += name.ifEmpty { "attachment${out.size}" } to bytes
        }
    }
}
