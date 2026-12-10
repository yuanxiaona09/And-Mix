package dev.amautomix.diagnostics;

/** Resolved main musical scalar inputs, detached from Android objects.
 * A null value with known=true is the original optional's absent state.
 * known=false means the Android model could not be read, which must stay unresolved. */
record TahoeMusicalInput(int tonality, Double melodicness,
                         boolean acousticnessKnown, Double acousticness,
                         boolean danceabilityKnown, Double danceability) {
    static final int ABSENT_TONALITY = 3 << 8;

    /** Original c9444 on slot 0x78: absent passes; otherwise true unless
     * the value is inside the inclusive [0.85, 1.0] band. */
    static Boolean acousticnessPreference(boolean known, Double value) {
        return TahoePolicyQualification.acousticnessGate(known, value);
    }

    /** Original c94d0 on slot 0x80: absent passes; otherwise requires
     * value >= 0.3 and value <= 1.0, preserving the original unordered
     * behavior where NaN passes both comparisons. */
    static Boolean danceabilityPreference(boolean known, Double value) {
        return TahoePolicyQualification.danceabilityGate(known, value);
    }

    /** Original c8470 calls c9444 then c94d0 for both lanes. */
    static Boolean beatPreference(TahoeMusicalInput lead, TahoeMusicalInput follow) {
        if (lead == null || follow == null) return null;
        return TahoePolicyQualification.conjunction(
                acousticnessPreference(lead.acousticnessKnown, lead.acousticness),
                danceabilityPreference(lead.danceabilityKnown, lead.danceability),
                acousticnessPreference(follow.acousticnessKnown, follow.acousticness),
                danceabilityPreference(follow.danceabilityKnown, follow.danceability));
    }

    boolean eligibleWith(TahoeMusicalInput incoming) {
        int relationship = (tonality >>> 8) == 3 || (incoming.tonality >>> 8) == 3 ? 3
                : TahoeTonality.relationship(tonality, incoming.tonality);
        return TahoeClassificationOverlap.styleNineEligibility(relationship, melodicness, incoming.melodicness);
    }

    private record Scalar(boolean known, Double value) {}

    /** AudioAnalysis.getKey().getMain(), getMelodicness(), getAcousticness()
     * and getDanceability() in7.0.3. Missing model is unresolved. An observed
     * null MainBegEnding is the original absent optional. Unknown strings or
     * mismatched reflection fail closed, never infer a key or a scalar. */
    static TahoeMusicalInput read(Object analysis) throws ReflectiveOperationException {
        if (analysis == null) return null;
        Object key = analysis.getClass().getMethod("getKey").invoke(analysis);
        Object mainKey = key == null ? null : key.getClass().getMethod("getMain").invoke(key);
        Integer tonality = ABSENT_TONALITY;
        if (mainKey != null) {
            String tonic = (String) mainKey.getClass().getMethod("getTonic").invoke(mainKey);
            String mode = (String) mainKey.getClass().getMethod("getMode").invoke(mainKey);
            tonality = TahoeTonality.fromNames(tonic, mode);
            if (tonality == null) return null;
        }
        Object melodicness = analysis.getClass().getMethod("getMelodicness").invoke(analysis);
        Double mainMelodicness = melodicness == null ? null
                : (Double) melodicness.getClass().getMethod("getMain").invoke(melodicness);
        var acousticness = readMain(analysis, "getAcousticness");
        var danceability = readMain(analysis, "getDanceability");
        return new TahoeMusicalInput(tonality, mainMelodicness,
                acousticness.known(), acousticness.value(),
                danceability.known(), danceability.value());
    }

    private static Scalar readMain(Object analysis, String name) throws ReflectiveOperationException {
        java.lang.reflect.Method getter;
        try {
            getter = analysis.getClass().getMethod(name);
        } catch (NoSuchMethodException missing) {
            return new Scalar(false, null);
        }
        Object map = getter.invoke(analysis);
        if (map == null) return new Scalar(true, null);
        return new Scalar(true, (Double) map.getClass().getMethod("getMain").invoke(map));
    }
}
