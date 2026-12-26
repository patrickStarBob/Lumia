/*
 * Lumia Player: FFmpeg software video decoder for Media3 (our own code; Apache-2.0 like the Media3 FFmpeg glue).
 * FFmpeg itself (LGPL-2.1+) is linked dynamically from libavcodec.so / libavutil.so.
 */
package androidx.media3.decoder.ffmpeg;

import android.view.Surface;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.decoder.SimpleDecoder;
import androidx.media3.decoder.VideoDecoderOutputBuffer;
import java.nio.ByteBuffer;
import java.util.List;

@UnstableApi
public final class LumiaFfmpegVideoDecoder
    extends SimpleDecoder<DecoderInputBuffer, VideoDecoderOutputBuffer, FfmpegDecoderException> {

  private final String codecName;
  private long ctx;
  private volatile int outputMode = C.VIDEO_OUTPUT_MODE_NONE;

  public LumiaFfmpegVideoDecoder(int numInputBuffers, int numOutputBuffers, int initialInputBufferSize, Format format)
      throws FfmpegDecoderException {
    super(new DecoderInputBuffer[numInputBuffers], new VideoDecoderOutputBuffer[numOutputBuffers]);
    if (!FfmpegLibrary.isAvailable()) throw new FfmpegDecoderException("FFmpeg native library not loaded");
    String name = codecFor(format.sampleMimeType);
    if (name == null) throw new FfmpegDecoderException("No FFmpeg decoder for " + format.sampleMimeType);
    codecName = name;
    int threads = Math.max(1, Math.min(4, nCpuCount()));
    ctx = nInit(codecName, extradata(format.initializationData), threads);
    if (ctx == 0) throw new FfmpegDecoderException("Failed to open FFmpeg decoder " + codecName);
    setInitialInputBufferSize(initialInputBufferSize);
  }

  /** Media3 MIME type to FFmpeg decoder name, for the decoders compiled into our build. */
  @Nullable
  public static String codecFor(@Nullable String mime) {
    if (mime == null) return null;
    switch (mime) {
      case MimeTypes.VIDEO_H264: return "h264";
      case MimeTypes.VIDEO_H265: return "hevc";
      case MimeTypes.VIDEO_VP8: return "vp8";
      case MimeTypes.VIDEO_VP9: return "vp9";
      case MimeTypes.VIDEO_MP4V: return "mpeg4";
      case MimeTypes.VIDEO_MPEG2: return "mpeg2video";
      case MimeTypes.VIDEO_MPEG: return "mpeg1video";
      case MimeTypes.VIDEO_H263: return "h263";
      default: return null;
    }
  }

  @Nullable
  private static byte[] extradata(List<byte[]> init) {
    if (init == null || init.isEmpty()) return null;
    long total = 0;
    for (byte[] b : init) { if (b == null) return null; total += b.length; }
    if (total == 0 || total > (16 << 20)) return null;   // codec config is tiny; refuse absurd sizes
    int n = (int) total;
    byte[] out = new byte[n];
    int o = 0;
    for (byte[] b : init) { System.arraycopy(b, 0, out, o, b.length); o += b.length; }
    return out;
  }

  @Override public String getName() { return "ffmpeg-sw-" + codecName; }

  public void setOutputMode(int mode) { outputMode = mode; }

  @Override protected DecoderInputBuffer createInputBuffer() {
    return new DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT);
  }

  @Override protected VideoDecoderOutputBuffer createOutputBuffer() {
    return new VideoDecoderOutputBuffer(this::releaseOutputBuffer);
  }

  @Override protected void releaseOutputBuffer(VideoDecoderOutputBuffer buffer) { super.releaseOutputBuffer(buffer); }

  @Override protected FfmpegDecoderException createUnexpectedDecodeException(Throwable error) {
    return new FfmpegDecoderException("Unexpected decode error", error);
  }

  // EOS drain: SimpleDecoder never calls decode() for the end-of-stream buffer (it flags the output
  // itself), and the native side has no flush-packet entry point, so frames still delayed inside the
  // codec at EOS cannot be drained from Java without replacing SimpleDecoder and the JNI surface.
  // Frames already decoded into the native queue are returned by empty-input decode() calls.
  @Nullable
  @Override
  protected FfmpegDecoderException decode(DecoderInputBuffer input, VideoDecoderOutputBuffer output, boolean reset) {
    if (ctx == 0) return new FfmpegDecoderException("FFmpeg " + codecName + " decoder already released");
    if (reset) nFlush(ctx);
    ByteBuffer data = input.data;
    int size = data == null ? 0 : data.limit();
    output.init(input.timeUs, outputMode, null);
    int r = nDecode(ctx, data, size, input.timeUs, input.isKeyFrame(), output);
    if (r == -2) return new FfmpegDecoderException("FFmpeg " + codecName + " decode failed");
    if (r != 0) {
      output.shouldBeSkipped = true;   // decoder delay (B-frame reorder / frame threads) or a broken packet
    } else {
      output.format = input.format;
      if (!isAtLeastOutputStartTimeUs(output.timeUs)) output.shouldBeSkipped = true;
    }
    return null;
  }

  @Override public void release() {
    super.release();
    long c = ctx; ctx = 0;   // clear first: a second release() must not double-free the native context
    if (c != 0) nRelease(c);
  }

  /** Draws one decoded frame to the surface (YV12 through ANativeWindow). */
  public void renderToSurface(VideoDecoderOutputBuffer out, Surface surface) throws FfmpegDecoderException {
    if (ctx == 0 || surface == null || !surface.isValid()
        || out.mode != C.VIDEO_OUTPUT_MODE_SURFACE_YUV || out.data == null
        || out.yuvStrides == null || out.yuvStrides.length < 2
        || out.width <= 0 || out.height <= 0 || out.width > 16384 || out.height > 16384) {
      throw new FfmpegDecoderException("Invalid output mode");
    }
    int yStride = out.yuvStrides[0];
    int uvStride = out.yuvStrides[1];
    int chromaHeight = (out.height + 1) / 2;
    // Strides must cover a row and the buffer must hold Y + U + V; checked in long math before JNI
    // (the native side re-checks against the direct buffer capacity).
    if (yStride < out.width || uvStride < (out.width + 1) / 2
        || out.data.capacity() < (long) yStride * out.height + 2L * uvStride * chromaHeight) {
      throw new FfmpegDecoderException("Invalid YUV strides");
    }
    if (nRender(ctx, surface, out.data, out.width, out.height, yStride, uvStride) != 0) {
      throw new FfmpegDecoderException("Buffer render failed");
    }
  }

  private native long nInit(String codecName, @Nullable byte[] extradata, int threads);
  private native int nDecode(long ctx, @Nullable ByteBuffer data, int size, long ptsUs, boolean key, VideoDecoderOutputBuffer out);
  private native void nFlush(long ctx);
  private native void nRelease(long ctx);
  private native int nRender(long ctx, Surface surface, ByteBuffer data, int width, int height, int yStride, int uvStride);
  private static native int nCpuCount();
}
