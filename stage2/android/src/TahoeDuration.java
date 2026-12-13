package dev.amautomix.diagnostics;

import java.util.WeakHashMap;
import java.util.ArrayList;
import java.util.List;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.Consumer;

final class TahoeDuration {
    private record Sample(long metadataMs, long upstreamUs) {}
    record Fallback(double leadSeconds, double followSeconds, boolean fixture) {
        long startUs() {
            return Math.round((leadSeconds - 2.0) * 1_000_000);
        }

        float gain(boolean incoming, long leadTimeUs) {
            double time = (incoming ? leadTimeUs - startUs() : leadTimeUs) / 1_000_000.0;
            return fallbackGain(leadSeconds, followSeconds, incoming ? 1 : 0, time);
        }
    }

    private final WeakHashMap<Object, Sample> samples = new WeakHashMap<>();

    TahoeDuration(String apkPath) {
        System.load(apkPath + "!/lib/arm64-v8a/libam_apple_schedule.so");
    }

    synchronized void observe(Object item, long metadataMs, long durationUs, boolean dynamic) {
        if (metadataMs > 0) {
            samples.put(item, new Sample(metadataMs, dynamic ? -1 : durationUs));
        } else {
            samples.remove(item);
        }
    }

    synchronized void forget(Object item) {
        samples.remove(item);
    }

    synchronized Long observedAssetDurationUs(Object item) {
        Sample sample = samples.get(item);
        return sample != null && sample.upstreamUs() > 0 ? sample.upstreamUs() : null;
    }

    /** Policy bounds use the observed player asset duration when available and
     *  fall back to the catalog/planning duration. The two values remain
     *  separate inputs; this is only a null-duration fallback. */
    static Long policyDurationUs(Long observedAssetUs, Long catalogUs) {
        return observedAssetUs != null ? observedAssetUs : catalogUs;
    }

    synchronized Long catalogDurationUs(Object item) {
        Sample sample = samples.get(item);
        return sample != null && sample.metadataMs() > 0 ? sample.metadataMs() * 1000 : null;
    }

    /** Candidate input resolution only; qualification is a separate policy step. */
    synchronized Fallback fallbackCandidateDurations(Object lead, Object follow) {
        Sample a = samples.get(lead), b = samples.get(follow);
        if (a == null || b == null || (a.metadataMs() <= 0 && a.upstreamUs() <= 0)
                || (b.metadataMs() <= 0 && b.upstreamUs() <= 0)) return null;
        return new Fallback(fallbackSeconds(a.metadataMs(), a.upstreamUs()),
                fallbackSeconds(b.metadataMs(), b.upstreamUs()), false);
    }

    record FallbackRegions(double leadStart, double leadEnd, double followStart, double followEnd) {}

    /** be818–be91c and bedfc–bee04: both durations must be >=2;
     * the incoming styling region is [0,2], not the whole incoming song. */
    static FallbackRegions fallbackRegions(double leadSeconds, double followSeconds) {
        if (!(leadSeconds >= 2.0 && followSeconds >= 2.0)) return null;
        return new FallbackRegions(leadSeconds + -2.0, leadSeconds, 0.0, 2.0);
    }

    /** Original fallback requires the shared duration-complexity mask to be
     * exactly 1. The fixture is the only exception and is compiled only into
     * the experiment build. */
    static boolean fallbackExecutable(int allowedComplexities, boolean fixture) {
        return allowedComplexities == 1 || fixture;
    }

    synchronized Fallback fallback(Object lead, Object follow) {
        Sample a = samples.get(lead);
        Sample b = samples.get(follow);
        if (a == null || b == null || a.upstreamUs() < 2_000_000 || b.upstreamUs() < 2_000_000) {
            return null;
        }
        int allowed = complexities(a.metadataMs(), a.upstreamUs())
                & complexities(b.metadataMs(), b.upstreamUs());
        // The fixture exercises the adapter with the two measured assets.
        boolean fixture = FallbackPlaybackFixture.ENABLED && allowed != 1
                && a.metadataMs() == 171_000 && a.upstreamUs() == 171_084_625
                && b.metadataMs() == 262_000 && b.upstreamUs() == 262_733_786;
        if (!fallbackExecutable(allowed, fixture)) return null;
        return new Fallback(fallbackSeconds(a.metadataMs(), a.upstreamUs()),
                fallbackSeconds(b.metadataMs(), b.upstreamUs()), fixture);
    }

    /** Adopt the regions selected by the unified policy for this exact pair.
     * The duration-complexity gate is re-applied here so a policy payload can
     * never bypass a known rejection. */
    synchronized Fallback fallback(Object lead, Object follow, FallbackRegions regions) {
        if (regions == null) return null;
        Sample a = samples.get(lead);
        Sample b = samples.get(follow);
        if (a == null || b == null || a.upstreamUs() < 2_000_000 || b.upstreamUs() < 2_000_000) {
            return null;
        }
        int allowed = complexities(a.metadataMs(), a.upstreamUs())
                & complexities(b.metadataMs(), b.upstreamUs());
        boolean fixture = FallbackPlaybackFixture.ENABLED && allowed != 1
                && a.metadataMs() == 171_000 && a.upstreamUs() == 171_084_625
                && b.metadataMs() == 262_000 && b.upstreamUs() == 262_733_786;
        if (!fallbackExecutable(allowed, fixture)) return null;
        return new Fallback(regions.leadEnd(), regions.followEnd(), fixture);
    }

    synchronized void compare(Object item, int id, String role, Consumer<String> log) {
        Sample sample = samples.get(item);
        if (sample != null) {
            int mask = complexities(sample.metadataMs(), sample.upstreamUs());
            double fallback = fallbackSeconds(sample.metadataMs(), sample.upstreamUs());
            log.accept("tahoe-duration item=" + id + " role=" + role
                    + " metadataMs=" + sample.metadataMs() + " upstreamUs=" + sample.upstreamUs()
                    + " complexityMask=" + mask + " fallbackSeconds=" + fallback);
        }
    }

    synchronized int pairDurationComplexities(Object lead, Object follow) {
        Sample outgoing = samples.get(lead);
        Sample incoming = samples.get(follow);
        if (outgoing == null || incoming == null) return -1;
        return complexities(outgoing.metadataMs(), outgoing.upstreamUs())
                & complexities(incoming.metadataMs(), incoming.upstreamUs());
    }

    static String smartDurationAdmission(int mask) {
        if (mask < 0) return "unknown";
        // Tahoe assigns Smart the complexity enum tag 2.
        return (mask & (1 << 2)) == 0 ? "rejected" : "allowed";
    }

