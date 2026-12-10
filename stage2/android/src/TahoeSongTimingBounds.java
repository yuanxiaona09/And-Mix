package dev.amautomix.diagnostics;

/** Original MusicKitStructuredSong scalar bounds from an already resolved
 * planning duration. Duration-map resolution and request placement are separate. */
record TahoeSongTimingBounds(double minimumOutgoingStart, double minimumOutgoingEnd,
                              double maximumIncomingEnd) {
    static TahoeSongTimingBounds fromPlanningDuration(double duration) {
        double preferred = duration < 60.0 ? Math.min(duration, 2.0)
                : Math.max(duration + -30.0, 0.0) * 0.5;
        return new TahoeSongTimingBounds(duration - preferred,
                duration - Math.min(duration, 60.0), Math.min(preferred, 60.0));
    }
}
