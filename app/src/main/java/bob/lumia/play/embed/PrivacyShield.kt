package bob.lumia.play.embed

import bob.lumia.play.Settings
import bob.lumia.play.player.UriPolicy
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.net.ProtocolException
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Privacy shields ported from nocturne (its core/privacy/NativeZigBridge.kt, Kotlin mirror rules;
 * nocturne's Zig backend was not in the archive as a built .so, so the identical Kotlin rules are
 * what actually ran there too):
 *
 * - Fingerprint masking for native stream requests: a generic User-Agent profile + generic
 *   Accept-Language, and unconditional stripping of cookie / Client-Hints / X-Requested-With /
 *   X-Android-* / device- and session-id headers. Referer/Origin are stripped on generic streams
 *   and only sent for an embed session whose CDN was captured with them (see [StreamHeaderVault]).
 * - SSRF / DNS-rebinding guard for embed traffic: https only, no credentials, no local/private
 *   literal hosts (Lumia's [UriPolicy], stricter than nocturne's), and the resolved addresses of
 *   every embed host must be public before the request goes out.
 * - No cookies, no HTTP cache on the shielded client.
 *
 * alpha6 hardening: redirects are followed manually by [ShieldInterceptor] so every hop is
 * re-validated (OkHttp's built-in follower would happily downgrade to http, land on a private
 * host, and carry Referer/Origin/Authorization across hosts), and strict traffic resolves through
 * [PublicDns], which validates the exact addresses OkHttp is about to dial — a pre-flight lookup
 * cached separately from the connection would leave a DNS-rebinding TOCTOU window.
 *
 * Lumia already had the WebView-side shields (tracker blocklist, private-host blocking in every
 * sub-request, fingerprint noise, WebRTC block, third-party cookies off, clear-on-exit); this
 * file adds the native-request side nocturne had and Lumia did not.
 */
enum class FingerprintProfile(val id: String, val label: String, val userAgent: String, val acceptLanguage: String) {
    FIREFOX_DESKTOP("firefox_desktop", "Generic Desktop (Firefox 128)",
        "Mozilla/5.0 (Windows NT 10.0; rv:128.0) Gecko/20100101 Firefox/128.0", "en-US,en;q=0.5"),
    MINIMAL_MEDIA("minimal_media", "Minimal Streamer", "Mozilla/5.0", "en-US"),
    CHROME_NEUTRAL("chrome_neutral", "Neutral Browser (Chrome 126)",
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36", "en-US,en;q=0.8");

    companion object {
        fun fromId(id: String): FingerprintProfile = entries.firstOrNull { it.id == id } ?: FIREFOX_DESKTOP
        fun current(): FingerprintProfile = fromId(Settings.embedProfile.value)
    }
}

/** Headers cloned from a captured embed session: only what the CDN needs, never cookies/ids. */
data class ScopedStreamHeaders(
    val userAgent: String,
    val acceptLanguage: String,
    val referer: String?,
    val origin: String?,
)

/**
 * In-memory only (never persisted): one embed session's cloned headers, bound to the host the
 * stream was captured on (plus hosts under the same registrable domain — CDN shard hosts — and
 * any extra CDN host explicitly added with [bindHost]). There is deliberately no "active session"
 * fallback: a request to any other host gets generic masking and no Referer/Origin, so cloned
 * headers cannot leak to whatever host a manifest or redirect points at next. [store] replaces
 * the previous session wholesale; [clear] drops it.
 */
object StreamHeaderVault {
    private class Session(
        val capturedHost: String,
        val headers: ScopedStreamHeaders,
        val boundHosts: MutableSet<String>,
    )

    @Volatile private var session: Session? = null

