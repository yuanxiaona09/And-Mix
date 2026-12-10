package dev.amautomix.diagnostics;

/**
 * 25G83 TransitionPlanner duration/complexity gate.
 *
 * <p>Pinned from:
 * <ul>
 *   <li>{@code 0x27ecb9740} maximum preferred transition duration</li>
 *   <li>{@code 0x27ecb9e78} maximum outgoing offset</li>
 *   <li>{@code 0x27ecba1dc} maximum incoming offset</li>
 *   <li>{@code 0x27ecbe844} spatial close-match/time-drift tiers</li>
 *   <li>{@code 0x27ecbdf64} non-spatial playback -> all complexities</li>
 * </ul>
 *
 * <p>Unknown duration is adapter uncertainty, never a rejection.
 */
final class TahoeTransitionComplexity {
    static final double PREFERRED_LONG_SONG_SECONDS = 60.0;
    static final double PREFERRED_MARGIN_SECONDS = 30.0;
    static final double PREFERRED_SHORT_SONG_CAP_SECONDS = 2.0;
    static final double BOUNDARY_CAP_SECONDS = 60.0;

    /** Bits use {@link TahoePolicyQualification#complexity}: Fallback=0,
     *  DeadAir=1, Smart=2, Beat=3. */
    static final int ALL_ALGORITHMS = 0xF;
    static final int FALLBACK_ONLY = 1 << 0;
    static final int BEAT_OR_FALLBACK = (1 << 3) | (1 << 0);

    static double maxPreferred(double durationSeconds) {
        if (!Double.isFinite(durationSeconds) || durationSeconds < 0.0) return Double.NaN;
        // 0x27ecb9740: >=60 -> max(0, D-30)*0.5; <60 -> min(D,2.0).
        return durationSeconds >= PREFERRED_LONG_SONG_SECONDS
                ? Math.max(0.0, durationSeconds - PREFERRED_MARGIN_SECONDS) * 0.5
                : Math.min(durationSeconds, PREFERRED_SHORT_SONG_CAP_SECONDS);
    }

    static double maxOutgoing(double durationSeconds) {
        if (!Double.isFinite(durationSeconds) || durationSeconds < 0.0) return Double.NaN;
        // 0x27ecb9e78.
        return Math.min(durationSeconds, BOUNDARY_CAP_SECONDS);
    }

    static double maxIncoming(double durationSeconds) {
        if (!Double.isFinite(durationSeconds) || durationSeconds < 0.0) return Double.NaN;
        // 0x27ecba1dc.
        return Math.min(durationSeconds, BOUNDARY_CAP_SECONDS);
    }

    /** 0x27ecbe844/0x27ecbdf64. Non-spatial is always all complexities. */
    static int allowedMask(boolean spatial, int closeMatchConfidence, int timeDriftConfidence) {
        if (!spatial) return ALL_ALGORITHMS;
        if (closeMatchConfidence <= 0) return FALLBACK_ONLY;
        if (closeMatchConfidence == 1) {
            return timeDriftConfidence == 2 ? BEAT_OR_FALLBACK : FALLBACK_ONLY;
        }
        return timeDriftConfidence == 2 ? ALL_ALGORITHMS : FALLBACK_ONLY;
    }

    static boolean fitsPreferred(double durationSeconds, double start, double end) {
        return fits(durationSeconds, maxPreferred(durationSeconds), start, end);
    }

    static boolean fitsOutgoing(double durationSeconds, double start, double end) {
        return fits(durationSeconds, maxOutgoing(durationSeconds), start, end);
    }

    static boolean fitsIncoming(double durationSeconds, double start, double end) {
        return fits(durationSeconds, maxIncoming(durationSeconds), start, end);
    }

    private static boolean fits(double durationSeconds, double maximum, double start, double end) {
        // Unknown duration/limit is not evidence against the candidate.
        if (!Double.isFinite(durationSeconds) || !Double.isFinite(maximum)) return true;
        if (!(end > start)) return false;
        return end - start <= maximum + 1e-9;
    }

    private TahoeTransitionComplexity() {}
}
