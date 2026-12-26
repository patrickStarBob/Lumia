package bob.lumia.play.player;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.StreamKey;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.exoplayer.FormatHolder;
import androidx.media3.exoplayer.LoadingInfo;
import androidx.media3.exoplayer.SeekParameters;
import androidx.media3.exoplayer.source.MediaPeriod;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.SampleStream;
import androidx.media3.exoplayer.source.TrackGroupArray;
import androidx.media3.exoplayer.source.WrappingMediaSource;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
import androidx.media3.exoplayer.upstream.Allocator;
import java.io.IOException;
import java.util.List;

/**
 * Lumia Player (1.0-alpha3): shifts every sample of a child source by a fixed offset, for the audio delay of an
 * external audio track merged next to the video (MergingMediaSource). Positive offset = the audio plays later.
 * Our own small version of the idea behind Media3's package-private TimeOffsetMediaPeriod; seeks and track
 * selections always report the requested position, as MergingMediaPeriod requires of every child.
 */
@UnstableApi
public final class OffsetMediaSource extends WrappingMediaSource {
  private final long offsetUs;

  public OffsetMediaSource(MediaSource source, long offsetUs) {
    super(source);
    this.offsetUs = offsetUs;
  }

  @Override
  public MediaPeriod createPeriod(MediaPeriodId id, Allocator allocator, long startPositionUs) {
    MediaPeriod inner = mediaSource.createPeriod(id, allocator, Math.max(0, startPositionUs - offsetUs));
    return offsetUs == 0 ? inner : new OffsetPeriod(inner, offsetUs);
  }

  @Override
  public void releasePeriod(MediaPeriod mediaPeriod) {
    mediaSource.releasePeriod(mediaPeriod instanceof OffsetPeriod ? ((OffsetPeriod) mediaPeriod).inner : mediaPeriod);
  }

  static final class OffsetPeriod implements MediaPeriod, MediaPeriod.Callback {
    final MediaPeriod inner;
    final long off;
    @Nullable private Callback callback;

    OffsetPeriod(MediaPeriod inner, long off) { this.inner = inner; this.off = off; }

    private long in(long t) { return Math.max(0, t - off); }
    private long out(long t) { return t == C.TIME_UNSET || t == C.TIME_END_OF_SOURCE ? t : t + off; }

    @Override public void prepare(Callback callback, long positionUs) { this.callback = callback; inner.prepare(this, in(positionUs)); }
    @Override public void maybeThrowPrepareError() throws IOException { inner.maybeThrowPrepareError(); }
    @Override public TrackGroupArray getTrackGroups() { return inner.getTrackGroups(); }
    @Override public List<StreamKey> getStreamKeys(List<ExoTrackSelection> trackSelections) { return inner.getStreamKeys(trackSelections); }

    @Override
    public long selectTracks(ExoTrackSelection[] selections, boolean[] mayRetainStreamFlags,
        SampleStream[] streams, boolean[] streamResetFlags, long positionUs) {
      SampleStream[] childStreams = new SampleStream[streams.length];
      for (int i = 0; i < streams.length; i++) {
        OffsetStream s = (OffsetStream) streams[i];
        childStreams[i] = s != null ? s.child : null;
      }
      inner.selectTracks(selections, mayRetainStreamFlags, childStreams, streamResetFlags, in(positionUs));
      for (int i = 0; i < streams.length; i++) {
        SampleStream c = childStreams[i];
        if (c == null) streams[i] = null;
        else if (streams[i] == null || ((OffsetStream) streams[i]).child != c) streams[i] = new OffsetStream(c, off);
      }
      return positionUs;
    }

    @Override public void discardBuffer(long positionUs, boolean toKeyframe) { inner.discardBuffer(in(positionUs), toKeyframe); }
    @Override public long readDiscontinuity() { return out(inner.readDiscontinuity()); }
    @Override public long seekToUs(long positionUs) { inner.seekToUs(in(positionUs)); return positionUs; }
    @Override public long getAdjustedSeekPositionUs(long positionUs, SeekParameters p) { return positionUs; }
    @Override public long getBufferedPositionUs() { return out(inner.getBufferedPositionUs()); }
    @Override public long getNextLoadPositionUs() { return out(inner.getNextLoadPositionUs()); }
    @Override public boolean continueLoading(LoadingInfo info) {
      return inner.continueLoading(info.buildUpon().setPlaybackPositionUs(in(info.playbackPositionUs)).build());
    }
    @Override public boolean isLoading() { return inner.isLoading(); }
    @Override public void reevaluateBuffer(long positionUs) { inner.reevaluateBuffer(in(positionUs)); }

    @Override public void onPrepared(MediaPeriod mediaPeriod) { if (callback != null) callback.onPrepared(this); }
    @Override public void onContinueLoadingRequested(MediaPeriod source) { if (callback != null) callback.onContinueLoadingRequested(this); }
  }

  static final class OffsetStream implements SampleStream {
    final SampleStream child;
    final long off;
    OffsetStream(SampleStream child, long off) { this.child = child; this.off = off; }
    @Override public boolean isReady() { return child.isReady(); }
    @Override public void maybeThrowError() throws IOException { child.maybeThrowError(); }
    @Override public int readData(FormatHolder formatHolder, DecoderInputBuffer buffer, @ReadFlags int readFlags) {
      int r = child.readData(formatHolder, buffer, readFlags);
      if (r == C.RESULT_BUFFER_READ && !buffer.isEndOfStream()) buffer.timeUs += off;
      return r;
    }
    @Override public int skipData(long positionUs) { return child.skipData(Math.max(0, positionUs - off)); }
  }
}
