package dev.amautomix.diagnostics;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Pure-Java PCM packing, TPDF dithering, and dual-lane AutoMix mixer for the
 *  single exclusive BIT_PERFECT output stream.
 *
 *  - Single-lane mode: passes audio directly through {@link TahoeExclusiveVolume}
 *    and packs into the DAC's negotiated BIT_PERFECT encoding (16 / 24 / 32-bit
 *    integer or float32). When volume is 100% unity and input/output encodings
 *    match, callers can copy bytes verbatim for 100% bit-perfect integrity.
 *  - Dual-lane mode (AutoMix crossfade): sums outgoing * outGain + incoming *
 *    inGain in float32, applies gentle peak protection, applies smoothed
 *    Salt Player-style safe volume, and packs to the DAC's BIT_PERFECT format. */
public final class TahoeExclusiveMixer {
    public static final int ENC_PCM_16BIT = 2;
    public static final int ENC_PCM_FLOAT = 4;
    public static final int ENC_PCM_24BIT_PACKED = 21;
    public static final int ENC_PCM_32BIT = 22;

    private int ditherState = 0x2468ACE1;

    /** Ring buffer for the secondary (incoming) lane during AutoMix transitions.
     *  Stores UNSCALED float32 interleaved samples so live crossfade gain
     *  updates apply at mix/playout time rather than decode time. */
    private float[] secondaryRing = new float[0];
    private int ringRead = 0;
    private int ringWrite = 0;
    private int ringSamples = 0;
    private long secondaryMixedSamples = 0L;
    private float currentSecondaryGain = -1.0f;
    private boolean secondaryAborted = false;

    public static int bytesPerSample(int encoding) {
        return switch (encoding) {
            case ENC_PCM_16BIT -> 2;
            case ENC_PCM_24BIT_PACKED -> 3;
            case ENC_PCM_32BIT, ENC_PCM_FLOAT -> 4;
            default -> 0;
        };
    }

    /** True if single-lane PCM can be copied byte-for-byte with zero DSP. */
    public static boolean canBypassBitPerfect(int inEncoding, int outEncoding,
                                              float laneGain, boolean hasSecondaryAudio,
                                              TahoeExclusiveVolume volume) {
        return !hasSecondaryAudio
                && inEncoding == outEncoding
                && bytesPerSample(inEncoding) > 0
                && Math.abs(laneGain - 1.0f) <= 1e-6f
                && volume != null
                && volume.isBitPerfectUnity();
    }

    public synchronized void clearSecondary() {
        ringRead = 0;
        ringWrite = 0;
        ringSamples = 0;
        secondaryMixedSamples = 0L;
        currentSecondaryGain = -1.0f;
        secondaryAborted = true;
        notifyAll();
    }

    public synchronized void resetSecondarySession() {
        secondaryMixedSamples = 0L;
        currentSecondaryGain = -1.0f;
        secondaryAborted = false;
    }

    public synchronized void wakeSecondaryWriters() {
        secondaryAborted = true;
        notifyAll();
    }

    public synchronized int secondaryBufferedSamples() {
        return ringSamples;
    }

    public synchronized long secondaryMixedFrames(int channels) {
        return channels > 0 ? (secondaryMixedSamples / channels) : 0L;
    }

    /** Legacy non-blocking push kept for unit tests (scales by laneGain if != 1). */
    public synchronized void pushSecondary(float[] samples, int count, float laneGain) {
        if (samples == null || count <= 0) return;
        secondaryAborted = false;
        ensureRingCapacity(ringSamples + count);
        int cap = secondaryRing.length;
        for (int i = 0; i < count; i++) {
            secondaryRing[ringWrite] = samples[i] * laneGain;
            ringWrite++;
            if (ringWrite == cap) ringWrite = 0;
        }
        ringSamples += count;
        notifyAll();
    }

