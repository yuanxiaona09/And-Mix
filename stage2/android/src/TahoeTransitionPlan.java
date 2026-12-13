package dev.amautomix.diagnostics;

import java.util.List;
import java.util.Objects;

/** One immutable transition plan: the only contract between the decision layer
 *  (policy/recipe selection) and the execution layer (rates, filters, gains,
 *  mixing). A pair occurrence freezes exactly one plan; a later publication can
 *  only replace it before the executor arms.
 *
 * <p>Field correspondence to macOS {@code SmartTransitionSongData}:
 * <ul>
 *   <li>{@code regions}/{@code endpoints} — transition start/end and pivot;</li>
 *   <li>{@code outgoingRates}/{@code incomingRates} — {@code speedRampMappings};</li>
 *   <li>{@code gains}/{@code effects}/{@code automations} — {@code AudioMix};</li>
 *   <li>{@code offset} — {@code advanceTimeForOverlappedPlayback}.</li>
 * </ul>
 */
record TahoeTransitionPlan(
        TahoePolicySelector.Algorithm algorithm,
        int style,
        int lead,
        int follow,
        Regions regions,
        Endpoints endpoints,
        List<TahoeDuration.RateRamp> outgoingRates,
        List<TahoeDuration.RateRamp> incomingRates,
        List<TahoeDuration.StyleEightGain> gains,
        List<TahoeDuration.StyleEightEffect> effects,
        List<TahoeDuration.SmartAutomation> automations,
        TahoeSmartClockPlan.PlaybackEndState outgoingEndState,
        TahoeSmartClockPlan.PlaybackEndState incomingEndState,
        double pivot,
        double offset,
        DspRecipe27 dspRecipe27) {

    record DspRecipe27(List<TahoeStyleCatalog27.ResolvedRamp> outgoingRamps,
                       List<TahoeStyleCatalog27.ResolvedRamp> incomingRamps) {
        DspRecipe27 {
            outgoingRamps = List.copyOf(outgoingRamps);
            incomingRamps = List.copyOf(incomingRamps);
        }

        List<TahoeStyleCatalog27.ResolvedRamp> ramps(int lane) {
            return lane == 0 ? outgoingRamps : incomingRamps;
        }
    }

    /** Song-time windows for both lanes. */
    record Regions(double outgoingStart, double outgoingEnd,
                   double incomingStart, double incomingEnd) {
        Regions {
            if (!Double.isFinite(outgoingStart) || !Double.isFinite(outgoingEnd)
                    || !Double.isFinite(incomingStart) || !Double.isFinite(incomingEnd)
                    || outgoingEnd < outgoingStart || incomingEnd < incomingStart)
                throw new IllegalArgumentException("Invalid transition regions");
        }
    }

    /** Renderer offsets of the resolved recipe; zero for Smart (staged later). */
    record Endpoints(long leadStartUs, long followStartUs, long followEndUs) {
        Endpoints {
            if (leadStartUs < 0 || followStartUs < 0 || followEndUs < followStartUs)
                throw new IllegalArgumentException("Invalid transition endpoints");
        }
    }

    TahoeTransitionPlan {
        Objects.requireNonNull(algorithm);
        Objects.requireNonNull(regions);
        Objects.requireNonNull(endpoints);
        if (!Double.isFinite(pivot) || !Double.isFinite(offset))
            throw new IllegalArgumentException("Invalid pivot/offset");
        outgoingRates = outgoingRates == null ? List.of() : List.copyOf(outgoingRates);
        incomingRates = incomingRates == null ? List.of() : List.copyOf(incomingRates);
        gains = gains == null ? List.of() : List.copyOf(gains);
        effects = effects == null ? List.of() : List.copyOf(effects);
        automations = automations == null ? List.of() : List.copyOf(automations);
    }

    TahoeTransitionPlan(TahoePolicySelector.Algorithm algorithm, int style, int lead, int follow,
                        Regions regions, Endpoints endpoints,
                        List<TahoeDuration.RateRamp> outgoingRates,
                        List<TahoeDuration.RateRamp> incomingRates,
                        List<TahoeDuration.StyleEightGain> gains,
                        List<TahoeDuration.StyleEightEffect> effects,
                        List<TahoeDuration.SmartAutomation> automations,
                        TahoeSmartClockPlan.PlaybackEndState outgoingEndState,
                        TahoeSmartClockPlan.PlaybackEndState incomingEndState,
                        double pivot, double offset) {
        this(algorithm, style, lead, follow, regions, endpoints, outgoingRates, incomingRates,
                gains, effects, automations, outgoingEndState, incomingEndState, pivot, offset, null);
    }

    static TahoeTransitionPlan beat(TahoeBeatMatchedPlan plan,
                                    TahoeSmartClockPlan.PlaybackEndState outgoingEnd,
                                    TahoeSmartClockPlan.PlaybackEndState incomingEnd) {
        return beat(plan, outgoingEnd, incomingEnd, null);
    }

    static TahoeTransitionPlan beat(TahoeBeatMatchedPlan plan,
                                    TahoeSmartClockPlan.PlaybackEndState outgoingEnd,
                                    TahoeSmartClockPlan.PlaybackEndState incomingEnd,
                                    DspRecipe27 dspRecipe27) {
        Objects.requireNonNull(plan);
        var regions = new Regions(plan.outgoing().songStart(), plan.outgoing().songEnd(),
                plan.incoming().songStart(), plan.incoming().songEnd());
        if (dspRecipe27 != null) {
            outgoingEnd = plan.outgoing().playbackEndState();
            incomingEnd = plan.incoming().playbackEndState();
        }
        return new TahoeTransitionPlan(TahoePolicySelector.Algorithm.BEAT_MATCHED, plan.style(),
                plan.lead(), plan.follow(), regions,
                new Endpoints(plan.leadStartUs(), plan.followStartUs(), plan.followEndUs()),
                plan.outgoingRates(), plan.incomingRates(), plan.gains(), plan.effects(), List.of(),
                outgoingEnd, incomingEnd,
                regions.incomingStart(),
                plan.incoming().transitionStart() - plan.outgoing().transitionStart(), dspRecipe27);
    }

    static TahoeTransitionPlan smart(int lead, int follow, int style,
                                     TahoeSmartCrossFade.StylingRegions regions,
                                     List<TahoeDuration.SmartAutomation> automations,
                                     TahoeSmartClockPlan.PlaybackEndState outgoingEnd,
                                     TahoeSmartClockPlan.PlaybackEndState incomingEnd) {
        Objects.requireNonNull(regions);
        var windows = new Regions(regions.outgoingStart(), regions.outgoingEnd(),
                regions.incomingStart(), regions.incomingEnd());
        return new TahoeTransitionPlan(TahoePolicySelector.Algorithm.SMART, style, lead, follow,
                windows, new Endpoints(0, 0, 0), List.of(), List.of(), List.of(), List.of(),
                automations, outgoingEnd, incomingEnd,
                windows.incomingStart(), windows.incomingStart() - windows.outgoingStart());
    }

    static TahoeTransitionPlan deadAir(TahoeBeatMatchedPlan plan,
                                       TahoeSmartClockPlan.PlaybackEndState outgoingEndState,
                                       TahoeSmartClockPlan.PlaybackEndState incomingEndState) {
        Objects.requireNonNull(plan);
        var windows = new Regions(plan.outgoing().songStart(), plan.outgoing().songEnd(),
                plan.incoming().songStart(), plan.incoming().songEnd());
        return new TahoeTransitionPlan(TahoePolicySelector.Algorithm.DEAD_AIR, plan.style(),
                plan.lead(), plan.follow(), windows,
                new Endpoints(plan.leadStartUs(), plan.followStartUs(), plan.followEndUs()),
                List.of(), List.of(), plan.gains(), List.of(), List.of(),
                outgoingEndState, incomingEndState,
                windows.incomingStart(), windows.incomingStart() - windows.outgoingStart());
    }

    static TahoeTransitionPlan regionsOnly(TahoePolicySelector.Algorithm algorithm, int style,
                                           int lead, int follow,
                                           double outgoingStart, double outgoingEnd,
                                           double incomingStart, double incomingEnd) {
        return regionsOnly(algorithm, style, lead, follow, outgoingStart, outgoingEnd,
                incomingStart, incomingEnd, null, null);
    }

    static TahoeTransitionPlan regionsOnly(TahoePolicySelector.Algorithm algorithm, int style,
                                           int lead, int follow,
                                           double outgoingStart, double outgoingEnd,
                                           double incomingStart, double incomingEnd,
                                           TahoeSmartClockPlan.PlaybackEndState outgoingEndState,
                                           TahoeSmartClockPlan.PlaybackEndState incomingEndState) {
        var windows = new Regions(outgoingStart, outgoingEnd, incomingStart, incomingEnd);
        return new TahoeTransitionPlan(algorithm, style, lead, follow, windows,
                new Endpoints(0, 0, 0), List.of(), List.of(), List.of(), List.of(), List.of(),
                outgoingEndState, incomingEndState,
                windows.incomingStart(), windows.incomingStart() - windows.outgoingStart());
    }

    TahoeTimeMapping outgoingMapping() { return TahoeTimeMapping.ofLane(this, 0); }
    TahoeTimeMapping incomingMapping() { return TahoeTimeMapping.ofLane(this, 1); }

    /** Output seconds the outgoing lane's planned song window occupies. */
    double outgoingOutputEnd(double outputOrigin) {
        return outputOrigin + TahoeBeatRatePlan.of(outgoingRates)
                .durationFor(regions.outgoingStart(), regions.outgoingEnd());
    }

    /** Output seconds the incoming lane's planned song window occupies. */
    double incomingOutputEnd(double outputOrigin) {
        return outputOrigin + TahoeBeatRatePlan.of(incomingRates)
                .durationFor(regions.incomingStart(), regions.incomingEnd());
    }

    String describe() {
        return "algorithm=" + algorithm + " style=" + style + " lead=" + lead + " follow=" + follow
                + " outgoing=" + fmt(regions.outgoingStart()) + "-" + fmt(regions.outgoingEnd())
                + " incoming=" + fmt(regions.incomingStart()) + "-" + fmt(regions.incomingEnd())
                + " outgoingRates=" + outgoingRates.size() + " incomingRates=" + incomingRates.size()
                + " gains=" + gains.size() + " effects=" + effects.size()
                + " automations=" + automations.size()
                + " pivot=" + fmt(pivot) + " offset=" + fmt(offset)
                + " outgoingEndState=" + describe(outgoingEndState)
                + " incomingEndState=" + describe(incomingEndState);
    }

    private static String describe(TahoeSmartClockPlan.PlaybackEndState state) {
        return state == null ? "absent" : fmt(state.song()) + "/" + fmt(state.stretchedSong());
    }

    private static String fmt(double value) {
        return Double.isFinite(value) ? String.format(java.util.Locale.ROOT, "%.3f", value) : "?";
    }
}
