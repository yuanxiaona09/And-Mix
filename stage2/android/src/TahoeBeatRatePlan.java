package dev.amautomix.diagnostics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** One beat-matched lane's rate automation, expressed on its own song clock.
 *
 * <p>{@link TahoeDuration.RateRamp} is Apple's {@code AmAppleRateRamp}: a
 * rate that ramps linearly across a <em>song</em> window. Playback time is the
 * integral of {@code 1 / rate}, so the real duration of a song span is not its
 * song span. The shared beat executor needs both directions:
 *
 * <ul>
 *   <li>{@link #rateAtSong(double)} — the rate to feed a time-pitch stream while
 *       it reads that song position;</li>
 *   <li>{@link #durationFor(double, double)} — how many output seconds a song
 *       window really occupies, used for planning and diagnostics;</li>
 *   <li>{@link #songAtOutput(double, double)} — inverse mapping so the executor
 *       can tell which song position the next output block reads.</li>
 * </ul>
 *
 * <p>Pure and Android-free so the mapping can be host tested. Audio-thread
 * callers only evaluate {@link #rateAtSong(double)}.
 */
final class TahoeBeatRatePlan {
    private final double[] start;
    private final double[] end;
    private final double[] from;
    private final double[] to;
    private final boolean stepped;

    private TahoeBeatRatePlan(double[] start, double[] end, double[] from, double[] to) {
        this.start = start;
        this.end = end;
        this.from = from;
        this.to = to;
        boolean constantSteps = start.length > 0;
        for (int i = 0; i < start.length; i++) {
            if (from[i] != to[i]) constantSteps = false;
        }
        this.stepped = constantSteps;
    }

    static TahoeBeatRatePlan of(List<TahoeDuration.RateRamp> ramps) {
        if (ramps == null || ramps.isEmpty()) return new TahoeBeatRatePlan(new double[0],
                new double[0], new double[0], new double[0]);
        var sorted = new ArrayList<TahoeDuration.RateRamp>(ramps.size());
        for (var ramp : ramps) {
            if (ramp == null || !Double.isFinite(ramp.start()) || !Double.isFinite(ramp.end())
                    || !Double.isFinite(ramp.startRate()) || !Double.isFinite(ramp.endRate())
                    || ramp.startRate() <= 0 || ramp.endRate() <= 0) continue;
            sorted.add(ramp);
        }
        sorted.sort(Comparator.comparingDouble(TahoeDuration.RateRamp::start));
        int n = sorted.size();
        double[] s = new double[n], e = new double[n], f = new double[n], t = new double[n];
        for (int i = 0; i < n; i++) {
            var ramp = sorted.get(i);
            s[i] = ramp.start();
            // Reversed endpoints collapse to their midpoint, matching the
            // resolver's own rule; an empty window would divide by zero.
            e[i] = ramp.end() >= ramp.start() ? ramp.end() : (ramp.start() + ramp.end()) / 2;
            f[i] = ramp.startRate();
            t[i] = ramp.endRate();
        }
        return new TahoeBeatRatePlan(s, e, f, t);
    }

    double endSong() {
        return end.length == 0 ? Double.NaN : end[end.length - 1];
    }

    boolean constant() {
        return start.length == 0;
    }

    /** Instantaneous rate at a song position; unit outside every ramp window. */
    double rateAtSong(double song) {
        if (!Double.isFinite(song) || start.length == 0) return 1;
        int index = segment(song);
        if (index < 0) return 1;
        double span = end[index] - start[index];
        if (span <= 0) return to[index];
        double position = (song - start[index]) / span;
        if (position <= 0) return from[index];
        if (position >= 1) return to[index];
        return from[index] + (to[index] - from[index]) * position;
    }

    /** Instantaneous rate for live audio rendering: holds the final ramp rate
     *  past {@code end[last]} so an outgoing track draining its tail buffer
     *  never snaps back to 1.0 (which reverses tempo direction at the end of
     *  the transition). Incoming lanes already end at 1.0, so holding
     *  {@code to[last]} is unity for incoming. */
    double rateAtSongHoldingTail(double song) {
        if (!Double.isFinite(song) || start.length == 0) return 1;
        if (song > end[end.length - 1]) return to[to.length - 1];
        return rateAtSong(song);
    }

    /** Output seconds consumed by the song span {@code [fromSong, toSong]}. */
    double durationFor(double fromSong, double toSong) {
        if (!Double.isFinite(fromSong) || !Double.isFinite(toSong) || toSong <= fromSong) return 0;
        if (start.length == 0) return toSong - fromSong;
        double total = 0;
        double cursor = fromSong;
        // Ramp windows are disjoint and sorted; walk the spans that overlap.
        for (int i = 0; i < start.length && cursor < toSong; i++) {
            if (end[i] <= cursor) continue;
            if (start[i] > cursor) {
                double gapEnd = Math.min(start[i], toSong);
                total += gapEnd - cursor;
                cursor = gapEnd;
                if (cursor >= toSong) break;
            }
            double spanEnd = Math.min(toSong, end[i]);
            if (spanEnd > cursor) {
                total += integral(cursor, spanEnd, i);
                cursor = spanEnd;
            }
        }
        if (cursor < toSong) total += toSong - cursor;
        return total;
    }

    /** Song position after {@code outputSeconds} of playback starting at
     *  {@code songOrigin}. Inverts {@link #durationFor(double, double)}. */
    double songAtOutput(double songOrigin, double outputSeconds) {
        if (!Double.isFinite(songOrigin) || !Double.isFinite(outputSeconds) || outputSeconds <= 0)
            return songOrigin;
        if (start.length == 0) return songOrigin + outputSeconds;
        if (stepped) {
            double remaining = outputSeconds;
            double cursor = songOrigin;
            for (int i = 0; i < start.length; i++) {
                if (end[i] <= cursor) continue;
                double spanStart = Math.max(cursor, start[i]);
                if (spanStart > cursor) {
                    double gap = spanStart - cursor;
                    if (remaining <= gap) return cursor + remaining;
                    remaining -= gap;
                    cursor = spanStart;
                }
                double cost = (end[i] - cursor) / from[i];
                if (remaining <= cost) return cursor + remaining * from[i];
                remaining -= cost;
                cursor = end[i];
            }
            return cursor + remaining;
        }
        double remaining = outputSeconds;
        double cursor = songOrigin;
        for (int i = 0; i < start.length; i++) {
            double spanStart = Math.max(cursor, start[i]);
            if (end[i] <= cursor) continue;
            if (spanStart > cursor) {
                double gap = spanStart - cursor;
                if (remaining <= gap) return cursor + remaining;
                remaining -= gap;
                cursor = spanStart;
            }
            double spanEnd = end[i];
            if (spanEnd <= cursor) continue;
            // Compare against the real output cost of this span, not a
            // rate-scaled guess: a guess inside the window still overflows the
            // ramp when the remaining output exceeds the window's own duration.
            if (remaining <= durationFor(cursor, spanEnd)) {
                // Fixed-point solve inside the linear segment.
                double lo = cursor, hi = spanEnd;
                for (int step = 0; step < 48; step++) {
                    double mid = (lo + hi) / 2;
                    if (durationFor(cursor, mid) < remaining) lo = mid; else hi = mid;
                }
                return (lo + hi) / 2;
            }
            remaining -= integral(cursor, spanEnd, i);
            cursor = spanEnd;
        }
        return cursor + remaining;
    }

    private int segment(double song) {
        int lo = 0, hi = start.length - 1, found = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (song < start[mid]) hi = mid - 1;
            else if (song > end[mid] || (song == end[mid] && mid < start.length - 1)) lo = mid + 1;
            else { found = mid; break; }
        }
        return found;
    }

    /** Analytic ∫ ds / rate over one linear-rate segment. */
    private double integral(double a, double b, int index) {
        if (from[index] == to[index]) return (b - a) / from[index];
        double span = end[index] - start[index];
        if (span <= 0) return (b - a) / to[index];
        double beta = (to[index] - from[index]) / span;
        double rateA = rateAtSong(a);
        double rateB = rateAtSong(b);
        if (Math.abs(beta) < 1e-12 || rateA <= 0 || rateB <= 0) {
            double mean = (rateA + rateB) / 2;
            return (b - a) / mean;
        }
        return Math.log(rateB / rateA) / beta;
    }
}