    /** Returns how many additional frames can be pushed into the secondary ring
     *  without exceeding {@code maxBufferedFrames}. Never blocks. */
    public synchronized int secondaryFreeFrames(int channels, int maxBufferedFrames) {
        if (channels <= 0) return 0;
        int bufferedFrames = ringSamples / channels;
        return Math.max(0, maxBufferedFrames - bufferedFrames);
    }

    /** Non-blocking push of unscaled secondary-lane float32 interleaved samples.
     *  Never calls {@code wait()} so ExoPlayer's single playback thread (which
     *  drives both outgoing and incoming renderers sequentially) can NEVER deadlock! */
    public synchronized int pushSecondaryNonBlocking(float[] samples, int offset, int count) {
        if (samples == null || count <= 0) return 0;
        secondaryAborted = false;
        ensureRingCapacity(ringSamples + count);
        int cap = secondaryRing.length;
        for (int i = 0; i < count; i++) {
            secondaryRing[ringWrite] = samples[offset + i];
            ringWrite++;
            if (ringWrite == cap) ringWrite = 0;
        }
        ringSamples += count;
        return count;
    }

    /** Prepends {@code zeroSamples} of leading silence into the secondary ring so
     *  an early incoming lane waits for the exact transition sample on primary. */
    public synchronized void pushSecondarySilence(int zeroSamples) {
        if (zeroSamples <= 0) return;
        secondaryAborted = false;
        ensureRingCapacity(ringSamples + zeroSamples);
        int cap = secondaryRing.length;
        for (int i = 0; i < zeroSamples; i++) {
            secondaryRing[ringWrite] = 0.0f;
            ringWrite++;
            if (ringWrite == cap) ringWrite = 0;
        }
        ringSamples += zeroSamples;
    }

    /** Drains up to {@code maxSamples} from the secondary ring (applying
     *  {@code secondaryGain} + safe volume) when promoting secondary to primary. */
    public synchronized int drainSecondaryToPrimary(float[] dst, int maxSamples, int channels,
                                                    int sampleRate, float secondaryGain,
                                                    TahoeExclusiveVolume volume) {
        if (ringSamples <= 0 || dst == null || maxSamples <= 0 || channels <= 0) return 0;
        int bound = Math.min(maxSamples, dst.length);
        int take = (Math.min(ringSamples, bound) / channels) * channels;
        if (take <= 0) return 0;
        int cap = secondaryRing.length;
        float g = currentSecondaryGain < 0.0f ? secondaryGain : currentSecondaryGain;
        float step = (secondaryGain - g) / Math.max(1, take / channels);
        for (int i = 0; i < take; i += channels) {
            g += step;
            for (int c = 0; c < channels; c++) {
                dst[i + c] = secondaryRing[ringRead] * g;
                ringRead++;
                if (ringRead == cap) ringRead = 0;
            }
        }
        currentSecondaryGain = secondaryGain;
        ringSamples -= take;
        secondaryMixedSamples += take;
        if (ringSamples == 0) {
            ringRead = 0;
            ringWrite = 0;
        }
        if (volume != null) {
            volume.applyInPlace(dst, take / channels, channels, sampleRate);
        }
        notifyAll();
        return take;
    }

    /** Backward-compatible overload where secondary samples were pre-scaled. */
    public synchronized boolean mixPrimaryInPlace(float[] primary, int frames, int channels,
                                                  int sampleRate, float primaryGain,
                                                  TahoeExclusiveVolume volume) {
        return mixPrimaryInPlace(primary, frames, channels, sampleRate, primaryGain, 1.0f, volume);
    }