    static native boolean significantVocalInterval(double start, double end, int strength, double leadEnd);

    static native double vocalScoreFactor(boolean significant);

    static native int windowRelationship(double leadPeriod, double followPeriod, int followBars);

    record TempoSegment(long firstBeat, long endBeatExclusive, double bpm) {}

    static List<TempoSegment> tempoSegments(List<TahoeFlexEvent.TempoSpan> spans) {
        if (spans.size() < 5) return List.of();
        var input = ByteBuffer.allocateDirect(Math.multiplyExact(spans.size(), 32)).order(ByteOrder.nativeOrder());
        var output = ByteBuffer.allocateDirect(Math.multiplyExact(spans.size() / 5, 32)).order(ByteOrder.nativeOrder());
        for (var span : spans) {
            input.putLong(span.firstBeat()).putLong(span.endBeat()).putDouble(span.start()).putDouble(span.end());
        }
        int count = buildTempoSegments(input, spans.size(), output);
        if (count < 0) return null;
        var segments = new java.util.ArrayList<TempoSegment>(count);
        for (int index = 0; index < count; index++) {
            output.position(index * 32);
            segments.add(new TempoSegment(output.getLong(), output.getLong(), output.getDouble()));
        }
        return segments;
    }

    private static native int buildTempoSegments(ByteBuffer input, int count, ByteBuffer output);

    record Candidate(long firstBeat, double start, long firstIndex,
                     long lastBeat, double end, long lastIndex) {
        boolean hasBarRange(List<TahoeFlexEvent> events) {
            // 25G83 scale 1 is a bar/downbeat, scale 2 a segment and scale 3 a
            // section. The candidate grid moved to scale 1 in .235, so requiring
            // scale >= 2 here rejects every bar-aligned Beat candidate.
            return events.get((int) firstBeat).scale() >= 1 && events.get((int) lastBeat).scale() >= 1;
        }

        Candidate withStart(long event, double seconds, long nonShortOrdinal) {
            return new Candidate(event, seconds, nonShortOrdinal, lastBeat, end, lastIndex);
        }
    }

    record PreparedBeatPair(Candidate outgoing, Candidate incoming) {}

    static PreparedBeatPair prepareBeatPairFromStructure(Candidate outgoing, Candidate incoming,
            int relationship, long recipeLength, List<TahoeFlexEvent> outgoingEvents,
            List<TahoeFlexEvent> incomingEvents) {
        if (outgoingEvents == null) return null;
        // Fixed SongStructure metadata: +0x10 downbeatEvents, +0x08 beatEvents.
        return prepareBeatPair(outgoing, incoming, relationship, recipeLength,
                TahoeFlexEvent.downbeats(outgoingEvents), incomingEvents);
    }

    /** b9db4: outgoing search uses 0xbc30, incoming uses 0x897c.
     * The caller must supply the original analysis+0x10 boundary table;
     * do not infer it from seconds or silently substitute all events. */
    static PreparedBeatPair prepareBeatPair(Candidate outgoing, Candidate incoming,
            int relationship, long recipeLength, List<TahoeFlexEvent.Downbeat> outgoingBoundaries,
            List<TahoeFlexEvent> incomingEvents) {
        if (outgoing == null || incoming == null || recipeLength < 0
                || relationship < 0 || relationship > 2
                || outgoingBoundaries == null || incomingEvents == null) return null;
        long target = Math.max(Math.max(Math.subtractExact(outgoing.lastIndex(), recipeLength),
                outgoing.firstIndex()), 0);
        Candidate trimmed = null;
        for (int bar = 0; bar < outgoingBoundaries.size(); bar++) {
            var boundary = outgoingBoundaries.get(bar);
            if (bar == target) {
                trimmed = outgoing.withStart(boundary.eventOrdinal(), boundary.time(), target);
                break;
            }
        }
        if (trimmed == null) return null;
        // 194ee8 returns FULL event ordinal span, not the non-short span.
        long span = Math.subtractExact(trimmed.lastBeat(), trimmed.firstBeat());
        long requested = relationship == 0 ? Math.multiplyExact(span, 2)
                : relationship == 1 ? span : span / 2;
        long available = Math.subtractExact(incoming.lastBeat(), incoming.firstBeat());
        long first = Math.subtractExact(incoming.lastBeat(), Math.min(available, requested));
        long nonShort = -1;
        for (int event = 0; event < incomingEvents.size(); event++) {
            var value = incomingEvents.get(event);
            if (value.scale() == 0) continue;
            nonShort++;
            if (event == first) return new PreparedBeatPair(trimmed,
                    incoming.withStart(event, value.time(), nonShort));
        }
        return null;
    }

    /** 25A354 b8d6c -> b8f1c -> b9198. The witness discriminator
     * 0x897c reads FULL EVENT ordinals, not bar/non-short ordinals. */
    static Candidate styleTwelveIncoming(Candidate original, int relationship,
                                          List<TahoeFlexEvent> events) {
        if (original == null || relationship < 0 || relationship > 2
                || original.firstBeat() < 0 || original.lastBeat() < original.firstBeat()
                || original.lastBeat() >= events.size()) return null;
        int shift = relationship == 0 ? 32 : relationship == 1 ? 16 : 8;
        long first = Math.addExact(original.firstBeat(), shift);
        long last = Math.addExact(original.lastBeat(), shift);
        if (first < 0 || last < first || last >= events.size()
                || events.get((int)first).scale() == 0 || events.get((int)last).scale() == 0) return null;
        long ordinal = -1, firstIndex = -1, lastIndex = -1;
        for (int event = 0; event <= last; event++) {
            if (events.get(event).scale() != 0) ordinal++;
            if (event == first) firstIndex = ordinal;
            if (event == last) lastIndex = ordinal;
        }
        return new Candidate(first, events.get((int)first).time(), firstIndex,
                last, events.get((int)last).time(), lastIndex);
    }

    /** b45f4 subtracts 0xbc30 non-short ordinals; bafd0 scales incoming by
     * the relationship. 25G83 0x27ecd1990 accepts an overlap of at least 8
     * bars, so the matching count is the shorter of the two aligned spans;
     * it is not an equality test. No division into seconds/bars. */
    static long matchedBarCount(Candidate outgoing, Candidate incoming, int relationship,
                                 List<TahoeFlexEvent> leadEvents, List<TahoeFlexEvent> followEvents) {
        if (outgoing == null || incoming == null || relationship < 0 || relationship > 2
                || !outgoing.hasBarRange(leadEvents) || !incoming.hasBarRange(followEvents)) return -1;
        long lead = Math.subtractExact(outgoing.lastIndex(), outgoing.firstIndex());
        long follow = Math.subtractExact(incoming.lastIndex(), incoming.firstIndex());
        if (lead < 0 || follow < 0) return -1;
        follow = relationship == 0 ? follow / 2 : relationship == 2 ? Math.multiplyExact(follow,2) : follow;
        return Math.min(lead, follow);
    }

