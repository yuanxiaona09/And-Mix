package dev.amautomix.diagnostics;

import java.nio.ByteBuffer;
import java.util.List;

/** Per-lane low/high-pass state extracted from the hook class. Selecting the
 *  effects by lane is independent of track format and sample rate. */
final class TransitionFilter {
    final TahoeDuration.ScheduleLane lane;
    final boolean incoming;
    final ByteBuffer history = ByteBuffer.allocateDirect(2 * 8 * 4 * Double.BYTES);
    TahoeDuration.StyleEightEffect highPass;
    TahoeDuration.StyleEightEffect lowPass;
    boolean reported;
    boolean laneReported;
    int lastLevelSecond = -1;

    TransitionFilter(TahoeDuration.ScheduleLane lane, List<TahoeDuration.StyleEightEffect> effects,
                     boolean incoming) {
        this.lane = lane;
        this.incoming = incoming;
        if (effects == null) return;
        for (var effect : effects) {
            if (effect.lane() != (incoming ? 1 : 0)) continue;
            if (effect.kind() == 2) highPass = effect;
            else if (effect.kind() == 1) lowPass = effect;
        }
    }

    boolean active() {
        return lowPass != null || (incoming && highPass != null);
    }
}
