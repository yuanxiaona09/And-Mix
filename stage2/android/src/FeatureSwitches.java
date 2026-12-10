package dev.amautomix.diagnostics;

/** User-facing switches for the three independent features. Pure data so the
 *  preflight layer can be exercised without Android runtime state. */
public record FeatureSwitches(boolean autoMix, boolean hqResample, boolean exclusive,
                              int presetRate, int exclusiveRate, String outputBits) {
    public static final int DEFAULT_EXCLUSIVE_RATE = 96_000;
    public static final int RATE_AUTO = 0;

    public FeatureSwitches {
        // Core constraint: AutoMix + Exclusive forces HQ Resample ON.
        if (autoMix && exclusive) hqResample = true;
    }

    public static FeatureSwitches defaults() {
        return new FeatureSwitches(false, false, false, RATE_AUTO, DEFAULT_EXCLUSIVE_RATE, "auto");
    }

    public boolean anyEnabled() {
        return autoMix || hqResample || exclusive;
    }

    /** Effective HQ resampler target rate:
     *  - Explicit presetRate (> 0) always wins.
     *  - Auto (0): 96 kHz when Exclusive + HQ Resample are active; otherwise
     *    synchronizes with the Android system mix rate. */
    public int resolveHqTargetRate(int systemMixRate) {
        if (presetRate > 0) return presetRate;
        if (exclusive) return DEFAULT_EXCLUSIVE_RATE;
        return systemMixRate;
    }

    /** Legacy alias kept for compatibility. */
    public int resampleTarget(int systemMixRate) {
        return resolveHqTargetRate(systemMixRate);
    }
}