    record CandidateTempos(ByteBuffer input, int count) {
        double at(Candidate candidate) {
            return candidateBpm(input, count, candidate.firstIndex());
        }
    }

    static CandidateTempos candidateTempos(List<TahoeFlexEvent.StableRange> ranges,
                                           List<TempoSegment> segments) {
        if (ranges.size() != segments.size()) throw new IllegalArgumentException("Mismatched tempo ranges");
        var input = candidateBuffer(ranges.size(), 32);
        for (int index = 0; index < ranges.size(); index++) {
            var range = ranges.get(index);
            input.putLong(range.firstNonShortOrdinal()).putLong(range.lastNonShortOrdinal())
                    .putDouble(segments.get(index).bpm()).putInt(0).putInt(0);
        }
        // Candidate starts and scaled boundaries both refer to non-short Flex events.
        return new CandidateTempos(input, ranges.size());
    }

    private static native double candidateBpm(ByteBuffer input, int count, long anchor);
    static native int pairTempoRelationship(double outgoing, double incoming);
    static native int tempoCompatibilityRelationship(double outgoing, double incoming, int expanded);

    static double[] candidateMeanBpms(List<Candidate> candidates, List<TahoeFlexEvent> events) {
        var spans = TahoeFlexEvent.tempoSpans(events);
        var input = candidateBuffer(spans.size(), 24);
        var result = new double[candidates.size()];
        for (int index = 0; index < candidates.size(); index++) {
            var candidate = candidates.get(index);
            input.clear();
            for (var span : spans) {
                // 0x2721b7d0c includes only spans with both endpoints in the candidate.
                if (span.firstBeat() < candidate.firstBeat()) continue;
                if (span.endBeat() > candidate.lastBeat()) break;
                input.putDouble(span.start()).putDouble(span.end())
                        .putLong(span.endBeat() - span.firstBeat());
            }
            result[index] = candidateMeanBpm(input, input.position() / 24);
        }
        return result;
    }

    private static native double candidateMeanBpm(ByteBuffer input, int count);
    static native int meanTempoMultiplier(double outgoing, double incoming);
    static native double scaledBarRatio(long outgoing, long incoming, int multiplier);

    /** One source of truth for the Style 8 bar-compatibility factor. The
     *  candidate pair must be scored on the scaled incoming boundary selected
     *  by {@link BoundaryTable#scaledCandidate}; computing it on the already
     *  prepared pair silently turns the ratio into 1.0. */
    static double style8BarRatio(Candidate outgoing, Candidate scaledIncoming, int multiplier,
                                 List<TahoeFlexEvent> events) {
        if (outgoing == null || scaledIncoming == null || events == null
                || !scaledIncoming.hasBarRange(events)) return 0.0;
        return scaledBarRatio(outgoing.lastIndex() - outgoing.firstIndex(),
                scaledIncoming.lastIndex() - scaledIncoming.firstIndex(), multiplier);
    }

    /** 25G83 0x27ecd0b6c: the Style 8 third factor is the scaled incoming
     *  bar count divided by 8.0. Keep the half/normal/double adjustment in
     *  integer bars before the normalization. */
    static double style8BarCount(Candidate scaledIncoming, int multiplier,
                                 List<TahoeFlexEvent> events) {
        if (scaledIncoming == null || events == null
                || !scaledIncoming.hasBarRange(events)) return 0.0;
        long count = Math.subtractExact(scaledIncoming.lastIndex(), scaledIncoming.firstIndex());
        if (count < 0) return 0.0;
        if (multiplier == 0) count /= 2;
        else if (multiplier == 2) count = Math.multiplyExact(count, 2);
        return count / 8.0;
    }
    static native boolean leadingVocals(ByteBuffer input, int count, double end);
    private static native boolean buildLoudnessMap(ByteBuffer input, int count,
                                                   long durationMs, ByteBuffer output);
    static native double trailingLoudnessRatio(ByteBuffer input, int count, boolean hasVocals,
                                               double start, double end);
    static native double styleEightScore(double endpointDifference, int tag, boolean vocals,
                                         double barScore, double loudnessRatio);

    record RateRamp(double start, double end, double startRate, double endRate) {}

    // Resolved helper inputs only; unknown eligibility/crossing must defer upstream.
    static native double styleNineScore(double endpointDifference, int speedTag, boolean eligibility,
                                        long matchedBars, boolean crossing, boolean vocals, double loudness);
    static native double styleTwelveScore(double endpointDifference, int beforeTag, int afterTag,
                                          long matchedBars, boolean vocals, double loudness);

    static List<RateRamp> styleEightRamps(Candidate lead, Candidate follow, int multiplier) {
        var output = candidateBuffer(8, Double.BYTES);
        if (!resolveStyleEightRamps(lead.start(), lead.end(), lead.lastBeat() - lead.firstBeat(),
                follow.start(), follow.end(), follow.lastBeat() - follow.firstBeat(), multiplier, output)) {
            return List.of();
        }
        return List.of(new RateRamp(output.getDouble(), output.getDouble(), output.getDouble(), output.getDouble()),
                new RateRamp(output.getDouble(), output.getDouble(), output.getDouble(), output.getDouble()));
    }

    private static native boolean resolveStyleEightRamps(double leadStart, double leadEnd, long leadIntervals,
                                                        double followStart, double followEnd, long followIntervals,
                                                        int multiplier, ByteBuffer output);

    private static final int SCHEDULE_CAPACITY = 1024;
    private static final int SCHEDULE_STEP_BYTES = 6 * Double.BYTES;
    record ScheduleStep(double songStart, double songEnd, double stretchedStart, double stretchedEnd,
                        double transitionStart, double transitionEnd) {
        double rate() {
            double stretched = stretchedEnd - stretchedStart;
            return stretched > 0 ? (songEnd - songStart) / stretched : 0.0;
        }
    }

    static final class ScheduleLane {
        private final List<ScheduleStep> schedule;

        ScheduleLane(List<ScheduleStep> schedule) {
            this.schedule = List.copyOf(schedule);
        }

        int steps() { return schedule.size(); }
        List<ScheduleStep> stepValues() { return schedule; }
        double songStart() { return schedule.get(0).songStart(); }
        double songEnd() { return schedule.get(steps() - 1).songEnd(); }
        double transitionStart() { return schedule.get(0).transitionStart(); }
        double firstRate() { return schedule.get(0).rate(); }
        double lastRate() { return schedule.get(steps() - 1).rate(); }

