package dev.amautomix.diagnostics;

import java.util.List;
import java.io.ByteArrayOutputStream;

/** Original classification projection/comparison components.
 * Android metadata acquisition and live provider publication are separate.
 */
final class TahoeClassificationOverlap {
    /** bb458/bc22c: inclusive complete-event ordinals on structure.beatEvents.
     * bbff4 enumerates the filtered array and retains indices whose low bit is0.
     * bbeb0 projects each adjacent retained pair through a4310.
     */
    static byte[] sequence(List<TahoeFlexEvent> events, long first, long last,
                           boolean everyOther, List<VocalRegion> regions) {
        if (events == null || regions == null || first < 0 || last < first || last >= events.size())
            throw new IllegalArgumentException("unresolved or invalid classification window");
        var result = new ByteArrayOutputStream();
        int index=0;
        TahoeFlexEvent previous=null;
        for (long ordinal=first;ordinal<=last;ordinal++) {
            var event=events.get((int)ordinal);
            if (event.scale()==0) continue;
            boolean keep=!everyOther || (index & 1)==0;
            index++;
            if (!keep) continue;
            if (previous!=null) result.write(activity(previous.time(),event.time(),regions));
            previous=event;
        }
        return result.toByteArray();
    }

    record VocalRegion(double start, double end, int strength) {
        VocalRegion {
            if (strength < 0 || strength > 255) throw new IllegalArgumentException("raw strength byte");
        }
    }

    /** Original a4310: inclusive range intersection, maximum activity, empty tag5. */
    static int activity(double start, double end, List<VocalRegion> regions) {
        if (regions == null) throw new IllegalArgumentException("unresolved vocal map");
        int maximum = 5;
        boolean found = false;
        for (var region : regions) {
            if (end < region.start() || region.end() < start) continue;
            maximum = found ? Math.max(maximum, region.strength()) : region.strength();
            found = true;
        }
        return maximum;
    }

    /** b6f6c: resolved relationship from b9244 and optional scalars from b9470.
     * Null here means original known-absent optional, not unqueried metadata.
     * Preserve ARM64 unordered (NaN) comparison behavior.
     */
    static boolean styleNineEligibility(int relationship, Double outgoing, Double incoming) {
        return (relationship & 255) != 3 || outside(outgoing) || outside(incoming);
    }

    private static boolean outside(Double value) {
        return value != null && (value < 0.25 || value > 1.0);
    }

    static boolean test(byte[] outgoing, byte[] incoming) {
        if (outgoing == null || incoming == null)
            throw new IllegalArgumentException("unresolved classification sequence");
        int maximum = 5;
        boolean found = false;
        for (int i = 0; i < Math.min(outgoing.length, incoming.length); i++) {
            int a = Byte.toUnsignedInt(outgoing[i]);
            int b = Byte.toUnsignedInt(incoming[i]);
            if (a == 5 || b == 5) continue;
            int value = Math.min(a, b);
            maximum = found ? Math.max(maximum, value) : value;
            found = true;
        }
        return maximum != 0 && maximum != 5;
    }
}
