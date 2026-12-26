package bob.lumia.play.player

import bob.lumia.play.SkipOp
import bob.lumia.play.embed.EmbedControlLogic
import bob.lumia.play.embed.EmbedInput
import bob.lumia.play.embed.Site
import bob.lumia.play.embed.TrackerBlocklist
import bob.lumia.play.subs.FontFile
import bob.lumia.play.subs.SubFont
import bob.lumia.play.ui.ThemeGallery
import bob.lumia.play.ui.ThemePalette
import org.junit.Assert.*
import org.junit.Test
import bob.lumia.play.player.StreamType.Kind as K
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** 1.0-alpha5: theme gallery, Skip OP, default subtitle font, Embed mode parsing / blocklist / controls. */
class Alpha5Test {
    // ---- themes
    @Test fun galleryHasTheTenThemesWithTags() {
        val expected = listOf("Obsidian Amber" to "Cinema", "Minimal Slate" to "Minimal", "Paper Editorial" to "Light",
            "Cyber Matrix" to "Futuristic", "Sakura Night" to "Anime", "Midnight Cyan" to "Futuristic", "Emerald Studio" to "Studio",
            "Solar Sunset" to "Anime", "Synth Violet" to "Futuristic", "Nordic Ice" to "Light")
        assertEquals(expected, ThemeGallery.themes.map { it.name to it.tag })
        assertEquals(10, ThemeGallery.themes.map { it.id }.toSet().size)
        // "Light" tagged themes are the light ones
        ThemeGallery.themes.forEach { assertEquals(it.name, it.tag == "Light", !it.dark) }
    }

    @Test fun palettesAreReadable() {
        for (t in ThemeGallery.themes) for (force in listOf(false, true)) {
            val p = ThemePalette.build(t, force)
            assertEquals(t.dark || force, p.dark)
            assertTrue("${t.name} text", ThemePalette.contrast(p.onBackground, p.background) >= 7.0)
            assertTrue("${t.name} primary", ThemePalette.contrast(p.primary, p.background) >= 3.0)
            assertTrue("${t.name} secondary", ThemePalette.contrast(p.secondary, p.background) >= 3.0)
            assertTrue("${t.name} onPrimary", ThemePalette.contrast(p.onPrimary, p.primary) >= 4.5)
            assertTrue("${t.name} onPrimaryContainer", ThemePalette.contrast(p.onPrimaryContainer, p.primaryContainer) >= 4.5)
            assertTrue("${t.name} onSurfaceVariant", ThemePalette.contrast(p.onSurfaceVariant, p.surfaceVariant) >= 4.5)
            if (force && !t.dark) assertTrue(ThemePalette.luminance(p.background) < 0.05)   // light theme on the player: dark surface
        }
    }

    @Test fun themeResolve() {
        assertEquals(ThemeGallery.DYNAMIC, ThemeGallery.resolve("", true, 33))      // alpha4 install, dynamic switch on
        assertEquals(ThemeGallery.SYSTEM, ThemeGallery.resolve("", false, 33))
        assertEquals(ThemeGallery.SYSTEM, ThemeGallery.resolve("dynamic", true, 29)) // no Material You before Android 12
        assertEquals("sakura_night", ThemeGallery.resolve("sakura_night", true, 33))
        assertEquals(ThemeGallery.SYSTEM, ThemeGallery.resolve("gone_theme", true, 33))
    }

    // ---- Skip OP
    @Test fun skipOpRange() {
        assertEquals(85, SkipOp.DEFAULT)
        assertEquals(30, SkipOp.clamp(5)); assertEquals(150, SkipOp.clamp(400)); assertEquals(90, SkipOp.clamp(90))
        assertEquals(85, SkipOp.fromSlider(86.9f)); assertEquals(150, SkipOp.fromSlider(149f)); assertEquals(30, SkipOp.fromSlider(0f))
    }

