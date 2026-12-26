package bob.lumia.play.player

import bob.lumia.play.subs.AssSample
import bob.lumia.play.subs.MkvAttachments
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/** 1.0-alpha3: source fps detection, external audio, libass sample parsing, MKV fonts, queue, frame step. */
class Alpha3Test {

    // ---------------------------------------------------------------- 1. source fps
    @Test fun ptsMedianOf60fpsWithBFrames() {
        // decode order with B-frames (I P B B ...): timestamps arrive out of order; 59.94 fps = 16683 us
        val d = 1_000_000.0 / 59.94
        val order = intArrayOf(0, 3, 1, 2, 6, 4, 5, 9, 7, 8, 12, 10, 11, 15, 13, 14, 18, 16, 17, 21, 19, 20, 24, 22, 23, 27, 25, 26, 30, 28, 29, 31)
        val r = SourceFpsResolver()
        var out: Float? = null
        for (k in order) out = r.onInputPts((k * d).toLong()) ?: out
        assertEquals(59.94f, out!!, 0.001f)
        assertEquals(FpsSource.PTS, r.best()!!.second)
    }

    @Test fun ptsIgnoresAGapFromDroppedInput() {
        val s = LongArray(32) { it * 41_708L }.also { for (i in 20 until 32) it[i] += 2_000_000 }   // 23.976 with a seek gap
        assertEquals(23.976f, SourceFpsResolver.fpsFromPts(s)!!, 0.001f)
    }

    @Test fun formatBeatsContainerBeatsManifestBeatsPts() {
        val r = SourceFpsResolver()
        assertNull(r.best())
        r.offer(FpsSource.PTS, 59.94f); assertEquals(FpsSource.PTS, r.best()!!.second)
        r.offer(FpsSource.MANIFEST, 60f); assertEquals(FpsSource.MANIFEST, r.best()!!.second)   // agrees within 10%: metadata tier kept
        r.offer(FpsSource.CONTAINER, 59.94f); assertEquals(59.94f, r.best()!!.first, 0f)
        r.offer(FpsSource.FORMAT, 60f); assertEquals(FpsSource.FORMAT, r.best()!!.second)
        assertFalse(r.offer(FpsSource.FORMAT, -1f))           // Format.NO_VALUE is ignored
        assertFalse(r.offer(FpsSource.CONTAINER, 90000f))     // a time base, not a rate
        r.reset(); assertNull(r.best())
    }

    @Test fun statsLineNamesTheSource() {
        assertEquals("src fps 59.94 (container)", SourceFpsResolver.statsLine(59.94f to FpsSource.CONTAINER))
        assertEquals("src fps 60 (pts)", SourceFpsResolver.statsLine(60f to FpsSource.PTS))
        assertEquals("src fps 23.976 (format)", SourceFpsResolver.statsLine(23.976f to FpsSource.FORMAT))
        assertEquals("src fps ? (detecting)", SourceFpsResolver.statsLine(null))
    }

    @Test fun manifestAndContainerParsers() {
        assertEquals(59.94f, SourceFpsResolver.hlsFrameRate("#EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1280x720,FRAME-RATE=59.940,CODECS=\"avc1\"")!!, 0.001f)
        assertNull(SourceFpsResolver.hlsFrameRate("#EXT-X-STREAM-INF:BANDWIDTH=4000000"))
        assertEquals(29.97f, SourceFpsResolver.dashFrameRate("30000/1001")!!, 0.01f)
        assertEquals(25f, SourceFpsResolver.dashFrameRate("25")!!, 0f)
        assertEquals(60f, SourceFpsResolver.fromFrameCount("36000", "600000")!!, 0f)
        assertNull(SourceFpsResolver.fromFrameCount("3", "100"))
    }

    @Test fun autoStartsOn60AndSwitchesOnceForLowFps() {
        val l = AutoChainLatch()
        assertFalse(l.hqFor(0f))            // unknown -> Mali 60 v2
        assertFalse(l.hqFor(0f))
        assertTrue(l.hqFor(23.976f))        // known <= 31 -> one switch to HQ
        assertTrue(l.hqFor(60f))            // never flips back within the item
        l.reset()
        assertFalse(l.hqFor(59.94f)); assertFalse(l.hqFor(24f))   // a 60 fps source stays on Mali 60 v2
    }

    @Test fun autoFilesUseTheLatchDecision() {
        val (f60, l60) = LumiaModes.autoFiles(false, 59.94f, "manifest", 720, 720)
        assertEquals(listOf(LumiaModes.M60V2), f60); assertTrue(l60, l60.contains("59.94 fps src, manifest"))
        val (fhq, _) = LumiaModes.autoFiles(true, 24f, "format", 480, 720)
        assertEquals(listOf(LumiaModes.MHQ, LumiaModes.MUP), fhq)
        assertTrue(LumiaModes.autoFiles(false, 0f, null, 0, 720).second.contains("unknown"))
    }

    // ---------------------------------------------------------------- 2. external audio
    @Test fun sameNameAudio() {
        assertTrue(ExternalAudio.matchesSibling("movie.mkv", "movie.m4a"))
        assertTrue(ExternalAudio.matchesSibling("movie.mkv", "movie.en.m4a"))
        assertTrue(ExternalAudio.matchesSibling("movie.mkv", "movie.ja.mka"))
        assertFalse(ExternalAudio.matchesSibling("movie.mkv", "movie2.m4a"))
        assertFalse(ExternalAudio.matchesSibling("movie.mkv", "movie.srt"))
        assertFalse(ExternalAudio.matchesSibling("movie.mka", "movie.mka"))
        assertEquals("ja", ExternalAudio.langOf("movie.mkv", "movie.ja.mka"))
        assertNull(ExternalAudio.langOf("movie.mkv", "movie.m4a"))
        for (e in listOf("mp3", "aac", "m4a", "ac3", "eac3", "dts", "flac", "opus", "ogg", "wav", "mka")) assertTrue(e, ExternalAudio.isAudioName("a.$e"))
    }

