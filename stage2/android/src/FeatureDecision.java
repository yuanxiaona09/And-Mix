package dev.amautomix.diagnostics;

/** Outcome of one preflight pass. Each feature carries its own reason so a
 *  fallback can be attributed without reading the other features' state. */
public record FeatureDecision(boolean autoMix, boolean resample, boolean exclusive,
                              OutputRatePlan ratePlan,
                              String autoMixReason, String resampleReason, String exclusiveReason) {
    public boolean ownsOutput() {
        return autoMix || resample || exclusive;
    }

    public String automixLine() {
        return "feature automix=" + onOff(autoMix) + " reason=" + autoMixReason;
    }

    public String resampleLine() {
        return "feature resample=" + onOff(resample) + " reason=" + resampleReason;
    }

    public String exclusiveLine() {
        return "feature exclusive=" + onOff(exclusive) + " reason=" + exclusiveReason;
    }

    public String ratePlanLine() {
        return "rate-plan " + ratePlan.describe();
    }

    public String summaryLine() {
        return "feature summary automix=" + onOff(autoMix) + " resample=" + onOff(resample)
                + " exclusive=" + onOff(exclusive) + " ownsOutput=" + ownsOutput();
    }

    private static String onOff(boolean value) {
        return value ? "on" : "off";
    }
}
