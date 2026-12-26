package bob.lumia.play.player

import bob.lumia.play.embed.ShieldedHttp
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 1.0-alpha5: stream type auto-detection for direct URLs the user pastes in the stream URL dialog.
 * Order: extension -> one HEAD request's Content-Type (fallback: GET Range bytes=0-1023) -> first bytes.
 * Requests go through the shielded probe client (masked neutral User-Agent, never the platform
 * Dalvik one; manual redirects with no https->http downgrade and no hop onto a private host
 * unless the user started on one; public hosts resolve through the public-only DNS guard).
 * Only for URLs typed/pasted by the user; nothing here takes URLs from web pages.
 */
object StreamType {
    enum class Kind(val label: String) { HLS("HLS"), DASH("DASH"), SS("SmoothStreaming"), PROGRESSIVE("Progressive"), UNKNOWN("Unknown") }

    /** A detection result: the kind, how it was found, and the progressive Content-Type when there was one. */
    data class Result(val kind: Kind, val via: String, val mime: String? = null) {
        fun line(ssAvailable: Boolean = StreamType.ssAvailable): String =
            if (kind == Kind.SS && !ssAvailable) "SmoothStreaming ($via; module not included, playing as progressive)"
            else kind.label + " ($via)"
    }

    private val PROGRESSIVE_EXT = setOf("mp4", "m4v", "mkv", "webm", "mov", "ts", "m2ts", "mts", "avi", "flv", "3gp", "ogv", "wmv",
        "mp3", "m4a", "aac", "flac", "ogg", "oga", "opus", "wav", "mka", "ac3", "eac3", "dts", "amr")

    /** By the URL path (query and fragment ignored). UNKNOWN = no clear extension. */
    fun fromExtension(url: String): Kind {
        val path = url.substringBefore('#').substringBefore('?').lowercase(Locale.US).trimEnd('/')
        val last = path.substringAfterLast('/')
        val ext = if (last.contains('.')) last.substringAfterLast('.') else ""
        return when {
            ext == "m3u8" || ext == "m3u" || last.contains(".m3u8.") -> Kind.HLS
            ext == "mpd" || last.contains(".mpd.") -> Kind.DASH
            ext == "ism" || ext == "isml" -> Kind.SS
            last == "manifest" && (path.contains(".ism/") || path.contains(".isml/")) -> Kind.SS
            ext in PROGRESSIVE_EXT -> Kind.PROGRESSIVE
            else -> Kind.UNKNOWN
        }
    }

    /** Content-Type header (parameters ignored) to a kind; UNKNOWN for octet-stream, text/plain, html, missing. */
    fun fromContentType(ct: String?): Kind {
        val t = ct?.substringBefore(';')?.trim()?.lowercase(Locale.US) ?: return Kind.UNKNOWN
        return when {
            t == "application/vnd.apple.mpegurl" || t == "application/x-mpegurl" || t == "audio/mpegurl" || t == "audio/x-mpegurl" -> Kind.HLS
            t == "application/dash+xml" -> Kind.DASH
            t == "application/vnd.ms-sstr+xml" -> Kind.SS
            t.startsWith("video/") || t.startsWith("audio/") -> Kind.PROGRESSIVE
            else -> Kind.UNKNOWN
        }
    }

    /**
     * First bytes: #EXTM3U -> HLS, <MPD -> DASH (after an optional BOM,
     * whitespace and an <?xml ...?> prolog / comments). Fake-prefix
     * playlists (junk/header before #EXTM3U or <MPD) and disguised media
     * (image wrapper, TS sync, fMP4 box, EBML) are recognised too: the
     * unwrap data source strips the disguise at playback.
     */
    fun fromBytes(b: ByteArray, n: Int = b.size): Kind {
        val len = minOf(n, b.size)
        if (len <= 0) return Kind.UNKNOWN
        // Binary media magic anywhere in the sniff window (disguised or not).
        if (b[0] == 0x47.toByte()) return Kind.PROGRESSIVE            // MPEG-TS
        for (i in 0 until minOf(len - 8, 512)) {
            val type = String(b, i + 4, 4, Charsets.US_ASCII)
            if (type == "ftyp" || type == "styp" || type == "moof") return Kind.PROGRESSIVE
            if (b[i] == 0x1A.toByte() && i + 3 < len && b[i + 1] == 0x45.toByte() &&
                b[i + 2] == 0xDF.toByte() && b[i + 3] == 0xA3.toByte()) return Kind.PROGRESSIVE // EBML
        }
        var s = String(b, 0, len, Charsets.UTF_8).removePrefix("\uFEFF").trimStart()
        if (s.startsWith("#EXTM3U")) return Kind.HLS
        // Fake prefix before the playlist header.
        val extm3u = s.indexOf("\n#EXTM3U")
        if (extm3u in 0..512) return Kind.HLS
        val mpd = s.indexOf("<MPD")
        if (mpd in 1..512) return Kind.DASH
        // skip XML prolog and comments
        while (true) {
            s = when {
                s.startsWith("<?") -> s.substringAfter("?>", "").trimStart()
                s.startsWith("<!--") -> s.substringAfter("-->", "").trimStart()
                else -> break
            }
        }
        if (s.startsWith("<MPD", ignoreCase = false)) return Kind.DASH
        if (s.startsWith("<SmoothStreamingMedia")) return Kind.SS
        return Kind.UNKNOWN
    }

