package dev.amautomix.diagnostics;

/** Admission for the ported low-pass/high-pass engine. Unlike the shared mixer
 *  (16-bit only), the filter can read both 16-bit and float PCM. */
public final class FilterAdmission {
    private FilterAdmission() {}

    public static boolean supported(int encoding, int rate, int channels) {
        return (encoding == AudioFormatInfo.ENCODING_PCM_16BIT
                || encoding == AudioFormatInfo.ENCODING_PCM_FLOAT)
                && rate >= TahoeAudioQuality.MIN_RATE && rate <= TahoeAudioQuality.MAX_RATE
                && channels >= 1 && channels <= 2;
    }
}
