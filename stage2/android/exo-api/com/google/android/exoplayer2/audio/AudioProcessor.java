package com.google.android.exoplayer2.audio;

import java.nio.ByteBuffer;

/** Compile-only stub; runtime uses Apple's bundled ExoPlayer classes. */
public interface AudioProcessor {
    ByteBuffer EMPTY_BUFFER = ByteBuffer.allocateDirect(0);

    final class AudioFormat {
        public static final AudioFormat NOT_SET = new AudioFormat(-1, -1, -1);
        public final int sampleRate;
        public final int channelCount;
        public final int encoding;

        public AudioFormat(int sampleRate, int channelCount, int encoding) {
            this.sampleRate = sampleRate;
            this.channelCount = channelCount;
            this.encoding = encoding;
        }
    }

    final class UnhandledAudioFormatException extends Exception {
        public UnhandledAudioFormatException(AudioFormat format) {}
        public UnhandledAudioFormatException(String message) {}
    }

    AudioFormat configure(AudioFormat input) throws UnhandledAudioFormatException;
    boolean isActive();
    void queueInput(ByteBuffer input);
    void queueEndOfStream();
    ByteBuffer getOutput();
    boolean isEnded();
    void flush();
    void reset();
}
