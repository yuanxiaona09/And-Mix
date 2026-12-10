package dev.amautomix.diagnostics;

/** AutoMix-only entry gate. Other features never consult this class, so an
 *  AutoMix rejection cannot disable resampling or exclusive output. */
public final class AutoMixGate {
    private AutoMixGate() {}

    /** Switch-only check used before any analysis or live ownership. */
    public static String reason(FeatureSwitches switches) {
        return switches.autoMix() ? null : "switch-off";
    }

    /** Full check once both source formats are known. */
    public static String reason(FeatureSwitches switches, AudioFormatInfo lead,
                                AudioFormatInfo follow, boolean resampleActive) {
        String gate = reason(switches);
        if (gate != null) return gate;
        return ConflictMatrix.autoMixBlock(switches, lead, follow, resampleActive);
    }

    public static boolean open(FeatureSwitches switches) {
        return reason(switches) == null;
    }

    public static boolean open(FeatureSwitches switches, AudioFormatInfo lead,
                               AudioFormatInfo follow, boolean resampleActive) {
        return reason(switches, lead, follow, resampleActive) == null;
    }

    /** Execution-layer guard: when Exclusive output is active WITHOUT HQ
     *  Resampling and the two tracks have different sample rates, skip the
     *  entire transition execution layer and fall back to no-transition so the
     *  DAC cleanly switches clock to the second track's native sample rate. */
    public static boolean shouldSkipExecutionForExclusiveRateMismatch(
            boolean exclusive, boolean hqResample, int leadRateHz, int followRateHz) {
        return exclusive && !hqResample
                && leadRateHz > 0 && followRateHz > 0
                && leadRateHz != followRateHz;
    }
}
