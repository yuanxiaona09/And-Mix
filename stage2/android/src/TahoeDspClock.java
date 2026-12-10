package dev.amautomix.diagnostics;

/** ExoPlayer renderer clock -> per-song clock for the lane DSP.
 *
 * <p>{@code AudioSink.handleBuffer} carries the renderer presentation time,
 * which is measured in the global/window timeline (it accumulates across the
 * queue). {@code PlayerAudioFadeControl} converts it with the period's
 * {@code toPeriodTime}, i.e. {@code rendererPositionUs - rendererOffsetUs}.
 * The lane timeline anchor is per-song, so the DSP must use the exact same
 * conversion. This type keeps that maths pure and host-testable.
 */
final class TahoeDspClock {
    private TahoeDspClock() {}

    /** Period/song seconds for a renderer presentation timestamp. */
    static double songSeconds(long presentationTimeUs, long rendererOffsetUs) {
        return (presentationTimeUs - rendererOffsetUs) / 1_000_000.0;
    }

    /** Absolute song frame on the lane's own output clock. */
    static long songFrame(long presentationTimeUs, long rendererOffsetUs, int outputRate) {
        return frame(songSeconds(presentationTimeUs, rendererOffsetUs), outputRate);
    }

    /** Absolute song frame from an already-converted song second. */
    static long frame(double songSeconds, int outputRate) {
        return Math.round(songSeconds * outputRate);
    }

    /** True when a block starting at {@code frame} overlaps the armed window. */
    static boolean inWindow(long frame, long frames, long windowStart, long windowEnd) {
        return frames > 0 && frame <= windowEnd && frame + frames >= windowStart;
    }
}