    /**
     * Starts a new session for [streamUrl]'s host, discarding any previous one. The stored
     * Referer is reduced to origin-only (`https://embed.example/`) unless [fullReferer] is set
     * for a CDN known to require the full page path; fragments are always stripped and a
     * non-https / non-public Referer or Origin is dropped rather than cloned.
     */
    @Synchronized
    fun store(streamUrl: String, headers: ScopedStreamHeaders, fullReferer: Boolean = false) {
        val host = hostOf(streamUrl)
        session = if (host == null) null
            else Session(host, sanitize(headers, fullReferer), mutableSetOf(host))
    }

    /** Adds another CDN host (or a URL on it) to the current session's binding; no-op with no session. */
    @Synchronized
    fun bindHost(urlOrHost: String) {
        val s = session ?: return
        hostOf(urlOrHost)?.let { s.boundHosts += it }
    }

    @Synchronized
    fun lookup(url: String): ScopedStreamHeaders? {
        val s = session ?: return null
        val host = hostOf(url) ?: return null
        val bound = s.boundHosts.any { it == host || Site.registrable(it) == Site.registrable(host) }
        return if (bound) s.headers else null
    }

    @Synchronized
    fun clear() { session = null }

    private fun hostOf(urlOrHost: String): String? {
        val input = urlOrHost.trim()
        if (input.isEmpty()) return null
        if (input.contains("://")) {
            (EmbedInput.validate(input) as? EmbedInput.Result.Ok)?.let { return it.host }
            return runCatching { URI(input).host?.lowercase()?.trimEnd('.') }.getOrNull()?.ifEmpty { null }
        }
        val h = input.lowercase().trim('[', ']').trimEnd('.')
        return h.ifEmpty { null }
    }

    private fun sanitize(headers: ScopedStreamHeaders, fullReferer: Boolean): ScopedStreamHeaders {
        val profile = FingerprintProfile.current()
        fun clean(v: String, max: Int) = v.filter { it >= ' ' && it != '\u007F' }.trim().take(max)
        val referer = headers.referer?.trim()?.substringBefore('#')?.let { raw ->
            (EmbedInput.validate(raw) as? EmbedInput.Result.Ok)?.let { ok ->
                if (fullReferer) ok.url.substringBefore('#') else ok.origin + "/"
            }
        }
        val origin = headers.origin?.trim()?.let { raw ->
            (EmbedInput.validate(raw) as? EmbedInput.Result.Ok)?.origin
        }
        return ScopedStreamHeaders(
            userAgent = clean(headers.userAgent, 512).ifBlank { profile.userAgent },
            acceptLanguage = clean(headers.acceptLanguage, 128).ifBlank { profile.acceptLanguage },
            referer = referer,
            origin = origin,
        )
    }
}

object PrivacyShield {
    private val blockedHeaders = setOf(
        "x-requested-with", "x-client-data", "x-forwarded-for", "x-forwarded-host", "x-forwarded-proto",
        "forwarded", "via", "x-real-ip", "true-client-ip", "cf-connecting-ip",
        "cookie", "cookie2", "proxy-authorization",
        "sec-ch-ua", "sec-ch-ua-mobile", "sec-ch-ua-platform", "sec-ch-ua-model",
        "sec-ch-ua-full-version-list", "sec-ch-ua-arch",
        "sec-fetch-site", "sec-fetch-mode", "sec-fetch-dest",
        "dnt", "etag", "if-none-match", "if-modified-since",
        "x-playback-session-id", "x-device-id", "x-android-package", "x-android-cert",
        "device-id", "session-id",
    )

    fun isHeaderBlocked(name: String): Boolean {
        val lower = name.lowercase()
        return lower in blockedHeaders ||
            lower.startsWith("x-google-") || lower.startsWith("x-amzn-") || lower.startsWith("sec-ch-")
    }

    // ---- stats (shown in the embed screen and Settings, like nocturne's shield counters)
    private val headersStripped = AtomicLong(0)
    private val requestsMasked = AtomicLong(0)
    private val blockedUrls = AtomicLong(0)
    fun statsLine(): String =
        "${requestsMasked.get()} requests masked · ${headersStripped.get()} headers stripped · ${blockedUrls.get()} unsafe blocked"

