package dev.amautomix.diagnostics;

import java.nio.ByteBuffer;
import java.util.List;

final class TahoeSmartCrossFade {
    private static final int SAMPLE_BYTES = 2 * Double.BYTES;
    private static final double WINDOW_SECONDS = 1.0;
    // 25G83 0x27eccdc3c / 0x27eccdb30 / 0x27ecaed14.
    private static final double MIN_AVG_LOUDNESS = -30.0;
    private static final double MAX_FADE_RATE = 1.0;
    private static final double TREND_DELTA_DB = 6.0;
    private static final double TREND_DEADBAND_DB = 1.0;
    // 25G83 0x27ecaed14 loudness trend codes.
    private static final int TREND_NEUTRAL = 0x80;
    private static final int TREND_UNAVAILABLE = 0xFE;
    private static final double MAX_OUTGOING_SECONDS = 5.0;
    private static final double MIN_TRUNCATED_SECONDS = 2.0;
    private static final double BASE_STYLE_SCORE = 3.0;
    private static final double END_TIME_SCORE_WEIGHT = 0.001;

    private TahoeSmartCrossFade() {}

    static boolean acceptsSectionTrend(ByteBuffer map, TahoeFlexEvent.SongInterval section, boolean outgoing) {
        return sectionTrendTag(map, section, outgoing) >= 0;
    }

    static int sectionTrendTag(ByteBuffer map, TahoeFlexEvent.SongInterval section, boolean outgoing) {
        if (map == null) return outgoing ? -1 : TREND_UNAVAILABLE;
        double start = section.start().time();
        double end = section.end().time();
        int count = map.limit() / SAMPLE_BYTES;
        int sectionStart = 0;
        while (sectionStart < count && sampleTime(map, sectionStart) < start) sectionStart++;
        int sectionEnd = sectionStart;
        while (sectionEnd < count && sampleTime(map, sectionEnd) <= end) sectionEnd++;
        if (sectionStart == sectionEnd) return outgoing ? -1 : TREND_UNAVAILABLE;

        if (outgoing) {
            int tailStart = sectionEnd;
            while (tailStart > sectionStart && sampleTime(map, tailStart - 1) == end) tailStart--;
            if (tailStart == count) return -1;
            double sectionMean = meanLevel(map, sectionStart, sectionEnd);
            double tailMean = meanLevel(map, tailStart, count);
            double delta = tailMean - sectionMean;
            boolean consistent = hasConsistentTrend(map, tailStart, count);
            int consistency = consistencyBit(delta, consistent);
            int tag = delta <= -TREND_DELTA_DB ? (0x40 | consistency)
                    : delta >= TREND_DELTA_DB ? consistency : 0x80;
            // 25G83 0x27ecd7418-0x27ecd742c:
            // tag <= 0xFD && (tag & 0xC0) == 0x40 && (tag & 0x3F) != 0.
            boolean fading = delta <= -TREND_DELTA_DB
                    && (tag & 0xC0) == 0x40 && (tag & 0x3F) != 0;
            TransitionDiagnostics.emit("tahoe-smart-outgoing-trend"
                    + " sectionStart=" + start + " sectionEnd=" + end
                    + " sectionMean=" + sectionMean + " tailMean=" + tailMean
                    + " delta=" + delta + " tag=" + tag
                    + " consistent=" + consistent + " fading=" + fading);
            return fading ? tag : -1;
        }
        // 25G83 0x27ecaed14: same +/-6 dB delta and consistency bit on the
        // incoming start section. Neutral is 0x80, falling is 0x40|bit and
        // rising is 0x80|bit; every nonzero code feeds 0x27ecd9860's 4/44
        // branch.
        int headEnd = sectionStart;
        while (headEnd < sectionEnd && sampleTime(map, headEnd) == start) headEnd++;
        if (headEnd == 0) return TREND_UNAVAILABLE;
        double headMean = meanLevel(map, 0, headEnd);
        double sectionMean = meanLevel(map, sectionStart, sectionEnd);
        double delta = sectionMean - headMean;
        boolean consistent = hasConsistentTrend(map, 0, headEnd);
        int tag = delta >= TREND_DELTA_DB ? consistencyBit(delta, consistent)
                : delta > -TREND_DELTA_DB ? TREND_NEUTRAL
                : (0x40 | consistencyBit(delta, consistent));
        TransitionDiagnostics.emit("tahoe-smart-incoming-trend delta=" + delta
                + " consistent=" + consistent + " tag=" + tag + " headEnd=" + headEnd);
        return tag;
    }

