package dev.amautomix.diagnostics;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** One PCM16 time-pitch stream owned by a single audio pipeline. */
final class TahoePcmStream {
    private final ByteBuffer state;
    private final int frameBytes;
    private final int floatFrameBytes;
    final int windowFrames;

    static int windowFrames(int sampleRate) {
        return sampleRate < 8192 ? 512 : sampleRate < 16384 ? 1024
                : sampleRate < 32768 ? 2048 : sampleRate < 65536 ? 4096 : 8192;
    }

    TahoePcmStream(int sampleRate, int channels) {
        if (sampleRate <= 0 || (channels != 1 && channels != 2)) {
            throw new IllegalArgumentException("Expected mono or stereo PCM16");
        }
        frameBytes = Short.BYTES * channels;
        floatFrameBytes = Float.BYTES * channels;
        state = ByteBuffer.allocateDirect(nativeStorageSize()).order(ByteOrder.nativeOrder());
        windowFrames = windowFrames(sampleRate);
        if (!nativeInit(state, windowFrames, channels)) {
            throw new IllegalStateException("NewTimePitch initialization failed");
        }
    }

    int queue(ByteBuffer input) {
        checkBuffer(input);
        int accepted = nativeQueue(state, input, input.position(), input.remaining() / frameBytes);
        if (accepted < 0) throw new IllegalArgumentException("Invalid PCM16 input buffer");
        input.position(input.position() + accepted * frameBytes);
        return accepted;
    }

    int process(double rate) {
        return nativeProcess(state, rate);
    }

    void finish() {
        nativeFinish(state);
    }

    int drain(ByteBuffer output) {
        checkBuffer(output);
        if (output.isReadOnly()) throw new IllegalArgumentException("PCM16 output is read-only");
        int drained = nativeDrain(state, output, output.position(), output.remaining() / frameBytes);
        if (drained < 0) throw new IllegalArgumentException("Invalid PCM16 output buffer");
        output.position(output.position() + drained * frameBytes);
        return drained;
    }

    int queueFloat(ByteBuffer input) {
        checkFloatBuffer(input);
        int accepted = nativeQueueFloat(state, input, input.position(),
                input.remaining() / floatFrameBytes);
        if (accepted < 0) throw new IllegalArgumentException("Invalid float32 input buffer");
        input.position(input.position() + accepted * floatFrameBytes);
        return accepted;
    }

    int drainFloat(ByteBuffer output) {
        checkFloatBuffer(output);
        if (output.isReadOnly()) throw new IllegalArgumentException("float32 output is read-only");
        int drained = nativeDrainFloat(state, output, output.position(),
                output.remaining() / floatFrameBytes);
        if (drained < 0) throw new IllegalArgumentException("Invalid float32 output buffer");
        output.position(output.position() + drained * floatFrameBytes);
        return drained;
    }

    private void checkFloatBuffer(ByteBuffer buffer) {
        if (!buffer.isDirect()
                || (buffer.position() % Float.BYTES) != 0
                || buffer.remaining() % floatFrameBytes != 0) {
            throw new IllegalArgumentException("Expected aligned native direct float32");
        }
    }

    private void checkBuffer(ByteBuffer buffer) {
        if (!buffer.isDirect() || (buffer.position() % Short.BYTES) != 0
                || buffer.remaining() % frameBytes != 0) {
            throw new IllegalArgumentException("Expected aligned native direct PCM16");
        }
    }

    private static native int nativeStorageSize();
    private static native boolean nativeInit(ByteBuffer state, int window, int channels);
    private static native int nativeQueue(ByteBuffer state, ByteBuffer pcm, int offset, int frames);
    private static native int nativeProcess(ByteBuffer state, double rate);
    private static native void nativeFinish(ByteBuffer state);
    private static native int nativeDrain(ByteBuffer state, ByteBuffer pcm, int offset, int frames);
    private static native int nativeQueueFloat(ByteBuffer state, ByteBuffer pcm, int offset, int frames);
    private static native int nativeDrainFloat(ByteBuffer state, ByteBuffer pcm, int offset, int frames);
}
