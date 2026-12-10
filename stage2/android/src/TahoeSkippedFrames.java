package dev.amautomix.diagnostics;

/** Converts the transport's written-out frame counts into the media-frame
 *  difference that the host clock must add back while a lane is stretched.
 *
 *  <p>{@code sourceFrames} is the number of resampler-output frames that have
 *  entered the stretcher; {@code outputFrames} is the number of frames actually
 *  published by it. Their difference is the amount of media already consumed
 *  but not yet played. The value is interpolated by the playout fraction so the
 *  clock advances smoothly while the sink still has written-but-unplayed audio
 *  in front of the AudioTrack. */
final class TahoeSkippedFrames {
    private TahoeSkippedFrames() {}

    static long atPlayed(long sourceFrames, long outputFrames, long playedFrames) {
        return atPlayed(sourceFrames, outputFrames, outputFrames, playedFrames);
    }

    /** Freezes the interpolation denominator at {@code deltaEndOutFrame} (the
     *  last output frame where stretching/drop changed the delta) so that once
     *  the transition finishes and playout passes {@code deltaEndOutFrame},
     *  the skipped-frame offset locks to a constant instead of creeping upward
     *  for the remainder of the track during normal 1.0x playback. */
    static long atPlayed(long sourceFrames, long outputFrames, long deltaEndOutFrame, long playedFrames) {
        if (sourceFrames <= 0 || outputFrames <= 0) return 0;
        long total = sourceFrames - outputFrames;
        long denom = deltaEndOutFrame > 0 ? Math.min(deltaEndOutFrame, outputFrames) : outputFrames;
        if (denom <= 0) return total;
        long played = Math.max(0, Math.min(playedFrames, denom));
        return Math.round(total * (double) played / denom);
    }
}
