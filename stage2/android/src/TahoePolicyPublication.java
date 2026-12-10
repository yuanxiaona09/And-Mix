package dev.amautomix.diagnostics;

import java.util.Objects;

/** Sole decision gate between a policy ledger snapshot and a live plan.
 *
 * A placement occurrence owns exactly one publication gate. PENDING never
 * publishes; NONE is a completed rejection, not a candidate. The same selected
 * candidate is published once even if unrelated provider revisions advance;
 * a different selected candidate publishes again. This class does not execute
 * audio: the live executor binding remains a separate, explicit step. */
final class TahoePolicyPublication<T> {
    enum State { WAIT, EMPTY, PUBLISH, DUPLICATE, STALE }
    record Decision<T>(State state, long revision,
                       TahoePolicySelector.Algorithm algorithm,
                       TahoePolicySelector.Candidate<T> candidate) {}

    private final Object occurrence;
    private TahoePolicySelector.Candidate<T> published;

    TahoePolicyPublication(Object occurrence) {
        this.occurrence = Objects.requireNonNull(occurrence);
    }

    synchronized Decision<T> evaluate(Object currentOccurrence,
                                      TahoePolicyLedger.Snapshot<T> snapshot) {
        if (snapshot == null || currentOccurrence != occurrence || !snapshot.active())
            return new Decision<>(State.STALE, snapshot == null ? -1 : snapshot.revision(), null, null);
        var result = snapshot.result();
        if (result.status() == TahoePolicySelector.Status.PENDING)
            return new Decision<>(State.WAIT, snapshot.revision(), result.algorithm(), null);
        if (result.status() == TahoePolicySelector.Status.NONE)
            return new Decision<>(State.EMPTY, snapshot.revision(), null, null);
        var candidate = result.candidate();
        if (candidate == null)
            return new Decision<>(State.WAIT, snapshot.revision(), result.algorithm(), null);
        if (candidate == published)
            return new Decision<>(State.DUPLICATE, snapshot.revision(), result.algorithm(), candidate);
        published = candidate;
        return new Decision<>(State.PUBLISH, snapshot.revision(), result.algorithm(), candidate);
    }
}