    internal fun recordMasked(stripped: Int) {
        requestsMasked.incrementAndGet()
        if (stripped > 0) headersStripped.addAndGet(stripped.toLong())
    }
    internal fun recordBlocked() { blockedUrls.incrementAndGet() }

    /** https, no credentials, public literal host. (Lumia's EmbedInput/UriPolicy rules.) */
    fun validateRemoteUrl(url: String): Boolean {
        val ok = url.length in 10..8192 && EmbedInput.validate(url) is EmbedInput.Result.Ok
        if (!ok) recordBlocked()
        return ok
    }

    /**
     * Blocking check that [host] resolves only to public addresses. No cache: a cached verdict
     * about a name says nothing about the addresses a later connection would actually use, which
     * is why strict traffic enforces this inside [PublicDns] at connect time instead. Kept for
     * callers that need a pre-flight answer; do not treat it as the enforcement point.
     */
    fun isResolvedAddressSafe(host: String): Boolean =
        runCatching { PublicDns.lookup(host).isNotEmpty() }.getOrDefault(false)
}

/**
 * DNS for strict embed traffic (and public-host probes): returns only public unicast addresses.
 * OkHttp dials exactly the list returned here, so validating it closes the rebinding window
 * between a separate check and the connection. Any non-public address in the answer (private,
 * loopback, link-local, CGNAT, ULA, multicast, reserved, mapped/embedded forms — the full
 * [UriPolicy] table) or an empty answer fails the lookup closed.
 */
object PublicDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        var host = hostname.trim().lowercase()
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length - 1)
        if (host.endsWith(".")) host = host.dropLast(1)
        if (host.isEmpty() || host.contains('%')) throw blocked(hostname)
        UriPolicy.parseIpv4(host)?.let { v4 ->
            if (UriPolicy.isLocalV4(v4)) throw blocked(hostname)
            return listOf(InetAddress.getByAddress(byteArrayOf(
                (v4 shr 24).toByte(), (v4 shr 16).toByte(), (v4 shr 8).toByte(), v4.toByte())))
        }
        if (host.contains(':')) {
            val bytes = UriPolicy.parseIpv6(host) ?: throw blocked(hostname)
            if (UriPolicy.isLocalV6Bytes(bytes)) throw blocked(hostname)
            return listOf(InetAddress.getByAddress(bytes))
        }
        if (UriPolicy.isLocalHost(host)) throw blocked(hostname)
        val addresses = InetAddress.getAllByName(host)?.toList().orEmpty()
        if (addresses.isEmpty()) throw UnknownHostException("No addresses for $hostname")
        if (addresses.any { UriPolicy.isLocalAddress(it.address) }) throw blocked(hostname)
        return addresses.distinctBy { it.hostAddress }
    }

    private fun blocked(hostname: String): UnknownHostException {
        PrivacyShield.recordBlocked()
        return UnknownHostException("Blocked non-public address for $hostname")
    }
}

/**
 * OkHttp interceptor applying the shield, following redirects manually so every hop is judged
 * before it is dialled (the clients built by [ShieldedHttp] have followRedirects off).
 *
 * [strictEmbed] (embed-resolved playback + embed page fetch): https only on every hop, public
 * literal host, tracker blocklist on manifest/segment hosts, DNS via [PublicDns], cloned embed
 * headers only for hosts bound in [StreamHeaderVault]. [probe] (StreamType detection of a URL
 * the user pasted): masking always on, no https->http downgrade, and no redirect onto a
 * local/private host unless the user themselves started on one. Non-strict, non-probe (a stream
 * URL the user pasted): masking only — http and LAN hosts the user chose keep working.
 *
 * On any cross-host hop or scheme downgrade, Referer/Origin/Authorization/Cookie are stripped,
 * in every mode: cloned or caller-set headers never leak to a host they were not meant for.
 */