    /** Mixes primary lane samples (scaled by {@code primaryGain}) with any
     *  buffered secondary lane samples (scaled live by {@code secondaryGain}
     *  with click-free smoothing) in-place, then applies safe volume. */
    public synchronized boolean mixPrimaryInPlace(float[] primary, int frames, int channels,
                                                  int sampleRate, float primaryGain,
                                                  float secondaryGain,
                                                  TahoeExclusiveVolume volume) {
        if (primary == null || frames <= 0 || channels <= 0) return false;
        int totalSamples = frames * channels;
        boolean modified = false;

        if (Math.abs(primaryGain - 1.0f) > 1e-6f) {
            for (int i = 0; i < totalSamples; i++) {
                primary[i] *= primaryGain;
            }
            modified = true;
        }

        if (ringSamples > 0) {
            int mixCount = (Math.min(totalSamples, ringSamples) / channels) * channels;
            int mixFrames = mixCount / channels;
            int cap = secondaryRing.length;
            float secG = currentSecondaryGain < 0.0f ? secondaryGain : currentSecondaryGain;
            float rampFrames = Math.max(1, Math.min(mixFrames, sampleRate / 200)); // ~5 ms ramp
            float step = (secondaryGain - secG) / rampFrames;
            // Pure linear float32 summation matching macOS 25G83 / CoreAudio HAL mixer
            // (no custom limiter or soft-clipper; Sound Check provides headroom and
            // integer DAC packing clamps at [-1.0, 1.0] at the final output stage).
            int idx = 0;
            for (int f = 0; f < mixFrames; f++) {
                if (f < rampFrames) secG += step;
                else secG = secondaryGain;
                for (int c = 0; c < channels; c++) {
                    primary[idx] = primary[idx] + secondaryRing[ringRead] * secG;
                    ringRead++;
                    if (ringRead == cap) ringRead = 0;
                    idx++;
                }
            }
            currentSecondaryGain = secondaryGain;
            ringSamples -= mixCount;
            secondaryMixedSamples += mixCount;
            if (ringSamples == 0) {
                ringRead = 0;
                ringWrite = 0;
            }
            notifyAll();
            modified = true;
        }

        if (volume != null && volume.applyInPlace(primary, frames, channels, sampleRate)) {
            modified = true;
        }
        return modified;
    }

    /** Decodes interleaved PCM bytes from {@code src} into float32 {@code dst}. */
    public static int decodeBytesToFloat(ByteBuffer src, int byteOffset, int byteCount,
                                         int encoding, float[] dst) {
        int bps = bytesPerSample(encoding);
        if (src == null || dst == null || bps <= 0 || byteCount <= 0) return 0;
        int samples = Math.min(byteCount / bps, dst.length);
        ByteOrder origOrder = src.order();
        src.order(ByteOrder.LITTLE_ENDIAN);
        try {
            if (encoding == ENC_PCM_16BIT) {
                for (int i = 0; i < samples; i++) {
                    dst[i] = src.getShort(byteOffset + i * 2) * (1.0f / 32768.0f);
                }
            } else if (encoding == ENC_PCM_24BIT_PACKED) {
                for (int i = 0; i < samples; i++) {
                    int p = byteOffset + i * 3;
                    int v = (src.get(p) & 0xFF)
                            | ((src.get(p + 1) & 0xFF) << 8)
                            | (src.get(p + 2) << 16);
                    dst[i] = v * (1.0f / 8388608.0f);
                }
            } else if (encoding == ENC_PCM_32BIT) {
                for (int i = 0; i < samples; i++) {
                    dst[i] = (float) (src.getInt(byteOffset + i * 4) * (1.0 / 2147483648.0));
                }
            } else if (encoding == ENC_PCM_FLOAT) {
                for (int i = 0; i < samples; i++) {
                    dst[i] = src.getFloat(byteOffset + i * 4);
                }
            }
            return samples;
        } finally {
            src.order(origOrder);
        }
    }

