/*
 * Lumia Player: software video renderer on top of LumiaFfmpegVideoDecoder (our own code, Apache-2.0).
 * Used when MediaCodec cannot decode a track, or when the user picks "Software preferred".
 * Note: Media3 video effects (the Lumia shader chain) only run on the MediaCodec path, not here.
 */
package androidx.media3.decoder.ffmpeg;

import android.os.Handler;
import android.view.Surface;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.decoder.CryptoConfig;
import androidx.media3.decoder.VideoDecoderOutputBuffer;
import androidx.media3.exoplayer.DecoderReuseEvaluation;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.video.DecoderVideoRenderer;
import androidx.media3.exoplayer.video.VideoRendererEventListener;

@UnstableApi
public final class LumiaFfmpegVideoRenderer extends DecoderVideoRenderer {
  private static final int NUM_INPUT = 4, NUM_OUTPUT = 4;
  @Nullable private LumiaFfmpegVideoDecoder decoder;

  public LumiaFfmpegVideoRenderer(long allowedJoiningTimeMs, @Nullable Handler handler,
      @Nullable VideoRendererEventListener listener, int maxDroppedFramesToNotify) {
    super(allowedJoiningTimeMs, handler, listener, maxDroppedFramesToNotify);
  }

  @Override public String getName() { return "LumiaFfmpegVideoRenderer"; }

  /** 1.0-alpha3: decoder *input* timestamps feed the source fps detection (never output timing). */
  @Override
  protected void onQueueInputBuffer(androidx.media3.decoder.DecoderInputBuffer buffer) {
    super.onQueueInputBuffer(buffer);
    if (!buffer.isEndOfStream()) bob.lumia.play.player.InputPtsTap.onInput(buffer.timeUs);
  }

  @Override
  public @Capabilities int supportsFormat(Format format) {
    String mime = format.sampleMimeType;
    if (!MimeTypes.isVideo(mime)) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE);
    String codec = LumiaFfmpegVideoDecoder.codecFor(mime);
    if (codec == null || !FfmpegLibrary.hasDecoder(codec)) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE);
    if (format.cryptoType != C.CRYPTO_TYPE_NONE) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_DRM);
    return RendererCapabilities.create(C.FORMAT_HANDLED, ADAPTIVE_SEAMLESS, TUNNELING_NOT_SUPPORTED);
  }

  @Override
  protected LumiaFfmpegVideoDecoder createDecoder(Format format, @Nullable CryptoConfig cryptoConfig) throws FfmpegDecoderException {
    int inSize = format.maxInputSize != Format.NO_VALUE ? format.maxInputSize : 1 << 20;
    LumiaFfmpegVideoDecoder d = new LumiaFfmpegVideoDecoder(NUM_INPUT, NUM_OUTPUT, inSize, format);
    decoder = d;
    return d;
  }

  @Override
  protected void renderOutputBufferToSurface(VideoDecoderOutputBuffer outputBuffer, Surface surface) throws FfmpegDecoderException {
    if (decoder == null) throw new FfmpegDecoderException("No decoder");
    decoder.renderToSurface(outputBuffer, surface);
    outputBuffer.release();
  }

  @Override
  protected void setDecoderOutputMode(int outputMode) {
    if (decoder != null) decoder.setOutputMode(outputMode);
  }

  // DecoderRenderer releases the decoder on disable/release; drop our reference too, so a late
  // render/output-mode call can never touch the released native context.
  @Override
  public void onDisabled() {
    super.onDisabled();
    decoder = null;
  }

  // BaseRenderer.release() is final; onDisabled() above is the clear point (release disables first).

  @Override
  protected DecoderReuseEvaluation canReuseDecoder(String decoderName, Format oldFormat, Format newFormat) {
    // The native context bakes in the extradata at open time and is never reconfigured, so reuse is
    // only safe when mime, dimensions and every initialization-data byte are identical. (Same-size
    // but different SPS/PPS must not reuse.)
    boolean same = Util.areEqual(oldFormat.sampleMimeType, newFormat.sampleMimeType)
        && oldFormat.width == newFormat.width
        && oldFormat.height == newFormat.height
        && initializationDataEqual(oldFormat, newFormat);
    return new DecoderReuseEvaluation(decoderName, oldFormat, newFormat,
        same ? DecoderReuseEvaluation.REUSE_RESULT_YES_WITHOUT_RECONFIGURATION : DecoderReuseEvaluation.REUSE_RESULT_NO,
        same ? 0 : DecoderReuseEvaluation.DISCARD_REASON_INITIALIZATION_DATA_CHANGED);
  }

  private static boolean initializationDataEqual(Format a, Format b) {
    if (a.initializationData.size() != b.initializationData.size()) return false;
    for (int i = 0; i < a.initializationData.size(); i++) {
      if (!java.util.Arrays.equals(a.initializationData.get(i), b.initializationData.get(i))) return false;
    }
    return true;
  }
}
