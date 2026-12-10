package dev.amautomix.diagnostics;

import java.util.List;

/**
 * 25G83 Transition.Algorithm encoding and outer adapter order.
 *
 * <p>The planner itself receives one injected strategy; the outer order below
 * is an explicit adapter policy because Music.app is not in the extracted tree.
 * It is deliberately labelled {@link #UNVERIFIED_OUTER_ARBITRATION}.
 */
final class TahoeTransitionStrategy {
    static final String UNVERIFIED_OUTER_ARBITRATION = "UNVERIFIED_OUTER_ARBITRATION";

    /** 25G83 TransitionPlanner.init (0x27ece4e10) / arbitration loop (0x27ece5158):
     *  Beat -> Smart -> DeadAir -> Fallback, returning the first strategy that
     *  produces a styling result. */
    static final List<TahoePolicySelector.Algorithm> OUTER_ORDER = List.of(
            TahoePolicySelector.Algorithm.BEAT_MATCHED,
            TahoePolicySelector.Algorithm.SMART,
            TahoePolicySelector.Algorithm.DEAD_AIR,
            TahoePolicySelector.Algorithm.FALLBACK);

    /** 25G83 Transition.Algorithm: 0=Smart, 1=DeadAir, 2=Fallback, 3=Beat. */
    static int strategyId(TahoePolicySelector.Algorithm algorithm) {
        return switch (algorithm) {
            case SMART -> 0;
            case DEAD_AIR -> 1;
            case FALLBACK -> 2;
            case BEAT_MATCHED -> 3;
        };
    }

    /** A late Beat proposal may upgrade Smart before the native cross-fade
     *  starts; once the host reports cross-fade in progress the window is
     *  frozen. */
    static boolean mayUpgradeToBeat(TahoePolicySelector.Algorithm active,
                                    boolean crossFadeInProgress) {
        return active != null
                && active != TahoePolicySelector.Algorithm.BEAT_MATCHED
                && !crossFadeInProgress;
    }

    private TahoeTransitionStrategy() {}
}
