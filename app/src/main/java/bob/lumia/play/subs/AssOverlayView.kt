package bob.lumia.play.subs

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.Choreographer
import android.view.View
import androidx.media3.common.util.UnstableApi
import bob.lumia.play.Settings
import bob.lumia.play.player.PlayerHolder

/**
 * Draws libass output above the video. It sits inside PlayerView's content frame, so its size is the video's
 * on-screen rectangle on every path (Lumia on/off, hardware or FFmpeg decoding) and in picture-in-picture, where it
 * simply renders at the small window size. Each vsync it reads the player clock (minus the subtitle delay) on the UI
 * thread, asks the libass thread to render that time, and copies only the changed rows into its bitmap.
 */
@UnstableApi
class AssOverlayView(ctx: Context) : View(ctx), Choreographer.FrameCallback {
    private var bmp: Bitmap? = null
    private var attached = false
    private var inFlight = false
    private var needBlit = false
    private var lastT = Long.MIN_VALUE
    private var lastGen = -1
    private var sizeKey = ""
    private var shown = false
    /** Engine epoch the pending blit belongs to; a recreate invalidates it. */
    private var blitEpoch = -1
    /** Larger text in picture-in-picture, like the Media3 subtitle view. */
    var pip = false

    init { setWillNotDraw(false); isClickable = false; isFocusable = false }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); attached = true; Choreographer.getInstance().postFrameCallback(this) }

    override fun onDetachedFromWindow() {
        attached = false
        Choreographer.getInstance().removeFrameCallback(this)
        releaseBitmap()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val b = bmp
        if (b != null && (b.width != w || b.height != h)) releaseBitmap()
    }

    /** Recycle the frame bitmap; a render still in flight must not blit into it afterwards. */
    private fun releaseBitmap() {
        bmp?.recycle(); bmp = null
        shown = false; needBlit = false; blitEpoch = -1
        lastT = Long.MIN_VALUE; sizeKey = ""
    }

    /** Blit only into a live bitmap of exactly the view's size, from the engine epoch that rendered it. */
    private fun tryBlit(): Boolean {
        val b = bmp ?: return false
        if (b.isRecycled || b.width != width || b.height != height) return false
        if (!AssEngine.blit(b, blitEpoch)) return false
        needBlit = false; shown = true; invalidate()
        return true
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!attached) return
        Choreographer.getInstance().postFrameCallback(this)
        val p = PlayerHolder.player
        val h = if (AssEngine.active) AssEngine.handle() else 0L
        // Native frame buffer caps at 8192 per side; never allocate a bitmap libass cannot fill.
        if (p == null || h == 0L || width <= 0 || height <= 0 || width > 8192 || height > 8192) { hideContent(); return }
        // size: overlay = video rectangle; storage = the video's own size (keeps libass's aspect maths right)
        val vf = p.videoFormat
        val sw = vf?.width ?: 0; val sh = vf?.height ?: 0
        val scale = Settings.subSize.value * (if (pip) 1.3f else 1f)
        // Epoch in the key: a recreated engine has no size yet and must be re-set even at the same view size.
        val key = "$width x $height / $sw x $sh / $scale / ${AssEngine.epoch()}"
        if (key != sizeKey) {
            sizeKey = key
            val w = width; val hh = height
            val old = bmp
            if (old == null || old.isRecycled || old.width != w || old.height != hh) {
                bmp = Bitmap.createBitmap(w, hh, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.TRANSPARENT) }
                shown = false; needBlit = false
                old?.recycle()
            }
            AssEngine.setSize(w, hh, sw, sh, scale)
            lastT = Long.MIN_VALUE
        }
        if (bmp == null) return
        if (needBlit) tryBlit()
        if (inFlight) return
        val t = p.currentPosition - DelayedTextRenderer.delayUs / 1000
        val gen = AssEngine.generation.get()
        if (t == lastT && gen == lastGen) return
        lastT = t; lastGen = gen; inFlight = true
        AssEngine.requestRender(t) { r, ep ->
            post {
                inFlight = false
                if (!attached) return@post
                if (r == 1) { needBlit = true; blitEpoch = ep; tryBlit() }
            }
        }
    }

    private fun hideContent() {
        if (shown) { bmp?.takeIf { !it.isRecycled }?.eraseColor(Color.TRANSPARENT); shown = false; invalidate() }
        lastT = Long.MIN_VALUE; sizeKey = ""
    }

    override fun onDraw(canvas: Canvas) {
        val b = bmp ?: return
        if (shown && !b.isRecycled && b.width == width && b.height == height) canvas.drawBitmap(b, 0f, 0f, null)
    }
}
