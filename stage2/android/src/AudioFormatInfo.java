package dev.amautomix.diagnostics;

/** Minimal read-only audio format facts used by the feature preflight layer.
 *  Numeric encoding constants mirror android.media.AudioFormat so host tests do
 *  not need a live Android environment. */
public record AudioFormatInfo(boolean known, int encoding, int sampleRate, int channels, boolean offload) {
    public static final int ENCODING_PCM_16BIT = 2;
    public static final int ENCODING_PCM_FLOAT = 4;
    public static final int ENCODING_PCM_24BIT_PACKED = 21;
    public static final int ENCODING_PCM_32BIT = 22;

    public static AudioFormatInfo unknown() {
        return new AudioFormatInfo(false, 0, 0, 0, false);
    }

    public static AudioFormatInfo of(int encoding, int sampleRate, int channels, boolean offload) {
        return new AudioFormatInfo(true, encoding, sampleRate, channels, offload);
    }

    public boolean pcmEncoding() {
        return encoding == ENCODING_PCM_16BIT || encoding == ENCODING_PCM_FLOAT
                || encoding == ENCODING_PCM_24BIT_PACKED || encoding == ENCODING_PCM_32BIT;
    }

    public boolean rateInRange() {
        return sampleRate >= 8_000 && sampleRate <= 192_000;
    }

    public boolean stereoOrMono() {
        return channels >= 1 && channels <= 2;
    }

    public String encodingName() {
        return switch (encoding) {
            case ENCODING_PCM_16BIT -> "pcm16";
            case ENCODING_PCM_FLOAT -> "pcm-float";
            case ENCODING_PCM_24BIT_PACKED -> "pcm24";
            case ENCODING_PCM_32BIT -> "pcm32";
            default -> "encoding-" + encoding;
        };
    }

    public String describe() {
        return known ? encodingName() + "/" + sampleRate + "/" + channels + (offload ? "/offload" : "")
                : "unknown";
    }
}
