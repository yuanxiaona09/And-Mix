package dev.amautomix.diagnostics;

/** Pure mapping from an {@code AudioTrack.play()} blocking interval to the
 *  number of incoming output frames that must be skipped so the second track's
 *  first audible transient lands on the shared transition clock.
 *
 *  <p>ExoPlayer sets {@code startMediaTimeUs} from the first queued buffer, not
 *  from the {@code play()} return, so its renderer clock does not know the
 *  physical start delay. The incoming lane therefore drops the audio that would
 *  have played during the blocking call. */
final class TahoeStartAlignment {
    private static final long MAX_DELAY_NS = 250_000_000L;
    static final double MAX_TIMESTAMP_AGE_SEC = 0.5;
    static final double MAX_FOLLOW_TS_WAIT_SEC = 0.35;

    record PlayoutClock(long leadFrame, long followFrame, String source) {}

    private TahoeStartAlignment() {}

    static int framesForDelay(long elapsedNs, int sampleRate) {
        if (elapsedNs <= 2_000_000L || sampleRate <= 0) return 0;
        long bounded = Math.min(elapsedNs, MAX_DELAY_NS);
        return (int) Math.round(bounded * (double) sampleRate / 1_000_000_000.0);
    }

    /** Extrapolates an {@code AudioTimestamp} sample to {@code nowNs} on the
     *  same {@code CLOCK_MONOTONIC} ({@link System#nanoTime()}) timebase.
     *  Returns {@link Double#NaN} if invalid, in the future, or stale. */
    static double interpolateTimestampFrame(long tsFramePosition, long tsNanoTime, long nowNs, int sampleRate) {
        if (tsFramePosition <= 0L || sampleRate <= 0) return Double.NaN;
        double ageSec = (nowNs - tsNanoTime) / 1_000_000_000.0;
        if (ageSec < 0.0 || ageSec > MAX_TIMESTAMP_AGE_SEC) return Double.NaN;
        return tsFramePosition + ageSec * sampleRate;
    }

    /** Chooses the dual-track playout measurement clock. Prefers interpolated
     *  {@code AudioTimestamp} on both tracks to avoid ~40 ms
     *  {@code playbackHeadPosition} stepping error; waits briefly (up to
     *  {@link #MAX_FOLLOW_TS_WAIT_SEC}) when only the lead timestamp is ready,
     *  then falls back to adjacent {@code playbackHeadPosition} reads. */
    static PlayoutClock selectPlayoutClock(long leadHead, double leadTsFrame,
                                           long followHead, double followTsFrame,
                                           int followSampleRate) {
        if (followHead <= 0L || followSampleRate <= 0) return null;
        if (Double.isFinite(leadTsFrame)) {
            if (Double.isFinite(followTsFrame)) {
                return new PlayoutClock(Math.round(leadTsFrame), Math.round(followTsFrame), "ts");
            }
            if (followHead / (double) followSampleRate < MAX_FOLLOW_TS_WAIT_SEC) {
                return null;
            }
        }
        return new PlayoutClock(leadHead, followHead, "head");
    }
}
