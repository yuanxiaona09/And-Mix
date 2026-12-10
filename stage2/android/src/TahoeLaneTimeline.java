package dev.amautomix.diagnostics;

import java.util.Arrays;
import java.util.List;

/** Immutable per-lane automation, evaluated in output frames.
 *
 * <p>The control plane describes a transition once; the audio thread only asks
 * for the value at a frame index. Gain, low-pass and high-pass are interpolated
 * linearly between keys and held at the ends. Frames are relative to the lane's
 * own stream start, which is the same clock {@link TahoeResampleProcessor}
 * counts.
 *
 * <p>This type is pure and deliberately free of Android types so the schedule
 * can be host tested.
 */
final class TahoeLaneTimeline {
    record Key(long frame, double gain, double lowPass, double highPass) {}
    record State(double gain, double lowPass, double highPass) {}

    private static final TahoeLaneTimeline NEUTRAL =
            new TahoeLaneTimeline(new Key[]{new Key(0, 1, 0, 0)});

    private final Key[] keys;

    private TahoeLaneTimeline(Key[] keys) {
        this.keys = keys;
    }

    static TahoeLaneTimeline neutral() {
        return NEUTRAL;
    }

    /** Builds a timeline from unordered keys. Invalid frames or values clamp. */
    static TahoeLaneTimeline of(List<Key> source) {
        if (source == null || source.isEmpty()) return NEUTRAL;
        Key[] keys = source.toArray(new Key[0]);
        for (Key key : keys) {
            if (key == null) throw new IllegalArgumentException("Null keyframe");
        }
        Arrays.sort(keys, java.util.Comparator.comparingLong(Key::frame));
        return new TahoeLaneTimeline(keys);
    }

    /** Gain-only helper: linear from {@code from} at start frame to {@code to}. */
    static TahoeLaneTimeline gainOnly(long startFrame, long endFrame, double from, double to) {
        if (endFrame < startFrame) throw new IllegalArgumentException("Invalid gain span");
        return of(List.of(new Key(startFrame, from, 0, 0), new Key(endFrame, to, 0, 0)));
    }

    long startFrame() {
        return keys[0].frame();
    }

    long endFrame() {
        return keys[keys.length - 1].frame();
    }

    boolean done(long frame) {
        return frame > endFrame();
    }

    /** Values at a frame; constant outside the key range. */
    State at(long frame) {
        if (keys.length == 1 || frame <= keys[0].frame()) {
            Key key = keys[0];
            return new State(key.gain(), key.lowPass(), key.highPass());
        }
        Key last = keys[keys.length - 1];
        if (frame >= last.frame()) {
            return new State(last.gain(), last.lowPass(), last.highPass());
        }
        int low = 0;
        int high = keys.length - 1;
        while (high - low > 1) {
            int mid = (low + high) >>> 1;
            if (keys[mid].frame() <= frame) low = mid;
            else high = mid;
        }
        Key a = keys[low];
        Key b = keys[high];
        long span = b.frame() - a.frame();
        double position = span <= 0 ? 1 : (frame - a.frame()) / (double) span;
        return new State(
                lerp(a.gain(), b.gain(), position),
                lerp(a.lowPass(), b.lowPass(), position),
                lerp(a.highPass(), b.highPass(), position));
    }

    private static double lerp(double from, double to, double position) {
        return from + (to - from) * position;
    }
}
