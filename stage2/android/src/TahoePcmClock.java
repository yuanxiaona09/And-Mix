package dev.amautomix.diagnostics;

import java.util.ArrayList;

/** Converts rendered playout to source time using the actual native hop lengths. */
final class TahoePcmClock {
    private static final class Span {
        long endInput;
        long endOutput;
        final int inputHop;
        final int outputHop;

        Span(long endInput, long endOutput, int inputHop, int outputHop) {
            this.endInput = endInput;
            this.endOutput = endOutput;
            this.inputHop = inputHop;
            this.outputHop = outputHop;
        }
    }

    private final int sampleRate;
    private final ArrayList<Span> spans = new ArrayList<>();

    TahoePcmClock(int sampleRate) {
        this.sampleRate = sampleRate;
    }

    void append(int inputFrames, int outputFrames) {
        if (spans.isEmpty()) {
            spans.add(new Span(inputFrames, outputFrames, inputFrames, outputFrames));
            return;
        }
        Span last = spans.get(spans.size() - 1);
        long inputEnd = last.endInput + inputFrames;
        long outputEnd = last.endOutput + outputFrames;
        if ((long) last.inputHop * outputFrames == (long) last.outputHop * inputFrames) {
            last.endInput = inputEnd;
            last.endOutput = outputEnd;
        } else {
            spans.add(new Span(inputEnd, outputEnd, inputFrames, outputFrames));
        }
    }

    long sourceDurationUs(long outputUs) {
        if (outputUs <= 0 || spans.isEmpty()) return outputUs;
        double frames = outputUs * (sampleRate / 1_000_000.0);
        int low = 0;
        int high = spans.size() - 1;
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (frames <= spans.get(middle).endOutput) high = middle;
            else low = middle + 1;
        }
        Span span = spans.get(low);
        double sourceFrames = span.endInput + (frames - span.endOutput) * span.inputHop / span.outputHop;
        return Math.round(sourceFrames * (1_000_000.0 / sampleRate));
    }
}
