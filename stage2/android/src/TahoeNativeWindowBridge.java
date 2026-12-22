package dev.amautomix.diagnostics;

/** Pure 25G83 -> PlayerAudioFadeControl window/curve mapping.
 *
 * <p>The host still owns the fade phase and is the only writer of
 * {@code renderer.handleMessage(2, gain)}. This type only answers two
 * questions on the playback thread: which start/duration window belongs to
 * each lane, and what gain the 25G83 recipe wants at a transition second.
 */
final class TahoeNativeWindowBridge {
    record Window(long outStartUs, long outDurationUs,
                  long inStartUs, long inDurationUs, long secondTrackOffsetUs) {}

    private TahoeNativeWindowBridge() {}

    static Window windowFor(TahoeTransitionPlan plan) {
        if (plan == null) return null;
        double windowStart = plan.regions().outgoingStart();
        double windowEnd = plan.regions().outgoingEnd();
        double secondTrackOffset = windowStart;
        if (plan.algorithm() == TahoePolicySelector.Algorithm.BEAT_MATCHED && plan.offset() > 1e-3) {
            double songTime = TahoeBeatRatePlan.of(plan.outgoingRates()).songAtOutput(windowStart, plan.offset());
            secondTrackOffset = Math.min(windowEnd, songTime);
        }
        double outStart = windowStart;
        double outDuration = Math.max(0.001, windowEnd - windowStart);
        double inStart = windowStart;
        double inDuration = Math.max(0.001, windowEnd - windowStart);
        if (plan.algorithm() == TahoePolicySelector.Algorithm.BEAT_MATCHED
                || plan.algorithm() == TahoePolicySelector.Algorithm.DEAD_AIR) {
            TahoeDuration.StyleEightGain out = laneGain(plan, 0);
            TahoeDuration.StyleEightGain in = laneGain(plan, 1);
            if (out != null) {
                outStart = windowStart + out.start();
                outDuration = Math.max(0.001, out.end() - out.start());
            }
            if (in != null) {
                if (plan.algorithm() == TahoePolicySelector.Algorithm.BEAT_MATCHED
                        && plan.dspRecipe27() == null
                        && hasLaneEffect(plan, 1, 0)) {
                    double outEnd = out != null ? windowStart + out.end() : windowEnd;
                    double inEnd = Math.min(windowEnd, outEnd);
                    inStart = secondTrackOffset;
                    inDuration = Math.max(0.001, inEnd - secondTrackOffset);
                } else {
                    inStart = windowStart + in.start();
                    inDuration = Math.max(0.001, in.end() - in.start());
                }
            }
        } else if (plan.algorithm() == TahoePolicySelector.Algorithm.SMART) {
            TahoeDuration.SmartAutomation in = smartGain(plan);
            if (in != null) {
                double inBase = plan.regions().incomingStart();
                double relStart = Math.max(0.0, in.start() - inBase);
                inStart = windowStart + relStart;
                inDuration = Math.max(0.001, in.end() - in.start());
            }
        } else if (plan.algorithm() == TahoePolicySelector.Algorithm.FALLBACK) {
            // 25G83 style 1 (constant-power cross-fade): full [windowStart, windowEnd] on both lanes.
        } else {
            return null;
        }
        return new Window(Math.round(outStart * 1_000_000), Math.round(outDuration * 1_000_000),
                Math.round(inStart * 1_000_000), Math.round(inDuration * 1_000_000),
                Math.round(secondTrackOffset * 1_000_000));
    }

    /** {@code songDelta} is seconds from the outgoing song start, matching the
     *  host's {@code toPeriodTime(rendererPositionUs) - outgoingStart}. NaN means
     *  "let the native value pass through"; 1.0 is an explicit unity lane
     *  (Smart 3/33 and every non-gain lane). */
    static float gain(TahoeTransitionPlan plan, int lane, double songDelta) {
        return gain(plan, lane, songDelta, false);
    }

