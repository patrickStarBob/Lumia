package bob.lumia.play.player

import bob.lumia.play.embed.EmbedBridge
import bob.lumia.play.embed.CapturedStream
import bob.lumia.play.embed.EmbedScripts
import bob.lumia.play.embed.ExtractedStream
import bob.lumia.play.embed.SniffCapture
import bob.lumia.play.embed.FingerprintProfile
import bob.lumia.play.embed.PrivacyShield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.0-alpha6: nocturne Direct Embed Bridge classification + privacy shields. */
class Alpha6Test {

    @Test fun classifyPlayable() {
        assertEquals("HLS", EmbedBridge.classifyPlayableRequestUrl("https://cdn.example.com/a/master.m3u8?tok=1")?.formatLabel)
        assertEquals("DASH", EmbedBridge.classifyPlayableRequestUrl("https://cdn.example.com/a/manifest.mpd")?.formatLabel)
        assertEquals("MP4", EmbedBridge.classifyPlayableRequestUrl("https://cdn.example.com/v/movie.mp4")?.formatLabel)
        assertEquals("WEBM", EmbedBridge.classifyPlayableRequestUrl("https://cdn.example.com/v/movie.webm")?.formatLabel)
        // chunks, trackers, private hosts, http and non-media are never captured
        assertNull(EmbedBridge.classifyPlayableRequestUrl("https://cdn.example.com/a/seg42.ts"))
        assertNull(EmbedBridge.classifyPlayableRequestUrl("https://cdn.example.com/a/seg42.m4s"))
        assertNull(EmbedBridge.classifyPlayableRequestUrl("https://www.google-analytics.com/x.m3u8"))
        assertNull(EmbedBridge.classifyPlayableRequestUrl("https://192.168.1.2/x.m3u8"))
        assertNull(EmbedBridge.classifyPlayableRequestUrl("http://cdn.example.com/x.m3u8"))
        assertNull(EmbedBridge.classifyPlayableRequestUrl("https://cdn.example.com/page.html"))
        assertNull(EmbedBridge.classifyPlayableRequestUrl("https://user:pass@cdn.example.com/x.m3u8"))
        // fake-extension manifests and more whole-file containers
        assertEquals("HLS", EmbedBridge.classifyPlayableRequestUrl("https://cdn.example.com/a/master.m3u8.jpg")?.formatLabel)
        assertEquals("DASH", EmbedBridge.classifyPlayableRequestUrl("https://cdn.example.com/a/manifest.mpd.txt")?.formatLabel)
        assertEquals("HLS", EmbedBridge.classifyPlayableRequestUrl("https://cdn.example.com/hls/master.txt")?.formatLabel)
        assertEquals("DASH", EmbedBridge.classifyPlayableRequestUrl("https://cdn.example.com/dash/manifest.json")?.formatLabel)
        assertEquals("HLS", EmbedBridge.classifyPlayableRequestUrl("https://cdn.example.com/a/list.m3u")?.formatLabel)
        assertEquals("MP4", EmbedBridge.classifyPlayableRequestUrl("https://cdn.example.com/v/movie.mov")?.formatLabel)
        assertEquals("FLV", EmbedBridge.classifyPlayableRequestUrl("https://cdn.example.com/v/movie.flv")?.formatLabel)
        // a manifest-named image outside a streaming path is still an image
        assertNull(EmbedBridge.classifyPlayableRequestUrl("https://cdn.example.com/img/master.jpg"))
    }

    @Test fun shieldHeaders() {
        for (h in listOf("Cookie", "X-Requested-With", "sec-ch-ua", "Sec-CH-UA-Platform", "X-Android-Cert",
            "x-device-id", "x-google-foo", "x-amzn-bar", "If-None-Match"))
            assertTrue(h, PrivacyShield.isHeaderBlocked(h))
        for (h in listOf("Range", "Accept", "User-Agent", "Referer", "Origin"))
            assertFalse(h, PrivacyShield.isHeaderBlocked(h))
    }

