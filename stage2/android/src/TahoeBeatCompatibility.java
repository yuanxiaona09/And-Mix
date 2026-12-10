package dev.amautomix.diagnostics;

/** Default Beat compatibility gates decoded from c87e4/c8d04.
 *
 * c87e4 (time signature): compatible when either first time signature is
 * unavailable, otherwise the two encoded first time signatures must be equal.
 * c8d04 (tempo): the original calls the already-ported tempo relationship
 * helper and accepts any relationship whose low byte is <= 0xfb; 0xfc
 * (AM_APPLE_TEMPO_INCOMPATIBLE) rejects. Callers must supply resolved values
 * or null for an observed absent optional, never a guessed default. */
final class TahoeBeatCompatibility {
    static final int TEMPO_INCOMPATIBLE = 252;
    static final int TEMPO_MASK = 0xff;

    static boolean tempoCompatible(int relationship) {
        return (relationship & TEMPO_MASK) <= 0xfb;
    }

    static Boolean timeSignatureCompatible(Long outgoing, Long incoming) {
        if (outgoing == null || incoming == null) return Boolean.TRUE;
        return outgoing.equals(incoming);
    }

    private TahoeBeatCompatibility() {}
}