    /** {@code smartTailHeld} is true only while TahoeAudioProcessor owns an
     *  un-drained Smart 33/44 reverb tail. It never changes Beat or lane 1. */
    static float gain(TahoeTransitionPlan plan, int lane, double songDelta,
                      boolean smartTailHeld) {
        return gain(plan, lane, songDelta, smartTailHeld, false);
    }

    static float gain(TahoeTransitionPlan plan, int lane, double songDelta,
                      boolean smartTailHeld, boolean dsp27Armed, boolean beatDspGainArmed) {
        if (plan != null && plan.dspRecipe27() == null
                && plan.algorithm() == TahoePolicySelector.Algorithm.BEAT_MATCHED
                && (lane == 0 || lane == 1)) {
            if (beatDspGainArmed) return 1f;
            if (lane == 1 && hasLaneEffect(plan, 1, 0)) {
                TahoeDuration.StyleEightGain g = laneGain(plan, 1);
                if (g != null) return clamp(g.atTransitionTime(songDelta));
            }
        }
        return gain(plan, lane, songDelta, smartTailHeld, dsp27Armed);
    }

    static float gain(TahoeTransitionPlan plan, int lane, double songDelta,
                      boolean smartTailHeld, boolean dsp27Armed) {
        if (plan == null || (lane != 0 && lane != 1)) return Float.NaN;
        if (dsp27Armed && plan.dspRecipe27() != null) return 1f;
        if (plan.algorithm() == TahoePolicySelector.Algorithm.BEAT_MATCHED
                || plan.algorithm() == TahoePolicySelector.Algorithm.DEAD_AIR) {
            TahoeDuration.StyleEightGain gain = laneGain(plan, lane);
            if (gain == null) return 1f;
            if (songDelta < gain.start() - 0.005 || songDelta > gain.end() + 0.005)
                return Float.NaN;
            return clamp(gain.atTransitionTime(songDelta));
        }
        if (plan.algorithm() == TahoePolicySelector.Algorithm.FALLBACK) {
            double window = plan.regions().outgoingEnd() - plan.regions().outgoingStart();
            if (songDelta < -0.005 || songDelta > window + 0.005) return Float.NaN;
            double x = window <= 0 ? 1.0 : Math.max(0.0, Math.min(1.0, songDelta / window));
            double angle = x * (Math.PI * 0.5);
            return clamp(lane == 0 ? Math.cos(angle) : Math.sin(angle));
        }
        if (plan.algorithm() != TahoePolicySelector.Algorithm.SMART) return Float.NaN;
        double window = plan.regions().outgoingEnd() - plan.regions().outgoingStart();
        if (smartTailHeld && lane == 0 && songDelta >= -0.005) return 1f;
        if (songDelta < -0.005 || songDelta > window + 0.005) return Float.NaN;
        if (lane == 0) return 1f;
        TahoeDuration.SmartAutomation gain = smartGain(plan);
        if (gain == null) return 1f;
        double inBase = plan.regions().incomingStart();
        double start = Math.max(0.0, gain.start() - inBase);
        double end = Math.max(start, gain.end() - inBase);
        if (songDelta < start - 0.005 || songDelta > end + 0.005)
            return Float.NaN;
        double span = end - start;
        double x = span <= 0 ? 1 : (songDelta - start) / span;
        x = Math.max(0, Math.min(1, x));
        return clamp(gain.first() + (gain.last() - gain.first()) * x);
    }

    private static boolean hasLaneEffect(TahoeTransitionPlan plan, int lane, int kind) {
        for (var effect : plan.effects()) {
            if (effect.lane() == lane && effect.kind() == kind) return true;
        }
        return false;
    }

    static TahoeDuration.StyleEightGain laneGain(TahoeTransitionPlan plan, int lane) {
        for (var gain : plan.gains()) if (gain.lane() == lane) return gain;
        return null;
    }

    static TahoeDuration.SmartAutomation smartGain(TahoeTransitionPlan plan) {
        for (var automation : plan.automations())
            if (automation.lane() == 1 && automation.parameter() == 0) return automation;
        return null;
    }

    private static float clamp(double value) {
        return (float) Math.max(0, Math.min(4, value));
    }
}