    // ---- subtitle font
    private fun fakeFont(magic: Int, names: List<Triple<Int, Int, String>>): ByteArray {
        // names: (platform, language, text) for nameID 1
        val strings = ByteArrayOutputStream(); val recs = ArrayList<IntArray>()
        for ((plat, lang, text) in names) {
            val b = if (plat == 1) text.toByteArray(Charsets.ISO_8859_1) else text.toByteArray(Charsets.UTF_16BE)
            recs += intArrayOf(plat, if (plat == 3) 1 else 0, lang, 1, b.size, strings.size()); strings.write(b)
        }
        val name = ByteArrayOutputStream(); DataOutputStream(name).apply {
            writeShort(0); writeShort(recs.size); writeShort(6 + 12 * recs.size)
            recs.forEach { r -> r.forEach { writeShort(it) } }
            write(strings.toByteArray())
        }
        val nameBytes = name.toByteArray()
        val out = ByteArrayOutputStream(); DataOutputStream(out).apply {
            writeInt(magic); writeShort(1); writeShort(16); writeShort(0); writeShort(0)
            writeInt(0x6E616D65); writeInt(0); writeInt(12 + 16); writeInt(nameBytes.size)
            write(nameBytes)
        }
        return out.toByteArray()
    }

    @Test fun fontFamilyPrefersWindowsEnglish() {
        val f = fakeFont(0x00010000, listOf(Triple(1, 0, "Mac Name"), Triple(3, 0x411, "日本語名"), Triple(3, 0x409, "Noto Sans JP")))
        assertEquals(FontFile.Kind.TTF, FontFile.sniff(f))
        assertEquals("Noto Sans JP", FontFile.familyName(f))
        val otf = fakeFont(0x4F54544F, listOf(Triple(1, 0, "Only Mac")))
        assertEquals(FontFile.Kind.OTF, FontFile.sniff(otf))
        assertEquals("Only Mac", FontFile.familyName(otf))
    }

    @Test fun fontRejectsJunk() {
        assertNull(FontFile.sniff("hello world, not a font".toByteArray()))
        assertNull(FontFile.familyName(ByteArray(8)))
        val truncated = fakeFont(0x00010000, listOf(Triple(3, 0x409, "Cut"))).copyOf(30)
        assertNull(FontFile.familyName(truncated))
        assertEquals("sans-serif", SubFont.libassFamily(SubFont.SYSTEM, ""))
        assertEquals("serif", SubFont.libassFamily(SubFont.SERIF, ""))
        assertEquals("monospace", SubFont.libassFamily(SubFont.MONO, ""))
        assertEquals("Noto Sans JP", SubFont.libassFamily(SubFont.FILE, "Noto Sans JP"))
        assertEquals("sans-serif", SubFont.libassFamily(SubFont.FILE, ""))
    }

    // ---- embed input
    private fun ok(s: String) = EmbedInput.parse(s) as? EmbedInput.Result.Ok ?: throw AssertionError("expected ok: $s")

    @Test fun embedParsesUrlsAndIframes() {
        assertEquals("https://player.example.com/e/abc?x=1&y=2", ok("  https://player.example.com/e/abc?x=1&y=2 ").url)
        val i = ok("""<iframe width="560" height="315" src="https://www.example.org/embed/XYZ?start=10&amp;rel=0" allowfullscreen></iframe>""")
        assertEquals("https://www.example.org/embed/XYZ?start=10&rel=0", i.url)
        assertEquals("www.example.org", i.host); assertEquals("https://www.example.org", i.origin)
        assertEquals("https://v.example.net/1", ok("<IFRAME SRC='https://v.example.net/1'></IFRAME>").url)
        assertEquals("https://v.example.net/2", ok("<iframe src=//v.example.net/2 frameborder=0>").url)
        assertEquals("https://a.example.com:8443", ok("https://a.example.com:8443/x").origin)
        assertTrue(EmbedInput.parse("https://my_cdn.example.com/e/1") is EmbedInput.Result.Error) // audit: underscore host rejected
    }

    @Test fun embedRejectsUnsafeInput() {
        listOf("http://example.com/e/1", "javascript:alert(1)", "file:///sdcard/x.html", "<iframe src=\"http://x.com\">",
            "<div>no iframe</div>", "<iframe width=1>", "https://user:pw@example.com/", "https://localhost/e", "https://127.0.0.1/",
            "https://2130706433/", "https://0x7f.1/", "https://10.0.0.5/", "https://192.168.1.1/", "https://[::1]/", "https://[fd00::1]/",
            "https://[::ffff:192.168.0.1]/", "https://169.254.169.254/latest", "https://printer.local/", "https://metadata.google.internal/", "")
            .forEach { assertTrue(it, EmbedInput.parse(it) is EmbedInput.Result.Error) }
    }

