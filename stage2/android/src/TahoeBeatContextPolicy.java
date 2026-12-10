package dev.amautomix.diagnostics;

/** Apple's Song.Context semantics for a lane's previous transition end state.
 *
 * <p>Three cases are distinct and must not be collapsed:
 * <ul>
 *   <li>unknown provenance → planning must defer, never assume "no previous";</li>
 *   <li>known absence (a lane without a preceding transition) → valid input, null
 *       previous state;</li>
 *   <li>known presence → pass the recorded end state into the native clock
 *       origin.</li>
 * </ul>
 */
final class TahoeBeatContextPolicy {
    enum Decision { DEFER, ABSENT, PRESENT }

    static Decision decide(boolean known, TahoeSmartClockPlan.PlaybackEndState previous) {
        if (!known) return Decision.DEFER;
        return previous == null ? Decision.ABSENT : Decision.PRESENT;
    }

    private TahoeBeatContextPolicy() {}
}