        double transitionTimeAtSongTime(double seconds) {
            var last = schedule.get(steps() - 1);
            if (seconds <= songStart()) return transitionStart();
            if (seconds >= last.songEnd()) return last.transitionEnd();
            var step = atSongTime(seconds);
            if (step == null) return Double.NaN;
            double fraction = (seconds - step.songStart()) / (step.songEnd() - step.songStart());
            return step.transitionStart() + fraction * (step.transitionEnd() - step.transitionStart());
        }

        double songTimeAtTransitionTime(double transitionSeconds) {
            var end = schedule.get(steps() - 1);
            if (transitionSeconds <= transitionStart()) return songStart();
            if (transitionSeconds >= end.transitionEnd()) return songEnd();
            if (Double.isNaN(transitionSeconds)) return Double.NaN;
            int first = 0;
            int last = steps() - 1;
            while (first < last) {
                int mid = (first + last) >>> 1;
                if (schedule.get(mid).transitionEnd() <= transitionSeconds) first = mid + 1;
                else last = mid;
            }
            var step = schedule.get(first);
            if (transitionSeconds <= step.transitionStart()) return step.songStart();
            double fraction = (transitionSeconds - step.transitionStart())
                    / (step.transitionEnd() - step.transitionStart());
            return step.songStart() + fraction * (step.songEnd() - step.songStart());
        }

        ScheduleStep atOutputFrame(int frame, double firstTransition, int sampleRate) {
            int first = 0;
            int last = steps();
            while (first < last) {
                int mid = (first + last) >>> 1;
                double endFrame = Math.ceil((schedule.get(mid).transitionEnd() - firstTransition) * sampleRate);
                if (endFrame <= frame) first = mid + 1;
                else last = mid;
            }
            return first == steps() ? null : schedule.get(first);
        }

        ScheduleStep atSongTime(double seconds) {
            int first = 0;
            int last = steps();
            while (first < last) {
                int mid = (first + last) >>> 1;
                if (schedule.get(mid).songEnd() <= seconds) first = mid + 1;
                else last = mid;
            }
            if (first == steps()) return null;
            ScheduleStep step = schedule.get(first);
            return seconds >= step.songStart() ? step : null;
        }

        @Override
        public String toString() {
            if (steps() == 0) return "ScheduleLane[steps=0]";
            var first = schedule.get(0);
            var last = schedule.get(steps() - 1);
            return "ScheduleLane[steps=" + steps() + ", transitionStart=" + first.transitionStart()
                    + ", transitionEnd=" + last.transitionEnd() + ", songStart=" + first.songStart()
                    + ", songEnd=" + last.songEnd() + ", firstRate=" + first.rate()
                    + ", lastRate=" + last.rate() + "]";
        }
    }
    record ScheduleProbe(int status, ScheduleLane outgoing, ScheduleLane incoming) {}

    record StyleEightEffect(int lane, int kind, int curve, double start, double end,
                            double first, double last) {
        double valueAtSongTime(double time) {
            return sampleStyleEightEffect(curve, first, last, start, end, time);
        }
    }

    private static native double sampleStyleEightEffect(int curve, double first, double last, double start,
                                                        double end, double songTime);

    static native boolean filterStyleEightPcm(ByteBuffer pcm, int offset, int frames, int channels,
                                              int sampleBytes, int sampleRate, float highCutoff,
                                              float lowCutoff, ByteBuffer history);

    record GainRamp(double start, double end, float first, float last) {
        double atTransitionTime(double time) {
            if (time <= start) return first;
            if (time >= end) return last;
            return first + (time - start) / (end - start) * (last - first);
        }
    }

    record StyleEightGain(int lane, List<GainRamp> ramps) {
        double start() { return ramps.get(0).start(); }
        double end() { return ramps.get(ramps.size() - 1).end(); }

        double atTransitionTime(double time) {
            for (var ramp : ramps) {
                if (time <= ramp.end()) return ramp.atTransitionTime(time);
            }
            return ramps.get(ramps.size() - 1).last();
        }

        int applyOutgoingPcm(ByteBuffer pcm, double firstTransition, int rate, int channels, int sampleBytes) {
            int frameBytes = channels * sampleBytes;
            int frames = pcm.remaining() / frameBytes;
            int startFrame = (int) Math.max(0, Math.ceil((start() - firstTransition) * rate));
            if (startFrame >= frames) return 0;
            int endFrame = (int) Math.min(frames, Math.max(startFrame, Math.ceil((end() - firstTransition) * rate)));
            var view = pcm.duplicate().order(ByteOrder.nativeOrder());
            for (int frame = startFrame; frame < endFrame; frame++) {
                double gain = atTransitionTime(firstTransition + (double) frame / rate);
                int offset = pcm.position() + frame * frameBytes;
                for (int channel = 0; channel < channels; channel++, offset += sampleBytes) {
                    if (sampleBytes == Short.BYTES) {
                        view.putShort(offset, (short) Math.round(view.getShort(offset) * gain));
                    } else {
                        view.putFloat(offset, (float) (view.getFloat(offset) * gain));
                    }
                }
            }
            // PCM zero is all zero bits in both supported output encodings.
            for (int offset = pcm.position() + endFrame * frameBytes; offset < pcm.limit(); offset += sampleBytes) {
                if (sampleBytes == Short.BYTES) view.putShort(offset, (short) 0);
                else view.putInt(offset, 0);
            }
            return frames - endFrame;
        }
    }

    static List<StyleEightGain> projectStyleEightGain(List<StyleEightEffect> effects, ScheduleProbe schedule) {
        var gains = new ArrayList<StyleEightGain>(2);
        for (var effect : effects) {
            if (effect.kind() != 0 || effect.curve() != 0) continue;
            var lane = effect.lane() == 0 ? schedule.outgoing() : schedule.incoming();
            if (lane.steps() == 0) continue;
            // PlayerAudioFadeControl.doFadeOut/doFadeIn compare the host's
            // period (song) clock to AudioFadeTransition.startUs/durationUs,
            // and 25G83 stores the GAIN window in song seconds. Keep this ramp
            // in the same song-time base: windowFor adds it to the outgoing
            // song start. Mapping through transitionTimeAtSongTime would
            // compress it by the beat rate and land the fade early/late.
            double laneOffset = lane.transitionStart();
            double start = laneOffset + (effect.start() - lane.songStart());
            double end = laneOffset + (effect.end() - lane.songStart());
            if (!Double.isFinite(start) || !Double.isFinite(end) || end <= start) continue;
            float first = (float) effect.first();
            float last = (float) effect.last();
            if (first == last) continue;
            gains.add(new StyleEightGain(effect.lane(),
                    List.of(new GainRamp(start, end, first, last))));
        }
        return List.copyOf(gains);
    }

