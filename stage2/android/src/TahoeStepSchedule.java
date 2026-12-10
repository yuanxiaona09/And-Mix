package dev.amautomix.diagnostics;

import java.util.ArrayList;
import java.util.List;

/** Pure Java reference for Tahoe 25G83's stepped time-stretching schedule.
 *  The production audio path consumes the native step buffer; this type is the
 *  host-test model and computes the downbeat anchors fed back into it. */
final class TahoeStepSchedule {
    static final double DEFAULT_STEP_SECONDS = 0.2;

    private TahoeStepSchedule() {}

    /** {@code 0x27ecf437c} boundary loop. Anchors are transition seconds and
     *  must be finite and strictly increasing.
     *
     *  <p>The original emits a grid point only while two whole steps still fit
     *  before the current preferred anchor, then closes that anchor when at
     *  least one step remains. This is why {@code 0.0 -> 0.5} is
     *  {@code 0.0, 0.2, 0.5}. The final anchor is always preserved. */
    static List<Double> boundaries(List<Double> anchors, double step) {
        if (anchors == null || anchors.isEmpty() || !(step > 0) || !Double.isFinite(step))
            return List.of();
        for (int i = 0; i < anchors.size(); i++) {
            double value = anchors.get(i);
            if (!Double.isFinite(value) || (i > 0 && value <= anchors.get(i - 1)))
                return List.of();
        }
        double first = anchors.get(0);
        double end = anchors.get(anchors.size() - 1);
        if (end - first < step) return List.of();
        var out = new ArrayList<Double>();
        double previous = first;
        out.add(previous);
        double twoSteps = step + step;
        for (int i = 0; i < anchors.size(); i++) {
            double anchor = anchors.get(i);
            double remaining = anchor - previous;
            while (twoSteps <= remaining) {
                previous += step;
                out.add(previous);
                remaining = anchor - previous;
            }
            if (i + 1 == anchors.size()) {
                if (previous != anchor) {
                    previous = anchor;
                    out.add(previous);
                }
            } else if (remaining >= step) {
                previous = anchor;
                out.add(previous);
            }
        }
        return List.copyOf(out);
    }

    /** Converts a native step lane to one constant rate per step. */
    static List<TahoeDuration.RateRamp> steppedRamps(TahoeDuration.ScheduleLane lane) {
        if (lane == null || lane.steps() == 0) return List.of();
        var ramps = new ArrayList<TahoeDuration.RateRamp>(lane.steps());
        for (var step : lane.stepValues()) {
            double rate = step.rate();
            if (!Double.isFinite(rate) || rate <= 0) continue;
            ramps.add(new TahoeDuration.RateRamp(step.songStart(), step.songEnd(), rate, rate));
        }
        return List.copyOf(ramps);
    }

    /** Bar-domain downbeat song times for one prepared candidate, including the
     *  candidate endpoints. */
    static List<Double> downbeatSongTimes(TahoeDuration.Candidate candidate,
                                          List<TahoeFlexEvent> events) {
        if (candidate == null || events == null) return List.of();
        double start = candidate.start();
        double end = candidate.end();
        if (!(end > start) || !Double.isFinite(start) || !Double.isFinite(end)) return List.of();
        var times = new ArrayList<Double>();
        times.add(start);
        for (var downbeat : TahoeFlexEvent.downbeats(events)) {
            double time = downbeat.time();
            if (!(time > start + 1e-9 && time < end - 1e-9)) continue;
            if (time - times.get(times.size() - 1) <= 1e-9) continue;
            times.add(time);
        }
        if (end - times.get(times.size() - 1) <= 1e-9) {
            times.set(times.size() - 1, end);
        } else {
            times.add(end);
        }
        return List.copyOf(times);
    }

