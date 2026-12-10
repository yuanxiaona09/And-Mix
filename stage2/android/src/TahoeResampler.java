package dev.amautomix.diagnostics;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Stage 2 high-quality audio resampler bridging Java to libam_hq_resample.so.
 *
 *  Supports two native engines:
 *   - ENGINE_SOXR (0, default): libsoxr 0.1.3 VHQ/HQ linear-phase resampler.
 *   - ENGINE_KAISER_SINC (1): pure-C Kaiser-windowed polyphase sinc resampler.
 *
 *  Supports 16-bit, 24-bit packed LE, 32-bit int, and 32-bit float PCM, plus
 *  click-free hot engine switching (~5 ms linear crossfade) during playback. */
public final class TahoeResampler implements AutoCloseable {
    public static final int ENGINE_SOXR = 0;
    public static final int ENGINE_KAISER_SINC = 1;

    public static final int QUALITY_HQ = 0;
    public static final int QUALITY_VHQ = 1;

    public static final int ENC_PCM_16BIT = 2;
    public static final int ENC_PCM_FLOAT = 4;
    public static final int ENC_PCM_24BIT = 21;
    public static final int ENC_PCM_32BIT = 22;

    static final int EXO_PCM_24BIT = 0x20000000;
    static final int EXO_PCM_32BIT = 0x30000000;

    private static volatile boolean nativeLoaded;
    private static volatile String loadError;

    public static synchronized boolean loadFromApk(String apkPath) {
        if (nativeLoaded) return true;
        if (apkPath == null || apkPath.isEmpty()) return false;
        try {
            System.load(apkPath + "!/lib/arm64-v8a/libam_hq_resample.so");
            nativeLoaded = true;
            loadError = null;
            return true;
        } catch (UnsatisfiedLinkError | RuntimeException failure) {
            loadError = failure.getClass().getSimpleName() + ": " + failure.getMessage();
            return false;
        }
    }

    public static synchronized boolean loadNativePath(String path) {
        if (nativeLoaded) return true;
        if (path == null || path.isEmpty()) return false;
        try {
            System.load(path);
            nativeLoaded = true;
            loadError = null;
            return true;
        } catch (UnsatisfiedLinkError | RuntimeException failure) {
            loadError = failure.getClass().getSimpleName() + ": " + failure.getMessage();
            return false;
        }
    }

    public static boolean isNativeLoaded() {
        return nativeLoaded;
    }

    public static String loadError() {
        return loadError;
    }

    public static int parseEngine(String name) {
        if ("kaiser".equalsIgnoreCase(name)) return ENGINE_KAISER_SINC;
        return ENGINE_SOXR;
    }

    public static String engineName(int engine) {
        return engine == ENGINE_KAISER_SINC ? "kaiser" : "soxr";
    }

    public static int normalizeEncoding(int encoding) {
        return switch (encoding) {
            case ENC_PCM_16BIT -> ENC_PCM_16BIT;
            case ENC_PCM_FLOAT -> ENC_PCM_FLOAT;
            case ENC_PCM_24BIT, EXO_PCM_24BIT -> ENC_PCM_24BIT;
            case ENC_PCM_32BIT, EXO_PCM_32BIT -> ENC_PCM_32BIT;
            default -> 0;
        };
    }

    public static int bytesPerSample(int normalizedEncoding) {
        return switch (normalizedEncoding) {
            case ENC_PCM_16BIT -> 2;
            case ENC_PCM_24BIT -> 3;
            case ENC_PCM_32BIT, ENC_PCM_FLOAT -> 4;
            default -> 0;
        };
    }

    /** Resolves the output AudioFormat encoding for ExoPlayer's DefaultAudioSink
     *  (system AudioTrack). Never returns ExoPlayer-internal encodings
     *  (EXO_PCM_24BIT = 0x20000000, EXO_PCM_32BIT = 0x30000000), which Android's
     *  AudioTrack rejects with ConfigurationException. For system AudioTrack,
     *  24-bit / 32-bit / float all map to ENC_PCM_FLOAT (full 24-bit+ precision
     *  into AudioFlinger's float mixer). */
    public static int resolveSystemTailEncoding(int inputEncoding, String outputBits) {
        // On ExoPlayer's toIntPcmAvailableAudioProcessors chain (PCM_16BIT),
        // SonicAudioProcessor sits downstream of TahoeAudioProcessor and strictly
        // requires ENCODING_PCM_16BIT. Returning PCM_FLOAT throws
        // UnhandledAudioFormatException and aborts/skips every 16-bit track.
        // Exclusive USB DAC mode packs 24/32-bit directly in TahoeExclusiveOutput.
        if (inputEncoding == ENC_PCM_16BIT) {
            return ENC_PCM_16BIT;
        }
        int safeInput = (inputEncoding == EXO_PCM_24BIT || inputEncoding == EXO_PCM_32BIT)
                ? ENC_PCM_FLOAT
                : inputEncoding;
        if (outputBits == null || "auto".equalsIgnoreCase(outputBits)) return safeInput;
        return switch (outputBits) {
            case "16" -> ENC_PCM_16BIT;
            case "24", "32", "float" -> ENC_PCM_FLOAT;
            default -> safeInput;
        };
    }

