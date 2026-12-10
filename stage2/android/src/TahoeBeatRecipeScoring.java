package dev.amautomix.diagnostics;

import java.util.List;

/** Single Style 8 score entry point shared by the recipe ranking and the host
 *  regression. 25G83 0x27ecd0b6c supplies the scaled incoming bar count
 *  divided by 8.0. */
final class TahoeBeatRecipeScoring {
    private TahoeBeatRecipeScoring() {}

    static double style8(TahoeDuration.Candidate outgoing,
                         TahoeDuration.Candidate scaledIncoming,
                         int multiplier,
                         List<TahoeFlexEvent> incomingEvents,
                         int scaledTempoTag,
                         boolean significantVocals,
                         double trailingLoudnessRatio) {
        if (outgoing == null || scaledIncoming == null || scaledTempoTag < 0) return 0.0;
        double barScore = TahoeDuration.style8BarCount(
                scaledIncoming, multiplier, incomingEvents);
        double endpointDifference = outgoing.end() - scaledIncoming.end();
        return TahoeDuration.styleEightScore(endpointDifference, scaledTempoTag,
                significantVocals, barScore, trailingLoudnessRatio);
    }

    /** 25G83 Style 12's post-transform tempo gate uses the scaled incoming
     *  BPM and the expanded 0.287 threshold, never the pre-scale BPM. */
    static int styleTwelveAfterTag(double leadBpm, double scaledFollowBpm) {
        return TahoeDuration.tempoCompatibilityRelationship(leadBpm, scaledFollowBpm, 1);
    }

    static double style9(TahoeDuration.Candidate outgoing,
                         TahoeDuration.Candidate scaledIncoming,
                         int scaledTempoTag,
                         boolean eligibility,
                         long matchedBars,
                         boolean crossing,
                         boolean significantVocals,
                         double trailingLoudnessRatio) {
        if (outgoing == null || scaledIncoming == null || scaledTempoTag < 0) return 0.0;
        return TahoeDuration.styleNineScore(outgoing.end() - scaledIncoming.end(),
                scaledTempoTag, eligibility, matchedBars, crossing,
                significantVocals, trailingLoudnessRatio);
    }

    static double style12(TahoeDuration.Candidate outgoing,
                          TahoeDuration.Candidate scaledIncoming,
                          int beforeTempoTag,
                          int afterTempoTag,
                          long matchedBars,
                          boolean significantVocals,
                          double trailingLoudnessRatio) {
        if (outgoing == null || scaledIncoming == null
                || beforeTempoTag < 0 || afterTempoTag < 0) return 0.0;
        return TahoeDuration.styleTwelveScore(outgoing.end() - scaledIncoming.end(),
                beforeTempoTag, afterTempoTag, matchedBars,
                significantVocals, trailingLoudnessRatio);
    }
}
