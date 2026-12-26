package bob.lumia.play.subs

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * Charset detection for subtitle files: BOM -> strict UTF-8 -> strict CJK multibyte (only when the text is mostly
 * high bytes) -> single-byte code page by script heuristics and the device language. Not perfect; the subtitle menu
 * has a manual override list.
 */
object SubCharset {
    val choices = listOf("auto", "UTF-8", "windows-1252", "windows-1250", "windows-1251", "KOI8-R", "windows-1253", "windows-1254",
        "windows-1255", "windows-1256", "windows-1257", "windows-874", "GBK", "Big5", "Shift_JIS", "EUC-KR", "UTF-16LE", "UTF-16BE", "UTF-32LE", "UTF-32BE")

    fun decode(bytes: ByteArray, forced: String): Pair<String, String> {
        if (forced != "auto") runCatching { return String(bytes, Charset.forName(forced)).removePrefix("\uFEFF") to forced }
        val cs = detect(bytes)
        return String(bytes, Charset.forName(cs)).removePrefix("\uFEFF") to cs
    }

    fun detect(b: ByteArray): String {
        if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) return "UTF-8"
        // UTF-32 BOMs first: FF FE 00 00 also starts with the UTF-16LE BOM.
        if (b.size >= 4 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte() && b[2].toInt() == 0 && b[3].toInt() == 0) return "UTF-32LE"
        if (b.size >= 4 && b[0].toInt() == 0 && b[1].toInt() == 0 && b[2] == 0xFE.toByte() && b[3] == 0xFF.toByte()) return "UTF-32BE"
        if (b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return "UTF-16LE"
        if (b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return "UTF-16BE"
        // UTF-32 without BOM: three zero bytes in (almost) every 4-byte group, on the correct side.
        val groups = minOf(b.size, 4000) / 4
        if (groups >= 16) {
            var le = 0; var be = 0
            for (g in 0 until groups) {
                val i = g * 4
                if (b[i].toInt() != 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 0 && b[i + 3].toInt() == 0) le++
                if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 0 && b[i + 3].toInt() != 0) be++
            }
            if (le > groups * 3 / 4) return "UTF-32LE"
            if (be > groups * 3 / 4) return "UTF-32BE"
        }
        // UTF-16 without BOM: lots of zero bytes in alternating positions
        val n = minOf(b.size, 4000)
        var zEven = 0; var zOdd = 0
        for (i in 0 until n) if (b[i].toInt() == 0) { if (i % 2 == 0) zEven++ else zOdd++ }
        if (zOdd > n / 4) return "UTF-16LE"
        if (zEven > n / 4) return "UTF-16BE"
        if (strict(b, "UTF-8")) return "UTF-8"
        var high = 0; var letters = 0
        for (x in b) { val v = x.toInt() and 0xFF; if (v >= 0x80) high++; if (v >= 0x80 || (v or 0x20) in 'a'.code..'z'.code) letters++ }
        val highRatio = if (letters == 0) 0.0 else high.toDouble() / letters
        val lang = Locale.getDefault().language
        if (highRatio > 0.45) {
            val cjk = when (lang) {
                "ja" -> listOf("Shift_JIS", "EUC-JP", "GBK", "Big5", "EUC-KR")
                "ko" -> listOf("EUC-KR", "GBK", "Big5", "Shift_JIS")
                "zh" -> if (Locale.getDefault().country in setOf("TW", "HK", "MO")) listOf("Big5", "GBK", "Shift_JIS", "EUC-KR") else listOf("GBK", "Big5", "Shift_JIS", "EUC-KR")
                else -> listOf("GBK", "Shift_JIS", "Big5", "EUC-KR")
            }
            // multibyte CJK text has pairs of high bytes; single-byte scripts (Cyrillic, Greek, Arabic...) rarely decode strictly
            for (c in cjk) if (strict(b, c) && pairRatio(b) > 0.8) return c
            return singleByteFor(lang, nonLatin = true, b)
        }
        return singleByteFor(lang, nonLatin = false, b)
    }

