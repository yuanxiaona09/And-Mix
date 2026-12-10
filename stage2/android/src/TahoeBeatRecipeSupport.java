package dev.amautomix.diagnostics;

/** Pinned Tahoe b9774 style dispatch, not a product capability preference.
 * Its default branch clears the optional candidate. Resource presence alone
 * does not make a style selectable through this generator.
 */
final class TahoeBeatRecipeSupport {
    private static final int[] ACTIVE_STYLES = {8, 9, 12};

    static boolean generates(long style) {
        return style == 8 || style == 9 || style == 12;
    }

    /** 25G83 recipe lengths: Style 12 consumes 16 beats, Style 8/9 consume 8. */
    static int recipeLength(long style) {
        return style == 12 ? 16 : 8;
    }

    /** Dynamic incoming-candidate minimum: max(active style bar counts).
     *  This replaces the old literal lookback=16. */
    static int minimumCandidateBars() {
        int maximum = 0;
        for (int style : ACTIVE_STYLES) {
            if (generates(style)) maximum = Math.max(maximum, recipeLength(style));
        }
        return maximum;
    }

    /** Diagnostic bar windows, derived from the active styles rather than a
     *  separate hard-coded 4/8/16 list. */
    static java.util.List<Integer> diagnosticBarCounts() {
        return java.util.List.of(4, 8, minimumCandidateBars());
    }
}
