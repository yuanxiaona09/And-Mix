package dev.amautomix.diagnostics;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * macOS 27.2.1 (26B131) AutoMix Beat-Matched planner covering all 4 beat-matched
 * strategy families extracted from {@code _SonicKit_MusicKit}:
 * <ul>
 *   <li>{@code BeatMatchedDanceStylingStrategy}: genre {@code ["17"]}, styles {@code [17, 19]},
 *       {@code firstPhraseStartDownbeat} grid</li>
 *   <li>{@code BeatMatchedFilteredCrossFadeStylingStrategy}: 52 allowed / 89 denied genres,
 *       styles {@code [8, 9, 12]}, {@code firstPhraseStartDownbeat} grid</li>
 *   <li>{@code BeatMatchedHipHopStylingStrategy}: genres {@code ["15", "18"]}, styles {@code [15, 18]},
 *       {@code lastSection} grid, incoming {@code minimum_bars=9}</li>
 *   <li>{@code BeatMatchedPopStylingStrategy}: genre {@code ["14"]}, styles {@code [16, 20]},
 *       {@code lastSection} grid, incoming {@code minimum_bars=9}</li>
 * </ul>
 * Multi-strategy selection uses Apple's 26B131 {@code DJB2HashCalculator}
 * ({@code 0x2b5efb8e0}: {@code DJB2(String(outExpectedMs) + String(inExpectedMs))})
 * and score-weighted deterministic {@code CandidateSelector}.
 * Completely isolated from the frozen macOS 26 (25G83) planner.
 */
final class TahoePlanner27 {
    static final Set<Integer> DANCE_ALLOWED = Set.of(17);
    static final Set<Integer> HIPHOP_ALLOWED = Set.of(15, 18);
    static final Set<Integer> POP_ALLOWED = Set.of(14);

    static final int TONALITY_NONE = 0;
    static final int TONALITY_STYLE9_COMPATIBLE = 1;
    static final int TONALITY_STYLE17_IDENTICAL = 2;

    private static final Set<String> DANCE_ALLOWED_IDS = Set.of("17");
    private static final Set<String> HIPHOP_ALLOWED_IDS = Set.of("15", "18");
    private static final Set<String> POP_ALLOWED_IDS = Set.of("14");

    static final Set<Integer> FILTERED_ALLOWED = Set.of(
            4, 6, 7, 100007, 8, 14, 15, 17, 18, 19, 24, 27, 29, 41, 42, 44, 45, 50, 52, 53,
            1032, 1054, 1096, 1097, 1100, 1116, 1117, 1119, 100000, 1174, 1176, 1177, 1178,
            1185, 1229, 1286, 100018, 100019, 100020, 100033, 100035, 100036, 100039, 100040,
            100041, 100042, 100049, 100050, 100051, 100053, 100054, 100055
    );

    static final Set<Integer> FILTERED_DENIED = Set.of(
            3, 5, 11, 1160, 1169, 22, 23, 28, 30, 1003, 1005, 1016, 1290, 1067, 1079, 1081,
            1082, 1083, 1084, 1088, 1090, 1092, 1106, 1107, 1108, 1109, 1110, 1112, 1113,
            1114, 1120, 1125, 1126, 1127, 1128, 1129, 1130, 1131, 1140, 1158, 1163, 1165,
            1166, 1168, 1172, 1180, 1181, 1189, 1191, 1192, 1196, 1197, 1198, 1199, 1200,
            1201, 1202, 1203, 1204, 1205, 1206, 1232, 1243, 1257, 1262, 1271, 1275, 1282,
            1283, 1288, 1291, 1293, 1295, 1296, 1297, 1298, 1299, 1300, 100021, 100022,
            100023, 100029, 100032, 100082, 100083, 100084, 100103, 50000061, 50000063
    );

    enum StrategyFamily {
        BEAT_MATCHED_DANCE("beatMatchedDance", new int[]{17, 19}, false, 16),
        BEAT_MATCHED_FILTERED("beatMatchedFilteredCrossFade", new int[]{8, 9, 12}, false, 16),
        BEAT_MATCHED_HIPHOP("beatMatchedHipHop", new int[]{15, 18}, true, 9),
        BEAT_MATCHED_POP("beatMatchedPop", new int[]{16, 20}, true, 9);

        final String name;
        final int[] styleIds;
        final boolean usesLastSection;
        final int incomingMinBars;

        StrategyFamily(String name, int[] styleIds, boolean usesLastSection, int incomingMinBars) {
            this.name = name;
            this.styleIds = styleIds;
            this.usesLastSection = usesLastSection;
            this.incomingMinBars = incomingMinBars;
        }
    }

    record Result(StrategyFamily family, int styleId, double score,
                  TahoeBeatCandidate candidate,
                  List<TahoeStyleCatalog27.ResolvedRamp> outgoingRamps,
                  List<TahoeStyleCatalog27.ResolvedRamp> incomingRamps,
                  TahoeDuration.ScheduleProbe schedule) {
        Result {
            outgoingRamps = List.copyOf(outgoingRamps);
            incomingRamps = List.copyOf(incomingRamps);
        }
    }

    private TahoePlanner27() {}

    static TahoeGenreRule.GenreTree treeFromFlatIds(Set<Integer> ids) {
        if (ids == null || ids.isEmpty()) return null;
        var significant = new HashSet<String>(ids.size() * 2);
        for (Integer id : ids) {
            if (id != null) significant.add(Integer.toString(id));
        }
        return significant.isEmpty() ? null
                : new TahoeGenreRule.GenreTree(null, Set.of(), Set.copyOf(significant));
    }

