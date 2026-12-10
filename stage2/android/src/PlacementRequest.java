package dev.amautomix.diagnostics;

import java.util.Objects;

/** One natural transition placement submission. A repeated submission with the
 * same occurrence, request time and observed durations must not invalidate the
 * results already computed for it; only a materially different occurrence does. */
record PlacementRequest(long sequence, long epoch, long outgoingUs,
                        Long assetDurationUs, Long incomingAssetDurationUs, Object control,
                        Object leadItem, Object followItem, Object leadHolder, Object followHolder) {
    boolean sameOccurrence(PlacementRequest other) {
        return other != null && epoch == other.epoch && outgoingUs == other.outgoingUs
                && Objects.equals(assetDurationUs, other.assetDurationUs)
                && Objects.equals(incomingAssetDurationUs, other.incomingAssetDurationUs)
                && control == other.control && leadItem == other.leadItem
                && followItem == other.followItem && leadHolder == other.leadHolder
                && followHolder == other.followHolder;
    }

    /** The player may probe the same transition twice a few milliseconds apart,
     * sometimes under a newer planning epoch. Those probes describe one
     * occurrence; inputs computed for the first must survive. A real new
     * occurrence cannot revisit the same item pair within {@code windowUs}. */
    boolean refreshedOccurrence(PlacementRequest other, long windowUs) {
        return other != null && windowUs >= 0
                && Math.abs(outgoingUs - other.outgoingUs) <= windowUs
                && control == other.control && leadItem == other.leadItem
                && followItem == other.followItem && leadHolder == other.leadHolder
                && followHolder == other.followHolder;
    }
}
