package bob.lumia.play.player

import android.content.Context
import android.os.Handler
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener

/** Decoder input timestamps (playback thread) for the source fps detection; see SourceFps.kt. */
object InputPtsTap {
    @Volatile var sink: ((Long) -> Unit)? = null
    @JvmStatic fun onInput(timeUs: Long) { sink?.invoke(timeUs) }
}

/** Media3's MediaCodec video renderer, plus the input-timestamp tap (same constructor DefaultRenderersFactory uses). */
@UnstableApi
class PtsTapVideoRenderer(
    ctx: Context, adapterFactory: MediaCodecAdapter.Factory, selector: MediaCodecSelector, joiningMs: Long,
    fallback: Boolean, handler: Handler?, listener: VideoRendererEventListener?,
) : MediaCodecVideoRenderer(ctx, adapterFactory, selector, joiningMs, fallback, handler, listener, 50) {
    /*
     * alpha4: tap here, not in onQueueInputBuffer. MediaCodecRenderer.feedInputBuffer calls this for every sample read
     * from the source, *before* it may skip non-reference samples that precede the start/seek position (those never
     * reach onQueueInputBuffer, which would leave e.g. only I/P frames of an I-B-P stream and read half the rate).
     * It is input-side, so output drops / GPU load cannot throttle it.
     */
    override fun shouldSkipDecoderInputBuffer(buffer: DecoderInputBuffer): Boolean {
        if (!buffer.isEndOfStream) InputPtsTap.onInput(buffer.timeUs)
        return super.shouldSkipDecoderInputBuffer(buffer)
    }
}
