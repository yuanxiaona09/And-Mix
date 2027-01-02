package dev.amautomix.diagnostics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/** Host verification for the macOS 27.2.1 (26B131) dual-core catalog, planner,
 *  DSP graph (AUDelay / AURemixFX / AUReverb / Filters), and 3-way settings model. */
public final class Core27Check {
    public static void main(String[] args) {
        if (args.length > 0 && args[0] != null && !args[0].isEmpty()) {
            System.load(args[0]);
        }
        verifyCatalog27();
        verifyLastSectionGrid();
        verifyApplePhraseSectionSnapping();
        verifySelectorAndScoring27();
        verifyPartialRateSchedules();
        verifyScheduleBeforeDraw();
        verifyGenreTablesAndDjb2();
        verifyFrozenDspRecipeAndGain();
        verifyDsp27Nodes();
        verifyDsp27Routing();
        verifyRemixFilterType2AndTapeDelayDamping();
        verifyAuxReverb16Line();
        verifyDsp27ResetAndRepeater();
        verifyRepeaterMix();
        verifyStyle18RepeaterFilteredByFilterA();
        verifyPlacementTimingBounds();
        verifyDance26B131Scoring();
        verifyP1P2ReverbAndRepeaterWrap();
        verifyDsp27BeatClock();
        verifyVariableTempoRepeaterAlignment();
        verifySettingsModes();
        if (args.length > 0) {
            verifyEndToEndPlanBeatMatched();
            verifyWave1Core27Regressions();
            verifyWave2Core27Regressions();
        }
        System.out.println("PASS: Core 27 partial rate windows, unequal bars, schedule-before-draw, frozen gain ownership, DSP beat clock, and settings");
    }

