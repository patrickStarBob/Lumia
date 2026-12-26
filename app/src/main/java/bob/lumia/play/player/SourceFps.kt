package bob.lumia.play.player

import java.util.Locale

/*
 * Source frame rate detection (1.0-alpha3, bug fix; 1.0-alpha4, PTS cross-check).
 *
 * alpha3 bug: Auto picked the 30 fps chain (Mali HQ, ~31 ms/frame) on a 60 fps video because the rate came from
 * output-side meters (frames released / frames the GPU processed), which read ~30 once the GPU saturated.
 *
 * alpha4 bug: alpha3 still picked Mali HQ on John's 60 fps file. The decoder-input PTS reading was the *last* tier, so
 * any metadata tier that returned ~30 won outright. The metadata tiers are nominal or derived numbers, not timing:
 *   container   MediaExtractor KEY_FRAME_RATE: the container's nominal rate (MKV FrameRate / DefaultDuration, MP4
 *               sample count / track duration). Field-vs-frame confusion (H.264 VUI time_scale halving, a muxer that
 *               wrote the field duration) gives exactly half; an edit list or wrong track duration skews it too.
 *   frames/dur  MediaMetadataRetriever frame count / duration (wrong count => wrong rate).
 *   CAPTURE_FRAMERATE ("com.android.capture.fps") is a recording-time value, not the stored stream rate: removed.
 * Now the PTS median is ALWAYS measured (first 32 decoder input buffers, taken before Media3 skips any buffer), and
 * when it disagrees with the best metadata value by more than 10%, PTS wins. Auto may re-pick the chain once when
 * that verdict arrives. Stats show the chosen value, the pts reading and every metadata reading.
 *
 * Metadata order of trust: format (Format.frameRate) > container (KEY_FRAME_RATE) > frames/dur > ffprobe (always
 * empty: libavformat is not shipped) > manifest (HLS FRAME-RATE / DASH @frameRate). Output / render timing is never used.
 */
enum class FpsSource(val tag: String) { FORMAT("format"), CONTAINER("container"), FRAMECOUNT("frames/dur"), FFPROBE("ffprobe"), MANIFEST("manifest"), PTS("pts") }

/** Thread-safe collector for one item. Writers: main thread (format, manifest), IO thread (container), renderer thread (pts). */
class SourceFpsResolver {
    private val values = arrayOfNulls<Float>(FpsSource.entries.size)
    private val pts = LongArray(PTS_SAMPLES)
    private var ptsCount = 0
    private var ptsDone = false

    @Synchronized fun reset() { values.fill(null); ptsCount = 0; ptsDone = false }

    /** Records a rate from [src]; returns true when it is valid and new. */
    @Synchronized fun offer(src: FpsSource, fps: Float?): Boolean {
        val v = sanitize(fps) ?: return false
        if (values[src.ordinal] == v) return false
        values[src.ordinal] = v
        return true
    }

    /** Decoder input timestamp (microseconds). Returns the PTS rate once, when enough samples were seen. */
    @Synchronized fun onInputPts(ptsUs: Long): Float? {
        if (ptsDone) return null
        if (ptsCount < pts.size) pts[ptsCount++] = ptsUs
        if (ptsCount < pts.size) return null
        ptsDone = true
        val r = fpsFromPts(pts.copyOf(ptsCount))
        if (r != null) values[FpsSource.PTS.ordinal] = r
        return r
    }

    /** Feeds one decoder input timestamp; true when this sample completed the PTS measurement (sane rate or not). */
    @Synchronized fun onInputSample(ptsUs: Long): Boolean {
        if (ptsDone) return false
        onInputPts(ptsUs)
        return ptsDone
    }

    /** True once the PTS median has been taken (whether or not it gave a sane rate). */
    @Synchronized fun ptsFinal(): Boolean = ptsDone

    @Synchronized fun ptsRate(): Float? = values[FpsSource.PTS.ordinal]

    /** Best metadata (non-PTS) rate and its tier. */
    @Synchronized fun bestMeta(): Pair<Float, FpsSource>? {
        for (s in FpsSource.entries) if (s != FpsSource.PTS) values[s.ordinal]?.let { return it to s }
        return null
    }

    /** Best known rate: metadata, unless the measured PTS rate disagrees with it by more than 10% (then PTS). */
    @Synchronized fun best(): Pair<Float, FpsSource>? = pick(bestMeta(), values[FpsSource.PTS.ordinal])

    /** "src fps 60 (pts) · pts 60 · container 30" for the stats overlay. */
    @Synchronized fun statsLine(): String {
        val b = best() ?: return statsLine(null)
        val sb = StringBuilder(statsLine(b))
        val p = values[FpsSource.PTS.ordinal]
        sb.append(" · pts ").append(if (p != null) fmt(p) else if (ptsDone) "n/a" else "…")
        for (s in FpsSource.entries) if (s != FpsSource.PTS) values[s.ordinal]?.let { sb.append(" · ").append(s.tag).append(' ').append(fmt(it)) }
        return sb.toString()
    }

