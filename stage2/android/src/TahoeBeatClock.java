package dev.amautomix.diagnostics;

/** Rate-aware diagnostic clock for a beat-matched recipe. The executable
 *  mapping is {@link TahoeBeatRatePlan}; this class exposes the same stepped
 *  rates at transition-time fractions so logs can be compared with the native
 *  schedule without a second rate model. */
final class TahoeBeatClock {
    private final TahoeBeatRatePlan outgoing;
    private final TahoeBeatRatePlan incoming;
    private final double outgoingStart;
    private final double incomingStart;
    private final double incomingOrigin;
    private final double span;

    private TahoeBeatClock(TahoeBeatRatePlan outgoing, TahoeBeatRatePlan incoming,
                           double outgoingStart, double incomingStart, double incomingOrigin,
                           double span) {
        this.outgoing = outgoing;
        this.incoming = incoming;
        this.outgoingStart = outgoingStart;
        this.incomingStart = incomingStart;
        this.incomingOrigin = incomingOrigin;
        this.span = span;
    }

    static TahoeBeatClock of(TahoeBeatMatchedPlan plan,
                             TahoeSmartClockPlan.PlaybackEndState outgoingPrevious,
                             TahoeSmartClockPlan.PlaybackEndState incomingPrevious) {
        if (plan == null) return null;
        var outgoing = TahoeBeatRatePlan.of(plan.outgoingRates());
        var incoming = TahoeBeatRatePlan.of(plan.incomingRates());
        double outgoingSpan = outgoing.durationFor(plan.outgoing().songStart(), plan.outgoing().songEnd());
        double incomingSpan = incoming.durationFor(plan.incoming().songStart(), plan.incoming().songEnd());
        double span = Math.max(outgoingSpan, incomingSpan);
        if (!(span > 0) || !Double.isFinite(span)) return null;
        return new TahoeBeatClock(outgoing, incoming, plan.outgoing().songStart(),
                plan.incoming().songStart(),
                plan.incoming().transitionStart() - plan.outgoing().transitionStart(), span);
    }

    double span() { return span; }

    double outgoingSongAt(double transition) {
        return outgoing.songAtOutput(outgoingStart, transition);
    }

    double incomingSongAt(double transition) {
        return incoming.songAtOutput(incomingStart, transition - incomingOrigin);
    }

    /** Real seconds this lane's song window occupies; null clock means the
     *  native recipe rejected the pair. */
    static double laneSpan(TahoeBeatMatchedPlan plan, int lane) {
        if (plan == null || (lane != 0 && lane != 1)) return Double.NaN;
        var rates = TahoeBeatRatePlan.of(lane == 0 ? plan.outgoingRates() : plan.incomingRates());
        var window = lane == 0 ? plan.outgoing() : plan.incoming();
        return rates.durationFor(window.songStart(), window.songEnd());
    }

    /** Diagnostic one-liner: stepped span and rate samples. */
    static String describe(TahoeBeatMatchedPlan plan) {
        if (plan == null) return "plan=null";
        var clock = of(plan, null, null);
        double leadSpan = laneSpan(plan, 0);
        double followSpan = laneSpan(plan, 1);
        var text = new StringBuilder("style=").append(plan.style())
                .append(" span=").append(clock == null ? "null" : clock.span())
                .append(" javaLead=").append(leadSpan)
                .append(" javaFollow=").append(followSpan)
                .append(" steps=").append(plan.outgoingRates().size())
                .append('/').append(plan.incomingRates().size())
                .append(" rateFirst=").append(plan.outgoing().firstRate())
                .append('/').append(plan.incoming().firstRate())
                .append(" rateLast=").append(plan.outgoing().lastRate())
                .append('/').append(plan.incoming().lastRate());
        if (clock != null) {
            for (double fraction : new double[]{0, 0.25, 0.5, 0.75, 1}) {
                double t = clock.span() * fraction;
                text.append(" t=").append(String.format(java.util.Locale.ROOT, "%.3f", t))
                        .append("/lead=").append(String.format(java.util.Locale.ROOT, "%.3f",
                                clock.outgoingSongAt(t)))
                        .append("/follow=").append(String.format(java.util.Locale.ROOT, "%.3f",
                                clock.incomingSongAt(t)));
            }
        }
        return text.toString();
    }
}
