package bob.lumia.play.player

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.runtime.Composable
import kotlin.math.abs

/** Callbacks for the player's touch layer. All coordinates are in px of the gesture area. */
interface GestureSink {
    fun onHorizontalStart() {}
    fun onHorizontalDrag(dxFraction: Float) {}     // total drag as fraction of width
    fun onHorizontalEnd() {}
    fun onVerticalStart(leftSide: Boolean) {}
    fun onVerticalDrag(leftSide: Boolean, dyFraction: Float) {}   // incremental, up = positive, fraction of height
    fun onVerticalEnd() {}
    fun onPinch(zoom: Float) {}
    fun onPinchEnd() {}
}

/** One gesture loop for seek / brightness / volume swipes and pinch zoom; taps are handled separately. */
@Composable
fun Modifier.playerDragGestures(enabled: Boolean, sink: GestureSink): Modifier {
    val slop = LocalViewConfiguration.current.touchSlop
    if (!enabled) return this
    return this.pointerInput(sink) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var mode = 0      // 0 undecided, 1 horizontal, 2 vertical, 3 pinch
            var total = Offset.Zero
            val left = down.position.x < size.width / 2f
            // finally: the end callback fires exactly once however the gesture ends — fingers up,
            // pointer cancellation (awaitPointerEvent throws), the composable leaving composition,
            // or a sink callback throwing. Without it a cancelled seek/volume drag left the UI
            // stuck mid-gesture with the preview never committed or dismissed.
            try {
            while (true) {
                val ev = awaitPointerEvent()
                val pressed = ev.changes.filter { it.pressed }
                if (pressed.isEmpty()) break
                if (pressed.size >= 2 && mode != 1 && mode != 2) {
                    mode = 3
                    sink.onPinch(ev.calculateZoom())
                    ev.changes.forEach { it.consume() }
                    continue
                }
                if (mode == 3) { ev.changes.forEach { it.consume() }; continue }
                val ch = ev.changes.first()
                val d = ch.positionChange()
                total += d
                if (mode == 0 && total.getDistance() > slop * 1.5f) {
                    mode = if (abs(total.x) > abs(total.y)) 1 else 2
                    if (mode == 1) sink.onHorizontalStart() else sink.onVerticalStart(left)
                }
                when (mode) {
                    1 -> { sink.onHorizontalDrag(total.x / size.width); ch.consume() }
                    2 -> { sink.onVerticalDrag(left, -d.y / size.height); ch.consume() }
                }
            }
            } finally {
                when (mode) { 1 -> sink.onHorizontalEnd(); 2 -> sink.onVerticalEnd(); 3 -> sink.onPinchEnd() }
            }
        }
    }
}