    /** 25G83 0x27ecaf460. The flag is the region's continuity bit. */
    private static int consistencyBit(double delta, boolean consistent) {
        if (Math.abs(delta) < TREND_DEADBAND_DB) return 1;
        if (!consistent) return 1;
        return delta < 0.0 ? 2 : 0;
    }

    static int preferredStyleFromTrend(int incomingTag, double outgoingNonSilentSeconds) {
        boolean longTail = outgoingNonSilentSeconds >= 5.0;
        // 25G83 0x27ecd9860: only param_5 == 0 selects 3/33; every other
        // trend code (0x80 neutral, 0xFE unavailable, 0x40|bit falling,
        // 0x80|bit rising) selects 4/44.
        if ((incomingTag & 0xff) == 0) return longTail ? 3 : 33;
        return longTail ? 4 : 44;
    }

    record CandidateScore(int style, double score) {}

    static List<CandidateScore> scoreCandidates(StylingRegions regions, int incomingTag,
                                                 double outgoingNonSilentSeconds, boolean lateToEarly) {
        if (regions == null || incomingTag < 0) return List.of();
        int preferredStyle = preferredStyleFromTrend(incomingTag, outgoingNonSilentSeconds);
        // Tahoe's placement tag adds this term only to candidates with a positive base score.
        double endTimeTerm = lateToEarly ? regions.outgoingEnd() - regions.incomingEnd() : 0.0;
        double score = BASE_STYLE_SCORE + END_TIME_SCORE_WEIGHT * endTimeTerm;
        return List.of(new CandidateScore(3, preferredStyle == 3 ? score : 0.0),
                new CandidateScore(33, preferredStyle == 33 ? score : 0.0),
                new CandidateScore(4, preferredStyle == 4 ? score : 0.0),
                new CandidateScore(44, preferredStyle == 44 ? score : 0.0));
    }

    private static double meanLevel(ByteBuffer map, int start, int end) {
        double sum = 0.0;
        for (int index = start; index < end; index++) sum += sampleLevel(map, index);
        return sum / (end - start);
    }

    record StylingRegions(double outgoingStart, double outgoingEnd, double incomingStart, double incomingEnd) {}

    enum AfterPlacement { UNKNOWN, INVALID_REQUEST, NO_REGIONS, TOO_EARLY, ALLOWED }

    static AfterPlacement outgoingAfterPlacement(StylingRegions regions, Long outgoingUs,
                                                   double outgoingTrackSeconds) {
        if (outgoingUs == null) return AfterPlacement.UNKNOWN;
        double currentSeconds = outgoingUs / 1_000_000.0;
        // Tahoe 0x2721dd674 validates the request before checking the region.
        if (!(currentSeconds >= 0.0 && currentSeconds <= outgoingTrackSeconds)) {
            return AfterPlacement.INVALID_REQUEST;
        }
        if (regions == null) return AfterPlacement.NO_REGIONS;
        return regions.outgoingStart() >= currentSeconds && regions.outgoingEnd() >= currentSeconds
                ? AfterPlacement.ALLOWED : AfterPlacement.TOO_EARLY;
    }

    record TransitionTiming(double durationSeconds, double midpointSeconds) {
        // Tahoe 0x272195120 and 0x2721946b4 consume the spans after time mapping.
        static TransitionTiming fromMappedSpans(double outgoingSeconds, double incomingSeconds) {
            double duration = Math.max(outgoingSeconds, incomingSeconds);
            return new TransitionTiming(duration, duration * 0.5);
        }
    }

    /** Native Smart region. 25G83 builds the outgoing region from the last
     *  outgoing song section and clamps its end to the outgoing track; the
     *  transition duration is that outgoing span. It does not shorten the
     *  region to the incoming section length and has no 60-second cap (only
     *  the 2-second minimum below). The incoming region is then aligned to the
     *  same duration. */
    static StylingRegions stylingRegionsFromSections(double outgoingStart, double outgoingEnd,
                                                     double incomingStart, double incomingTrackSeconds) {
        if (!Double.isFinite(outgoingStart) || !Double.isFinite(outgoingEnd)
                || !Double.isFinite(incomingStart) || !Double.isFinite(incomingTrackSeconds)
                || outgoingStart < 0.0 || outgoingEnd <= outgoingStart
                || incomingStart < 0.0 || incomingTrackSeconds <= 0.0) return null;
        double duration = outgoingEnd - outgoingStart;
        if (!(duration >= MIN_TRUNCATED_SECONDS)) return null;
        if (incomingTrackSeconds - incomingStart < duration) return null;
        return new StylingRegions(outgoingStart, outgoingEnd, incomingStart,
                incomingStart + duration);
    }

