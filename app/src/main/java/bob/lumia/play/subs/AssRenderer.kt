package bob.lumia.play.subs

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.source.MediaSource

/**
 * Text renderer for ASS/SSA tracks when libass is the ASS renderer. It does not decode anything itself: it hands the
 * raw script to [AssEngine] (Matroska CodecPrivate + each block, or a whole external .ass/.ssa file), and
 * [AssOverlayView] draws libass's bitmaps above the video, on the player clock.
 * Placed before Media3's TextRenderer, so the track selector gives it the ASS tracks; with "ASS renderer: basic" it
 * reports the format unsupported and Media3's TextRenderer (legacy SSA decoder) takes them.
 */
@UnstableApi
class AssRenderer : BaseRenderer(C.TRACK_TYPE_TEXT) {
    private val formatHolder = FormatHolder()
    private val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
    private var offsetUs = 0L
    private var ended = false
    private var embedded = false

    override fun getName() = "LumiaLibassRenderer"

    override fun supportsFormat(format: Format): Int =
        if (format.sampleMimeType == MimeTypes.TEXT_SSA && AssEngine.enabled()) RendererCapabilities.create(C.FORMAT_HANDLED)
        else RendererCapabilities.create(if (MimeTypes.isText(format.sampleMimeType)) C.FORMAT_UNSUPPORTED_SUBTYPE else C.FORMAT_UNSUPPORTED_TYPE)

    override fun onStreamChanged(formats: Array<out Format>, startPositionUs: Long, offsetUs: Long, mediaPeriodId: MediaSource.MediaPeriodId) {
        this.offsetUs = offsetUs
        ended = false
        val f = formats.firstOrNull()
        // Matroska: initializationData = [Media3's "Format: Start, End, ..." line, the track's CodecPrivate]
        val header = f?.initializationData?.let { if (it.size >= 2) it[1] else null }
        embedded = header != null
        if (embedded) AssEngine.beginEmbedded(header) else AssEngine.clear()
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean) { ended = false }

    override fun onDisabled() { AssEngine.clear(); embedded = false }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        var n = 0
        while (!ended && n++ < 64) {
            buffer.clear()
            when (readSource(formatHolder, buffer, 0)) {
                C.RESULT_BUFFER_READ -> {
                    if (buffer.isEndOfStream) { ended = true; return }
                    buffer.flip()
                    val data = buffer.data ?: continue
                    val bytes = ByteArray(data.remaining()); data.get(bytes)
                    onSample(bytes, (buffer.timeUs - offsetUs) / 1000)
                }
                C.RESULT_FORMAT_READ -> Unit
                else -> return
            }
        }
    }

    private fun onSample(bytes: ByteArray, timeMs: Long) {
        val dl = AssSample.parseMatroskaDialogue(bytes)
        when {
            dl != null -> AssEngine.chunk(bytes, dl.offset, bytes.size - dl.offset, timeMs + dl.startMs, dl.durationMs)
            AssSample.looksLikeScript(bytes) -> AssEngine.loadScript(bytes)   // external .ass/.ssa: the whole file is one sample
        }
    }

    override fun isReady() = true
    override fun isEnded() = ended
}

/** Pure parsing helpers (unit tested). */
object AssSample {
    class Dialogue(val offset: Int, val startMs: Long, val durationMs: Long)

    /**
     * Media3's MatroskaExtractor writes each ASS block as "Dialogue: 0:00:00:00,H:MM:SS:cc,<block>", where the
     * first time is a placeholder (relative start 0), the second the block duration, and <block> is the Matroska
     * payload "ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text" that libass takes as a chunk.
     */
    fun parseMatroskaDialogue(b: ByteArray): Dialogue? {
        val prefix = "Dialogue: ".toByteArray()
        if (b.size < prefix.size + 4) return null
        for (i in prefix.indices) if (b[i] != prefix[i]) return null
        val c1 = indexOf(b, ','.code.toByte(), prefix.size); if (c1 < 0) return null
        val c2 = indexOf(b, ','.code.toByte(), c1 + 1); if (c2 < 0) return null
        val start = timecodeMs(String(b, prefix.size, c1 - prefix.size, Charsets.US_ASCII)) ?: return null
        val end = timecodeMs(String(b, c1 + 1, c2 - c1 - 1, Charsets.US_ASCII)) ?: return null
        return Dialogue(c2 + 1, start, maxOf(0, end - start))
    }

    /** "H:MM:SS:cc" (Media3) or "H:MM:SS.cc" (ASS) to milliseconds. */
    fun timecodeMs(s: String): Long? {
        val p = s.trim().split(':', '.')
        if (p.size != 4) return null
        val h = p[0].toLongOrNull() ?: return null; val m = p[1].toLongOrNull() ?: return null
        val sec = p[2].toLongOrNull() ?: return null; val cs = p[3].toLongOrNull() ?: return null
        val frac = when (p[3].length) { 1 -> cs * 100; 2 -> cs * 10; 3 -> cs; else -> return null }
        return ((h * 60 + m) * 60 + sec) * 1000 + frac
    }

    fun looksLikeScript(b: ByteArray): Boolean {
        val head = String(b, 0, minOf(b.size, 512), Charsets.UTF_8).trimStart('\uFEFF', ' ', '\r', '\n', '\t')
        return head.startsWith("[Script Info]", ignoreCase = true)
    }

    private fun indexOf(b: ByteArray, x: Byte, from: Int): Int { for (i in from until minOf(b.size, from + 40)) if (b[i] == x) return i; return -1 }
}
