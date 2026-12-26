package bob.lumia.play.embed

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Nocturne's "Direct Embed Bridge", swapped in for Lumia's alpha5 WebView-only embed mode.
 * Ported from nocturne's core/privacy/EmbedStreamExtractor.kt + the learned-domain rules of its
 * data/NocturneDatabase.kt, adapted to Lumia: input validation and the tracker list are Lumia's
 * ([EmbedInput], [TrackerBlocklist], [Site]), the HTTP client is the shielded one
 * ([ShieldedHttp]: masked UA, no cookies, DNS-rebinding guard), and learned rules live in
 * SharedPreferences instead of Room (no new database dependency). Rules never leave the device
 * and are excluded from backup with the rest of the app data.
 *
 * Flow (same as nocturne): paste an https embed link or <iframe> -> static extraction of the page
 * HTML (no JS executed) -> direct HLS/DASH/MP4/WebM/MKV streams for the native player; when the
 * page exposes nothing static, the sandboxed WebView sniffer in EmbedActivity watches its network
 * requests and hands captured playlists to the native player with cloned headers. Capture
 * is continuous (see SniffCapture): a server change inside the embed player captures the
 * new server's stream as well, not only the first one fetched.
 */
data class ExtractedStream(
    val url: String,
    val formatLabel: String,   // HLS, DASH, MP4, WEBM, MKV
    val sourceHint: String,    // Direct URL, og:video, HTML5 <source>, Manifest Link, Sandbox Sniffer, Learned Rule
    val host: String,
)

sealed class ExtractionResult {
    data class Success(val resolvedPageUrl: String, val streams: List<ExtractedStream>,
        val subtitles: List<CapturedSubtitle> = emptyList()) : ExtractionResult()
    data class NoDirectStream(val resolvedPageUrl: String, val reason: String,
        // True when a learned endpoint template simply does not fit this link's shape:
        // that is not an endpoint failure and must not demote/park the pattern.
        val endpointMismatch: Boolean = false) : ExtractionResult()
    data class Error(val message: String) : ExtractionResult()
}

/** A locally learned embed-host -> CDN rule (nocturne's LearnedDomainRuleEntity). */
data class LearnedRule(
    val embedHost: String,       // registrable parent domain of the embed host
    val preferredFormat: String,
    val cdnHostHint: String,
    val pathHint: String,        // generalized (id-like segments replaced by *): never a signed URL
    val successCount: Int = 1,
    val lastUsedAt: Long = System.currentTimeMillis(),
    // alpha6 learning upgrade over nocturne's rule:
    val altCdnHint: String = "",          // second CDN host seen for this embed provider
    val playSuccess: Int = 0,             // captured stream actually reached READY in the player
    val playFailures: Int = 0,            // captured stream failed in the player (demotes auto-play)
    val staticFails: Int = 0,             // static extraction found nothing (dynamic embed: sniff first)
    val lastStaticFailAt: Long = 0,
    val headerMode: String = "",          // "referer+origin" / "referer" / "none": what the CDN needed
    val profileId: String = "",           // masking profile that worked
    // Endpoint pattern learned while sniffing, e.g. https://player.example.com/api/source/{id}:
    // the resolver XHR the page itself called, with the video id generalized to {id} and every
    // other token-like segment rejected, so no signed/session URL is ever stored. A new video on
    // this host is resolved by substituting its id and fetching this endpoint directly (no page
    // load, no JS); only if that fails does the sniffer run.
    val endpointTemplate: String = "",
    val endpointSuccess: Int = 0,         // endpoint returned a stream for a new video
    val endpointFailures: Int = 0,        // endpoint returned nothing usable (sniff fallback ran)
    val lastEndpointFailAt: Long = 0,
) {
    /** Dynamic embeds skip the doomed static fetch; retest static weekly in case the page changed. */
    fun sniffFirst(now: Long = System.currentTimeMillis()): Boolean =
        staticFails >= 2 && now - lastStaticFailAt < 7L * 24 * 3600 * 1000

    fun hasEndpoint(): Boolean = ENDPOINT_PLACEHOLDER.containsMatchIn(endpointTemplate)

    /**
     * Try the learned endpoint before anything else. Parking is deliberately hard to earn:
     * the old rule (one failure > zero successes = parked a day, and relearning the same
     * pattern during the sniff fallback never cleared the score) meant a single transient
     * failure turned learning off and every later video fell back to sniffing — the exact
     * bug reported on the phone. Now it takes repeated failures with no success between
     * them, the park is an hour, and any endpoint success / sniff relearn clears it.
     */
    fun endpointUsable(now: Long = System.currentTimeMillis()): Boolean =
        hasEndpoint() && (endpointFailures < 3 || endpointFailures <= endpointSuccess + 1 ||
            now - lastEndpointFailAt >= 3600_000L)

    companion object {
        val ENDPOINT_PLACEHOLDER = Regex("""\{(id|p\d+|q:[A-Za-z0-9_-]+)\}""")
    }
    /**
     * Auto-play a learned match only once playback has actually succeeded more often than it
     * failed. A rule that merely captured a stream (never played, or played and failed) is not
     * trusted: capture success alone must not skip the user's choice.
     */
    fun trusted(): Boolean = playSuccess > 0 && playSuccess > playFailures
}

object LearnedRules {
    private lateinit var sp: SharedPreferences
    private val lock = Any()
    val rules = MutableStateFlow<List<LearnedRule>>(emptyList())

    fun init(ctx: Context) {
        synchronized(lock) {
            if (::sp.isInitialized) return
            sp = ctx.getSharedPreferences("lumia10_embed_rules", Context.MODE_PRIVATE)
            rules.value = load()
        }
    }

    private fun load(): List<LearnedRule> = runCatching {
        val a = JSONArray(sp.getString("rules", "[]"))
        List(a.length()) { i ->
            val o = a.getJSONObject(i)
            LearnedRule(o.getString("h"), o.optString("f"), o.optString("c"), o.optString("p"),
                o.optInt("n", 1), o.optLong("t"), o.optString("c2"), o.optInt("ps"), o.optInt("pf"),
                o.optInt("sf"), o.optLong("sft"), o.optString("hm"), o.optString("pr"),
                o.optString("et"), o.optInt("es"), o.optInt("ef"), o.optLong("eft"))
        }.sortedByDescending { it.lastUsedAt }
    }.getOrDefault(emptyList())

    private fun persist() {
        val a = JSONArray()
        rules.value.take(100).forEach { r ->
            a.put(JSONObject().put("h", r.embedHost).put("f", r.preferredFormat).put("c", r.cdnHostHint)
                .put("p", r.pathHint).put("n", r.successCount).put("t", r.lastUsedAt).put("c2", r.altCdnHint)
                .put("ps", r.playSuccess).put("pf", r.playFailures).put("sf", r.staticFails)
                .put("sft", r.lastStaticFailAt).put("hm", r.headerMode).put("pr", r.profileId)
                .put("et", r.endpointTemplate).put("es", r.endpointSuccess).put("ef", r.endpointFailures)
                .put("eft", r.lastEndpointFailAt))
        }
        sp.edit().putString("rules", a.toString()).apply()
    }

