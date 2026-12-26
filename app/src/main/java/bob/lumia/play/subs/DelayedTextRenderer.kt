package bob.lumia.play.subs

import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream

/**
 * Wraps Media3's TextRenderer and shifts the clock it sees, so subtitles can be delayed (+) or advanced (-).
 * Positive delay = subtitles appear later. Works for embedded and side-loaded tracks alike.
 */
@UnstableApi
class DelayedTextRenderer(private val inner: Renderer) : Renderer by inner {
    companion object {
        @Volatile var delayUs: Long = 0
    }

    override fun enable(configuration: RendererConfiguration, formats: Array<out Format>, stream: SampleStream, positionUs: Long,
                        joining: Boolean, mayRenderStartOfStream: Boolean, startPositionUs: Long, offsetUs: Long,
                        mediaPeriodId: MediaSource.MediaPeriodId) {
        inner.enable(configuration, formats, stream, positionUs - delayUs, joining, mayRenderStartOfStream, startPositionUs, offsetUs, mediaPeriodId)
    }

    override fun resetPosition(positionUs: Long) = inner.resetPosition(positionUs - delayUs)

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) = inner.render(positionUs - delayUs, elapsedRealtimeUs)
}
