package dev.amautomix.diagnostics;

/** Transition-scoped DSP frame total. It is deliberately independent of a
 *  {@code TahoeLaneDsp} instance: ExoPlayer may flush/reconfigure or detach the
 *  processor at fade-reset, but the summary still needs the outgoing count.
 *  The owner resets it only when a new transition arms or after disarmAll(). */
final class TahoeTransitionFrames {
    private long frames;

    void observe(long value) {
        if (value > frames) frames = value;
    }

    void reset() {
        frames = 0;
    }

    long total() {
        return frames;
    }
}
