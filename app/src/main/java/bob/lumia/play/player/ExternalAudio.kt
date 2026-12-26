package bob.lumia.play.player

import java.io.File

/** External audio tracks (1.0-alpha3): file types, same-name discovery and labels. Pure logic, unit tested. */
object ExternalAudio {
    val EXTS = setOf("mp3", "aac", "m4a", "ac3", "eac3", "ec3", "dts", "flac", "opus", "ogg", "oga", "wav", "mka")

    fun isAudioName(name: String) = name.substringAfterLast('.', "").lowercase() in EXTS

    /**
     * Same-name audio next to the video: movie.m4a, movie.en.m4a, movie.ja.mka (base name, then an optional
     * language/label part). The video file itself and other videos never match.
     */
    fun matchesSibling(videoName: String, candidate: String): Boolean {
        if (!isAudioName(candidate)) return false
        val base = videoName.substringBeforeLast('.')
        if (base.isEmpty() || candidate == videoName) return false
        val cBase = candidate.substringBeforeLast('.')
        return cBase == base || cBase.startsWith("$base.")
    }

    fun siblings(video: File): List<File> {
        val dir = video.parentFile ?: return emptyList()
        return runCatching {
            dir.listFiles { f -> f.isFile && matchesSibling(video.name, f.name) }?.sortedBy { it.name }?.take(8) ?: emptyList()
        }.getOrDefault(emptyList())
    }

    /** Language tag from "movie.ja.mka" -> "ja" (2-3 letters), else null. */
    fun langOf(videoName: String, audioName: String): String? {
        val base = videoName.substringBeforeLast('.')
        val mid = audioName.substringBeforeLast('.').removePrefix(base).trim('.', ' ', '_', '-')
        val tag = mid.substringAfterLast('.').lowercase()
        return if (tag.length in 2..3 && tag.all { it.isLetter() }) tag else null
    }

    /** Child index of a MergingMediaSource track group id ("1:..." = first external audio), or -1 for the main source. */
    fun childIndexOf(groupId: String?): Int {
        if (groupId == null) return -1
        val i = groupId.indexOf(':'); if (i <= 0) return -1
        return groupId.substring(0, i).toIntOrNull() ?: -1
    }

    /** Clamp for the audio delay buttons (±50 ms / ±0.5 s): ±10 s. */
    fun clampDelay(ms: Long) = ms.coerceIn(-10_000, 10_000)
}