    /** Truncates the outgoing side to the track and keeps the incoming side
     *  aligned to the resulting duration. */
    static StylingRegions truncateStylingRegions(StylingRegions regions, double outgoingTrackSeconds) {
        if (regions == null || regions.outgoingStart() >= outgoingTrackSeconds) return null;
        double outgoingEnd = Math.min(regions.outgoingEnd(), outgoingTrackSeconds);
        double duration = outgoingEnd - regions.outgoingStart();
        if (!(duration >= MIN_TRUNCATED_SECONDS)) return null;
        return new StylingRegions(regions.outgoingStart(), outgoingEnd, regions.incomingStart(),
                regions.incomingStart() + duration);
    }

    record OutgoingLoudnessGate(boolean pass, int samples, double fadeRate, double average) {}

    /** 25G83 0x27ecc9568 -> 0x27ecca724 -> 0x27eccda1c: Beat outgoing candidate
     *  loudness gate. Keeps a candidate region only when its loudness samples
     *  in [start, end] have average > -30 dB and |fadeRate| < 1.0 dB/s. */
    static OutgoingLoudnessGate evaluateOutgoingLoudnessGate(ByteBuffer map, double start, double end) {
        if (map == null || !Double.isFinite(start) || !Double.isFinite(end) || !(end > start)) {
            return new OutgoingLoudnessGate(true, -1, Double.NaN, Double.NaN);
        }
        int count = map.limit() / SAMPLE_BYTES;
        int first = 0;
        while (first < count && sampleTime(map, first) < start) first++;
        int last = first;
        while (last < count && sampleTime(map, last) <= end) last++;
        int samples = last - first;
        if (samples == 0) return new OutgoingLoudnessGate(false, 0, Double.NaN, Double.NaN);
        double fadeRate = loudnessSlope(map, first, last, Double.POSITIVE_INFINITY);
        double average = meanLevel(map, first, last);
        boolean pass = !(Double.isFinite(fadeRate) && Math.abs(fadeRate) >= MAX_FADE_RATE)
                && average > MIN_AVG_LOUDNESS;
        return new OutgoingLoudnessGate(pass, samples, fadeRate, average);
    }

    static boolean passesOutgoingLoudnessGate(ByteBuffer map, double start, double end) {
        return evaluateOutgoingLoudnessGate(map, start, end).pass();
    }

    static double outgoingNonSilentDuration(ByteBuffer map, double lastSectionEnd) {
        if (map == null || !Double.isFinite(lastSectionEnd)) return Double.NaN;
        int count = map.limit() / SAMPLE_BYTES;
        int first = 0;
        while (first < count && sampleTime(map, first) < lastSectionEnd) first++;
        int end = first;
        // 25G83 0x27eccda1c: region average loudness > -30 dB and
        // |fade rate| < 1.0. The candidate region is the contiguous
        // non-silent run at the outgoing section end.
        while (end < count && sampleLevel(map, end) > MIN_AVG_LOUDNESS) end++;
        if (end == first) {
            TransitionDiagnostics.emit("tahoe-smart-nonsilent lastSectionEnd=" + lastSectionEnd
                    + " duration=0.0 threshold=" + MIN_AVG_LOUDNESS
                    + " first=" + first + " end=" + end);
            return 0.0;
        }
        double average = meanLevel(map, first, end);
        double fadeRate = loudnessSlope(map, first, end, Double.POSITIVE_INFINITY);
        if (!(average > MIN_AVG_LOUDNESS) || !(Math.abs(fadeRate) <= MAX_FADE_RATE + 1e-4)) {
            TransitionDiagnostics.emit("tahoe-smart-nonsilent-reject lastSectionEnd=" + lastSectionEnd
                    + " average=" + average + " fadeRate=" + fadeRate
                    + " threshold=" + MIN_AVG_LOUDNESS + " maxFade=" + MAX_FADE_RATE);
            return 0.0;
        }
        double duration = sampleTime(map, end - 1) - sampleTime(map, first);
        TransitionDiagnostics.emit("tahoe-smart-nonsilent lastSectionEnd=" + lastSectionEnd
                + " duration=" + duration + " average=" + average
                + " fadeRate=" + fadeRate + " threshold=" + MIN_AVG_LOUDNESS
                + " first=" + first + " end=" + end);
        return duration;
    }