    @Test fun localHostDetection() {
        assertTrue(UriPolicy.isLocalHost("127.1")); assertTrue(UriPolicy.isLocalHost("0177.0.0.1")); assertTrue(UriPolicy.isLocalHost("172.20.1.1"))
        assertTrue(UriPolicy.isLocalHost("100.64.0.1")); assertTrue(UriPolicy.isLocalHost("[fe80::1%25wlan0]")); assertTrue(UriPolicy.isLocalHost("::"))
        assertTrue(UriPolicy.isLocalHost("64:ff9b::a00:1")); assertTrue(UriPolicy.isLocalHost("LOCALHOST."))
        assertFalse(UriPolicy.isLocalHost("8.8.8.8")); assertFalse(UriPolicy.isLocalHost("172.32.0.1")); assertFalse(UriPolicy.isLocalHost("example.com"))
        assertFalse(UriPolicy.isLocalHost("2001:4860:4860::8888")); assertFalse(UriPolicy.isLocalHost("10.example.com"))
        assertEquals(0x7F000001L, UriPolicy.parseIpv4("127.0.0.1")); assertNull(UriPolicy.parseIpv4("1.2.3.4.5")); assertNull(UriPolicy.parseIpv4("256.1.1.1"))
    }

    // ---- blocklist / site
    @Test fun trackerBlocklist() {
        assertTrue(TrackerBlocklist.isBlocked("www.google-analytics.com")); assertTrue(TrackerBlocklist.isBlocked("securepubads.g.doubleclick.net"))
        assertTrue(TrackerBlocklist.isBlocked("POPADS.NET.")); assertFalse(TrackerBlocklist.isBlocked("notdoubleclick.net"))
        assertFalse(TrackerBlocklist.isBlocked("www.youtube.com")); assertFalse(TrackerBlocklist.isBlocked("cdn.jsdelivr.net")); assertFalse(TrackerBlocklist.isBlocked(null))
        assertTrue(Site.same("player.example.co.uk", "www.example.co.uk")); assertFalse(Site.same("a.example.co.uk", "b.other.co.uk"))
        assertTrue(Site.same("embed.host.com", "host.com")); assertFalse(Site.same("host.com", "evil-host.com"))
    }

    // ---- controls
    @Test fun controlsPickAndStatus() {
        val f = mapOf(
            "top" to EmbedControlLogic.FrameState(hasVideo = false, isMain = true, seenAtMs = 1000),
            "ad" to EmbedControlLogic.FrameState(hasVideo = true, playing = false, durSec = 15.0, seenAtMs = 1000),
            "main" to EmbedControlLogic.FrameState(hasVideo = true, playing = true, durSec = 1400.0, seenAtMs = 1000))
        assertEquals("main", EmbedControlLogic.pick(f))
        assertNull(EmbedControlLogic.pick(mapOf("top" to EmbedControlLogic.FrameState(hasVideo = false))))
        assertEquals(setOf("main"), EmbedControlLogic.dropStale(f + ("main" to f["main"]!!.copy(seenAtMs = 9000)), 9500).keys)
        assertEquals(EmbedControlLogic.Status.AVAILABLE, EmbedControlLogic.status(true, true, 0))
        assertEquals(EmbedControlLogic.Status.SEARCHING, EmbedControlLogic.status(false, true, 2000))
        assertEquals(EmbedControlLogic.Status.UNAVAILABLE, EmbedControlLogic.status(false, true, 7000))
        assertEquals(EmbedControlLogic.Status.UNAVAILABLE, EmbedControlLogic.status(false, false, 0))
        assertEquals(0.0, EmbedControlLogic.seekTarget(5.0, 100.0, -10.0), 1e-9)
        assertEquals(99.5, EmbedControlLogic.seekTarget(95.0, 100.0, 85.0), 1e-9)
        assertEquals(185.0, EmbedControlLogic.seekTarget(100.0, -1.0, 85.0), 1e-9)   // live: no end
        assertEquals("{\"k\":\"seekBy\",\"s\":-10.0}", EmbedControlLogic.cmd("seekBy", -10.0))
        assertEquals("{\"k\":\"alert\"}", EmbedControlLogic.cmd("al\"ert"))
    }

