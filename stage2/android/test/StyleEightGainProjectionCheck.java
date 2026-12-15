package dev.amautomix.diagnostics;

import java.util.List;

/** Phase 2 host check: PlayerAudioFadeControl compares the host's period (song)
 *  clock to the 25G83 GAIN window, so the projection must stay in song seconds.
 *  Mapping through the beat clock (transitionTimeAtSongTime) compresses the
 *  ramp by the lane rate and lands it early/late. */
public final class StyleEightGainProjectionCheck {
    public static void main(String[] args) {
        // Outgoing: 10 s of song takes 9 s of transition (rate 10/9). A
        // transition-time projection would report 18.7 s for a 119.7 s song
        // position; song time is 19.7 s.
        var outgoing = new TahoeDuration.ScheduleLane(List.of(
                new TahoeDuration.ScheduleStep(100, 110, 0, 9, 0, 9),
                new TahoeDuration.ScheduleStep(110, 120, 9, 19, 9, 19)));
        // Incoming pivot is 2.0 s; 10 s of song takes 9 s of transition.
        var incoming = new TahoeDuration.ScheduleLane(List.of(
                new TahoeDuration.ScheduleStep(10, 20, 0, 9, 2.0, 11.0),
                new TahoeDuration.ScheduleStep(20, 30, 9, 19, 11.0, 21.0)));
        var probe = new TahoeDuration.ScheduleProbe(0, outgoing, incoming);
        var effects = List.of(
                new TahoeDuration.StyleEightEffect(0, 0, 0, 119.7, 120.0, 1.0, 0.0),
                new TahoeDuration.StyleEightEffect(1, 0, 0, 10.0, 10.3, 0.0, 1.0));
        var gains = TahoeDuration.projectStyleEightGain(effects, probe);
        require(gains.size() == 2, "two gain lanes");

        var out = gains.get(0);
        require(out.lane() == 0, "outgoing lane");
        require(close(out.start(), 19.7), "outgoing start " + out.start());
        require(close(out.end(), 20.0), "outgoing end " + out.end());
        require(close(out.end() - out.start(), 0.3), "outgoing duration " + (out.end() - out.start()));
        require(Math.abs(out.atTransitionTime(19.7) - 1.0) < 1e-6, "outgoing first");
        require(Math.abs(out.atTransitionTime(20.0) - 0.0) < 1e-6, "outgoing last");

        var in = gains.get(1);
        require(in.lane() == 1, "incoming lane");
        double expectedInStart = 2.0 * (10.0 / 9.0);
        double expectedInEnd = (2.0 + 0.3 * 0.9) * (10.0 / 9.0);
        require(close(in.start(), expectedInStart), "incoming start " + in.start());
        require(close(in.end(), expectedInEnd), "incoming end " + in.end());
        require(close(in.end() - in.start(), 0.3), "incoming duration " + (in.end() - in.start()));
        require(Math.abs(in.atTransitionTime(expectedInStart) - 0.0) < 1e-6, "incoming first");
        require(Math.abs(in.atTransitionTime(expectedInEnd) - 1.0) < 1e-6, "incoming last");
        System.out.println("PASS: gain projection stays in song time (no beat-rate compression)");
    }

    private static boolean close(double value, double expected) {
        return Math.abs(value - expected) < 1e-9;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