class ShieldInterceptor(
    private val strictEmbed: Boolean,
    private val probe: Boolean = false,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        var current = prepare(chain.request(), allowRefererOrigin = true)
        val initialLocal = UriPolicy.isLocalHost(current.url.host)
        var hops = 0
        while (true) {
            val response = chain.proceed(current)
            val location = response.header("Location")?.trim()
            if (response.code !in REDIRECT_CODES || location.isNullOrEmpty()) return response
            if (hops >= MAX_REDIRECTS) {
                response.close()
                throw ProtocolException("Too many redirects")
            }
            var nextUrl = current.url.resolve(location)
            if (nextUrl == null) {
                response.close()
                throw IOException("Unresolvable redirect Location")
            }
            if (nextUrl.username.isNotEmpty() || nextUrl.password.isNotEmpty()) {
                nextUrl = nextUrl.newBuilder().username("").password("").build()
            }
            val crossHost = !nextUrl.host.equals(current.url.host, ignoreCase = true)
            val downgrade = current.url.scheme == "https" && nextUrl.scheme == "http"
            if (probe && !strictEmbed) {
                val blockedHop = downgrade || (!initialLocal && UriPolicy.isLocalHost(nextUrl.host))
                if (blockedHop) {
                    response.close()
                    PrivacyShield.recordBlocked()
                    throw IOException("Blocked redirect to a downgraded or private destination")
                }
            }
            val next = current.newBuilder().url(nextUrl)
            when (response.code) {
                303 -> if (current.method != "HEAD") next.method("GET", null).dropBodyHeaders()
                301, 302 -> if (current.method == "POST") next.method("GET", null).dropBodyHeaders()
                307, 308 -> if (current.body?.isOneShot() == true) {
                    response.close()
                    throw ProtocolException("Cannot replay one-shot body across a redirect")
                }
            }
            if (crossHost || downgrade) {
                for (name in SENSITIVE_ON_REDIRECT) next.removeHeader(name)
            }
            response.close()
            // Re-validate + re-mask the hop; a cross-host/downgrade hop never regains Referer/Origin,
            // even if the new host is bound in the vault (fresh segment requests to it still do).
            current = prepare(next.build(), allowRefererOrigin = !(crossHost || downgrade))
            hops++
        }
    }

    private fun Request.Builder.dropBodyHeaders(): Request.Builder =
        removeHeader("Content-Type").removeHeader("Content-Length").removeHeader("Transfer-Encoding")

    /** Validates one hop and applies masking / scoped headers to it. */
    private fun prepare(original: Request, allowRefererOrigin: Boolean): Request {
        val url = original.url
        if (strictEmbed) {
            if (!PrivacyShield.validateRemoteUrl(url.toString())) {
                throw IOException("Blocked unsafe or non-HTTPS embed URL")
            }
            if (Settings.embedBlockTrackers.value && TrackerBlocklist.isBlocked(url.host)) {
                PrivacyShield.recordBlocked()
                throw IOException("Blocked tracker host")
            }
        } else if (url.scheme != "http" && url.scheme != "https") {
            throw IOException("Blocked non-HTTP(S) URL")
        }

        val masking = Settings.embedMasking.value
        val scoped = if (strictEmbed) StreamHeaderVault.lookup(url.toString()) else null
        // A caller-set Referer/Origin pointing at the same site as the target (the embed page
        // fetch referring to itself) is not a leak and is kept; anything cross-site is stripped
        // unless the vault supplies its own cloned values for a bound host.
        fun sameSiteHeader(name: String): Boolean {
            if (!strictEmbed || !allowRefererOrigin) return false
            val value = original.header(name) ?: return false
            val h = runCatching { URI(value.substringBefore('#')).host?.lowercase() }.getOrNull() ?: return false
            return Site.registrable(h) == Site.registrable(url.host)
        }
        val keepReferer = scoped != null && allowRefererOrigin || sameSiteHeader("Referer")
        val keepOrigin = scoped != null && allowRefererOrigin || sameSiteHeader("Origin")
        val builder = original.newBuilder()
        var stripped = 0
        for (name in original.headers.names()) {
            val lower = name.lowercase()
            // X-Requested-With: XMLHttpRequest is a generic XHR marker (no device/session
            // data) that learned-endpoint resolvers often require; any other value (e.g. an
            // app package name, the classic WebView leak) is still stripped.
            val genericXhr = lower == "x-requested-with" &&
                original.header(name)?.trim().equals("XMLHttpRequest", ignoreCase = true)
            if ((PrivacyShield.isHeaderBlocked(lower) && !genericXhr) ||
                (lower == "referer" && !keepReferer) ||
                (lower == "origin" && !keepOrigin)
            ) {
                builder.removeHeader(name); stripped++
            }
        }
        // Strict and probe traffic is always masked (never a Dalvik/ExoPlayer UA); generic
        // playback follows the user's masking toggle, except a cloned session UA still applies.
        if (masking || strictEmbed || probe) {
            val profile = FingerprintProfile.current()
            builder.header("User-Agent", scoped?.userAgent ?: profile.userAgent)
            builder.header("Accept-Language", scoped?.acceptLanguage ?: profile.acceptLanguage)
        } else if (scoped != null) {
            builder.header("User-Agent", scoped.userAgent)
        }
        if (scoped != null && allowRefererOrigin) {
            scoped.referer?.takeIf { it.isNotBlank() }?.let { builder.header("Referer", it.substringBefore('#')) }
            scoped.origin?.takeIf { it.isNotBlank() }?.let { builder.header("Origin", it) }
        } else if (keepReferer) {
            original.header("Referer")?.let { builder.header("Referer", it.substringBefore('#')) }
        }
        if (masking || strictEmbed || probe || stripped > 0) PrivacyShield.recordMasked(stripped)
        return builder.build()
    }

    private companion object {
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        val SENSITIVE_ON_REDIRECT = listOf("Referer", "Origin", "Authorization", "Cookie", "Cookie2", "Proxy-Authorization")
        const val MAX_REDIRECTS = 10
    }
}

