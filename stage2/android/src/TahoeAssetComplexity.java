package dev.amautomix.diagnostics;

/** 25G83 outer asset-complexity downgrade.
 *
 *  <p>{@code _SonicKit_MusicKit.loadTransitionData} downgrades a requested
 *  complexity to {@code .fallback} when either item is not a subscription
 *  asset, and to {@code .crossFadeWithEffects} (Smart) when a spatialized item
 *  is paired with a missing edit list. Stereo, non-spatial playback remains
 *  {@code .full}. Unknown facts stay unresolved rather than causing a
 *  downgrade.
 */
final class TahoeAssetComplexity {
    static final int SMART_OR_FALLBACK = (1 << 2) | (1 << 1) | (1 << 0);

    record Facts(Boolean outgoingSubscription, Boolean incomingSubscription,
                 boolean outgoingSpatial, boolean incomingSpatial,
                 boolean outgoingMissingEditList, boolean incomingMissingEditList) {
        int allowedMask() {
            return TahoeAssetComplexity.allowedMask(outgoingSubscription,
                    incomingSubscription, outgoingSpatial, incomingSpatial,
                    outgoingMissingEditList, incomingMissingEditList);
        }
    }

    private TahoeAssetComplexity() {}

    static int allowedMask(Boolean outgoingSubscription, Boolean incomingSubscription,
                           boolean outgoingSpatial, boolean incomingSpatial,
                           boolean outgoingMissingEditList, boolean incomingMissingEditList) {
        if (Boolean.FALSE.equals(outgoingSubscription)
                || Boolean.FALSE.equals(incomingSubscription)) {
            return TahoeTransitionComplexity.FALLBACK_ONLY;
        }
        if ((outgoingSpatial && incomingMissingEditList)
                || (incomingSpatial && outgoingMissingEditList)) {
            return SMART_OR_FALLBACK;
        }
        return TahoeTransitionComplexity.ALL_ALGORITHMS;
    }

    /** 25G83 loadTransitionData (0x27ec481b8): if either song explicitly reports
     *  {@code supportsSmartTransitions == false}, no AutoMix transition is
     *  allowed. Unknown ({@code null}) stays permissive for offline/cache. */
    static boolean smartTransitionsBlocked(Boolean outgoingSupported, Boolean incomingSupported) {
        return Boolean.FALSE.equals(outgoingSupported) || Boolean.FALSE.equals(incomingSupported);
    }

    static int applySmartTransitionsGate(int effectiveMask,
                                         Boolean outgoingSupported,
                                         Boolean incomingSupported) {
        return smartTransitionsBlocked(outgoingSupported, incomingSupported) ? 0 : effectiveMask;
    }

    /** Android 7.0.3 exposes no spatial/edit-list model. Subscription state is
     *  observable from PlayerMediaItem; a null store id is unresolved, while an
     *  empty id is a local/non-store item. */
    static Facts facts(Object outgoing, Object incoming) {
        return new Facts(subscription(outgoing), subscription(incoming),
                false, false, false, false);
    }

    private static Boolean subscription(Object item) {
        if (item == null) return null;
        try {
            Object value = item.getClass().getMethod("getSubscriptionStoreId").invoke(item);
            if (value == null) return null;
            String id = value.toString();
            return !id.isEmpty();
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return null;
        }
    }
}
