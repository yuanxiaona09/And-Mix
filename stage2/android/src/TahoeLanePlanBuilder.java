package dev.amautomix.diagnostics;

import java.util.ArrayList;
import java.util.List;

/** Converts a resolved {@link TahoeBeatMatchedPlan} into one lane's absolute-frame
 *  automation.
 *
 *  <p>Gain ramps ({@code StyleEightGain}) are authored on the transition clock;
 *  filter effects ({@code StyleEightEffect}) are authored on the lane's song
 *  clock. Both are sampled on the lane's own output-frame clock using an
 *  explicit anchor and the executed stepped rate, so a stretched lane applies
 *  its filters at the audible song position instead of treating output seconds
 *  as song seconds.
 *
 *  <p>Anchors are owned by the control plane: {@code anchorFrame} is the lane
 *  frame that corresponds to transition time 0, and {@code songAtAnchor} is that
 *  lane's song position in seconds at the same instant.
 */
final class TahoeLanePlanBuilder {
    private static final int MIN_STEP_FRAMES = 64;
    private static final int TARGET_STEP_HZ = 100; // 10 ms between keys

    private TahoeLanePlanBuilder() {}

    private static TahoeBeatRatePlan rates(TahoeTransitionPlan plan, int lane) {
        return TahoeBeatRatePlan.of(lane == 0 ? plan.outgoingRates() : plan.incomingRates());
    }

    private static double songAt(TahoeBeatRatePlan rates, double songAtAnchor, double transition) {
        if (transition <= 0) return songAtAnchor;
        return rates.songAtOutput(songAtAnchor, transition);
    }

    private static double transitionAt(TahoeBeatRatePlan rates, double songAtAnchor, double song) {
        if (song <= songAtAnchor) return 0;
        return rates.durationFor(songAtAnchor, song);
    }

    /** Phase 2 DSP-only lane: keys are indexed directly in song frames
     *  (round(songSeconds * outputRate)), matching TahoeAudioProcessor's
     *  songFrame lookup. Gain stays 1.0 because PlayerAudioFadeControl owns gain. */
    static TahoeLaneTimeline buildDsp(TahoeTransitionPlan plan, int lane,
                                      long anchorFrame, int outputRate, double songAtAnchor) {
        if (plan == null || (lane != 0 && lane != 1) || outputRate <= 0
                || anchorFrame < 0 || !Double.isFinite(songAtAnchor)) {
            return null;
        }
        List<TahoeDuration.StyleEightEffect> gainEffects = new ArrayList<>();
        List<TahoeDuration.StyleEightEffect> lowPass = new ArrayList<>();
        List<TahoeDuration.StyleEightEffect> highPass = new ArrayList<>();
        for (var effect : plan.effects()) {
            if (effect.lane() != lane) continue;
            if (effect.kind() == 0) gainEffects.add(effect);
            else if (effect.kind() == 1) lowPass.add(effect);
            else if (effect.kind() == 2) highPass.add(effect);
        }
        if (gainEffects.isEmpty() && lowPass.isEmpty() && highPass.isEmpty()) return null;

        double endSong = songAtAnchor;
        for (var effect : gainEffects) endSong = Math.max(endSong, effect.end());
        for (var effect : lowPass) endSong = Math.max(endSong, effect.end());
        for (var effect : highPass) endSong = Math.max(endSong, effect.end());
        long songSpanFrames = Math.max(1L, (long) Math.ceil((endSong - songAtAnchor) * outputRate));
        long endFrame = anchorFrame + songSpanFrames;
        int step = Math.max(MIN_STEP_FRAMES, outputRate / TARGET_STEP_HZ);

        List<TahoeLaneTimeline.Key> keys = new ArrayList<>();
        for (long frame = anchorFrame; frame < endFrame; frame += step) {
            double song = songAtAnchor + (frame - anchorFrame) / (double) outputRate;
            double g = gainEffects.isEmpty() ? 1.0 : sampleGain(gainEffects, song);
            keys.add(new TahoeLaneTimeline.Key(frame, g,
                    sample(lowPass, song, 1), sample(highPass, song, 2)));
        }
        // 25G83 holds the final automation value when the placement ends;
        // bypass happens on fade-reset (bypa=1), not by ramping early.
        double endGain = gainEffects.isEmpty() ? 1.0 : sampleGain(gainEffects, endSong);
        keys.add(new TahoeLaneTimeline.Key(endFrame, endGain,
                sample(lowPass, endSong, 1), sample(highPass, endSong, 2)));
        return TahoeLaneTimeline.of(keys);
    }