    fun findByHost(host: String): LearnedRule? {
        val clean = host.lowercase().trim()
        if (clean.isEmpty()) return null
        return rules.value.firstOrNull { it.embedHost == clean || it.embedHost == Site.registrable(clean) }
    }

    /**
     * A stream was captured for this host. [staticSuccess] must be true only when static page
     * extraction found it: that is what clears the "dynamic embed, sniff first" learning. A
     * sniffer capture (the default) proves the opposite and leaves staticFails untouched.
     */
    fun recordSuccess(embedHost: String, stream: ExtractedStream, headerMode: String = "", profileId: String = "",
                      staticSuccess: Boolean = false, endpointTemplate: String = "") = synchronized(lock) {
        if (!::sp.isInitialized) return@synchronized
        val parent = Site.registrable(embedHost.lowercase().trim())
        if (parent.isEmpty()) return@synchronized
        val existing = rules.value.firstOrNull { it.embedHost == parent }
        val cdn = stream.host.lowercase()
        val alt = when {
            existing == null || existing.cdnHostHint == cdn -> existing?.altCdnHint.orEmpty()
            existing.altCdnHint == cdn -> existing.cdnHostHint   // newest CDN becomes primary, old kept as alt
            else -> existing.cdnHostHint
        }
        val rule = LearnedRule(parent, stream.formatLabel, cdn,
            EmbedBridge.generalizePath(runCatching { URI(stream.url).rawPath.orEmpty() }.getOrDefault("")),
            (existing?.successCount ?: 0) + 1, System.currentTimeMillis(),
            altCdnHint = alt,
            playSuccess = existing?.playSuccess ?: 0,
            playFailures = existing?.playFailures ?: 0,
            staticFails = if (staticSuccess) 0 else existing?.staticFails ?: 0,
            lastStaticFailAt = if (staticSuccess) 0 else existing?.lastStaticFailAt ?: 0,
            headerMode = headerMode.ifEmpty { existing?.headerMode.orEmpty() },
            profileId = profileId.ifEmpty { existing?.profileId.orEmpty() },
            // A newly sniffed endpoint pattern replaces the old one and restarts its score;
            // no pattern this time keeps the previously learned one (and its score).
            endpointTemplate = endpointTemplate.ifEmpty { existing?.endpointTemplate.orEmpty() },
            endpointSuccess = if (endpointTemplate.isEmpty() || endpointTemplate == existing?.endpointTemplate)
                existing?.endpointSuccess ?: 0 else 0,
            // A pattern relearned during a sniff that then played is proven present again:
            // clear its failure score instead of leaving it parked (the fallback-forever bug).
            endpointFailures = if (endpointTemplate.isEmpty()) existing?.endpointFailures ?: 0 else 0,
            lastEndpointFailAt = if (endpointTemplate.isEmpty()) existing?.lastEndpointFailAt ?: 0 else 0)
        rules.value = (listOf(rule) + rules.value.filter { it.embedHost != parent }).take(100)
        persist()
    }

    /** Static extraction found nothing: after two misses this host goes straight to the sniffer. */
    fun recordStaticFail(embedHost: String) = synchronized(lock) {
        if (!::sp.isInitialized) return@synchronized
        val parent = Site.registrable(embedHost.lowercase().trim())
        if (parent.isEmpty()) return@synchronized
        val existing = rules.value.firstOrNull { it.embedHost == parent }
        val rule = (existing ?: LearnedRule(parent, "", "", "")).copy(
            staticFails = (existing?.staticFails ?: 0) + 1,
            lastStaticFailAt = System.currentTimeMillis(), lastUsedAt = System.currentTimeMillis())
        rules.value = (listOf(rule) + rules.value.filter { it.embedHost != parent }).take(100)
        persist()
    }

    /** Endpoint-pattern feedback: resolved a new video directly, or fell back to the sniffer. */
    fun recordEndpointResult(embedHost: String, ok: Boolean) = synchronized(lock) {
        if (!::sp.isInitialized || embedHost.isEmpty()) return@synchronized
        val parent = Site.registrable(embedHost.lowercase().trim())
        val existing = rules.value.firstOrNull { it.embedHost == parent } ?: return@synchronized
        if (!existing.hasEndpoint()) return@synchronized
        val rule = existing.copy(
            endpointSuccess = existing.endpointSuccess + if (ok) 1 else 0,
            // Success proves the pattern works now: forget earlier failures outright.
            endpointFailures = if (ok) 0 else existing.endpointFailures + 1,
            lastEndpointFailAt = if (ok) 0 else System.currentTimeMillis(),
            lastUsedAt = System.currentTimeMillis())
        rules.value = (listOf(rule) + rules.value.filter { it.embedHost != parent }).take(100)
        persist()
    }

    /** Playback feedback from the native player: READY confirms the rule, a give-up error demotes it. */
    fun recordPlayback(embedHost: String, ok: Boolean) = synchronized(lock) {
        if (!::sp.isInitialized || embedHost.isEmpty()) return@synchronized
        val parent = Site.registrable(embedHost.lowercase().trim())
        val existing = rules.value.firstOrNull { it.embedHost == parent } ?: return@synchronized
        val rule = existing.copy(
            playSuccess = existing.playSuccess + if (ok) 1 else 0,
            playFailures = existing.playFailures + if (ok) 0 else 1,
            lastUsedAt = System.currentTimeMillis())
        rules.value = (listOf(rule) + rules.value.filter { it.embedHost != parent }).take(100)
        persist()
    }

    fun forget(embedHost: String) = synchronized(lock) {
        if (!::sp.isInitialized) return@synchronized
        val parent = Site.registrable(embedHost.lowercase().trim())
        rules.value = rules.value.filter { it.embedHost != embedHost && it.embedHost != parent }
        persist()
    }

    fun clearAll() = synchronized(lock) {
        if (!::sp.isInitialized) return@synchronized
        rules.value = emptyList()
        sp.edit().clear().apply()
    }
}

object EmbedBridge {
    private const val MAX_FETCH_BYTES = 2 * 1024 * 1024   // 2 MiB hard cap, as nocturne

