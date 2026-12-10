package dev.amautomix.diagnostics;

import java.util.List;

/** Adapters from non-Beat policy payloads to the single shared PCM plan. */
final class TahoeTransitionPlans {
    static TahoeBeatMatchedPlan deadAir(int lead, int follow, TahoeDuration.DeadAirRegions regions) {
        if (regions == null || regions.leadEnd() <= regions.leadStart()
                || regions.followEnd() <= regions.followStart()) return null;
        var leadGain = gain(regions.leadGain(), regions.leadStart());
        var followGain = gain(regions.followGain(), regions.followStart());
        if (leadGain == null || followGain == null) return null;
        var leadLane = new TahoeDuration.ScheduleLane(List.of(new TahoeDuration.ScheduleStep(
                regions.leadStart(), regions.leadEnd(), regions.leadStart(), regions.leadEnd(),
                0, regions.leadEnd() - regions.leadStart())));
        var followLane = new TahoeDuration.ScheduleLane(List.of(new TahoeDuration.ScheduleStep(
                regions.followStart(), regions.followEnd(), regions.followStart(), regions.followEnd(),
                0, regions.followEnd() - regions.followStart())));
        return new TahoeBeatMatchedPlan(0, lead, follow,
                Math.round(regions.leadStart() * 1_000_000),
                Math.round(regions.followStart() * 1_000_000),
                Math.round(regions.followEnd() * 1_000_000),
                leadLane, followLane,
                List.of(new TahoeDuration.StyleEightGain(0, List.of(leadGain)),
                        new TahoeDuration.StyleEightGain(1, List.of(followGain))),
                List.of());
    }

    private static TahoeDuration.GainRamp gain(TahoeDuration.GaplessGain gain, double laneStart) {
        if (gain == null) return new TahoeDuration.GainRamp(0, 0, 1f, 1f);
        // The shared gain ramp is linear. Only the original linear curve (tag 0)
        // or a constant window can be represented without inventing a curve.
        if (gain.curveTag() != 0 && gain.from() != gain.to()) return null;
        return new TahoeDuration.GainRamp(gain.start() - laneStart, gain.end() - laneStart,
                (float) gain.from(), (float) gain.to());
    }

    private TahoeTransitionPlans() {}
}
