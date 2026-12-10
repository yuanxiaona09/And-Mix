package dev.amautomix.diagnostics;

import java.util.List;

/** Output time → song time contract shared by the transport layer (UI) and the
 *  execution layer (module PCM).
 *
 * <p>A1 keeps the host player as the only clock: the renderer position counts
 *  output frames, while a stretched lane consumes song seconds at a different
 *  rate. The mapping is therefore a pure, invertible function over one lane's
 *  rate automation. It deliberately contains no Android state so it can be
 *  host tested and reused by A2 later.
 */
interface TahoeTimeMapping {
    /** Output seconds (physical renderer timeline) → song seconds. */
    double songAt(double outputSeconds);

    /** Song seconds → output seconds. */
    double outputAt(double songSeconds);

    /** Instantaneous rate at an output position; unit outside every ramp. */
    double rateAt(double outputSeconds);

    /** True once the lane's planned output window has been consumed. */
    boolean ended(double outputSeconds);

    /** Builds one lane's mapping. {@code outputEnd} is the lane's planned end
     *  on the output timeline; it only drives {@link #ended}. */
    static TahoeTimeMapping of(double songOrigin, double outputOrigin,
                               List<TahoeDuration.RateRamp> ramps, double outputEnd) {
        return new Ramped(songOrigin, outputOrigin, TahoeBeatRatePlan.of(ramps), outputEnd);
    }

    /** Builds the mapping for {@code lane == 0} (outgoing) or {@code lane == 1}
     *  (incoming) from a frozen plan. */
    static TahoeTimeMapping ofLane(TahoeTransitionPlan plan, int lane) {
        if (plan == null || (lane != 0 && lane != 1))
            throw new IllegalArgumentException("Missing plan or lane");
        if (lane == 0) {
            return of(plan.regions().outgoingStart(), plan.regions().outgoingStart(),
                    plan.outgoingRates(), plan.regions().outgoingEnd());
        }
        return of(plan.regions().incomingStart(), plan.regions().incomingStart(),
                plan.incomingRates(), plan.regions().incomingEnd());
    }

    final class Ramped implements TahoeTimeMapping {
        private final double songOrigin;
        private final double outputOrigin;
        private final TahoeBeatRatePlan rates;
        private final double outputEnd;

        private Ramped(double songOrigin, double outputOrigin, TahoeBeatRatePlan rates, double outputEnd) {
            if (!Double.isFinite(songOrigin) || !Double.isFinite(outputOrigin) || rates == null
                    || (Double.isFinite(outputEnd) && outputEnd < outputOrigin))
                throw new IllegalArgumentException("Invalid time mapping");
            this.songOrigin = songOrigin;
            this.outputOrigin = outputOrigin;
            this.rates = rates;
            this.outputEnd = outputEnd;
        }

        @Override
        public double songAt(double outputSeconds) {
            if (!Double.isFinite(outputSeconds)) return songOrigin;
            double elapsed = outputSeconds - outputOrigin;
            if (elapsed <= 0) return songOrigin;
            return rates.songAtOutput(songOrigin, elapsed);
        }

        @Override
        public double outputAt(double songSeconds) {
            if (!Double.isFinite(songSeconds) || songSeconds <= songOrigin) return outputOrigin;
            return outputOrigin + rates.durationFor(songOrigin, songSeconds);
        }

        @Override
        public double rateAt(double outputSeconds) {
            if (!Double.isFinite(outputSeconds)) return 1;
            return rates.rateAtSong(songAt(outputSeconds));
        }

        @Override
        public boolean ended(double outputSeconds) {
            return Double.isFinite(outputEnd) && Double.isFinite(outputSeconds)
                    && outputSeconds >= outputEnd;
        }
    }
}