    private val ogVideoRegex = Regex("""<meta\b[^>]*property\s*=\s*["']og:video(?::secure_url|:url)?["'][^>]*content\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val ogVideoReversedRegex = Regex("""<meta\b[^>]*content\s*=\s*["']([^"']+)["'][^>]*property\s*=\s*["']og:video(?::secure_url|:url)?["']""", RegexOption.IGNORE_CASE)
    private val mediaTagSrcRegex = Regex("""<(?:video|source)\b[^>]*\bsrc\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val jsonStreamFieldRegex = Regex(""""(?:file|src|url|hls|hlsUrl|stream|streamUrl|stream_url|contentUrl|playbackUrl|playback|manifest|manifestUrl|playlist|link|source|master)"\s*:\s*"(https?:\\?/\\?/[^"']+)"""", RegexOption.IGNORE_CASE)
    private val rawMediaUrlRegex = Regex("""(?:https:)?//[^\s"'<>\\)]+?\.(?:m3u8|m3u|mpd|mp4|m4v|mov|webm|mkv|flv|ogv|3gp|ts|m2ts|mp3|m4a)(?:\?[^\s"'<>\\)]*)?""", RegexOption.IGNORE_CASE)
    // Stream URL hidden percent-encoded (https%3A%2F%2Fcdn...%2Fmaster.m3u8) in JSON/JS.
    private val encodedMediaUrlRegex = Regex("""https%3A%2F%2F[^\s"'<>\\)]+""", RegexOption.IGNORE_CASE)
    // Base64 blob that may decode to a stream URL (atob('aHR0cHM6Ly9...')).
    private val base64BlobRegex = Regex("""["']([A-Za-z0-9+/]{24,}={0,2})["']""")
    private val dataAttrStreamRegex = Regex("""\bdata-(?:src|file|hls|url|stream)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val jsUnquotedStreamFieldRegex = Regex("""\b(?:file|src|hls|hlsUrl|streamUrl|manifest|playlist)\s*:\s*["'](https?:\\?/\\?/[^"']+)["']""", RegexOption.IGNORE_CASE)
    private val anyHttpsUrlRegex = Regex("""https://[^\s"'<>\\)]+""", RegexOption.IGNORE_CASE)
    // Endpoint JSON often returns a relative stream path ("/hls/<id>/master.m3u8") instead of a full URL.
    private val jsonRelativeStreamFieldRegex = Regex("""(?:file|src|url|hls|hlsUrl|stream|streamUrl|stream_url|contentUrl|playbackUrl|playback|manifest|manifestUrl|playlist|link|source|master)["']?\s*:\s*["']((?:https?:)?//[^"']+|/[^"']+|[A-Za-z0-9._~-]+(?:/[A-Za-z0-9._~!$&'()*+,;=:@%-]+)+\.(?:m3u8|m3u|mpd|mp4|webm|mkv)(?:\?[^"']*)?)["']""", RegexOption.IGNORE_CASE)
    private val relativeMediaUrlRegex = Regex("""["'](/[^"'\s]+?\.(?:m3u8|m3u|mpd|mp4|m4v|mov|webm|mkv|flv|ogv|3gp|ts|m2ts|mp3|m4a)(?:\?[^"'\s]*)?)["']""", RegexOption.IGNORE_CASE)

    private const val MAX_CANDIDATES_SCANNED = 400    // per extraction, across all patterns
    private const val MAX_MATCHES_PER_PATTERN = 200
    private const val MAX_PATH_HINT = 512

    /** Raw (still percent-encoded) path of a URL, lowercased; query and fragment never leak into it. */
    private fun pathOf(url: String): String =
        runCatching { URI(url).rawPath.orEmpty() }.getOrDefault(
            url.substringBefore('#').substringBefore('?')
                .substringAfter("://", "").substringAfter('/', "").let { if (it.isEmpty()) "" else "/$it" }
        ).lowercase()

    /**
     * Playable format by path only — a ".m3u8" in the query string classifies
     * nothing. Covers fake-extension manifests: the real extension buried
     * mid-name (master.m3u8.jpg, manifest.mpd.txt) and manifest-named files
     * with a fake extension under an hls/dash path (…/hls/master.txt).
     * Segment files (.ts/.m4s) are whole-file formats here; the sniffer
     * still rejects them individually (see classifyPlayableRequestUrl).
     */
    private fun formatByPath(url: String): String? {
        val path = pathOf(url)
        val name = path.substringAfterLast('/')
        return when {
            name.endsWith(".m3u8") || name.endsWith(".m3u") || name.contains(".m3u8.") -> "HLS"
            name.endsWith(".mpd") || name.contains(".mpd.") -> "DASH"
            name.endsWith(".mp4") || name.endsWith(".m4v") || name.endsWith(".mov") ||
                name.endsWith(".3gp") -> "MP4"
            name.endsWith(".webm") || name.endsWith(".ogv") -> "WEBM"
            name.endsWith(".mkv") -> "MKV"
            name.endsWith(".flv") -> "FLV"
            name.endsWith(".ts") || name.endsWith(".m2ts") || name.endsWith(".mts") -> "TS"
            name.endsWith(".mp3") -> "MP3"
            name.endsWith(".m4a") || name.endsWith(".aac") -> "M4A"
            // Fake-extension manifest: master/playlist/manifest/index/chunklist
            // with a non-media extension, only under a streaming path.
            MANIFEST_NAME.matches(name) && (path.contains("/hls/") || path.contains("/dash/") ||
                path.contains("/stream") || path.contains("/live/") || path.contains("/vod/")) ->
                if (path.contains("/dash/")) "DASH" else "HLS"
            else -> null
        }
    }
    private val MANIFEST_NAME = Regex(
        """(master|playlist|manifest|index|chunklist|media|variant|main|live)\.(txt|json|xml|html|htm|jpg|jpeg|png|gif|webp|css|js|bin|dat)""")

    private val KEEP_SEGMENTS = setOf(
        "hls", "dash", "video", "videos", "stream", "streams", "embed", "player", "playlist",
        "master", "index", "manifest", "movie", "media", "live", "vod", "audio", "subtitle",
        "subtitles", "chunklist", "segment", "segments", "init", "file", "files", "watch",
        "source", "content", "public", "static", "assets", "cdn", "api", "v1", "v2",
    )
    private val QUALITY_SEGMENT = Regex("""(?i)(\d{3,4}p|4k|8k|hd|sd|uhd|fhd|h264|h265|hevc|avc1|vp9|av1|aac|mp4a|opus)""")

    /**
     * Generalizes a stream path for the learned rule: id/token-like segments become "*" (keeping a
     * media extension: "a1b2c3d4.m3u8" -> "*.m3u8"), so rules match future signed URLs without
     * storing any of them. Short tokens count too — a 6+ character letter/digit mix, a mixed-case
     * run, a hex run, a UUID, a pure number of 3+ digits — while dictionary, quality and codec
     * segments ("master", "720p", "h264") stay. The hint is never truncated mid-path (a cut hint
     * can never match again); an over-long path yields no hint at all.
     */
    fun generalizePath(path: String): String {
        if (path.isEmpty()) return ""
        val generalized = path.split('/').joinToString("/") { seg -> generalizeSegment(seg) }
        return if (generalized.length > MAX_PATH_HINT) "" else generalized
    }

    private fun generalizeSegment(seg: String): String {
        if (seg.isEmpty()) return seg
        val dot = seg.lastIndexOf('.')
        val stem = if (dot > 0) seg.substring(0, dot) else seg
        val ext = if (dot > 0) seg.substring(dot) else ""
        val keepExt = ext.length in 2..6 && ext.drop(1).all { it.isLetterOrDigit() }
        val probe = if (keepExt) stem else seg
        return if (isTokenLike(probe)) "*" + if (keepExt) ext.lowercase() else "" else seg
    }

    private fun isTokenLike(s: String): Boolean {
        val lower = s.lowercase()
        if (lower in KEEP_SEGMENTS || QUALITY_SEGMENT.matches(s)) return false
        if (s.contains('=') || s.contains('%')) return true          // signed params embedded in the path
        if (s.all { it.isDigit() }) return s.length >= 3
        val alnum = s.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '~' }
        if (!alnum) return s.length >= 12                            // punctuation soup: assume token
        val hasDigit = s.any { it.isDigit() }
        val hasLower = s.any { it.isLowerCase() }
        val hasUpper = s.any { it.isUpperCase() }
        val hex = s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        return when {
            s.length >= 16 && hasDigit && (hasLower || hasUpper) -> true
            hex && s.length >= 8 && hasDigit && (hasLower || hasUpper) -> true
            s.length >= 6 && hasDigit && (hasLower || hasUpper) -> true   // short id/token, e.g. a1b2c3, ep12x9
            s.length >= 8 && hasLower && hasUpper -> true                 // mixed-case random run
            (s.contains('-') || s.contains('_')) && s.length >= 12 && hasDigit -> true
            else -> false
        }
    }

    private fun pathMatchesHint(url: String, hint: String): Boolean {
        if (hint.length < 4) return false
        val path = runCatching { URI(url).rawPath.orEmpty() }.getOrDefault("")
        val a = generalizePath(path).split('/'); val b = hint.split('/')
        if (a.size != b.size) return false
        return a.indices.all {
            b[it] == "*" || a[it].equals(b[it], ignoreCase = true) ||
                (b[it].startsWith("*.") && a[it].lowercase().endsWith(b[it].lowercase().substring(1)))
        }
    }

    fun hostOf(url: String): String =
        (EmbedInput.validate(url.trim()) as? EmbedInput.Result.Ok)?.host
            ?: runCatching { URI(url.trim()).host?.lowercase()?.trimEnd('.').orEmpty() }.getOrDefault("")

    /**
     * Classifies an intercepted WebView request URL as a playable stream, by path extension
     * only (a ".m3u8" appearing in the query or fragment classifies nothing). Rejects trackers,
     * unsafe/private hosts and individual media chunks (.ts/.m4s/.aac/.vtt) — only playlists
     * and whole files are captured. (Nocturne's classifyPlayableRequestUrl, Lumia blocklists.)
     */
    fun classifyPlayableRequestUrl(rawUrl: String): ExtractedStream? {
        val cleaned = rawUrl.trim()
        val ok = EmbedInput.validate(cleaned) as? EmbedInput.Result.Ok ?: return null
        val host = ok.host
        if (host.isEmpty() || TrackerBlocklist.isBlocked(host)) return null
        val path = pathOf(ok.url)
        if (path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".aac") || path.endsWith(".vtt")) return null
        val format = formatByPath(ok.url) ?: return null
        return ExtractedStream(ok.url, format, "Sandbox Sniffer", host)
    }

    // ---- Subtitle capture
    //
    // Embed players usually fetch side-loaded captions (.vtt/.srt/.ass) separately from the
    // stream; without capturing them the native player plays the video subtitle-less. The
    // sniffer captures every distinct subtitle file the page requests (languages and server
    // changes included), static/endpoint scans pick up subtitle URLs in the page/JSON, and
    // the handoff side-loads them in the native player (shielded fetch, charset-decoded).

    private val SUBTITLE_EXTS = setOf("vtt", "srt", "ass", "ssa", "ttml", "dfxp")
    private val LANG_NAMES = mapOf(
        "english" to "en", "eng" to "en", "hindi" to "hi", "hin" to "hi", "japanese" to "ja",
        "jpn" to "ja", "korean" to "ko", "kor" to "ko", "spanish" to "es", "spa" to "es",
        "french" to "fr", "fra" to "fr", "german" to "de", "deu" to "de", "arabic" to "ar",
        "ara" to "ar", "portuguese" to "pt", "por" to "pt", "russian" to "ru", "rus" to "ru",
        "chinese" to "zh", "zho" to "zh", "tamil" to "ta", "telugu" to "te", "bengali" to "bn",
        "urdu" to "ur", "indonesian" to "id", "thai" to "th", "vietnamese" to "vi",
    )
    private val LANG_CODES = setOf("en", "hi", "ja", "ko", "es", "fr", "de", "ar", "pt", "ru",
        "zh", "ta", "te", "bn", "ur", "id", "th", "vi", "it", "nl", "tr", "fa", "ms", "tl")

    /** Classifies an intercepted request URL as a subtitle file, by path extension only. */
    fun classifySubtitleRequestUrl(rawUrl: String): CapturedSubtitle? {
        val ok = EmbedInput.validate(rawUrl.trim()) as? EmbedInput.Result.Ok ?: return null
        if (ok.host.isEmpty() || TrackerBlocklist.isBlocked(ok.host)) return null
        val ext = pathOf(ok.url).substringAfterLast('.', "")
        if (ext !in SUBTITLE_EXTS) return null
        return subtitleOf(ok.url, ok.host, ext)
    }

    private fun subtitleOf(url: String, host: String, ext: String): CapturedSubtitle {
        val uri = runCatching { URI(url) }.getOrNull()
        val segments = uri?.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
        val fileStem = segments.lastOrNull().orEmpty().substringBeforeLast('.')
        val decodedStem = runCatching { java.net.URLDecoder.decode(fileStem, "UTF-8") }.getOrDefault(fileStem)
        // language: ?lang= / ?language= first, then a lang token in the path or file name
        var lang: String? = null
        uri?.rawQuery.orEmpty().split('&').forEach { pair ->
            val eq = pair.indexOf('=')
            if (eq > 0 && pair.substring(0, eq).lowercase() in setOf("lang", "language", "locale")) {
                val v = pair.substring(eq + 1).lowercase().substringBefore('-').substringBefore('_')
                lang = LANG_NAMES[v] ?: v.takeIf { it in LANG_CODES }
            }
        }
        if (lang == null) {
            val tokens = (segments.dropLast(1) + decodedStem.split('.', '-', '_', ' '))
                .map { it.lowercase() }
            lang = tokens.firstNotNullOfOrNull { LANG_NAMES[it] ?: it.takeIf { t -> t in LANG_CODES } }
        }
        val generic = setOf("subtitle", "subtitles", "subs", "caption", "captions", "track",
            "index", "default", "file", "stream", "")
        val label = when {
            decodedStem.lowercase() !in generic && decodedStem.isNotBlank() ->
                decodedStem.replace('_', ' ').replace('-', ' ').trim().take(40)
            lang != null -> lang.uppercase() + " subtitles"
            else -> "Subtitles ($host)"
        }
        return CapturedSubtitle(url, label, lang, ext, host)
    }

    private val rawSubtitleUrlRegex = Regex(
        """https://[^\s"'<>\\)]+?\.(?:vtt|srt|ass|ssa|ttml|dfxp)(?:\?[^\s"'<>\\)]*)?""", RegexOption.IGNORE_CASE)
    private val relativeSubtitleUrlRegex = Regex(
        """["'](/[^"'\s]+?\.(?:vtt|srt|ass|ssa|ttml|dfxp)(?:\?[^"'\s]*)?)["']""", RegexOption.IGNORE_CASE)

    /** Subtitle URLs exposed in a fetched page/endpoint body, deduped by host+path, capped. */
    private fun scanForSubtitles(rawBody: String, baseUrl: String): List<CapturedSubtitle> {
        val body = unescapeJsonAndHtml(rawBody)
        val found = LinkedHashMap<String, CapturedSubtitle>()
        fun add(raw: String) {
            if (found.size >= SniffCapture.MAX_CAPTURED) return
            val resolved = resolveAndCleanCandidate(raw, baseUrl) ?: return
            val sub = classifySubtitleRequestUrl(resolved) ?: return
            found.putIfAbsent(SniffCapture.key(sub.url), sub)
        }
        rawSubtitleUrlRegex.findAll(body).take(MAX_MATCHES_PER_PATTERN).forEach { add(it.value) }
        relativeSubtitleUrlRegex.findAll(body).take(MAX_MATCHES_PER_PATTERN).forEach { add(it.groupValues[1]) }
        return found.values.toList()
    }

    // ---- Learned endpoint pattern (adaptive learning)
    //
    // While sniffing, the page usually calls its own resolver first, e.g.
    //   page:     https://player.example.com/e/abc123xyz
    //   resolver: https://player.example.com/api/source/abc123xyz
    //   stream:   https://cdn.example.net/hls/abc123xyz/master.m3u8?sig=...
    // Learning that resolver as https://player.example.com/api/source/{id} lets the next video
    // on the host resolve directly (one shielded GET, stream into the native player) with the
    // sniffer only as fallback. A template is learned only when the video id is the sole
    // variable part: any other token-like segment/query value (signed, session) rejects it,
    // so a stored template never carries a credential or a signed URL.

    private val ID_MARKERS = setOf("e", "embed", "v", "video", "videos", "watch", "player", "play", "file", "stream")
    private val ID_QUERY_KEYS = setOf("v", "id", "video", "video_id", "videoid", "embed", "file", "src", "media", "media_id")
    private val ENDPOINT_SEGMENTS = setOf(
        "api", "ajax", "source", "sources", "stream", "streams", "playlist", "manifest", "player",
        "embed", "video", "videos", "media", "hls", "dash", "get", "link", "links", "resolve",
        "resolver", "file", "files", "play", "watch", "json", "config", "info", "data", "detail", "details",
    )
    private val ENDPOINT_REJECT_SEGMENTS = setOf(
        "subtitle", "subtitles", "caption", "captions", "thumb", "thumbnail", "poster", "image",
        "images", "analytics", "log", "logs", "ping", "beacon", "track", "tracking", "ads", "ad",
        "comment", "comments", "chat",
    )
    private val STATIC_EXTENSIONS = setOf(
        "js", "css", "png", "jpg", "jpeg", "gif", "svg", "webp", "ico", "woff", "woff2", "ttf",
        "map", "vtt", "srt", "ass",
    )
    private val TOKEN_QUERY_KEYS = setOf(
        "token", "sig", "signature", "expires", "expire", "auth", "key", "hash", "session",
        "cookie", "password", "secret", "access_token",
    )
    private const val MAX_ENDPOINT_TEMPLATE = 512

    private fun validEmbedId(raw: String, markerContext: Boolean): String? {
        val id = raw.substringBefore('.')
        if (id.length !in 3..128) return null
        if (!id.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
        val lower = id.lowercase()
        if (lower in KEEP_SEGMENTS || lower in ENDPOINT_SEGMENTS || lower in ENDPOINT_REJECT_SEGMENTS) return null
        if (QUALITY_SEGMENT.matches(id)) return null
        return if (markerContext || isTokenLike(id) || (id.all { it.isDigit() } && id.length >= 4)) id else null
    }

    /** The video id in an embed page URL: after /e/, /embed/, /v/…, an id-ish query value, else the last token-like segment. */
    fun embedIdOf(pageUrl: String): String? {
        val ok = EmbedInput.validate(pageUrl.trim()) as? EmbedInput.Result.Ok ?: return null
        val uri = runCatching { URI(ok.url) }.getOrNull() ?: return null
        val segments = uri.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
        for (i in 0 until segments.size - 1) {
            if (segments[i].lowercase() in ID_MARKERS)
                validEmbedId(segments[i + 1], markerContext = true)?.let { return it }
        }
        uri.rawQuery.orEmpty().split('&').forEach { pair ->
            val eq = pair.indexOf('=')
            if (eq > 0 && pair.substring(0, eq).lowercase() in ID_QUERY_KEYS)
                validEmbedId(pair.substring(eq + 1), markerContext = true)?.let { return it }
        }
        return segments.asReversed().firstNotNullOfOrNull { validEmbedId(it, markerContext = false) }
    }

    /**
     * Page-derived variables a resolver may carry, as placeholders tied to where they sit in
     * the page URL: {p2} = path segment 2, {q:v} = query value v. Positional placeholders
     * are what make multi-part embeds learnable at all — /embed/tv/95479/1/1 resolving via
     * /streams/tv/95479/1/1 needs three variables (show/season/episode), and the old
     * single-{id} learner rejected every such resolver (the other numbers looked like
     * signed segments), so those hosts fell back to sniffing forever.
     */
    private fun pageVariables(pageUrl: String): Map<String, List<String>> {
        val ok = EmbedInput.validate(pageUrl.trim()) as? EmbedInput.Result.Ok ?: return emptyMap()
        val uri = runCatching { URI(ok.url) }.getOrNull() ?: return emptyMap()
        // value -> placeholders in page order: /tv/95479/1/1 has season==episode==1, and
        // the resolver's two 1s must map to p3 then p4, not both to p3.
        val vars = LinkedHashMap<String, MutableList<String>>()
        val segments = uri.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
        segments.forEachIndexed { i, seg ->
            val lower = seg.lowercase().substringBefore('.')
            val structural = lower in ID_MARKERS || lower in KEEP_SEGMENTS ||
                lower in setOf("tv", "movie", "movies", "series", "show", "shows", "anime", "episode", "season") ||
                lower in ENDPOINT_SEGMENTS || lower in ENDPOINT_REJECT_SEGMENTS ||
                QUALITY_SEGMENT.matches(seg) || seg.substringAfterLast('.', "").lowercase() in STATIC_EXTENSIONS
            if (!structural && seg.length in 1..128 &&
                seg.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' || it == '~' })
                vars.getOrPut(seg) { mutableListOf() } += "{p$i}"
        }
        uri.rawQuery.orEmpty().split('&').forEach { pair ->
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val key = pair.substring(0, eq); val value = pair.substring(eq + 1)
                if (key.lowercase() !in TOKEN_QUERY_KEYS && value.length in 1..128 &&
                    value.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' || it == '~' })
                    vars.getOrPut(value) { mutableListOf() } += "{q:$key}"
            }
        }
        return vars
    }

    /**
     * Generalizes a sniffed resolver request into an endpoint template for [pageUrl], or null
     * when the request is not a GET resolver call whose every variable part comes from the
     * page URL itself. The resolver may live on another host (many players resolve through a
     * separate API domain — requiring same-site meant those never learned); it is still
     * https/public/non-tracker validated, carries no token query, and every token-like part
     * that is not a page variable rejects it, so a stored template never carries a
     * credential or a signed URL. Pure: called on the WebView intercept thread.
     */
    fun endpointTemplateFor(
        pageUrl: String, requestUrl: String, method: String = "GET",
        headers: Map<String, String> = emptyMap(),
    ): String? {
        if (!method.equals("GET", ignoreCase = true)) return null
        val page = EmbedInput.validate(pageUrl.trim()) as? EmbedInput.Result.Ok ?: return null
        val req = EmbedInput.validate(requestUrl.trim()) as? EmbedInput.Result.Ok ?: return null
        if (req.url == page.url || TrackerBlocklist.isBlocked(req.host)) return null
        if (formatByPath(req.url) != null) return null   // the stream itself, not its resolver
        val uri = runCatching { URI(req.url) }.getOrNull() ?: return null
        val segments = uri.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        val lowerSegments = segments.map { it.lowercase().substringBefore('.') }
        if (lowerSegments.any { it in ENDPOINT_REJECT_SEGMENTS }) return null
        val ext = segments.last().substringAfterLast('.', "").lowercase()
        if (ext in STATIC_EXTENSIONS) return null
        val accept = headers.entries.firstOrNull { it.key.equals("accept", true) }?.value.orEmpty()
        val xhr = headers.entries.firstOrNull { it.key.equals("x-requested-with", true) }?.value.orEmpty()
        val endpointish = lowerSegments.any { it in ENDPOINT_SEGMENTS } ||
            accept.contains("json", ignoreCase = true) || xhr.equals("XMLHttpRequest", ignoreCase = true)
        if (!endpointish) return null
        val vars = pageVariables(page.url)
        if (vars.isEmpty()) return null
        val id = embedIdOf(page.url)

        var replaced = false
        val usedPlaceholders = HashMap<String, Int>()   // value -> occurrences consumed
        fun nextPlaceholder(value: String): String? {
            val all = vars[value] ?: return null
            val n = usedPlaceholders.getOrDefault(value, 0)
            usedPlaceholders[value] = n + 1
            return all.getOrNull(n) ?: all.last()
        }
        fun generalizePart(part: String): String? {
            nextPlaceholder(part)?.let { replaced = true; return it }
            // glued variable (source-<id>.json, ep-<season>-<episode>): substitute every
            // page variable occurring in the part; what remains must be punctuation /
            // extension only, never another word or token stored verbatim. Longest values
            // first so a short value cannot eat part of a longer one; single-character
            // values only count as whole parts (handled above), never glued.
            var glued = part
            var hit = false
            for ((value, placeholders) in vars.entries.sortedByDescending { it.key.length }) {
                if (value.length >= 2 && glued.contains(value)) {
                    glued = glued.replace(value, placeholders.first()); hit = true
                }
            }
            if (hit) {
                val rest = LearnedRule.ENDPOINT_PLACEHOLDER.replace(glued, "")
                if (rest.any { it.isLetterOrDigit() }) return null
                replaced = true; return glued
            }
            val stem = part.substringBefore('.')
            // Small pure numbers (version, server index, season) are structural, not signed.
            if (stem.all { it.isDigit() } && stem.length <= 3) return part
            if (isTokenLike(stem)) return null   // signed/session/internal-id part: cannot generalize
            return part
        }
        val templateSegments = segments.map { generalizePart(it) ?: return null }
        val query = uri.rawQuery.orEmpty()
        val templateQueryParts = mutableListOf<String>()
        if (query.isNotEmpty()) {
            for (pair in query.split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) return null
                val key = pair.substring(0, eq)
                if (key.lowercase() in TOKEN_QUERY_KEYS) return null
                val value = generalizePart(pair.substring(eq + 1)) ?: return null
                templateQueryParts += "$key=$value"
            }
        }
        if (!replaced) return null
        // Keep the legacy {id} spelling when the only variable is the embed id itself.
        var template = req.origin + "/" + templateSegments.joinToString("/") +
            if (templateQueryParts.isEmpty()) "" else "?" + templateQueryParts.joinToString("&")
        val idPlaceholder = id?.let { vars[it]?.firstOrNull() }
        if (idPlaceholder != null &&
            LearnedRule.ENDPOINT_PLACEHOLDER.findAll(template).all { it.value == idPlaceholder })
            template = template.replace(idPlaceholder, "{id}")
        return template.takeIf { it.length <= MAX_ENDPOINT_TEMPLATE }
    }

    /** Substitutes a new page's variables into a learned template; re-validated https/public. */
    fun instantiateEndpoint(template: String, pageUrl: String): String? {
        if (!LearnedRule.ENDPOINT_PLACEHOLDER.containsMatchIn(template)) return null
        val page = EmbedInput.validate(pageUrl.trim()) as? EmbedInput.Result.Ok ?: return null
        val uri = runCatching { URI(page.url) }.getOrNull() ?: return null
        val segments = uri.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
        val query = uri.rawQuery.orEmpty().split('&').mapNotNull { pair ->
            val eq = pair.indexOf('=')
            if (eq > 0) pair.substring(0, eq) to pair.substring(eq + 1) else null
        }.toMap()
        var missing = false
        val filled = LearnedRule.ENDPOINT_PLACEHOLDER.replace(template) { m ->
            val token = m.groupValues[1]
            val value = when {
                token == "id" -> embedIdOf(page.url)
                token.startsWith("p") -> segments.getOrNull(token.drop(1).toIntOrNull() ?: -1)
                token.startsWith("q:") -> query[token.drop(2)]
                else -> null
            }
            // A substituted value must be a plain segment, never a path/query injection.
            if (value.isNullOrEmpty() || value.length > 128 ||
                !value.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' || it == '~' }) {
                missing = true; m.value
            } else value
        }
        if (missing) return null
        val ok = EmbedInput.validate(filled) as? EmbedInput.Result.Ok ?: return null
        if (TrackerBlocklist.isBlocked(ok.host)) return null
        return ok.url
    }

    /**
     * Direct resolve via the learned endpoint pattern: one shielded GET of the resolver the
     * page itself used last time, with the new video's id substituted. No page load, no JS,
     * no sniffer. Any failure is a plain NoDirectStream/Error so the caller falls back to
     * static extraction / sniffing exactly as before.
     */
    suspend fun resolveViaEndpoint(pageUrl: String, rule: LearnedRule): ExtractionResult =
        withContext(Dispatchers.IO) {
            val page = EmbedInput.validate(pageUrl) as? EmbedInput.Result.Ok
                ?: return@withContext ExtractionResult.Error("Blocked unsafe URL. Only public https:// links are allowed.")
            val endpointUrl = instantiateEndpoint(rule.endpointTemplate, page.url)
                ?: return@withContext ExtractionResult.NoDirectStream(
                    page.url, "Learned endpoint pattern does not match this video link.",
                    endpointMismatch = true)
            val request = Request.Builder().url(endpointUrl)
                .header("Accept", "application/json, text/plain, */*;q=0.8")
                // Many resolvers only answer XHR-shaped calls; the value is generic
                // (no device/session data) and the shield lets exactly this one through.
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", page.url.substringBefore('#'))
                .header("Origin", page.origin)
                .get().build()
            try {
                val call = ShieldedHttp.client(strictEmbed = true).newCall(request)
                call.timeout().timeout(15, TimeUnit.SECONDS)   // fast fail: sniff fallback is waiting
                call.execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext ExtractionResult.NoDirectStream(
                        page.url, "Learned endpoint returned HTTP ${resp.code}.")
                    val contentType = resp.header("Content-Type").orEmpty().lowercase()
                    val finalUrl = resp.request.url.toString()
                    if (isMediaContentType(contentType) || formatByPath(finalUrl) != null) {
                        return@withContext ExtractionResult.Success(page.url, listOf(
                            ExtractedStream(finalUrl, formatFromContentTypeOrUrl(contentType, finalUrl),
                                "Learned Endpoint", resp.request.url.host)))
                    }
                    val body = resp.body ?: return@withContext ExtractionResult.NoDirectStream(
                        page.url, "Learned endpoint returned an empty response.")
                    val rawBody = readUtf8WithCap(body.byteStream(), MAX_FETCH_BYTES)
                    if (rawBody.take(4096).contains("#EXTM3U")) {   // fake-prefix playlists too
                        // the endpoint itself is the playlist
                        return@withContext ExtractionResult.Success(page.url, listOf(
                            ExtractedStream(finalUrl, "HLS", "Learned Endpoint", resp.request.url.host)))
                    }
                    val streams = scanForStreams(rawBody, finalUrl, rule, forcedHint = "Learned Endpoint")
                    if (streams.isEmpty()) ExtractionResult.NoDirectStream(
                        page.url, "Learned endpoint returned no stream.")
                    else ExtractionResult.Success(page.url, streams, scanForSubtitles(rawBody, finalUrl))
                }
            } catch (e: Exception) {
                ExtractionResult.Error(e.message ?: "Learned endpoint could not be reached safely.")
            }
        }

    /** Static extraction: fetch the embed page through the shielded client, scan for stream URLs. */
    suspend fun extractDirectStreams(pageUrl: String, learnedRule: LearnedRule? = null): ExtractionResult =
        withContext(Dispatchers.IO) {
            val page = EmbedInput.validate(pageUrl) as? EmbedInput.Result.Ok
                ?: return@withContext ExtractionResult.Error("Blocked unsafe URL. Only public https:// links are allowed.")

            if (formatByPath(page.url) != null) {
                return@withContext ExtractionResult.Success(page.url,
                    listOf(ExtractedStream(page.url, detectFormat(page.url), "Direct URL", page.host)))
            }

            // Origin carries the port and IPv6 brackets; the Referer never carries a fragment.
            val request = Request.Builder().url(page.url)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Referer", page.url.substringBefore('#'))
                .header("Origin", page.origin)
                .get().build()

            val pair = try {
                val call = ShieldedHttp.client(strictEmbed = true).newCall(request)
                // Overall deadline for connect + every redirect hop + body read, not per-socket.
                call.timeout().timeout(25, TimeUnit.SECONDS)
                call.execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext ExtractionResult.NoDirectStream(
                        page.url, "Server returned HTTP ${resp.code}. Direct stream extraction was declined.")
                    val contentType = resp.header("Content-Type").orEmpty().lowercase()
                    val finalUrl = resp.request.url.toString()
                    if (isMediaContentType(contentType) || formatByPath(finalUrl) != null) {
                        return@withContext ExtractionResult.Success(finalUrl, listOf(
                            ExtractedStream(finalUrl, formatFromContentTypeOrUrl(contentType, finalUrl),
                                "Server Redirect", resp.request.url.host)))
                    }
                    val body = resp.body ?: return@withContext ExtractionResult.NoDirectStream(finalUrl, "Empty response from server.")
                    finalUrl to readUtf8WithCap(body.byteStream(), MAX_FETCH_BYTES)
                }
            } catch (e: Exception) {
                return@withContext ExtractionResult.Error(e.message ?: "Could not reach server safely.")
            }

            val (finalUrl, rawBody) = pair
            val sorted = scanForStreams(rawBody, finalUrl, learnedRule)
            if (sorted.isEmpty()) {
                val reason = if (finalUrl.contains("youtube", ignoreCase = true) || finalUrl.contains("vimeo", ignoreCase = true))
                    "This host wraps video behind dynamic JS/DRM playback. Use the sandboxed sniffer below or paste a direct .m3u8/.mp4 link."
                else "No static .m3u8, .mpd, or .mp4 URLs were exposed in the page HTML. Sniffing via the sandbox below."
                return@withContext ExtractionResult.NoDirectStream(finalUrl, reason)
            }
            ExtractionResult.Success(finalUrl, sorted)
        }

    /**
     * Scans a fetched body (embed page HTML or learned-endpoint JSON) for stream URLs, ranked
     * learned-CDN/format first. Shared by static extraction and endpoint resolve so both judge
     * candidates by exactly the same validation (https, public host, no trackers, explicit
     * media extension or learned-CDN/path-hint match).
     */
    private fun scanForStreams(
        rawBody: String, baseUrl: String, learnedRule: LearnedRule?, forcedHint: String? = null,
    ): List<ExtractedStream> {
            val body = unescapeJsonAndHtml(rawBody)
            val found = LinkedHashMap<String, ExtractedStream>()
            var scanned = 0

            fun addCandidate(raw: String, hint: String) {
                // A hostile page can plant unbounded candidate URLs; scanning is capped overall.
                if (++scanned > MAX_CANDIDATES_SCANNED || found.size >= 50) return
                val resolvedRaw = resolveAndCleanCandidate(raw, baseUrl) ?: return
                val ok = EmbedInput.validate(resolvedRaw) as? EmbedInput.Result.Ok ?: return
                val resolved = ok.url
                if (found.containsKey(resolved)) return
                val host = ok.host
                if (host.isEmpty() || TrackerBlocklist.isBlocked(host)) return
                val isExplicitMediaExt = formatByPath(resolved) != null
                val path = pathOf(resolved)
                val matchesLearnedCdn = learnedRule != null && learnedRule.cdnHostHint.isNotEmpty() &&
                    (Site.registrable(host) == Site.registrable(learnedRule.cdnHostHint) ||
                        (learnedRule.altCdnHint.isNotEmpty() && Site.registrable(host) == Site.registrable(learnedRule.altCdnHint))) &&
                    (isExplicitMediaExt || path.contains("/hls/") || path.endsWith("/hls") ||
                        path.contains("/dash/") || path.endsWith("/dash") ||
                        pathMatchesHint(resolved, learnedRule.pathHint))
                if (!isExplicitMediaExt && !matchesLearnedCdn && hint != "og:video" && hint != "HTML5 <source>") return
                val format = if (isExplicitMediaExt) detectFormat(resolved)
                    else learnedRule?.preferredFormat?.takeIf { matchesLearnedCdn && it.isNotBlank() } ?: detectFormat(resolved)
                found[resolved] = ExtractedStream(resolved, format,
                    forcedHint ?: if (matchesLearnedCdn) "Learned Rule" else hint, host)
            }

            ogVideoRegex.findAll(body).take(MAX_MATCHES_PER_PATTERN).forEach { addCandidate(it.groupValues[1], "og:video") }
            ogVideoReversedRegex.findAll(body).take(MAX_MATCHES_PER_PATTERN).forEach { addCandidate(it.groupValues[1], "og:video") }
            mediaTagSrcRegex.findAll(body).take(MAX_MATCHES_PER_PATTERN).forEach { addCandidate(it.groupValues[1], "HTML5 <source>") }
            dataAttrStreamRegex.findAll(body).take(MAX_MATCHES_PER_PATTERN).forEach { addCandidate(it.groupValues[1], "Embed Attribute") }
            jsonStreamFieldRegex.findAll(body).take(MAX_MATCHES_PER_PATTERN).forEach { addCandidate(it.groupValues[1], "JSON Stream") }
            jsUnquotedStreamFieldRegex.findAll(body).take(MAX_MATCHES_PER_PATTERN).forEach { addCandidate(it.groupValues[1], "JS Stream") }
            rawMediaUrlRegex.findAll(body).take(MAX_MATCHES_PER_PATTERN).forEach { addCandidate(it.value, "Manifest Link") }
            jsonRelativeStreamFieldRegex.findAll(body).take(MAX_MATCHES_PER_PATTERN).forEach { addCandidate(it.groupValues[1], "JSON Stream") }
            relativeMediaUrlRegex.findAll(body).take(MAX_MATCHES_PER_PATTERN).forEach { addCandidate(it.groupValues[1], "Manifest Link") }
            // Percent-encoded stream URL (https%3A%2F%2F…%2Fmaster.m3u8).
            encodedMediaUrlRegex.findAll(body).take(MAX_MATCHES_PER_PATTERN).forEach { m ->
                val decoded = runCatching { java.net.URLDecoder.decode(m.value, "UTF-8") }.getOrNull()
                if (decoded != null && formatByPath(decoded) != null) addCandidate(decoded, "Encoded Stream")
            }
            // Base64-hidden stream URL (atob('…')): decode bounded blobs and
            // keep only ones that are exactly an https media URL.
            base64BlobRegex.findAll(body).take(MAX_MATCHES_PER_PATTERN).forEach { m ->
                val decoded = runCatching {
                    String(java.util.Base64.getDecoder().decode(m.groupValues[1]), Charsets.UTF_8)
                }.getOrNull()
                if (decoded != null && decoded.startsWith("https://") &&
                    decoded.none { it <= ' ' } && formatByPath(decoded) != null)
                    addCandidate(decoded, "Encoded Stream")
            }
            if (learnedRule != null && learnedRule.cdnHostHint.isNotEmpty())
                anyHttpsUrlRegex.findAll(body).take(MAX_MATCHES_PER_PATTERN).forEach { addCandidate(it.value, "Learned CDN") }

            return found.values.sortedWith(
                compareBy<ExtractedStream>(
                    { s ->
                        if (learnedRule == null) 2 else {
                            var score = 2
                            if (learnedRule.cdnHostHint.isNotEmpty() &&
                                (Site.registrable(s.host) == Site.registrable(learnedRule.cdnHostHint) ||
                                    (learnedRule.altCdnHint.isNotEmpty() &&
                                        Site.registrable(s.host) == Site.registrable(learnedRule.altCdnHint)))) score -= 1
                            if (s.formatLabel.equals(learnedRule.preferredFormat, ignoreCase = true)) score -= 1
                            score
                        }
                    },
                    { s -> when (s.formatLabel) { "HLS" -> 0; "DASH" -> 1; "MP4" -> 2; "WEBM" -> 3; else -> 4 } },
                ),
            ).take(12)
    }

    private fun resolveAndCleanCandidate(raw: String, baseUrl: String): String? {
        val cleaned = EmbedInput.decodeEntities(raw.trim()).trimEnd(',', ';', '"', '\'', ')', ']')
        if (cleaned.isEmpty() || cleaned.any { it <= ' ' || it == '\u007F' || it == '\\' }) return null
        val lower = cleaned.lowercase()
        if (lower.startsWith("javascript:") || lower.startsWith("data:") || lower.startsWith("blob:")) return null
        val absolute = when {
            lower.startsWith("https://") -> "https://" + cleaned.substring(8)
            lower.startsWith("http://") -> return null   // https only
            cleaned.startsWith("//") -> "https:$cleaned"
            else -> runCatching { URI(baseUrl).resolve(cleaned).toString() }.getOrNull() ?: return null
        }
        return absolute.takeIf { it.startsWith("https://") }
    }

    private fun unescapeJsonAndHtml(input: String): String = input
        .replace("\\/", "/")
        .replace("\\u0026", "&").replace("\\u0026".uppercase(), "&")
        .replace("\\u003d", "=").replace("\\u003D", "=")
        .replace("\\u003F", "?").replace("\\u003f", "?")
        .replace("\\u0025", "%")
        .replace("\\u002f", "/").replace("\\u002F", "/")
        .replace("\\u003a", ":").replace("\\u003A", ":")
        .replace("&amp;", "&")

    private fun isMediaContentType(contentType: String): Boolean =
        contentType.startsWith("video/") || contentType.startsWith("audio/") ||
            contentType.contains("mpegurl") || contentType.contains("dash+xml") ||
            contentType.contains("matroska") || contentType.contains("mp2t")

    private fun formatFromContentTypeOrUrl(contentType: String, url: String): String = when {
        contentType.contains("mpegurl") -> "HLS"
        contentType.contains("dash+xml") -> "DASH"
        contentType.contains("webm") || contentType.contains("ogg") -> "WEBM"
        contentType.contains("matroska") -> "MKV"
        contentType.contains("mp2t") -> "TS"
        contentType.contains("quicktime") || contentType.contains("mp4") -> "MP4"
        contentType.contains("mpeg") && contentType.startsWith("audio/") -> "MP3"
        else -> detectFormat(url)
    }

    /** Format by path extension only; an extension in the query/fragment does not count. */
    fun detectFormat(url: String): String = formatByPath(url) ?: "MP4"

    private fun readUtf8WithCap(stream: java.io.InputStream, maxBytes: Int): String {
        val buffer = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var total = 0
        while (total < maxBytes) {
            val read = stream.read(buffer, 0, minOf(buffer.size, maxBytes - total))
            if (read <= 0) break
            out.write(buffer, 0, read); total += read
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