    // ---- stream type auto-detection (stream URL dialog)
    @Test fun streamTypeByExtension() {
        assertEquals(K.HLS, StreamType.fromExtension("https://cdn.example.com/live/master.M3U8?token=abc#t=1"))
        assertEquals(K.DASH, StreamType.fromExtension("https://cdn.example.com/v/manifest.mpd"))
        assertEquals(K.SS, StreamType.fromExtension("https://ss.example.com/video.ism/Manifest"))
        assertEquals(K.SS, StreamType.fromExtension("https://ss.example.com/video.isml"))
        assertEquals(K.PROGRESSIVE, StreamType.fromExtension("https://files.example.com/movie.mkv"))
        assertEquals(K.UNKNOWN, StreamType.fromExtension("https://api.example.com/play?id=42&fmt=.m3u8"))  // query ignored
        assertEquals(K.UNKNOWN, StreamType.fromExtension("https://example.com/stream/42"))
        assertEquals(K.UNKNOWN, StreamType.fromExtension("https://example.com/"))
    }

    @Test fun streamTypeByContentType() {
        assertEquals(K.HLS, StreamType.fromContentType("application/vnd.apple.mpegurl"))
        assertEquals(K.HLS, StreamType.fromContentType("application/x-mpegURL; charset=UTF-8"))
        assertEquals(K.HLS, StreamType.fromContentType("audio/mpegurl"))
        assertEquals(K.DASH, StreamType.fromContentType("Application/DASH+XML"))
        assertEquals(K.PROGRESSIVE, StreamType.fromContentType("video/mp4"))
        assertEquals(K.PROGRESSIVE, StreamType.fromContentType("audio/aac"))
        assertEquals(K.UNKNOWN, StreamType.fromContentType("application/octet-stream"))
        assertEquals(K.UNKNOWN, StreamType.fromContentType("text/plain"))
        assertEquals(K.UNKNOWN, StreamType.fromContentType(null))
    }

    @Test fun streamTypeByBytesAndMime() {
        assertEquals(K.HLS, StreamType.fromBytes("\uFEFF  #EXTM3U\n#EXT-X-VERSION:3".toByteArray()))
        assertEquals(K.DASH, StreamType.fromBytes("<?xml version=\"1.0\"?>\n<!-- gen --><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\">".toByteArray()))
        assertEquals(K.UNKNOWN, StreamType.fromBytes(byteArrayOf(0, 0, 0, 0x20, 0x66, 0x74, 0x79, 0x70)))   // mp4 ftyp: progressive by default
        assertEquals(K.UNKNOWN, StreamType.fromBytes(ByteArray(0)))
        assertEquals("application/x-mpegURL", StreamType.mimeFor(StreamType.Result(K.HLS, "x")))
        assertEquals("application/dash+xml", StreamType.mimeFor(StreamType.Result(K.DASH, "x")))
        assertNull(StreamType.mimeFor(StreamType.Result(K.SS, "x"), ssAvailable = false))
        assertEquals("application/vnd.ms-sstr+xml", StreamType.mimeFor(StreamType.Result(K.SS, "x"), ssAvailable = true))
        assertEquals("video/mp4", StreamType.mimeFor(StreamType.Result(K.PROGRESSIVE, "content-type", "video/mp4")))
        assertNull(StreamType.mimeFor(StreamType.Result(K.PROGRESSIVE, "default")))
        val r = StreamType.Result(K.PROGRESSIVE, "content-type", "video/webm")
        assertEquals(r, StreamType.decode(StreamType.encode(r)))
        assertNull(StreamType.decode("BOGUS|x"))
        assertTrue(StreamType.Result(K.SS, "extension").line(ssAvailable = false).contains("progressive"))
    }
}
