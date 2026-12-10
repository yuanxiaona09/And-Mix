package dev.amautomix.diagnostics;

import java.util.List;

/** Full-interval vocal scoring shared by candidate ranking and host tests.
 *
 *  <p>25G83 {@code am_apple_significant_leading_vocals} keeps the strongest
 *  interval whose start is at or before the referenced beat and requires
 *  strength >= 3 (strength 5 is an alternate/unknown bucket and is excluded).
 *  The Android port used to flatten the whole song to one boolean before the
 *  candidate loop. These helpers evaluate each candidate window against the
 *  complete decoded interval list instead, so two candidates with different
 *  vocal coverage can produce different penalties. */
final class TahoeVocalActivity {
    private TahoeVocalActivity() {}

    static boolean significant(TahoeVocalInterval interval) {
        return interval != null && interval.strength() >= 3 && interval.strength() != 5
                && interval.endSeconds() >= 0.0
                && interval.endSeconds() >= interval.startSeconds();
    }

    /** Native leading-vocal gate: strongest interval starting at/before end. */
    static boolean leading(List<TahoeVocalInterval> intervals, double endSeconds) {
        if (intervals == null || !Double.isFinite(endSeconds)) return false;
        boolean any = false;
        for (var interval : intervals) {
            if (!significant(interval)) continue;
            if (interval.startSeconds() <= endSeconds) any = true;
        }
        return any;
    }

    /** Seconds of significant vocal activity overlapping [start, end]. */
    static double coverage(List<TahoeVocalInterval> intervals, double startSeconds, double endSeconds) {
        if (intervals == null || !Double.isFinite(startSeconds) || !Double.isFinite(endSeconds)
                || endSeconds <= startSeconds) return 0.0;
        double covered = 0.0;
        for (var interval : intervals) {
            if (!significant(interval)) continue;
            double overlap = Math.min(endSeconds, interval.endSeconds())
                    - Math.max(startSeconds, interval.startSeconds());
            if (overlap > 0.0) covered += overlap;
        }
        return covered;
    }

    /** Candidate-window penalty used by the unified scorer. The unchanged
     *  leading gate still wins when it fires; otherwise any significant
     *  coverage inside the executed window is penalized. */
    static boolean significantForCandidate(List<TahoeVocalInterval> intervals,
                                           double startSeconds, double endSeconds) {
        return leading(intervals, startSeconds)
                || coverage(intervals, startSeconds, endSeconds) > 0.0;
    }
}
