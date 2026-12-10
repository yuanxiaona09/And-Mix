package dev.amautomix.diagnostics;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;

record TahoeFlexEvent(double time, int scale, double amplitude) {
    private static final int EXTRA_LONG = 3;

    record TempoSpan(int firstBeat, int endBeat, double start, double end) {}
    record Downbeat(int eventOrdinal, int nonShortOrdinal, double time, boolean sectionBoundary) {}
    record SongInterval(TahoeFlexEvent start, TahoeFlexEvent end) {}
    record SongStructure(List<SongInterval> bars, List<SongInterval> segments, List<SongInterval> sections) {}
    record StableRange(int firstEventOrdinal, int firstNonShortOrdinal, double start, int lastNonShortOrdinal) {}

    static List<StableRange> stableRanges(List<TahoeFlexEvent> events, List<TahoeDuration.TempoSegment> segments) {
        if (segments.isEmpty()) return List.of();
        int[] nonShortOrdinals = new int[events.size()];
        int nonShortOrdinal = -1;
        for (int ordinal = 0; ordinal < events.size(); ordinal++) {
            nonShortOrdinals[ordinal] = events.get(ordinal).scale() == 0 ? -1 : ++nonShortOrdinal;
        }
        var ranges = new ArrayList<StableRange>(segments.size());
        for (var segment : segments) {
            long first = segment.firstBeat();
            long last = segment.endBeatExclusive();
            if (first < 0 || last <= first || last >= events.size()) return null;
            int firstIndex = nonShortOrdinals[(int) first];
            int lastIndex = nonShortOrdinals[(int) last];
            if (firstIndex < 0 || lastIndex < 0) return null;
            // Stability includes the original terminal event. Tempo lookup uses a half-open range.
            ranges.add(new StableRange((int) first, firstIndex, events.get((int) first).time(), lastIndex));
        }
        return ranges;
    }

    private static final double SNAP_TIE_EPSILON = 1e-9; // 26B131 0x2b5f304d0 = -1e-9

    /** Bar-level downbeats with Apple's phrase-grid section snapping
     *  (25G83 0x27ecb56d0 -> 0x27ecb57b8, 26B131 0x2b5e8bae8 -> 0x2b5e8bba0).
     *  Flex scale 0 is a beat/short event, scale 1 is a bar (downbeat), scale 2
     *  a segment boundary and scale 3 a raw section marker. Raw section markers
     *  are snapped in song-time to the nearest 4-bar phrase-grid downbeat and
     *  strictly deduplicated. */
    static List<Downbeat> downbeats(List<TahoeFlexEvent> events) {
        var raw = new ArrayList<Downbeat>();
        int nonShortOrdinal = -1;
        for (int ordinal = 0; ordinal < events.size(); ordinal++) {
            var event = events.get(ordinal);
            if (event.scale() == 0) continue;
            nonShortOrdinal++;
            if (event.scale() >= 1) {
                raw.add(new Downbeat(ordinal, nonShortOrdinal, event.time(), event.scale() == EXTRA_LONG));
            }
        }
        return snapSectionsToPhraseGrid(raw);
    }

    /** Exact port of 25G83 0x27ecb56d0 / 26B131 0x2b5e8bae8:
     *  1) anchor = firstPhraseDownbeat (bar % 4 of first 4-bar-aligned section pair)
     *  2) phraseGrid = downbeats with bar >= anchor && (bar - anchor) % 4 == 0
     *  3) snap each raw section to nearest phraseGrid downbeat in songTime
     *     (choose prev if (t - prev.t) < (next.t - t) - 1e-9, else next)
     *  4) deduplicate strictly increasing downbeat indices. */
    static List<Downbeat> snapSectionsToPhraseGrid(List<Downbeat> downbeats) {
        if (downbeats == null || downbeats.isEmpty()) return downbeats;
        var anchor = firstPhraseDownbeat(downbeats);
        if (anchor == null) return downbeats;
        int anchorBar = anchor.nonShortOrdinal();
        var phraseGrid = new ArrayList<Downbeat>();
        for (var db : downbeats) {
            int diff = db.nonShortOrdinal() - anchorBar;
            if (diff >= 0 && (diff & 3) == 0) {
                phraseGrid.add(db);
            }
        }
        if (phraseGrid.isEmpty()) return downbeats;
        var snappedBars = new java.util.HashSet<Integer>();
        int lastSnappedBar = Integer.MIN_VALUE;
        for (var db : downbeats) {
            if (!db.sectionBoundary()) continue;
            double t = db.time();
            Downbeat prev = null;
            Downbeat next = null;
            for (var p : phraseGrid) {
                if (p.time() <= t) prev = p;
                if (next == null && p.time() >= t) next = p;
            }
            Downbeat chosen;
            if (prev != null && next != null) {
                double dPrev = t - prev.time();
                double dNext = next.time() - t;
                chosen = (dPrev < dNext - SNAP_TIE_EPSILON) ? prev : next;
            } else {
                chosen = prev != null ? prev : next;
            }
            if (chosen != null && chosen.nonShortOrdinal() > lastSnappedBar) {
                lastSnappedBar = chosen.nonShortOrdinal();
                snappedBars.add(lastSnappedBar);
            }
        }
        var out = new ArrayList<Downbeat>(downbeats.size());
        for (var db : downbeats) {
            out.add(new Downbeat(db.eventOrdinal(), db.nonShortOrdinal(), db.time(),
                    snappedBars.contains(db.nonShortOrdinal())));
        }
        return out;
    }