    private fun singleByteFor(lang: String, nonLatin: Boolean, b: ByteArray): String = when (lang) {
        "ru", "uk", "be", "bg", "sr", "mk", "kk" -> "windows-1251"
        "el" -> "windows-1253"
        "tr", "az" -> "windows-1254"
        "he", "iw" -> "windows-1255"
        "ar", "fa", "ur" -> "windows-1256"
        "lt", "lv", "et" -> "windows-1257"
        "th" -> "windows-874"
        "pl", "cs", "sk", "hu", "ro", "hr", "sl", "bs" -> "windows-1250"
        else -> if (nonLatin) guessNonLatin(b) else "windows-1252"
    }

    /**
     * Without a language hint, score Cyrillic (1251) vs Arabic (1256) vs Greek (1253) by how plausible
     * the bytes are in each page. The old range counts could never work: the Cyrillic range 0xC0..0xFF
     * is a superset of the Arabic/Greek ranges, so Cyrillic always "won". Instead each candidate earns
     * points for its vowels/common letters and loses heavily for bytes that are undefined or rare in it
     * (e.g. 0xD2/0xFF cannot be Greek; Arabic has no letters at 0xDB..0xE0 or 0xEB..0xFF).
     * Still a heuristic — the subtitle menu has a manual override.
     */
    private fun guessNonLatin(b: ByteArray): String {
        var cyr = 0; var arab = 0; var greek = 0
        for (x in b) {
            val v = x.toInt() and 0xFF
            if (v < 0x80) continue
            // Cyrillic vowels + frequent consonants (а е и о у я н т с в л к м д п р)
            if (v in CYR_COMMON) cyr += 2
            if (v == 0x98 || v == 0xFA) cyr -= 4          // undefined / ъ (rare)
            // Arabic frequent letters (ا ل م ن ه و ي ب ت ر س ع ف ق ك ج ح خ د ش ص ظ)
            if (v in ARAB_COMMON) arab += 2
            if (v in 0xDB..0xE0 || v in 0xEB..0xFF) arab -= 4   // no Arabic letters there in 1256
            // Greek vowels + frequent consonants (α ε ι ο υ η ω σ ς ν λ κ τ π γ δ ζ θ μ ξ β ρ)
            if (v in GREEK_COMMON) greek += 2
            if (v == 0xD2 || v == 0xFF) greek -= 8        // undefined in 1253
            if (v == 0xC0 || v == 0xE0 || v == 0xDA || v == 0xDB || v == 0xFA || v == 0xFB) greek -= 2  // ΐ ΰ Ϊ Ϋ ϊ ϋ (rare)
        }
        return when {
            arab > cyr && arab > greek -> "windows-1256"
            greek > cyr -> "windows-1253"
            else -> "windows-1251"
        }
    }

    private val CYR_COMMON = setOf(0xE0, 0xE5, 0xE8, 0xEE, 0xF3, 0xFF, 0xED, 0xF2, 0xF1, 0xE2, 0xEB, 0xEA, 0xEC, 0xE4, 0xEF, 0xF0)
    private val ARAB_COMMON = setOf(0xC7, 0xE4, 0xE5, 0xE6, 0xE7, 0xE8, 0xEA, 0xC8, 0xCA, 0xD1, 0xD3, 0xD9, 0xE1, 0xE2, 0xE3, 0xCC, 0xCD, 0xCE, 0xCF, 0xD4, 0xD5, 0xD8, 0xC9, 0xCB, 0xD0, 0xD2, 0xD6, 0xD7, 0xDA, 0xE9, 0xC2, 0xC3, 0xC5)
    private val GREEK_COMMON = setOf(0xE1, 0xE5, 0xE9, 0xEF, 0xF5, 0xE7, 0xF9, 0xF3, 0xF2, 0xED, 0xEB, 0xEA, 0xF4, 0xF0, 0xE3, 0xE4, 0xE6, 0xE8, 0xEC, 0xEE, 0xE2, 0xF1)

    private fun pairRatio(b: ByteArray): Double {
        var runs = 0; var paired = 0; var i = 0
        while (i < b.size) {
            if ((b[i].toInt() and 0x80) != 0) {
                var j = i; while (j < b.size && (b[j].toInt() and 0x80) != 0) j++
                runs++; if ((j - i) % 2 == 0) paired++; i = j
            } else i++
        }
        return if (runs == 0) 1.0 else paired.toDouble() / runs
    }

    private fun strict(b: ByteArray, cs: String): Boolean = try {
        Charset.forName(cs).newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(b)); true
    } catch (e: CharacterCodingException) { false } catch (e: Exception) { false }
}
