package dev.amautomix.diagnostics;
import java.util.List;
import java.util.Objects;

/** Resolved recipe consumed consistently by rate, filter, gain and output bindings. */
record TahoeBeatMatchedPlan(int style, int lead, int follow, long leadStartUs,
                            long followStartUs, long followEndUs,
                            TahoeDuration.ScheduleLane outgoing,
                            TahoeDuration.ScheduleLane incoming,
                            List<TahoeDuration.StyleEightGain> gains,
                            List<TahoeDuration.StyleEightEffect> effects,
                            List<TahoeDuration.RateRamp> outgoingRates,
                            List<TahoeDuration.RateRamp> incomingRates) {
    TahoeBeatMatchedPlan {
        if (!TahoeStyleCatalog.containsAny(TahoePolicySelector.Algorithm.BEAT_MATCHED,style) && style != 0)
            throw new IllegalArgumentException("Unknown beat recipe");
        Objects.requireNonNull(outgoing); Objects.requireNonNull(incoming);
        if(outgoing.steps()==0 || incoming.steps()==0) throw new IllegalArgumentException("Empty resolved schedule");
        gains=List.copyOf(gains); effects=List.copyOf(effects);
        outgoingRates=outgoingRates==null?List.of():List.copyOf(outgoingRates);
        incomingRates=incomingRates==null?List.of():List.copyOf(incomingRates);
        if(leadStartUs<0 || followStartUs<0 || followEndUs<followStartUs)
            throw new IllegalArgumentException("Invalid recipe endpoints");
    }
    TahoeBeatMatchedPlan(int style, int lead, int follow, long leadStartUs,
                         long followStartUs, long followEndUs,
                         TahoeDuration.ScheduleLane outgoing,
                         TahoeDuration.ScheduleLane incoming,
                         List<TahoeDuration.StyleEightGain> gains,
                         List<TahoeDuration.StyleEightEffect> effects) {
        this(style, lead, follow, leadStartUs, followStartUs, followEndUs, outgoing, incoming,
                gains, effects, List.of(), List.of());
    }

    boolean sameTiming(TahoeBeatMatchedPlan other) {
        return other!=null && style==other.style && lead==other.lead && follow==other.follow
            && leadStartUs==other.leadStartUs && followStartUs==other.followStartUs
            && followEndUs==other.followEndUs
            && outgoing.stepValues().equals(other.outgoing.stepValues())
            && incoming.stepValues().equals(other.incoming.stepValues())
            && gains.equals(other.gains) && effects.equals(other.effects)
            && outgoingRates.equals(other.outgoingRates)
            && incomingRates.equals(other.incomingRates);
    }
}
