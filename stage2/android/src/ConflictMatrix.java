package dev.amautomix.diagnostics;

/** Explicit conflict rules. Every feature asks this class independently; a hit
 *  only disables the feature that owns the rule. Returns null when allowed. */
public final class ConflictMatrix {
    private ConflictMatrix() {}

    /** AutoMix requires readable PCM at a usable format. Mixed source rates are
     *  only an AutoMix conflict when high-quality resampling is unavailable. */
    public static String autoMixBlock(FeatureSwitches switches, AudioFormatInfo lead,
                                      AudioFormatInfo follow, boolean resampleActive) {
        if (!switches.autoMix()) return "switch-off";
        String format = formatBlock(lead, follow);
        if (format != null) return format;
        if (lead.sampleRate() != follow.sampleRate() && !resampleActive) {
            return "mixed-rate-without-resample";
        }
        return null;
    }

    public static String resampleBlock(FeatureSwitches switches, AudioFormatInfo lead,
                                       AudioFormatInfo follow, OutputRatePlan rate) {
        if (!switches.hqResample()) return "switch-off";
        String format = formatBlock(lead, follow);
        if (format != null) return format;
        if (!rate.locked()) return "output-rate-unlocked";
        return null;
    }

    public static String exclusiveBlock(FeatureSwitches switches, AudioFormatInfo lead,
                                        AudioFormatInfo follow, OutputRatePlan rate) {
        if (!switches.exclusive()) return "switch-off";
        String format = formatBlock(lead, follow);
        if (format != null) return format;
        if (!rate.locked()) return "output-rate-unlocked";
        return null;
    }

    /** Shared PCM readability/format guard used by all three features. */
    static String formatBlock(AudioFormatInfo lead, AudioFormatInfo follow) {
        if (!lead.known() || !follow.known()) return "format-unknown";
        if (lead.offload() || follow.offload()) return "offload-no-pcm";
        if (!lead.stereoOrMono() || !follow.stereoOrMono()) return "channel-unsupported";
        if (!lead.pcmEncoding() || !follow.pcmEncoding()) return "encoding-unsupported";
        if (!lead.rateInRange() || !follow.rateInRange()) return "sample-rate-unsupported";
        return null;
    }
}
