package dev.amautomix.diagnostics;

import java.util.List;

/** Algorithm is part of identity: Beat 3 and Smart 3 have different recipes. */
final class TahoeStyleCatalog {
    record Key(TahoePolicySelector.Algorithm algorithm, int style) {}
    static final List<Key> DEFAULTS = List.of(
        new Key(TahoePolicySelector.Algorithm.BEAT_MATCHED,3),
        new Key(TahoePolicySelector.Algorithm.BEAT_MATCHED,6),
        new Key(TahoePolicySelector.Algorithm.BEAT_MATCHED,8),
        new Key(TahoePolicySelector.Algorithm.BEAT_MATCHED,9),
        new Key(TahoePolicySelector.Algorithm.BEAT_MATCHED,12),
        new Key(TahoePolicySelector.Algorithm.SMART,3),
        new Key(TahoePolicySelector.Algorithm.SMART,33),
        new Key(TahoePolicySelector.Algorithm.SMART,4),
        new Key(TahoePolicySelector.Algorithm.SMART,44),
        new Key(TahoePolicySelector.Algorithm.DEAD_AIR,0),
        new Key(TahoePolicySelector.Algorithm.FALLBACK,1));
    static boolean smart(int style) { return style==3 || style==33 || style==4 || style==44; }
    static boolean liveSmart(int style) {
        return FallbackPlaybackFixture.ALL_STYLES ? smart(style) : style==33 || style==44;
    }
    static boolean contains(TahoePolicySelector.Algorithm algorithm,int style) {
        return DEFAULTS.contains(new Key(algorithm,style));
    }
    /** Accepts both frozen macOS 26 defaults and macOS 27.2.1 beat-matched styles. */
    static boolean containsAny(TahoePolicySelector.Algorithm algorithm, int style) {
        if (contains(algorithm, style)) return true;
        return algorithm == TahoePolicySelector.Algorithm.BEAT_MATCHED
                && TahoeStyleCatalog27.byId(style) != null;
    }
    private TahoeStyleCatalog() {}
}
