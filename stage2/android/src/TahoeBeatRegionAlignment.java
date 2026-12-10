package dev.amautomix.diagnostics;

/** 25G83 execution-region alignment for the beat recipes.
 *
 *  <p>{@code am_apple_build_candidate_ranges} may return a candidate whose span is
 *  the candidate-generation minimum (today 16 bars). The beat recipe itself is
 *  shorter (Style 8/9 = 8 bars, Style 12 = 16 bars). 25G83 closes the incoming
 *  span with the prepared/truncated pair: {@code prepareBeatPair} trims the
 *  incoming start to {@code relationship * outgoingSpan}. That prepared pair is
 *  the region whose relative HP/LP/gain automations are authored to finish
 *  inside the overlap.
 *
 *  <p>Using the raw 16-bar candidate as the execution region stretches every
 *  relative automation to twice its authored length for Style 8/9. The incoming
 *  lane then reaches the hand-off while the high-pass is still above the
 *  low-pass, i.e. the cascade has no pass-band. Style 12 keeps its independent
 *  16-beat shifted region and must not be trimmed here.
 */
final class TahoeBeatRegionAlignment {
    private TahoeBeatRegionAlignment() {}

    /** Style 12 owns a separate 16-beat shift; Style 8/9 execute the prepared
     *  (truncated) pair that was already scaled to the outgoing span. */
    static TahoeDuration.Candidate executed(int style, TahoeDuration.Candidate prepared,
                                            TahoeDuration.Candidate twelve) {
        if (style == 12) return twelve;
        return prepared;
    }
}