    @Test fun mergedTrackGroupIds() {
        assertEquals(1, ExternalAudio.childIndexOf("1:audio"))
        assertEquals(0, ExternalAudio.childIndexOf("0:1"))
        assertEquals(-1, ExternalAudio.childIndexOf("1"))
        assertEquals(-1, ExternalAudio.childIndexOf(null))
        assertEquals(10_000L, ExternalAudio.clampDelay(99_000))
    }

    // ---------------------------------------------------------------- 3. libass feed
    @Test fun matroskaDialogue() {
        val b = "Dialogue: 0:00:00:00,0:00:02:50,12,0,Default,,0,0,0,,Hello {\\b1}world".toByteArray()
        val d = AssSample.parseMatroskaDialogue(b)!!
        assertEquals(0L, d.startMs); assertEquals(2500L, d.durationMs)
        assertEquals("12,0,Default,,0,0,0,,Hello {\\b1}world", String(b, d.offset, b.size - d.offset))
        assertNull(AssSample.parseMatroskaDialogue("[Script Info]\nTitle: x".toByteArray()))
        assertEquals(3_723_450L, AssSample.timecodeMs("1:02:03.45"))
        assertTrue(AssSample.looksLikeScript("\uFEFF[Script Info]\r\nScriptType: v4.00+".toByteArray()))
        assertFalse(AssSample.looksLikeScript("1\n00:00:01,000 --> 00:00:02,000\nhi".toByteArray()))
    }

    // ---------------------------------------------------------------- 3b. MKV font attachments
    private fun vintSize(n: Long): ByteArray = when {
        n < 0x7F -> byteArrayOf((0x80 or n.toInt()).toByte())
        n < 0x3FFF -> byteArrayOf((0x40 or (n shr 8).toInt()).toByte(), n.toByte())
        else -> byteArrayOf(0x10, (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
    }
    private fun el(id: Long, body: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        val idb = generateSequence(id) { it shr 8 }.takeWhile { it > 0 }.map { it.toByte() }.toList().reversed().toByteArray()
        o.write(idb); o.write(vintSize(body.size.toLong())); o.write(body); return o.toByteArray()
    }

    @Test fun mkvFontAttachmentsViaSeekHead() {
        val font = ByteArray(3000) { (it * 7).toByte() }
        val att = el(0x1941A469, el(0x61A7, el(0x466E, "Gandhi.ttf".toByteArray()) + el(0x4660, "application/x-truetype-font".toByteArray()) + el(0x465C, font)) +
            el(0x61A7, el(0x466E, "cover.jpg".toByteArray()) + el(0x4660, "image/jpeg".toByteArray()) + el(0x465C, ByteArray(10))))
        val cluster = el(0x1F43B675, ByteArray(500))
        // SeekHead points past the cluster to Attachments at the end of the segment
        fun seekHead(pos: Long) = el(0x114D9B74, el(0x4DBB, el(0x53AB, byteArrayOf(0x19, 0x41, 0xA4.toByte(), 0x69)) + el(0x53AC, byteArrayOf((pos shr 8).toByte(), pos.toByte()))))
        val sh0 = seekHead(0)
        val attPos = (sh0.size + cluster.size).toLong()
        val segBody = seekHead(attPos) + cluster + att
        val file = el(0x1A45DFA3, ByteArray(4)) + el(0x18538067, segBody)
        val f = File.createTempFile("lumia", ".mkv"); f.writeBytes(file); f.deleteOnExit()
        val fonts = MkvAttachments.read(f)
        assertEquals(1, fonts.size)
        assertEquals("Gandhi.ttf", fonts[0].first)
        assertArrayEquals(font, fonts[0].second)
        // garbage never throws
        val g = File.createTempFile("lumia", ".mkv"); g.writeBytes(ByteArray(64) { 0xFF.toByte() }); g.deleteOnExit()
        assertTrue(MkvAttachments.read(g).isEmpty())
    }

    // ---------------------------------------------------------------- 4. queue, frame step
    @Test fun naturalOrderForEpisodes() {
        val names = listOf("Show - 10.mkv", "Show - 2.mkv", "Show - 1.mkv", "show - 03.mkv")
        assertEquals(listOf("Show - 1.mkv", "Show - 2.mkv", "show - 03.mkv", "Show - 10.mkv"), names.sortedWith { a, b -> FolderQueue.naturalCompare(a, b) })
    }

    @Test fun frameStepLandsOnFrameStarts() {
        assertEquals(1017L, frameStepTarget(1000, 59.94f, 1))     // frame 60 starts at 1001.0, next frame 61 at 1017.68
        assertEquals(1001L, frameStepTarget(1017, 59.94f, -1))
        assertEquals(41L, frameStepTarget(0, 24f, 1))
        assertEquals(0L, frameStepTarget(10, 24f, -1))
        var t = 0L; repeat(240) { t = frameStepTarget(t, 23.976f, 1) }
        assertEquals(10_010L, t)                                  // 240 steps at 23.976 = 10.01 s, no drift
    }
}
