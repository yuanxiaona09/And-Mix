package dev.amautomix.diagnostics;

/**
 * macOS 25G83 Smart transition recipe data model.
 *
 * <p>Field names and order are pinned from the 25G83 Swift metadata by
 * {@code verify_swift_transition_model.py}, {@code verify_swift_schedule_model.py}
 * and {@code verify_swift_scheduler_model.py}.  This type only carries the
 * extracted layout; it intentionally has no decision logic while the
 * {@code complexity -> Schedule} branch is still unrecovered.
 *
 * <pre>
 * FullSmartTransitionData        : transitionDuration, transitionStartTime,
 *                                  transitionEndTime, transitionPlaybackEndState,
 *                                  transitionProvided, transitionStrategy
 * SmartTransitionSongData        : speedRampMappings, advanceTimeForOverlappedPlayback,
 *                                  transitionStartTime, transitionEndTime,
 *                                  transitionPivotPoint,
 *                                  averagePlaybackRateAsDominantTrack, downbeats
 * SmartTransitionRequestSongData : identifier, transitionInfo, isSpatialized,
 *                                  isSubscriptionAsset, isMissingEditList,
 *                                  loadedAssetDuration, currentSourceTime, safetyMargin
 * </pre>
 */
final class TahoeSmartRecipe {
    private TahoeSmartRecipe() {}

    /** {@code Transition.Schedule} (25G83 planner reflection order). */
    enum Schedule { FALLBACK, CROSS_FADE, CROSS_FADE_WITH_EFFECTS,
                    TIME_STRETCHED_CROSS_FADE_WITH_EFFECTS }

    /** {@code MFSmartTransitionParameters.Complexity} (25G83 framework reflection). */
    enum Complexity { FULL, SIMPLIFIED }

    /** {@code Strategy.algorithm} (25G83 planner reflection order). */
    enum Algorithm { BEAT_MATCHED_FILTERED_CROSS_FADE, SMART_CROSS_FADE,
                     DEAD_AIR_REMOVAL, FALLBACK_CROSS_FADE }

    /** {@code SmartTransitionSongTime}: sourceTime, targetTime. */
    record SongTime(double sourceTime, double targetTime) {}

    /** {@code SmartTransitionAlignmentTime}: transitionTime, outgoingSongTime, incomingSongTime. */
    record AlignmentTime(double transitionTime, double outgoingSongTime, double incomingSongTime) {}

    /** {@code SynchronizedPlaybackTimeRange}. */
    record SynchronizedPlaybackTimeRange(Object outgoingSongTimeRange,
                                         Object stretchedOutgoingSongTimeRange,
                                         Object incomingSongTimeRange,
                                         Object stretchedIncomingSongTimeRange,
                                         Object transitionTimeRange) {}

    /** {@code FullSmartTransitionData}. */
    record FullTransitionData(double transitionDuration,
                              AlignmentTime transitionStartTime,
                              AlignmentTime transitionEndTime,
                              SongTime transitionPlaybackEndState,
                              boolean transitionProvided,
                              String transitionStrategy) {}

    /** {@code SmartTransitionSongData}. */
    record SongData(Object speedRampMappings,
                    Double advanceTimeForOverlappedPlayback,
                    AlignmentTime transitionStartTime,
                    AlignmentTime transitionEndTime,
                    AlignmentTime transitionPivotPoint,
                    double averagePlaybackRateAsDominantTrack,
                    Object downbeats) {}

    /** {@code SmartTransitionRequestSongData}. */
    record RequestSongData(String identifier,
                           Object transitionInfo,
                           boolean isSpatialized,
                           boolean isSubscriptionAsset,
                           boolean isMissingEditList,
                           Double loadedAssetDuration,
                           Double currentSourceTime,
                           Double safetyMargin) {}

    /** {@code Strategy}. */
    record Strategy(Algorithm algorithm, int styleID) {}

    /** {@code Summary}. */
    record Summary(Strategy strategy,
                   Object outgoingSongTimeRange,
                   Object incomingSongTimeRange,
                   Object musicalCompatibility,
                   Object timingAccuracy) {}

    /** {@code Transition}. */
    record Transition(Summary summary, Schedule schedule, Object audioGraph) {}

    /** {@code SmartTransitionData}. */
    record SmartTransitionData(FullTransitionData fullTransitionData,
                               Object outgoingSongAudioMix,
                               Object incomingSongAudioMix,
                               Object outgoingSongTransitionData,
                               Object incomingSongTransitionData) {}

    /** Data-layer bridge from a resolved clock plan to the macOS recipe fields.
     *  The schedule/strategy decision is supplied by the caller; this bridge
     *  deliberately does not invent it. */
    record ClockBinding(AlignmentTime start, AlignmentTime end,
                        SongTime playbackEndState, double transitionDuration) {}

    static ClockBinding bind(TahoeSmartClockPlan plan) {
        if (plan == null) return null;
        var outgoing = plan.outgoingOrigin();
        var incoming = plan.incomingOrigin();
        var start = new AlignmentTime(plan.transitionStart(), outgoing.song(), incoming.song());
        var end = new AlignmentTime(plan.transitionEnd(),
                plan.outgoingEndState().song(), plan.incomingEndState().song());
        var playbackEndState = new SongTime(plan.outgoingEndState().song(),
                plan.outgoingEndState().stretchedSong());
        return new ClockBinding(start, end, playbackEndState,
                plan.transitionEnd() - plan.transitionStart());
    }

    static FullTransitionData fullTransitionData(ClockBinding binding, String strategy) {
        if (binding == null) return null;
        return new FullTransitionData(binding.transitionDuration(), binding.start(), binding.end(),
                binding.playbackEndState(), true, strategy);
    }

    static Transition transition(ClockBinding binding, Schedule schedule,
                                 Algorithm algorithm, int styleId) {
        if (binding == null) return null;
        var strategy = new Strategy(algorithm, styleId);
        var summary = new Summary(strategy, null, null, null, null);
        return new Transition(summary, schedule, null);
    }

    /** {@code LoudnessSample}: value, songTime. */
    record LoudnessSample(double value, double songTime) {}

    /** {@code LoudnessSampleRange}: samples. */
    record LoudnessSampleRange(java.util.List<LoudnessSample> samples) {}

    /** {@code LoudnessMap}: sampleRange. */
    record LoudnessMap(LoudnessSampleRange sampleRange) {}

    /** {@code LinearRegressionObservation}: x, y (used by the trend slope). */
    record LinearRegressionObservation(double x, double y) {}
}
