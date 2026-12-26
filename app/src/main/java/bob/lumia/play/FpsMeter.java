package bob.lumia.play;

/**
 * Measures a video's real frame rate from presentation timestamps. Dropped frames only make the
 * gap between two timestamps bigger, so the 10th-percentile interval over the last 48 frames is
 * the source frame interval even while the player is dropping frames.
 */
public final class FpsMeter {
    private final long[] delta = new long[48];
    private final long[] tmp = new long[48];
    private int count = 0;
    private long last = Long.MIN_VALUE;
    private volatile float fps = 0f;

    /** Feed one presentation timestamp (microseconds). Thread-safe enough for one writer. */
    public void onFrame(long ptsUs) {
        if (last != Long.MIN_VALUE && ptsUs > last && ptsUs - last < 1_000_000L) {
            delta[count % delta.length] = ptsUs - last;
            count++;
            if (count >= 12 && count % 12 == 0) {
                int k = Math.min(count, delta.length);
                System.arraycopy(delta, 0, tmp, 0, k);
                java.util.Arrays.sort(tmp, 0, k);
                long d = tmp[k / 10];
                if (d > 0) fps = 1e6f / d;
            }
        } else if (last != Long.MIN_VALUE && ptsUs <= last) {
            count = 0;   // seek or loop: start over
        }
        last = ptsUs;
    }

    /** 0 until enough frames were seen. */
    public float fps() { return fps; }

    public void reset() { count = 0; last = Long.MIN_VALUE; fps = 0f; }
}
