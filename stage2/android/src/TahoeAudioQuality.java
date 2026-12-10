package dev.amautomix.diagnostics;

import android.media.AudioFormat;

/** Classifies decoded output formats for Tahoe DSP admission.
 *
 * The ported Beat/Smart/DeadAir PCM engines operate on 16-bit interleaved
 * samples. Android can also hand the sink PCM float, 24-bit packed or 32-bit
 * samples (Apple Music lossless / hi-res). Those formats must not be fed to the
 * 16-bit engines; they stay on the untouched native playback path and are
 * reported explicitly instead of being silently truncated. */
final class TahoeAudioQuality {
    static final int MIN_RATE = 8_000;
    static final int MAX_RATE = 192_000;
    /** ExoPlayer C.ENCODING_PCM_24BIT (not an android.media.AudioFormat value). */
    static final int EXO_PCM_24BIT = 0x20000000;

    private TahoeAudioQuality() {}

    static boolean dspSupported(int encoding, int sampleRate, int channels) {
        return encoding == AudioFormat.ENCODING_PCM_16BIT
                && sampleRate >= MIN_RATE && sampleRate <= MAX_RATE
                && channels >= 1 && channels <= 2;
    }

    static String encodingName(int encoding) {
        return switch (encoding) {
            case AudioFormat.ENCODING_PCM_8BIT -> "pcm8";
            case AudioFormat.ENCODING_PCM_16BIT -> "pcm16";
            case AudioFormat.ENCODING_PCM_FLOAT -> "pcm-float";
            case AudioFormat.ENCODING_PCM_24BIT_PACKED -> "pcm24";
            case AudioFormat.ENCODING_PCM_32BIT -> "pcm32";
            case 0x20000000 -> "pcm24-exo";
            default -> "encoding-" + encoding;
        };
    }

    static String qualityName(int encoding, int sampleRate) {
        if (encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED
                || encoding == 0x20000000
                || encoding == AudioFormat.ENCODING_PCM_32BIT
                || encoding == AudioFormat.ENCODING_PCM_FLOAT) return "hi-res";
        if (sampleRate > 48_000) return "high-rate";
        return "standard";
    }

    /** Reason string for a bypass, or null when the format is supported. */
    static String bypassReason(int encoding, int sampleRate, int channels, boolean offloaded) {
        if (offloaded) return "offloaded-output";
        if (encoding != AudioFormat.ENCODING_PCM_16BIT)
            return "encoding-" + encodingName(encoding);
        if (sampleRate < MIN_RATE || sampleRate > MAX_RATE) return "sample-rate-" + sampleRate;
        if (channels < 1 || channels > 2) return "channels-" + channels;
        return null;
    }
}
