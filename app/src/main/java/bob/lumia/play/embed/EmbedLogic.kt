package bob.lumia.play.embed

import bob.lumia.play.player.UriPolicy
import java.net.IDN

/**
 * Embed mode pure parts (unit-tested): input parsing, the tracker blocklist, site comparison and the page
 * controls state. Since alpha6 the embed feature is nocturne's Direct Embed Bridge (see EmbedBridge.kt):
 * streams are extracted/sniffed and handed to the native player; this file stays the shared validation layer.
 */
object EmbedInput {
    sealed class Result {
        data class Ok(val url: String, val host: String, val origin: String) : Result()
        data class Error(val message: String) : Result()
    }

    const val MAX_INPUT = 16 * 1024
    const val MAX_URL = 8192
    private val IFRAME_SRC = Regex("""<iframe\b[^>]*?\bsrc\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>"']+))""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    /** Accepts an https URL or an <iframe ... src="https://..."> tag. */
    fun parse(raw: String): Result {
        val input = raw.trim()
        if (input.isEmpty()) return Result.Error("Paste an https embed link or an <iframe> tag")
        if (input.length > MAX_INPUT) return Result.Error("Too long")
        val src: String = if (input.contains("<iframe", ignoreCase = true)) {
            val m = IFRAME_SRC.find(input) ?: return Result.Error("No src in the <iframe> tag")
            (m.groupValues[1].ifEmpty { m.groupValues[2] }.ifEmpty { m.groupValues[3] })
        } else if (input.startsWith("<")) {
            return Result.Error("Paste an https link or an <iframe> tag")
        } else input
        var url = decodeEntities(src).filterNot { it == '\n' || it == '\r' || it == '\t' }.trim()
        if (url.startsWith("//")) url = "https:$url"
        if (url.length > MAX_URL) return Result.Error("Link too long")
        return validate(url)
    }

    /**
     * Strict https-public-URL validation with canonicalization: the returned [Result.Ok.url] has a
     * lowercased punycode host, WHATWG IPv4 forms (0X7f.1, 08.1, one integer) rewritten to dotted
     * decimal, IPv6 rewritten RFC 5952, and a default :443 dropped — so the address that was
     * checked is the address every later layer (WebView, OkHttp, Media3) dials. Hosts containing
     * '%', '_' or control characters are rejected outright (percent-encoded and underscore hosts
     * parse differently in different layers, which is exactly the gap SSRF checks fall through).
     */
    fun validate(url: String): Result {
        if (url.length > MAX_URL) return Result.Error("Link too long")
        if (url.any { it <= ' ' || it == '\u007F' }) return Result.Error("Not a valid link")
        if (url.contains('\\')) return Result.Error("Not a valid link")   // browsers read '\' as '/'
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0 || !"https".equals(url.substring(0, schemeEnd), ignoreCase = true))
            return Result.Error("Only https embeds are allowed")
        val rest = url.substring(schemeEnd + 3)
        val authEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authEnd)
        val tail = rest.substring(authEnd)   // path/query/fragment, kept verbatim
        if (authority.isEmpty()) return Result.Error("Not a valid link")
        if (authority.contains('@')) return Result.Error("Links with a user name or password are not allowed")
        if (authority.any { it == '%' || it == '_' }) return Result.Error("Not a valid host")

        // Split host / port by hand: java.net.URI leaves host null for exactly the odd forms we must judge ourselves.
        var port = -1
        val rawHost: String
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close < 0) return Result.Error("Not a valid host")
            rawHost = authority.substring(1, close)
            val after = authority.substring(close + 1)
            if (after.isNotEmpty()) {
                if (!after.startsWith(":")) return Result.Error("Not a valid link")
                port = parsePort(after.substring(1)) ?: return Result.Error("Not a valid port")
            }
            if (!rawHost.contains(':')) return Result.Error("Not a valid host")   // brackets are IPv6-only
        } else {
            if (authority.contains('[') || authority.contains(']')) return Result.Error("Not a valid host")
            val colon = authority.indexOf(':')
            if (colon >= 0) {
                if (authority.indexOf(':', colon + 1) >= 0) return Result.Error("Not a valid host")   // unbracketed IPv6
                rawHost = authority.substring(0, colon)
                port = parsePort(authority.substring(colon + 1)) ?: return Result.Error("Not a valid port")
            } else rawHost = authority
        }
        if (rawHost.isEmpty()) return Result.Error("Not a valid link")

        val host: String
        if (rawHost.contains(':')) {
            val bytes = UriPolicy.parseIpv6(rawHost) ?: return Result.Error("Not a valid host")
            if (UriPolicy.isLocalV6Bytes(bytes)) return Result.Error("Local and private addresses are blocked")
            host = UriPolicy.canonicalIpv6(bytes)
        } else {
            var h = rawHost.lowercase()
            if (h.endsWith(".")) h = h.dropLast(1)   // one root dot; a second leaves an empty label below
            if (h.isEmpty() || h.length > 253) return Result.Error("Not a valid host")
            if (UriPolicy.isIpv4Like(h)) {
                // An IPv4 attempt must parse as one (256.1.1.1, 1.2.3.4.5, example.123 are not names).
                val v4 = UriPolicy.parseIpv4(h) ?: return Result.Error("Not a valid host")
                if (UriPolicy.isLocalV4(v4)) return Result.Error("Local and private addresses are blocked")
                host = UriPolicy.canonicalIpv4(v4)
            } else {
                if (!h.contains('.')) return Result.Error("Local and private addresses are blocked")   // single label: mDNS/search domain
                if (h.split('.').any { it.isEmpty() || it.length > 63 || it.startsWith("-") || it.endsWith("-") })
                    return Result.Error("Not a valid host")
                val ascii = runCatching { IDN.toASCII(h) }.getOrNull()?.lowercase() ?: return Result.Error("Not a valid host")
                if (ascii.isEmpty() || ascii.length > 253 ||
                    !ascii.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '.' } ||
                    ascii.split('.').any { it.isEmpty() || it.length > 63 || it.startsWith("-") || it.endsWith("-") })
                    return Result.Error("Not a valid host")
                host = ascii
                if (UriPolicy.isLocalHost(host)) return Result.Error("Local and private addresses are blocked")
            }
        }
        val hostPart = if (host.contains(':')) "[$host]" else host
        val origin = "https://" + hostPart + (if (port != -1 && port != 443) ":$port" else "")
        return Result.Ok(origin + tail, host, origin)
    }

    private fun parsePort(s: String): Int? {
        if (s.isEmpty() || s.length > 5 || !s.all { it in '0'..'9' }) return null
        return s.toIntOrNull()?.takeIf { it in 1..65535 }
    }

    fun decodeEntities(s: String): String {
        if (!s.contains('&')) return s
        return Regex("&(#[xX][0-9a-fA-F]{1,6}|#[0-9]{1,7}|amp|quot|apos|lt|gt);").replace(s) { m ->
            val e = m.groupValues[1]
            when {
                e == "amp" -> "&"; e == "quot" -> "\""; e == "apos" -> "'"; e == "lt" -> "<"; e == "gt" -> ">"
                e.startsWith("#x") || e.startsWith("#X") -> e.substring(2).toIntOrNull(16)?.takeIf { it in 1..0x10FFFF }?.let { String(Character.toChars(it)) } ?: ""
                else -> e.substring(1).toIntOrNull()?.takeIf { it in 1..0x10FFFF }?.let { String(Character.toChars(it)) } ?: ""
            }
        }
    }
}

/** Approximate "same site" (registrable domain) check, enough for first-party decisions in the WebView. */
object Site {
    private val TWO_LEVEL = setOf("co.uk", "org.uk", "ac.uk", "gov.uk", "co.jp", "ne.jp", "or.jp", "co.in", "net.in", "org.in", "com.au",
        "net.au", "org.au", "co.nz", "com.br", "com.mx", "com.tr", "co.kr", "com.cn", "com.tw", "com.sg", "co.za", "com.ar", "co.id", "com.vn")

    fun registrable(hostIn: String): String {
        var h = hostIn.trim().lowercase()
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length - 1)
        if (h.endsWith(".")) h = h.dropLast(1)
        if (h.contains(':')) return UriPolicy.parseIpv6(h)?.let { UriPolicy.canonicalIpv6(it) } ?: h
        UriPolicy.parseIpv4(h)?.let { return UriPolicy.canonicalIpv4(it) }
        val l = h.split('.')
        if (l.size <= 2) return h
        val last2 = l.takeLast(2).joinToString(".")
        return if (last2 in TWO_LEVEL) l.takeLast(3).joinToString(".") else last2
    }

    fun same(a: String, b: String): Boolean = registrable(a) == registrable(b)
}

/**
 * Small built-in tracker / ad host list (our own selection of well-known analytics, ad exchange and pop-under
 * hosts). A host is blocked when it or a parent domain is listed. Blocked requests get an empty response;
 * every other request goes out untouched.
 */
object TrackerBlocklist {
    val HOSTS: Set<String> = setOf(
        // analytics / tag managers
        "google-analytics.com", "googletagmanager.com", "googletagservices.com", "analytics.google.com", "ssl.google-analytics.com",
        "scorecardresearch.com", "quantserve.com", "quantcount.com", "chartbeat.com", "chartbeat.net", "hotjar.com", "hotjar.io",
        "mixpanel.com", "segment.io", "cdn.segment.com", "api.segment.io", "amplitude.com", "heap.io", "heapanalytics.com",
        "fullstory.com", "mouseflow.com", "clarity.ms", "mc.yandex.ru", "mc.yandex.com", "bat.bing.com", "nr-data.net",
        "statcounter.com", "histats.com", "addthis.com", "sharethis.com", "omtrdc.net", "demdex.net", "krxd.net", "bluekai.com",
        "exelator.com", "crwdcntrl.net", "rlcdn.com", "agkn.com", "tapad.com", "everesttech.net", "mathtag.com",
        "connect.facebook.net", "pixel.facebook.com", "an.facebook.com", "analytics.tiktok.com", "ads.tiktok.com", "snap.licdn.com",
        "px.ads.linkedin.com", "ads-twitter.com", "static.ads-twitter.com", "analytics.twitter.com",
        // ad exchanges / networks
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com", "pagead2.googlesyndication.com",
        "adnxs.com", "rubiconproject.com", "pubmatic.com", "openx.net", "casalemedia.com", "criteo.com", "criteo.net",
        "amazon-adsystem.com", "moatads.com", "adsrvr.org", "bidswitch.net", "smartadserver.com", "teads.tv", "taboola.com",
        "outbrain.com", "revcontent.com", "mgid.com", "33across.com", "sharethrough.com", "yieldmo.com", "media.net",
        "advertising.com", "adform.net", "contextweb.com", "lijit.com", "sovrn.com", "indexww.com", "spotxchange.com",
        "springserve.com", "smaato.net", "inmobi.com", "zedo.com", "adroll.com", "serving-sys.com", "flashtalking.com",
        // pop-under / redirect networks common on embed hosts
        "popads.net", "popcash.net", "propellerads.com", "propellerclick.com", "adsterra.com", "adsterratech.com", "exoclick.com",
        "exosrv.com", "juicyads.com", "trafficjunky.net", "trafficjunky.com", "hilltopads.net", "hilltopads.com", "adcash.com",
        "a-ads.com", "onclickads.net", "onclkds.com", "clickadu.com", "realsrv.com", "pushame.com", "richpush.co", "ad-maven.com",
        "admaven.com", "monetag.com", "galaksion.com", "trafficstars.com", "tsyndicate.com", "adspyglass.com", "bebi.com",
        "clickaine.com", "juicyads.me", "plugrush.com", "adxpansion.com", "dtscout.com", "dtscdn.com", "sentry.io", "bugsnag.com",
    )

    fun isBlocked(hostIn: String?): Boolean {
        var h = hostIn?.lowercase()?.trimEnd('.') ?: return false
        if (h.isEmpty()) return false
        while (true) {
            if (h in HOSTS) return true
            val dot = h.indexOf('.')
            if (dot < 0) return false
            h = h.substring(dot + 1)
            if (!h.contains('.')) return false   // stop at the TLD
        }
    }
}

/**
 * One stream the sandbox sniffer captured, with the learning metadata seen alongside it
 * (header mode the CDN asked for, resolver endpoint pattern seen just before it, page it
 * was captured on) so playing any captured card — not just the latest — learns correctly
 * and rebinds the header vault to that stream's host.
 */
data class CapturedStream(
    val stream: ExtractedStream,
    val headerMode: String = "",
    val endpointTemplate: String = "",
    val embedPageUrl: String = "",
)

/**
 * Continuous sniff capture: the sniffer keeps capturing after the first stream, so changing
 * server inside the embed's own player surfaces the new server's HLS/DASH as a fresh card
 * (newest first) instead of being ignored. Pure merge logic, unit-tested:
 * - a genuinely distinct stream (different host or path) is ADDED at the front, capped;
 * - the same host+path with a rotated signed query is REFRESHED in place (fresh token,
 *   same position, no notice) — live playlist reloads must not spam or reorder the list;
 * - an exact repeat URL is a DUPLICATE and changes nothing.
 * Variant/audio sub-playlists are listed too rather than suppressed: a server whose only
 * playlist looks like a variant must never be filtered out (that was the original bug),
 * and the master stays in the list for the user to tap.
 */
/** One subtitle file captured from the embed page (sniffed request or static/endpoint scan). */
data class CapturedSubtitle(
    val url: String,
    val label: String,
    val language: String? = null,
    val ext: String = "vtt",   // vtt / srt / ass / ssa / ttml / dfxp
    val host: String = "",
)

object SniffCapture {
    const val MAX_CAPTURED = 12

    enum class Outcome { ADDED, REFRESHED, DUPLICATE }
    data class Merge(val list: List<CapturedStream>, val outcome: Outcome)

    /** Identity of a stream for dedupe: host + path, query/fragment (signed tokens) ignored. */
    fun key(url: String): String {
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull()
        val host = uri?.host?.lowercase()?.trimEnd('.')
        val path = uri?.rawPath
        if (host.isNullOrEmpty() || path.isNullOrEmpty())
            return url.substringBefore('#').substringBefore('?').lowercase()
        return host + path
    }

    /** Same continuous-capture merge for subtitles: distinct files accumulate (languages,
     *  server changes), exact repeats drop, rotated signed tokens refresh in place. */
    fun mergeSubtitles(existing: List<CapturedSubtitle>, new: CapturedSubtitle): Pair<List<CapturedSubtitle>, Outcome> {
        val k = key(new.url)
        val idx = existing.indexOfFirst { key(it.url) == k }
        if (idx < 0) return (listOf(new) + existing).take(MAX_CAPTURED) to Outcome.ADDED
        if (existing[idx].url == new.url) return existing to Outcome.DUPLICATE
        return existing.toMutableList().also { it[idx] = new } to Outcome.REFRESHED
    }

    fun merge(existing: List<CapturedStream>, new: CapturedStream): Merge {
        val k = key(new.stream.url)
        val idx = existing.indexOfFirst { key(it.stream.url) == k }
        if (idx < 0) return Merge((listOf(new) + existing).take(MAX_CAPTURED), Outcome.ADDED)
        val old = existing[idx]
        if (old.stream.url == new.stream.url) return Merge(existing, Outcome.DUPLICATE)
        val refreshed = new.copy(
            headerMode = new.headerMode.ifEmpty { old.headerMode },
            endpointTemplate = new.endpointTemplate.ifEmpty { old.endpointTemplate },
            embedPageUrl = new.embedPageUrl.ifEmpty { old.embedPageUrl },
        )
        return Merge(existing.toMutableList().also { it[idx] = refreshed }, Outcome.REFRESHED)
    }
}

/** State of the Lumia controls over the page's own <video>. */
object EmbedControlLogic {
    enum class Status { SEARCHING, AVAILABLE, UNAVAILABLE }

    /** What one frame's script last reported. */
    data class FrameState(
        val hasVideo: Boolean,
        val playing: Boolean = false,
        val posSec: Double = 0.0,
        val durSec: Double = -1.0,
        val rate: Double = 1.0,
        val crossOriginFrames: Int = 0,
        val isMain: Boolean = false,
        val seenAtMs: Long = 0,
    )

    const val SEARCH_MS = 6000L
    const val STALE_MS = 4000L

    /** The frame whose video the controls drive: a playing one first, then the longest, then the top frame. */
    fun <K> pick(frames: Map<K, FrameState>): K? =
        frames.entries.filter { it.value.hasVideo }
            .maxWithOrNull(compareBy<Map.Entry<K, FrameState>>({ it.value.playing }, { it.value.durSec }, { it.value.isMain }))?.key

    fun <K> dropStale(frames: Map<K, FrameState>, nowMs: Long): Map<K, FrameState> = frames.filterValues { nowMs - it.seenAtMs <= STALE_MS }

    /**
     * Controls are available once any reachable frame has a <video>. Without a bridge (old WebView) they are
     * unavailable at once; otherwise after [SEARCH_MS] with no video (cross-origin iframe or no HTML5 video).
     * A video that shows up later turns them on again.
     */
    fun status(anyVideo: Boolean, bridge: Boolean, msSinceLoad: Long): Status = when {
        anyVideo -> Status.AVAILABLE
        !bridge -> Status.UNAVAILABLE
        msSinceLoad >= SEARCH_MS -> Status.UNAVAILABLE
        else -> Status.SEARCHING
    }

    /** Seek target in seconds for a relative jump, kept inside the video (0.5 s short of the end). */
    fun seekTarget(posSec: Double, durSec: Double, deltaSec: Double): Double {
        var t = posSec + deltaSec
        if (durSec > 0 && durSec.isFinite()) t = minOf(t, durSec - 0.5)
        return maxOf(0.0, t)
    }

    val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

    /** Script command (JSON) for the page; values are numbers we produce, never page text. */
    fun cmd(kind: String, value: Double? = null): String = when (kind) {
        "seekBy" -> "{\"k\":\"seekBy\",\"s\":" + (value ?: 0.0) + "}"
        "rate" -> "{\"k\":\"rate\",\"r\":" + (value ?: 1.0) + "}"
        else -> "{\"k\":\"" + kind.filter { it.isLetter() } + "\"}"
    }
}
