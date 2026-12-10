package dev.amautomix.diagnostics;

import java.util.List;
import java.util.Objects;

/** Ordered strategy dispatch. Unknown is adapter uncertainty, not Tahoe rejection. */
final class TahoePolicySelector {
    enum Algorithm { BEAT_MATCHED, SMART, DEAD_AIR, FALLBACK }
    enum Admission { ELIGIBLE, INELIGIBLE, UNKNOWN }
    enum Status { SELECTED, PENDING, NONE }
    record Candidate<T>(Algorithm algorithm, int styleId, double score, T payload) {
        Candidate { Objects.requireNonNull(algorithm); Objects.requireNonNull(payload); }
    }
    record Attempt<T>(Admission admission, List<Candidate<T>> candidates) {
        Attempt { Objects.requireNonNull(admission); candidates=List.copyOf(candidates); }
    }
    record Result<T>(Status status, Algorithm algorithm, Candidate<T> candidate) {}
    @FunctionalInterface interface Provider<T> { Attempt<T> evaluate(Algorithm algorithm); }

    static <T> Result<T> select(Provider<T> provider) {
        Algorithm waiting = null;
        // Deterministic outer adapter order: Beat -> Smart -> Fallback -> DeadAir.
        // Music.app is outside the extracted tree, so this order is explicitly
        // TahoeTransitionStrategy.UNVERIFIED_OUTER_ARBITRATION, never a claim
        // about the original app's private policy.
        for (var algorithm : TahoeTransitionStrategy.OUTER_ORDER) {
            var attempt=Objects.requireNonNull(provider.evaluate(algorithm));
            // An unknown provider is only a deferral candidate. Keep looking:
            // a lower-priority strategy may still have a resolved plan. The old
            // early return let one missing Beat field hold Smart/DeadAir forever.
            if (attempt.admission()==Admission.UNKNOWN) {
                if (waiting == null) waiting = algorithm;
                continue;
            }
            if (attempt.admission()==Admission.INELIGIBLE) continue;
            Candidate<T> best=null;
            for(var candidate:attempt.candidates()) {
                if(candidate.algorithm()!=algorithm) throw new IllegalArgumentException("Cross-strategy candidate");
                // Proven finite positive ordering; reject nonfinite adapter inputs explicitly.
                if(!Double.isFinite(candidate.score()) || candidate.score()<=0) continue;
                if(best==null || candidate.score()>best.score()) best=candidate;
            }
            if(best!=null) return new Result<>(Status.SELECTED,algorithm,best);
        }
        if (waiting != null) return new Result<>(Status.PENDING, waiting, null);
        return new Result<>(Status.NONE,null,null);
    }
    private TahoePolicySelector() {}
}