    @Test fun shieldValidate() {
        assertTrue(PrivacyShield.validateRemoteUrl("https://embed.example.com/e/abc"))
        assertFalse(PrivacyShield.validateRemoteUrl("http://embed.example.com/e/abc"))
        assertFalse(PrivacyShield.validateRemoteUrl("https://127.0.0.1/e/abc"))
        assertFalse(PrivacyShield.validateRemoteUrl("https://169.254.169.254/latest/meta-data"))
        assertFalse(PrivacyShield.validateRemoteUrl("https://user:pass@embed.example.com/e"))
    }

    @Test fun profiles() {
        assertEquals(FingerprintProfile.FIREFOX_DESKTOP, FingerprintProfile.fromId("firefox_desktop"))
        assertEquals(FingerprintProfile.FIREFOX_DESKTOP, FingerprintProfile.fromId("nonsense"))
        assertTrue(FingerprintProfile.entries.all { it.userAgent.isNotBlank() && !it.userAgent.contains("Android") })
    }

    @Test fun auditHostForms() {
        // WHATWG IPv4 tricks must read as local; query-string extensions must not classify
        assertTrue(UriPolicy.isLocalHost("0X7f.0.0.1"))
        assertTrue(UriPolicy.isLocalHost("0177.0.0.08"))
        assertFalse(PrivacyShield.validateRemoteUrl("https://%31%32%37.0.0.1/e"))
        assertNull(EmbedBridge.classifyPlayableRequestUrl("https://cdn.example.com/watch?next=a.mp4?x"))
    }

    @Test fun pauseAllMediaScript() {
        // handoff shutdown: every reachable video/audio is paused, same-origin iframes recursed
        val js = EmbedScripts.PAUSE_ALL_MEDIA
        assertTrue(js.contains("querySelectorAll('video,audio')"))
        assertTrue(js.contains("m.pause()"))
        assertTrue(js.contains("querySelectorAll('iframe')"))
        assertTrue(js.contains("contentDocument"))
    }

