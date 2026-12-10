package dev.amautomix.diagnostics;

/** Resolved prerequisite conjunction. Null is adapter uncertainty, never a
 * positive qualification. Remaining gates include genre and analysis checks. */
final class TahoePolicyQualification {
    static int complexity(TahoePolicySelector.Algorithm algorithm) {
        return switch (algorithm) {
            case BEAT_MATCHED -> 3;
            case SMART -> 2;
            case DEAD_AIR -> 1;
            case FALLBACK -> 0;
        };
    }
    static TahoePolicySelector.Admission evaluate(TahoePolicySelector.Algorithm algorithm,
            Integer placementTag, Integer maximumComplexity, Integer durationMask, Boolean remainingGates) {
        int required = complexity(algorithm);
        if ((placementTag != null && placementTag != 1)
                || (maximumComplexity != null && maximumComplexity < required)
                || (durationMask != null && (durationMask & (1 << required)) == 0)
                || Boolean.FALSE.equals(remainingGates)) return TahoePolicySelector.Admission.INELIGIBLE;
        if (placementTag == null || maximumComplexity == null || durationMask == null || remainingGates == null)
            return TahoePolicySelector.Admission.UNKNOWN;
        return TahoePolicySelector.Admission.ELIGIBLE;
    }
    /** Original outer analysis-presence gates, not candidate enumeration.
     * Null means unobserved, false means a resolved original optional is absent.
     * Beat additionally requires its structure/tempo-specific checks. */
    static Boolean analysisPrerequisites(TahoePolicySelector.Algorithm algorithm,
            Boolean leadStructure, Boolean followStructure,
            Boolean leadLoudness, Boolean followLoudness, Boolean beatSpecific) {
        return switch (algorithm) {
            case BEAT_MATCHED -> conjunction(leadStructure, followStructure, beatSpecific);
            case SMART -> conjunction(leadStructure, followStructure, leadLoudness, followLoudness);
            case DEAD_AIR -> leadLoudness;
            case FALLBACK -> true;
        };
    }
    /** Original c9444 slot0x78 acousticness block. Absent passes; the
     * inclusive [0.85,1.0] band rejects and NaN rejects. */
    static Boolean acousticnessGate(boolean known, Double value) {
        if (!known) return null;
        if (value == null) return Boolean.TRUE;
        return value > 1.0 || value < 0.85;
    }
    /** Original c94d0 slot0x80 danceability block. Absent passes; requires
     * value >= 0.3 and value <= 1.0, preserving the original unordered
     * behavior where NaN passes both comparisons. */
    static Boolean danceabilityGate(boolean known, Double value) {
        if (!known) return null;
        if (value == null) return Boolean.TRUE;
        return !(value < 0.3) && !(value > 1.0);
    }
    static Boolean conjunction(Boolean... inputs) {
        boolean unknown = false;
        for (Boolean input : inputs) {
            if (Boolean.FALSE.equals(input)) return false;
            if (input == null) unknown = true;
        }
        return unknown ? null : Boolean.TRUE;
    }
    private TahoePolicyQualification() {}
}
