package bob.lumia.play

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Resume positions (per file), recents, and network-URL history. */
object Stores {
    private lateinit var resume: SharedPreferences
    private lateinit var misc: SharedPreferences
    private lateinit var perVideo: SharedPreferences

    data class Entry(val uri: String, val title: String, val positionMs: Long, val durationMs: Long, val lastPlayed: Long)

    val recents = MutableStateFlow<List<Entry>>(emptyList())
    val urlHistory = MutableStateFlow<List<String>>(emptyList())

    private const val MAX_RESUME = 300
    private const val MAX_PER_VIDEO = 300
    private const val MAX_URI_LEN = 8192

    fun init(ctx: Context) {
        resume = ctx.getSharedPreferences("lumia10_resume", Context.MODE_PRIVATE)
        misc = ctx.getSharedPreferences("lumia10_misc", Context.MODE_PRIVATE)
        perVideo = ctx.getSharedPreferences("lumia10_pervideo", Context.MODE_PRIVATE)
        pruneResume()
        reloadRecents()
        urlHistory.value = runCatching {
            val a = JSONArray(misc.getString("urls", "[]"))
            List(a.length()) { a.optString(it) }.map { stripUserInfo(it) }
                .filter { isNetworkUrl(it) }.distinct().take(30)
        }.getOrDefault(emptyList())
    }

    private fun key(uri: String) = "r_" + uri.hashCode().toUInt().toString(16) + "_" + uri.length

    /**
     * The form of a URI that may be persisted. Network URLs keep their query (a signed stream URL does not
     * reopen without it) but never their userinfo: `https://user:pass@host/…` credentials must not sit in
     * SharedPreferences, recents or history. Every lookup canonicalises the same way, so a resume saved for
     * a credentialed URL is still found when that URL is opened again.
     */
    private fun stripUserInfo(u: String): String {
        val schemeEnd = u.indexOf("://")
        if (schemeEnd < 0) return u
        val scheme = u.substring(0, schemeEnd).lowercase()
        if (scheme != "http" && scheme != "https") return u
        val authStart = schemeEnd + 3
        var authEnd = u.length
        for (i in authStart until u.length) if (u[i] == '/' || u[i] == '?' || u[i] == '#') { authEnd = i; break }
        val at = u.lastIndexOf('@', authEnd - 1)
        return if (at >= authStart) u.substring(0, authStart) + u.substring(at + 1) else u
    }

    private fun isNetworkUrl(u: String): Boolean {
        val s = u.lowercase()
        return (s.startsWith("http://") || s.startsWith("https://")) && u.length <= MAX_URI_LEN
    }

    /** Lookup verifies the stored URI: the key is a 32-bit hash + length, so collisions must not cross-wire videos. */
    fun get(uri: String): Entry? {
        val clean = stripUserInfo(uri)
        val e = runCatching { resume.getString(key(clean), null) }.getOrNull()?.let { parse(it) } ?: return null
        return e.takeIf { it.uri == clean }
    }

    private fun parse(s: String): Entry? = runCatching {
        val o = JSONObject(s)
        val dur = o.optLong("d").coerceAtLeast(0)
        val pos = o.optLong("p").coerceAtLeast(0).let { if (dur > 0) minOf(it, dur) else it }
        Entry(o.getString("u"), o.optString("t").take(200), pos, dur, o.optLong("l").coerceAtLeast(0))
    }.getOrNull()

    fun save(uri: String, title: String, posMs: Long, durMs: Long) {
        val clean = stripUserInfo(uri)
        if (clean.length > MAX_URI_LEN) return
        val dur = durMs.coerceAtLeast(0)
        // near the end counts as finished: next open starts from the beginning
        val p = when {
            dur > 0 && posMs > dur - 5000 -> 0L
            else -> posMs.coerceAtLeast(0).let { if (dur > 0) minOf(it, dur) else it }
        }
        val o = JSONObject().put("u", clean).put("t", title.take(200)).put("p", p).put("d", dur)
            .put("l", System.currentTimeMillis())
        resume.edit().putString(key(clean), o.toString()).apply()
        pruneResume(keepKey = key(clean))
        reloadRecents()
    }

    fun remove(uri: String) {
        val clean = stripUserInfo(uri)
        // only remove when the entry really is this URI (hash collision: leave the other video's entry alone)
        val e = runCatching { resume.getString(key(clean), null) }.getOrNull()?.let { parse(it) }
        if (e == null || e.uri == clean) resume.edit().remove(key(clean)).apply()
        reloadRecents()
    }

    /**
     * Complete clear (no UI wired to this yet): resume/recents, URL history, remembered stream kinds and
     * per-video prefs (which hold external-audio URIs) all go, and both flows empty immediately.
     */
    fun clearRecents() {
        runCatching { resume.edit().clear().apply() }
        runCatching { misc.edit().remove("urls").remove("kinds").apply() }
        runCatching { perVideo.edit().clear().apply() }
        recents.value = emptyList()
        urlHistory.value = emptyList()
    }