    private final int inRate;
    private final int outRate;
    private final int channels;
    private final int quality;
    private volatile int engine;
    private long handle;

    /* Pending hot-switch state (only touched on the audio thread). */
    private volatile int requestedEngine;
    private long crossfadeOldHandle;
    private int crossfadeRemaining;
    private int crossfadeTotal;
    private ByteBuffer crossfadeTemp;

    public TahoeResampler(int engine, int inRate, int outRate, int channels, int quality) {
        if (!nativeLoaded) {
            throw new IllegalStateException("libam_hq_resample not loaded: " + loadError);
        }
        if (inRate <= 0 || outRate <= 0 || channels < 1 || channels > 2) {
            throw new IllegalArgumentException("Invalid resampler format: "
                    + inRate + "->" + outRate + " ch=" + channels);
        }
        this.inRate = inRate;
        this.outRate = outRate;
        this.channels = channels;
        this.quality = quality;
        this.engine = engine;
        this.requestedEngine = engine;
        this.handle = nativeCreate(engine, inRate, outRate, channels, quality);
        if (this.handle == 0) {
            throw new IllegalStateException("nativeCreate failed for engine=" + engineName(engine));
        }
    }

    public int inRate() { return inRate; }
    public int outRate() { return outRate; }
    public int channels() { return channels; }
    public int engine() { return engine; }

    /** Requests a click-free hot switch to another engine (SoXR <-> Kaiser Sinc).
     *  Safe to call from any thread; applied on the audio thread at the next block. */
    public void requestEngineSwitch(int newEngine) {
        if (newEngine != ENGINE_SOXR && newEngine != ENGINE_KAISER_SINC) return;
        this.requestedEngine = newEngine;
    }

    public int maxOutputFrames(int inFrames) {
        if (inFrames <= 0) return 64;
        long est = (long) Math.ceil((double) inFrames * outRate / (double) inRate) + 128L;
        return (int) Math.min(Integer.MAX_VALUE, est);
    }

    public int processFloat(float[] in, int inFrames, float[] out, int maxOutFrames) {
        if (handle == 0) return 0;
        applyPendingEngineSwitch();
        if (crossfadeOldHandle != 0 && crossfadeRemaining > 0) {
            float[] oldOut = new float[maxOutFrames * channels];
            int oldFrames = nativeProcessFloat(crossfadeOldHandle, in, inFrames, oldOut, maxOutFrames);
            int newFrames = nativeProcessFloat(handle, in, inFrames, out, maxOutFrames);
            int produced = Math.max(0, newFrames);
            int blend = Math.min(Math.min(Math.max(0, oldFrames), produced), crossfadeRemaining);
            for (int f = 0; f < blend; f++) {
                float alpha = 1.0f - ((float) (crossfadeRemaining - f) / (float) crossfadeTotal);
                float inv = 1.0f - alpha;
                int base = f * channels;
                for (int c = 0; c < channels; c++) {
                    out[base + c] = oldOut[base + c] * inv + out[base + c] * alpha;
                }
            }
            crossfadeRemaining -= blend;
            if (crossfadeRemaining <= 0) {
                nativeDestroy(crossfadeOldHandle);
                crossfadeOldHandle = 0;
            }
            return produced;
        }
        return nativeProcessFloat(handle, in, inFrames, out, maxOutFrames);
    }

    /** Processes direct ByteBuffers containing interleaved PCM.
     *  Returns number of output frames written to {@code out}. */
    public int processBytes(ByteBuffer in, int inFrames, int inEncoding,
                            ByteBuffer out, int outEncoding) {
        if (handle == 0 || out == null) return 0;
        int normIn = normalizeEncoding(inEncoding);
        int normOut = normalizeEncoding(outEncoding);
        int outSampleBytes = bytesPerSample(normOut);
        if (normIn == 0 || normOut == 0 || outSampleBytes == 0) return -1;
        int maxOutFrames = out.remaining() / (channels * outSampleBytes);
        if (maxOutFrames <= 0) return 0;

        applyPendingEngineSwitch();
        int inOffset = (in != null) ? in.position() : 0;
        int outOffset = out.position();

        if (crossfadeOldHandle != 0 && crossfadeRemaining > 0) {
            int needBytes = maxOutFrames * channels * outSampleBytes;
            if (crossfadeTemp == null || crossfadeTemp.capacity() < needBytes) {
                crossfadeTemp = ByteBuffer.allocateDirect(needBytes).order(ByteOrder.nativeOrder());
            } else {
                crossfadeTemp.clear();
            }
            int oldFrames = nativeProcessBytes(crossfadeOldHandle, in, inOffset, inFrames, normIn,
                    crossfadeTemp, 0, maxOutFrames, normOut);
            int newFrames = nativeProcessBytes(handle, in, inOffset, inFrames, normIn,
                    out, outOffset, maxOutFrames, normOut);
            int produced = Math.max(0, newFrames);
            int blend = Math.min(Math.min(Math.max(0, oldFrames), produced), crossfadeRemaining);
            if (blend > 0) {
                blendEncodedPcm(crossfadeTemp, out, outOffset, blend, normOut);
            }
            crossfadeRemaining -= blend;
            if (crossfadeRemaining <= 0) {
                nativeDestroy(crossfadeOldHandle);
                crossfadeOldHandle = 0;
            }
            if (produced > 0) {
                out.position(outOffset + produced * channels * outSampleBytes);
            }
            return produced;
        }

        int produced = nativeProcessBytes(handle, in, inOffset, inFrames, normIn,
                out, outOffset, maxOutFrames, normOut);
        if (produced > 0) {
            out.position(outOffset + produced * channels * outSampleBytes);
        }
        return produced;
    }

