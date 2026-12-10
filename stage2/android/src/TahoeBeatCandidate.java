package dev.amautomix.diagnostics;
import java.util.Objects;
/** Preserve transformed bounds; the executor must not recreate them from the unshifted pair. */
record TahoeBeatCandidate(int leadIndex, int followIndex, int relationship,
                           TahoeDuration.Candidate outgoing,
                           TahoeDuration.Candidate baseIncoming,
                           TahoeDuration.Candidate incoming) {
    TahoeBeatCandidate {
        if(leadIndex<0 || followIndex<0 || relationship<0 || relationship>2)
            throw new IllegalArgumentException("Invalid beat candidate identity");
        Objects.requireNonNull(outgoing);Objects.requireNonNull(baseIncoming);Objects.requireNonNull(incoming);
    }
}
