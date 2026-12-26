package bob.lumia.play.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.LumiaFfmpegVideoRenderer
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.video.VideoRendererEventListener
import bob.lumia.play.audio.StableVolumeProcessor
import androidx.media3.exoplayer.text.TextRenderer
import bob.lumia.play.subs.AssRenderer
import bob.lumia.play.subs.DelayedTextRenderer
import bob.lumia.play.subs.LibAss

/**
 * Renderers: MediaCodec first, then FFmpeg (EXTENSION_RENDERER_MODE_ON), or FFmpeg first (PREFER) for "software
 * preferred" and for the automatic retry after a hardware decoder fails. Audio goes through Stable volume.
 * The text renderer is wrapped for subtitle delay; libass (AssRenderer) comes before it for ASS/SSA.
 */
@UnstableApi
class LumiaRenderersFactory(ctx: Context, private val extMode: Int, private val stableVolume: StableVolumeProcessor) : DefaultRenderersFactory(ctx) {
    init {
        setExtensionRendererMode(extMode)
        setEnableDecoderFallback(true)
    }

    override fun buildVideoRenderers(context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
                                     enableDecoderFallback: Boolean, eventHandler: Handler, eventListener: VideoRendererEventListener,
                                     allowedVideoJoiningTimeMs: Long, out: ArrayList<Renderer>) {
        // Media3's MediaCodec video renderer (same arguments as DefaultRenderersFactory), with the decoder-input
        // timestamp tap for source fps detection. No other extension video renderers exist in this app.
        out.add(PtsTapVideoRenderer(context, codecAdapterFactory, mediaCodecSelector, allowedVideoJoiningTimeMs, enableDecoderFallback, eventHandler, eventListener))
        if (extensionRendererMode == EXTENSION_RENDERER_MODE_OFF || !FfmpegLibrary.isAvailable()) return
        val sw = LumiaFfmpegVideoRenderer(allowedVideoJoiningTimeMs, eventHandler, eventListener, 50)
        if (extensionRendererMode == EXTENSION_RENDERER_MODE_PREFER) out.add(0, sw) else out.add(sw)
    }

    override fun buildTextRenderers(context: Context, output: TextOutput, outputLooper: Looper, extensionRendererMode: Int, out: ArrayList<Renderer>) {
        // libass first: it claims ASS/SSA tracks when it is the selected ASS renderer (Settings), else declines them
        if (LibAss.loaded) out.add(AssRenderer())
        val tmp = ArrayList<Renderer>()
        super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, tmp)
        // subtitles are no longer parsed during extraction (libass needs the raw ASS events), so Media3's text
        // renderer decodes the samples itself (its legacy SubtitleDecoder path: SRT, SSA, VTT, TTML, PGS, ...)
        tmp.forEach { (it as? TextRenderer)?.experimentalSetLegacyDecodingEnabled(true); out.add(DelayedTextRenderer(it)) }
    }

    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
        DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .setAudioProcessors(arrayOf(stableVolume))
            .build()
}
