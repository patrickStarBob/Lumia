package bob.lumia.play.player

import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** Edge colours of the current frame (left, right, top, bottom, centre). */
data class AmbientColors(val l: Color, val r: Color, val t: Color, val b: Color, val c: Color)

private val BLACK = AmbientColors(Color.Black, Color.Black, Color.Black, Color.Black, Color.Black)

/** One background thread for PixelCopy callbacks and the colour math (never on the main thread). */
private val ambientThread: Handler by lazy { Handler(HandlerThread("lumia-ambient").apply { start() }.looper) }

/**
 * YouTube-style ambient mode, built to be cheap on Mali. Every 250 ms we get a 16x9 sample of the current frame:
 *  - Lumia (hardware) path: ShaderChainEffect draws its output into a 64x36 target and reads it back asynchronously
 *    through a PBO on the GL thread (no stall, no PixelCopy of a GL-fed SurfaceView);
 *  - plain / FFmpeg path: PixelCopy scales the SurfaceView down to 16x9 on a background thread.
 * Edge columns/rows are averaged (144 pixels) and Compose animates five colours into soft radial gradients behind
 * the letterboxed video. No blur pass.
 */
@Composable
fun AmbientGlow(surface: () -> SurfaceView?, active: Boolean, modifier: Modifier = Modifier) {
    var target by remember { mutableStateOf(BLACK) }
    val currentSurface by rememberUpdatedState(surface)   // the SurfaceView is replaced on every player rebuild
    DisposableEffect(active) {
        PlayerHolder.setAmbientSampling(active)
        onDispose { PlayerHolder.setAmbientSampling(false) }
    }
    LaunchedEffect(active) {
        if (!active || Build.VERSION.SDK_INT < 24) { target = BLACK; return@LaunchedEffect }
        val bmp = Bitmap.createBitmap(16, 9, Bitmap.Config.ARGB_8888)
        val px = IntArray(16 * 9)
        run {
            while (true) {
                val fromGl = PlayerHolder.ambientSample()
                val colors: AmbientColors? = if (fromGl != null) withContext(Dispatchers.Default) { toColors(fromGl) } else {
                    val sv = currentSurface()
                    if (sv != null && sv.holder.surface?.isValid == true && sv.width > 0) suspendCancellableCoroutine { cont ->
                        runCatching {
                            PixelCopy.request(sv, bmp, { r ->
                                val c = if (r == PixelCopy.SUCCESS) { bmp.getPixels(px, 0, 16, 0, 0, 16, 9); toColors(px) } else null
                                if (cont.isActive) cont.resume(c)
                            }, ambientThread)
                        }.onFailure { if (cont.isActive) cont.resume(null) }
                    } else null
                }
                if (colors != null) target = colors
                delay(250)
            }
        }   // bmp is not recycled: a PixelCopy may still be writing into it when this is cancelled
    }
    val spec = tween<Color>(700)
    val l by animateColorAsState(target.l, spec, label = "l")
    val r by animateColorAsState(target.r, spec, label = "r")
    val t by animateColorAsState(target.t, spec, label = "t")
    val b by animateColorAsState(target.b, spec, label = "b")
    val c by animateColorAsState(target.c, spec, label = "c")
    Canvas(modifier.fillMaxSize()) {
        val w = size.width; val hh = size.height; val rad = maxOf(w, hh) * 0.75f
        drawRect(Color.Black)
        drawRect(Brush.radialGradient(listOf(c.copy(alpha = 0.35f), Color.Transparent), Offset(w / 2, hh / 2), rad))
        drawRect(Brush.radialGradient(listOf(l.copy(alpha = 0.75f), Color.Transparent), Offset(0f, hh / 2), rad * 0.8f))
        drawRect(Brush.radialGradient(listOf(r.copy(alpha = 0.75f), Color.Transparent), Offset(w, hh / 2), rad * 0.8f))
        drawRect(Brush.radialGradient(listOf(t.copy(alpha = 0.6f), Color.Transparent), Offset(w / 2, 0f), rad * 0.7f))
        drawRect(Brush.radialGradient(listOf(b.copy(alpha = 0.6f), Color.Transparent), Offset(w / 2, hh), rad * 0.7f))
    }
}

private fun toColors(px: IntArray): AmbientColors {
    val e = ambientEdges(px)
    fun c(a: FloatArray) = Color(a[0], a[1], a[2])
    return AmbientColors(c(e[0]), c(e[1]), c(e[2]), c(e[3]), c(e[4]))
}
