package dev.amautomix.diagnostics;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Keeps the PCM immediately before the first scheduled speed change. */
final class TahoePcmHistory {
    private final ByteBuffer tail;
    private final int sampleRate;
    private final int frameBytes;
    private long endUs = Long.MIN_VALUE;
    private long bufferUs = Long.MIN_VALUE;
    private int bufferStart;
    private ByteBuffer snapshot;
    private ByteBuffer original;

    TahoePcmHistory(int sampleRate, int frameBytes) {
        this.sampleRate = sampleRate;
        this.frameBytes = frameBytes;
        int frames = TahoePcmStream.windowFrames(sampleRate) * 7 / 8;
        tail = ByteBuffer.allocateDirect(frames * frameBytes).order(ByteOrder.nativeOrder());
    }

    void stage(ByteBuffer input, long presentationUs) {
        if (input != original || presentationUs != bufferUs) {
            if (!continuesAt(presentationUs)) tail.clear();
            original = input;
            bufferUs = presentationUs;
            bufferStart = input.position();
            if (snapshot == null || snapshot.capacity() < input.remaining()) {
                snapshot = ByteBuffer.allocateDirect(input.remaining());
            }
            snapshot.clear();
            snapshot.put(input.duplicate());
            snapshot.flip();
        }
    }

    void stageWrite(ByteBuffer input, long framesWritten, boolean newBuffer) {
        if (newBuffer || original == null) stage(input, framesWritten * 1_000_000L / sampleRate);
    }

    void observe(int from, int to) {
        if (to <= from || original == null) return;
        int count = Math.min(to - from, tail.capacity());
        if (count > tail.remaining()) {
            int discarded = count - tail.remaining();
            tail.flip().position(discarded);
            tail.compact();
        }
        ByteBuffer chunk = snapshot.duplicate();
        chunk.limit(to - bufferStart).position(to - bufferStart - count);
        tail.put(chunk);
        endUs = bufferUs + (to - bufferStart) / frameBytes * 1_000_000L / sampleRate;
    }

    void clear() {
        tail.clear();
        original = null;
        endUs = Long.MIN_VALUE;
    }

    ByteBuffer prefix(long presentationUs, int expectedRate, int expectedFrameBytes) {
        if (expectedRate != sampleRate || expectedFrameBytes != frameBytes
                || tail.hasRemaining() || !continuesAt(presentationUs)) return null;
        return (ByteBuffer) tail.duplicate().order(ByteOrder.nativeOrder()).flip();
    }

    ByteBuffer prefixAtEnd(int expectedRate, int expectedFrameBytes) {
        return prefix(endUs, expectedRate, expectedFrameBytes);
    }

    private boolean continuesAt(long presentationUs) {
        return endUs != Long.MIN_VALUE && Math.abs(presentationUs - endUs) <= 2_000;
    }
}