    @Test fun endpointPatternLearning() {
        // player.example.com/e/<id> -> resolver /api/source/<id> learned as /api/source/{id}
        val page = "https://player.example.com/e/abc123xyz"
        assertEquals("abc123xyz", EmbedBridge.embedIdOf(page))
        assertEquals("https://player.example.com/api/source/{id}",
            EmbedBridge.endpointTemplateFor(page, "https://player.example.com/api/source/abc123xyz"))
        // query-carried id, and a new video instantiates directly
        assertEquals("https://player.example.com/api/source?id={id}",
            EmbedBridge.endpointTemplateFor("https://player.example.com/embed?v=abc123xyz",
                "https://player.example.com/api/source?id=abc123xyz"))
        assertEquals("https://player.example.com/api/source/def456uvw",
            EmbedBridge.instantiateEndpoint("https://player.example.com/api/source/{id}",
                "https://player.example.com/e/def456uvw"))
        // signed/session parts, POST, subtitles and the stream itself never learn
        assertNull(EmbedBridge.endpointTemplateFor(page,
            "https://player.example.com/api/source/abc123xyz?token=deadbeefcafe1234"))
        assertNull(EmbedBridge.endpointTemplateFor(page,
            "https://player.example.com/api/9f8e7d6c5b4a3f2e/source/abc123xyz"))
        // a resolver on a separate API host does learn (many players resolve cross-site);
        // it is still https/public validated and carries only the page variable
        assertEquals("https://api.other.example.net/api/source/{id}",
            EmbedBridge.endpointTemplateFor(page, "https://api.other.example.net/api/source/abc123xyz"))
        assertEquals("https://api.other.example.net/api/source/def456uvw",
            EmbedBridge.instantiateEndpoint("https://api.other.example.net/api/source/{id}",
                "https://player.example.com/e/def456uvw"))
        assertNull(EmbedBridge.endpointTemplateFor(page,
            "https://player.example.com/api/source/abc123xyz", method = "POST"))
        assertNull(EmbedBridge.endpointTemplateFor(page,
            "https://player.example.com/api/subtitles/abc123xyz"))
        assertNull(EmbedBridge.endpointTemplateFor(page,
            "https://player.example.com/hls/abc123xyz/master.m3u8"))
        assertNull(EmbedBridge.endpointTemplateFor(page,
            "https://player.example.com/api/source/zzz999yyy"))   // not this video's id
        // multi-part embed (show/season/episode) learns positional variables and a new
        // episode instantiates directly — the shape that used to fall back every time
        val tv = "https://player.vidzee.example/embed/tv/95479/1/1"
        val tvTemplate = EmbedBridge.endpointTemplateFor(tv,
            "https://api.vidzee.example/streams/tv/95479/1/1?server=2")
        assertEquals("https://api.vidzee.example/streams/tv/{p2}/{p3}/{p4}?server=2", tvTemplate)
        assertEquals("https://api.vidzee.example/streams/tv/95479/1/2?server=2",
            EmbedBridge.instantiateEndpoint(tvTemplate!!, "https://player.vidzee.example/embed/tv/95479/1/2"))
        assertTrue(bob.lumia.play.embed.LearnedRule("vidzee.example", "HLS", "", "",
            endpointTemplate = tvTemplate).hasEndpoint())
        // a link whose shape the template does not fit instantiates to null (mismatch,
        // not an endpoint failure)
        assertNull(EmbedBridge.instantiateEndpoint(tvTemplate, "https://player.vidzee.example/embed/movie/123"))
        // parking needs repeated failures, lasts an hour, and one/two failures never park
        // (the old one-failure-parks-a-day rule turned learning off after any transient)
        fun ruleWith(failures: Int, successes: Int = 0) =
            bob.lumia.play.embed.LearnedRule("example.com", "HLS", "cdn.example.net", "/hls/*/master.m3u8",
                endpointTemplate = "https://player.example.com/api/source/{id}",
                endpointSuccess = successes, endpointFailures = failures, lastEndpointFailAt = 1_000_000L)
        assertTrue(ruleWith(1).endpointUsable(now = 1_000_000L + 60_000L))
        assertTrue(ruleWith(2).endpointUsable(now = 1_000_000L + 60_000L))
        assertFalse(ruleWith(3).endpointUsable(now = 1_000_000L + 60_000L))
        assertTrue(ruleWith(3).endpointUsable(now = 1_000_000L + 61L * 60_000L))
        assertTrue(ruleWith(4, successes = 3).endpointUsable(now = 1_000_000L + 60_000L))
    }

    @Test fun continuousSniffCapture() {
        fun cap(url: String, host: String) =
            CapturedStream(ExtractedStream(url, "HLS", "Sandbox Sniffer", host), "referer+origin", "", "https://player.example.com/e/abc")
        // first fetch captures, then changing server inside the embed player captures the
        // new server's stream too, newest first (the reported bug: it was ignored)
        var m = SniffCapture.merge(emptyList(), cap("https://cdn-a.example.net/hls/abc/master.m3u8?sig=1", "cdn-a.example.net"))
        assertEquals(SniffCapture.Outcome.ADDED, m.outcome)
        m = SniffCapture.merge(m.list, cap("https://cdn-b.example.org/dash/abc/manifest.mpd?sig=2", "cdn-b.example.org"))
        assertEquals(SniffCapture.Outcome.ADDED, m.outcome)
        assertEquals(listOf("cdn-b.example.org", "cdn-a.example.net"), m.list.map { it.stream.host })
        // same host, different path (another server/quality on one CDN) is also distinct
        m = SniffCapture.merge(m.list, cap("https://cdn-b.example.org/hls/xyz/master.m3u8", "cdn-b.example.org"))
        assertEquals(SniffCapture.Outcome.ADDED, m.outcome)
        assertEquals(3, m.list.size)
        // exact repeat (live playlist reload) changes nothing
        val dup = SniffCapture.merge(m.list, cap("https://cdn-b.example.org/hls/xyz/master.m3u8", "cdn-b.example.org"))
        assertEquals(SniffCapture.Outcome.DUPLICATE, dup.outcome)
        assertEquals(m.list, dup.list)
        // same host+path, rotated signed token: refreshed in place, order kept
        val ref = SniffCapture.merge(m.list, cap("https://cdn-a.example.net/hls/abc/master.m3u8?sig=99", "cdn-a.example.net"))
        assertEquals(SniffCapture.Outcome.REFRESHED, ref.outcome)
        assertEquals(m.list.map { it.stream.host }, ref.list.map { it.stream.host })
        assertTrue(ref.list.last().stream.url.endsWith("sig=99"))
        // list is capped, newest kept
        var many = emptyList<CapturedStream>()
        for (i in 1..20) many = SniffCapture.merge(many, cap("https://cdn$i.example.net/hls/$i/master.m3u8", "cdn$i.example.net")).list
        assertEquals(SniffCapture.MAX_CAPTURED, many.size)
        assertEquals("cdn20.example.net", many.first().stream.host)
    }