    /** 26B131 __AUTH_CONST genre rules: all 4 Beat families require mode=2(52,89)
     *  (including main/descendants allow override) followed by their family mode=0 rule. */
    static boolean allowsStrategy(StrategyFamily family,
                                  TahoeGenreRule.GenreTree lead,
                                  TahoeGenreRule.GenreTree follow) {
        if (family == null || !TahoeGenreRule.allows(lead, follow)) return false;
        return switch (family) {
            case BEAT_MATCHED_DANCE -> matchesModeZero(lead, follow, DANCE_ALLOWED_IDS);
            // 26B131 smart_40m.log L22286-L22298: Filtered allows Pop (14) paired
            // with non-Pop, but excludes pure Pop pairs (handed to Beat-Matched Pop).
            case BEAT_MATCHED_FILTERED -> TahoeGenreRule.allowsBeatAdditional(lead, follow)
                    && !matchesModeZero(lead, follow, POP_ALLOWED_IDS);
            case BEAT_MATCHED_HIPHOP -> matchesModeZero(lead, follow, HIPHOP_ALLOWED_IDS);
            case BEAT_MATCHED_POP -> matchesModeZero(lead, follow, POP_ALLOWED_IDS);
        };
    }

    private static boolean matchesModeZero(TahoeGenreRule.GenreTree lead,
                                           TahoeGenreRule.GenreTree follow,
                                           Set<String> allowed) {
        return lead != null && follow != null
                && lead.significantIds() != null && follow.significantIds() != null
                && !Collections.disjoint(lead.significantIds(), allowed)
                && !Collections.disjoint(follow.significantIds(), allowed);
    }

    static boolean matchesAllowedDenied(Set<Integer> leadGenres, Set<Integer> followGenres,
                                        Set<Integer> allowed, Set<Integer> denied) {
        if (leadGenres == null || followGenres == null || leadGenres.isEmpty() || followGenres.isEmpty()) {
            return false;
        }
        if (denied != null) {
            for (int g : leadGenres) if (denied.contains(g)) return false;
            for (int g : followGenres) if (denied.contains(g)) return false;
        }
        boolean leadOk = false;
        for (int g : leadGenres) {
            if (allowed.contains(g)) { leadOk = true; break; }
        }
        if (!leadOk) return false;
        for (int g : followGenres) {
            if (allowed.contains(g)) return true;
        }
        return false;
    }

    /**
     * Generates outgoing candidates anchored on the {@code lastSection.start} 4-bar grid
     * (26B131 {@code sub_2b5eb5d70} / {@code sub_2b5eb930c}).
     */
    static List<TahoeDuration.Candidate> outgoingCandidatesLastSection(
            List<TahoeFlexEvent> events, double planningSeconds, int lookbackBars) {
        return outgoingCandidatesLastSection(planningSeconds, lookbackBars, TahoeFlexEvent.downbeats(events), null);
    }

    private static List<TahoeDuration.Candidate> outgoingCandidatesLastSection(
            double planningSeconds, int lookbackBars, List<TahoeFlexEvent.Downbeat> downbeats,
            List<TahoeFlexEvent.StableRange> stableRanges) {
        if (!Double.isFinite(planningSeconds) || planningSeconds <= 0.0 || lookbackBars <= 0) return List.of();
        if (downbeats.isEmpty()) return List.of();
        int lastSectionStartBar = lastSectionStartBar(downbeats);
        if (lastSectionStartBar < 0) return List.of();
        double earliest = TahoeDuration.candidateTimeLimit(true, planningSeconds);
        var out = new ArrayList<TahoeDuration.Candidate>();
        for (int endBar = lastSectionStartBar; endBar < downbeats.size(); endBar++) {
            if (((endBar - lastSectionStartBar) & 3) != 0) continue;
            var endDb = downbeats.get(endBar);
            if (endDb.time() < earliest) continue;
            int startBar = Math.max(0, endBar - lookbackBars);
            if (endBar <= startBar) continue;
            if (stableRanges != null && !withinStableRange(startBar, endBar, stableRanges)) continue;
            var startDb = downbeats.get(startBar);
            out.add(new TahoeDuration.Candidate(
                    startDb.eventOrdinal(), startDb.time(), startBar,
                    endDb.eventOrdinal(), endDb.time(), endBar));
        }
        return out;
    }

    private static int lastSectionStartBar(List<TahoeFlexEvent.Downbeat> downbeats) {
        int last = -1;
        int prev = -1;
        for (int i = 0; i < downbeats.size(); i++) {
            if (downbeats.get(i).sectionBoundary()) {
                prev = last;
                last = i;
            }
        }
        return prev >= 0 ? prev : last;
    }

