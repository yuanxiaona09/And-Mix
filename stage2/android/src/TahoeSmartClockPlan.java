package dev.amautomix.diagnostics;

/** Resolved unstructured timing with no rate automations on either lane.
 * All allocations and native queries run during planning, outside PCM rendering. */
final class TahoeSmartClockPlan {
    record PlaybackEndState(double song, double stretchedSong) {
        double[] nativeValues() { return new double[]{song, stretchedSong}; }
    }
    record Origin(double song, double stretchedSong, double transition) {}

    private final Origin outgoing;
    private final Origin incoming;
    private final double start;
    private final double end;
    private final PlaybackEndState outgoingEnd;
    private final PlaybackEndState incomingEnd;

    private TahoeSmartClockPlan(double[] clock, double[] endpoint) {
        outgoing = new Origin(clock[0], clock[1], clock[2]);
        incoming = new Origin(clock[3], clock[4], clock[5]);
        start = clock[6];
        end = clock[7];
        outgoingEnd = new PlaybackEndState(endpoint[0], endpoint[1]);
        incomingEnd = new PlaybackEndState(endpoint[2], endpoint[3]);
    }

    /** A null previous state means known absence, never unknown provenance.
     * Callers with unknown previous state must defer constructing this plan. */
    static TahoeSmartClockPlan noRate(double outgoingStart, double outgoingEnd,
                                     double incomingStart, double incomingEnd,
                                     PlaybackEndState outgoingPrevious,
                                     PlaybackEndState incomingPrevious) {
        double[] clock = TahoeSmartPcm.unstructuredClock(
                new double[]{outgoingStart, outgoingEnd, incomingStart, incomingEnd},
                outgoingPrevious == null ? null : outgoingPrevious.nativeValues(),
                incomingPrevious == null ? null : incomingPrevious.nativeValues());
        if (clock == null) return null;
        double[] origins = {clock[0], clock[1], clock[2], clock[3], clock[4], clock[5]};
        double[] endpoint = TahoeSmartPcm.synchronizedPlaybackTimes(origins, null, null, clock[7]);
        return endpoint == null ? null : new TahoeSmartClockPlan(clock, endpoint);
    }

    Origin outgoingOrigin() { return outgoing; }
    Origin incomingOrigin() { return incoming; }
    double transitionStart() { return start; }
    double transitionEnd() { return end; }
    PlaybackEndState outgoingEndState() { return outgoingEnd; }
    PlaybackEndState incomingEndState() { return incomingEnd; }
}
