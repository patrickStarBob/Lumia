package bob.lumia.play.player

import android.content.pm.ActivityInfo

/*
 * Pure logic of the player (no Android views, no ExoPlayer), kept here so it can be unit tested on the JVM:
 * display aspect from a track Format, orientation choice, the rotate-button cycle, error text, the transient-error
 * retry policy and the order of a decoder/pipeline rebuild. See app/src/test/.../PlayerLogicTest.kt.
 */

/** Display aspect (width / height) of a video: coded size, pixel aspect ratio and container rotation. 0 = unknown. */
fun displayAspectOf(width: Int, height: Int, pixelRatio: Float, rotationDegrees: Int): Float {
    if (width <= 0 || height <= 0) return 0f
    val par = if (pixelRatio > 0f && pixelRatio.isFinite()) pixelRatio else 1f
    val w = width * par
    val r = ((rotationDegrees % 360) + 360) % 360
    return if (r == 90 || r == 270) height / w else w / height
}

/** Manual rotation, cycled by the player's rotate button. Kept for the app session (process lifetime). */
enum class RotateMode(val label: String) {
    AUTO("Rotation: follow video"), LANDSCAPE("Rotation: landscape"), PORTRAIT("Rotation: portrait");
    fun next(): RotateMode = entries[(ordinal + 1) % entries.size]
}

/** requestedOrientation for a rotate mode and the video's display aspect (0 = not known yet). */
fun orientationFor(mode: RotateMode, aspect: Float): Int = when (mode) {
    RotateMode.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    RotateMode.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
    RotateMode.AUTO -> when {
        aspect <= 0f -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        aspect >= 1f -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
    }
}

/**
 * Human-readable cause chain: "Code / ClassName: message / ClassName: message" with the top stack frame of the root
 * cause. A null message never prints "null": the exception's class name stands in for it.
 */
fun describeCauseChain(codeName: String, error: Throwable?, extra: List<String> = emptyList()): String {
    val sb = StringBuilder(codeName)
    var c: Throwable? = error
    var root: Throwable? = null
    val seen = HashSet<Throwable>()
    while (c != null && seen.add(c)) {
        val msg = c.message?.takeIf { it.isNotBlank() && it != "null" }
        sb.append(" / ").append(c.javaClass.simpleName.ifEmpty { c.javaClass.name })
        if (msg != null) sb.append(": ").append(msg.take(300))
        root = c
        c = c.cause
    }
    extra.filter { it.isNotBlank() }.forEach { sb.append(" / ").append(it) }
    root?.stackTrace?.firstOrNull()?.let { f -> sb.append(" @ ").append(f.className.substringAfterLast('.')).append('.').append(f.methodName).append(':').append(f.lineNumber) }
    return sb.toString()
}

/** Short text for the user: first two parts of the chain, no stack frame. */
fun shortCause(full: String): String = full.substringBefore(" @ ").split(" / ").take(3).joinToString(" / ").take(160)

/**
 * Retry policy for non-decoder playback errors (network hiccups, transient pipeline errors). A recovery is silent at
 * first; only when it keeps failing (or fails often) does the user see a red error.
 *  - retry immediately once, then 1 s, 2 s, 4 s, 8 s (5 tries);
 *  - the counter only resets after 10 s of good playback, so a loop of failures cannot hide forever.
 */
class RetryPolicy(private val maxRetries: Int = 5, private val stableMs: Long = 10_000) {
    var retries = 0; private set
    private var readyAt = -1L

    fun onReady(nowMs: Long) { readyAt = nowMs }
    fun onNewItem() { retries = 0; readyAt = -1L }

    sealed class Decision {
        data class Retry(val delayMs: Long, val attempt: Int, val showToUser: Boolean) : Decision()
        object GiveUp : Decision()
    }

    fun onError(nowMs: Long): Decision {
        if (readyAt >= 0 && nowMs - readyAt >= stableMs) retries = 0
        readyAt = -1L
        if (retries >= maxRetries) return Decision.GiveUp
        retries++
        val delay = if (retries == 1) 0L else 1000L shl (retries - 2)
        // the first silent retry fixes the transient ones; tell the user from the second try on
        return Decision.Retry(delay, retries, showToUser = retries >= 2)
    }
}

/**
 * Order of a decoder / Lumia pipeline rebuild. The output Surface can only have one producer: the FFmpeg path connects it
 * as a CPU producer (ANativeWindow_lock) and keeps it connected for as long as that Surface lives, the Lumia path as an
 * EGL producer. So: detach the surface, release the old player (and its effects pipeline) completely, give the new
 * player a NEW surface (new SurfaceView), then restore the position.
 */
interface RebuildOps {
    fun captureState(): Triple<Long, Boolean, Boolean>   // position, playWhenReady, has item
    fun detachSurface()
    fun releaseOld()
    fun newSurface()
    fun buildNew()
    fun restore(positionMs: Long, playWhenReady: Boolean)
}

fun runRebuild(ops: RebuildOps, keepPosition: Boolean) {
    val (pos, pwr, hasItem) = ops.captureState()
    ops.detachSurface()
    ops.releaseOld()
    ops.newSurface()
    ops.buildNew()
    if (keepPosition && hasItem) ops.restore(pos, pwr)
}

/** Edge colours for ambient mode from a 16x9 ARGB sample (top row first): left, right, top, bottom, centre (RGB 0..1). */
fun ambientEdges(px: IntArray): Array<FloatArray> {
    require(px.size >= 16 * 9)
    fun avg(x0: Int, x1: Int, y0: Int, y1: Int): FloatArray {
        var r = 0; var g = 0; var b = 0; var n = 0
        for (y in y0..y1) for (x in x0..x1) { val p = px[y * 16 + x]; r += (p shr 16) and 255; g += (p shr 8) and 255; b += p and 255; n++ }
        val k = 0.85f / 255f / n   // keep it dim so the glow never outshines the picture
        return floatArrayOf(r * k, g * k, b * k)
    }
    return arrayOf(avg(0, 2, 0, 8), avg(13, 15, 0, 8), avg(0, 15, 0, 1), avg(0, 15, 7, 8), avg(4, 11, 2, 6))
}

/**
 * Frame step target (1.0-alpha3): the start time of the frame [dir] frames away from the one at [posMs], for a source
 * at [fps]. Media3 renders the first frame at or after an exact seek target, so the target is the frame's own start
 * (rounded down), never a point inside the previous frame.
 */
fun frameStepTarget(posMs: Long, fps: Float, dir: Int): Long {
    val d = 1000.0 / (if (fps > 0f) fps else 30f)
    val k = Math.round(posMs / d) + dir
    return maxOf(0L, Math.floor(k * d + 1e-6).toLong())
}