    /** Encodes float32 interleaved samples into {@code dst} in the target
     *  BIT_PERFECT PCM encoding with TPDF dithering for 16/24-bit integer output. */
    public int encodeFloatToBytes(float[] src, int samples, int encoding,
                                  ByteBuffer dst, boolean applyDither) {
        int bps = bytesPerSample(encoding);
        if (src == null || dst == null || bps <= 0 || samples <= 0) return 0;
        dst.order(ByteOrder.LITTLE_ENDIAN);
        dst.clear();
        if (encoding == ENC_PCM_16BIT) {
            for (int i = 0; i < samples; i++) {
                float s = clampUnit(src[i]) * 32767.0f;
                if (applyDither) s += nextTpdf();
                int v = Math.round(s);
                if (v > 32767) v = 32767;
                else if (v < -32768) v = -32768;
                dst.putShort((short) v);
            }
        } else if (encoding == ENC_PCM_24BIT_PACKED) {
            for (int i = 0; i < samples; i++) {
                double s = (double) clampUnit(src[i]) * 8388607.0;
                if (applyDither) s += nextTpdf();
                int v = (int) Math.round(s);
                if (v > 8388607) v = 8388607;
                else if (v < -8388608) v = -8388608;
                dst.put((byte) (v & 0xFF));
                dst.put((byte) ((v >> 8) & 0xFF));
                dst.put((byte) ((v >> 16) & 0xFF));
            }
        } else if (encoding == ENC_PCM_32BIT) {
            for (int i = 0; i < samples; i++) {
                double s = (double) clampUnit(src[i]) * 2147483647.0;
                long v = Math.round(s);
                if (v > Integer.MAX_VALUE) v = Integer.MAX_VALUE;
                else if (v < Integer.MIN_VALUE) v = Integer.MIN_VALUE;
                dst.putInt((int) v);
            }
        } else if (encoding == ENC_PCM_FLOAT) {
            for (int i = 0; i < samples; i++) {
                dst.putFloat(src[i]);
            }
        }
        dst.flip();
        return samples * bps;
    }

    private float nextTpdf() {
        int s = ditherState;
        s = s * 1664525 + 1013904223;
        float r1 = ((s >>> 8) * (1.0f / 16777216.0f)) - 0.5f;
        s = s * 1664525 + 1013904223;
        float r2 = ((s >>> 8) * (1.0f / 16777216.0f)) - 0.5f;
        ditherState = s;
        return r1 - r2;
    }

    private static float clampUnit(float x) {
        if (x > 1.0f) return 1.0f;
        if (x < -1.0f) return -1.0f;
        return x;
    }

    /** Computes how many frames to drop (positive) or silence-pad (negative) on
     *  the current secondary write so the first mixed secondary sample lands at
     *  the exact same transition offset as the current primary write cursor. */
    public static long computeSecondaryAlignDelta(long primaryWritten,
                                                  long armedLeadStartFrame,
                                                  int armedFollowPrerollFrames,
                                                  long alreadyDroppedFrames,
                                                  int sampleRate) {
        long targetTotalDrop = (primaryWritten - armedLeadStartFrame) + armedFollowPrerollFrames;
        long maxClamp = Math.max(1L, sampleRate) * 2L;
        if (targetTotalDrop > maxClamp) targetTotalDrop = maxClamp;
        if (targetTotalDrop < -maxClamp) targetTotalDrop = -maxClamp;
        return targetTotalDrop - alreadyDroppedFrames;
    }

    private void ensureRingCapacity(int needed) {
        if (secondaryRing.length >= needed) return;
        int next = Math.max(8192, secondaryRing.length * 2);
        while (next < needed) next *= 2;
        float[] grown = new float[next];
        if (ringSamples > 0) {
            int first = Math.min(ringSamples, secondaryRing.length - ringRead);
            System.arraycopy(secondaryRing, ringRead, grown, 0, first);
            int rem = ringSamples - first;
            if (rem > 0) {
                System.arraycopy(secondaryRing, 0, grown, first, rem);
            }
        }
        secondaryRing = grown;
        ringRead = 0;
        ringWrite = ringSamples;
    }
}
