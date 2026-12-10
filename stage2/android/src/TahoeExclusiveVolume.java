package dev.amautomix.diagnostics;

/** Salt Player-style safe volume controller for Exclusive (BIT_PERFECT / UAC2)
 *  output.
 *
 *  Many USB dongles / DACs lack hardware UAC2 volume control or reset to 0 dB
 *  (full scale) when opened in exclusive mode, which can damage hearing.
 *  This controller:
 *   1. Synchronizes with Android's STREAM_MUSIC volume ratio and applies a
 *      perceptual power-law taper (ratio^2.5) so low-volume steps stay fine
 *      and comfortable.
 *   2. Applies an initial safe-cap ceiling when entering exclusive mode if the
 *      system volume cannot be read (defaults to 35% -> ~-23 dB, never 0 dB).
 *   3. Smooths gain changes over ~10 ms per-sample linear ramp to eliminate
 *      zipper noise / clicks during volume adjustment.
 *   4. Guarantees true 0-modification bit-perfect bypass when gain == 1.0f
 *      (100% volume and settled ramp). */
public final class TahoeExclusiveVolume {
    /** Safe fallback ratio when Android AudioManager volume is unavailable. */
    public static final float SAFE_FALLBACK_RATIO = 0.35f;
    /** Perceptual taper exponent (Salt Player-like smooth curve):
     *  0.2 -> -35 dB, 0.5 -> -15 dB, 0.8 -> -4.8 dB, 1.0 -> 0 dB. */
    public static final double TAPER_EXPONENT = 2.5;
    private static final float UNITY_EPSILON = 1e-6f;

    private volatile float targetRatio = SAFE_FALLBACK_RATIO;
    private volatile float targetGain = ratioToGain(SAFE_FALLBACK_RATIO);
    private volatile boolean muted = false;
    private float currentGain = targetGain;

    /** Maps a normalized [0.0, 1.0] system volume ratio to linear amplitude
     *  using a perceptual curve. 0.0 -> 0.0 (mute), 1.0 -> 1.0 (bit-perfect). */
    public static float ratioToGain(float ratio) {
        if (!Float.isFinite(ratio) || ratio <= 0.0f) return 0.0f;
        if (ratio >= 1.0f) return 1.0f;
        return (float) Math.pow(ratio, TAPER_EXPONENT);
    }

    /** Updates target volume from Android STREAM_MUSIC (index / maxIndex).
     *  Safe to call from any thread (e.g., BroadcastReceiver on main thread). */
    public void setSystemVolume(int index, int maxIndex) {
        if (maxIndex <= 0) {
            setRatio(SAFE_FALLBACK_RATIO);
            return;
        }
        float clamped = Math.max(0.0f, Math.min(1.0f, (float) index / (float) maxIndex));
        setRatio(clamped);
    }

    /** Sets normalized volume ratio in [0.0, 1.0]. */
    public void setRatio(float ratio) {
        float clamped = Float.isFinite(ratio) ? Math.max(0.0f, Math.min(1.0f, ratio)) : SAFE_FALLBACK_RATIO;
        this.targetRatio = clamped;
        this.targetGain = ratioToGain(clamped);
    }

    /** Resets both target and current gain immediately (e.g. on exclusive open
     *  before the first block starts playing so there is no full-scale burst). */
    public void snapToSystemVolume(int index, int maxIndex) {
        setSystemVolume(index, maxIndex);
        this.currentGain = this.muted ? 0.0f : this.targetGain;
    }

    /** Snaps directly to a normalized [0.0, 1.0] ratio without ramp. */
    public void snapToRatio(float ratio) {
        setRatio(ratio);
        this.currentGain = this.muted ? 0.0f : this.targetGain;
    }

    public void setMuted(boolean muted) {
        this.muted = muted;
    }

    public boolean isMuted() {
        return muted;
    }

    public float targetRatio() {
        return targetRatio;
    }

    public float targetGain() {
        return muted ? 0.0f : targetGain;
    }

    public float currentGain() {
        return currentGain;
    }

    /** True when volume is at full scale (0 dB) and the ramp has settled, so
     *  callers can completely bypass software multiplication for bit-perfect
     *  integrity. */
    public boolean isBitPerfectUnity() {
        return !muted
                && Math.abs(targetGain - 1.0f) <= UNITY_EPSILON
                && Math.abs(currentGain - 1.0f) <= UNITY_EPSILON;
    }

    /** Applies smoothed perceptual volume in-place on interleaved float32 PCM.
     *  Returns true if samples were modified, false if skipped at unity 1.0. */
    public boolean applyInPlace(float[] interleaved, int frames, int channels, int sampleRate) {
        if (interleaved == null || frames <= 0 || channels <= 0) return false;
        float desired = muted ? 0.0f : targetGain;
        if (Math.abs(desired - 1.0f) <= UNITY_EPSILON
                && Math.abs(currentGain - 1.0f) <= UNITY_EPSILON) {
            currentGain = 1.0f;
            return false;
        }
        // ~10 ms smoothing ramp to prevent clicks / zipper noise.
        int rampFrames = Math.max(16, sampleRate > 0 ? sampleRate / 100 : 480);
        float maxStep = 1.0f / (float) rampFrames;
        float g = currentGain;
        for (int f = 0; f < frames; f++) {
            float diff = desired - g;
            if (Math.abs(diff) <= maxStep) {
                g = desired;
            } else {
                g += Math.copySign(maxStep, diff);
            }
            int base = f * channels;
            for (int c = 0; c < channels; c++) {
                interleaved[base + c] *= g;
            }
        }
        currentGain = g;
        return true;
    }
}