    static StylingRegions stylingRegions(double lastSectionEnd, double stableSeconds,
                                         double outgoingTrackSeconds, double incomingTrackSeconds,
                                         List<TahoeFlexEvent> incomingEvents, double nonSilentStart) {
        return stylingRegionsAt(lastSectionEnd + stableSeconds, outgoingTrackSeconds,
                incomingTrackSeconds, incomingEvents, nonSilentStart);
    }

    /** Build the styling pair anchored on an explicit outgoing start (a downbeat
     *  candidate from the native selector) instead of the last section end. */
    static StylingRegions stylingRegionsAt(double outgoingStart, double outgoingTrackSeconds,
                                           double incomingTrackSeconds,
                                           List<TahoeFlexEvent> incomingEvents, double nonSilentStart) {
        return stylingRegionsAt(outgoingStart, outgoingTrackSeconds, incomingTrackSeconds,
                incomingEvents, nonSilentStart, MAX_OUTGOING_SECONDS);
    }

    /** Transition length comes from the incoming lane's first section, not a
     *  fixed cap: the first song must keep playing for that span. */
    static StylingRegions stylingRegionsAt(double outgoingStart, double outgoingTrackSeconds,
                                           double incomingTrackSeconds,
                                           List<TahoeFlexEvent> incomingEvents, double nonSilentStart,
                                           double transitionSeconds) {
        if (!Double.isFinite(outgoingStart) || !(outgoingStart >= 0.0)
                || !Double.isFinite(transitionSeconds) || !(transitionSeconds > 0.0)) return null;
        double outgoingEnd = Math.min(outgoingTrackSeconds, outgoingStart + transitionSeconds);
        double duration = outgoingEnd - outgoingStart;
        if (!(duration > 0.0)) return null;
        // 25G83 0x27ecda8c4/0x27ecd9000 uses the incoming loudness
        // region start; it does not take a minimum with a rhythmic start.
        double incomingStart = !Double.isNaN(nonSilentStart)
                ? nonSilentStart : incomingRhythmicStart(incomingEvents, duration);
        if (Double.isNaN(incomingStart)) return null;
        if (!(incomingTrackSeconds - incomingStart >= duration)) return null;
        return new StylingRegions(outgoingStart, outgoingEnd, incomingStart, incomingStart + duration);
    }

    /** 25G83 0x27ecda2c8 rhythmic start of the incoming start section. The
     *  first section boundary (a downbeat) is the rhythmic anchor; fall back to
     *  the first bar/downbeat when no section marker is present. */
    static double incomingRhythmicStart(List<TahoeFlexEvent> events) {
        if (events == null) return Double.NaN;
        for (var event : events) {
            if (event.scale() == 3) return event.time();
        }
        for (var event : events) {
            if (event.scale() >= 1) return event.time();
        }
        return Double.NaN;
    }

    static double incomingRhythmicStart(List<TahoeFlexEvent> events, double outgoingDuration) {
        double sectionStart = Double.NaN;
        for (var event : events) {
            if (event.scale() == 3) {
                sectionStart = event.time();
                break;
            }
        }
        if (Double.isNaN(sectionStart)) return Double.NaN;

        double previous = Double.NaN;
        double latest = Double.NaN;
        for (var event : events) {
            if (event.time() >= sectionStart) break;
            if (event.scale() == 0) continue;
            previous = latest;
            latest = event.time();
        }
        // Tahoe searches the last two preceding downbeats in their original order.
        if (sectionStart - previous <= outgoingDuration) return previous;
        if (sectionStart - latest <= outgoingDuration) return latest;
        return Double.NaN;
    }

    static double incomingNonSilentStart(ByteBuffer map, TahoeFlexEvent.SongInterval firstSection) {
        if (map == null || firstSection == null) return Double.NaN;
        double sectionStart = firstSection.start().time();
        double sectionEnd = firstSection.end().time();
        int sampleCount = map.limit() / SAMPLE_BYTES;
        int index = 0;
        int lastBeforeOrAtStart = -1;
        while (index < sampleCount && sampleTime(map, index) < sectionStart) {
            lastBeforeOrAtStart = index++;
        }
        if (index == sampleCount || sampleTime(map, index) > sectionEnd) return Double.NaN;
        if (sampleTime(map, index) == sectionStart) lastBeforeOrAtStart = index;
        double start = Double.NaN;
        for (int sample = lastBeforeOrAtStart; sample >= 0; sample--) {
            if (sampleLevel(map, sample) <= MIN_AVG_LOUDNESS) break;
            start = sampleTime(map, sample);
        }
        return start;
    }

