package bob.lumia.play.player

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import org.junit.Assert.*
import org.junit.Test

/** Raw .dts external audio: core frames are found, extension substreams between them are skipped, times step by frame. */
class DtsExtractorTest {
    private class Bits { val out = java.io.ByteArrayOutputStream(); var cur = 0; var n = 0
        fun put(v: Int, bits: Int) { for (i in bits - 1 downTo 0) { cur = (cur shl 1) or ((v shr i) and 1); if (++n == 8) { out.write(cur); cur = 0; n = 0 } } }
        fun bytes(): ByteArray { while (n != 0) put(0, 1); return out.toByteArray() } }

    /** DTS core frame: 48 kHz stereo, 512 samples (NBLKS 15), [size] bytes. */
    private fun coreFrame(size: Int): ByteArray {
        val b = Bits()
        b.put(0x7FFE, 16); b.put(0x8001, 16); b.put(1, 1); b.put(31, 5); b.put(0, 1); b.put(15, 7); b.put(size - 1, 14)
        b.put(2, 6); b.put(13, 4); b.put(15, 5); b.put(0, 10); b.put(0, 2)
        val h = b.bytes()
        return h + ByteArray(size - h.size) { 0x11 }
    }

    @Test fun extractsCoreFrames() {
        val ext = ByteArray(240) { 0x22 }                         // stands in for a DTS-HD extension substream
        val stream = (0 until 20).fold(ByteArray(0)) { acc, _ -> acc + coreFrame(1000) + ext }
        var pos = 0
        val reader = DataReader { buf, off, len -> if (pos >= stream.size) C.RESULT_END_OF_INPUT else { val n = minOf(len, stream.size - pos); System.arraycopy(stream, pos, buf, off, n); pos += n; n } }
        val times = ArrayList<Long>(); val sizes = ArrayList<Int>(); var fmt: Format? = null; var map: SeekMap? = null
        val track = object : TrackOutput {
            override fun format(format: Format) { fmt = format }
            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int = throw UnsupportedOperationException()
            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) { data.skipBytes(length) }
            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) { times += timeUs; sizes += size }
        }
        val out = object : ExtractorOutput { override fun track(id: Int, type: Int) = track; override fun endTracks() {}; override fun seekMap(seekMap: SeekMap) { map = seekMap } }
        val x = DtsFileExtractor()
        assertTrue(x.sniff(DefaultExtractorInput(DataReader { b, o, l -> val n = minOf(l, stream.size); System.arraycopy(stream, 0, b, o, n); n }, 0, stream.size.toLong())))
        x.init(out)
        val input = DefaultExtractorInput(reader, 0, stream.size.toLong())
        var guard = 0
        while (x.read(input, PositionHolder()) == Extractor.RESULT_CONTINUE && guard++ < 1000) Unit
        assertEquals(20, times.size)
        assertTrue(sizes.all { it == 1000 })
        assertEquals(48000, fmt!!.sampleRate); assertEquals(2, fmt!!.channelCount)
        assertEquals(10_666L, times[1]); assertEquals(19 * 10_666L, times[19])
        assertTrue(map!!.isSeekable)
    }
}