    static SongStructure songStructure(List<TahoeFlexEvent> events) {
        // Tahoe 0x2721a1828 dispatches non-short events to the bar boundary table.
        // The segment and section loops use long-or-higher and extra-long respectively.
        return new SongStructure(intervals(events, 1), intervals(events, 2), intervals(events, EXTRA_LONG));
    }

    private static List<SongInterval> intervals(List<TahoeFlexEvent> events, int minimumScale) {
        var intervals = new ArrayList<SongInterval>();
        TahoeFlexEvent previous = null;
        for (var event : events) {
            if (event.scale() < minimumScale) continue;
            if (previous != null) intervals.add(new SongInterval(previous, event));
            previous = event;
        }
        return intervals;
    }

    /** Approximation, not a bit-exact port. The original c87e4 reads an
     * optional track field (object+0x40) and compares the two values; the
     * Android 7.0.3 analysis model exposes no time-signature field, so this
     * derives the beat count between the first two bar downbeats. Keep the
     * derivation explicit and tested; do not claim it matches the original
     * storage. Scale 0 events are beats/sub-beats; scale 1 events are bars. */
    static Long firstTimeSignature(List<TahoeFlexEvent> events) {
        var downbeats = downbeats(events);
        if (downbeats.size() < 2) return null;
        int first = downbeats.get(0).eventOrdinal();
        int second = downbeats.get(1).eventOrdinal();
        if (first < 0 || second <= first || second > events.size()) return null;
        int beats = 0;
        for (int index = first + 1; index < second; index++) {
            if (events.get(index).scale() == 0) beats++;
        }
        return beats > 0 ? (long) beats : null;
    }

    static Downbeat firstPhraseDownbeat(List<Downbeat> downbeats) {
        Downbeat firstBoundary = null;
        Downbeat previousBoundary = null;
        for (var beat : downbeats) {
            if (!beat.sectionBoundary()) continue;
            if (firstBoundary == null) firstBoundary = beat;
            if (previousBoundary != null && (beat.nonShortOrdinal() - previousBoundary.nonShortOrdinal()) % 4 == 0) {
                firstBoundary = previousBoundary;
                break;
            }
            previousBoundary = beat;
        }
        if (firstBoundary == null) return null;
        int target = firstBoundary.nonShortOrdinal() % 4;
        for (var beat : downbeats) {
            if (beat.nonShortOrdinal() == target) return beat;
        }
        return null;
    }

    static List<TempoSpan> tempoSpans(List<TahoeFlexEvent> events) {
        var spans = new ArrayList<TempoSpan>();
        int previous = -1;
        for (int beat = 0; beat < events.size(); beat++) {
            if (events.get(beat).scale() == 0) continue;
            if (previous >= 0) {
                spans.add(new TempoSpan(previous, beat, events.get(previous).time(), events.get(beat).time()));
            }
            previous = beat;
        }
        return spans;
    }

    static List<TahoeFlexEvent> decode(JSONArray times, JSONArray scores) {
        if (times == null || scores == null || times.length() != scores.length()) return List.of();
        var events = new ArrayList<TahoeFlexEvent>(times.length());
        for (int index = 0; index < times.length(); index++) {
            Object rawTime = times.opt(index);
            Object rawScore = scores.opt(index);
            if (!(rawTime instanceof Number number)) continue;
            if (!(rawScore instanceof Integer) && !(rawScore instanceof Long)) continue;
            double time = number.doubleValue();
            long score = ((Number) rawScore).longValue();
            if (!Double.isFinite(time) || score < 200 || score >= 900 || score / 100 % 2 != 0) continue;
            int scale = (int) ((score / 100 - 2) / 2);
            events.add(new TahoeFlexEvent(time, scale, (score % 100) / 100.0));
        }
        return events;
    }
}
