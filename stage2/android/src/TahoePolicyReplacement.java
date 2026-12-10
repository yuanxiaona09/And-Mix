package dev.amautomix.diagnostics;

/** Late policy replacement rules.
 *
 *  Smart may be published first while the Beat provider is still receiving late
 *  analysis, but it must not own the pair until its predecode is admitted. A
 *  later Beat proposal may replace that un-admitted Smart plan. */
final class TahoePolicyReplacement {
    private TahoePolicyReplacement() {}

    static boolean mayReplaceFrozen(TahoePolicySelector.Algorithm active,
                                    TahoePolicySelector.Algorithm incoming,
                                    boolean admitted) {
        return mayReplaceFrozen(active, incoming, admitted, false);
    }

    /** 25G83 window freeze: a late Beat may replace an un-admitted upper
     *  strategy, but once the native cross-fade is in progress the window is
     *  immutable. */
    static boolean mayReplaceFrozen(TahoePolicySelector.Algorithm active,
                                    TahoePolicySelector.Algorithm incoming,
                                    boolean admitted,
                                    boolean crossFadeInProgress) {
        if (crossFadeInProgress) return false;
        if (incoming != TahoePolicySelector.Algorithm.BEAT_MATCHED || admitted) return false;
        return active == TahoePolicySelector.Algorithm.SMART
                || active == TahoePolicySelector.Algorithm.BEAT_MATCHED;
    }

    /** A Smart predecode that has not reached shared admission must yield to a
     *  plan that superseded it (for example a higher-scoring Beat). */
    static boolean maySuspendSmartPreparation(String activeAlgorithm, boolean admitted) {
        return !admitted && activeAlgorithm != null && !"SMART".equals(activeAlgorithm);
    }
}