    static List<StyleEightEffect> styleEightEffects(Candidate lead, Candidate follow) {
        int rowBytes = 7 * Double.BYTES;
        var output = candidateBuffer(5, rowBytes);
        int count = probeStyleEightEffects(lead.start(), lead.end(), follow.start(), follow.end(), output);
        var effects = new ArrayList<StyleEightEffect>(count);
        for (int row = 0; row < count; row++) {
            int at = row * rowBytes;
            effects.add(new StyleEightEffect((int) output.getDouble(at), (int) output.getDouble(at + 8),
                    (int) output.getDouble(at + 16), output.getDouble(at + 24), output.getDouble(at + 32),
                    output.getDouble(at + 40), output.getDouble(at + 48)));
        }
        return List.copyOf(effects);
    }

    static List<StyleEightEffect> beatMatchedEffects(int style, Candidate lead, Candidate follow) {
        int rowBytes = 7 * Double.BYTES;
        var output = candidateBuffer(8, rowBytes);
        int count = probeBeatMatchedEffects(style, lead.start(), lead.end(), follow.start(), follow.end(), output);
        if (count < 0) throw new IllegalArgumentException("Unsupported beat style " + style);
        var effects = new ArrayList<StyleEightEffect>(count);
        for (int row = 0; row < count; row++) {
            int at = row * rowBytes;
            effects.add(new StyleEightEffect((int) output.getDouble(at), (int) output.getDouble(at + 8),
                    (int) output.getDouble(at + 16), output.getDouble(at + 24), output.getDouble(at + 32),
                    output.getDouble(at + 40), output.getDouble(at + 48)));
        }
        return List.copyOf(effects);
    }

    private static native int probeBeatMatchedEffects(int style, double leadStart, double leadEnd, double followStart,
                                                      double followEnd, ByteBuffer output);

    private static native int probeStyleEightEffects(double leadStart, double leadEnd, double followStart,
                                                      double followEnd, ByteBuffer output);

    record SmartAutomation(int lane, int parameter, int curveTag, double start, double end,
                           double first, double last) {}

    static List<SmartAutomation> smartAutomations(int style, TahoeSmartCrossFade.StylingRegions regions) {
        int rowBytes = 7 * Double.BYTES;
        var output = candidateBuffer(7, rowBytes);
        int count = probeSmartAutomations(style, regions.outgoingStart(), regions.outgoingEnd(),
                regions.incomingStart(), regions.incomingEnd(), output);
        if (count < 0) return null;
        var automations = new ArrayList<SmartAutomation>(count);
        for (int row = 0; row < count; row++) {
            int at = row * rowBytes;
            automations.add(new SmartAutomation((int) output.getDouble(at), (int) output.getDouble(at + 8),
                    (int) output.getDouble(at + 16), output.getDouble(at + 24), output.getDouble(at + 32),
                    output.getDouble(at + 40), output.getDouble(at + 48)));
        }
        return List.copyOf(automations);
    }

    private static native int probeSmartAutomations(int style, double leadStart, double leadEnd,
                                                    double followStart, double followEnd, ByteBuffer output);

    /** Resolve one recipe winner without replacing its prepared/shifted intervals.
     * This constructs a known-no-previous-state proposal; policy admission and
     * continuous previous-state ownership must precede live publication. */
    static TahoeBeatMatchedPlan preparedBeatPlan(TahoeBeatRanking.Winner<TahoeBeatCandidate> winner,
                                                 int leadId, int followId) {
        return preparedBeatPlan(winner, leadId, followId, null, null, null, null);
    }

    /** Previous lane end states come from the Song.Context snapshot; null is a
     *  known absence, callers must defer instead of passing null when unknown. */
    static TahoeBeatMatchedPlan preparedBeatPlan(TahoeBeatRanking.Winner<TahoeBeatCandidate> winner,
                                                 int leadId, int followId,
                                                 TahoeSmartClockPlan.PlaybackEndState outgoingPrevious,
                                                 TahoeSmartClockPlan.PlaybackEndState incomingPrevious) {
        return preparedBeatPlan(winner, leadId, followId, null, null,
                outgoingPrevious, incomingPrevious);
    }

    /** Full 25G83 schedule: per-side downbeat/bar anchors plus 0.2 s subdivision.
     *  Flex events are optional; when absent the pinned endpoint schedule is the
     *  fallback, never a silently guessed bar grid. */
    static TahoeBeatMatchedPlan preparedBeatPlan(TahoeBeatRanking.Winner<TahoeBeatCandidate> winner,
                                                 int leadId, int followId,
                                                 List<TahoeFlexEvent> leadEvents,
                                                 List<TahoeFlexEvent> followEvents,
                                                 TahoeSmartClockPlan.PlaybackEndState outgoingPrevious,
                                                 TahoeSmartClockPlan.PlaybackEndState incomingPrevious) {
        if (winner == null) return null;
        var candidate = winner.value();
        var schedule = preparedBeatSchedule(winner.style(), candidate.outgoing(), candidate.incoming(),
                candidate.relationship(), outgoingPrevious, incomingPrevious);
        var continuous = styleEightRamps(candidate.outgoing(), candidate.incoming(),
                candidate.relationship());
        if (continuous.size() == 2 && leadEvents != null && followEvents != null) {
            // PlaybackAlignment: both lanes share one transition-time grid built
            // from paired bar downbeats. Only build when outgoing and incoming bar
            // counts match under candidate.relationship() (never cram e.g. 16 bars
            // into 5 bars).
            var outgoingDownbeats = TahoeStepSchedule.downbeatSongTimes(candidate.outgoing(),
                    leadEvents);
            var incomingDownbeats = TahoeStepSchedule.downbeatSongTimes(candidate.incoming(),
                    followEvents);
            int outBars = outgoingDownbeats.size() - 1;
            int inBars = incomingDownbeats.size() - 1;
            int rel = candidate.relationship() & 0x7F;
            int scaledInBars = rel == 0 ? (inBars / 2) : (rel == 2 ? (inBars * 2) : inBars);
            if (outBars > 0 && inBars > 0 && outBars == scaledInBars) {
                var aligned = TahoeStepSchedule.alignedBeatSchedule(candidate.outgoing(),
                        outgoingDownbeats, candidate.incoming(), incomingDownbeats,
                        TahoeStepSchedule.DEFAULT_STEP_SECONDS);
                if (aligned != null) {
                    schedule = new ScheduleProbe(0, aligned.outgoing(), aligned.incoming());
                }
            }
        }
        if (schedule.status() != 0 || schedule.outgoing().steps() == 0 || schedule.incoming().steps() == 0)
            return null;
        var effects = beatMatchedEffects(winner.style(), candidate.outgoing(), candidate.incoming());
        if (effects == null) return null;
        var gains = projectStyleEightGain(effects, schedule);
        var outgoingRates = TahoeStepSchedule.steppedRamps(schedule.outgoing());
        var incomingRates = TahoeStepSchedule.steppedRamps(schedule.incoming());
        if (outgoingRates.isEmpty()) outgoingRates = continuous.size() > 0 ? List.of(continuous.get(0)) : List.of();
        if (incomingRates.isEmpty()) incomingRates = continuous.size() > 1 ? List.of(continuous.get(1)) : List.of();
        return new TahoeBeatMatchedPlan(winner.style(), leadId, followId,
                Math.round(schedule.outgoing().songStart() * 1_000_000),
                Math.round(schedule.incoming().songStart() * 1_000_000),
                Math.round(schedule.incoming().songEnd() * 1_000_000),
                schedule.outgoing(), schedule.incoming(), gains, effects,
                outgoingRates, incomingRates);
    }