object ShieldedHttp {
    @Volatile private var strictClient: OkHttpClient? = null
    @Volatile private var maskClient: OkHttpClient? = null
    @Volatile private var probePublicClient: OkHttpClient? = null
    @Volatile private var probeLocalClient: OkHttpClient? = null

    fun client(strictEmbed: Boolean): OkHttpClient {
        (if (strictEmbed) strictClient else maskClient)?.let { return it }
        return synchronized(this) {
            (if (strictEmbed) strictClient else maskClient)?.let { return it }
            val built = build(strictEmbed = strictEmbed, probe = false,
                dns = if (strictEmbed) PublicDns else Dns.SYSTEM)
            if (strictEmbed) strictClient = built else maskClient = built
            built
        }
    }

    /**
     * Client for probing a user-pasted URL (StreamType): masked, manual redirects with no
     * downgrade and no hop onto a private host. A public starting host also resolves through
     * [PublicDns]; a local/LAN starting host the user chose themselves uses system DNS.
     */
    fun probeClient(initialUrl: String): OkHttpClient {
        val host = initialUrl.toHttpUrlOrNull()?.host
        val local = host.isNullOrEmpty() || UriPolicy.isLocalHost(host)
        (if (local) probeLocalClient else probePublicClient)?.let { return it }
        return synchronized(this) {
            (if (local) probeLocalClient else probePublicClient)?.let { return it }
            val built = build(strictEmbed = false, probe = true,
                dns = if (local) Dns.SYSTEM else PublicDns)
            if (local) probeLocalClient = built else probePublicClient = built
            built
        }
    }

    private fun build(strictEmbed: Boolean, probe: Boolean, dns: Dns): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            // ShieldInterceptor follows redirects itself, re-validating every hop.
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .cache(null)
            .cookieJar(CookieJar.NO_COOKIES)
            .dns(dns)
            .addInterceptor(ShieldInterceptor(strictEmbed, probe))
            .build()
}
