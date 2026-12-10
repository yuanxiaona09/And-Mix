package dev.amautomix.diagnostics;

import java.lang.ref.WeakReference;
import java.util.ArrayList;

/** Process-local Song.Context adapter keyed by period-holder identity, so replay
 * of the same media item is a separate occurrence. Unknown differs from none. */
final class TahoePlaybackContexts {
    private static final class Entry {
        final WeakReference<Object> item;
        long revision;
        boolean known = true;
        /** Pair counterpart that failed, so unknown can recover when the same
         *  item is later planned against a different neighbour. */
        Object unknownPartner;
        TahoeSmartClockPlan.PlaybackEndState previous;
        Entry(Object item) { this.item = new WeakReference<>(item); }
    }
    record Snapshot(boolean known, TahoeSmartClockPlan.PlaybackEndState previous,
                    long revision, long epoch, Object token) {}
    record Pair(Snapshot outgoing, Snapshot incoming) {
        boolean known() { return outgoing.known() && incoming.known(); }
    }
    private final ArrayList<Entry> entries = new ArrayList<>();
    private long epoch;

    private Entry entry(Object item) {
        if (item == null) throw new IllegalArgumentException("Missing queue item");
        Entry found = null;
        for (int i = entries.size()-1; i >= 0; --i) {
            Object current = entries.get(i).item.get();
            if (current == null) entries.remove(i);
            else if (current == item) found = entries.get(i);
        }
        if (found == null) {
            found = new Entry(item);
            entries.add(found);
        }
        return found;
    }

    synchronized Pair snapshot(Object outgoing, Object incoming) {
        if (outgoing == incoming) throw new IllegalArgumentException("Aliased queue occurrences");
        Entry lead = entry(outgoing), follow = entry(incoming);
        recover(lead, incoming);
        recover(follow, outgoing);
        return new Pair(new Snapshot(lead.known, lead.previous, lead.revision, epoch, lead),
                        new Snapshot(follow.known, follow.previous, follow.revision, epoch, follow));
    }

    /** Unknown is scoped to the failed pair. If this item is planned against a
     *  different neighbour, the failed transition is not its provenance any
     *  more: it becomes known absence (no preceding transition state). */
    private static void recover(Entry value, Object counterpart) {
        if (value.known || value.unknownPartner == null || value.unknownPartner == counterpart) return;
        value.known = true;
        value.previous = null;
        value.unknownPartner = null;
        ++value.revision;
    }

    /** Read-only optimistic validation; planning must never publish end states. */
    synchronized boolean matches(Object outgoing, Object incoming, Pair expected) {
        if (expected == null || !expected.known() || outgoing == null || incoming == null
                || outgoing == incoming) return false;
        Entry lead = entry(outgoing), follow = entry(incoming);
        return expected.outgoing().token() == lead && expected.incoming().token() == follow
                && expected.outgoing().epoch() == epoch && expected.incoming().epoch() == epoch
                && expected.outgoing().revision() == lead.revision
                && expected.incoming().revision() == follow.revision
                && lead.known && follow.known;
    }

    /** Only the actual activation path may call this after taking output ownership. */
    synchronized boolean commit(Object outgoing, Object incoming, Pair expected,
                                TahoeSmartClockPlan plan) {
        return publish(outgoing, incoming, expected, plan) != null;
    }

    /** Atomically return the new revision receipt with publication, so execution
     * can validate its own state without reusing the now-stale planning snapshot. */
    synchronized Pair publish(Object outgoing, Object incoming, Pair expected,
                              TahoeSmartClockPlan plan) {
        if (plan == null || !matches(outgoing, incoming, expected)) return null;
        Entry lead = entry(outgoing), follow = entry(incoming);
        lead.previous = plan.outgoingEndState();
        follow.previous = plan.incomingEndState();
        ++lead.revision;
        ++follow.revision;
        return snapshot(outgoing, incoming);
    }

    /** Only a failed execution may call this. The failure is scoped to this
     *  pair: when either lane is later planned against another neighbour,
     *  {@link #snapshot} recovers it to known absence. */
    synchronized void unknown(Object outgoing, Object incoming) {
        for (Object item : new Object[]{outgoing, incoming}) {
            if (item == null) continue;
            Object partner = item == outgoing ? incoming : outgoing;
            Entry value = entry(item);
            value.known = false;
            value.unknownPartner = partner == item ? null : partner;
            value.previous = null;
            ++value.revision;
        }
    }

    /** Control changes (seek/prepare/reset/...) invalidate stale planning
     * snapshots but keep each lane's recorded previous end state, matching
     * macOS Song.Context: a lane without a preceding transition stays absent
     * (null), not unknown. Unknown is reserved for a failed execution. */
    synchronized void invalidate() {
        ++epoch;
        for (Entry value : entries) {
            // A control change starts a new occurrence; a failed transition
            // from the previous one can no longer be that occurrence's
            // provenance. Recover to known absence instead of poisoning the
            // next pair (macOS Song.Context never keeps unknown across one).
            if (!value.known) {
                value.known = true;
                value.unknownPartner = null;
                value.previous = null;
            }
            ++value.revision;
        }
    }
}