    static double outgoingStableDuration(ByteBuffer map, TahoeFlexEvent.SongInterval lastSection) {
        if (map == null || lastSection == null) return Double.NaN;
        double sectionStart = lastSection.start().time();
        double sectionEnd = lastSection.end().time();
        int sampleCount = map.limit() / SAMPLE_BYTES;
        int firstSectionSample = 0;
        while (firstSectionSample < sampleCount
                && sampleTime(map, firstSectionSample) < sectionStart) firstSectionSample++;
        int firstTailSample = firstSectionSample;
        while (firstTailSample < sampleCount
                && sampleTime(map, firstTailSample) < sectionEnd) firstTailSample++;
        if (firstTailSample == sampleCount || sampleTime(map, firstSectionSample) > sectionEnd) {
            return Double.NaN;
        }
        var smoothed = ByteBuffer.allocate((sampleCount - firstTailSample) * SAMPLE_BYTES);
        double level = sampleLevel(map, firstTailSample);
        for (int index = firstTailSample; index < sampleCount; index++) {
            // UNVERIFIED LOCAL HEURISTIC: 0.5/0.5 smoothing is not traced to
            // the 25G83 provider; the raw and smoothed results are logged.
            level = level * 0.5 + sampleLevel(map, index) * 0.5;
            smoothed.putDouble(level).putDouble(sampleTime(map, index));
        }
        double stable = stableDurationBeforeFadeOut(smoothed, 0, sampleCount - firstTailSample);
        TransitionDiagnostics.emit("tahoe-smart-stable sectionEnd=" + sectionEnd
                + " stable=" + stable + " tailSamples=" + (sampleCount - firstTailSample)
                + " smoothing=0.5");
        return stable;
    }

    // The native loudness map stores level first and timestamp second.
    // firstSample and endSample delimit the outgoing loudness region.
    static double stableDurationBeforeFadeOut(ByteBuffer map, int firstSample, int endSample) {
        if (firstSample >= endSample) return 0.0;
        double start = sampleTime(map, firstSample);
        double lastStart = sampleTime(map, endSample - 1) - WINDOW_SECONDS;
        for (int index = firstSample; index < endSample; index++) {
            double time = sampleTime(map, index);
            if (time > lastStart) break;
            double slope = loudnessSlope(map, index, endSample, time + WINDOW_SECONDS);
            if (slope <= -MAX_FADE_RATE && hasConsistentTrend(map, index, endSample)) {
                return time - start;
            }
        }
        return 0.0;
    }

    private static double loudnessSlope(ByteBuffer map, int start, int end, double lastTime) {
        double sumTime = 0.0;
        double sumLevel = 0.0;
        double sumTimeSquared = 0.0;
        double sumTimeLevel = 0.0;
        int count = 0;
        for (int index = start; index < end; index++) {
            double time = sampleTime(map, index);
            if (time > lastTime) break;
            double level = sampleLevel(map, index);
            sumTime += time;
            sumLevel += level;
            sumTimeSquared += time * time;
            sumTimeLevel += time * level;
            count++;
        }
        double denominator = count * sumTimeSquared - sumTime * sumTime;
        if (denominator == 0.0) return Double.NaN;
        return (count * sumTimeLevel - sumTime * sumLevel) / denominator;
    }

    // UNVERIFIED LOCAL HEURISTIC: direction-change counting is not traced to
    // the 25G83 provider.  Removed from the outgoing admission gate; still used
    // by the incoming tag and stable-duration scan until the provider is ported.
    private static boolean hasConsistentTrend(ByteBuffer map, int start, int end) {
        if (end - start < 4) return true;
        boolean hasDirection = false;
        boolean rising = false;
        int changes = 0;
        for (int index = start + 1; index < end; index++) {
            double difference = sampleLevel(map, index) - sampleLevel(map, index - 1);
            if (difference == 0.0) continue;
            boolean nextRising = difference > 0.0;
            if (hasDirection && rising != nextRising && ++changes == 2) return false;
            rising = nextRising;
            hasDirection = true;
        }
        return true;
    }

    private static double sampleTime(ByteBuffer map, int index) {
        return map.getDouble(index * SAMPLE_BYTES + Double.BYTES);
    }

    private static double sampleLevel(ByteBuffer map, int index) {
        return map.getDouble(index * SAMPLE_BYTES);
    }
}
