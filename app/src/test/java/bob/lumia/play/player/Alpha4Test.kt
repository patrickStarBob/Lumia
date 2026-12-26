package bob.lumia.play.player

import org.junit.Assert.*
import org.junit.Test

/** 1.0-alpha4: decoder-input PTS always measured and wins over metadata that is off by more than 10%. */
class Alpha4Test {
    private fun feed(r: SourceFpsResolver, fps: Double, n: Int = SourceFpsResolver.PTS_SAMPLES): Boolean {
        var done = false
        for (i in 0 until n) done = r.onInputSample((i * 1e6 / fps).toLong()) || done
        return done
    }

    @Test fun ptsOverridesHalfRateMetadata() {
        val r = SourceFpsResolver()
        r.offer(FpsSource.CONTAINER, 30f)                     // nominal container rate, wrong by 2x
        assertEquals(30f to FpsSource.CONTAINER, r.best())
        assertTrue(feed(r, 60.0))
        assertEquals(60f to FpsSource.PTS, r.best())
        r.offer(FpsSource.FORMAT, 29.97f)                     // even the top tier loses when PTS disagrees
        assertEquals(FpsSource.PTS, r.best()!!.second)
    }

    @Test fun metadataKeptWhenPtsAgreesWithin10Percent() {
        val r = SourceFpsResolver()
        r.offer(FpsSource.FORMAT, 23.976f)
        feed(r, 24.0)
        assertEquals(23.976f to FpsSource.FORMAT, r.best())
        assertEquals(24f, r.ptsRate()!!, 0f)
        assertEquals(SourceFpsResolver.pick(25f to FpsSource.FORMAT, 27.4f)!!.second, FpsSource.FORMAT)   // 9.6%: keep
        assertEquals(SourceFpsResolver.pick(25f to FpsSource.FORMAT, 27.6f)!!.second, FpsSource.PTS)      // 10.4%: pts
    }

    @Test fun ptsMeasuredOnceAndReportedOnce() {
        val r = SourceFpsResolver()
        assertFalse(feed(r, 60.0, SourceFpsResolver.PTS_SAMPLES - 1))
        assertFalse(r.ptsFinal())
        assertTrue(r.onInputSample(999_999_999L))             // the 32nd sample completes it
        assertTrue(r.ptsFinal())
        assertFalse(r.onInputSample(1_000_000_000L))           // later samples are ignored
    }

    @Test fun ptsFinalEvenWhenUnusable() {
        val r = SourceFpsResolver()
        var done = false
        for (i in 0 until SourceFpsResolver.PTS_SAMPLES) done = r.onInputSample(0L) || done   // all equal: no rate
        assertTrue(done); assertTrue(r.ptsFinal()); assertNull(r.ptsRate())
    }

    @Test fun statsShowChosenPtsAndMetadata() {
        val r = SourceFpsResolver()
        assertEquals("src fps ? (detecting)", r.statsLine())
        r.offer(FpsSource.CONTAINER, 30f)
        assertEquals("src fps 30 (container) · pts … · container 30", r.statsLine())
        feed(r, 60.0)
        assertEquals("src fps 60 (pts) · pts 60 · container 30", r.statsLine())
        r.offer(FpsSource.FRAMECOUNT, 60f)
        assertEquals("src fps 60 (pts) · pts 60 · container 30 · frames/dur 60", r.statsLine())
    }

    @Test fun latchRepicksOnceWhenPtsDisagrees() {
        val l = AutoChainLatch()
        assertFalse(l.hqFor(0f, false))          // unknown: Mali 60 v2
        assertTrue(l.hqFor(30f, false))          // wrong metadata: HQ
        assertTrue(l.hqFor(30f, false))
        assertFalse(l.hqFor(60f, true))          // PTS verdict: one re-pick to Mali 60 v2
        assertFalse(l.hqFor(24f, true))          // locked for the item
        assertFalse(l.hqFor(24f, false))
        l.reset()
        assertTrue(l.hqFor(24f, true))           // PTS first: decided and locked at once
        assertTrue(l.hqFor(60f, true))
        l.reset()
        assertFalse(l.hqFor(0f, true))           // PTS unusable, no metadata yet: stay on 60 v2
        assertTrue(l.hqFor(25f, true))           // metadata later: one decision
        assertTrue(l.hqFor(60f, true))
    }
}
