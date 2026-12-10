package dev.amautomix.diagnostics;

/** Stereo/mono biquad (RBJ low-pass / high-pass) with per-channel state.
 *
 * <p>Pure Java, no Android dependency, so the transition filter can be host
 * tested. It is deliberately block oriented: coefficients are recomputed only
 * when the requested cutoff changes, which keeps a per-block cutoff ramp cheap
 * while avoiding clicks from per-sample recomputation.
 */
final class TahoeBiquad {
    static final int LOW_PASS = 1;
    static final int HIGH_PASS = 2;
    /** 25G83 DSPGraph binds {@code HP1r}/{@code LP1r} at 0, so the CoreAudio
     *  quality is {@code exp10(0.05 * resonance) = 1.0}. Keeping this in one
     *  place makes the Java port numerically identical to
     *  {@code am_apple_style8_filter_coefficients}. */
    private static final double RESONANCE = 0.0;
    /** CoreAudio clamps the normalized angle before taking sin/cos. */
    private static final double MAX_ANGLE = 3.1101767270538954;

    private final int type;
    private final int channels;
    private final int rate;
    // Direct Form I state (matches 25G83 CoreAudio 0x195DC) so per-sub-block
    // cutoff updates never introduce DF2T state discontinuities.
    private final double[] x1;
    private final double[] x2;
    private final double[] y1;
    private final double[] y2;
    private double b0 = 1, b1, b2, a1, a2;
    private double appliedCutoff = Double.NaN;
    private boolean bypass = true;

    TahoeBiquad(int type, int channels, int rate) {
        if ((type != LOW_PASS && type != HIGH_PASS) || channels < 1 || channels > 2 || rate <= 0) {
            throw new IllegalArgumentException("Invalid biquad");
        }
        this.type = type;
        this.channels = channels;
        this.rate = rate;
        this.x1 = new double[channels];
        this.x2 = new double[channels];
        this.y1 = new double[channels];
        this.y2 = new double[channels];
    }

    /** Cutoff in Hz. A non-finite or non-positive value disables the stage. */
    void setCutoff(double hz) {
        if (!Double.isFinite(hz) || hz <= 0 || hz >= rate * 0.4995) {
            bypass = true;
            appliedCutoff = Double.NaN;
            return;
        }
        bypass = false;
        if (hz == appliedCutoff) return;
        appliedCutoff = hz;
        // Faithful port of am_apple_style8_filter_coefficients (25G83
        // AudioToolboxCore AULowpass1/AUHipass1). The native routine computes
        // [a1, a2, b0, b1, b2]; TahoeBiquad stores the same RBJ form directly.
        double normalized = (2.0 * Math.max(hz, 10.0)) / rate;
        double angle = Math.min(normalized, 0.99) * Math.PI;
        double quality = Math.pow(10.0, RESONANCE * 0.05);
        double omega = Math.min(angle, MAX_ANGLE);
        double cosine = Math.cos(omega);
        double alpha = Math.sin(omega) / (quality + quality);
        double numerator = (type == HIGH_PASS ? cosine + 1.0 : 1.0 - cosine) * 0.5;
        double middle = numerator * (type == HIGH_PASS ? -2.0 : 2.0);
        double denominator = 1.0 / (alpha + 1.0);
        a1 = (cosine * -2.0) * denominator;
        a2 = denominator * (1.0 - alpha);
        b0 = denominator * numerator;
        b1 = denominator * middle;
        b2 = denominator * numerator;
    }

    /** Coefficients in {@code [b0, b1, b2, a1, a2]} order for host regression. */
    double[] coefficients() {
        return new double[]{b0, b1, b2, a1, a2};
    }

    boolean active() {
        return !bypass;
    }

    void reset() {
        java.util.Arrays.fill(x1, 0);
        java.util.Arrays.fill(x2, 0);
        java.util.Arrays.fill(y1, 0);
        java.util.Arrays.fill(y2, 0);
    }

    /** Filters interleaved float32 PCM in place. */
    void process(float[] pcm, int frames) {
        process(pcm, 0, frames);
    }

    /** Filters {@code frames} frames starting at {@code frameOffset} using
     *  Direct Form I (matching 25G83 CoreAudio 0x195DC) for click-free sweeps. */
    void process(float[] pcm, int frameOffset, int frames) {
        if (bypass || frames <= 0) return;
        int start = frameOffset * channels;
        int end = start + frames * channels;
        for (int index = start; index < end; index += channels) {
            for (int channel = 0; channel < channels; channel++) {
                double input = pcm[index + channel];
                double output = b0 * input + b1 * x1[channel] + b2 * x2[channel]
                        - a1 * y1[channel] - a2 * y2[channel];
                x2[channel] = x1[channel];
                x1[channel] = input;
                y2[channel] = y1[channel];
                y1[channel] = output;
                pcm[index + channel] = (float) output;
            }
        }
    }
}