    private static boolean withinStableRange(int startBar, int endBar,
                                             List<TahoeFlexEvent.StableRange> stableRanges) {
        if (stableRanges == null || stableRanges.isEmpty()) return false;
        for (var range : stableRanges) {
            if (startBar >= range.firstNonShortOrdinal() && endBar <= range.lastNonShortOrdinal()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Generates incoming candidates for 27.2.1 Hip-Hop / Pop strategies
     * ({@code 0x2b5eb62dc} / {@code 0x2b5eb9878}): keeps section boundaries whose
     * downbeat index is in {@code [1, 10]} ({@code sub x8, x0, #1; cmp x8, #9; b.hi})
     * within {@code maximumIncomingEnd} and filtered by stable tempo ranges ({@code 0x2b5eb64d4}).
     */
    static List<TahoeDuration.Candidate> incomingCandidatesLastSection(
            List<TahoeFlexEvent> events, double planningSeconds, int lookbackBars) {
        return incomingCandidatesLastSection(planningSeconds, lookbackBars, TahoeFlexEvent.downbeats(events), null);
    }

    private static List<TahoeDuration.Candidate> incomingCandidatesLastSection(
            double planningSeconds, int lookbackBars, List<TahoeFlexEvent.Downbeat> downbeats,
            List<TahoeFlexEvent.StableRange> stableRanges) {
        if (!Double.isFinite(planningSeconds) || planningSeconds <= 0.0 || lookbackBars <= 0) return List.of();
        if (downbeats.isEmpty()) return List.of();
        double latest = TahoeDuration.candidateTimeLimit(false, planningSeconds);
        var out = new ArrayList<TahoeDuration.Candidate>();
        for (int endBar = 1; endBar < downbeats.size() && endBar <= 10; endBar++) {
            var endDb = downbeats.get(endBar);
            if (!endDb.sectionBoundary()) continue;
            if (endDb.time() > latest) continue;
            int startBar = Math.max(0, endBar - lookbackBars);
            if (endBar <= startBar) continue;
            if (stableRanges != null && !withinStableRange(startBar, endBar, stableRanges)) continue;
            var startDb = downbeats.get(startBar);
            out.add(new TahoeDuration.Candidate(
                    startDb.eventOrdinal(), startDb.time(), startBar,
                    endDb.eventOrdinal(), endDb.time(), endBar));
        }
        return out;
    }

    /**
     * Generates incoming candidates for 27.2.1 with explicit {@code minimumBars}
     * (16 for 8/16-bar Dance/Filtered strategies).
     */
    static List<TahoeDuration.Candidate> incomingCandidates(
            List<TahoeFlexEvent> events, double planningSeconds, int minimumBars, int lookbackBars) {
        return incomingCandidates(planningSeconds, minimumBars, lookbackBars, TahoeFlexEvent.downbeats(events));
    }

    private static List<TahoeDuration.Candidate> incomingCandidates(
            double planningSeconds, int minimumBars, int lookbackBars, List<TahoeFlexEvent.Downbeat> downbeats) {
        if (!Double.isFinite(planningSeconds) || planningSeconds <= 0.0) return List.of();
        if (downbeats.isEmpty()) return List.of();
        double latest = planningSeconds * 0.6;
        var out = new ArrayList<TahoeDuration.Candidate>();
        boolean first = true;
        for (int endBar = 0; endBar < downbeats.size(); endBar++) {
            var endDb = downbeats.get(endBar);
            if (!endDb.sectionBoundary()) continue;
            if (endDb.time() > latest) continue;
            boolean discard = first && endBar < minimumBars;
            first = false;
            if (discard) continue;
            int startBar = Math.max(0, endBar - lookbackBars);
            if (endBar <= startBar) continue;
            var startDb = downbeats.get(startBar);
            out.add(new TahoeDuration.Candidate(
                    startDb.eventOrdinal(), startDb.time(), startBar,
                    endDb.eventOrdinal(), endDb.time(), endBar));
        }
        return out;
    }

    static int recipeBars(int styleId) {
        var def = TahoeStyleCatalog27.byId(styleId);
        if (def != null && def.durationBars() != null && def.durationBars() > 0) {
            return def.durationBars();
        }
        return switch (styleId) {
            case 5 -> 2;
            case 15, 16, 18, 20 -> 4;
            case 13, 14 -> 10;
            case 12, 17 -> 16;
            default -> 8;
        };
    }

    /**
     * Evaluates all applicable macOS 27.2.1 beat-matched strategies and selects
     * the winning transition using 26B131's exact {@code DJB2(outMs + inMs)} seed.
     */
    static Result planBeatMatched(
            double minOutgoingStart,
            List<TahoeFlexEvent> leadEvents,
            List<TahoeFlexEvent.StableRange> leadStable,
            List<TahoeDuration.TempoSegment> leadSegments,
            double leadPlanningSec,
            double leadBpm,
            Set<Integer> leadGenres,
            List<TahoeClassificationOverlap.VocalRegion> leadVocals,
            List<TahoeFlexEvent> followEvents,
            List<TahoeFlexEvent.StableRange> followStable,
            List<TahoeDuration.TempoSegment> followSegments,
            double followPlanningSec,
            double followBpm,
            Set<Integer> followGenres,
            List<TahoeClassificationOverlap.VocalRegion> followVocals,
            ByteBuffer loudnessMap,
            int loudnessCount,
            ByteBuffer vocalMap,
            int vocalCount,
            int tonalityTag) {
        return planBeatMatched(minOutgoingStart,
                leadEvents, leadStable, leadSegments, leadPlanningSec, leadBpm, leadGenres, leadVocals,
                followEvents, followStable, followSegments, followPlanningSec, followBpm, followGenres, followVocals,
                null, loudnessMap, loudnessCount, vocalMap, vocalCount, tonalityTag, null, null);
    }

    static Result planBeatMatched(
            double minOutgoingStart,
            List<TahoeFlexEvent> leadEvents,
            List<TahoeFlexEvent.StableRange> leadStable,
            List<TahoeDuration.TempoSegment> leadSegments,
            double leadPlanningSec,
            double leadBpm,
            Set<Integer> leadGenres,
            List<TahoeClassificationOverlap.VocalRegion> leadVocals,
            List<TahoeFlexEvent> followEvents,
            List<TahoeFlexEvent.StableRange> followStable,
            List<TahoeDuration.TempoSegment> followSegments,
            double followPlanningSec,
            double followBpm,
            Set<Integer> followGenres,
            List<TahoeClassificationOverlap.VocalRegion> followVocals,
            ByteBuffer leadLoudnessMap,
            ByteBuffer loudnessMap,
            int loudnessCount,
            ByteBuffer vocalMap,
            int vocalCount,
            int tonalityTag,
            TahoeSmartClockPlan.PlaybackEndState outgoingPrevious,
            TahoeSmartClockPlan.PlaybackEndState incomingPrevious) {
        return planBeatMatched(minOutgoingStart,
                leadEvents, leadStable, leadSegments, leadPlanningSec, leadBpm, treeFromFlatIds(leadGenres), leadVocals,
                followEvents, followStable, followSegments, followPlanningSec, followBpm, treeFromFlatIds(followGenres), followVocals,
                leadLoudnessMap, loudnessMap, loudnessCount, vocalMap, vocalCount, tonalityTag, outgoingPrevious, incomingPrevious);
    }

    static Result planBeatMatched(
            double minOutgoingStart,
            List<TahoeFlexEvent> leadEvents,
            List<TahoeFlexEvent.StableRange> leadStable,
            List<TahoeDuration.TempoSegment> leadSegments,
            double leadPlanningSec,
            double leadBpm,
            TahoeGenreRule.GenreTree leadGenreTree,
            List<TahoeClassificationOverlap.VocalRegion> leadVocals,
            List<TahoeFlexEvent> followEvents,
            List<TahoeFlexEvent.StableRange> followStable,
            List<TahoeDuration.TempoSegment> followSegments,
            double followPlanningSec,
            double followBpm,
            TahoeGenreRule.GenreTree followGenreTree,
            List<TahoeClassificationOverlap.VocalRegion> followVocals,
            ByteBuffer leadLoudnessMap,
            ByteBuffer loudnessMap,
            int loudnessCount,
            ByteBuffer vocalMap,
            int vocalCount,
            int tonalityTag,
            TahoeSmartClockPlan.PlaybackEndState outgoingPrevious,
            TahoeSmartClockPlan.PlaybackEndState incomingPrevious) {
        if (leadEvents == null || followEvents == null
                || leadStable == null || followStable == null
                || leadEvents.isEmpty() || followEvents.isEmpty()) {
            return null;
        }
        var origLeadEvents = leadEvents;
        var origFollowEvents = followEvents;
        leadEvents = TahoeFlexEvent.withImpliedTrailingDownbeat27(leadEvents, leadPlanningSec);
        followEvents = TahoeFlexEvent.withImpliedTrailingDownbeat27(followEvents, followPlanningSec);
        leadStable = extendStableForImpliedDownbeat(origLeadEvents, leadEvents, leadStable);
        followStable = extendStableForImpliedDownbeat(origFollowEvents, followEvents, followStable);
        var leadTempos = TahoeDuration.candidateTempos(leadStable, leadSegments);
        var followTempos = TahoeDuration.candidateTempos(followStable, followSegments);
        var leadDownbeats = TahoeFlexEvent.downbeats(leadEvents);
        var followDownbeats = TahoeFlexEvent.downbeats(followEvents);
        var followBoundaries = TahoeDuration.BoundaryTable.from(followEvents);

        var strategyWinners = new ArrayList<Result>();
        for (StrategyFamily family : StrategyFamily.values()) {
            if (!allowsStrategy(family, leadGenreTree, followGenreTree)) continue;

            int maxFamilyBars = 0;
            for (int sid : family.styleIds) maxFamilyBars = Math.max(maxFamilyBars, recipeBars(sid));
            int lookback = family.usesLastSection ? (maxFamilyBars > 0 ? maxFamilyBars : 4) : 16;
            List<TahoeDuration.Candidate> outgoing = family.usesLastSection
                    ? outgoingCandidatesLastSection(leadPlanningSec, lookback, leadDownbeats, leadStable)
                    : TahoeDuration.candidates(leadEvents, leadStable, true, leadPlanningSec, 16, leadDownbeats);
            List<TahoeDuration.Candidate> incoming = family.usesLastSection
                    ? incomingCandidatesLastSection(followPlanningSec, lookback, followDownbeats, followStable)
                    : TahoeDuration.candidates(followEvents, followStable, false, followPlanningSec, 16, followDownbeats);
            if (outgoing == null || incoming == null || outgoing.isEmpty() || incoming.isEmpty()) continue;

            double[] leadMeanBpms = TahoeDuration.candidateMeanBpms(outgoing, leadEvents);
            double[] followMeanBpms = TahoeDuration.candidateMeanBpms(incoming, followEvents);
            boolean[] outLoudPass = null;
            if (leadLoudnessMap != null) {
                outLoudPass = new boolean[outgoing.size()];
                for (int li = 0; li < outgoing.size(); li++) {
                    var c = outgoing.get(li);
                    outLoudPass[li] = TahoeSmartCrossFade.evaluateOutgoingLoudnessGate(
                            leadLoudnessMap, c.start(), c.end()).pass();
                }
            }

            for (int styleId : family.styleIds) {
                Result bestForStyle = null;
                int bars = recipeBars(styleId);
                var styleDef = TahoeStyleCatalog27.byId(styleId);
                for (int li = 0; li < outgoing.size(); li++) {
                    if (outLoudPass != null && !outLoudPass[li]) continue;
                    var outCand = outgoing.get(li);
                    for (int fi = 0; fi < incoming.size(); fi++) {
                        var inCand = incoming.get(fi);
                        if (!(leadMeanBpms[li] > 0.0 && followMeanBpms[fi] > 0.0)) continue;
                        int mult = TahoeDuration.meanTempoMultiplier(leadMeanBpms[li], followMeanBpms[fi]);
                        if (mult < 0 || mult > 2) continue;

                        // C27-12: Pop/Hip-Hop truncate to 4 bars before scaling;
                        // Filtered/Dance scale before truncating so half-tempo 16-bar reaches 32 bars.
                        var baseInCand = family.usesLastSection ? inCand
                                : (followBoundaries.scaledCandidate(mult, inCand, followEvents) != null
                                        ? followBoundaries.scaledCandidate(mult, inCand, followEvents) : inCand);
                        var prepared = TahoeDuration.prepareBeatPairFromStructure(
                                outCand, baseInCand, mult, bars, leadEvents, followEvents);
                        if (prepared == null) continue;
                        var effOut = prepared.outgoing();
                        var effIn = styleId == 12
                                ? TahoeDuration.styleTwelveIncoming(prepared.incoming(), mult, followEvents)
                                : prepared.incoming();
                        if (effIn == null) continue;

                        // 26B131 0x2b5ea32ac verified style beat shifts:
                        //   outgoing: outShift * 4 beats
                        //   incoming: mult==0 -> inShift * 8, mult==1 -> inShift * 4, mult==2 -> inShift * 2
                        int outgoingShift = styleId == 15 ? 1 : (styleId == 20 ? 2 : 0);
                        int incomingShift = styleId == 16 ? 2 : (styleId == 15 || styleId == 20 ? 1 : 0);
                        if (outgoingShift != 0) {
                            var shiftedOut = shiftBeats(effOut, outgoingShift * 4, leadEvents);
                            if (shiftedOut == null) continue;
                            effOut = shiftedOut;
                        }
                        if (incomingShift != 0) {
                            int inBeatShift = mult == 0 ? incomingShift * 8
                                    : mult == 2 ? incomingShift * 2 : incomingShift * 4;
                            var shiftedIn = shiftBeats(effIn, inBeatShift, followEvents);
                            if (shiftedIn == null) continue;
                            effIn = shiftedIn;
                        }
                        // C27-08: evaluate tempo compatibility AFTER truncation & style shifts,
                        // with no silent fallback to global track BPM.
                        double effOutBpm = leadTempos.at(effOut);
                        double effInBpm = followTempos.at(effIn);
                        if (!(effOutBpm > 0.0 && effInBpm > 0.0)) continue;
                        int tightTag = TahoeDuration.pairTempoRelationship(effOutBpm, effInBpm) & 0xFF;
                        boolean tempoOk;
                        if (styleId == 12) {
                            int expTag = TahoeDuration.tempoCompatibilityRelationship(effOutBpm, effInBpm, 1) & 0xFF;
                            tempoOk = tightTag > 251 && expTag <= 251;
                        } else if (family == StrategyFamily.BEAT_MATCHED_HIPHOP
                                || family == StrategyFamily.BEAT_MATCHED_POP) {
                            int expTag = TahoeDuration.tempoCompatibilityRelationship(effOutBpm, effInBpm, 1) & 0xFF;
                            tempoOk = expTag <= 251;
                        } else {
                            tempoOk = tightTag <= 251;
                        }
                        if (!tempoOk) continue;

                        if (!fitsPlacement(effOut, effIn, minOutgoingStart,
                                leadPlanningSec, followPlanningSec, styleId)) continue;

                        long outBars = effOut.lastIndex() - effOut.firstIndex();
                        long scaledInBars = scaledBarCountFor27(effIn, mult, followEvents);
                        long matchedBars = TahoeDuration.matchedBarCount(
                                effOut, effIn, mult, leadEvents, followEvents);
                        // 26B131 BeatMatchedHipHop/Pop (0x2b5eb7978 / 0x2b5ebac80): require scaledInBars / outBars >= 0.75
                        if (family == StrategyFamily.BEAT_MATCHED_HIPHOP
                                || family == StrategyFamily.BEAT_MATCHED_POP) {
                            if (outBars <= 0 || scaledInBars <= 0 || (double) scaledInBars / outBars < 0.75) continue;
                            if (family == StrategyFamily.BEAT_MATCHED_POP && outBars != bars) continue;
                        } else if (styleId == 8) {
                            if (outBars <= 0 || scaledInBars <= 0) continue;
                        } else {
                            // Styles 9, 12, 17, 19: 26B131 0x2b5eb3008+0x2b5eb34ec / 0x2b5ead1c8+0x2b5ead6ac
                            // require scaledInBars == outBars && >= 8.
                            if (outBars <= 0 || matchedBars < 8) continue;
                        }

                        var scaledIn = followBoundaries.scaledCandidate(mult, effIn, followEvents);
                        if (scaledIn == null) scaledIn = effIn;

                        double score = scoreStyle27(styleId, effOut, effIn, scaledIn,
                                mult, bars, incomingShift, scaledInBars, matchedBars,
                                leadEvents, followEvents, leadVocals, followVocals, tonalityTag,
                                leadLoudnessMap, loudnessMap, loudnessCount, vocalMap, vocalCount);
                        if (!Double.isFinite(score) || score <= 0.0) continue;

                        if (bestForStyle == null || score > bestForStyle.score()) {
                            var bc = new TahoeBeatCandidate(li, fi, mult, effOut, effIn, effIn);
                            var scheduled = scheduleRecipe(family, styleDef, score, bc, leadEvents, followEvents,
                                    outgoingPrevious, incomingPrevious);
                            if (scheduled != null) bestForStyle = scheduled;
                        }
                    }
                }
                if (bestForStyle != null) strategyWinners.add(bestForStyle);
            }
        }

        long selectorSeed = pairSelectorSeed(leadPlanningSec, followPlanningSec);
        return selectWeighted(selectorSeed, strategyWinners);
    }

    static Result scheduleRecipe(StrategyFamily family, TahoeStyleCatalog27.StyleDef style,
                                 double score, TahoeBeatCandidate candidate,
                                 List<TahoeFlexEvent> leadEvents, List<TahoeFlexEvent> followEvents,
                                 TahoeSmartClockPlan.PlaybackEndState outgoingPrevious,
                                 TahoeSmartClockPlan.PlaybackEndState incomingPrevious) {
        if (style == null) return null;
        var out = candidate.outgoing();
        var in = candidate.incoming();
        var outDownbeats = TahoeStepSchedule.downbeatSongTimes(out, leadEvents);
        var inDownbeats = TahoeStepSchedule.downbeatSongTimes(in, followEvents);
        int relationship = candidate.relationship();
        if (relationship < 0 || relationship > 2) return null;
        long outBeats = out.lastBeat() - out.firstBeat();
        long inBeats = in.lastBeat() - in.firstBeat();
        if (outBeats <= 0 || inBeats <= 0) return null;
        double mult = relationship == 0 ? 0.5 : relationship == 2 ? 2.0 : 1.0;
        double scaledRatio = mult * (double) inBeats / (double) outBeats;
        if (scaledRatio <= 0.0 || scaledRatio > 1.0 + 1e-9) return null;
        if (family != StrategyFamily.BEAT_MATCHED_HIPHOP && family != StrategyFamily.BEAT_MATCHED_POP
                && style.id() != 8 && Math.abs(scaledRatio - 1.0) > 1e-9) return null;
        // 26B131 0x2b5e7d5ac.c:117-120: dynamic BPM/delayBeat dictionary is computed
        // once from the outgoing region and shared by both outgoing and incoming lanes.
        double outSpan = out.end() - out.start();
        if (!(outSpan > 0.0)) return null;
        double bpm = Math.rint(120.0 * (double) outBeats / outSpan) * 0.5;
        if (!Double.isFinite(bpm) || !(bpm > 0.0)) return null;
        double delayBeat = 60.0 / (bpm > 120.0 ? bpm * 0.5 : bpm);
        var outRamps = TahoeStyleCatalog27.resolveLaneRamps(style, true, out.start(), out.end(), bpm, delayBeat);
        var inRamps = TahoeStyleCatalog27.resolveLaneRamps(style, false, in.start(), in.end(), bpm, delayBeat);
        var schedule = TahoeStepSchedule.alignedBeatSchedule27(candidate, outRamps, inRamps, outDownbeats,
                inDownbeats, outgoingPrevious, incomingPrevious);
        return schedule == null ? null : new Result(family, style.id(), score, candidate, outRamps, inRamps, schedule);
    }

    private static List<TahoeFlexEvent.StableRange> extendStableForImpliedDownbeat(
            List<TahoeFlexEvent> origEvents, List<TahoeFlexEvent> newEvents,
            List<TahoeFlexEvent.StableRange> stableRanges) {
        if (origEvents == newEvents || stableRanges == null || stableRanges.isEmpty()) return stableRanges;
        int oldNonShort = -1;
        for (var ev : origEvents) if (ev.scale() != 0) oldNonShort++;
        int newNonShort = -1;
        for (var ev : newEvents) if (ev.scale() != 0) newNonShort++;
        if (newNonShort <= oldNonShort) return stableRanges;
        var out = new ArrayList<TahoeFlexEvent.StableRange>(stableRanges.size());
        for (var r : stableRanges) {
            if (r.lastNonShortOrdinal() == oldNonShort) {
                out.add(new TahoeFlexEvent.StableRange(
                        r.firstEventOrdinal(), r.firstNonShortOrdinal(), r.start(), newNonShort));
            } else {
                out.add(r);
            }
        }
        return out;
    }

    /** 26B131 0x2b5ea4434: projects only the incoming loudness map with no vocal-map check. */
    private static double trailingLoudnessRatio27(ByteBuffer loudnessMap, int loudnessCount,
                                                  TahoeDuration.Candidate incoming, double offset) {
        if (loudnessMap == null || loudnessCount <= 0) return Double.NaN;
        double dur = incoming.end() - incoming.start();
        double start = incoming.start() + offset * dur;
        double end = incoming.start() + (offset + 1.0) * dur;
        return TahoeDuration.trailingLoudnessRatio(loudnessMap, loudnessCount, true, start, end);
    }

    private static double scoreStyle27(
            int styleId,
            TahoeDuration.Candidate outgoing,
            TahoeDuration.Candidate incoming,
            TahoeDuration.Candidate scaledIncoming,
            int mult,
            int reqBars,
            int incomingShift,
            long scaledInBars,
            long matchedBars,
            List<TahoeFlexEvent> leadEvents,
            List<TahoeFlexEvent> followEvents,
            List<TahoeClassificationOverlap.VocalRegion> leadVocals,
            List<TahoeClassificationOverlap.VocalRegion> followVocals,
            int tonalityTag,
            ByteBuffer leadLoudnessMap,
            ByteBuffer loudnessMap,
            int loudnessCount,
            ByteBuffer vocalMap,
            int vocalCount) {
        // 26B131 0x2b5eb1d28 (Style 9) and 0x2b5eacac0 (Style 17): tonality bitmask gates.
        if (styleId == 9 && (tonalityTag & TONALITY_STYLE9_COMPATIBLE) == 0) {
            return 0.0;
        }
        if (styleId == 17 && (tonalityTag & TONALITY_STYLE17_IDENTICAL) == 0) {
            return 0.0;
        }
        int event = (int) incoming.firstBeat() - 4;
        boolean leadingVocals = vocalCount > 0 && event >= 0
                && TahoeDuration.leadingVocals(vocalMap, vocalCount, followEvents.get(event).time());
        double ratio = trailingLoudnessRatio27(loudnessMap, loudnessCount, incoming, 0.0);
        if (styleId == 8) {
            double barFactor = reqBars > 0 ? (double) scaledInBars / (double) reqBars : 0.0;
            if (!(barFactor > 0.0)) return 0.0;
            return combineScore(20.0 * barFactor, leadingVocals, ratio, outgoing.end() - incoming.end());
        }
        if (styleId == 9) {
            if (matchedBars < 8 || leadVocals == null || followVocals == null) return 0.0;
            byte[] leadAct = TahoeClassificationOverlap.sequence(
                    leadEvents, outgoing.firstBeat(), outgoing.lastBeat(), mult >= 2, leadVocals);
            byte[] followAct = TahoeClassificationOverlap.sequence(
                    followEvents, incoming.firstBeat(), incoming.lastBeat(), mult == 0, followVocals);
            if (TahoeClassificationOverlap.test(leadAct, followAct)) return 0.0;
            return combineScore(50.0, leadingVocals, ratio, outgoing.end() - incoming.end());
        }
        if (styleId == 12) {
            if (matchedBars < 8) return 0.0;
            return combineScore(20.0, leadingVocals, ratio, outgoing.end() - incoming.end());
        }
        if (styleId == 16 || styleId == 20) {
            // 26B131 0x2b5ebac80: Pop 16/20 base 50.0, outBars == reqBars, outLoud > -15 dB
            // (0x2b5ea40a0), and trailing loudness offset = incomingShift * -0.25 of duration (0x2b5ea49dc).
            long outBars = outgoing.lastIndex() - outgoing.firstIndex();
            if (outBars != reqBars || outBars <= 0 || (double) scaledInBars / outBars < 0.75) {
                return 0.0;
            }
            if (leadLoudnessMap != null) {
                double outAvg = TahoeSmartCrossFade.regionMeanLoudness(
                        leadLoudnessMap, outgoing.start(), outgoing.end());
                if (!Double.isFinite(outAvg) || !(outAvg > -15.0)) return 0.0;
            }
            double popRatio = trailingLoudnessRatio27(loudnessMap, loudnessCount,
                    incoming, incomingShift * -0.25);
            return combineScore(50.0, leadingVocals, popRatio, outgoing.end() - incoming.end());
        }
        if (styleId == 17) {
            if (matchedBars < 8) return 0.0;
            // 26B131 0x2b5eac7a8: Style 17 = 75.0 * trailingLoudnessRatio + 0.001 * endpointDiff (no leadingVocals)
            return combineScore(75.0, false, ratio, outgoing.end() - incoming.end());
        }
        if (styleId == 19) {
            if (matchedBars < 8) return 0.0;
            // 26B131 0x2b5eac690: Style 19 = 17.0 * (leadingVocals ? 0.75 : 1.0) + 0.001 * endpointDiff (no loudness)
            return combineScore(17.0, leadingVocals, Double.NaN, outgoing.end() - incoming.end());
        }
        if (styleId == 15 || styleId == 18) {
            // 26B131 0x2b5eb7c50 (Style 15) / 0x2b5eb7588 (Style 18):
            // base=100.0, scaledIn/out >= 0.75, scaledIn/reqBars, trailing offset = incomingShift * -0.25.
            long outBars = outgoing.lastIndex() - outgoing.firstIndex();
            if (outBars <= 0 || reqBars <= 0 || (double) scaledInBars / outBars < 0.75) {
                return 0.0;
            }
            double barFactor = (double) scaledInBars / (double) reqBars;
            if (!(barFactor > 0.0)) return 0.0;
            double hhRatio = trailingLoudnessRatio27(loudnessMap, loudnessCount,
                    incoming, incomingShift * -0.25);
            return combineScore(100.0 * barFactor, leadingVocals, hhRatio,
                    outgoing.end() - incoming.end());
        }
        return combineScore(100.0, leadingVocals, ratio, outgoing.end() - incoming.end());
    }

    static double combineScore(double base, boolean leadingVocals, double loudnessRatio,
                               double endpointDifference) {
        double product = base * (leadingVocals ? 0.75 : 1.0)
                * (Double.isFinite(loudnessRatio) ? loudnessRatio : 1.0);
        return product > 0.0 ? product + 0.001 * endpointDifference : product;
    }

    /** DJB2 hash (26B131 {@code DJB2HashCalculator}, {@code 0x2b5ef71fc}). */
    static long djb2Hash(String input) {
        long hash = 5381L;
        if (input == null) return hash;
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
        for (byte b : bytes) {
            hash = ((hash << 5) + hash) + (b & 0xFFL);
        }
        return hash;
    }

    /** 26B131 {@code 0x2b5efb8e0} rounds durations to even milliseconds on ties, then
     *  concatenates and hashes the rounded values with DJB2. */
    static long pairSelectorSeed(double leadExpectedSeconds, double followExpectedSeconds) {
        long outMs = (long) Math.rint(leadExpectedSeconds * 1000.0);
        long inMs = (long) Math.rint(followExpectedSeconds * 1000.0);
        return djb2Hash(outMs + "" + inMs);
    }

    static TahoeDuration.Candidate styleTwelveIncoming(TahoeDuration.Candidate outgoing,
            TahoeDuration.Candidate incoming, int relationship, List<TahoeFlexEvent.Downbeat> downbeats) {
        long bars = outgoing.lastIndex() - outgoing.firstIndex();
        long span = relationship == 0 ? bars * 2 : relationship == 2 ? bars / 2 : bars;
        long start = Math.max(incoming.firstIndex(), incoming.lastIndex() - span);
        int shift = relationship == 0 ? 8 : relationship == 2 ? 2 : 4;
        return barRange(start + shift, start + shift + span, downbeats);
    }

    static TahoeDuration.Candidate shiftBars(TahoeDuration.Candidate candidate, int shift,
                                                List<TahoeFlexEvent.Downbeat> downbeats) {
        return barRange(candidate.firstIndex() + shift, candidate.lastIndex() + shift, downbeats);
    }

    /** 26B131 0x2b5ea32ac -> 0x2b5e8eea0 beat-domain shift (supports non-downbeat
     *  half-bar shifts when mult == 2 on Styles 15/20). */
    static TahoeDuration.Candidate shiftBeats(TahoeDuration.Candidate candidate, int beatShift,
                                              List<TahoeFlexEvent> events) {
        if (candidate == null || events == null) return null;
        long first = candidate.firstBeat() + beatShift;
        long last = candidate.lastBeat() + beatShift;
        if (first < 0 || last <= first || last >= events.size()) return null;
        long firstIndex = countDownbeatsUpTo(events, (int) first);
        long lastIndex = countDownbeatsUpTo(events, (int) last);
        return new TahoeDuration.Candidate(
                first, events.get((int) first).time(), firstIndex,
                last, events.get((int) last).time(), lastIndex);
    }

    private static long countDownbeatsUpTo(List<TahoeFlexEvent> events, int ordinal) {
        long index = -1;
        for (int i = 0; i <= ordinal; i++) {
            if (events.get(i).scale() != 0) index++;
        }
        return Math.max(0L, index);
    }

    private static long scaledBarCountFor27(TahoeDuration.Candidate incoming, int mult,
                                            List<TahoeFlexEvent> followEvents) {
        long bars = TahoeDuration.scaledBarCount(incoming, mult, followEvents);
        if (bars >= 0) return bars;
        if (incoming == null || mult < 0 || mult > 2) return -1;
        long beats = incoming.lastBeat() - incoming.firstBeat();
        if (beats <= 0) return -1;
        long scaledBeats = mult == 0 ? beats / 2 : mult == 2 ? beats * 2 : beats;
        return scaledBeats / 4;
    }

    private static TahoeDuration.Candidate barRange(long start, long end, List<TahoeFlexEvent.Downbeat> downbeats) {
        if (start < 0 || end <= start || end >= downbeats.size()) return null;
        var first = downbeats.get((int) start);
        var last = downbeats.get((int) end);
        return new TahoeDuration.Candidate(first.eventOrdinal(), first.time(), first.nonShortOrdinal(),
                last.eventOrdinal(), last.time(), last.nonShortOrdinal());
    }

    static boolean fitsPlacement(TahoeDuration.Candidate outgoing, TahoeDuration.Candidate incoming,
                                 double minOutgoingStart, double leadDuration, double followDuration) {
        return fitsPlacement(outgoing, incoming, minOutgoingStart, leadDuration, followDuration, -1);
    }

    static boolean fitsPlacement(TahoeDuration.Candidate outgoing, TahoeDuration.Candidate incoming,
                                 double minOutgoingStart, double leadDuration, double followDuration,
                                 int styleId) {
        if (outgoing == null || incoming == null
                || !Double.isFinite(leadDuration) || !Double.isFinite(followDuration)
                || !Double.isFinite(outgoing.start()) || !Double.isFinite(outgoing.end())
                || !Double.isFinite(incoming.start()) || !Double.isFinite(incoming.end())) {
            return false;
        }
        var outBounds = TahoeSongTimingBounds.fromPlanningDuration(leadDuration);
        double maxIncomingCap = styleId == 17 ? 90.0 : 60.0;
        var inBounds = TahoeSongTimingBounds.fromPlanningDuration(followDuration, maxIncomingCap);
        return outgoing.end() > outgoing.start()
                && outgoing.start() >= Math.max(minOutgoingStart, outBounds.minimumOutgoingStart())
                && outgoing.end() >= outBounds.minimumOutgoingEnd()
                && outgoing.end() <= leadDuration
                && incoming.end() > incoming.start()
                && incoming.start() >= 0.0
                && incoming.start() <= followDuration
                && incoming.end() <= Math.min(followDuration, inBounds.maximumIncomingEnd());
    }

    /** 0x2B5EC765C, 0x2B5EC892C: rank by score and draw from truncated millipoints. */
    static Result selectWeighted(long seed, List<Result> results) {
        var ordered = results.stream()
                .filter(result -> result.schedule() != null
                        && Double.isFinite(result.score()) && result.score() > 0.0)
                .sorted(Comparator.comparingDouble(Result::score).reversed()
                        .thenComparingInt(Result::styleId))
                .collect(java.util.stream.Collectors.toList());
        long total = 0;
        for (var result : ordered) total += (long) (result.score() * 1000.0);
        if (total == 0) return ordered.isEmpty() ? null : ordered.get(0);
        long draw = Long.remainderUnsigned(seed, total);
        for (var result : ordered) {
            draw -= (long) (result.score() * 1000.0);
            if (draw < 0) return result;
        }
        throw new IllegalStateException("candidate weights changed during selection");
    }
}