    /** Builds a {@link TahoeBeatMatchedPlan} for a macOS 27.2.1 (26B131) winning
     *  strategy (Styles 8, 9, 12, 15, 16, 17, 18, 19, 20). Uses the shared
     *  StructuredScheduleCalculator beat grid while delegating all DSP effects
     *  to {@link TahoeDsp27}. */
    static TahoeBeatMatchedPlan preparedBeatPlan27(TahoePlanner27.Result res27,
                                                   int leadId, int followId,
                                                   List<TahoeFlexEvent> leadEvents,
                                                   List<TahoeFlexEvent> followEvents,
                                                   TahoeSmartClockPlan.PlaybackEndState outgoingPrevious,
                                                   TahoeSmartClockPlan.PlaybackEndState incomingPrevious) {
        if (res27 == null || res27.candidate() == null) return null;
        var candidate = res27.candidate();
        // All 27.2.1 beat-matched styles use the same StructuredScheduleCalculator
        // beat-rate curve; pass 8 as the schedule template ID.
        var schedule = preparedBeatSchedule(8, candidate.outgoing(), candidate.incoming(),
                candidate.relationship(), outgoingPrevious, incomingPrevious);
        var continuous = styleEightRamps(candidate.outgoing(), candidate.incoming(),
                candidate.relationship());
        if (continuous.size() == 2 && leadEvents != null && followEvents != null) {
            var outgoingDownbeats = TahoeStepSchedule.downbeatSongTimes(candidate.outgoing(), leadEvents);
            var incomingDownbeats = TahoeStepSchedule.downbeatSongTimes(candidate.incoming(), followEvents);
            int outBars = outgoingDownbeats.size() - 1;
            int inBars = incomingDownbeats.size() - 1;
            int rel = candidate.relationship() & 0x7F;
            int scaledInBars = rel == 0 ? (inBars / 2) : (rel == 2 ? (inBars * 2) : inBars);
            if (outBars > 0 && inBars > 0 && outBars == scaledInBars) {
                var aligned = TahoeStepSchedule.alignedBeatSchedule(candidate.outgoing(),
                        outgoingDownbeats, candidate.incoming(), incomingDownbeats,
                        TahoeStepSchedule.DEFAULT_STEP_SECONDS);
                if (aligned != null) {
                    schedule = new ScheduleProbe(0, aligned.outgoing(), aligned.incoming());
                }
            }
        }
        if (schedule.status() != 0 || schedule.outgoing().steps() == 0 || schedule.incoming().steps() == 0)
            return null;
        int effectTemplate = res27.styleId() == 12 ? 12 : (res27.styleId() == 9 ? 9 : 8);
        var effects = beatMatchedEffects(effectTemplate, candidate.outgoing(), candidate.incoming());
        var gains = effects != null ? projectStyleEightGain(effects, schedule) : List.<StyleEightGain>of();
        var outgoingRates = TahoeStepSchedule.steppedRamps(schedule.outgoing());
        var incomingRates = TahoeStepSchedule.steppedRamps(schedule.incoming());
        if (outgoingRates.isEmpty()) outgoingRates = continuous.size() > 0 ? List.of(continuous.get(0)) : List.of();
        if (incomingRates.isEmpty()) incomingRates = continuous.size() > 1 ? List.of(continuous.get(1)) : List.of();
        return new TahoeBeatMatchedPlan(res27.styleId(), leadId, followId,
                Math.round(schedule.outgoing().songStart() * 1_000_000),
                Math.round(schedule.incoming().songStart() * 1_000_000),
                Math.round(schedule.incoming().songEnd() * 1_000_000),
                schedule.outgoing(), schedule.incoming(), gains,
                effects != null ? effects : List.of(),
                outgoingRates, incomingRates);
    }

    /** Pinned8/9/12 use the same StructuredScheduleCalculator and identical
     * rate/offset declarations. Only their prepared regions/effects differ.
     * Proven by verify_original_beat_timing_family.py; preserve actual pair bounds. */
    static ScheduleProbe preparedBeatSchedule(int style, Candidate lead, Candidate follow, int relationship) {
        return preparedBeatSchedule(style, lead, follow, relationship, null, null);
    }

    /** Previous lane end states are optional; null means a lane without a
     *  preceding transition, never an unknown provenance. */
    static ScheduleProbe preparedBeatSchedule(int style, Candidate lead, Candidate follow, int relationship,
                                              TahoeSmartClockPlan.PlaybackEndState outgoingPrevious,
                                              TahoeSmartClockPlan.PlaybackEndState incomingPrevious) {
        if (style != 8 && style != 9 && style != 12)
            throw new IllegalArgumentException("No original candidate timing family for style " + style);
        return styleEightSchedule(lead, follow, relationship,
                outgoingPrevious == null ? null : outgoingPrevious.nativeValues(),
                incomingPrevious == null ? null : incomingPrevious.nativeValues());
    }

    static ScheduleProbe styleEightSchedule(Candidate lead, Candidate follow, int multiplier) {
        return styleEightSchedule(lead, follow, multiplier, null, null);
    }

