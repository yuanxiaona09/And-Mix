package dev.amautomix.diagnostics;

/** Pure pre-roll geometry shared by the entrance seek and host regression.
 *  A reconfigure must recompute the target from the final output rate: keeping
 *  the old target is exact for 48k -> 48k but short by 7.5 ms for 48k -> 44.1k
 *  and long by 7.5 ms for 44.1k -> 48k. */
final class TahoePreRoll {
    private static final long ENTRANCE_TOLERANCE_US = 2_000L;

    private TahoePreRoll() {}

    static int frames(int rate) {
        return TahoePcmStream.windowFrames(rate);
    }

    static long preRollUs(int rate) {
        if (rate <= 0) return -1;
        return (long) frames(rate) * 1_000_000L / rate;
    }

    static long targetStartUs(long songStartUs, int rate) {
        long preRoll = preRollUs(rate);
        return preRoll < 0 ? Long.MIN_VALUE : songStartUs - preRoll;
    }

    /** Uses the same two-millisecond tolerance as the live beat plan timing check. */
    static boolean isEntranceAligned(long currentStartUs, long songStartUs) {
        return currentStartUs > 0 && Math.abs(currentStartUs - songStartUs) <= ENTRANCE_TOLERANCE_US;
    }

    static boolean needsRetune(long currentStartUs, long songStartUs, int rate) {
        long target = targetStartUs(songStartUs, rate);
        return target != Long.MIN_VALUE && currentStartUs != target;
    }
}
