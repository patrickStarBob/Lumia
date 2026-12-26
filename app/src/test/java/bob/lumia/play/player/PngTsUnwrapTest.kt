package bob.lumia.play.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

/** PNG-disguised TS segments (VidZee tsDa chunk) unwrap to plain TS; rest passthrough. */
class PngTsUnwrapTest {

    private class FakeSource(private val data: ByteArray) : DataSource {
        private var pos = 0
        override fun addTransferListener(transferListener: TransferListener) {}
        override fun open(dataSpec: DataSpec): Long {
            pos = dataSpec.position.toInt()
            return (data.size - pos).toLong()
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (pos >= data.size) return C.RESULT_END_OF_INPUT
            val n = minOf(length, data.size - pos)
            System.arraycopy(data, pos, buffer, offset, n)
            pos += n
            return n
        }
        override fun getUri(): Uri? = null
        override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()
        override fun close() {}
    }

    private fun chunk(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(
            (payload.size ushr 24).toByte(), (payload.size ushr 16).toByte(),
            (payload.size ushr 8).toByte(), payload.size.toByte()))
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        out.write(ByteArray(4)) // CRC, not checked
        return out.toByteArray()
    }

    private fun tsPayload(packets: Int): ByteArray {
        val ts = ByteArray(packets * 188) { (it % 251).toByte() }
        for (p in 0 until packets) ts[p * 188] = 0x47
        return ts
    }

    private fun readAll(ds: DataSource): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1000) // odd size: crosses prefix/upstream boundary
        while (true) {
            val n = ds.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    // Uri.parse is an Android stub in unit tests (returns null), so build DataSpec directly.
    private fun spec(position: Long = 0): DataSpec {
        val unsafeCls = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeCls.getDeclaredField("theUnsafe")
            .apply { isAccessible = true }.get(null)
        val spec = unsafeCls.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, DataSpec::class.java) as DataSpec
        DataSpec::class.java.getField("position").apply { isAccessible = true }
            .setLong(spec, position)
        return spec
    }

    @Test fun unwrapsTsDaChunk() {
        val ts = tsPayload(10)
        val png = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            write(chunk("IHDR", ByteArray(13)))
            write(chunk("IDAT", ByteArray(11)))
            write(chunk("tsDa", ts))
            write(chunk("IEND", ByteArray(0)))
        }.toByteArray()
        val ds = PngTsUnwrapDataSource(FakeSource(png))
        assertEquals(ts.size.toLong(), ds.open(spec()))
        assertArrayEquals(ts, readAll(ds))
        ds.close()
    }

    @Test fun passthroughNonPng() {
        val data = "#EXTM3U\n#EXT-X-VERSION:3\n".toByteArray()
        val ds = PngTsUnwrapDataSource(FakeSource(data))
        assertEquals(data.size.toLong(), ds.open(spec()))
        assertArrayEquals(data, readAll(ds))
        ds.close()
    }

    @Test fun passthroughRangeLoad() {
        val data = ByteArray(5000) { (it % 253).toByte() }
        val ds = PngTsUnwrapDataSource(FakeSource(data))
        assertEquals(4000L, ds.open(spec(position = 1000)))
        assertArrayEquals(data.copyOfRange(1000, 5000), readAll(ds))
        ds.close()
    }

    private fun unwrap(data: ByteArray): ByteArray {
        val ds = PngTsUnwrapDataSource(FakeSource(data))
        ds.open(spec())
        val out = readAll(ds); ds.close(); return out
    }

    private val pngSig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    @Test fun unwrapsTsAppendedAfterCompletePng() {
        // Classic 67-byte fake header: valid 1x1 PNG, then raw TS after IEND.
        val ts = tsPayload(10)
        val data = ByteArrayOutputStream().apply {
            write(pngSig); write(chunk("IHDR", ByteArray(13)))
            write(chunk("IDAT", ByteArray(10))); write(chunk("IEND", ByteArray(0)))
            write(ts)
        }.toByteArray()
        assertArrayEquals(ts, unwrap(data))
    }

    @Test fun unwrapsTsAfterBarePngSignature() {
        val ts = tsPayload(6)
        assertArrayEquals(ts, unwrap(pngSig + ts))
    }

    @Test fun unwrapsFmp4AppendedAfterJpeg() {
        val fmp4 = ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 24)); write("ftyp".toByteArray())
            write("isom".toByteArray()); write(ByteArray(200) { 7 })
        }.toByteArray()
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) +
            ByteArray(100) { 3 } + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        assertArrayEquals(fmp4, unwrap(jpeg + fmp4))
    }

    @Test fun unwrapsTsInWebpExifChunk() {
        val ts = tsPayload(8)
        val webp = ByteArrayOutputStream().apply {
            write("RIFF".toByteArray()); write(ByteArray(4)); write("WEBP".toByteArray())
            write("VP8 ".toByteArray()); write(byteArrayOf(10, 0, 0, 0)); write(ByteArray(10))
            write("EXIF".toByteArray())
            write(byteArrayOf(ts.size.toByte(), (ts.size ushr 8).toByte(), 0, 0))
            write(ts)
        }.toByteArray()
        assertArrayEquals(ts, unwrap(webp))
    }

    @Test fun unwrapsTsAfterGifAndPdf() {
        val ts = tsPayload(8)
        assertArrayEquals(ts, unwrap("GIF89a".toByteArray() + ByteArray(50) { 1 } + ts))
        assertArrayEquals(ts, unwrap("%PDF-1.4\n".toByteArray() + ByteArray(200) { 2 } + ts))
    }

    @Test fun unwrapsPlaylistWithFakePrefix() {
        val playlist = "#EXTM3U\n#EXT-X-VERSION:3\nseg.ts\n".toByteArray()
        assertArrayEquals(playlist, unwrap("<!-- fake -->\n".toByteArray() + playlist))
    }

    @Test fun unwrapsGzipSegment() {
        val ts = tsPayload(10)
        val gz = ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write(ts) }
        }.toByteArray()
        assertArrayEquals(ts, unwrap(gz))
    }

    @Test fun unwrapsXorTs() {
        val ts = tsPayload(10)
        ts[1] = 0x40
        val key = 0x5A
        val xored = ByteArray(ts.size) { (ts[it].toInt() xor key).toByte() }
        assertArrayEquals(ts, unwrap(xored))
    }

    @Test fun passthroughUnknownBytes() {
        // AES ciphertext / key material: no payload magic, byte-identical.
        val data = ByteArray(4096) { ((it * 37 + 11) % 256).toByte() }
        data[0] = 0x12; data[1] = 0x99.toByte()
        assertArrayEquals(data, unwrap(data))
    }

    @Test fun pngWithoutTsServesNothing() {
        val png = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            write(chunk("IHDR", ByteArray(13)))
            write(chunk("IDAT", ByteArray(50)))
            write(chunk("IEND", ByteArray(0)))
        }.toByteArray()
        val ds = PngTsUnwrapDataSource(FakeSource(png))
        assertEquals(0L, ds.open(spec()))
        assertEquals(0, readAll(ds).size)
        ds.close()
    }
}