    /** Returns null when the lane has neither a gain nor a filter to apply. */
    static TahoeLaneTimeline build(TahoeBeatMatchedPlan plan, int lane,
                                   long anchorFrame, int outputRate, double songAtAnchor) {
        if (plan == null || (lane != 0 && lane != 1) || outputRate <= 0
                || anchorFrame < 0 || !Double.isFinite(songAtAnchor)) {
            return null;
        }
        TahoeDuration.StyleEightGain gain = null;
        List<TahoeDuration.StyleEightEffect> lowPass = new ArrayList<>();
        List<TahoeDuration.StyleEightEffect> highPass = new ArrayList<>();
        for (var candidate : plan.gains()) {
            if (candidate.lane() == lane && gain == null) gain = candidate;
        }
        for (var effect : plan.effects()) {
            if (effect.lane() != lane) continue;
            if (effect.kind() == 1) lowPass.add(effect);
            else if (effect.kind() == 2) highPass.add(effect);
        }
        if (gain == null && lowPass.isEmpty() && highPass.isEmpty()) return null;

        var rates = TahoeBeatRatePlan.of(lane == 0 ? plan.outgoingRates() : plan.incomingRates());
        double endTransition = gain == null ? 0 : gain.end();
        for (var effect : lowPass)
            endTransition = Math.max(endTransition, transitionAt(rates, songAtAnchor, effect.end()));
        for (var effect : highPass)
            endTransition = Math.max(endTransition, transitionAt(rates, songAtAnchor, effect.end()));
        long transitionEnd = anchorFrame + Math.max(1, (long) Math.ceil(endTransition * outputRate));
        // Release the filters over 100 ms instead of stepping from a live cutoff
        // to bypass at the transition end.
        long releaseFrame = transitionEnd + Math.max(1, outputRate / 10);
        int step = Math.max(MIN_STEP_FRAMES, outputRate / TARGET_STEP_HZ);

        List<TahoeLaneTimeline.Key> keys = new ArrayList<>();
        for (long frame = anchorFrame; frame < transitionEnd; frame += step) {
            keys.add(keyAt(frame, anchorFrame, outputRate, songAtAnchor, rates, gain, lowPass, highPass));
        }
        TahoeDuration.StyleEightGain finalGain = gain;
        double finalValue = finalGain == null ? 1 : finalGain.atTransitionTime(endTransition);
        double endSong = songAt(rates, songAtAnchor, endTransition);
        keys.add(new TahoeLaneTimeline.Key(transitionEnd, finalValue,
                sample(lowPass, endSong, 1), sample(highPass, endSong, 2)));
        keys.add(new TahoeLaneTimeline.Key(releaseFrame, finalValue, 0, 0));
        return TahoeLaneTimeline.of(keys);
    }

    private static TahoeLaneTimeline.Key keyAt(long frame, long anchorFrame, int outputRate,
                                               double songAtAnchor, TahoeBeatRatePlan rates,
                                               TahoeDuration.StyleEightGain gain,
                                               List<TahoeDuration.StyleEightEffect> lowPass,
                                               List<TahoeDuration.StyleEightEffect> highPass) {
        double transition = (frame - anchorFrame) / (double) outputRate;
        double song = songAt(rates, songAtAnchor, transition);
        double value = gain == null ? 1 : gain.atTransitionTime(transition);
        return new TahoeLaneTimeline.Key(frame, value,
                sample(lowPass, song, 1), sample(highPass, song, 2));
    }

    private static double sampleGain(List<TahoeDuration.StyleEightEffect> effects, double song) {
        double value = 1.0;
        for (var effect : effects) {
            if (effect.curve() == 0) {
                if (song <= effect.start()) value = effect.first();
                else if (song >= effect.end()) value = effect.last();
                else value = effect.first()
                        + (song - effect.start()) / (effect.end() - effect.start())
                        * (effect.last() - effect.first());
            } else {
                value = effect.valueAtSongTime(song);
            }
        }
        return value;
    }

    private static double sample(List<TahoeDuration.StyleEightEffect> effects, double song, int kind) {
        double value = 0;
        for (var effect : effects) {
            if (effect.kind() != kind) continue;
            value = effect.valueAtSongTime(song);
        }
        return value;
    }
}