    /** 25G83 {@code PlaybackAlignment}: one shared transition-time grid for
     *  both lanes. Each lane's bar downbeats are paired by normalized index
     *  (Doubled/Halved relationships become 2:1 or 1:2 automatically). The
     *  shared output interval starts at the outgoing bar length and smoothly
     *  ends at the incoming bar length, so the outgoing rate enters at 1.0 and
     *  the incoming rate leaves at 1.0 while both map every paired downbeat to
     *  the same transition second. */
    static AlignedBeat alignedBeatSchedule(TahoeDuration.Candidate outgoing,
                                           List<Double> outgoingDownbeats,
                                           TahoeDuration.Candidate incoming,
                                           List<Double> incomingDownbeats,
                                           double step) {
        if (outgoing == null || incoming == null || outgoingDownbeats == null
                || incomingDownbeats == null || outgoingDownbeats.size() < 2
                || incomingDownbeats.size() < 2 || !(step > 0) || !Double.isFinite(step))
            return null;
        int intervals = Math.max(outgoingDownbeats.size(), incomingDownbeats.size()) - 1;
        if (intervals < 1) return null;
        double outStart = outgoingDownbeats.get(0);
        double outEnd = outgoingDownbeats.get(outgoingDownbeats.size() - 1);
        double inStart = incomingDownbeats.get(0);
        double inEnd = incomingDownbeats.get(incomingDownbeats.size() - 1);
        double meanOutSpan = (outEnd - outStart) / intervals;
        double meanInSpan = (inEnd - inStart) / intervals;
        if (!(meanOutSpan > 0) || !(meanInSpan > 0)
                || !Double.isFinite(meanOutSpan) || !Double.isFinite(meanInSpan)) {
            return null;
        }
        // Use smooth mean bar intervals matching macOS 25G83's linear AmAppleRateRamp
        // so live-drummer ±15 ms bar-to-bar jitter never causes the playback rate
        // derivative to wobble up and down mid-transition.
        double[] out = new double[intervals + 1];
        double[] in = new double[intervals + 1];
        for (int k = 0; k <= intervals; k++) {
            out[k] = outStart + meanOutSpan * k;
            in[k] = inStart + meanInSpan * k;
        }
        double[] shared = new double[intervals + 1];
        double outTempo = 1.0 / meanOutSpan;
        double inTempo = 1.0 / meanInSpan;
        for (int k = 1; k <= intervals; k++) {
            // Linear tempo (BPM = 1 / barDuration) ramp from outgoing to incoming:
            // integrating 1 / b(u) across bar k gives the exact logarithmic-mean
            // duration matching macOS 25G83's AmAppleRateRamp (eliminating the
            // Jensen's-inequality arithmetic-mean slowdown of +0.4 to +1.1 s).
            double u0 = (double) (k - 1) / intervals;
            double u1 = (double) k / intervals;
            double b0 = outTempo + (inTempo - outTempo) * u0;
            double b1 = outTempo + (inTempo - outTempo) * u1;
            double diff = b1 - b0;
            double duration = Math.abs(diff) > 1e-9 && b0 > 0 && b1 > 0
                    ? Math.log(b1 / b0) / diff
                    : 2.0 / (b0 + b1);
            if (!(duration > 0) || !Double.isFinite(duration)) duration = Math.max(meanOutSpan, meanInSpan);
            shared[k] = shared[k - 1] + duration;
        }
        var anchors = new ArrayList<Double>(shared.length);
        for (double value : shared) anchors.add(value);
        var boundaries = boundaries(anchors, step);
        if (boundaries.size() < 2) boundaries = List.of(0.0, shared[intervals]);
        double firstOutSpan = out[1] - out[0];
        double firstInSpan = in[1] - in[0];
        double lastOutSpan = out[intervals] - out[intervals - 1];
        double lastInSpan = in[intervals] - in[intervals - 1];
        var outgoingLane = lane(out, shared, boundaries, 1.0, lastOutSpan / lastInSpan);
        var incomingLane = lane(in, shared, boundaries, firstInSpan / firstOutSpan, 1.0);
        if (outgoingLane == null || incomingLane == null) return null;
        return new AlignedBeat(outgoingLane, incomingLane, List.copyOf(anchors));
    }

    record AlignedBeat(TahoeDuration.ScheduleLane outgoing,
                       TahoeDuration.ScheduleLane incoming,
                       List<Double> transitionAnchors) {}

    private static double[] resampleDownbeats(List<Double> values, int intervals) {
        int last = values.size() - 1;
        double[] result = new double[intervals + 1];
        for (int k = 0; k <= intervals; k++) {
            double position = last * (double) k / intervals;
            int index = (int) Math.floor(position);
            if (index >= last) {
                result[k] = values.get(last);
                continue;
            }
            double fraction = position - index;
            result[k] = values.get(index)
                    + (values.get(index + 1) - values.get(index)) * fraction;
        }
        return result;
    }

