package dev.amautomix.diagnostics;

/** Cold-start rule for the NewTimePitch stream.
 *
 * <p>25G83 keeps {@code window/overlap} output hops and needs a full FFT
 * window of input before a hop can publish. With a 4096 window at 44.1 kHz the
 * first live block only unlocks one 1024-frame hop, leaving a one-time
 * {@code window - hop} latency (~76 ms). The native host feeds the stretcher
 * before the audible start; our incoming lane is only available at the
 * entrance-seek, so the equivalent is to pass the first block through at unity
 * while its samples become the FFT history, then {@code prime} the stretcher
 * with that history on the next block. No silence, no padding, no threshold.
 */
final class TahoePitchWarmup {
    private TahoePitchWarmup() {}

    static int historyFrames(int windowFrames) {
        return windowFrames * 7 / 8;
    }

    static boolean shouldStartPitch(double rate, int historyFrames, int windowFrames) {
        return Math.abs(rate - 1.0) >= 1e-4
                && historyFrames >= historyFrames(windowFrames);
    }

    /** The first block after armLane+flush must use the armed incoming rate even
     *  if the song/rate-plan lookup is not ready yet. This is what moves the
     *  stretcher's window-hop cold start into the silent pre-roll block. */
    static double prerollRate(boolean prerollApplied, double playbackRate, double plannedRate) {
        if (!prerollApplied) return playbackRate;
        if (Math.abs(playbackRate - 1.0) >= 1e-4) return playbackRate;
        if (!Double.isFinite(plannedRate) || plannedRate <= 0.2 || plannedRate >= 5.0)
            return playbackRate;
        return plannedRate;
    }

    /** Output frames published for {@code primedFrames} of input history; the
     *  stream publishes {@code outputHop/nominalInput = 1/rate} per input. */
    static int dropOutputFrames(int primedFrames, double rate) {
        double bounded = Math.max(0.2, Math.min(5.0, rate));
        return (int) Math.round(primedFrames / bounded);
    }
}
