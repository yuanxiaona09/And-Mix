package dev.amautomix.diagnostics;

import java.util.*;

/** One occurrence's atomic policy inputs. Completion and admission are independent:
 * an unfinished eligible provider cannot masquerade as an empty provider. */
final class TahoePolicyLedger<T> {
    record State<T>(TahoePolicySelector.Admission admission, boolean complete,
                    List<TahoePolicySelector.Candidate<T>> candidates) {
        State { candidates = List.copyOf(candidates); }
    }
    record Snapshot<T>(long revision, boolean active,
                       Map<TahoePolicySelector.Algorithm, State<T>> providers,
                       TahoePolicySelector.Result<T> result) {}
    private final Object occurrence;
    private final EnumMap<TahoePolicySelector.Algorithm, State<T>> providers =
            new EnumMap<>(TahoePolicySelector.Algorithm.class);
    private boolean active = true;
    private long revision;

    TahoePolicyLedger(Object occurrence) {
        this.occurrence = Objects.requireNonNull(occurrence);
        for (var algorithm : TahoePolicySelector.Algorithm.values())
            providers.put(algorithm, new State<>(TahoePolicySelector.Admission.UNKNOWN, false, List.of()));
    }
    synchronized boolean candidates(Object occurrence, TahoePolicySelector.Algorithm algorithm,
                                    boolean complete, List<TahoePolicySelector.Candidate<T>> candidates) {
        if (!active || this.occurrence != occurrence) return false;
        Objects.requireNonNull(algorithm);
        for (var candidate : candidates)
            if (candidate.algorithm() != algorithm || !TahoeStyleCatalog.containsAny(algorithm, candidate.styleId()))
                throw new IllegalArgumentException("Candidate does not belong to this default provider");
        var previous = providers.get(algorithm);
        providers.put(algorithm, new State<>(previous.admission(), complete, candidates));
        revision++;
        return true;
    }
    synchronized boolean admit(Object occurrence, TahoePolicySelector.Algorithm algorithm,
                               TahoePolicySelector.Admission admission) {
        if (!active || this.occurrence != occurrence) return false;
        Objects.requireNonNull(algorithm); Objects.requireNonNull(admission);
        var previous = providers.get(algorithm);
        providers.put(algorithm, new State<>(admission, previous.complete(), previous.candidates()));
        revision++;
        return true;
    }
    synchronized void invalidate() {
        active = false;
        providers.replaceAll((algorithm, state) ->
                new State<>(TahoePolicySelector.Admission.UNKNOWN, false, List.of()));
        revision++;
    }
    synchronized Snapshot<T> snapshot() {
        var result = TahoePolicySelector.<T>select(algorithm -> {
            var state = providers.get(algorithm);
            var admission = state.admission();
            if (!active || (admission != TahoePolicySelector.Admission.INELIGIBLE && !state.complete()))
                admission = TahoePolicySelector.Admission.UNKNOWN;
            return new TahoePolicySelector.Attempt<>(admission, state.candidates());
        });
        return new Snapshot<>(revision, active, Collections.unmodifiableMap(new EnumMap<>(providers)), result);
    }
}