    /** LRU cap: at most [MAX_RESUME] resume entries, oldest last-played pruned first. */
    private fun pruneResume(keepKey: String? = null) {
        runCatching {
            val all = resume.all
            if (all.size <= MAX_RESUME) return
            val byAge = all.entries.map { (k, v) -> k to ((v as? String)?.let(::parse)?.lastPlayed ?: 0L) }
                .sortedByDescending { it.second }
            val drop = byAge.drop(MAX_RESUME).map { it.first }.filter { it != keepKey }
            if (drop.isNotEmpty()) resume.edit().apply { drop.forEach { remove(it) } }.apply()
        }
    }

    private fun reloadRecents() {
        recents.value = runCatching {
            resume.all.values.mapNotNull { (it as? String)?.let(::parse) }
                .distinctBy { it.uri }.sortedByDescending { it.lastPlayed }.take(100)
        }.getOrDefault(emptyList())
    }

    // ---- per-video settings (1.0-alpha3): external audio files and the audio delay, remembered per video
    data class VideoPrefs(val audioDelayMs: Long = 0, val extAudio: List<String> = emptyList(), val extAudioSelected: Int = -1)

    fun videoPrefs(uri: String): VideoPrefs = runCatching {
        val clean = stripUserInfo(uri)
        val o = JSONObject(perVideo.getString(key(clean), null) ?: return VideoPrefs())
        // entries written before the URI was stored have no "u"; when present it must match (hash collision)
        val stored = o.optString("u", "")
        if (stored.isNotEmpty() && stored != clean) return VideoPrefs()
        val a = o.optJSONArray("ea") ?: JSONArray()
        val ext = List(a.length()) { a.optString(it) }.filter { it.isNotEmpty() && it.length <= MAX_URI_LEN }.take(8)
        VideoPrefs(
            o.optLong("ad").coerceIn(-10_000, 10_000),
            ext,
            o.optInt("es", -1).coerceIn(-1, ext.size),
        )
    }.getOrDefault(VideoPrefs())

    fun saveVideoPrefs(uri: String, p: VideoPrefs) {
        val clean = stripUserInfo(uri)
        if (clean.length > MAX_URI_LEN) return
        val ext = p.extAudio.filter { it.length <= MAX_URI_LEN }.take(8)
        val cleanPrefs = VideoPrefs(p.audioDelayMs.coerceIn(-10_000, 10_000), ext, p.extAudioSelected.coerceIn(-1, ext.size))
        if (cleanPrefs == VideoPrefs()) { perVideo.edit().remove(key(clean)).apply(); return }
        val o = JSONObject().put("u", clean).put("ad", cleanPrefs.audioDelayMs)
            .put("ea", JSONArray(ext)).put("es", cleanPrefs.extAudioSelected)
        perVideo.edit().putString(key(clean), o.toString()).apply()
        // keep the store small: at most 300 videos, never pruning the one just written
        val all = perVideo.all
        if (all.size > MAX_PER_VIDEO) {
            val drop = all.keys.filter { it != key(clean) }.take(all.size - MAX_PER_VIDEO)
            if (drop.isNotEmpty()) perVideo.edit().apply { drop.forEach { remove(it) } }.apply()
        }
    }

    fun addUrl(u: String) {
        val clean = stripUserInfo(u.trim())
        if (!isNetworkUrl(clean)) return
        val l = (listOf(clean) + urlHistory.value.filter { it != clean }).take(30)
        urlHistory.value = l
        misc.edit().putString("urls", JSONArray(l).toString()).apply()
    }

    // 1.0-alpha5: detected stream type per pasted URL (StreamType.encode), kept for the URL history only
    fun setStreamKind(u: String, enc: String) {
        val clean = stripUserInfo(u.trim())
        if (!isNetworkUrl(clean)) return
        val o = runCatching { JSONObject(misc.getString("kinds", "{}")) }.getOrDefault(JSONObject())
        o.put(clean, enc.take(64))
        val keep = urlHistory.value.toSet() + clean
        val names = o.keys().asSequence().toList()
        names.filter { it !in keep }.forEach { o.remove(it) }
        misc.edit().putString("kinds", o.toString()).apply()
    }

    fun streamKind(u: String): String? {
        val clean = stripUserInfo(u.trim())
        return runCatching { JSONObject(misc.getString("kinds", "{}")).optString(clean, "").ifEmpty { null } }.getOrNull()
    }

    fun removeUrl(u: String) {
        val clean = stripUserInfo(u.trim())
        val l = urlHistory.value.filter { it != clean && it != u }
        urlHistory.value = l
        val e = misc.edit().putString("urls", JSONArray(l).toString())
        // the remembered stream kind for a removed URL goes with it
        runCatching {
            val o = JSONObject(misc.getString("kinds", "{}"))
            o.remove(clean); o.remove(u)
            e.putString("kinds", o.toString())
        }
        e.apply()
    }
}