    static ScheduleProbe styleEightSchedule(Candidate lead, Candidate follow, int multiplier,
                                            double[] outgoingPrevious, double[] incomingPrevious) {
        var output = candidateBuffer(2, Integer.BYTES);
        var workspace = candidateBuffer(SCHEDULE_CAPACITY, 128);
        int status = probeStyleEightSchedule(lead.start(), lead.end(), lead.lastBeat() - lead.firstBeat(),
                follow.start(), follow.end(), follow.lastBeat() - follow.firstBeat(), multiplier,
                outgoingPrevious, incomingPrevious, output, workspace);
        if (status != 0) return new ScheduleProbe(status, null, null);
        return new ScheduleProbe(status, readScheduleLane(output.getInt(0), workspace, 0),
                readScheduleLane(output.getInt(Integer.BYTES), workspace, 1));
    }

    private static ScheduleLane readScheduleLane(int count, ByteBuffer workspace, int lane) {
        var steps = new ArrayList<ScheduleStep>(count);
        int base = SCHEDULE_CAPACITY * (32 + lane * SCHEDULE_STEP_BYTES);
        for (int i = 0; i < count; i++) {
            int offset = base + i * SCHEDULE_STEP_BYTES;
            steps.add(new ScheduleStep(workspace.getDouble(offset), workspace.getDouble(offset + 8),
                    workspace.getDouble(offset + 16), workspace.getDouble(offset + 24),
                    workspace.getDouble(offset + 32), workspace.getDouble(offset + 40)));
        }
        return new ScheduleLane(steps);
    }

    private static native int probeStyleEightSchedule(double leadStart, double leadEnd, long leadIntervals,
                                                       double followStart, double followEnd, long followIntervals,
                                                       int multiplier, double[] outgoingPrevious,
                                                       double[] incomingPrevious,
                                                       ByteBuffer output, ByteBuffer workspace);

    /** Fully resolved lane, not a style-8 candidate approximation. Anchors are
     * transition seconds supplied by the selected recipe; previous null means known none. */
    record BeatMatchedLane(double start, double end, long intervals, double songOrigin,
                           double transitionOrigin, TahoeSmartClockPlan.PlaybackEndState previous,
                           List<Double> anchors) {
        BeatMatchedLane { anchors = List.copyOf(anchors); }
        double[] values() {
            return new double[]{start, end, songOrigin, transitionOrigin,
                    previous == null ? 0 : previous.song(),
                    previous == null ? 0 : previous.stretchedSong(), previous == null ? 0 : 1};
        }
        double[] anchorValues() { return anchors.stream().mapToDouble(Double::doubleValue).toArray(); }
    }

    static ScheduleProbe beatMatchedSchedule(int style, int relationship,
                                             BeatMatchedLane outgoing, BeatMatchedLane incoming) {
        var counts = candidateBuffer(2, Integer.BYTES);
        var workspace = candidateBuffer(SCHEDULE_CAPACITY, 128);
        int status = probeBeatMatchedSchedule(style, relationship, outgoing.values(), outgoing.intervals(),
                outgoing.anchorValues(), incoming.values(), incoming.intervals(), incoming.anchorValues(),
                counts, workspace);
        return status == 0 ? new ScheduleProbe(status, readScheduleLane(counts.getInt(0), workspace, 0),
                readScheduleLane(counts.getInt(Integer.BYTES), workspace, 1))
                : new ScheduleProbe(status, null, null);
    }

    private static native int probeBeatMatchedSchedule(int style, int relationship,
            double[] outgoing, long outgoingIntervals, double[] outgoingAnchors,
            double[] incoming, long incomingIntervals, double[] incomingAnchors,
            ByteBuffer counts, ByteBuffer workspace);

    static ByteBuffer loudnessMap(Float[] values, long durationMs) {
        if (values == null || values.length == 0) return null;
        var input = candidateBuffer(values.length, Float.BYTES);
        for (Float value : values) {
            if (value == null || !Float.isFinite(value)) return null;
            input.putFloat(value);
        }
        var output = candidateBuffer(values.length, 16);
        return buildLoudnessMap(input, values.length, durationMs, output) ? output : null;
    }

    record GaplessGain(double start, double end, double from, double to, int curveTag) {
        static GaplessGain read(ByteBuffer buffer) {
            return new GaplessGain(buffer.getDouble(), buffer.getDouble(),
                    buffer.getDouble(), buffer.getDouble(), (int) buffer.getDouble());
        }
    }

    record DeadAirRegions(double leadStart, double leadEnd, double followStart, double followEnd,
                          GaplessGain leadGain, GaplessGain followGain) {}

    static DeadAirRegions deadAirRegions(ByteBuffer lead, long leadMs, ByteBuffer follow, long followMs) {
        if (lead == null) return null;
        var output = candidateBuffer(14, Double.BYTES);
        int followCount = follow == null ? 0 : follow.capacity() / 16;
        if (!resolveDeadAirRegions(lead, lead.capacity() / 16, leadMs,
                follow, followCount, followMs, output)) return null;
        return new DeadAirRegions(output.getDouble(), output.getDouble(), output.getDouble(), output.getDouble(),
                GaplessGain.read(output), GaplessGain.read(output));
    }

    private static native boolean resolveDeadAirRegions(ByteBuffer lead, int leadCount, long leadMs,
                                                          ByteBuffer follow, int followCount, long followMs,
                                                          ByteBuffer output);

    record BoundaryTable(ByteBuffer downbeats, int[] downbeatEvents,
                         ByteBuffer beats, int[] beatEvents) {
        static BoundaryTable from(List<TahoeFlexEvent> events) {
            var downbeats = TahoeFlexEvent.downbeats(events);
            var downbeatOrdinals = candidateBuffer(downbeats.size(), Long.BYTES);
            var downbeatEvents = new int[downbeats.size()];
            for (int index = 0; index < downbeats.size(); index++) {
                var downbeat = downbeats.get(index);
                downbeatOrdinals.putLong(downbeat.nonShortOrdinal());
                downbeatEvents[index] = downbeat.eventOrdinal();
            }
            var beatOrdinals = candidateBuffer(events.size(), Long.BYTES);
            var beatEvents = java.util.stream.IntStream.range(0, events.size())
                    .filter(index -> events.get(index).scale() != 0).toArray();
            for (int event : beatEvents) beatOrdinals.putLong(event);
            return new BoundaryTable(downbeatOrdinals, downbeatEvents, beatOrdinals, beatEvents);
        }

        long scaledStart(int tag, Candidate candidate) {
            if (tag == 1) return candidate.firstBeat();
            if (tag == 0) {
                int index = scaledBoundary(tag, candidate.lastIndex(),
                        candidate.lastIndex() - candidate.firstIndex(), downbeats, downbeatEvents.length);
                return index < 0 ? -1 : downbeatEvents[index];
            }
            if (tag == 2) {
                int index = scaledBoundary(tag, candidate.lastBeat(),
                        candidate.lastBeat() - candidate.firstBeat(), beats, beatEvents.length);
                return index < 0 ? -1 : beatEvents[index];
            }
            return -1;
        }

        Candidate scaledCandidate(int tag, Candidate candidate, List<TahoeFlexEvent> events) {
            int event = (int) scaledStart(tag, candidate);
            if (event < 0) return null;
            int ordinal = java.util.Arrays.binarySearch(beatEvents, event);
            if (ordinal < 0) return null;
            return candidate.withStart(event, events.get(event).time(), ordinal);
        }
    }