    @Test fun subtitleCapture() {
        // side-loaded caption files classify with language + label; streams/chunks do not
        val en = EmbedBridge.classifySubtitleRequestUrl("https://cdn.example.com/subs/movie.en.vtt?sig=1")
        assertEquals("vtt", en?.ext); assertEquals("en", en?.language)
        val hi = EmbedBridge.classifySubtitleRequestUrl("https://cdn.example.com/captions/hindi.srt")
        assertEquals("srt", hi?.ext); assertEquals("hi", hi?.language)
        val ass = EmbedBridge.classifySubtitleRequestUrl("https://cdn.example.com/a/track.ass?lang=ja")
        assertEquals("ass", ass?.ext); assertEquals("ja", ass?.language)
        assertNull(EmbedBridge.classifySubtitleRequestUrl("https://cdn.example.com/hls/master.m3u8"))
        assertNull(EmbedBridge.classifySubtitleRequestUrl("https://cdn.example.com/a/seg42.ts"))
        assertNull(EmbedBridge.classifySubtitleRequestUrl("http://cdn.example.com/subs/en.vtt"))
        assertNull(EmbedBridge.classifySubtitleRequestUrl("https://www.google-analytics.com/en.vtt"))
        // continuous capture: languages accumulate, repeats drop, token rotation refreshes
        var m = SniffCapture.mergeSubtitles(emptyList(), en!!)
        assertEquals(SniffCapture.Outcome.ADDED, m.second)
        m = SniffCapture.mergeSubtitles(m.first, hi!!)
        assertEquals(SniffCapture.Outcome.ADDED, m.second); assertEquals(2, m.first.size)
        val dup = SniffCapture.mergeSubtitles(m.first, en)
        assertEquals(SniffCapture.Outcome.DUPLICATE, dup.second); assertEquals(2, dup.first.size)
        val ref = SniffCapture.mergeSubtitles(m.first,
            EmbedBridge.classifySubtitleRequestUrl("https://cdn.example.com/subs/movie.en.vtt?sig=99")!!)
        assertEquals(SniffCapture.Outcome.REFRESHED, ref.second)
        assertTrue(ref.first.any { it.url.endsWith("sig=99") })
    }

    @Test fun pathHintGeneralizesIds() {
        // learned path hints must not store signed/id-like segments
        assertEquals("/hls/*/master.m3u8", EmbedBridge.generalizePath("/hls/9f8e7d6c5b4a3f2e1d0c/master.m3u8"))
        assertEquals("/v/*/movie.mp4", EmbedBridge.generalizePath("/v/123456/movie.mp4"))
        assertEquals("/embed/player", EmbedBridge.generalizePath("/embed/player"))
    }
}
