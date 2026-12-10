package com.google.android.exoplayer2.audio;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Compile-only stub matching the app's BaseAudioProcessor. */
public abstract class BaseAudioProcessor implements AudioProcessor {
    private ByteBuffer buffer = EMPTY_BUFFER;
    private ByteBuffer outputBuffer = EMPTY_BUFFER;
    private boolean inputEnded;
    protected AudioFormat inputAudioFormat = AudioFormat.NOT_SET;
    protected AudioFormat outputAudioFormat = AudioFormat.NOT_SET;
    private AudioFormat pendingInput = AudioFormat.NOT_SET;
    private AudioFormat pendingOutput = AudioFormat.NOT_SET;

    public final AudioFormat configure(AudioFormat format) throws UnhandledAudioFormatException {
        pendingInput = format;
        pendingOutput = onConfigure(format);
        return isActive() ? pendingOutput : AudioFormat.NOT_SET;
    }

    public final void flush() {
        outputBuffer = EMPTY_BUFFER;
        inputEnded = false;
        inputAudioFormat = pendingInput;
        outputAudioFormat = pendingOutput;
        onFlush();
    }

    public ByteBuffer getOutput() {
        ByteBuffer result = outputBuffer;
        outputBuffer = EMPTY_BUFFER;
        return result;
    }

    public boolean isActive() { return pendingOutput != AudioFormat.NOT_SET; }
    public boolean isEnded() { return inputEnded && outputBuffer == EMPTY_BUFFER; }

    public final void queueEndOfStream() {
        inputEnded = true;
        onQueueEndOfStream();
    }

    public final ByteBuffer replaceOutputBuffer(int size) {
        if (buffer.capacity() < size) buffer = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
        else buffer.clear();
        outputBuffer = buffer;
        return buffer;
    }

    public final void reset() {
        flush();
        buffer = EMPTY_BUFFER;
        pendingInput = pendingOutput = inputAudioFormat = outputAudioFormat = AudioFormat.NOT_SET;
        onReset();
    }

    public AudioFormat onConfigure(AudioFormat format) throws UnhandledAudioFormatException {
        return AudioFormat.NOT_SET;
    }
    public void onFlush() {}
    public void onQueueEndOfStream() {}
    public void onReset() {}
    public abstract void queueInput(ByteBuffer input);
}
