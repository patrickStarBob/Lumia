package bob.lumia.play.player

import android.content.pm.ActivityInfo
import bob.lumia.play.ShaderChainEffect
import org.junit.Assert.*
import org.junit.Test

class PlayerLogicTest {

    // ---- bug 1: shape from the track Format (HW/effects path never gets onVideoSizeChanged)
    @Test fun aspectFromFormat() {
        assertEquals(16f / 9f, displayAspectOf(1920, 1080, 1f, 0), 1e-4f)
        assertEquals(9f / 16f, displayAspectOf(1920, 1080, 1f, 90), 1e-4f)      // phone video stored rotated
        assertEquals(16f / 9f, displayAspectOf(1920, 1080, 1f, 180), 1e-4f)
        assertEquals(9f / 16f, displayAspectOf(1920, 1080, 1f, -90), 1e-4f)
        assertEquals(16f / 9f, displayAspectOf(720, 576, 64f / 45f, 0), 1e-3f)  // anamorphic PAL DVD
        assertEquals(0f, displayAspectOf(0, 1080, 1f, 0), 0f)
        assertEquals(4f / 3f, displayAspectOf(640, 480, Float.NaN, 0), 1e-4f)   // NO_VALUE pixel ratio -> square
    }

    @Test fun orientationAutoFollowsVideo() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, orientationFor(RotateMode.AUTO, 16f / 9f))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, orientationFor(RotateMode.AUTO, 9f / 16f))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, orientationFor(RotateMode.AUTO, 0f))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, orientationFor(RotateMode.AUTO, 1f))
    }

    // ---- bug 5: rotate button cycle
    @Test fun rotateCycle() {
        assertEquals(RotateMode.LANDSCAPE, RotateMode.AUTO.next())
        assertEquals(RotateMode.PORTRAIT, RotateMode.LANDSCAPE.next())
        assertEquals(RotateMode.AUTO, RotateMode.PORTRAIT.next())
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, orientationFor(RotateMode.PORTRAIT, 16f / 9f))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, orientationFor(RotateMode.LANDSCAPE, 9f / 16f))
    }

    // ---- bug 2: no more "null" in the error text
    @Test fun causeChainNeverPrintsNull() {
        val e = RuntimeException(java.util.NoSuchElementException())
        val s = describeCauseChain("ERROR_CODE_UNSPECIFIED", e, listOf("decoder c2.unisoc.avc.decoder"))
        assertFalse(s, s.contains("null"))
        assertTrue(s, s.contains("NoSuchElementException"))
        assertTrue(s, s.contains("c2.unisoc.avc.decoder"))
        assertTrue(s, s.contains(" @ "))
        assertFalse(shortCause(s).contains(" @ "))
    }

    @Test fun causeChainSurvivesCycles() {
        val a = IllegalStateException("a"); val b = IllegalStateException("b", a); a.initCause(b)
        assertTrue(describeCauseChain("X", a).length < 500)
    }

    @Test fun retryIsSilentFirstThenVisibleThenGivesUp() {
        val r = RetryPolicy()
        var t = 0L
        val first = r.onError(t) as RetryPolicy.Decision.Retry
        assertEquals(0L, first.delayMs); assertFalse(first.showToUser)          // transient: silent instant retry
        r.onReady(t + 500)
        val second = r.onError(t + 3_000) as RetryPolicy.Decision.Retry          // fails again quickly: counted
        assertTrue(second.showToUser); assertEquals(1000L, second.delayMs)
        repeat(3) { r.onError(t + 4_000) }
        assertEquals(RetryPolicy.Decision.GiveUp, r.onError(t + 5_000))
        // after 10 s of good playback the counter resets
        t = 100_000; r.onReady(t)
        val again = r.onError(t + 11_000) as RetryPolicy.Decision.Retry
        assertEquals(1, again.attempt); assertFalse(again.showToUser)
    }

    // ---- bug 3: rebuild order (surface detached and old player released BEFORE the new one exists; new surface)
    @Test fun rebuildOrder() {
        val log = mutableListOf<String>()
        val ops = object : RebuildOps {
            override fun captureState() = Triple(83_000L, true, true).also { log += "capture" }
            override fun detachSurface() { log += "detach" }
            override fun releaseOld() { log += "release" }
            override fun newSurface() { log += "surface" }
            override fun buildNew() { log += "build" }
            override fun restore(positionMs: Long, playWhenReady: Boolean) { log += "restore:$positionMs:$playWhenReady" }
        }
        runRebuild(ops, keepPosition = true)
        assertEquals(listOf("capture", "detach", "release", "surface", "build", "restore:83000:true"), log)
        log.clear(); runRebuild(ops, keepPosition = false)
        assertEquals(listOf("capture", "detach", "release", "surface", "build"), log)
    }

    // ---- ambient: GL readback (bottom-up) to a 16x9 top-down sample, then edges
    @Test fun ambientDownsampleFlipsRows() {
        val w = 64; val h = 36
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            val o = (y * w + x) * 4
            val bottom = y < h / 2                  // GL row 0 = bottom of the picture: make the bottom red
            rgba[o] = if (bottom) 200.toByte() else 0; rgba[o + 2] = if (bottom) 0 else 200.toByte(); rgba[o + 3] = -1
        }
        val px = ShaderChainEffect.downsampleAmbient(rgba, w, h)
        assertEquals(16 * 9, px.size)
        assertEquals(200, (px[8 * 16] shr 16) and 255)   // last row (bottom) is red
        assertEquals(200, px[0] and 255)                  // first row (top) is blue
        val e = ambientEdges(px)
        assertTrue(e[3][0] > e[3][2])                    // bottom edge red
        assertTrue(e[2][2] > e[2][0])                    // top edge blue
    }

    // ---- security: file:// into private storage is refused
    @Test fun privatePaths() {
        val roots = listOf("/data/user/0/bob.lumia.play", "/data/data/bob.lumia.play")
        assertTrue(UriPolicy.isPrivate("/data/data/bob.lumia.play/shared_prefs/lumia10_resume.xml", roots))
        assertTrue(UriPolicy.isPrivate("/data/user/0/bob.lumia.play", roots))
        assertTrue(UriPolicy.isPrivate("/data/user/10/bob.lumia.play/files/x", roots))
        assertTrue(UriPolicy.isPrivate("/data/user_de/0/bob.lumia.play/x", roots))
        assertFalse(UriPolicy.isPrivate("/data/user/0/bob.lumia.playfoo/x", roots))
        assertFalse(UriPolicy.isPrivate("/storage/emulated/0/Movies/a.mkv", roots))
    }
}