    private void applyPendingEngineSwitch() {
        int next = requestedEngine;
        if (next == engine || handle == 0) return;
        long nextHandle = nativeCreate(next, inRate, outRate, channels, quality);
        if (nextHandle == 0) {
            requestedEngine = engine;
            return;
        }
        if (crossfadeOldHandle != 0) {
            nativeDestroy(crossfadeOldHandle);
        }
        crossfadeOldHandle = handle;
        handle = nextHandle;
        engine = next;
        crossfadeTotal = Math.max(16, outRate / 200); // ~5 ms crossfade
        crossfadeRemaining = crossfadeTotal;
    }

    private void blendEncodedPcm(ByteBuffer oldBuf, ByteBuffer newBuf, int newOffset,
                                 int frames, int normEnc) {
        int sampleBytes = bytesPerSample(normEnc);
        for (int f = 0; f < frames; f++) {
            float alpha = 1.0f - ((float) (crossfadeRemaining - f) / (float) crossfadeTotal);
            float inv = 1.0f - alpha;
            for (int c = 0; c < channels; c++) {
                int idx = (f * channels + c) * sampleBytes;
                int nIdx = newOffset + idx;
                if (normEnc == ENC_PCM_16BIT) {
                    short o = oldBuf.getShort(idx);
                    short n = newBuf.getShort(nIdx);
                    int v = Math.round(o * inv + n * alpha);
                    newBuf.putShort(nIdx, (short) Math.max(-32768, Math.min(32767, v)));
                } else if (normEnc == ENC_PCM_FLOAT) {
                    float o = oldBuf.getFloat(idx);
                    float n = newBuf.getFloat(nIdx);
                    newBuf.putFloat(nIdx, o * inv + n * alpha);
                } else if (normEnc == ENC_PCM_24BIT) {
                    int o = read24(oldBuf, idx);
                    int n = read24(newBuf, nIdx);
                    int v = Math.round(o * inv + n * alpha);
                    write24(newBuf, nIdx, Math.max(-8388608, Math.min(8388607, v)));
                } else if (normEnc == ENC_PCM_32BIT) {
                    int o = oldBuf.getInt(idx);
                    int n = newBuf.getInt(nIdx);
                    long v = Math.round(o * (double) inv + n * (double) alpha);
                    newBuf.putInt(nIdx, (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, v)));
                }
            }
        }
    }

    private static int read24(ByteBuffer buf, int off) {
        int v = (buf.get(off) & 0xFF)
                | ((buf.get(off + 1) & 0xFF) << 8)
                | (buf.get(off + 2) << 16);
        return v;
    }

    private static void write24(ByteBuffer buf, int off, int v) {
        buf.put(off, (byte) (v & 0xFF));
        buf.put(off + 1, (byte) ((v >> 8) & 0xFF));
        buf.put(off + 2, (byte) ((v >> 16) & 0xFF));
    }

    public void flush() {
        if (handle != 0) nativeFlush(handle);
        if (crossfadeOldHandle != 0) {
            nativeDestroy(crossfadeOldHandle);
            crossfadeOldHandle = 0;
            crossfadeRemaining = 0;
        }
    }

    @Override
    public void close() {
        if (handle != 0) {
            nativeDestroy(handle);
            handle = 0;
        }
        if (crossfadeOldHandle != 0) {
            nativeDestroy(crossfadeOldHandle);
            crossfadeOldHandle = 0;
            crossfadeRemaining = 0;
        }
    }

    private static native long nativeCreate(int engine, int inRate, int outRate, int channels, int quality);
    private static native int nativeProcessFloat(long handle, float[] in, int inFrames,
                                                 float[] out, int maxOutFrames);
    private static native int nativeProcessBytes(long handle,
                                                 ByteBuffer in, int inOffset, int inFrames, int inEncoding,
                                                 ByteBuffer out, int outOffset, int maxOutFrames, int outEncoding);
    private static native void nativeFlush(long handle);
    private static native void nativeDestroy(long handle);
}
