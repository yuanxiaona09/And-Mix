package dev.amautomix.diagnostics;

/** DSPGraph {@code bypa} lifecycle: the graph loads bypassed, is enabled when a
 *  transition arms its effects, and returns to bypass when the graph is reset
 *  or destroyed. The Android lane DSP mirrors the same order, so an unarmed
 *  lane never leaves a stale filter/reverb return connected. */
final class TahoeGraphBypass {
    private boolean bypassed = true;

    boolean bypassed() {
        return bypassed;
    }

    /** bypa = 0 (effects active) just before the graph is used. */
    void enable() {
        bypassed = false;
    }

    /** bypa = 1 for graph destruction/reset. */
    void reset() {
        bypassed = true;
    }
}
