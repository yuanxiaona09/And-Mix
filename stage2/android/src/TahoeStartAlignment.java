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

    private TahoeStartAlignment() {}

    static int framesForDelay(long elapsedNs, int sampleRate) {
        if (elapsedNs <= 2_000_000L || sampleRate <= 0) return 0;
        long bounded = Math.min(elapsedNs, MAX_DELAY_NS);
        return (int) Math.round(bounded * (double) sampleRate / 1_000_000_000.0);
    }
}
