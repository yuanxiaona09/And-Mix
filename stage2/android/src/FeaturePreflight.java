package dev.amautomix.diagnostics;

/** Single read-only entry point that decides which features may run for one
 *  queue. It never analyses audio and never touches playback state. */
public final class FeaturePreflight {
    private FeaturePreflight() {}

    public static FeatureDecision evaluate(FeatureSwitches switches, AudioFormatInfo lead,
                                           AudioFormatInfo follow, int systemMixRate) {
        // Exclusive output has no linked backend in this tree. Preserve the
        // preflight contract: the switch can be requested, but the queue keeps
        // the system mixer rate and reports the explicit reason.
        OutputRatePlan candidateRate = OutputRatePlan.forQueue(switches, switches.exclusive(),
                lead, follow, systemMixRate);
        String exclusiveReason = ConflictMatrix.exclusiveBlock(switches, lead, follow, candidateRate);
        if (exclusiveReason == null) exclusiveReason = "exclusive-backend-not-linked";
        boolean exclusive = false;
        OutputRatePlan rate = OutputRatePlan.forQueue(switches, false, lead, follow, systemMixRate);

        String resampleReason = ConflictMatrix.resampleBlock(switches, lead, follow, rate);
        boolean resample = resampleReason == null;

        String autoMixReason = ConflictMatrix.autoMixBlock(switches, lead, follow, resample);
        boolean autoMix = autoMixReason == null;

        return new FeatureDecision(autoMix, resample, exclusive, rate,
                autoMixReason == null ? "eligible" : autoMixReason,
                resampleReason == null ? "eligible" : resampleReason,
                exclusiveReason == null ? "eligible" : exclusiveReason);
    }
}
