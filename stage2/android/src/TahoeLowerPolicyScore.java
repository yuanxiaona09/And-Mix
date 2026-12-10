package dev.amautomix.diagnostics;

/** 25A354 dead-air/fallback use an empty factor list and the common reducer.
 * endpointDifference must come from the actual styling pair, not song durations. */
final class TahoeLowerPolicyScore {
    static double score(TahoePolicySelector.Algorithm algorithm, double endpointDifference,
                        boolean lateToEarly) {
        double base = switch (algorithm) {
            case DEAD_AIR -> 2.0;
            case FALLBACK -> 1.0;
            default -> throw new IllegalArgumentException("Not a lower policy");
        };
        double term = lateToEarly ? endpointDifference : 0.0;
        return term * 0.001 + base;
    }
    private TahoeLowerPolicyScore() {}
}
