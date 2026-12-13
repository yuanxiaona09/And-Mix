package dev.amautomix.diagnostics;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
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
     * Generates outgoing candidates anchored on the {@code lastSection} 4-bar grid
     * (26B131 {@code sub_2b5eb5d70} / {@code sub_2b5eb930c}).
     */
    static List<TahoeDuration.Candidate> outgoingCandidatesLastSection(
            List<TahoeFlexEvent> events, double planningSeconds, int lookbackBars) {
        return outgoingCandidatesLastSection(planningSeconds, lookbackBars, TahoeFlexEvent.downbeats(events));
    }

    private static List<TahoeDuration.Candidate> outgoingCandidatesLastSection(
            double planningSeconds, int lookbackBars, List<TahoeFlexEvent.Downbeat> downbeats) {
        if (!Double.isFinite(planningSeconds) || planningSeconds <= 0.0) return List.of();
        if (downbeats.isEmpty()) return List.of();
        int lastSectionBar = -1;
        for (int i = downbeats.size() - 1; i >= 0; i--) {
            if (downbeats.get(i).sectionBoundary()) {
                lastSectionBar = i;
                break;
            }
        }
        if (lastSectionBar < 0) return List.of();
        double earliest = planningSeconds * 0.4;
        int phase = lastSectionBar & 3;
        var out = new ArrayList<TahoeDuration.Candidate>();
        for (int endBar = 0; endBar < downbeats.size(); endBar++) {
            if ((endBar & 3) != phase) continue;
            var endDb = downbeats.get(endBar);
            if (endDb.time() < earliest) continue;
            int startBar = Math.max(0, endBar - lookbackBars);
            if (endBar <= startBar) continue;
            var startDb = downbeats.get(startBar);
            out.add(new TahoeDuration.Candidate(
                    startDb.eventOrdinal(), startDb.time(), startBar,
                    endDb.eventOrdinal(), endDb.time(), endBar));
        }
        return out;
    }

    /**
     * Generates incoming candidates for 27.2.1 Hip-Hop / Pop strategies
     * ({@code 0x2b5eb62dc} / {@code 0x2b5eb9878}): keeps section boundaries whose
     * downbeat index is in {@code [1, 10]} ({@code sub x8, x0, #1; cmp x8, #9; b.hi})
     * and within the first 60% of the song.
     */
    static List<TahoeDuration.Candidate> incomingCandidatesLastSection(
            List<TahoeFlexEvent> events, double planningSeconds, int lookbackBars) {
        return incomingCandidatesLastSection(planningSeconds, lookbackBars, TahoeFlexEvent.downbeats(events));
    }

    private static List<TahoeDuration.Candidate> incomingCandidatesLastSection(
            double planningSeconds, int lookbackBars, List<TahoeFlexEvent.Downbeat> downbeats) {
        if (!Double.isFinite(planningSeconds) || planningSeconds <= 0.0) return List.of();
        if (downbeats.isEmpty()) return List.of();
        double latest = planningSeconds * 0.6;
        var out = new ArrayList<TahoeDuration.Candidate>();
        for (int endBar = 1; endBar < downbeats.size() && endBar <= 10; endBar++) {
            var endDb = downbeats.get(endBar);
            if (!endDb.sectionBoundary()) continue;
            if (endDb.time() > latest) continue;
            int startBar = Math.max(0, endBar - lookbackBars);
            if (endBar <= startBar) continue;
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
        if (leadEvents == null || followEvents == null
                || leadStable == null || followStable == null
                || leadEvents.isEmpty() || followEvents.isEmpty()) {
            return null;
        }
        var leadTempos = TahoeDuration.candidateTempos(leadStable, leadSegments);
        var followTempos = TahoeDuration.candidateTempos(followStable, followSegments);
        var leadDownbeats = TahoeFlexEvent.downbeats(leadEvents);
        var followDownbeats = TahoeFlexEvent.downbeats(followEvents);
        var followBoundaries = TahoeDuration.BoundaryTable.from(followEvents);

        var strategyWinners = new ArrayList<Result>();
        for (StrategyFamily family : StrategyFamily.values()) {
            boolean genreOk = switch (family) {
                case BEAT_MATCHED_DANCE -> matchesAllowedDenied(leadGenres, followGenres, DANCE_ALLOWED, null);
                // 26B131 smart_40m.log L22286-L22298: Beat-Matched Filtered Cross-Fade
                // allows Pop (14) paired with non-Pop, but has Incompatible genre filter [14]
                // when both songs are Pop (handing pure Pop pairs exclusively to Beat-Matched Pop).
                case BEAT_MATCHED_FILTERED -> matchesAllowedDenied(leadGenres, followGenres, FILTERED_ALLOWED, FILTERED_DENIED)
                        && !matchesAllowedDenied(leadGenres, followGenres, POP_ALLOWED, null);
                case BEAT_MATCHED_HIPHOP -> matchesAllowedDenied(leadGenres, followGenres, HIPHOP_ALLOWED, null);
                case BEAT_MATCHED_POP -> matchesAllowedDenied(leadGenres, followGenres, POP_ALLOWED, null);
            };
            if (!genreOk) continue;

            List<TahoeDuration.Candidate> outgoing = family.usesLastSection
                    ? outgoingCandidatesLastSection(leadPlanningSec, 16, leadDownbeats)
                    : TahoeDuration.candidates(leadEvents, leadStable, true, leadPlanningSec, 16, leadDownbeats);
            List<TahoeDuration.Candidate> incoming = family.usesLastSection
                    ? incomingCandidatesLastSection(followPlanningSec, 16, followDownbeats)
                    : TahoeDuration.candidates(followEvents, followStable, false, followPlanningSec, 16, followDownbeats);
            if (outgoing == null || incoming == null || outgoing.isEmpty() || incoming.isEmpty()) continue;

            double[] leadMeanBpms = TahoeDuration.candidateMeanBpms(outgoing, leadEvents);
            double[] followMeanBpms = TahoeDuration.candidateMeanBpms(incoming, followEvents);

            for (int styleId : family.styleIds) {
                Result bestForStyle = null;
                int bars = recipeBars(styleId);
                var styleDef = TahoeStyleCatalog27.byId(styleId);
                for (int li = 0; li < outgoing.size(); li++) {
                    var outCand = outgoing.get(li);
                    double outBpm = leadTempos.at(outCand);
                    if (outBpm <= 0.0) outBpm = leadMeanBpms[li];
                    if (outBpm <= 0.0) outBpm = leadBpm;
                    for (int fi = 0; fi < incoming.size(); fi++) {
                        var inCand = incoming.get(fi);
                        double inBpm = followTempos.at(inCand);
                        if (inBpm <= 0.0) inBpm = followMeanBpms[fi];
                        if (inBpm <= 0.0) inBpm = followBpm;
                        if (outBpm <= 0.0 || inBpm <= 0.0) continue;

                        // 26B131 tempo compatibility gate:
                        // pairTempoRelationship / tempoCompatibilityRelationship return an unsigned byte tag:
                        //   <= 251 (0x00..0xFB): compatible (exact 0..2 or stretched 128..130)
                        //   >= 252 (0xFC..0xFF): AM_APPLE_TEMPO_INCOMPATIBLE
                        int tightTag = TahoeDuration.pairTempoRelationship(outBpm, inBpm) & 0xFF;
                        boolean tempoOk;
                        if (styleId == 12) {
                            // 26B131 Style 12: outside tight (0.16) but inside expanded (0.287)
                            int expTag = TahoeDuration.tempoCompatibilityRelationship(outBpm, inBpm, 1) & 0xFF;
                            tempoOk = tightTag > 251 && expTag <= 251;
                        } else if (family == StrategyFamily.BEAT_MATCHED_HIPHOP
                                || family == StrategyFamily.BEAT_MATCHED_POP) {
                            int expTag = TahoeDuration.tempoCompatibilityRelationship(outBpm, inBpm, 1) & 0xFF;
                            tempoOk = expTag <= 251;
                        } else {
                            // Dance (17, 19) & FilteredCrossFade (8, 9): tight 0.16 (~17%) gate
                            tempoOk = tightTag <= 251;
                        }
                        if (!tempoOk) continue;

                        int mult = TahoeDuration.meanTempoMultiplier(
                                leadMeanBpms[li] > 0 ? leadMeanBpms[li] : outBpm,
                                followMeanBpms[fi] > 0 ? followMeanBpms[fi] : inBpm);
                        if (mult < 0 || mult > 2) continue;

                        var prepared = TahoeDuration.prepareBeatPairFromStructure(
                                outCand, inCand, mult, bars, leadEvents, followEvents);
                        if (prepared == null) continue;
                        var effOut = prepared.outgoing();
                        var effIn = styleId == 12
                                ? styleTwelveIncoming(effOut, inCand, mult, followDownbeats)
                                : prepared.incoming();
                        if (effIn == null) continue;

                        // 26B131 smart_40m.log verified style bar shifts:
                        //   Style 15 (Hip-Hop Delay): out +1, in +1
                        //   Style 18 (Hip-Hop Loop):  out  0, in  0
                        //   Style 16 (Pop Delay):     out  0, in +1
                        //   Style 20 (Pop Reverb):    out +2, in  0
                        int outgoingShift = styleId == 15 ? 1 : (styleId == 20 ? 2 : 0);
                        int incomingShift = (styleId == 15 || styleId == 16) ? 1 : 0;
                        if (outgoingShift != 0) {
                            var shiftedOut = shiftBars(effOut, outgoingShift, leadDownbeats);
                            if (shiftedOut == null) continue;
                            effOut = shiftedOut;
                        }
                        if (incomingShift != 0) {
                            var shiftedIn = shiftBars(effIn, incomingShift, followDownbeats);
                            if (shiftedIn == null) continue;
                            effIn = shiftedIn;
                        }
                        if (!fitsPlacement(effOut, effIn, minOutgoingStart,
                                leadPlanningSec, followPlanningSec)) continue;
                        if (leadLoudnessMap != null
                                && !TahoeSmartCrossFade.evaluateOutgoingLoudnessGate(
                                        leadLoudnessMap, outCand.start(), outCand.end()).pass()) {
                            continue;
                        }

                        long matchedBars = TahoeDuration.matchedBarCount(
                                effOut, effIn, mult, leadEvents, followEvents);
                        // 26B131 BeatMatchedHipHop/Pop (0x2b5eb7978): require scaledInBars / outBars >= 0.75
                        if (family == StrategyFamily.BEAT_MATCHED_HIPHOP
                                || family == StrategyFamily.BEAT_MATCHED_POP) {
                            long outBars = effOut.lastIndex() - effOut.firstIndex();
                            if (outBars <= 0 || (double) matchedBars / outBars < 0.75) continue;
                        } else if (matchedBars < Math.min(bars, 4)) {
                            continue;
                        }

                        var scaledIn = followBoundaries.scaledCandidate(mult, effIn, followEvents);
                        if (scaledIn == null) scaledIn = effIn;

                        double score = scoreStyle27(styleId, effOut, effIn, scaledIn,
                                followEvents, leadVocals, followVocals, tonalityTag,
                                loudnessMap, loudnessCount, vocalMap, vocalCount);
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
        int outBars = outDownbeats.size() - 1;
        int inBars = inDownbeats.size() - 1;
        int relationship = candidate.relationship();
        if (relationship < 0 || relationship > 2) return null;
        int scaledInBars = relationship == 0 ? inBars / 2 : relationship == 2 ? inBars * 2 : inBars;
        // DefaultSteppedTransitionScheduler 0x2b5e7eb7c checks scaled incoming / outgoing.
        if (outBars <= 0 || (double) scaledInBars / outBars < 0.0001 || scaledInBars > outBars) return null;
        var outRamps = resolveLane(style, true, out);
        var inRamps = resolveLane(style, false, in);
        var schedule = TahoeStepSchedule.alignedBeatSchedule27(candidate, outRamps, inRamps, outDownbeats,
                inDownbeats, outgoingPrevious, incomingPrevious);
        return schedule == null ? null : new Result(family, style.id(), score, candidate, outRamps, inRamps, schedule);
    }

    private static List<TahoeStyleCatalog27.ResolvedRamp> resolveLane(
            TahoeStyleCatalog27.StyleDef style, boolean outgoing, TahoeDuration.Candidate region) {
        // 26B131 eae75c rounds region tempo to a half BPM. Hip-Hop Delay
        // (eb87dc) uses half tempo above 120 BPM for dynamic_beat_length.
        double beatCount = region.lastBeat() - region.firstBeat();
        double bpm = Math.rint(120.0 * beatCount / (region.end() - region.start())) * 0.5;
        double delayBeat = 60.0 / (bpm > 120.0 ? bpm * 0.5 : bpm);
        return TahoeStyleCatalog27.resolveLaneRamps(style, outgoing, region.start(), region.end(), bpm, delayBeat);
    }

    private static double scoreStyle27(
            int styleId,
            TahoeDuration.Candidate outgoing,
            TahoeDuration.Candidate incoming,
            TahoeDuration.Candidate scaledIncoming,
            List<TahoeFlexEvent> followEvents,
            List<TahoeClassificationOverlap.VocalRegion> leadVocals,
            List<TahoeClassificationOverlap.VocalRegion> followVocals,
            int tonalityTag,
            ByteBuffer loudnessMap,
            int loudnessCount,
            ByteBuffer vocalMap,
            int vocalCount) {
        if (styleId == 17 || styleId == 19) {
            // Dance factor extraction is still open. Preserve its existing scoring.
            double vocalPenalty = computeVocalPenalty(outgoing, incoming, leadVocals, followVocals);
            double lateBias = Math.max(0.0, outgoing.end() - scaledIncoming.end()) / 60.0;
            double keyBonus = tonalityTag >= 0 ? 1.15 : 0.85;
                return styleId == 17 ? (75.0 + lateBias * 2.0) * vocalPenalty * keyBonus
                        : (17.0 + lateBias * 2.0) * vocalPenalty;
        }
        // 26B131 smart_40m.log L3777-L3785: Style 9 (BM - Filter expansion) requires
        // compatible tonalities; incompatible or unavailable tonality scores 0.0.
        if (styleId == 9 && tonalityTag <= 0) {
            return 0.0;
        }
        // Map sampling uses the existing native projections pending confirmation of
        // the 26B131 factor-specific sampling and vocal compatibility checks.
        int event = (int) incoming.firstBeat() - 4;
        boolean leadingVocals = vocalCount > 0 && event >= 0 && followEvents.get(event).scale() != 0
                && TahoeDuration.leadingVocals(vocalMap, vocalCount, followEvents.get(event).time());
        double ratio = loudnessCount == 0 ? Double.NaN
                : TahoeDuration.trailingLoudnessRatio(loudnessMap, loudnessCount,
                        followVocals != null && !followVocals.isEmpty(), incoming.start(), incoming.end());
        double base = styleId == 9 ? 50.0 : styleId == 8 || styleId == 12 ? 20.0 : 100.0;
        return combineScore(base, leadingVocals, ratio, outgoing.end() - incoming.end());
    }

    static double combineScore(double base, boolean leadingVocals, double loudnessRatio,
                               double endpointDifference) {
        double product = base * (leadingVocals ? 0.75 : 1.0)
                * (Double.isFinite(loudnessRatio) ? loudnessRatio : 1.0);
        return product > 0.0 ? product + 0.001 * endpointDifference : product;
    }

    private static double computeVocalPenalty(
            TahoeDuration.Candidate outgoing,
            TahoeDuration.Candidate incoming,
            List<TahoeClassificationOverlap.VocalRegion> leadVocals,
            List<TahoeClassificationOverlap.VocalRegion> followVocals) {
        double outOverlap = vocalOverlapFraction(outgoing.start(), outgoing.end(), leadVocals);
        double inOverlap = vocalOverlapFraction(incoming.start(), incoming.end(), followVocals);
        double clash = outOverlap * inOverlap;
        return Math.max(0.15, 1.0 - clash * 0.85 - inOverlap * 0.25);
    }

    private static double vocalOverlapFraction(
            double start, double end, List<TahoeClassificationOverlap.VocalRegion> vocals) {
        if (vocals == null || vocals.isEmpty() || end <= start) return 0.0;
        double span = end - start;
        double covered = 0.0;
        for (var v : vocals) {
            double lo = Math.max(start, v.start());
            double hi = Math.min(end, v.end());
            if (hi > lo) covered += (hi - lo);
        }
        return Math.min(1.0, covered / span);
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

    private static TahoeDuration.Candidate barRange(long start, long end, List<TahoeFlexEvent.Downbeat> downbeats) {
        if (start < 0 || end <= start || end >= downbeats.size()) return null;
        var first = downbeats.get((int) start);
        var last = downbeats.get((int) end);
        return new TahoeDuration.Candidate(first.eventOrdinal(), first.time(), first.nonShortOrdinal(),
                last.eventOrdinal(), last.time(), last.nonShortOrdinal());
    }

    static boolean fitsPlacement(TahoeDuration.Candidate outgoing, TahoeDuration.Candidate incoming,
                                 double minOutgoingStart, double leadDuration, double followDuration) {
        var outBounds = TahoeSongTimingBounds.fromPlanningDuration(leadDuration);
        var inBounds = TahoeSongTimingBounds.fromPlanningDuration(followDuration);
        return outgoing.start() >= Math.max(minOutgoingStart, outBounds.minimumOutgoingStart())
                && outgoing.end() >= outBounds.minimumOutgoingEnd()
                && outgoing.end() <= leadDuration
                && incoming.start() >= 0.0
                && incoming.end() <= Math.min(followDuration, inBounds.maximumIncomingEnd());
    }

    /** 0x2B5EC765C, 0x2B5EC892C: rank by score and draw from truncated millipoints. */
    static Result selectWeighted(long seed, List<Result> results) {
        var ordered = results.stream()
                .filter(result -> result.schedule() != null
                        && Double.isFinite(result.score()) && result.score() > 0.0)
                .sorted(Comparator.comparingDouble(Result::score).reversed()).toList();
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
