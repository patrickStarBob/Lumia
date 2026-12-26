package bob.lumia.play.player

import android.content.Context
import android.net.Uri
import java.io.File

/**
 * Validation for URIs that reach the exported PlayerActivity (VIEW intents from other apps, the stream dialog,
 * recents). Allowed: content, file, http, https. A file:// URI is canonicalised (symlinks and "..") and rejected when
 * it points into this app's private storage, so another app can't make us read our own private files.
 */
object UriPolicy {
    val SCHEMES = setOf("content", "file", "http", "https")
    private const val MAX_URI_LEN = 8192

    fun sanitize(ctx: Context, uri: Uri): Uri? {
        val s = uri.toString()
        if (s.length > MAX_URI_LEN) return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme !in SCHEMES) return null
        return when (scheme) {
            "file" -> {
                val path = uri.path ?: return null
                val canon = runCatching { File(path).canonicalPath }.getOrNull() ?: return null
                if (isPrivate(canon, privateRoots(ctx))) null else Uri.fromFile(File(canon))
            }
            "http", "https" -> if (uri.host.isNullOrEmpty()) null else uri
            "content" -> if (uri.authority.isNullOrEmpty() || uri.authority == ctx.packageName + ".fileprovider") null else uri
            else -> null
        }
    }

    fun privateRoots(ctx: Context): List<String> {
        val pkg = ctx.packageName
        val roots = mutableListOf(ctx.applicationInfo.dataDir, "/data/data/$pkg", "/data/user/0/$pkg", "/data/user_de/0/$pkg")
        if (android.os.Build.VERSION.SDK_INT >= 24) runCatching { roots += ctx.createDeviceProtectedStorageContext().dataDir.path }
        return roots.mapNotNull { r -> runCatching { File(r).canonicalPath }.getOrNull() }.distinct()
    }

    /** True when [canonicalPath] is one of [roots] or inside one (also any /data/user/N/<pkg> of another profile). */
    fun isPrivate(canonicalPath: String, roots: List<String>): Boolean {
        for (r in roots) if (canonicalPath == r || canonicalPath.startsWith("$r/")) return true
        val pkg = roots.firstOrNull { it.startsWith("/data/data/") }?.substringAfter("/data/data/")?.substringBefore('/')
        if (pkg != null && Regex("^/data/(user|user_de)/\\d+/" + Regex.escape(pkg) + "(/.*)?$").matches(canonicalPath)) return true
        return false
    }

    // ---- 1.0-alpha5: private / loopback host check (Embed mode). Pure: no DNS lookups.

    private val LOCAL_SUFFIXES = listOf(".localhost", ".local", ".internal", ".lan", ".home.arpa", ".localdomain")

    /**
     * True for hosts that must never be loaded from a pasted embed: loopback, private, link-local, CGNAT,
     * multicast/reserved and unspecified addresses (IPv4 in every form Chromium accepts: dotted, hex, octal,
     * shortened, one integer), IPv6 loopback/ULA/link-local/site-local and IPv4-mapped forms, and local names
     * (localhost, *.local, *.internal ...). A public name that resolves to a private address is not caught here;
     * the embed screen also blocks such literal hosts in every sub-request.
     */
    fun isLocalHost(hostIn: String): Boolean {
        var h = hostIn.trim().lowercase()
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length - 1)
        if (h.endsWith(".")) h = h.dropLast(1)
        if (h.isEmpty()) return true
        // A zone id (%eth0, %25wlan0) only has meaning on this device's own interfaces.
        if (h.contains('%')) return true
        if (h == "localhost" || h == "ip6-localhost" || h == "ip6-loopback" || h == "0") return true
        if (LOCAL_SUFFIXES.any { h.endsWith(it) }) return true
        if (h.contains(':')) return isLocalV6(h)
        val v4 = parseIpv4(h)
        if (v4 != null) return isLocalV4(v4)
        // A bare single label can only resolve via mDNS / a search domain: never a public embed host.
        if (!h.contains('.')) return true
        return false
    }

    /**
     * One WHATWG IPv4 number: hex with a 0x/0X prefix ("0x" alone is 0), octal with a leading 0,
     * decimal otherwise. A leading-zero part containing 8/9 is decimal (browsers' fallback: "08" is
     * eight, "019" is nineteen, while "0177" is octal 127). Null when not a number or > 2^32-1.
     */
    fun parseIpv4Number(p: String): Long? {
        if (p.isEmpty()) return null
        val v = when {
            p.startsWith("0x", ignoreCase = true) ->
                if (p.length == 2) 0L else p.substring(2).takeIf { s -> s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } }?.toLongOrNull(16)
            p.length > 1 && p[0] == '0' && p.all { it in '0'..'7' } -> p.toLongOrNull(8)
            p.all { it in '0'..'9' } -> p.toLongOrNull(10)   // includes the 08/09 decimal fallback
            else -> null
        } ?: return null
        return v.takeIf { it in 0..0xFFFFFFFFL }
    }

    /**
     * WHATWG/Chromium IPv4 parse: 1-4 parts (see [parseIpv4Number]), one trailing dot allowed, the
     * last part fills the remaining bytes. Null when it is not a valid IPv4 literal.
     */
    fun parseIpv4(hIn: String): Long? {
        var h = hIn.trim()
        if (h.endsWith(".")) h = h.dropLast(1)
        if (h.isEmpty()) return null
        val parts = h.split('.')
        if (parts.size > 4 || parts.any { it.isEmpty() }) return null
        val nums = parts.map { parseIpv4Number(it) ?: return null }
        var addr = 0L
        for (i in 0 until nums.size - 1) { if (nums[i] > 255) return null; addr = addr or (nums[i] shl (24 - 8 * i)) }
        val last = nums.last()
        val bitsLeft = 32 - 8 * (nums.size - 1)
        if (last >= (1L shl bitsLeft)) return null
        return addr or last
    }

    /** WHATWG "ends in a number": the host is an IPv4 attempt, so a failed [parseIpv4] is invalid, not a name. */
    fun isIpv4Like(hostIn: String): Boolean {
        var h = hostIn.trim().lowercase()
        if (h.endsWith(".")) h = h.dropLast(1)
        if (h.isEmpty() || h.contains(':')) return false
        val last = h.substringAfterLast('.')
        return last.isNotEmpty() && (last.all { it in '0'..'9' } || parseIpv4Number(last) != null)
    }

    /** Canonical dotted-decimal form of a [parseIpv4] result, so what was validated is what gets dialled. */
    fun canonicalIpv4(a: Long): String =
        "${(a shr 24) and 255}.${(a shr 16) and 255}.${(a shr 8) and 255}.${a and 255}"

    /** Every non-public IPv4 range (IANA special-purpose registries): only globally routable space passes. */
    fun isLocalV4(a: Long): Boolean {
        val o1 = (a shr 24) and 255; val o2 = (a shr 16) and 255; val o3 = (a shr 8) and 255
        return o1 == 0L ||                                  // 0.0.0.0/8 "this host on this network"
            o1 == 10L ||                                    // RFC1918
            (o1 == 100L && o2 in 64L..127L) ||              // 100.64.0.0/10 CGNAT shared address space
            o1 == 127L ||                                   // loopback /8
            (o1 == 169L && o2 == 254L) ||                   // link-local (cloud metadata)
            (o1 == 172L && o2 in 16L..31L) ||               // RFC1918
            (o1 == 192L && o2 == 0L && o3 == 0L) ||         // 192.0.0.0/24 IETF protocol assignments
            (o1 == 192L && o2 == 0L && o3 == 2L) ||         // 192.0.2.0/24 TEST-NET-1
            (o1 == 192L && o2 == 88L && o3 == 99L) ||       // 192.88.99.0/24 6to4 relay (deprecated)
            (o1 == 192L && o2 == 168L) ||                   // RFC1918
            (o1 == 198L && o2 in 18L..19L) ||               // 198.18.0.0/15 benchmarking
            (o1 == 198L && o2 == 51L && o3 == 100L) ||      // 198.51.100.0/24 TEST-NET-2
            (o1 == 203L && o2 == 0L && o3 == 113L) ||       // 203.0.113.0/24 TEST-NET-3
            o1 in 224L..239L ||                             // multicast /4
            o1 >= 240L                                      // 240.0.0.0/4 reserved, incl. broadcast
    }

    /**
     * True when a resolved address (4 or 16 raw bytes, as from InetAddress.getAddress) is not a
     * public unicast address. This is the DNS-rebinding table: the exact addresses a connection
     * would use are checked, including IPv4-mapped/compatible and translation-embedded forms.
     */
    fun isLocalAddress(bytes: ByteArray): Boolean = when (bytes.size) {
        4 -> isLocalV4(((bytes[0].toLong() and 255) shl 24) or ((bytes[1].toLong() and 255) shl 16) or
            ((bytes[2].toLong() and 255) shl 8) or (bytes[3].toLong() and 255))
        16 -> isLocalV6Bytes(bytes)
        else -> true
    }

    private fun isLocalV6(h: String): Boolean {
        if (h.contains('%')) return true   // zone id: interface-local by definition
        val bytes = parseIpv6(h) ?: return true   // malformed: refuse
        return isLocalV6Bytes(bytes)
    }

    /** Non-public IPv6 table over the raw 16 bytes (also used for resolved addresses). */
    fun isLocalV6Bytes(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return true
        fun b(i: Int) = bytes[i].toInt() and 255
        fun v4At(i: Int) = ((bytes[i].toLong() and 255) shl 24) or ((bytes[i + 1].toLong() and 255) shl 16) or
            ((bytes[i + 2].toLong() and 255) shl 8) or (bytes[i + 3].toLong() and 255)
        if (bytes.all { it.toInt() == 0 }) return true                                         // :: unspecified
        if (bytes.take(15).all { it.toInt() == 0 } && bytes[15].toInt() == 1) return true    // ::1 loopback
        val b0 = b(0); val b1 = b(1); val b2 = b(2); val b3 = b(3)
        if ((b0 and 0xFE) == 0xFC) return true                    // fc00::/7 unique local
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true       // fe80::/10 link-local
        if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return true       // fec0::/10 site-local (deprecated)
        if (b0 == 0xFF) return true                                // ff00::/8 multicast
        if (b0 == 0x01 && b1 == 0 && b2 == 0 && b3 == 0) return true   // 100::/64 discard-only
        if (b0 == 0x5F && b1 == 0) return true                     // 5f00::/16 SRv6 segment IDs
        if (b0 == 0x20 && b1 == 0x01) {
            if (b2 == 0x0D && b3 == 0xB8) return true              // 2001:db8::/32 documentation
            if (b2 == 0x00 && b3 == 0x02) return true              // 2001:2::/48 benchmarking
            if (b2 == 0x00 && (b3 and 0xF0) == 0x10) return true   // 2001:10::/28 ORCHID (deprecated)
            if (b2 == 0x00 && (b3 and 0xF0) == 0x20) return true   // 2001:20::/28 ORCHIDv2
            if (b2 == 0x00 && b3 == 0x00) return true              // 2001::/32 Teredo (embeds an IPv4 endpoint)
        }
        // Embedded-IPv4 forms are exactly as public as the IPv4 inside them.
        val first10Zero = bytes.take(10).all { it.toInt() == 0 }
        if (first10Zero && b(10) == 0xFF && b(11) == 0xFF) return isLocalV4(v4At(12))       // ::ffff:a.b.c.d mapped
        if (bytes.take(12).all { it.toInt() == 0 }) return isLocalV4(v4At(12))               // ::a.b.c.d compatible
        val nat64 = byteArrayOf(0, 0x64, 0xFF.toByte(), 0x9B.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)
        if ((0 until 12).all { bytes[it] == nat64[it] }) return isLocalV4(v4At(12))         // 64:ff9b::/96 NAT64
        if (b0 == 0 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && b(4) == 0 && b(5) == 0x01) return true // 64:ff9b:1::/48 local-use NAT64
        if (b0 == 0x20 && b1 == 0x02) return isLocalV4(v4At(2))                             // 2002::/16 6to4
        return false
    }

    /** RFC 5952 canonical text for 16 IPv6 bytes (longest zero run compressed, lowercase hex). */
    fun canonicalIpv6(bytes: ByteArray): String {
        require(bytes.size == 16)
        val g = IntArray(8) { ((bytes[2 * it].toInt() and 255) shl 8) or (bytes[2 * it + 1].toInt() and 255) }
        var bestStart = -1; var bestLen = 0; var i = 0
        while (i < 8) {
            if (g[i] == 0) { var j = i; while (j < 8 && g[j] == 0) j++; if (j - i > bestLen) { bestStart = i; bestLen = j - i }; i = j } else i++
        }
        if (bestLen < 2) bestStart = -1
        val sb = StringBuilder()
        i = 0
        while (i < 8) {
            if (i == bestStart) {
                if (sb.isEmpty() || sb.last() != ':') sb.append(':')
                sb.append(':'); i += bestLen
                if (i >= 8) break
                continue
            }
            if (sb.isNotEmpty() && sb.last() != ':') sb.append(':')
            sb.append(g[i].toString(16)); i++
        }
        if (sb.isEmpty()) return "::"
        return sb.toString()
    }

    /** IPv6 text to 16 bytes ("::" compression and a trailing dotted IPv4 allowed); null when malformed. */
    fun parseIpv6(s: String): ByteArray? {
        if (s.isEmpty() || s.count { it == ':' } < 2) return null
        var text = s
        val tail = ArrayList<Int>()
        val lastColon = text.lastIndexOf(':')
        val lastPart = text.substring(lastColon + 1)
        if (lastPart.contains('.')) {
            val p = lastPart.split('.')
            if (p.size != 4) return null
            val o = p.map { it.toIntOrNull()?.takeIf { v -> v in 0..255 && it.isNotEmpty() && it.all { c -> c in '0'..'9' } && (it.length == 1 || it[0] != '0') } ?: return null }
            tail += (o[0] shl 8) or o[1]; tail += (o[2] shl 8) or o[3]
            text = text.substring(0, lastColon + 1) + "0"   // placeholder, removed below
        }
        val dbl = text.indexOf("::")
        if (dbl >= 0 && text.indexOf("::", dbl + 1) >= 0) return null
        fun groups(x: String): List<Int>? = if (x.isEmpty()) emptyList() else x.split(':').map { g ->
            if (g.isEmpty() || g.length > 4 || !g.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
            g.toIntOrNull(16) ?: return null
        }
        var head: List<Int>; var rest: List<Int>
        if (dbl >= 0) { head = groups(text.substring(0, dbl)) ?: return null; rest = groups(text.substring(dbl + 2)) ?: return null }
        else { head = groups(text) ?: return null; rest = emptyList() }
        if (tail.isNotEmpty()) { if (rest.isNotEmpty()) rest = rest.dropLast(1) else head = head.dropLast(1) }
        val total = head.size + rest.size + tail.size
        if (dbl < 0 && total != 8) return null
        if (dbl >= 0 && total > 7) return null
        val all = head + List(8 - total) { 0 } + rest + tail
        val out = ByteArray(16)
        all.forEachIndexed { i, g -> out[2 * i] = (g shr 8).toByte(); out[2 * i + 1] = g.toByte() }
        return out
    }
}
