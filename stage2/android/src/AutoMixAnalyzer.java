package dev.amautomix.diagnostics;

/** Analysis input boundary for AutoMix. Decides whether the analyzer may run
 *  without touching playback state; only flex data and planning durations are
 *  mandatory. Vocals and loudness remain optional inputs. */
public final class AutoMixAnalyzer {
    public record Inputs(boolean leadFlex, boolean followFlex, Long leadDurationMs, Long followDurationMs) {}

    private AutoMixAnalyzer() {}

    /** @return null when analysis may proceed, otherwise a stable skip reason. */
    public static String missing(Inputs inputs) {
        if (inputs == null) return "no-inputs";
        if (!inputs.leadFlex()) return "lead-flex-missing";
        if (!inputs.followFlex()) return "follow-flex-missing";
        if (inputs.leadDurationMs() == null) return "lead-duration-missing";
        if (inputs.followDurationMs() == null) return "follow-duration-missing";
        if (inputs.leadDurationMs() <= 0 || inputs.followDurationMs() <= 0) return "duration-nonpositive";
        return null;
    }

    public static boolean ready(Inputs inputs) {
        return missing(inputs) == null;
    }
}
