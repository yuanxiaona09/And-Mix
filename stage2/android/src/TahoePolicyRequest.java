package dev.amautomix.diagnostics;

/** Explicit module planner request, distinct from candidate-produced positions.
 * Full-complexity is module intent, not a value read from Android or an inferred
 * Apple default. Natural queued playback maps to outgoing late / incoming early. */
record TahoePolicyRequest(int placementTag, int maximumComplexity,
                          Long outgoingCurrentUs, Long outgoingAssetDurationUs, Long incomingAssetDurationUs) {
    static TahoePolicyRequest naturalFullComplexity(long currentUs, Long assetDurationUs) {
        return naturalFullComplexity(currentUs, assetDurationUs, null);
    }
    static TahoePolicyRequest naturalFullComplexity(long currentUs, Long outgoingDurationUs, Long incomingDurationUs) {
        return new TahoePolicyRequest(1, 3, currentUs, outgoingDurationUs, incomingDurationUs);
    }
    TahoePolicySelector.Admission incomingInSong(double end) {
        if (incomingAssetDurationUs == null) return TahoePolicySelector.Admission.UNKNOWN;
        return end <= incomingAssetDurationUs / 1_000_000.0
                ? TahoePolicySelector.Admission.ELIGIBLE : TahoePolicySelector.Admission.INELIGIBLE;
    }
    TahoePolicySelector.Admission candidateBounds(double outgoingStart, double outgoingEnd, double incomingEnd) {
        var outgoing = outgoingAfter(outgoingStart, outgoingEnd);
        var incoming = incomingInSong(incomingEnd);
        if (outgoing == TahoePolicySelector.Admission.INELIGIBLE || incoming == TahoePolicySelector.Admission.INELIGIBLE)
            return TahoePolicySelector.Admission.INELIGIBLE;
        if (outgoing == TahoePolicySelector.Admission.UNKNOWN || incoming == TahoePolicySelector.Admission.UNKNOWN)
            return TahoePolicySelector.Admission.UNKNOWN;
        return TahoePolicySelector.Admission.ELIGIBLE;
    }
    Boolean validAfterRequest() {
        if (outgoingCurrentUs == null || outgoingAssetDurationUs == null) return null;
        double time = outgoingCurrentUs / 1_000_000.0;
        double duration = outgoingAssetDurationUs / 1_000_000.0;
        return time >= 0.0 && time <= duration;
    }
    TahoePolicySelector.Admission outgoingAfter(double start, double end) {
        Boolean valid = validAfterRequest();
        if (valid == null) return TahoePolicySelector.Admission.UNKNOWN;
        if (!valid) return TahoePolicySelector.Admission.INELIGIBLE;
        double time = outgoingCurrentUs / 1_000_000.0;
        return start >= time && end >= time
                ? TahoePolicySelector.Admission.ELIGIBLE : TahoePolicySelector.Admission.INELIGIBLE;
    }
}
