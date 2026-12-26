package bob.lumia.play.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * Unwraps disguised media segments/files that embed players hide behind fake
 * image/document containers and fake extensions. The web player strips the
 * disguise in JS (custom hls.js fragment loader) or its demuxer scans for the
 * payload magic; Media3 extractors sniff at offset 0 and reject the segment,
 * so the embed plays but the native player cannot.
 *
 * Handled disguises (all seen in the wild):
 *  - PNG chunk payload (VidZee `tsDa`, any non-standard chunk holding TS) —
 *    served bounded to the chunk.
 *  - Complete 1x1 PNG (IHDR/IDAT/IEND, the classic 67-byte fake header) with
 *    raw TS / fMP4 / WebM / FLV / Ogg appended after IEND, and the bare
 *    8-byte PNG signature prepended to the payload.
 *  - JPEG / GIF / WebP / BMP / PDF / ZIP wrappers with the payload appended
 *    after the image/document, or in a metadata/custom chunk (WebP EXIF).
 *  - Arbitrary junk prefix (HTML comment, whitespace, fake text header)
 *    before a playlist (#EXTM3U / <MPD), TS, fMP4, EBML, FLV or Ogg payload.
 *  - Gzip-compressed segment/playlist without Content-Encoding.
 *  - Single-byte XOR-obfuscated MPEG-TS (sync byte shifted by a fixed key).
 *
 * Detection is by magic bytes only, never by URL extension or Content-Type,
 * so fake extensions (.jpg/.html/.css segments) and fake MIME types
 * (image/png, text/html) are irrelevant once the bytes are clean — Media3's
 * HLS/DASH/progressive extractor factories sniff the payload themselves.
 *
 * Safety: known media/text magics pass through after a 16-byte peek. Unknown
 * bytes (AES-128 ciphertext, keys, subtitles) get a small bounded scan and
 * then pass through byte-identical; payload detection requires a 4-packet TS
 * sync run or a sane fMP4 box, so random ciphertext cannot false-trigger.
 * Only position-0 loads are unwrapped (HLS/DASH segments, playlists, whole
 * files); range loads pass through, so byte-range segments into a disguised
 * file and seeking inside a disguised progressive file are not supported.
 */
@UnstableApi
class PngTsUnwrapDataSource(private val upstream: DataSource) : DataSource {

    private var prefix: ByteArray = EMPTY
    private var prefixOff = 0
    /** Bytes of payload still to serve from upstream; -1 = unbounded passthrough. */
    private var payloadRemaining = -1L
    /** Non-zero when the payload is single-byte XOR-obfuscated TS. */
    private var xorKey = 0
    /** Set when the payload is gzip-compressed and must be inflated on read. */
    private var gzip: GZIPInputStream? = null
    private var gzipHead: ByteArray = EMPTY

    override fun addTransferListener(transferListener: TransferListener) =
        upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        prefix = EMPTY; prefixOff = 0; payloadRemaining = -1L; xorKey = 0
        gzip = null; gzipHead = EMPTY
        val length = upstream.open(dataSpec)
        if (dataSpec.position != 0L) return length
        val head = readUpTo(HEAD_PEEK)
        if (head.isEmpty()) { prefix = head; return length }

        // Gzip-compressed payload (no Content-Encoding): inflate transparently.
        if (head.size >= 3 && head[0] == 0x1F.toByte() && head[1] == 0x8B.toByte() &&
            head[2] == 8.toByte()) {
            gzipHead = head
            return C.LENGTH_UNSET.toLong()
        }
        // Known media / playlist / subtitle magic at offset 0: untouched.
        // Wrapper check first: GIF starts with 'G' = 0x47, the TS sync byte.
        if (!isWrapperMagic(head) && isKnownMagic(head)) { prefix = head; return length }
        // Single-byte XOR TS: sync byte repeated every 188 bytes, key != 0.
        xorKeyFor(head)?.let { key ->
            // Confirm with a longer peek before committing to the transform.
            val more = readUpTo(188 * 4 - head.size)
            val all = head + more
            if (all.size >= 188 * 3 + 1 && all[188] == head[0] && all[376] == head[0] &&
                all[564] == head[0]) {
                xorKey = key
                prefix = all
                return length
            }
            prefix = all
            return length
        }

        val wrapper = isWrapperMagic(head)
        val scanMax = if (wrapper) WRAPPER_SCAN else JUNK_SCAN
        // Scan in chunks so a payload right behind a small fake header is
        // found without buffering the whole scan window first.
        var buf = head
        while (true) {
            val chunk = readUpTo(minOf(SCAN_CHUNK, scanMax - buf.size))
            buf += chunk
            // PNG chunk payload is bounded by its chunk length (CRC/IEND excluded).
            if (wrapper && startsWith(buf, PNG_SIG)) {
                pngChunkPayload(buf)?.let { (off, chunkLen) ->
                    prefix = buf.copyOfRange(off, minOf(buf.size.toLong(), off + chunkLen).toInt())
                    payloadRemaining = chunkLen - prefix.size
                    return chunkLen
                }
            }
            val off = findPayload(buf)
            if (off > 0) {
                prefix = buf.copyOfRange(off, buf.size)
                return if (length >= 0) maxOf(0L, length - off) else length
            }
            if (chunk.isEmpty() || buf.size >= scanMax) break
        }
        if (wrapper) {
            // A real image/document with no media payload: serve nothing
            // (parser fails as it would have without the unwrap).
            prefix = EMPTY; payloadRemaining = 0L
            return 0L
        }
        // Unknown bytes (ciphertext, key, subtitle, ...): byte-identical.
        prefix = buf
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (gzipHead.isNotEmpty() || gzip != null) return readGzip(buffer, offset, length)
        if (prefixOff < prefix.size) {
            val n = minOf(length, prefix.size - prefixOff)
            System.arraycopy(prefix, prefixOff, buffer, offset, n)
            prefixOff += n
            if (xorKey != 0) for (i in offset until offset + n)
                buffer[i] = (buffer[i].toInt() xor xorKey).toByte()
            return n
        }
        if (payloadRemaining == 0L) return C.RESULT_END_OF_INPUT
        val want = if (payloadRemaining > 0) minOf(length.toLong(), payloadRemaining).toInt() else length
        val n = upstream.read(buffer, offset, want)
        if (n > 0) {
            if (payloadRemaining > 0) payloadRemaining -= n
            if (xorKey != 0) for (i in offset until offset + n)
                buffer[i] = (buffer[i].toInt() xor xorKey).toByte()
        }
        return n
    }

    private fun readGzip(buffer: ByteArray, offset: Int, length: Int): Int {
        var gz = gzip
        if (gz == null) {
            val head = gzipHead; gzipHead = EMPTY
            val src = object : InputStream() {
                private var headOff = 0
                override fun read(): Int {
                    val one = ByteArray(1)
                    val n = read(one, 0, 1)
                    return if (n < 0) -1 else one[0].toInt() and 0xFF
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (len == 0) return 0
                    if (headOff < head.size) {
                        val n = minOf(len, head.size - headOff)
                        System.arraycopy(head, headOff, b, off, n); headOff += n; return n
                    }
                    val n = upstream.read(b, off, len)
                    return if (n == C.RESULT_END_OF_INPUT) -1 else n
                }
            }
            gz = try { GZIPInputStream(src, 8192) } catch (e: IOException) {
                // Not really gzip: nothing playable here.
                payloadRemaining = 0L; return C.RESULT_END_OF_INPUT
            }
            gzip = gz
        }
        val n = try { gz.read(buffer, offset, length) } catch (e: IOException) { -1 }
        return if (n < 0) C.RESULT_END_OF_INPUT else n
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        prefix = EMPTY; prefixOff = 0; payloadRemaining = -1L; xorKey = 0
        gzip = null; gzipHead = EMPTY
        upstream.close()
    }

    /** Reads up to [n] bytes from upstream (fewer only at EOF). */
    private fun readUpTo(n: Int): ByteArray {
        if (n <= 0) return EMPTY
        val buf = ByteArray(n)
        var got = 0
        while (got < n) {
            val r = upstream.read(buf, got, n - got)
            if (r == C.RESULT_END_OF_INPUT) break
            if (r > 0) got += r
        }
        return if (got == n) buf else buf.copyOf(got)
    }

    companion object {
        private val EMPTY = ByteArray(0)
        private const val HEAD_PEEK = 16
        private const val JUNK_SCAN = 8 * 1024
        private const val WRAPPER_SCAN = 512 * 1024
        private const val SCAN_CHUNK = 64 * 1024
        private val PNG_SIG = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        private val STANDARD_PNG_CHUNKS = setOf(
            "IHDR", "PLTE", "IDAT", "IEND", "tRNS", "cHRM", "gAMA", "iCCP", "sBIT", "sRGB",
            "tEXt", "zTXt", "iTXt", "bKGD", "hIST", "pHYs", "sPLT", "tIME", "eXIf", "acTL",
            "fcTL", "fdAT", "caNv", "orNT", "mkBF", "mkBS", "mkBT", "mkTS")

        private fun startsWith(b: ByteArray, magic: ByteArray, off: Int = 0): Boolean {
            if (b.size < off + magic.size) return false
            for (i in magic.indices) if (b[off + i] != magic[i]) return false
            return true
        }

        private fun ascii(b: ByteArray, off: Int, s: String): Boolean {
            if (b.size < off + s.length) return false
            for (i in s.indices) if (b[off + i] != s[i].code.toByte()) return false
            return true
        }

        /** Media/playlist/subtitle payload already at offset 0 — never touched. */
        private fun isKnownMagic(b: ByteArray): Boolean {
            if (b[0] == 0x47.toByte()) return true                       // MPEG-TS sync
            if (ascii(b, 0, "#EXTM3U") || ascii(b, 0, "WEBVTT")) return true
            if (ascii(b, 0, "<?xml") || ascii(b, 0, "<MPD") ||
                ascii(b, 0, "<SmoothStreamingMedia") || ascii(b, 0, "<tt")) return true
            if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() &&
                b[2] == 0xBF.toByte()) return true                       // BOM text (playlist/subs)
            if (startsWith(b, byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()))) return true // EBML/WebM/MKV
            if (ascii(b, 0, "FLV") && b.size >= 4 && b[3] == 1.toByte()) return true
            if (ascii(b, 0, "OggS") || ascii(b, 0, "fLaC") || ascii(b, 0, "ID3")) return true
            if (ascii(b, 0, "RIFF") && (ascii(b, 8, "WAVE") || ascii(b, 8, "AVI "))) return true
            if (isBoxAt(b, 0)) return true                               // MP4/fMP4 box
            // ADTS / MP3 frame sync
            if (b.size >= 2 && b[0] == 0xFF.toByte() && (b[1].toInt() and 0xF6) == 0xF0) return true
            if (b.size >= 2 && b[0] == 0xFF.toByte() && (b[1].toInt() and 0xE0) == 0xE0) return true
            return false
        }

        /** Image/document container that may be hiding a media payload. */
        private fun isWrapperMagic(b: ByteArray): Boolean {
            if (startsWith(b, PNG_SIG)) return true
            if (b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() &&
                b[2] == 0xFF.toByte()) return true                       // JPEG
            if (ascii(b, 0, "GIF87a") || ascii(b, 0, "GIF89a")) return true
            if (ascii(b, 0, "RIFF") && ascii(b, 8, "WEBP")) return true  // WebP
            if (b.size >= 6 && b[0] == 'B'.code.toByte() && b[1] == 'M'.code.toByte()) return true // BMP
            if (ascii(b, 0, "%PDF")) return true
            if (startsWith(b, byteArrayOf(0x50, 0x4B, 0x03, 0x04))) return true // ZIP
            if (startsWith(b, byteArrayOf(0, 0, 1, 0))) return true     // ICO
            return false
        }

        /** XOR key if [b] looks like XOR-obfuscated TS (sync at 0, PID byte sane). */
        private fun xorKeyFor(b: ByteArray): Int? {
            if (b.size < 4) return null
            val key = (b[0].toInt() and 0xFF) xor 0x47
            if (key == 0) return null
            // Second byte after de-XOR is 0x40 (PAT, payload start) or a PID high byte < 0x20.
            val b1 = (b[1].toInt() and 0xFF) xor key
            if (b1 != 0x40 && (b1 and 0xE0) != 0) return null
            return key
        }

        /** PNG chunk walk: (payload offset, chunk length) of a TS-holding chunk, if present. */
        private fun pngChunkPayload(b: ByteArray): Pair<Int, Long>? {
            var off = PNG_SIG.size
            repeat(64) {
                if (off + 8 > b.size) return null
                val chunkLen = u32be(b, off)
                val type = String(b, off + 4, 4, Charsets.US_ASCII)
                if (chunkLen > 512L * 1024 * 1024) return null
                val payloadOff = off + 8
                if (type == "IEND") return null   // appended payload: generic scan finds it
                if (type !in STANDARD_PNG_CHUNKS &&
                    (type == "tsDa" || isTsSyncAt(b, payloadOff)))
                    return payloadOff to chunkLen
                val next = payloadOff + chunkLen + 4
                if (next > b.size) return null    // payload chunk beyond scan: generic scan
                off = next.toInt()
            }
            return null
        }

        private fun u32be(b: ByteArray, off: Int): Long =
            ((b[off].toLong() and 0xFF) shl 24) or ((b[off + 1].toLong() and 0xFF) shl 16) or
                ((b[off + 2].toLong() and 0xFF) shl 8) or (b[off + 3].toLong() and 0xFF)

        private fun isTsSyncAt(b: ByteArray, off: Int): Boolean =
            off + 564 < b.size && b[off] == 0x47.toByte() && b[off + 188] == 0x47.toByte() &&
                b[off + 376] == 0x47.toByte() && b[off + 564] == 0x47.toByte()

        /** Sane ISO-BMFF box header at [off] (ftyp/styp/moof/mdat/free/skip/wide/sidx). */
        private fun isBoxAt(b: ByteArray, off: Int): Boolean {
            if (off + 16 > b.size) return false
            val size = u32be(b, off)
            if (size != 0L && size != 1L && (size < 8 || size > 512L * 1024 * 1024)) return false
            val type = String(b, off + 4, 4, Charsets.US_ASCII)
            if (type !in BOX_TYPES) return false
            // ftyp/styp major brand must be printable ASCII.
            if (type == "ftyp" || type == "styp") {
                for (i in off + 8 until off + 12) {
                    val c = b[i].toInt() and 0xFF
                    if (c < 0x20 || c > 0x7E) return false
                }
            }
            return true
        }
        private val BOX_TYPES = setOf("ftyp", "styp", "moof", "mdat", "free", "skip", "wide", "sidx", "moov")

        /**
         * Earliest media payload offset > 0 in [b], or -1. TS needs a 4-packet
         * sync run; text payloads (#EXTM3U/<MPD/WEBVTT) must start a line.
         */
        private fun findPayload(b: ByteArray): Int {
            var best = -1
            fun consider(off: Int) { if (off > 0 && (best < 0 || off < best)) best = off }
            var i = 1
            while (i < b.size) {
                when {
                    b[i] == 0x47.toByte() && isTsSyncAt(b, i) -> { consider(i); return best }
                    b[i] == '#'.code.toByte() && ascii(b, i, "#EXTM3U") &&
                        (b[i - 1] == '\n'.code.toByte() || b[i - 1] == '\r'.code.toByte()) -> consider(i)
                    b[i] == '<'.code.toByte() && ascii(b, i, "<MPD") -> consider(i)
                    b[i] == 'W'.code.toByte() && ascii(b, i, "WEBVTT") &&
                        (b[i - 1] == '\n'.code.toByte() || b[i - 1] == '\r'.code.toByte()) -> consider(i)
                    b[i] == 0x1A.toByte() && startsWith(b, byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()), i) -> consider(i)
                    b[i] == 'F'.code.toByte() && ascii(b, i, "FLV") &&
                        i + 3 < b.size && b[i + 3] == 1.toByte() -> consider(i)
                    b[i] == 'O'.code.toByte() && ascii(b, i, "OggS") -> consider(i)
                    // fMP4/MP4 box: type sits at i+4, payload starts at i.
                    i + 8 < b.size && isBoxAt(b, i) -> consider(i)
                }
                if (best > 0 && i > best + 8) return best
                i++
            }
            return best
        }

        /** Factory wrapping [factory] so every created source unwraps disguised segments. */
        fun factory(factory: DataSource.Factory): DataSource.Factory =
            DataSource.Factory { PngTsUnwrapDataSource(factory.createDataSource()) }
    }
}