    /** Fritsch-Carlson monotone cubic Hermite (PCHIP) slopes so song(shared) is
     *  C1-smooth across bar boundaries while hitting every paired downbeat at
     *  its exact transition second with zero overshoot. */
    private static double[] pchipSlopes(double[] song, double[] shared,
                                        double entrySlope, double exitSlope) {
        int n = shared.length;
        double[] h = new double[n - 1];
        double[] delta = new double[n - 1];
        for (int i = 0; i < n - 1; i++) {
            h[i] = shared[i + 1] - shared[i];
            delta[i] = (song[i + 1] - song[i]) / h[i];
        }
        double[] m = new double[n];
        m[0] = clampSlope(entrySlope, delta[0]);
        m[n - 1] = clampSlope(exitSlope, delta[n - 2]);
        for (int i = 1; i < n - 1; i++) {
            double w1 = 2.0 * h[i] + h[i - 1];
            double w2 = h[i] + 2.0 * h[i - 1];
            double dPrev = delta[i - 1];
            double dNext = delta[i];
            if (dPrev > 0 && dNext > 0) {
                m[i] = (w1 + w2) / (w1 / dPrev + w2 / dNext);
            } else {
                m[i] = 0.5 * (dPrev + dNext);
            }
        }
        return m;
    }

    private static double clampSlope(double slope, double secant) {
        if (!Double.isFinite(slope) || slope <= 0) return secant;
        double min = secant * 0.25;
        double max = secant * 2.75;
        return Math.max(min, Math.min(max, slope));
    }

    private static TahoeDuration.ScheduleLane lane(double[] song, double[] shared,
                                                   List<Double> boundaries,
                                                   double entrySlope, double exitSlope) {
        if (boundaries.size() < 2) return null;
        double[] slopes = pchipSlopes(song, shared, entrySlope, exitSlope);
        var steps = new ArrayList<TahoeDuration.ScheduleStep>(boundaries.size() - 1);
        double previousSong = songAt(song, shared, slopes, boundaries.get(0));
        double previousTime = boundaries.get(0);
        for (int i = 1; i < boundaries.size(); i++) {
            double time = boundaries.get(i);
            double value = songAt(song, shared, slopes, time);
            if (!(value > previousSong) || !(time > previousTime)) return null;
            steps.add(new TahoeDuration.ScheduleStep(previousSong, value,
                    previousTime, time, previousTime, time));
            previousSong = value;
            previousTime = time;
        }
        return steps.isEmpty() ? null : new TahoeDuration.ScheduleLane(steps);
    }

    private static double songAt(double[] song, double[] shared, double[] slopes, double time) {
        if (time <= shared[0]) return song[0];
        int last = shared.length - 1;
        if (time >= shared[last]) return song[last];
        int low = 0, high = last;
        while (low + 1 < high) {
            int mid = (low + high) >>> 1;
            if (shared[mid] <= time) low = mid;
            else high = mid;
        }
        double span = shared[high] - shared[low];
        if (!(span > 0)) return song[high];
        double s = (time - shared[low]) / span;
        double oneMinus = 1.0 - s;
        double h00 = (1.0 + 2.0 * s) * oneMinus * oneMinus;
        double h10 = s * oneMinus * oneMinus;
        double h01 = s * s * (3.0 - 2.0 * s);
        double h11 = s * s * (s - 1.0);
        return h00 * song[low] + h10 * span * slopes[low]
                + h01 * song[high] + h11 * span * slopes[high];
    }

    /** Per-lane downbeat/bar anchors converted to transition seconds through the
     *  continuous recipe rate. The native step evaluator maps them back to the
     *  same song times, so every downbeat is an exact step boundary. */
    static List<Double> downbeatAnchors(TahoeDuration.Candidate candidate,
                                        List<TahoeFlexEvent> events,
                                        List<TahoeDuration.RateRamp> continuousRamps) {
        if (candidate == null || events == null || continuousRamps == null
                || continuousRamps.isEmpty()) return List.of();
        double start = candidate.start();
        double end = candidate.end();
        double span = end - start;
        if (!(span > 0) || !Double.isFinite(span)) return List.of();
        var rates = TahoeBeatRatePlan.of(continuousRamps);
        double outputSpan = rates.durationFor(start, end);
        if (!(outputSpan > 0) || !Double.isFinite(outputSpan)) return List.of();
        var anchors = new ArrayList<Double>();
        anchors.add(0.0);
        for (var downbeat : TahoeFlexEvent.downbeats(events)) {
            double time = downbeat.time();
            if (!(time > start + 1e-9 && time < end - 1e-9)) continue;
            double transition = rates.durationFor(start, time);
            if (!Double.isFinite(transition) || transition <= 0 || transition >= outputSpan) continue;
            if (transition - anchors.get(anchors.size() - 1) <= 1e-9) continue;
            anchors.add(transition);
        }
        anchors.add(outputSpan);
        return List.copyOf(anchors);
    }
}