    /** Media3 MIME type for MediaItem.setMimeType, or null to let Media3 pick (progressive). */
    fun mimeFor(r: Result?, ssAvailable: Boolean = StreamType.ssAvailable): String? = when (r?.kind) {
        Kind.HLS -> "application/x-mpegURL"           // MimeTypes.APPLICATION_M3U8
        Kind.DASH -> "application/dash+xml"           // MimeTypes.APPLICATION_MPD
        Kind.SS -> if (ssAvailable) "application/vnd.ms-sstr+xml" else null   // MimeTypes.APPLICATION_SS
        Kind.PROGRESSIVE -> r.mime?.takeIf { it.startsWith("video/") || it.startsWith("audio/") }
        else -> null
    }

    /** media3-exoplayer-smoothstreaming is not a dependency today; checked at run time so adding it just works. */
    val ssAvailable: Boolean by lazy {
        runCatching { Class.forName("androidx.media3.exoplayer.smoothstreaming.SsMediaSource\$Factory"); true }.getOrDefault(false)
    }

    /** Full detection for a pasted http(s) URL. Blocking (network): call on an IO thread. */
    fun detect(url: String, timeoutMs: Int = 6000): Result {
        val ext = fromExtension(url)
        if (ext != Kind.UNKNOWN) return Result(ext, "extension")
        val scheme = url.substringBefore(':').lowercase(Locale.US)
        if (scheme != "http" && scheme != "https") return Result(Kind.PROGRESSIVE, "default")
        var sniffed: ByteArray? = null; var sniffedLen = 0
        // 1) one HEAD request
        val head = runCatching { request(url, "HEAD", timeoutMs, null) }.getOrNull()
        if (head != null) {
            val k = fromContentType(head.first)
            if (k != Kind.UNKNOWN) return Result(k, "content-type", head.first?.substringBefore(';')?.trim())
        }
        // 2) HEAD failed or said nothing useful: GET the first KiB
        val get = runCatching { request(url, "GET", timeoutMs, "bytes=0-1023") }.getOrNull()
        if (get != null) {
            val k = fromContentType(get.first)
            if (k != Kind.UNKNOWN) return Result(k, "content-type", get.first?.substringBefore(';')?.trim())
            sniffed = get.second; sniffedLen = get.third
        }
        // 3) first bytes
        if (sniffed != null) {
            val k = fromBytes(sniffed, sniffedLen)
            if (k != Kind.UNKNOWN) return Result(k, "first bytes")
        }
        return Result(Kind.PROGRESSIVE, if (head == null && get == null) "server didn't answer; default" else "default")
    }

    /** Returns (Content-Type, first bytes, byte count). Shielded probe client; credentials in the URL are never sent. */
    private fun request(url: String, method: String, timeoutMs: Int, range: String?): Triple<String?, ByteArray?, Int> {
        val parsed = url.toHttpUrlOrNull() ?: throw java.io.IOException("Not a valid URL")
        val clean = parsed.newBuilder().username("").password("").build()
        val req = Request.Builder().url(clean)
            .header("User-Agent", "Mozilla/5.0")   // neutral; the shield replaces it with the masking profile
            .header("Accept", "*/*")
            .apply { if (range != null) header("Range", range) }
            .method(method, null)
            .build()
        val call = ShieldedHttp.probeClient(url).newCall(req)
        call.timeout().timeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        call.execute().use { resp ->
            if (resp.code !in 200..299) throw java.io.IOException("HTTP ${resp.code}")
            val ct = resp.header("Content-Type")
            if (method == "HEAD") return Triple(ct, null, 0)
            val buf = ByteArray(1024); var n = 0
            resp.body?.byteStream()?.use { ins ->
                while (n < buf.size) { val r = ins.read(buf, n, buf.size - n); if (r < 0) break; n += r }
            }
            return Triple(ct, buf, n)
        }
    }

    // ---- remembered per pasted URL (history entries reopen with the same type)
    fun encode(r: Result): String = r.kind.name + "|" + r.via + "|" + (r.mime ?: "")
    fun decode(s: String?): Result? {
        val p = s?.split('|') ?: return null
        if (p.size < 2) return null
        val k = runCatching { Kind.valueOf(p[0]) }.getOrNull() ?: return null
        return Result(k, p[1], p.getOrNull(2)?.ifEmpty { null })
    }
}