    private static native int scaledBoundary(int tag, long end, long span, ByteBuffer input, int count);

    static double candidateTimeLimit(boolean outgoing, double planningSeconds) {
        var bounds = TahoeSongTimingBounds.fromPlanningDuration(planningSeconds);
        return outgoing ? bounds.minimumOutgoingStart() : bounds.maximumIncomingEnd();
    }

    /** Returns the 4-bar phrase phase anchor bar index matching 25G83
     *  0x27ecb53c0 (firstPhraseDownbeat, bar_index in 0..3) so native
     *  am_apple_outgoing_end_downbeats enumerates every 4-bar phrase boundary
     *  in the outgoing half of the track (0x27ecc98d0). */
    static int candidatePhraseBar(List<TahoeFlexEvent.Downbeat> downbeats,
                                  TahoeFlexEvent.Downbeat firstPhrase) {
        if (downbeats == null || downbeats.isEmpty()) return -1;
        int phraseBar = phraseBarIndex(downbeats, firstPhrase);
        return phraseBar >= 0 ? phraseBar : 0;
    }

    /** Bar ordinal of the phrase downbeat in the same domain the native grid
     *  expects. The phrase is a downbeat identity; the native selector compares
     *  it against AmAppleDownbeat.bar_index, so it must be the downbeat's bar
     *  position, never its non-short/beat ordinal. */
    static int phraseBarIndex(List<TahoeFlexEvent.Downbeat> downbeats,
                              TahoeFlexEvent.Downbeat phrase) {
        if (downbeats == null || phrase == null) return -1;
        for (int index = 0; index < downbeats.size(); index++) {
            if (downbeats.get(index).eventOrdinal() == phrase.eventOrdinal()) return index;
        }
        return -1;
    }

    static List<Candidate> candidates(List<TahoeFlexEvent> events, List<TahoeFlexEvent.StableRange> stableRanges,
                                      boolean outgoing, double planningSeconds, long lookback) {
        return candidates(events, stableRanges, outgoing, planningSeconds, lookback,
                TahoeFlexEvent.downbeats(events));
    }

    static List<Candidate> candidates(List<TahoeFlexEvent> events, List<TahoeFlexEvent.StableRange> stableRanges,
                                      boolean outgoing, double planningSeconds, long lookback,
                                      List<TahoeFlexEvent.Downbeat> downbeats) {
        if (!Double.isFinite(planningSeconds) || planningSeconds <= 0 || lookback < 0) return null;
        var phrase = outgoing ? TahoeFlexEvent.firstPhraseDownbeat(downbeats) : null;
        var grid = candidateBuffer(downbeats.size(), 24);
        var sections = candidateBuffer(downbeats.size(), 24);
        int sectionCount = 0;
        // AmAppleDownbeat.bar_index is a BAR ordinal, not the non-short/beat
        // ordinal. The native adapter uses it for the four-bar grid and for the
        // 16-bar lookback, so feeding beat ordinals rejects every end downbeat
        // once the song's beat-per-bar count shifts (missing beat, odd meter).
        int bar = 0;
        for (var beat : downbeats) {
            grid.putLong(beat.eventOrdinal()).putDouble(beat.time()).putLong(bar);
            if (beat.sectionBoundary()) {
                sections.putLong(beat.eventOrdinal()).putDouble(beat.time()).putLong(bar);
                sectionCount++;
            }
            bar++;
        }
        int capacity = outgoing ? downbeats.size() : sectionCount;
        // Phrase is a downbeat identity; convert it to the same bar ordinal the
        // grid now carries. -1 means "no phrase", which the native selector
        // rejects explicitly.
        int phraseBar = outgoing ? candidatePhraseBar(downbeats, phrase) : -1;
        if (capacity == 0 || stableRanges.isEmpty()) return List.of();
        var stable = candidateBuffer(stableRanges.size(), 32);
        for (var range : stableRanges) {
            stable.putLong(range.firstEventOrdinal()).putDouble(range.start())
                    .putLong(range.firstNonShortOrdinal()).putLong(range.lastNonShortOrdinal());
        }
        var beats = candidateBuffer(events.size(), 16);
        for (int ordinal = 0; ordinal < events.size(); ordinal++) {
            beats.putLong(ordinal).putDouble(events.get(ordinal).time());
        }
        var scratch = candidateBuffer(capacity, 24);
        var output = candidateBuffer(capacity, 48);
        double timeLimit = candidateTimeLimit(outgoing, planningSeconds);
        int count = buildCandidates(outgoing ? 1 : 0, phraseBar,
                timeLimit, lookback, grid, downbeats.size(), sections, sectionCount, stable,
                stableRanges.size(), beats, events.size(), scratch, output);
        if (count < 0) return null;
        var candidates = new java.util.ArrayList<Candidate>(count);
        for (int index = 0; index < count; index++) {
            candidates.add(new Candidate(output.getLong(), output.getDouble(), output.getLong(),
                    output.getLong(), output.getDouble(), output.getLong()));
        }
        return candidates;
    }

    static ByteBuffer candidateBuffer(int count, int size) {
        return ByteBuffer.allocateDirect(Math.multiplyExact(Math.max(1, count), size)).order(ByteOrder.nativeOrder());
    }

    private static native int buildCandidates(int outgoing, long firstPhrase, double timeLimit, long lookback,
                                              ByteBuffer downbeats, int downbeatCount, ByteBuffer sections,
                                              int sectionCount, ByteBuffer stable, int stableCount,
                                              ByteBuffer beats, int beatCount, ByteBuffer scratch, ByteBuffer output);

    private static native int complexities(long metadataMs, long upstreamUs);
    native double loudnessFrequency(int sampleCount, long durationMs);
    private static native double fallbackSeconds(long metadataMs, long upstreamUs);
    private static native float fallbackGain(double outgoing, double incoming, int track, double time);
}
