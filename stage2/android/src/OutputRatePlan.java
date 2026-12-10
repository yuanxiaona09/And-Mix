package dev.amautomix.diagnostics;

/** One output rate locked for the whole queue. Non-exclusive playback follows
 *  the system mixer rate; exclusive playback uses the configured DAC rate. */
public record OutputRatePlan(int outputRate, int channels, int encoding, String source) {
    public static final String SOURCE_SYSTEM = "system-mix";
    public static final String SOURCE_EXCLUSIVE = "exclusive";
    public static final String SOURCE_UNLOCKED = "unlocked";

    public boolean locked() {
        return outputRate >= 8_000 && outputRate <= 192_000;
    }

    public static OutputRatePlan forQueue(FeatureSwitches switches, boolean exclusiveActive,
                                          AudioFormatInfo lead, AudioFormatInfo follow, int systemMixRate) {
        int channels = lead.known() ? lead.channels()
                : follow.known() ? follow.channels() : 2;
        int encoding = lead.known() ? lead.encoding()
                : follow.known() ? follow.encoding() : AudioFormatInfo.ENCODING_PCM_16BIT;
        if (exclusiveActive) {
            // Exclusive output does not own resampling: when HQ Resample is ON
            // it locks to the resampler's target rate (auto -> 96 kHz); when HQ
            // Resample is OFF it follows the incoming track's native sample rate
            // so the DAC clock switches per track.
            int rate = switches.hqResample()
                    ? switches.resolveHqTargetRate(systemMixRate)
                    : (lead.known() ? lead.sampleRate() : 0);
            if (rate >= 8_000 && rate <= 192_000) {
                return new OutputRatePlan(rate, channels, encoding, SOURCE_EXCLUSIVE);
            }
            return new OutputRatePlan(0, channels, encoding, SOURCE_UNLOCKED);
        }
        if (switches.hqResample() && switches.presetRate() >= 8_000 && switches.presetRate() <= 192_000) {
            return new OutputRatePlan(switches.presetRate(), channels, encoding, SOURCE_SYSTEM);
        }
        if (systemMixRate >= 8_000 && systemMixRate <= 192_000) {
            return new OutputRatePlan(systemMixRate, channels, encoding, SOURCE_SYSTEM);
        }
        return new OutputRatePlan(0, channels, encoding, SOURCE_UNLOCKED);
    }

    public String describe() {
        return "output=" + (locked() ? Integer.toString(outputRate) : "unlocked")
                + " channels=" + channels + " encoding=" + encoding + " source=" + source;
    }
}
