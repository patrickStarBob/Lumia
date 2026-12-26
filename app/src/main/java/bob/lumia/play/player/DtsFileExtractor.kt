package bob.lumia.play.player

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.ConstantBitrateSeekMap
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.DtsUtil
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput

/**
 * Raw .dts files for external audio (1.0-alpha3): Media3 has no elementary-stream DTS extractor. Our own small one:
 * it emits each DTS core frame (16-bit big-endian sync 0x7FFE8001) and skips DTS-HD extension substreams between
 * them, which FFmpeg's dca decoder does not need for the core audio. Constant-bitrate seeking from the first frames.
 */
@UnstableApi
class DtsFileExtractor : Extractor {
    private lateinit var output: ExtractorOutput
    private lateinit var track: TrackOutput
    private val buf = ByteArray(1 shl 18)
    private var len = 0
    private var timeUs = 0L
    private var frameDurUs = 0L
    private var formatDone = false
    private var firstSyncPos = -1L
    private var bufStartPos = 0L      // input position of buf[0]
    private var ended = false

    override fun sniff(input: ExtractorInput): Boolean {
        val b = ByteArray(16)
        for (off in 0 until 4096) {
            input.resetPeekPosition()
            if (off > 0 && !input.advancePeekPosition(off, true)) return false
            if (!input.peekFully(b, 0, 16, true)) return false
            if (isCoreSync(b, 0) && DtsUtil.getDtsFrameSize(b) in 96..16384) return true
        }
        return false
    }

    override fun init(output: ExtractorOutput) { this.output = output; track = output.track(0, C.TRACK_TYPE_AUDIO); output.endTracks() }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (!ended && len < buf.size) {
            val r = input.read(buf, len, buf.size - len)
            if (r == C.RESULT_END_OF_INPUT) ended = true else len += r
        }
        var p = 0
        while (p + 16 <= len) {
            if (!isCoreSync(buf, p)) { p++; continue }
            val hdr = buf.copyOfRange(p, p + 16)
            val size = DtsUtil.getDtsFrameSize(hdr)
            if (size !in 96..16384) { p++; continue }
            if (p + size > len) break
            val frame = buf.copyOfRange(p, p + size)
            if (!formatDone && !setUp(frame, input, bufStartPos + p)) { p++; continue }
            track.sampleData(ParsableByteArray(frame), size)
            track.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, size, 0, null)
            timeUs += frameDurUs
            p += size
        }
        if (p > 0) { System.arraycopy(buf, p, buf, 0, len - p); len -= p; bufStartPos += p }
        // EOF: every complete frame above has been emitted; whatever remains is an incomplete final
        // frame or trailing garbage and can never complete. Returning CONTINUE here spun forever.
        if (ended) { len = 0; return Extractor.RESULT_END_OF_INPUT }
        if (len == buf.size && p == 0) { len = 0; bufStartPos += buf.size }   // no sync in 256 KB: drop it
        return Extractor.RESULT_CONTINUE
    }

    private fun setUp(frame: ByteArray, input: ExtractorInput, pos: Long): Boolean {
        val fmt = DtsUtil.parseDtsFormat(frame, "0", null, 0, null)
        val samples = DtsUtil.parseDtsAudioSampleCount(frame)
        if (fmt.sampleRate <= 0 || samples <= 0) return false
        frameDurUs = maxOf(1L, samples * 1_000_000L / fmt.sampleRate)
        track.format(fmt.buildUpon().setSampleMimeType(MimeTypes.AUDIO_DTS).setContainerMimeType(MimeTypes.AUDIO_DTS).build())
        firstSyncPos = pos
        // stride between core syncs (core + any extension substream) gives the constant bitrate for seeking
        var stride = frame.size
        val s0 = (pos - bufStartPos).toInt()
        for (q in s0 + frame.size until minOf(len - 4, s0 + 65536)) if (isCoreSync(buf, q)) { stride = q - s0; break }
        val bitrate = (stride * 8L * fmt.sampleRate / samples).toInt()
        val seekMap: SeekMap = if (input.length != C.LENGTH_UNSET.toLong()) ConstantBitrateSeekMap(input.length, firstSyncPos, bitrate, stride)
            else SeekMap.Unseekable(C.TIME_UNSET)
        output.seekMap(seekMap)
        formatDone = true
        return true
    }

    override fun seek(position: Long, timeUs: Long) {
        len = 0; ended = false; bufStartPos = position
        this.timeUs = timeUs
    }

    override fun release() {}

    companion object {
        fun isCoreSync(b: ByteArray, p: Int) = b[p] == 0x7F.toByte() && b[p + 1] == 0xFE.toByte() && b[p + 2] == 0x80.toByte() && b[p + 3] == 0x01.toByte()

        /** Default Media3 extractors, plus this one for .dts files. */
        fun factory(): ExtractorsFactory {
            val def = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
            return object : ExtractorsFactory {
                override fun createExtractors(): Array<Extractor> = def.createExtractors() + DtsFileExtractor()
                override fun createExtractors(uri: android.net.Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
                    if ((uri.lastPathSegment ?: "").lowercase().endsWith(".dts")) arrayOf<Extractor>(DtsFileExtractor()) + def.createExtractors(uri, responseHeaders)
                    else def.createExtractors(uri, responseHeaders) + DtsFileExtractor()
            }
        }
    }
}