    private static void verifyCatalog27() {
        var styles = TahoeStyleCatalog27.allStyles();
        if (styles.size() != 24) {
            throw new AssertionError("Expected 24 styles in transition_styles_27.json, got " + styles.size());
        }
        int[] required = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 22, 33, 44};
        for (int id : required) {
            if (!styles.containsKey(id)) {
                throw new AssertionError("Missing 27.2.1 style id=" + id);
            }
        }
        // 27.2.1 (26B131) updated Style 17 Dance - Repeater from 18 bars (26A428) to 16 bars.
        var s17 = TahoeStyleCatalog27.byId(17);
        if (s17.durationBars() == null || s17.durationBars() != 16) {
            throw new AssertionError("Expected 27.2.1 style 17 duration=16, got " + s17.durationBars());
        }
        if (!s17.usesInstruction(true, "REMIX_FX")) {
            throw new AssertionError("Style 17 must use REMIX_FX on outgoing lane");
        }
        var s15 = TahoeStyleCatalog27.byId(15);
        if (!s15.usesInstruction(true, "AUX_DELAY")) {
            throw new AssertionError("Style 15 must use AUX_DELAY on outgoing lane");
        }
        // Verify dynamic parameter resolution (bpm / beat_length / dynamic_beat_length).
        var ramps15 = TahoeStyleCatalog27.resolveLaneRamps(s15, true, 100.0, 108.0, 120.0, 0.5);
        double delaySec = TahoeStyleCatalog27.evaluateParameter(ramps15, "fx_delay_delay_time", 105.0, -1.0);
        if (Math.abs(delaySec - 0.5) > 1e-6) {
            throw new AssertionError("Expected resolved delay time 0.5s, got " + delaySec);
        }
    }

    private static void verifyLastSectionGrid() {
        // Synthetic track on phase 2 (sections at bar 2, 10, 90, 98).
        var events = new ArrayList<TahoeFlexEvent>();
        for (int bar = 0; bar <= 100; bar++) {
            double barSec = 0.94 + bar * 1.875;
            int scale = (bar == 2 || bar == 10 || bar == 90 || bar == 98) ? 3 : 1;
            events.add(new TahoeFlexEvent(barSec, scale, 0.9));
            for (int beat = 1; beat < 4; beat++) {
                events.add(new TahoeFlexEvent(barSec + beat * (1.875 / 4.0), 0, 0.5));
            }
        }
        var phrase = TahoeFlexEvent.firstPhraseDownbeat(TahoeFlexEvent.downbeats(events));
        if (phrase == null || phrase.nonShortOrdinal() != 2) {
            throw new AssertionError("Expected firstPhraseDownbeat at bar 2");
        }
        var cands = TahoePlanner27.outgoingCandidatesLastSection(events, 190.313, 16);
        boolean foundBar98 = false;
        for (var c : cands) {
            if (c.lastIndex() == 98) { foundBar98 = true; break; }
            if ((c.lastIndex() & 3) != 2) {
                throw new AssertionError("Expected all lastSection candidates on phase 2, got bar " + c.lastIndex());
            }
        }
        if (!foundBar98) {
            throw new AssertionError("lastSection outgoing grid must include bar 98");
        }
    }

    private static void verifyApplePhraseSectionSnapping() {
        // Real Harumeku (1685653199) raw scale=3 bars: [0, 9, 19, 27, 35, 43, 51, 60, 68, 76, 84, 91]
        // Expected Apple snapped sections: [3, 11, 19, 27, 35, 43, 51, 59, 67, 75, 83, 91]
        var rawSecBars = Set.of(0, 9, 19, 27, 35, 43, 51, 60, 68, 76, 84, 91);
        var events = new ArrayList<TahoeFlexEvent>();
        for (int bar = 0; bar <= 92; bar++) {
            double barSec = bar == 0 ? 0.48 : 0.50 + bar * 2.0;
            int scale = rawSecBars.contains(bar) ? 3 : 1;
            events.add(new TahoeFlexEvent(barSec, scale, 0.9));
            for (int beat = 1; beat < 4; beat++) {
                events.add(new TahoeFlexEvent(barSec + beat * 0.5, 0, 0.5));
            }
        }
        var dbs = TahoeFlexEvent.downbeats(events);
        var snapped = new ArrayList<Integer>();
        for (var db : dbs) {
            if (db.sectionBoundary()) snapped.add(db.nonShortOrdinal());
        }
        var expected = List.of(3, 11, 19, 27, 35, 43, 51, 59, 67, 75, 83, 91);
        if (!snapped.equals(expected)) {
            throw new AssertionError("Harumeku snapped sections mismatch: expected=" + expected + " actual=" + snapped);
        }
        // First surviving incoming end downbeat (>= 16? bar 3 < 16 discarded -> bar 11 at 22.5s!)
        var inCands = TahoePlanner27.incomingCandidates(events, 185.5, 16, 16);
        if (inCands.isEmpty() || inCands.get(0).lastIndex() != 11) {
            throw new AssertionError("Expected Harumeku first incoming end at bar 11 (22.5s), got " + inCands);
        }
    }

    private static void verifySelectorAndScoring27() {
        // Multiplicative score + 0.001 * endpointDiff (26B131 sub_2B5EA7EC0)
        double s9 = TahoePlanner27.combineScore(50.0, false, 1.0394692, 165.94);
        if (Math.abs(s9 - 52.139400) > 1e-4) {
            throw new AssertionError("Expected S9 score ~52.139400, got " + s9);
        }
        double s8 = TahoePlanner27.combineScore(20.0, false, 1.0394692, 165.94);
        if (Math.abs(s8 - 20.955324) > 1e-4) {
            throw new AssertionError("Expected S8 score ~20.955324, got " + s8);
        }
        // Verify Apple 25G83/26B131 ease-in-0.5 / ease-out-0.5 curves (0x27ed156d4 / 0x27ed156dc)
        if (Math.abs(TahoeStyleCatalog27.Curve.EASE_OUT_05.apply(0.25) - 0.5) > 1e-9) {
            throw new AssertionError("EASE_OUT_05(0.25) must equal sqrt(0.25)=0.5");
        }
        if (Math.abs(TahoeStyleCatalog27.Curve.EASE_IN_05.apply(0.75) - 0.5) > 1e-9) {
            throw new AssertionError("EASE_IN_05(0.75) must equal 1-sqrt(0.25)=0.5");
        }
        // Deterministic integer-millipoint weighted selector with 26B131 0x2b5efb8e0 DJB2(outMs+inMs)
        // Verified 6/6 against real macOS 27 smart_40m.log!
        var fixtureLane = new TahoeDuration.ScheduleLane(List.of(
                new TahoeDuration.ScheduleStep(0, 1, 0, 1, 0, 1)));
        var fixtureSchedule = new TahoeDuration.ScheduleProbe(0, fixtureLane, fixtureLane);
        var r8 = new TahoePlanner27.Result(TahoePlanner27.StrategyFamily.BEAT_MATCHED_FILTERED, 8, 20.955324, null, List.of(), List.of(), fixtureSchedule);
        var r9 = new TahoePlanner27.Result(TahoePlanner27.StrategyFamily.BEAT_MATCHED_FILTERED, 9, 52.139400, null, List.of(), List.of(), fixtureSchedule);
        if (TahoePlanner27.selectWeighted(TahoePlanner27.pairSelectorSeed(190.313, 185.500), List.of(r8, r9)).styleId() != 8) {
            throw new AssertionError("Skydive->Harumeku (190313+185500) must deterministically pick Style 8");
        }
        var fc15 = new TahoePlanner27.Result(TahoePlanner27.StrategyFamily.BEAT_MATCHED_HIPHOP, 15, 64.772853, null, List.of(), List.of(), fixtureSchedule);
        var fc18 = new TahoePlanner27.Result(TahoePlanner27.StrategyFamily.BEAT_MATCHED_HIPHOP, 18, 64.772443, null, List.of(), List.of(), fixtureSchedule);
        var fc12 = new TahoePlanner27.Result(TahoePlanner27.StrategyFamily.BEAT_MATCHED_FILTERED, 12, 19.265715, null, List.of(), List.of(), fixtureSchedule);
        long fcSeed = TahoePlanner27.pairSelectorSeed(173.948, 246.587);
        if (TahoePlanner27.selectWeighted(fcSeed, List.of(fc15, fc18, fc12)).styleId() != 12) {
            throw new AssertionError("First Class->Glamorous full pool must deterministically pick Style 12");
        }
        if (TahoePlanner27.selectWeighted(fcSeed, List.of(fc15, fc18)).styleId() != 18) {
            throw new AssertionError("First Class->Glamorous post-seek pool must deterministically pick Style 18");
        }
        var st16 = new TahoePlanner27.Result(TahoePlanner27.StrategyFamily.BEAT_MATCHED_POP, 16, 94.484258, null, List.of(), List.of(), fixtureSchedule);
        var st20 = new TahoePlanner27.Result(TahoePlanner27.StrategyFamily.BEAT_MATCHED_POP, 20, 94.481738, null, List.of(), List.of(), fixtureSchedule);
        if (TahoePlanner27.selectWeighted(TahoePlanner27.pairSelectorSeed(231.000, 231.000), List.of(st16, st20)).styleId() != 20) {
            throw new AssertionError("Style TV->Style must deterministically pick Style 20");
        }
        var cs20 = new TahoePlanner27.Result(TahoePlanner27.StrategyFamily.BEAT_MATCHED_POP, 20, 59.448935, null, List.of(), List.of(), fixtureSchedule);
        var cs16 = new TahoePlanner27.Result(TahoePlanner27.StrategyFamily.BEAT_MATCHED_POP, 16, 59.440785, null, List.of(), List.of(), fixtureSchedule);
        if (TahoePlanner27.selectWeighted(TahoePlanner27.pairSelectorSeed(178.426, 233.713), List.of(cs20, cs16)).styleId() != 20) {
            throw new AssertionError("Cruel Summer->Shape of You must deterministically pick Style 20");
        }
        // Style 12 oneToTwo (relationship 0): 16-bar outgoing -> 32-bar incoming
        var followEvents = new ArrayList<TahoeFlexEvent>();
        for (int bar = 0; bar <= 64; bar++) {
            followEvents.add(new TahoeFlexEvent(0.24 + bar * 1.411875, bar % 8 == 0 ? 3 : 1, 0.9));
        }
        var followDbs = TahoeFlexEvent.downbeats(followEvents);
        var out16 = new TahoeDuration.Candidate(0, 136.99, 64, 64, 170.97, 80);
        var in16 = new TahoeDuration.Candidate(0, 0.24, 0, 16, 22.83, 16);
        var s12In = TahoePlanner27.styleTwelveIncoming(out16, in16, 0, followDbs);
        if (s12In == null || (s12In.lastIndex() - s12In.firstIndex()) != 32) {
            throw new AssertionError("Expected 32-bar Style 12 incoming under oneToTwo, got " + s12In);
        }
    }

    private static void verifyGenreTablesAndDjb2() {
        if (TahoePlanner27.FILTERED_ALLOWED.size() != 52 || TahoePlanner27.FILTERED_DENIED.size() != 89) {
            throw new AssertionError("Unexpected 26B131 filtered genre table sizes");
        }
        if (!TahoePlanner27.matchesAllowedDenied(Set.of(17), Set.of(17), TahoePlanner27.DANCE_ALLOWED, null)) {
            throw new AssertionError("Dance genre 17 must match DANCE_ALLOWED");
        }
        if (!TahoePlanner27.matchesAllowedDenied(Set.of(18), Set.of(15), TahoePlanner27.HIPHOP_ALLOWED, null)) {
            throw new AssertionError("HipHop/R&B genres 18/15 must match HIPHOP_ALLOWED");
        }
        if (!TahoePlanner27.matchesAllowedDenied(Set.of(14), Set.of(14), TahoePlanner27.POP_ALLOWED, null)) {
            throw new AssertionError("Pop genre 14 must match POP_ALLOWED");
        }
        if (TahoePlanner27.matchesAllowedDenied(Set.of(5), Set.of(14),
                TahoePlanner27.FILTERED_ALLOWED, TahoePlanner27.FILTERED_DENIED)) {
            throw new AssertionError("Classical genre 5 must be denied by FILTERED_DENIED");
        }
        long h1 = TahoePlanner27.djb2Hash("1713393675:1685653199");
        long h2 = TahoePlanner27.djb2Hash("1713393675:1685653199");
        if (h1 != h2 || h1 == 5381L) {
            throw new AssertionError("DJB2 hash must be deterministic and non-trivial");
        }
        // These durations are exactly representable and give 62.5 and 187.5 ms.
        if (TahoePlanner27.pairSelectorSeed(0.0625, 0.1875) != TahoePlanner27.djb2Hash("62188")
                || TahoePlanner27.pairSelectorSeed(0.1875, 0.0625) != TahoePlanner27.djb2Hash("18862")) {
            throw new AssertionError("Selector duration ties must round to even before hashing");
        }
    }

    private static void verifyFrozenDspRecipeAndGain() {
        var first = frozenStyle18(1, 2, 100.0, 10.0);
        var second = frozenStyle18(3, 4, 150.0, 20.0);
        var style = TahoeStyleCatalog27.byId(18);
        if (!first.dspRecipe27().ramps(0).equals(TahoeStyleCatalog27.resolveLaneRamps(
                    style, true, 100.0, 108.0, 120.0, 0.5))
                || !first.dspRecipe27().ramps(1).equals(TahoeStyleCatalog27.resolveLaneRamps(
                    style, false, 10.0, 18.0, 120.0, 0.5))
                || first.dspRecipe27().ramps(0).equals(second.dspRecipe27().ramps(0))
                || first.dspRecipe27().ramps(1).equals(second.dspRecipe27().ramps(1))) {
            throw new AssertionError("Same-style transitions must retain their own resolved lane ramps");
        }
        for (var plan : List.of(first, second)) {
            for (int lane = 0; lane < 2; lane++) {
                if (TahoeNativeWindowBridge.gain(plan, lane, 0.5, false, true) != 1f
                        || TahoeNativeWindowBridge.gain(plan, lane, 0.5, false, false) != 0.5f) {
                    throw new AssertionError("An armed Core 27 lane must take over its own host gain");
                }
            }
        }
        var legacy = new TahoeTransitionPlan(first.algorithm(), 8, first.lead(), first.follow(),
                first.regions(), first.endpoints(), List.of(), List.of(), first.gains(),
                List.of(), List.of(), null, null, first.pivot(), first.offset());
        if (TahoeNativeWindowBridge.gain(legacy, 1, 0.5, false, true) != 0.5f) {
            throw new AssertionError("A plan without a Core 27 recipe must keep legacy host gain");
        }
    }

    private static TahoeTransitionPlan frozenStyle18(int lead, int follow, double outStart, double inStart) {
        var style = TahoeStyleCatalog27.byId(18);
        var outRamps = new ArrayList<>(TahoeStyleCatalog27.resolveLaneRamps(
                style, true, outStart, outStart + 8, 120.0, 0.5));
        var inRamps = TahoeStyleCatalog27.resolveLaneRamps(style, false, inStart, inStart + 8, 120.0, 0.5);
        var outgoing = new TahoeDuration.ScheduleLane(List.of(
                new TahoeDuration.ScheduleStep(outStart, outStart + 8, 0, 8, 0, 8)));
        var incoming = new TahoeDuration.ScheduleLane(List.of(
                new TahoeDuration.ScheduleStep(inStart, inStart + 8, 0, 8, 0, 8)));
        var gains = List.of(
                new TahoeDuration.StyleEightGain(0, List.of(new TahoeDuration.GainRamp(0, 1, 1f, 0f))),
                new TahoeDuration.StyleEightGain(1, List.of(new TahoeDuration.GainRamp(0, 1, 0f, 1f))));
        var beat = new TahoeBeatMatchedPlan(18, lead, follow, Math.round(outStart * 1_000_000),
                Math.round(inStart * 1_000_000), Math.round((inStart + 8) * 1_000_000),
                outgoing, incoming, gains, List.of());
        var plan = TahoeTransitionPlan.beat(beat, null, null, new TahoeTransitionPlan.DspRecipe27(outRamps, inRamps));
        outRamps.clear();
        return plan;
    }

    private static void verifyPartialRateSchedules() {
        var lead = synthTrack(4, 150.0, new int[]{0});
        var follow = synthTrack(5, 120.0, new int[]{0});
        var previous = new TahoeSmartClockPlan.PlaybackEndState(0.25, 1.25);
        for (int style : new int[]{15, 16}) {
            var family = style == 15 ? TahoePlanner27.StrategyFamily.BEAT_MATCHED_HIPHOP
                    : TahoePlanner27.StrategyFamily.BEAT_MATCHED_POP;
            double fraction = style == 15 ? 0.75 : 0.5;
            for (int inBars : new int[]{3, 4}) {
                var out = testBarRange(lead, 4);
                var in = testBarRange(follow, inBars);
                var result = TahoePlanner27.scheduleRecipe(family, TahoeStyleCatalog27.byId(style), 100,
                        new TahoeBeatCandidate(0, 0, 1, out, in, in), lead, follow, previous, null);
                if (result == null) throw new AssertionError("Missing 26B131 aligned Style " + style);
                var outgoing = result.schedule().outgoing();
                var incoming = result.schedule().incoming();
                double outSpan = out.end() - out.start();
                double inSpan = in.end() - in.start();
                // 26B131 0x2b5e7d3bc/160/1ac/334: beat-locked rate = (outSpan/inSpan) * (inBeats/outBeats) = 0.80
                double scaleRatio = (double) inBars / 4.0;
                double outEndRate = (outSpan / inSpan) * scaleRatio;
                double inStartRate = 1.0 / outEndRate;
                checkClose(0.80, outEndRate, "beat-locked outEndRate");
                checkClose(1.25, inStartRate, "beat-locked inStartRate");
                double outRampTime = fraction * outSpan * Math.log(outEndRate) / (outEndRate - 1.0);
                double outEndTime = outRampTime + (1.0 - fraction) * outSpan / outEndRate;
                double inRampTime = fraction * inSpan * Math.log(inStartRate) / (inStartRate - 1.0);
                double inDur = inRampTime + (1.0 - fraction) * inSpan;
                double inOffset = Math.max(0.0, outEndTime - inDur);
                checkClose(outRampTime, outgoing.transitionTimeAtSongTime(out.start() + fraction * outSpan), "outgoing rate endpoint");
                checkClose(outEndTime, outgoing.transitionTimeAtSongTime(out.end()), "outgoing end");
                checkClose(inOffset, incoming.transitionStart(), "incoming right-aligned start");
                checkClose(inOffset + inRampTime, incoming.transitionTimeAtSongTime(in.start() + fraction * inSpan), "incoming rate endpoint");
                checkClose(outEndTime, incoming.transitionTimeAtSongTime(in.end()), "incoming shared end");
                for (var step : outgoing.stepValues()) {
                    if (step.transitionStart() >= outRampTime - 1e-9) checkClose(outEndRate, step.rate(), "held outgoing rate");
                }
                for (var step : incoming.stepValues()) {
                    if (step.transitionStart() >= inOffset + inRampTime - 1e-9) checkClose(1.0, step.rate(), "held incoming unity");
                }
                var beat = new TahoeBeatMatchedPlan(style, 1, 2, 500000, 500000,
                        Math.round(in.end() * 1_000_000), outgoing, incoming, List.of(), List.of());
                var plan = TahoeTransitionPlan.beat(beat, null, null,
                        new TahoeTransitionPlan.DspRecipe27(result.outgoingRamps(), result.incomingRamps()));
                checkClose(out.start() + 1 + outEndTime, plan.outgoingEndState().stretchedSong(), "chained stretched end");
                if (style == 15) verifyDynamicDelay(plan.dspRecipe27().outgoingRamps());
            }
        }
        // C27-01: same-tempo 120->120 BPM 4:3 must stay at unity rate 1.0 and right-align incoming to [2.0, 8.0].
        var same120 = synthTrack(5, 120.0, new int[]{0});
        var sameRes = TahoePlanner27.scheduleRecipe(TahoePlanner27.StrategyFamily.BEAT_MATCHED_POP,
                TahoeStyleCatalog27.byId(16), 100,
                new TahoeBeatCandidate(0, 0, 1, testBarRange(same120, 4), testBarRange(same120, 3), testBarRange(same120, 3)),
                same120, same120, null, null);
        if (sameRes == null) throw new AssertionError("120->120 4:3 must schedule");
        checkClose(0.0, sameRes.schedule().outgoing().transitionStart(), "120->120 4:3 out start");
        checkClose(8.0, sameRes.schedule().outgoing().transitionTimeAtSongTime(sameRes.schedule().outgoing().songEnd()), "120->120 4:3 out end");
        checkClose(2.0, sameRes.schedule().incoming().transitionStart(), "120->120 4:3 in right-aligned start");
        checkClose(8.0, sameRes.schedule().incoming().transitionTimeAtSongTime(sameRes.schedule().incoming().songEnd()), "120->120 4:3 in end");
        for (var step : sameRes.schedule().outgoing().stepValues()) checkClose(1.0, step.rate(), "120->120 4:3 out unity");
        for (var step : sameRes.schedule().incoming().stepValues()) checkClose(1.0, step.rate(), "120->120 4:3 in unity");
    }

    private static TahoeDuration.Candidate testBarRange(List<TahoeFlexEvent> events, int bars) {
        return new TahoeDuration.Candidate(0, events.get(0).time(), 0,
                bars * 4, events.get(bars * 4).time(), bars);
    }

    private static void checkClose(double expected, double actual, String label) {
        if (!(Math.abs(expected - actual) < 1e-8)) {
            throw new AssertionError(label + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void verifyDynamicDelay(List<TahoeStyleCatalog27.ResolvedRamp> ramps) {
        var delay = ramps.stream().filter(r -> "fx_delay_delay_time".equals(r.parameterId()))
                .findFirst().orElseThrow();
        // Style 15 at 150 BPM uses a 75 BPM delay beat, or 0.8 seconds.
        checkClose(0.8, delay.startValue(), "resolved dynamic beat length");
        var dsp = new TahoeDsp27(8000, List.of(delay,
                constant("AUX_DELAY", "fx_delay_dry_wet", 100),
                constant("FX_MIXER", "fx_mixer_dry", 0),
                constant("FX_MIXER", "fx_mixer_wet", 1)));
        var pcm = new float[2 * 6401];
        pcm[0] = 1;
        dsp.processStereo(pcm, 0, 6401, delay.startSec(), 1.0);
        if (pcm[2 * 6399] != 0 || pcm[2 * 6400] <= 0) {
            throw new AssertionError("Style 15 DSP delay must read the resolved 0.8s tap");
        }
    }

    private static void verifyScheduleBeforeDraw() {
        var events = synthTrack(5, 120.0, new int[]{0});
        var lead = testBarRange(events, 4);
        var shortFollow = testBarRange(events, 3);
        var longFollow = testBarRange(events, 5);
        var pop = TahoePlanner27.StrategyFamily.BEAT_MATCHED_POP;
        var valid = new TahoeBeatCandidate(0, 0, 1, lead, shortFollow, shortFollow);
        var invalid = new TahoeBeatCandidate(0, 1, 1, lead, longFollow, longFollow);
        var winner = TahoePlanner27.scheduleRecipe(pop, TahoeStyleCatalog27.byId(16), 100, valid,
                events, events, null, null);
        var rejected = TahoePlanner27.scheduleRecipe(pop, TahoeStyleCatalog27.byId(20), 110, invalid,
                events, events, null, null);
        if (winner == null || rejected != null) throw new AssertionError("Expected 4:3 to pass and 4:5 to fail");
        var unscheduled = new TahoePlanner27.Result(pop, 20, 110, invalid, List.of(), List.of(), null);
        // Seed zero would draw the highest-scoring candidate if it had a schedule.
        if (TahoePlanner27.selectWeighted(0, List.of(unscheduled, winner)) != winner
                || TahoePlanner27.selectWeighted(0, List.of(unscheduled)) != null) {
            throw new AssertionError("A schedule failure must exclude its score from the draw");
        }
    }

    private static void verifyDsp27BeatClock() {
        double[] nativeLfoBeats = {64, 32, 16, 8, 4, 2, 4.0 / 3, 1,
                2.0 / 3, 0.5, 1.0 / 3, 0.25, 1.0 / 6, 0.125, 1.0 / 12, 0.0625};
        for (int index = 0; index < nativeLfoBeats.length; index++) {
            checkClose(nativeLfoBeats[index], TahoeDsp27.lfoPeriodBeats(index), "LFO beats at slot " + index);
        }
        double[] firstTapeDelayBeats = {4, 3, 8.0 / 3};
        for (int index = 0; index < 24; index++) {
            checkClose(firstTapeDelayBeats[index % 3] / (1 << (index / 3)),
                    TahoeDsp27.tapeDelayBeats(index), "TapeDelay beats at slot " + index);
        }

        var style = TahoeStyleCatalog27.byId(18);
        var recipe = TahoeStyleCatalog27.resolveLaneRamps(style, true, 10.0, 18.0, 120.0, 0.5);
        var sync = recipe.stream().filter(r -> "remixfx_lfo_phase_sync".equals(r.parameterId()))
                .findFirst().orElseThrow();
        var gateControls = List.of(
                remixConstant("gater_on", 1), remixConstant("gater_depth", 1),
                remixConstant("gater_rate", 7), remixConstant("gater_noise_level", 0));
        var synced = new ArrayList<>(gateControls);
        synced.add(sync);
        var curve = TahoeStyleCatalog27.Curve.LINEAR;
        synced.add(new TahoeStyleCatalog27.ResolvedRamp("REMIX_FX", "remixfx_lfo_phase_sync",
                10.875, 10.875, 1, 0, curve));
        synced.add(new TahoeStyleCatalog27.ResolvedRamp("REMIX_FX", "remixfx_lfo_phase_sync",
                11.375, 11.375, 0, 0.25, curve));
        int sampleRate = 8000;
        var dsp = new TahoeDsp27(sampleRate, synced);
        var pcmAt2x = new float[2 * 6001];
        Arrays.fill(pcmAt2x, 1f);
        dsp.processStereo(pcmAt2x, 0, 6001, 9.875, 2.0);
        var reference = new float[2 * 4000];
        Arrays.fill(reference, 1f);
        new TahoeDsp27(sampleRate, gateControls).processStereo(reference, 0, 4000, 0.0, 1.0);
        var gateControls240 = new ArrayList<>(gateControls);
        gateControls240.add(remixConstant("beats_per_minute", 240.0));
        var referenceAt240 = new float[2 * 4000];
        Arrays.fill(referenceAt240, 1f);
        new TahoeDsp27(sampleRate, gateControls240).processStereo(referenceAt240, 0, 4000, 0.0, 1.0);
        // The first sync is on frame 500, between sub-block boundaries.
        // At 2.0x post-TimePitch rateScale, effective BPM is 240 (2000 frames/beat).
        for (int frame = 0; frame < 4000; frame++) {
            checkClose(referenceAt240[frame * 2], pcmAt2x[(frame + 500) * 2], "LFO follows tempo-scaled rendered frames");
        }
        checkClose(referenceAt240[499 * 2], pcmAt2x[499 * 2], "LFO preroll");
        // At 2x, the zero write is at frame 4000 and the next positive write at 6000.
        checkClose(referenceAt240[3500 * 2], pcmAt2x[4000 * 2], "Falling edge must preserve phase");
        checkClose(referenceAt240[1499 * 2], pcmAt2x[5999 * 2], "LFO continues after falling edge");
        checkClose(referenceAt240[0], pcmAt2x[6000 * 2], "LFO resets at second rising edge");
        checkClose(0.5, reference[0], "Gater pulse midpoint");
        checkClose(1, reference[1000 * 2], "Gater one-beat positive peak");
        checkClose(0, reference[3000 * 2], "Gater one-beat negative peak");
        checkClose(0, gaterNoise(0), "Gater noise at zero level");
        checkClose(gaterNoise(1) * Math.pow(10.0, -1.5), gaterNoise(0.5), "Gater noise gain");

        var echo1x = new TahoeDsp27(8000, List.of(sync, remixConstant("delay_on", 1),
                remixConstant("delay_level", 1)));
        float[] pcm1x = new float[2 * 1501];
        pcm1x[0] = 1;
        echo1x.processStereo(pcm1x, 0, 1501, 10, 1.0);
        if (pcm1x[2 * 1499] != 0 || Math.abs(pcm1x[2 * 1500] - 1.4142135f) > 1e-4f) {
            throw new AssertionError("Default TapeDelay tap at 1x must occupy 0.375 beats (1500 rendered frames) with sqrt(2) scaling");
        }
        var echo2x = new TahoeDsp27(8000, List.of(sync, remixConstant("delay_on", 1),
                remixConstant("delay_level", 1)));
        float[] pcm2x = new float[2 * 751];
        pcm2x[0] = 1;
        echo2x.processStereo(pcm2x, 0, 751, 10, 2.0);
        if (pcm2x[2 * 749] != 0 || Math.abs(pcm2x[2 * 750] - 1.4142135f) > 1e-4f) {
            throw new AssertionError("Default TapeDelay tap at 2x must occupy 0.375 beats (750 rendered frames) with sqrt(2) scaling");
        }

        var repeatOn = new TahoeStyleCatalog27.ResolvedRamp("REMIX_FX", "remixfx_repeater_on",
                10, 10, 0, 1, TahoeStyleCatalog27.Curve.LINEAR);
        var repeater1x = new TahoeDsp27(8000, List.of(sync, repeatOn, remixConstant("repeater_rate", 6)));
        float[] repeated1x = new float[2 * 501];
        repeated1x[0] = 0.5f;
        repeater1x.processStereo(repeated1x, 0, 501, 10, 1.0);
        if (repeated1x[0] != 0.5f || repeated1x[998] != 0f || Math.abs(repeated1x[1000] - 0.5f) > 1e-3f) {
            throw new AssertionError("Repeater at 1x must capture 500 rendered frames at the selected rate");
        }
        var repeater2x = new TahoeDsp27(8000, List.of(sync, repeatOn, remixConstant("repeater_rate", 6)));
        float[] repeated2x = new float[2 * 501];
        repeated2x[0] = 0.5f;
        repeater2x.processStereo(repeated2x, 0, 501, 10, 2.0);
        double repAlpha = 1.0 - Math.exp(-1.0 / (8000.0 * 0.0087));
        double expectedWet250 = 0.5 * (1.0 - Math.pow(1.0 - repAlpha, 251));
        if (repeated2x[0] != 0.5f || repeated2x[498] != 0f
                || Math.abs(repeated2x[500] - expectedWet250) > 1e-3f
                || repeated2x[998] != 0f || Math.abs(repeated2x[1000] - 0.5f) > 1e-3f) {
            throw new AssertionError("Repeater at 2x must capture 250 rendered frames and repeat at frames 250 and 500: f250="
                    + repeated2x[500] + " expected250=" + expectedWet250 + " f500=" + repeated2x[1000]);
        }
    }

    private static void verifyVariableTempoRepeaterAlignment() {
        var style17 = TahoeStyleCatalog27.byId(17);
        int sampleRate = 48_000;
        int blockSize = 512;
        String[] scenarioNames = {"accelerate 124->128", "decelerate 128->122"};
        double[][] scenarioBpms = {{124.0, 128.0}, {128.0, 122.0}};

        for (int s = 0; s < scenarioNames.length; s++) {
            String name = scenarioNames[s];
            double startBpm = scenarioBpms[s][0];
            double endBpm = scenarioBpms[s][1];
            double beatSec = 60.0 / startBpm;
            int totalBeats = 64; // Style 17 duration = 16 bars
            double spanSec = totalBeats * beatSec;
            var allRamps = TahoeStyleCatalog27.resolveLaneRamps(style17, true, 0.0, spanSec, startBpm, 0.5);
            var ramps = new ArrayList<TahoeStyleCatalog27.ResolvedRamp>();
            for (var r : allRamps) {
                if ("remixfx_beats_per_minute".equals(r.parameterId())
                        || r.parameterId().startsWith("remixfx_repeater_")) {
                    ramps.add(r);
                }
            }
            var dsp = new TahoeDsp27(sampleRate, ramps);

            // Generate stereo signal in rendered playout time while ramping rateScale linearly across 16 bars.
            // Kicks in Bar 8 (beats 32..35) are positive (+1f); beat 36 (Bar 9 Beat 1) is negative (-1f)
            // so any over-capture at the end of Bar 8 leaks as a negative double-kick into Bars 9..15.
            double endRate = endBpm / startBpm;
            int estimatedFrames = (int) Math.ceil((spanSec / Math.min(1.0, endRate)) * sampleRate) + blockSize * 4;
            float[] outLeft = new float[estimatedFrames];
            float[] outRight = new float[estimatedFrames];
            double[] beatPlayoutFrame = new double[totalBeats + 1];
            Arrays.fill(beatPlayoutFrame, Double.NaN);
            float[] pcm = new float[blockSize * 2];

            double songSec = 0.0;
            int playoutFrame = 0;
            int nextBeat = 0;
            while (songSec < spanSec) {
                double progress = Math.max(0.0, Math.min(1.0, songSec / spanSec));
                double blockRate = 1.0 + (endRate - 1.0) * progress;
                double stepSec = blockRate / sampleRate;
                for (int i = 0; i < blockSize; i++) {
                    double frameSong = songSec + i * stepSec;
                    double frameBeat = frameSong / beatSec;
                    while (nextBeat <= totalBeats && frameBeat >= nextBeat) {
                        double frac = stepSec > 0.0 ? (nextBeat * beatSec - (frameSong - stepSec)) / stepSec : 0.0;
                        beatPlayoutFrame[nextBeat] = (playoutFrame + i - 1) + Math.max(0.0, Math.min(1.0, frac));
                        nextBeat++;
                    }
                    double localFrames = (frameSong - Math.floor(frameBeat) * beatSec) / stepSec;
                    int beatIdx = (int) Math.floor(frameBeat);
                    float env = (localFrames >= 0.0 && localFrames <= 6.0)
                            ? (float) Math.max(0.0, 1.0 - Math.abs(localFrames - 3.0) / 3.0)
                            : 0f;
                    float sample = beatIdx == 36 ? -env : env;
                    pcm[2 * i] = sample;
                    pcm[2 * i + 1] = sample;
                }
                dsp.processStereo(pcm, 0, blockSize, songSec, blockRate);
                if (playoutFrame + blockSize > outLeft.length) {
                    int nextLen = Math.max(outLeft.length * 2, playoutFrame + blockSize);
                    outLeft = Arrays.copyOf(outLeft, nextLen);
                    outRight = Arrays.copyOf(outRight, nextLen);
                }
                for (int i = 0; i < blockSize; i++) {
                    outLeft[playoutFrame + i] = pcm[2 * i];
                    outRight[playoutFrame + i] = pcm[2 * i + 1];
                }
                songSec += blockSize * stepSec;
                playoutFrame += blockSize;
            }

            for (int i = 0; i < playoutFrame; i++) {
                if (Math.abs(outLeft[i] - outRight[i]) > 1e-6f) {
                    throw new AssertionError(name + " stereo mismatch at frame " + i
                            + ": L=" + outLeft[i] + " R=" + outRight[i]);
                }
            }

            int bar9Start = (int) (beatPlayoutFrame[36] + 200);
            int bar15End = Math.min((int) (beatPlayoutFrame[60] - 200), playoutFrame - 1);
            float minBar9To15 = 0f;
            for (int i = bar9Start; i <= bar15End; i++) {
                if (outLeft[i] < minBar9To15) minBar9To15 = outLeft[i];
            }
            if (!(minBar9To15 > -0.05f)) {
                throw new AssertionError(name + ": Bar 8 over-captured Bar 9 Beat 1 (minSample=" + minBar9To15 + ")");
            }

            double maxErrorMs = 0.0;
            for (int beat = 36; beat <= 63; beat++) {
                double expectedCenter = beatPlayoutFrame[beat] + 3.0;
                int searchRadius = beat >= 60 ? (int) (sampleRate * 0.04) : (int) (sampleRate * 0.15);
                int lo = Math.max(0, (int) expectedCenter - searchRadius);
                int hi = Math.min(playoutFrame - 1, (int) expectedCenter + searchRadius);
                int bestIdx = lo;
                float bestVal = -1f;
                for (int i = lo; i <= hi; i++) {
                    if (outLeft[i] > bestVal) {
                        bestVal = outLeft[i];
                        bestIdx = i;
                    }
                }
                if (!(bestVal > 0.5f)) {
                    throw new AssertionError(name + " beat " + beat + " missing repeated kick (peak=" + bestVal + ")");
                }
                double errMs = Math.abs(bestIdx - expectedCenter) * 1000.0 / sampleRate;
                if (errMs > maxErrorMs) maxErrorMs = errMs;
                if (errMs > 3.0) {
                    throw new AssertionError(name + " beat " + beat + " drifted by " + errMs + " ms (> 3.0 ms)");
                }
            }
            System.out.println("PASS: Style 17 repeater " + name
                    + " maxErrorMs=" + String.format(java.util.Locale.ROOT, "%.3f", maxErrorMs)
                    + " minBar9To15=" + String.format(java.util.Locale.ROOT, "%.4f", minBar9To15));
        }

        // Short-to-long rate switch resumes capture cleanly and keeps stereo channels aligned.
        int sr16 = 16_000;
        var linear = TahoeStyleCatalog27.Curve.LINEAR;
        double switchSec = 12_000.0 / sr16;
        var resumeRamps = List.of(
                remixConstant("beats_per_minute", 120.0),
                remixConstant("repeater_on", 1.0),
                remixConstant("repeater_mix", 1.0),
                new TahoeStyleCatalog27.ResolvedRamp("REMIX_FX", "remixfx_repeater_rate",
                        switchSec, switchSec, 3.0, 2.0, linear));
        var resumeDsp = new TahoeDsp27(sr16, resumeRamps);
        double resumeSong = 0.0;
        float[] frame2 = new float[2];
        for (int f = 0; f < 12_000; f++) {
            double rateScale = (120.0 + 4.0 * (f / 12_000.0)) / 120.0;
            float v = f == 100 ? 0.9f : 0.1f;
            frame2[0] = v;
            frame2[1] = v;
            resumeDsp.processStereo(frame2, 0, 1, resumeSong, rateScale);
            if (Math.abs(frame2[0] - frame2[1]) > 1e-6f) {
                throw new AssertionError("Short->long stereo mismatch before switch at " + f);
            }
            resumeSong += rateScale / sr16;
        }
        // First sample after switching to 2-beat loop (at song >= switchSec) must resume live passthrough.
        frame2[0] = 0.77f;
        frame2[1] = 0.77f;
        resumeDsp.processStereo(frame2, 0, 1, Math.max(resumeSong, switchSec + 1e-4), 124.0 / 120.0);
        if (Math.abs(frame2[0] - 0.77f) > 1e-5f || Math.abs(frame2[0] - frame2[1]) > 1e-6f) {
            throw new AssertionError("Short->long switch must resume live capture, got L=" + frame2[0] + " R=" + frame2[1]);
        }
        boolean sawReplayedMarker = false;
        double afterSwitchSong = Math.max(resumeSong, switchSec + 1e-4) + (124.0 / 120.0) / sr16;
        for (int f = 0; f < 24_000; f++) {
            frame2[0] = 0f;
            frame2[1] = 0f;
            resumeDsp.processStereo(frame2, 0, 1, afterSwitchSong, 124.0 / 120.0);
            if (!Float.isFinite(frame2[0]) || !Float.isFinite(frame2[1])
                    || Math.abs(frame2[0] - frame2[1]) > 1e-6f) {
                throw new AssertionError("Short->long playback invalid at " + f);
            }
            if (f > 7_000 && Math.abs(frame2[0] - 0.77f) < 0.15f) sawReplayedMarker = true;
            afterSwitchSong += (124.0 / 120.0) / sr16;
        }
        if (!sawReplayedMarker) {
            throw new AssertionError("Resumed capture prefix/suffix must replay cleanly after short->long switch");
        }

        // Severe deceleration (< 0.75x margin) hitting repeater buffer capacity must stay finite and in-bounds,
        // and reset() must restore bit-exact constant-speed parity with a fresh instance.
        int sr8 = 8_000;
        var severeRamps = List.of(
                remixConstant("beats_per_minute", 120.0),
                remixConstant("repeater_on", 1.0),
                remixConstant("repeater_rate", 0.0),
                remixConstant("repeater_mix", 1.0));
        var severeDsp = new TahoeDsp27(sr8, severeRamps);
        float[] block = new float[128 * 2];
        double severeSong = 0.0;
        for (int b = 0; b < 600; b++) {
            double rateScale = b < 350 ? (1.0 - 0.55 * (b / 350.0)) : 0.45; // decelerates 120 -> 54 BPM
            for (int i = 0; i < 128; i++) {
                float x = ((b * 128 + i) % 500 == 0) ? 0.5f : 0f;
                block[i * 2] = x;
                block[i * 2 + 1] = x;
            }
            severeDsp.processStereo(block, 0, 128, severeSong, rateScale);
            for (int i = 0; i < 128; i++) {
                if (!Float.isFinite(block[i * 2]) || !Float.isFinite(block[i * 2 + 1])
                        || Math.abs(block[i * 2] - block[i * 2 + 1]) > 1e-6f) {
                    throw new AssertionError("Severe deceleration produced invalid sample at block " + b + " frame " + i);
                }
            }
            severeSong += (128 * rateScale) / sr8;
        }

        severeDsp.reset();
        var freshDsp = new TahoeDsp27(sr8, severeRamps);
        int checkFrames = sr8 * 5;
        float[] a = new float[checkFrames * 2];
        float[] bBuf = new float[checkFrames * 2];
        for (int f = 0; f < checkFrames; f++) {
            float x = (((f * 37) % 97) - 48) / 100f;
            a[f * 2] = x;
            a[f * 2 + 1] = -x;
            bBuf[f * 2] = x;
            bBuf[f * 2 + 1] = -x;
        }
        severeDsp.processStereo(a, 0, checkFrames, 0.0, 1.0);
        freshDsp.processStereo(bBuf, 0, checkFrames, 0.0, 1.0);
        for (int i = 0; i < a.length; i++) {
            if (Float.floatToRawIntBits(a[i]) != Float.floatToRawIntBits(bBuf[i])) {
                throw new AssertionError("reset() must restore bit-exact constant-speed parity at sample " + i
                        + ": reset=" + a[i] + " fresh=" + bBuf[i]);
            }
        }

        // MultiChannel (7.1.4) propagates rateScale across all channel groups without cross-group crosstalk
        // and resets cleanly.
        var mcRamps = List.of(
                remixConstant("beats_per_minute", 120.0),
                remixConstant("repeater_on", 1.0),
                remixConstant("repeater_rate", 6.0),
                remixConstant("repeater_mix", 1.0));
        var mc = new TahoeDsp27.MultiChannel(sr8, 12, mcRamps);
        int mcFrames = 501;
        float[] mcPcm = new float[mcFrames * 12];
        mcPcm[0] = 0.5f;   // FL (group 0, repeater enabled)
        mcPcm[1] = -0.5f;  // FR (group 0, repeater enabled)
        mcPcm[2] = 0.25f;  // C  (group 1, allowRemixBufferFx=false)
        mc.processInterleaved(mcPcm, 0, mcFrames, 0.0, 2.0);
        if (Math.abs(mcPcm[500 * 12] - 0.5f) > 1e-3f || Math.abs(mcPcm[500 * 12 + 1] + 0.5f) > 1e-3f
                || mcPcm[500 * 12 + 2] != 0f || mcPcm[2] != 0.25f) {
            throw new AssertionError("MultiChannel must propagate rateScale to group 0 without crosstalk: FL500="
                    + mcPcm[500 * 12] + " FR500=" + mcPcm[500 * 12 + 1] + " C500=" + mcPcm[500 * 12 + 2]);
        }
        mc.reset();
        float[] mcSilent = new float[mcFrames * 12];
        mc.processInterleaved(mcSilent, 0, mcFrames, 0.0, 1.0);
        requireSilence(mcSilent, "MultiChannel.reset() must clear all group repeater states");
    }

    private static float gaterNoise(double noiseLevel) {
        var dsp = new TahoeDsp27(8000, List.of(remixConstant("gater_on", 1), remixConstant("gater_depth", 0),
                remixConstant("gater_noise_cutoff", 1), remixConstant("gater_noise_level", noiseLevel)));
        var pcm = new float[2];
        dsp.processStereo(pcm, 0, 1, 0, 1);
        return pcm[0];
    }

    private static TahoeStyleCatalog27.ResolvedRamp remixConstant(String parameter, double value) {
        return constant("REMIX_FX", "remixfx_" + parameter, value);
    }

    private static TahoeStyleCatalog27.ResolvedRamp constant(String instruction, String parameter, double value) {
        return new TahoeStyleCatalog27.ResolvedRamp(instruction, parameter,
                0, 0, value, value, TahoeStyleCatalog27.Curve.LINEAR);
    }

    private static void verifyDsp27Nodes() {
        int sr = 48000;
        int frames = 4096;
        for (int styleId : new int[]{15, 16, 17, 18, 19, 20}) {
            var def = TahoeStyleCatalog27.byId(styleId);
            var ramps = TahoeStyleCatalog27.resolveLaneRamps(def, true, 10.0, 26.0, 128.0, 60.0 / 128.0);
            var dsp = new TahoeDsp27(sr, ramps);
            float[] pcm = new float[frames * 2];
            double energy = 0.0;
            for (int block = 0; block < 8; block++) {
                double songSec = 10.0 + block * 2.0;
                for (int i = 0; i < frames; i++) {
                    float s = (float) (0.35 * Math.sin(2.0 * Math.PI * 440.0 * i / sr));
                    pcm[i * 2] = s;
                    pcm[i * 2 + 1] = s;
                }
                dsp.processStereo(pcm, 0, frames, songSec, 1.0);
                for (float v : pcm) {
                    if (!Float.isFinite(v) || Math.abs(v) > 8.0f) {
                        throw new AssertionError("Unstable DSP27 sample for style " + styleId + ": " + v);
                    }
                    energy += v * v;
                }
            }
            if (energy <= 0.0) {
                throw new AssertionError("DSP27 produced silence for style " + styleId);
            }
        }
    }

    private static void verifyDsp27ResetAndRepeater() {
        int sampleRate = 8000;
        var linear = TahoeStyleCatalog27.Curve.LINEAR;
        var delay = new TahoeDsp27(sampleRate, List.of(
                constant("AUX_DELAY", "fx_delay_delay_time", 0.01),
                constant("AUX_DELAY", "fx_delay_dry_wet", 100),
                constant("FX_MIXER", "fx_mixer_wet", 1)));
        float[] impulse = {1f, -0.5f};
        delay.processStereo(impulse.clone(), 0, 1, 0.0, 1.0);
        float[] echo = new float[256 * 2];
        delay.processStereo(echo, 0, 256, 0.1, 1.0);
        if (echo[79 * 2] <= 0f || echo[79 * 2 + 1] >= 0f) {
            throw new AssertionError("Delay fixture must produce a stereo echo before reset");
        }
        delay.processStereo(impulse.clone(), 0, 1, 0.2, 1.0);
        delay.reset();
        Arrays.fill(echo, 0f);
        delay.processStereo(echo, 0, 256, 0.3, 1.0);
        requireSilence(echo, "Delay must discard buffered audio on reset");

        // At 120 BPM, rate 2 captures two beats (8000 frames at 8 kHz).
        int loopFrames = sampleRate;
        int triggerFrame = 19;
        double triggerSec = triggerFrame * (1.0 / sampleRate);
        var repeater = new TahoeDsp27(sampleRate, List.of(
                new TahoeStyleCatalog27.ResolvedRamp("REMIX_FX", "remixfx_repeater_on",
                        triggerSec, triggerSec, 0, 1, linear),
                remixConstant("repeater_rate", 2)));
        int playbackStart = triggerFrame + loopFrames;
        int totalFrames = playbackStart + sampleRate * 3;
        float[] pcm = new float[totalFrames * 2];
        Arrays.fill(pcm, 0, triggerFrame * 2, -0.75f);
        for (int frame = triggerFrame; frame < playbackStart; frame++) {
            pcm[frame * 2] = 0.25f + (frame - triggerFrame) * 0.0001f;
            pcm[frame * 2 + 1] = -pcm[frame * 2];
        }
        Arrays.fill(pcm, playbackStart * 2, pcm.length, 0.9f);
        float[] input = pcm.clone();
        repeater.processStereo(pcm, 0, totalFrames, 0.0, 1.0);
        for (int sample = 0; sample < playbackStart * 2; sample++) {
            if (pcm[sample] != input[sample]) {
                throw new AssertionError("Repeater must pass through both beats at sample " + sample);
            }
        }
        int settleSamples = 160 * 2;
        for (int sample = playbackStart * 2 + settleSamples; sample < pcm.length; sample++) {
            int loopSample = (sample - playbackStart * 2) % (loopFrames * 2);
            // The last 2 ms are spliced against the loop head.
            if (loopSample >= settleSamples && loopSample < (loopFrames - 16) * 2
                    && Math.abs(pcm[sample] - input[triggerFrame * 2 + loopSample]) > 1e-4f) {
                throw new AssertionError("Repeater must play the stereo phrase from its trigger at sample " + sample);
            }
        }
        repeater.reset();
        float[] afterReset = new float[(loopFrames + 1) * 2];
        repeater.processStereo(afterReset, 0, loopFrames + 1, 1.0, 1.0);
        requireSilence(afterReset, "Repeater must discard its captured loop on reset");

        // Shorten a two-beat loop both during capture and during playback.
        int oneBeatFrames = sampleRate / 2;
        verifyRepeaterRateChange(sampleRate, oneBeatFrames, oneBeatFrames + 128, 0);
        verifyRepeaterRateChange(sampleRate, oneBeatFrames, oneBeatFrames * 3 + 128, 128);

        // The eight-beat setting is four seconds at 120 BPM.
        var slowest = new TahoeDsp27(sampleRate, List.of(
                remixConstant("repeater_on", 1), remixConstant("repeater_rate", 0)));
        int eightBeatFrames = sampleRate * 4;
        float[] longPhrase = new float[(eightBeatFrames + 1) * 2];
        longPhrase[0] = 0.5f;
        slowest.processStereo(longPhrase, 0, eightBeatFrames + 1, 0.0, 1.0);
        if (longPhrase[2 * (eightBeatFrames - 1)] != 0f || Math.abs(longPhrase[2 * eightBeatFrames] - 0.5f) > 1e-4f) {
            throw new AssertionError("Repeater rate 0 must capture all eight beats");
        }
    }

    private static void verifyDsp27Routing() {
        int sampleRate = 48000;
        var hp = constant("FX_HI_PASS", "fx_hp_cutoff_frequency", 500);
        var lp = constant("FX_LOW_PASS", "fx_lp_cutoff_frequency", 2000);
        var player = constant("PLAYER", "player_gain", 0.5);
        var send = constant("SEND_MIXER", "send_mixer_gain", 0.5);
        var dry = constant("FX_MIXER", "fx_mixer_dry", 0.25);
        var wet = constant("FX_MIXER", "fx_mixer_wet", 1);
        var receive = constant("RECEIVE_MIXER", "out_gain", 0.5);

        float[] impulse = {1f, -1f};
        new TahoeDsp27(sampleRate, List.of(player, dry, receive)).processStereo(impulse, 0, 1, 0, 1);
        checkClose(0.0625, impulse[0], "Gain3 without aux automation");
        checkClose(-0.0625, impulse[1], "Stereo dry branch");
        var noWetGain = List.of(hp, lp, constant("AUX_DELAY", "fx_delay_dry_wet", 100));
        checkClose(1.0, toneGain(sampleRate, 1000, noWetGain), "Default Gain4 mutes the return");

        var wetOnly = List.of(hp, lp, send, constant("FX_MIXER", "fx_mixer_dry", 0), wet);
        double passband = toneGain(sampleRate, 1000, wetOnly);
        if (passband < 0.4 || toneGain(sampleRate, 100, wetOnly) > 0.05
                || toneGain(sampleRate, 8000, wetOnly) > 0.05) {
            throw new AssertionError("Wet return must apply both HP2 and LP2 after Gain2");
        }
        var both = new TahoeDsp27(sampleRate, List.of(hp, lp, player, send, dry, wet, receive));
        var filtered = new TahoeDsp27(sampleRate, wetOnly);
        float[] wetImpulse = {1f, -1f};
        filtered.processStereo(wetImpulse, 0, 1, 0, 1);
        impulse = new float[]{1f, -1f};
        both.processStereo(impulse, 0, 1, 0, 1);
        checkClose((0.25 + wetImpulse[0]) * 0.25, impulse[0], "Receive gain after summing dry and wet");
        checkClose(-impulse[0], impulse[1], "Stereo wet return");
        both.reset();
        float[] tail = new float[128];
        both.processStereo(tail, 0, tail.length / 2, 0, 1);
        requireSilence(tail, "Reset must clear HP2 and LP2");

        var eq = List.of(constant("FILTER", "Fcf1", 1000), constant("FILTER", "Fcg1", 6),
                constant("FILTER", "Fbw1", 2));
        double peak = toneGain(sampleRate, 1000, eq);
        if (peak < 1.98 || peak > 2.01 || toneGain(sampleRate, 100, eq) > 1.05) {
            throw new AssertionError("AUFilter must peak at Fcf1 with Fcg1 dB of boost");
        }
        var eqDsp = new TahoeDsp27(sampleRate, eq);
        eqDsp.processStereo(new float[]{1f, -1f}, 0, 1, 0, 1);
        eqDsp.reset();
        eqDsp.processStereo(tail, 0, tail.length / 2, 0, 1);
        requireSilence(tail, "Reset must clear AUFilter");
    }

    private static double toneGain(int sampleRate, double frequency, List<TahoeStyleCatalog27.ResolvedRamp> ramps) {
        int frames = sampleRate / 5;
        var tone = new float[frames * 2];
        double inputEnergy = 0;
        for (int i = 0; i < frames; i++) {
            float sample = (float) Math.sin(2 * Math.PI * frequency * i / sampleRate);
            tone[i * 2] = sample;
            if (i >= frames / 2) inputEnergy += sample * sample;
        }
        new TahoeDsp27(sampleRate, ramps).processStereo(tone, 0, frames, 0, 1);
        double outputEnergy = 0;
        for (int i = frames / 2; i < frames; i++) {
            float sample = tone[i * 2];
            outputEnergy += sample * sample;
        }
        return Math.sqrt(outputEnergy / inputEnergy);
    }

    private static void verifyRemixFilterType2AndTapeDelayDamping() {
        int sampleRate = 48000;
        var lowRegion = List.of(
                remixConstant("filter_a_on", 1),
                remixConstant("filter_a_type", 2),
                remixConstant("filter_a_cutoff", 200));
        if (toneGain(sampleRate, 6000, lowRegion) >= 0.25) {
            throw new AssertionError("Filter type 2 below 632 Hz must act as low-pass");
        }
        var highRegion = List.of(
                remixConstant("filter_a_on", 1),
                remixConstant("filter_a_type", 2),
                remixConstant("filter_a_cutoff", 5000));
        if (toneGain(sampleRate, 100, highRegion) >= 0.25) {
            throw new AssertionError("Filter type 2 above 632 Hz must act as high-pass");
        }
        var delayRamps = List.of(
                remixConstant("beats_per_minute", 120),
                remixConstant("delay_on", 1),
                remixConstant("delay_rate", 9),
                remixConstant("delay_feedback", 0.7),
                remixConstant("delay_level", 0.5));
        double lowEcho = delayTailEnergy(sampleRate, 400, delayRamps);
        double highEcho = delayTailEnergy(sampleRate, 14000, delayRamps);
        if (!(lowEcho > highEcho * 1.8)) {
            throw new AssertionError("TapeDelay 8 kHz damping must attenuate 14 kHz echo vs 400 Hz: low="
                    + lowEcho + " high=" + highEcho);
        }
    }

    private static double delayTailEnergy(int sampleRate, double freq, List<TahoeStyleCatalog27.ResolvedRamp> ramps) {
        int frames = sampleRate; // 1.0s
        var pcm = new float[frames * 2];
        for (int i = 0; i < sampleRate / 4; i++) {
            pcm[i * 2] = (float) (0.25 * Math.sin(2 * Math.PI * freq * i / sampleRate));
        }
        new TahoeDsp27(sampleRate, ramps).processStereo(pcm, 0, frames, 0, 1);
        double e = 0;
        for (int i = sampleRate / 2; i < frames; i++) {
            e += pcm[i * 2] * pcm[i * 2];
        }
        return e;
    }

    private static void verifyAuxReverb16Line() {
        int sampleRate = 48000;
        var linear = TahoeStyleCatalog27.Curve.LINEAR;
        var darkRamps = List.of(
                new TahoeStyleCatalog27.ResolvedRamp("AUX_REVERB", "fx_reverb_low_frequency_decay_time", 0, 0, 3.0, 3.0, linear),
                new TahoeStyleCatalog27.ResolvedRamp("AUX_REVERB", "fx_reverb_high_frequency_decay_time", 0, 0, 0.3, 0.3, linear),
                new TahoeStyleCatalog27.ResolvedRamp("AUX_REVERB", "fx_reverb_dry_wet", 0, 0, 100.0, 100.0, linear),
                new TahoeStyleCatalog27.ResolvedRamp("SEND_MIXER", "send_mixer_gain", 0, 0, 1.0, 1.0, linear),
                new TahoeStyleCatalog27.ResolvedRamp("WET_MIXER", "fx_mixer_wet", 0, 0, 1.0, 1.0, linear),
                new TahoeStyleCatalog27.ResolvedRamp("DRY_MIXER", "fx_mixer_dry", 0, 0, 0.0, 0.0, linear));
        var brightRamps = List.of(
                new TahoeStyleCatalog27.ResolvedRamp("AUX_REVERB", "fx_reverb_low_frequency_decay_time", 0, 0, 3.0, 3.0, linear),
                new TahoeStyleCatalog27.ResolvedRamp("AUX_REVERB", "fx_reverb_high_frequency_decay_time", 0, 0, 3.0, 3.0, linear),
                new TahoeStyleCatalog27.ResolvedRamp("AUX_REVERB", "fx_reverb_dry_wet", 0, 0, 100.0, 100.0, linear),
                new TahoeStyleCatalog27.ResolvedRamp("SEND_MIXER", "send_mixer_gain", 0, 0, 1.0, 1.0, linear),
                new TahoeStyleCatalog27.ResolvedRamp("WET_MIXER", "fx_mixer_wet", 0, 0, 1.0, 1.0, linear),
                new TahoeStyleCatalog27.ResolvedRamp("DRY_MIXER", "fx_mixer_dry", 0, 0, 0.0, 0.0, linear));
        double darkHf = delayTailEnergy(sampleRate, 10000, darkRamps);
        double brightHf = delayTailEnergy(sampleRate, 10000, brightRamps);
        if (!(brightHf > darkHf * 1.5)) {
            throw new AssertionError("16-line AUReverb2 HF decay must damp 10 kHz tail: bright=" + brightHf + " dark=" + darkHf);
        }
        var dsp = new TahoeDsp27(sampleRate, brightRamps);
        var impulse = new float[sampleRate];
        impulse[0] = 0.5f;
        impulse[1] = 0.5f;
        dsp.processStereo(impulse, 0, sampleRate / 2, 0, 1);
        dsp.reset();
        var silence = new float[2048];
        dsp.processStereo(silence, 0, 1024, 0, 1);
        requireSilence(silence, "Reset must clear 16-line AUReverb2");
    }

    private static void verifyRepeaterMix() {
        int sampleRate = 8000;
        int loopFrames = 2 * sampleRate;
        int settle = 160; // 20 ms for 2 ms 1-pole smoother to settle
        for (double mix : new double[]{0, 0.5, 1}) {
            var controls = new ArrayList<>(List.of(
                    remixConstant("repeater_on", 0.25), remixConstant("repeater_mix", mix)));
            if (mix != 1) controls.add(remixConstant("repeater_rate", 1.75));
            var repeater = new TahoeDsp27(sampleRate, controls);
            float[] pcm = new float[2 * (loopFrames + settle + 1)];
            pcm[settle * 2 + 1] = 1f; // Captured wet signal on the right at offset `settle`.
            pcm[(loopFrames + settle) * 2] = 1f; // Live dry signal on the left.
            repeater.processStereo(pcm, 0, loopFrames + settle + 1, 0, 1);
            double center = 0.70710677f;
            checkClose(mix == 0 ? 1 : mix == 1 ? 0 : center, pcm[(loopFrames + settle) * 2], "Repeater dry gain");
            checkClose(mix == 0 ? 0 : mix == 1 ? 1 : center, pcm[(loopFrames + settle) * 2 + 1], "Repeater wet gain");
        }
    }

    private static void verifyRepeaterRateChange(int sampleRate, int loopFrames, int changeFrame, int expectedPos) {
        double changeSec = (double) changeFrame / sampleRate;
        var repeater = new TahoeDsp27(sampleRate, List.of(remixConstant("repeater_on", 1),
                new TahoeStyleCatalog27.ResolvedRamp("REMIX_FX", "remixfx_repeater_rate",
                        changeSec, changeSec, 2, 3, TahoeStyleCatalog27.Curve.LINEAR)));
        float[] initial = new float[changeFrame * 2];
        initial[0] = 0.25f;
        initial[1] = -0.125f;
        initial[256] = 0.5f;
        initial[257] = -0.375f;
        initial[loopFrames * 2] = 0.75f;
        repeater.processStereo(initial, 0, changeFrame, 0.0, 1.0);

        float[] shortened = new float[(loopFrames + 1) * 2];
        repeater.processStereo(shortened, 0, loopFrames + 1, changeSec, 1.0);
        int wrap = (loopFrames - expectedPos) * 2;
        if (Math.abs(shortened[0] - initial[expectedPos * 2]) > 1e-4f
                || Math.abs(shortened[1] - initial[expectedPos * 2 + 1]) > 1e-4f
                || Math.abs(shortened[wrap] - 0.25f) > 1e-4f
                || Math.abs(shortened[wrap + 1] + 0.125f) > 1e-4f) {
            throw new AssertionError("Shortened repeater must wrap within the captured phrase's first beat");
        }
    }

    private static void verifyStyle18RepeaterFilteredByFilterA() {
        int sampleRate = 44100;
        double startSec = 157.34;
        double endSec = 166.33;
        var style18 = TahoeStyleCatalog27.byId(18);
        var ramps = TahoeStyleCatalog27.resolveLaneRamps(style18, true, startSec, endSec, 107.0, 60.0 / 107.0);
        var dsp = new TahoeDsp27(sampleRate, ramps);

        int totalFrames = (int) Math.round((endSec - startSec) * sampleRate);
        float[] pcm = new float[totalFrames * 2];
        double w = 2.0 * Math.PI * 6000.0 / sampleRate;
        for (int i = 0; i < totalFrames; i++) {
            float s = (float) Math.sin(w * i);
            pcm[i * 2] = s;
            pcm[i * 2 + 1] = s;
        }
        dsp.processStereo(pcm, 0, totalFrames, startSec, 1.0);

        // At relative ~0.65 (post-capture, Filter A LP ~6kHz+), looped 6kHz tone is audible;
        // at relative ~0.95 (Filter A LP < 200Hz), looped 6kHz tone must be heavily attenuated (>20 dB).
        int earlyStart = (int) (totalFrames * 0.65);
        int lateStart = (int) (totalFrames * 0.95);
        int win = 2048;
        double earlyRms = 0.0, lateRms = 0.0;
        for (int i = 0; i < win; i++) {
            double el = pcm[(earlyStart + i) * 2];
            double ll = pcm[(lateStart + i) * 2];
            earlyRms += el * el;
            lateRms += ll * ll;
        }
        earlyRms = Math.sqrt(earlyRms / win);
        lateRms = Math.sqrt(lateRms / win);
        if (!(earlyRms > 0.1 && lateRms < earlyRms * 0.1)) {
            throw new AssertionError("Style 18 Filter A must sweep Repeater loop output: earlyRms="
                    + earlyRms + " lateRms=" + lateRms);
        }
    }

    private static void verifyPlacementTimingBounds() {
        var out = new TahoeDuration.Candidate(0, 209.07, 0, 16, 230.39, 16);
        var tooLateIn = new TahoeDuration.Candidate(0, 38.31, 0, 16, 64.79, 16);
        var validIn = new TahoeDuration.Candidate(0, 25.07, 0, 16, 51.55, 16);
        if (TahoePlanner27.fitsPlacement(out, tooLateIn, 10.5, 239.0, 200.2)) {
            throw new AssertionError("Incoming region ending at 64.79s must be rejected (max 60.0s)");
        }
        if (!TahoePlanner27.fitsPlacement(out, validIn, 10.5, 239.0, 200.2)) {
            throw new AssertionError("Incoming region 25.07..51.55 must be accepted");
        }
        var tooEarlyOut = new TahoeDuration.Candidate(0, 100.0, 0, 16, 120.0, 16);
        if (TahoePlanner27.fitsPlacement(tooEarlyOut, validIn, 10.5, 239.0, 200.2)) {
            throw new AssertionError("Outgoing region violating minimumOutgoingStart/End must be rejected");
        }
        // C27-16: Dance Style 17 allows up to 90.0s incoming end; other styles cap at 60.0s.
        var longIntroIn = new TahoeDuration.Candidate(0, 50.0, 0, 16, 76.0, 16);
        if (!TahoePlanner27.fitsPlacement(out, longIntroIn, 10.5, 239.0, 220.0, 17)) {
            throw new AssertionError("Style 17 must allow incoming end 76.0s (<=90.0s cap)");
        }
        if (TahoePlanner27.fitsPlacement(out, longIntroIn, 10.5, 239.0, 220.0, 19)) {
            throw new AssertionError("Style 19 must reject incoming end 76.0s (>60.0s cap)");
        }
    }

    private static void verifyDance26B131Scoring() {
        double endpointDiff = 150.0;
        double s17 = TahoePlanner27.combineScore(75.0, false, 1.0, endpointDiff);
        if (Math.abs(s17 - 75.15) > 1e-9) {
            throw new AssertionError("Style 17 score mismatch: " + s17);
        }
        double s19Vocals = TahoePlanner27.combineScore(17.0, true, Double.NaN, endpointDiff);
        if (Math.abs(s19Vocals - (17.0 * 0.75 + 0.15)) > 1e-9) {
            throw new AssertionError("Style 19 vocal score mismatch: " + s19Vocals);
        }
        double s19NoVocals = TahoePlanner27.combineScore(17.0, false, Double.NaN, endpointDiff);
        if (Math.abs(s19NoVocals - 17.15) > 1e-9) {
            throw new AssertionError("Style 19 clean score mismatch: " + s19NoVocals);
        }
    }

    private static void verifyP1P2ReverbAndRepeaterWrap() {
        int sr = 44100;
        var auxDsp = new TahoeDsp27(sr, List.of(
                new TahoeStyleCatalog27.ResolvedRamp("AUX_REVERB", "fx_reverb_dry_wet", 0, 1, 100, 100, TahoeStyleCatalog27.Curve.LINEAR),
                new TahoeStyleCatalog27.ResolvedRamp("AUX_REVERB", "fx_reverb_min_delay_time", 0, 1, 0.012, 0.012, TahoeStyleCatalog27.Curve.LINEAR),
                new TahoeStyleCatalog27.ResolvedRamp("AUX_REVERB", "fx_reverb_max_delay_time", 0, 1, 0.08, 0.08, TahoeStyleCatalog27.Curve.LINEAR),
                new TahoeStyleCatalog27.ResolvedRamp("AUX_REVERB", "fx_reverb_randomize_reflections", 0, 1, 0, 0, TahoeStyleCatalog27.Curve.LINEAR),
                new TahoeStyleCatalog27.ResolvedRamp("RECEIVE_MIXER", "fx_mixer_wet", 0, 1, 1, 1, TahoeStyleCatalog27.Curve.LINEAR),
                new TahoeStyleCatalog27.ResolvedRamp("RECEIVE_MIXER", "fx_mixer_dry", 0, 1, 0, 0, TahoeStyleCatalog27.Curve.LINEAR)
        ));
        float[] auxBuf = new float[sr];
        auxBuf[0] = 1f;
        auxBuf[1] = 1f;
        auxDsp.processStereo(auxBuf, 0, sr / 2, 0.0, 1.0);
        double auxTail = 0.0;
        for (int i = 2000; i < auxBuf.length; i++) auxTail += Math.abs(auxBuf[i]);
        if (!(auxTail > 0.01)) {
            throw new AssertionError("AUX_REVERB with custom delay bounds must produce reverb tail");
        }

        var rxDsp = new TahoeDsp27(sr, List.of(
                remixConstant("reverb_on", 1.0),
                remixConstant("reverb_time", 4.0),
                remixConstant("reverb_send", 1.0),
                remixConstant("reverb_dry", 0.0),
                remixConstant("reverb_wet", 1.0)
        ));
        float[] rxBuf = new float[sr];
        rxBuf[0] = 1f;
        rxBuf[1] = 1f;
        rxDsp.processStereo(rxBuf, 0, sr / 2, 0.0, 1.0);
        double rxTail = 0.0;
        for (int i = 2000; i < rxBuf.length; i++) rxTail += Math.abs(rxBuf[i]);
        if (!(rxTail > 0.01)) {
            throw new AssertionError("REMIX_FX AppleReverb2 must produce stereo reverb tail");
        }
    }

    private static void requireSilence(float[] pcm, String message) {
        for (float sample : pcm) {
            if (sample != 0f) throw new AssertionError(message);
        }
    }

    private static void verifySettingsModes() {
        var s27 = new ModuleSettings.Snapshot(true, false, true, 0, 96000, "auto", "soxr", "hardware", ModuleSettings.MODE_27, 2000L);
        if (!s27.isCore27() || !s27.autoMix() || !s27.hqResampleLocked() || !s27.hqResample()) {
            throw new AssertionError("Core 27 + Exclusive must lock HQ Resample ON");
        }
        var parsed27 = ModuleSettings.parse(ModuleSettings.serialize(s27));
        if (parsed27 == null || !parsed27.isCore27() || parsed27.updatedAt() != 2000L) {
            throw new AssertionError("Round-trip serialization lost autoMixMode=27 or updatedAt");
        }
        var older26 = new ModuleSettings.Snapshot(true, false, false, 0, 96000, "auto", "soxr", "hardware", ModuleSettings.MODE_26, 1000L);
        var picked = ModuleSettings.pickNewest(older26, parsed27);
        if (picked == null || !picked.isCore27()) {
            throw new AssertionError("pickNewest must prefer newer Core 27 snapshot over older Core 26");
        }
        var sNative = new ModuleSettings.Snapshot(true, false, true, 0, 96000, "auto", "soxr", "hardware", ModuleSettings.MODE_NATIVE);
        if (!sNative.isNative() || sNative.autoMix() || sNative.hqResampleLocked()) {
            throw new AssertionError("Native mode must disable AutoMix and unlock HQ Resample");
        }
        // 3-case Target Sample Rate resolution:
        // 1) Exclusive + AutoMix -> default 48000 Hz
        var sExclAm = new ModuleSettings.Snapshot(true, true, true, 0, 0, "auto", "soxr", "hardware", ModuleSettings.MODE_27);
        if (sExclAm.resolveHqTargetRate(48000) != 48000 || sExclAm.resolveHqTargetRate(96000) != 48000) {
            throw new AssertionError("Exclusive + AutoMix default rate must be 48000");
        }
        // 2) Exclusive + Native (no AutoMix) -> default 96000 Hz
        var sExclNative = new ModuleSettings.Snapshot(true, false, true, 0, 0, "auto", "soxr", "hardware", ModuleSettings.MODE_NATIVE);
        if (sExclNative.resolveHqTargetRate(48000) != 96000) {
            throw new AssertionError("Exclusive-only default rate must be 96000");
        }
        // 3) Non-exclusive -> follow system mix rate
        var sNonExcl = new ModuleSettings.Snapshot(true, true, false, 0, 0, "auto", "soxr", "hardware", ModuleSettings.MODE_27);
        if (sNonExcl.resolveHqTargetRate(44100) != 44100 || sNonExcl.resolveHqTargetRate(48000) != 48000) {
            throw new AssertionError("Non-exclusive auto rate must follow system mix rate");
        }
        // 26B131 incomingCandidatesLastSection: keeps section boundaries with downbeatIndex in [1..10]
        var glamSynth = synthTrack(130, 131.0, new int[]{0, 8, 16, 24});
        var glamLastSec = TahoePlanner27.incomingCandidatesLastSection(glamSynth, 246.587, 4);
        if (glamLastSec.isEmpty() || glamLastSec.get(0).lastIndex() != 8) {
            throw new AssertionError("incomingCandidatesLastSection must keep bar 8 (downbeatIndex in 1..10), got " + glamLastSec);
        }
    }

    private static List<TahoeFlexEvent> synthTrack(int bars, double bpm, int[] sectionBars) {
        double barSec = 240.0 / bpm;
        double beatSec = 60.0 / bpm;
        var out = new ArrayList<TahoeFlexEvent>();
        for (int b = 0; b <= bars; b++) {
            boolean sec = false;
            for (int sb : sectionBars) if (sb == b) { sec = true; break; }
            double t = 0.5 + b * barSec;
            out.add(new TahoeFlexEvent(t, sec ? 3 : 1, 0.9));
            if (b < bars) {
                for (int k = 1; k < 4; k++) {
                    out.add(new TahoeFlexEvent(t + k * beatSec, 0, 0.5));
                }
            }
        }
        return out;
    }

    private static void verifyEndToEndPlanBeatMatched() {
        // Case 1: Skydive (128 BPM, Dance [17,34]) -> Harumeku (120 BPM, Electronic [7,34])
        int skydiveTag = TahoeDuration.pairTempoRelationship(128.0, 120.0) & 0xFF;
        int skydiveMult = TahoeDuration.meanTempoMultiplier(128.0, 120.0);
        if (skydiveTag > 251 || skydiveMult != 1) {
            throw new AssertionError("Expected Skydive->Harumeku compatible (tag<=251, mult=1), got tag="
                    + skydiveTag + " mult=" + skydiveMult);
        }
        var skydiveEvents = synthTrack(100, 128.0, new int[]{0, 8, 90, 98});
        var harumekuEvents = synthTrack(92, 120.0, new int[]{0, 9, 19, 35});
        var outCands = TahoePlanner27.outgoingCandidatesLastSection(skydiveEvents, 190.313, 16);
        var inCands = TahoePlanner27.incomingCandidates(harumekuEvents, 185.5, 9, 16);
        if (outCands.isEmpty() || inCands.isEmpty()) {
            throw new AssertionError("Expected non-empty candidates for Skydive->Harumeku");
        }
        var prepared1 = TahoeDuration.prepareBeatPairFromStructure(
                outCands.get(outCands.size() - 1), inCands.get(0), skydiveMult, 8, skydiveEvents, harumekuEvents);
        if (prepared1 == null) {
            throw new AssertionError("prepareBeatPairFromStructure failed for Skydive->Harumeku");
        }
        long bars1 = TahoeDuration.matchedBarCount(prepared1.outgoing(), prepared1.incoming(),
                skydiveMult, skydiveEvents, harumekuEvents);
        if (bars1 < 8) {
            throw new AssertionError("Expected >=8 matched bars for Skydive->Harumeku, got " + bars1);
        }

        // Case 2: First Class (107 BPM, Hip-Hop [18,34]) -> Glamorous (131 BPM, Hip-Hop [18,34])
        int hiphopTag = TahoeDuration.tempoCompatibilityRelationship(107.0, 131.0, 1) & 0xFF;
        if (hiphopTag > 251) {
            throw new AssertionError("Expected First Class->Glamorous compatible under expanded Hip-Hop tempo tolerance, got " + hiphopTag);
        }
        var fcEvents = synthTrack(76, 107.0, new int[]{0, 8, 64, 72});
        var glamEvents = synthTrack(130, 131.0, new int[]{0, 12, 24, 40});
        var fcOut = TahoePlanner27.outgoingCandidatesLastSection(fcEvents, 173.948, 16);
        var glamIn = TahoePlanner27.incomingCandidates(glamEvents, 246.587, 9, 16);
        var prepared2 = TahoeDuration.prepareBeatPairFromStructure(
                fcOut.get(fcOut.size() - 1), glamIn.get(0), 1, 4, fcEvents, glamEvents);
        if (prepared2 == null) {
            throw new AssertionError("prepareBeatPairFromStructure failed for 4-bar Hip-Hop First Class->Glamorous");
        }
        // Verify Core 27 styles 15..20 pass TahoeStyleCatalog.containsAny without throwing
        for (int styleId : new int[]{15, 16, 17, 18, 19, 20}) {
            if (!TahoeStyleCatalog.containsAny(TahoePolicySelector.Algorithm.BEAT_MATCHED, styleId)) {
                throw new AssertionError("TahoeStyleCatalog.containsAny must accept Core 27 style " + styleId);
            }
            if (TahoeStyleCatalog.contains(TahoePolicySelector.Algorithm.BEAT_MATCHED, styleId)) {
                throw new AssertionError("Frozen 26 TahoeStyleCatalog.contains must NOT include Core 27 style " + styleId);
            }
        }

        // Case 3: Harumeku (120 BPM) -> Cruel Summer (85 BPM) MUST be rejected (incompatible tempo > 251)
        int badTight = TahoeDuration.pairTempoRelationship(120.0, 85.0) & 0xFF;
        int badExp = TahoeDuration.tempoCompatibilityRelationship(120.0, 85.0, 1) & 0xFF;
        if (badTight <= 251 || badExp <= 251) {
            throw new AssertionError("Expected 120->85 BPM incompatible (>251), got tight=" + badTight + " exp=" + badExp);
        }
    }

    private static java.nio.ByteBuffer loudnessBuf(double[][] timeLevel) {
        var buf = java.nio.ByteBuffer.allocateDirect(timeLevel.length * 16)
                .order(java.nio.ByteOrder.nativeOrder());
        for (int i = 0; i < timeLevel.length; i++) {
            buf.putDouble(i * 16, timeLevel[i][1]);
            buf.putDouble(i * 16 + 8, timeLevel[i][0]);
        }
        return buf;
    }

    private static List<TahoeFlexEvent> barTrack(int bars, double startAtBar, int anchorBar,
                                                 double barSec, int[] sectionBars) {
        double t0 = startAtBar - anchorBar * barSec;
        double beatSec = barSec / 4.0;
        var out = new ArrayList<TahoeFlexEvent>();
        for (int b = 0; b <= bars; b++) {
            boolean sec = false;
            for (int sb : sectionBars) if (sb == b) { sec = true; break; }
            double t = t0 + b * barSec;
            out.add(new TahoeFlexEvent(t, sec ? 3 : 1, 0.9));
            if (b < bars) {
                for (int k = 1; k < 4; k++) {
                    out.add(new TahoeFlexEvent(t + k * beatSec, 0, 0.5));
                }
            }
        }
        return out;
    }

    private static void verifyWave1Core27Regressions() {
        var dummyVocal = List.of(new TahoeClassificationOverlap.VocalRegion(200.0, 201.0, 1));
        // 1) First Class (107 BPM) -> Glamorous (131 BPM) Filtered Style 12 (26B131 base=20.0).
        var fcEvents = barTrack(76, 130.42, 58, 2.244375, new int[]{2, 74});
        var glamEvents = barTrack(40, 8.53, 4, 1.831875, new int[]{0, 16});
        var fcStable = List.of(new TahoeFlexEvent.StableRange(0, 0, fcEvents.get(0).time(), 76));
        var fcSeg = List.of(new TahoeDuration.TempoSegment(0, 77, 107.0));
        var glamStable = List.of(new TahoeFlexEvent.StableRange(0, 0, glamEvents.get(0).time(), 40));
        var glamSeg = List.of(new TahoeDuration.TempoSegment(0, 41, 131.0));
        var glamLoud = loudnessBuf(new double[][]{{20.0, -9.56861264}, {50.0, -10.0}});
        var fcRes = TahoePlanner27.planBeatMatched(
                129.0, fcEvents, fcStable, fcSeg, 173.948, 107.0, Set.of(14), List.of(),
                glamEvents, glamStable, glamSeg, 246.587, 131.0, Set.of(18), dummyVocal,
                null, glamLoud, 2, null, 0, 0, null, null);
        if (fcRes == null || fcRes.styleId() != 12) {
            throw new AssertionError("Expected Core 27 Filtered Style 12 for First Class->Glamorous, got " + fcRes);
        }
        checkClose(19.26571528, fcRes.score(), "Core 27 Style 12 First Class->Glamorous score");
        if (Math.abs(fcRes.candidate().incoming().start() - 8.53) > 1e-3
                || Math.abs(fcRes.candidate().incoming().end() - 37.84) > 1e-3) {
            throw new AssertionError("Unexpected Style 12 incoming region: " + fcRes.candidate().incoming());
        }
        // Short 16-bar track cannot satisfy Style 12's +4 bar shift (must return null, never 8-bar).
        var glamShort = barTrack(16, 8.53, 4, 1.831875, new int[]{0, 16});
        var fcShortRes = TahoePlanner27.planBeatMatched(
                129.0, fcEvents, fcStable, fcSeg, 173.948, 107.0, Set.of(14), List.of(),
                glamShort, List.of(new TahoeFlexEvent.StableRange(0, 0, glamShort.get(0).time(), 16)),
                List.of(new TahoeDuration.TempoSegment(0, 17, 131.0)), 246.587, 131.0, Set.of(18), dummyVocal,
                null, glamLoud, 2, null, 0, 0, null, null);
        if (fcShortRes != null) {
            throw new AssertionError("Style 12 without full shifted 16-bar span must return null, got " + fcShortRes);
        }

        // 2) Style 9 vocal clash gate (Filtered 120 -> 120 BPM, tonalityTag=1).
        var lead120 = barTrack(80, 0.0, 0, 2.0, new int[]{0, 8, 64, 72});
        var follow120 = barTrack(40, 0.0, 0, 2.0, new int[]{0, 16});
        var lStable = List.of(new TahoeFlexEvent.StableRange(0, 0, 0.0, 80));
        var lSeg = List.of(new TahoeDuration.TempoSegment(0, 81, 120.0));
        var fStable = List.of(new TahoeFlexEvent.StableRange(0, 0, 0.0, 40));
        var fSeg = List.of(new TahoeDuration.TempoSegment(0, 41, 120.0));
        var clash = List.of(new TahoeClassificationOverlap.VocalRegion(0.0, 200.0, 4));
        var clashRes = TahoePlanner27.planBeatMatched(
                120.0, lead120, lStable, lSeg, 165.0, 120.0, Set.of(14), clash,
                follow120, fStable, fSeg, 165.0, 120.0, Set.of(18), clash,
                null, null, 0, null, 0, 1, null, null);
        if (clashRes == null || clashRes.styleId() != 8) {
            throw new AssertionError("Style 9 vocal clash must disqualify Style 9 and keep Style 8, got " + clashRes);
        }
        checkClose(20.0 + 0.001 * (clashRes.candidate().outgoing().end() - clashRes.candidate().incoming().end()),
                clashRes.score(), "Core 27 Style 8 score");

        // 3) Pop 16 (out 0, in +2) & Pop 20 (out +2, in +1): base=50.0, outLoud > -15 dB, offset=-0.50/-0.25.
        var popOut16 = barTrack(96, 0.0, 0, 2.0, new int[]{0, 8, 80, 96});
        var popIn = barTrack(40, 0.0, 0, 2.0, new int[]{0, 8});
        var popOut16Stable = List.of(new TahoeFlexEvent.StableRange(0, 0, 0.0, 96));
        var popOut16Seg = List.of(new TahoeDuration.TempoSegment(0, 97, 120.0));
        var popLoudOk = loudnessBuf(new double[][]{{184.0, -10.0}, {188.0, -10.0}, {192.0, -10.0}, {196.0, -10.0}});
        var popLoudLow = loudnessBuf(new double[][]{{184.0, -16.0}, {188.0, -16.0}, {192.0, -16.0}, {196.0, -16.0}});
        var popFollowLoud = loudnessBuf(new double[][]{{10.0, -8.0}, {20.0, -10.0}});
        var p16 = TahoePlanner27.planBeatMatched(
                182.0, popOut16, popOut16Stable, popOut16Seg, 200.0, 120.0, Set.of(14), List.of(),
                popIn, fStable, fSeg, 200.0, 120.0, Set.of(14), dummyVocal,
                popLoudOk, popFollowLoud, 2, null, 0, 0, null, null);
        if (p16 == null || p16.styleId() != 16) {
            throw new AssertionError("Expected Pop Style 16 when out+2 exceeds 96 bars, got " + p16);
        }
        checkClose(184.0, p16.candidate().outgoing().start(), "Style 16 outgoing start (shift 0)");
        checkClose(192.0, p16.candidate().outgoing().end(), "Style 16 outgoing end (shift 0)");
        checkClose(12.0, p16.candidate().incoming().start(), "Style 16 incoming start (shift +2)");
        checkClose(20.0, p16.candidate().incoming().end(), "Style 16 incoming end (shift +2)");
        checkClose(40.172, p16.score(), "Style 16 base=50.0 * offset(-0.50) ratio=0.80");

        var p16Low = TahoePlanner27.planBeatMatched(
                182.0, popOut16, popOut16Stable, popOut16Seg, 200.0, 120.0, Set.of(14), List.of(),
                popIn, fStable, fSeg, 200.0, 120.0, Set.of(14), dummyVocal,
                popLoudLow, popFollowLoud, 2, null, 0, 0, null, null);
        if (p16Low != null) {
            throw new AssertionError("Pop with outgoing loudness <= -15 dB must return null, got " + p16Low);
        }

        // Force Style 20 only: [160..192] passes |slope|<1, [184..192] averages -15.2 dB (fails S16), [188..196] averages -14.0 dB (passes S20).
        var popOut20 = barTrack(98, 0.0, 0, 2.0, new int[]{0, 8, 80, 96});
        var popOut20Stable = List.of(new TahoeFlexEvent.StableRange(0, 0, 0.0, 98));
        var popOut20Seg = List.of(new TahoeDuration.TempoSegment(0, 99, 120.0));
        var popLoudS20 = loudnessBuf(new double[][]{
                {160.0, -14.0}, {168.0, -14.0}, {176.0, -14.0},
                {184.0, -17.0}, {186.0, -17.0},
                {188.0, -14.0}, {190.0, -14.0}, {192.0, -14.0}, {196.0, -14.0}});
        var p20 = TahoePlanner27.planBeatMatched(
                182.0, popOut20, popOut20Stable, popOut20Seg, 200.0, 120.0, Set.of(14), List.of(),
                popIn, fStable, fSeg, 200.0, 120.0, Set.of(14), dummyVocal,
                popLoudS20, popFollowLoud, 2, null, 0, 0, null, null);
        if (p20 == null || p20.styleId() != 20) {
            throw new AssertionError("Expected Pop Style 20 when S16 fails -15 dB gate, got " + p20);
        }
        checkClose(188.0, p20.candidate().outgoing().start(), "Style 20 outgoing start (shift +2)");
        checkClose(196.0, p20.candidate().outgoing().end(), "Style 20 outgoing end (shift +2)");
        checkClose(10.0, p20.candidate().incoming().start(), "Style 20 incoming start (shift +1)");
        checkClose(18.0, p20.candidate().incoming().end(), "Style 20 incoming end (shift +1)");
        checkClose(40.178, p20.score(), "Style 20 base=50.0 * offset(-0.25) ratio=0.80");
    }

    private static void verifyWave2Core27Regressions() {
        // D2-02: mode=2(52,89) + main/descendants allow override across all 4 Core 27 Beat families.
        var dance17 = new TahoeGenreRule.GenreTree("17", Set.of(), Set.of("17"));
        var denied5NoOverride = new TahoeGenreRule.GenreTree("5", Set.of(), Set.of("5", "17"));
        var mainOverride = new TahoeGenreRule.GenreTree("17", Set.of(), Set.of("5", "17"));
        var descOverride = new TahoeGenreRule.GenreTree("5", Set.of("17"), Set.of("5", "17"));
        var empty = new TahoeGenreRule.GenreTree(null, Set.of(), Set.of());
        var pop14 = new TahoeGenreRule.GenreTree("14", Set.of(), Set.of("14"));
        var hh18 = new TahoeGenreRule.GenreTree("18", Set.of(), Set.of("18"));
        if (TahoePlanner27.allowsStrategy(TahoePlanner27.StrategyFamily.BEAT_MATCHED_DANCE, denied5NoOverride, dance17)
                || !TahoePlanner27.allowsStrategy(TahoePlanner27.StrategyFamily.BEAT_MATCHED_DANCE, mainOverride, dance17)
                || !TahoePlanner27.allowsStrategy(TahoePlanner27.StrategyFamily.BEAT_MATCHED_DANCE, descOverride, dance17)
                || TahoePlanner27.allowsStrategy(TahoePlanner27.StrategyFamily.BEAT_MATCHED_DANCE, null, dance17)
                || TahoePlanner27.allowsStrategy(TahoePlanner27.StrategyFamily.BEAT_MATCHED_DANCE, empty, dance17)) {
            throw new AssertionError("D2-02 Dance mode=2 + override check failed");
        }
        if (TahoePlanner27.allowsStrategy(TahoePlanner27.StrategyFamily.BEAT_MATCHED_FILTERED, pop14, pop14)
                || !TahoePlanner27.allowsStrategy(TahoePlanner27.StrategyFamily.BEAT_MATCHED_FILTERED, pop14, hh18)
                || !TahoePlanner27.allowsStrategy(TahoePlanner27.StrategyFamily.BEAT_MATCHED_POP, pop14, pop14)) {
            throw new AssertionError("D2-02 Filtered/Pop pure-Pop exclusion failed");
        }
        if (TahoePlanner27.allowsStrategy(TahoePlanner27.StrategyFamily.BEAT_MATCHED_HIPHOP,
                new TahoeGenreRule.GenreTree("5", Set.of(), Set.of("5", "18")), hh18)
                || TahoePlanner27.allowsStrategy(TahoePlanner27.StrategyFamily.BEAT_MATCHED_POP,
                new TahoeGenreRule.GenreTree("5", Set.of(), Set.of("5", "14")), pop14)) {
            throw new AssertionError("D2-02 HipHop/Pop must enforce mode=2 deny");
        }

        // D2-07 / D4-05 / D4-07: Dance Style 17 requires identical tonality bit (2),
        // rejects Style 9 bit (1), and applies trailing loudness even on instrumental tracks.
        var danceLead = barTrack(96, 0.0, 0, 2.0, new int[]{0, 8, 80});
        var danceFollow = barTrack(40, 0.0, 0, 2.0, new int[]{0, 16});
        var dlStable = List.of(new TahoeFlexEvent.StableRange(0, 0, 0.0, 96));
        var dlSeg = List.of(new TahoeDuration.TempoSegment(0, 97, 120.0));
        var dfStable = List.of(new TahoeFlexEvent.StableRange(0, 0, 0.0, 40));
        var dfSeg = List.of(new TahoeDuration.TempoSegment(0, 41, 120.0));
        var danceLoud = loudnessBuf(new double[][]{{10.0, -8.0}, {24.0, -8.0}, {40.0, -10.0}, {56.0, -10.0}});
        var danceClash = List.of(new TahoeClassificationOverlap.VocalRegion(0.0, 200.0, 4));
        var d19 = TahoePlanner27.planBeatMatched(
                120.0, danceLead, dlStable, dlSeg, 200.0, 120.0, dance17, danceClash,
                danceFollow, dfStable, dfSeg, 203.0, 120.0, dance17, danceClash,
                null, danceLoud, 4, null, 0, TahoePlanner27.TONALITY_STYLE9_COMPATIBLE, null, null);
        if (d19 == null || d19.styleId() != 19) {
            throw new AssertionError("Style 17 must reject Style 9 compatible-only tonality tag, got " + d19);
        }
        var d17 = TahoePlanner27.planBeatMatched(
                120.0, danceLead, dlStable, dlSeg, 200.0, 120.0, dance17, List.of(),
                danceFollow, dfStable, dfSeg, 203.0, 120.0, dance17, List.of(),
                null, danceLoud, 4, null, 0, TahoePlanner27.TONALITY_STYLE17_IDENTICAL, null, null);
        if (d17 == null || d17.styleId() != 17) {
            throw new AssertionError("Style 17 must accept identical tonality bit (2), got " + d17);
        }
        checkClose(60.160, d17.score(), "D4-05/D4-07 Style 17 instrumental score (75 * 0.80 + 0.160)");

        // D4-04 / D4-07: Hip-Hop Style 18 3-bar incoming scales by scaledInBars/4 (0.75) without vocals.
        var hhOut18 = barTrack(96, 0.0, 0, 2.0, new int[]{0, 8, 80, 96});
        var hhOut18Stable = List.of(new TahoeFlexEvent.StableRange(0, 0, 0.0, 96));
        var hhOut18Seg = List.of(new TahoeDuration.TempoSegment(0, 97, 120.0));
        var hhIn3 = barTrack(40, 0.0, 0, 2.0, new int[]{3});
        var hhIn3Loud = loudnessBuf(new double[][]{{2.0, -8.0}, {8.0, -10.0}});
        var h18 = TahoePlanner27.planBeatMatched(
                182.0, hhOut18, hhOut18Stable, hhOut18Seg, 200.0, 120.0, hh18, List.of(),
                hhIn3, dfStable, dfSeg, 200.0, 120.0, hh18, List.of(),
                null, hhIn3Loud, 2, null, 0, 0, null, null);
        if (h18 == null || h18.styleId() != 18) {
            throw new AssertionError("Expected Hip-Hop Style 18 (out+1 exceeds 96 bars), got " + h18);
        }
        checkClose(60.186, h18.score(), "D4-04/D4-07 Style 18 3-bar score (100 * 0.75 * 0.80 + 0.186)");

        // D4-04: Hip-Hop Style 15 (out+1, in+1) uses offset=-0.25 ([8..16]/[16..24]) instead of [10..18].
        var hhOut15 = barTrack(97, 0.0, 0, 2.0, new int[]{0, 8, 80, 96});
        var hhOut15Stable = List.of(new TahoeFlexEvent.StableRange(0, 0, 0.0, 97));
        var hhOut15Seg = List.of(new TahoeDuration.TempoSegment(0, 98, 120.0));
        var hhIn4 = barTrack(40, 0.0, 0, 2.0, new int[]{0, 8});
        var hhOffsetLoud = loudnessBuf(new double[][]{{8.5, -4.0}, {14.0, -10.0}, {20.0, -10.0}});
        var h15 = TahoePlanner27.planBeatMatched(
                186.0, hhOut15, hhOut15Stable, hhOut15Seg, 200.0, 120.0, hh18, List.of(),
                hhIn4, dfStable, dfSeg, 200.0, 120.0, hh18, List.of(),
                null, hhOffsetLoud, 3, null, 0, 0, null, null);
        if (h15 == null || h15.styleId() != 15) {
            throw new AssertionError("Expected Hip-Hop Style 15 when minOutgoingStart=186 rejects S18, got " + h15);
        }
        checkClose(186.0, h15.candidate().outgoing().start(), "Style 15 outgoing start (shift +1)");
        checkClose(10.0, h15.candidate().incoming().start(), "Style 15 incoming start (shift +1)");
        checkClose(70.176, h15.score(), "D4-04 Style 15 offset(-0.25) score (100 * 0.70 + 0.176)");

        // D1-08: implied trailing downbeat (Core 27 only) appends when trailingBeats == beatsPerBar - 1 && <= dur.
        var trailing4 = List.of(
                new TahoeFlexEvent(0.0, 1, 0.9),
                new TahoeFlexEvent(0.5, 0, 0.5),
                new TahoeFlexEvent(1.0, 0, 0.5),
                new TahoeFlexEvent(1.5, 0, 0.5),
                new TahoeFlexEvent(2.0, 1, 0.9),
                new TahoeFlexEvent(2.5, 0, 0.5),
                new TahoeFlexEvent(3.0, 0, 0.5),
                new TahoeFlexEvent(3.5, 0, 0.5));
        var extOk = TahoeFlexEvent.withImpliedTrailingDownbeat27(trailing4, 4.5);
        if (extOk.size() != 9 || extOk.get(8).scale() != 1 || Math.abs(extOk.get(8).time() - 4.0) > 1e-9) {
            throw new AssertionError("D1-08 must append implied trailing downbeat at 4.0s, got " + extOk);
        }
        var extPast = TahoeFlexEvent.withImpliedTrailingDownbeat27(trailing4, 3.8);
        if (extPast.size() != 8) {
            throw new AssertionError("D1-08 must not append implied downbeat past songDuration");
        }
        // C27-10: when trailingBeats > beatsPerBar - 1, promote existing beat at lastDownbeat + beatsPerBar.
        var trailing5 = new ArrayList<>(trailing4);
        trailing5.add(new TahoeFlexEvent(4.0, 0, 0.5));
        var promoted = TahoeFlexEvent.withImpliedTrailingDownbeat27(trailing5, 4.5);
        if (promoted.size() != 9 || promoted.get(8).scale() != 1) {
            throw new AssertionError("C27-10 must promote existing beat at lastDownbeat+beatsPerBar, got " + promoted);
        }

        // D4-06: selectWeighted breaks exact score ties by styleId ascending independent of input order.
        var tieLane = new TahoeDuration.ScheduleLane(List.of(
                new TahoeDuration.ScheduleStep(0, 1, 0, 1, 0, 1)));
        var tieSched = new TahoeDuration.ScheduleProbe(0, tieLane, tieLane);
        var tieA = new TahoePlanner27.Result(TahoePlanner27.StrategyFamily.BEAT_MATCHED_HIPHOP, 18, 50.0, null, List.of(), List.of(), tieSched);
        var tieB = new TahoePlanner27.Result(TahoePlanner27.StrategyFamily.BEAT_MATCHED_HIPHOP, 15, 50.0, null, List.of(), List.of(), tieSched);
        if (TahoePlanner27.selectWeighted(0L, List.of(tieA, tieB)).styleId() != 15) {
            throw new AssertionError("D4-06 exact score tie must order lower styleId (15) first");
        }
        // C27-17: all resolved lane ramps must be clamped within [regionStartSec, regionEndSec].
        for (int sid : new int[]{8, 9, 12, 15, 16, 17, 18, 19, 20}) {
            var def = TahoeStyleCatalog27.byId(sid);
            for (boolean outLane : new boolean[]{true, false}) {
                for (var r : TahoeStyleCatalog27.resolveLaneRamps(def, outLane, 100.0, 108.0, 120.0, 0.5)) {
                    if (r.startSec() < 100.0 - 1e-9 || r.endSec() > 108.0 + 1e-9 || r.endSec() < r.startSec() - 1e-9) {
                        throw new AssertionError("C27-17 ramp out of region bounds for style " + sid + ": " + r);
                    }
                }
            }
        }
        // C26-15: arming TahoeLaneDsp at a non-zero position must seed initial gain immediately.
        var laneDsp = new TahoeLaneDsp(2, 48000);
        laneDsp.process(new float[256], 128); // advance position to 128 (non-zero)
        var tl = TahoeLaneTimeline.of(List.of(
                new TahoeLaneTimeline.Key(128, 0.0, 0.0, 0.0),
                new TahoeLaneTimeline.Key(48000, 1.0, 0.0, 0.0)));
        laneDsp.setTimeline(tl);
        laneDsp.setTimelinePosition(128, 1.0);
        var buf = new float[256];
        Arrays.fill(buf, 1.0f);
        laneDsp.process(buf, 128);
        if (Math.abs(buf[0]) > 1e-3f) {
            throw new AssertionError("C26-15 non-zero timeline arm must seed initial gain=0, got sample0=" + buf[0]);
        }

        // Repeater buffer sizing & smooth entry: 45 BPM 2-beat loop must not clip repBufL,
        // and loop entry must crossfade smoothly (no instantaneous dry->wet step on capture end).
        var repRamps = List.of(
                new TahoeStyleCatalog27.ResolvedRamp("REMIX_FX", "remixfx_beats_per_minute",
                        0.0, 10.0, 45.0, 45.0, TahoeStyleCatalog27.Curve.LINEAR),
                new TahoeStyleCatalog27.ResolvedRamp("REMIX_FX", "remixfx_repeater_on",
                        0.0, 10.0, 1.0, 1.0, TahoeStyleCatalog27.Curve.LINEAR),
                new TahoeStyleCatalog27.ResolvedRamp("REMIX_FX", "remixfx_repeater_rate",
                        0.0, 10.0, 2.0, 2.0, TahoeStyleCatalog27.Curve.LINEAR),
                new TahoeStyleCatalog27.ResolvedRamp("REMIX_FX", "remixfx_repeater_mix",
                        0.0, 10.0, 1.0, 1.0, TahoeStyleCatalog27.Curve.LINEAR));
        var repDsp = new TahoeDsp27(8000, repRamps);
        // 2 beats at 45 BPM, 8000 Hz = 21333 frames (> 2.5s maxDelaySamples=20000).
        int loopFrames = (int) Math.round(2.0 * 60.0 * 8000.0 / 45.0);
        float[] repPcm = new float[(loopFrames + 500) * 2];
        for (int k = 100; k < 120; k++) {
            repPcm[k * 2] = 0.8f;
            repPcm[k * 2 + 1] = 0.8f;
        }
        repDsp.processStereo(repPcm, 0, loopFrames + 500, 0.0, 1.0);
        float echoed = Math.abs(repPcm[(loopFrames + 110) * 2]);
        if (echoed < 0.4f) {
            throw new AssertionError("45 BPM 2-beat repeater must allocate full buffer without clipping, got echoed=" + echoed);
        }
    }
}