    companion object {
        const val PTS_SAMPLES = 32
        /** PTS overrides metadata when they differ by more than this fraction. */
        const val PTS_TOLERANCE = 0.10f

        fun pick(meta: Pair<Float, FpsSource>?, pts: Float?): Pair<Float, FpsSource>? {
            if (pts == null) return meta
            if (meta == null) return pts to FpsSource.PTS
            return if (kotlin.math.abs(pts - meta.first) > meta.first * PTS_TOLERANCE) pts to FpsSource.PTS else meta
        }

        /** Rates outside 5..300 fps are container junk (0, 90000, 1000 for VFR "time base" values). */
        fun sanitize(f: Float?): Float? = if (f != null && f.isFinite() && f >= 5f && f <= 300f) f else null

        /** Median of the positive deltas between sorted timestamps. Null when the samples do not give a sane rate. */
        fun fpsFromPts(samples: LongArray): Float? {
            if (samples.size < 8) return null
            val s = samples.sortedArray()
            val d = ArrayList<Long>(s.size)
            for (i in 1 until s.size) { val x = s[i] - s[i - 1]; if (x in 1..1_000_000) d += x }
            if (d.size < 6) return null
            d.sort()
            val med = if (d.size % 2 == 1) d[d.size / 2].toDouble() else (d[d.size / 2 - 1] + d[d.size / 2]) / 2.0
            return sanitize((1e6 / med).toFloat())?.let(::snap)
        }

        /** Snaps a measured rate to the nearest common rate (60 stays 60, 59.95 becomes 59.94) when it is within 0.3%. */
        fun snap(f: Float): Float {
            val common = floatArrayOf(23.976f, 24f, 25f, 29.97f, 30f, 47.952f, 48f, 50f, 59.94f, 60f, 100f, 119.88f, 120f, 144f, 240f)
            val c = common.minBy { kotlin.math.abs(f - it) }
            return if (kotlin.math.abs(f - c) <= c * 0.003f) c else f
        }

        /** "src fps 59.94 (container)" for the stats overlay. */
        fun statsLine(best: Pair<Float, FpsSource>?): String =
            if (best == null) "src fps ? (detecting)" else String.format(Locale.US, "src fps %s (%s)", fmt(best.first), best.second.tag)

        fun fmt(f: Float): String = if (kotlin.math.abs(f - Math.round(f)) < 0.005f) Math.round(f).toString() else String.format(Locale.US, "%.3f", f).trimEnd('0').trimEnd('.')

        /** FRAME-RATE attribute of an HLS EXT-X-STREAM-INF line (also accepts other attribute lists). */
        fun hlsFrameRate(line: String): Float? =
            Regex("""(?:^|[,:])FRAME-RATE=([0-9.]+)""").find(line)?.groupValues?.get(1)?.toFloatOrNull()?.let(::sanitize)

        /** DASH @frameRate: "30", "30000/1001". */
        fun dashFrameRate(attr: String?): Float? {
            if (attr.isNullOrBlank()) return null
            val p = attr.trim().split('/')
            val v = if (p.size == 2) p[0].toFloatOrNull()?.let { n -> p[1].toFloatOrNull()?.takeIf { it > 0 }?.let { n / it } } else p[0].toFloatOrNull()
            return sanitize(v)
        }

        /** Frame count / duration from MediaMetadataRetriever (both as strings). */
        fun fromFrameCount(frames: String?, durationMs: String?): Float? {
            val n = frames?.toLongOrNull() ?: return null
            val d = durationMs?.toLongOrNull() ?: return null
            if (n < 10 || d < 500) return null
            return sanitize((n * 1000.0 / d).toFloat())?.let(::snap)
        }
    }
}

/**
 * Auto mode's chain choice by source fps (never by load: John's rule, no auto-lowering). Starts on Mali 60 v2 while the
 * rate is unknown, decides once when a rate is known, and may re-pick once more when the decoder-input PTS verdict
 * arrives (alpha4: metadata can be wrong, PTS is the check). So at most two switches per item, no flip-flopping.
 */
class AutoChainLatch {
    /** null = not decided yet (running the unknown-fps default). */
    var decidedHq: Boolean? = null; private set
    private var ptsApplied = false

    fun reset() { decidedHq = null; ptsApplied = false }

    /** Whether Auto should use the 30 fps (HQ) chain, given the best source fps (0 = unknown) and whether the PTS
     *  reading is final (measured, or failed). */
    fun hqFor(fps: Float, ptsFinal: Boolean = false): Boolean {
        val d = decidedHq
        if (d != null && (ptsApplied || !ptsFinal)) return d
        if (fps <= 0f) { if (ptsFinal) ptsApplied = true; return d ?: false }   // unknown: Mali 60 v2
        val hq = fps <= 31f
        decidedHq = hq
        if (ptsFinal) ptsApplied = true
        return hq
    }
}
