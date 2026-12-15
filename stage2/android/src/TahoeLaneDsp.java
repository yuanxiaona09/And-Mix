package dev.amautomix.diagnostics;

/** Per-lane transition stage: high-pass, low-pass and transition gain.
 *
 * <p>Runs on float32 interleaved PCM at the sink input rate, so every cutoff is
 * expressed in real Hz on the same scale for both lanes. The gain ramp is applied per frame to avoid zipper
 * noise when the control plane changes the target between blocks.
 *
 * <p>Threading: setters may be called from the control thread. They only publish
 * requests; coefficients and ramp state are touched exclusively inside
 * {@link #process} on the audio thread. Defaults are neutral, so an unarmed
 * lane costs nothing.
 */
final class TahoeLaneDsp {
    /** 25G83 AU parameter automation is sampled far below a host AudioProcessor
     *  block. Keep cutoffs on a <=10 ms / <=512 frame grid so a fast HP/LP sweep
     *  does not step once per 4096-frame decoder block (85-93 ms). */
    private static final int MAX_SUB_BLOCK_FRAMES = 128;
    private static final int TARGET_STEP_HZ = 400; // 2.5 ms
    private final int channels;
    private final int rate;
    private final int serial;
    private final java.util.function.Consumer<String> log;
    private final TahoeBiquad lowPass;
    private final TahoeBiquad highPass;
    private long lastLiveLogMs;
    private double lastLoggedLowPass = Double.NaN;
    private double lastLoggedHighPass = Double.NaN;

    private volatile double requestGain = 1;
    private volatile double requestLowPass;
    private volatile double requestHighPass;
    private volatile TahoeLaneTimeline timeline;

    private double appliedGain = 1;
    private double appliedLowPass;
    private double appliedHighPass;
    private int subBlocks;

    private float currentGain = 1f;
    private float targetGain = 1f;
    private volatile long position;
    private long timelinePosition = Long.MIN_VALUE;
    private double timelineRate = 1.0;
    private long activeFrames;

    TahoeLaneDsp(int channels, int rate) {
        this(channels, rate, -1, null);
    }

    TahoeLaneDsp(int channels, int rate, int serial,
                 java.util.function.Consumer<String> log) {
        this.channels = channels;
        this.rate = rate;
        this.serial = serial;
        this.log = log;
        lowPass = new TahoeBiquad(TahoeBiquad.LOW_PASS, channels, rate);
        highPass = new TahoeBiquad(TahoeBiquad.HIGH_PASS, channels, rate);
    }

    /** Cutoff update granularity: <= 10 ms and always <= 512 frames. */
    int subBlockFrames() {
        int byTime = Math.max(1, Math.round(rate / (float) TARGET_STEP_HZ));
        return Math.max(1, Math.min(MAX_SUB_BLOCK_FRAMES, byTime));
    }

    /** Number of sub-blocks processed so far; host regression only. */
    int subBlockCount() {
        return subBlocks;
    }

    /** Cutoff in Hz; anything non-positive or at/above Nyquist disables it. */
    void setLowPass(double hz) {
        requestLowPass = Double.isFinite(hz) && hz > 0 ? hz : 0;
    }

    void setHighPass(double hz) {
        requestHighPass = Double.isFinite(hz) && hz > 0 ? hz : 0;
    }

    /** Linear gain. Values outside [0,4] are clamped; NaN is ignored. */
    void setGain(double gain) {
        if (!Double.isFinite(gain)) return;
        requestGain = Math.max(0, Math.min(4, gain));
    }

    /** Arms an absolute-frame automation. Takes over gain and cutoffs until
     *  cleared or reset. */
    void setTimeline(TahoeLaneTimeline value) {
        timeline = value;
        activeFrames = 0;
    }

    void clearTimeline() {
        timeline = null;
        requestGain = 1;
        requestLowPass = 0;
        requestHighPass = 0;
    }

    long position() {
        return position;
    }

    /** Absolute song-frame position used to evaluate the automation timeline.
     *  Independent of the output-frame counter when a time-stretcher is active. */
    void setTimelinePosition(long frame) {
        setTimelinePosition(frame, 1.0);
    }

    /** Absolute song-frame position plus song frames advanced per output frame.
     *  The rate converts each processed sub-block to the song clock. */
    void setTimelinePosition(long frame, double songFramesPerOutputFrame) {
        timelinePosition = frame;
        timelineRate = Double.isFinite(songFramesPerOutputFrame) && songFramesPerOutputFrame > 0
                ? songFramesPerOutputFrame : 1.0;
    }

    boolean neutral() {
        return !lowPass.active() && !highPass.active()
                && currentGain == 1f && targetGain == 1f;
    }

    /** Compact state for change-logging; requests only. */
    String state() {
        return "gain=" + requestGain + " low=" + requestLowPass + " high=" + requestHighPass;
    }

    /** Drops the active lane timeline. Called only when the transition ends. */
    void reset() {
        // Clear the timeline first so resetStream() takes its transition-end
        // branch and clears the held cutoffs as well. Keeping the old order
        // left requestHighPass/requestLowPass armed forever.
        timeline = null;
        resetStream();
        activeFrames = 0;
        lastLiveLogMs = 0;
        lastLoggedLowPass = 0;
        lastLoggedHighPass = 0;
    }

    /** Resets the PCM/filter stream state after an ExoPlayer flush or a sink
     *  reconfigure, but keeps the active transition timeline. A flush/seamless
     *  reconfigure is normal lifecycle, not a transition cancel. */
    void resetStream() {
        requestGain = 1;
        // An ExoPlayer flush inside a transition is not a cancel: keep the
        // armed cutoffs so the next block re-applies the held final value.
        if (timeline == null) {
            requestLowPass = 0;
            requestHighPass = 0;
            // Disable the biquads immediately. Merely zeroing the requests is
            // not enough because appliedLowPass/appliedHighPass are reset to 0
            // below, so the next applyRequests() would see "no change" and
            // leave the old coefficients active forever.
            lowPass.setCutoff(0);
            highPass.setCutoff(0);
        }
        appliedGain = 1;
        appliedLowPass = 0;
        appliedHighPass = 0;
        currentGain = 1f;
        targetGain = 1f;
        position = 0;
        timelinePosition = Long.MIN_VALUE;
        timelineRate = 1.0;
        lowPass.reset();
        highPass.reset();
    }

    long activeFrames() {
        return activeFrames;
    }

    boolean hasTimeline() {
        return timeline != null;
    }

    /** True when the armed timeline covers this song frame. */
    boolean hit(long frame) {
        TahoeLaneTimeline active = timeline;
        return active != null && frame >= active.startFrame() && frame <= active.endFrame();
    }

    long windowStart() {
        TahoeLaneTimeline active = timeline;
        return active == null ? Long.MIN_VALUE : active.startFrame();
    }

    long windowEnd() {
        TahoeLaneTimeline active = timeline;
        return active == null ? Long.MAX_VALUE : active.endFrame();
    }

    /** Processes interleaved float32 PCM in place. Cutoffs are re-evaluated on
     *  a <=10 ms / <=512 frame grid; biquad history and the gain ramp stay
     *  continuous across every sub-block. */
    void process(float[] pcm, int frames) {
        if (frames <= 0) return;
        if (timeline != null) activeFrames += frames;
        int step = subBlockFrames();
        int offset = 0;
        double timelineAt = timelinePosition != Long.MIN_VALUE ? timelinePosition : position;
        double rateScale = timelinePosition != Long.MIN_VALUE ? timelineRate : 1.0;
        while (offset < frames) {
            int sub = Math.min(step, frames - offset);
            long subSongFrames = Math.max(1L, Math.round(sub * rateScale));
            if (position == 0 && offset == 0 && timeline != null) {
                double g0 = timeline.at(Math.round(timelineAt)).gain();
                currentGain = (float) Math.max(0, Math.min(4, g0));
            }
            applyTimeline(Math.round(timelineAt), (int) subSongFrames);
            applyRequests();
            boolean filtering = lowPass.active() || highPass.active();
            boolean ramping = currentGain != targetGain;
            if (filtering) {
                highPass.process(pcm, offset, sub);
                lowPass.process(pcm, offset, sub);
            }
            if (ramping || currentGain != 1f) {
                applyGain(pcm, offset, sub);
                currentGain = targetGain;
            }
            offset += sub;
            timelineAt += sub * rateScale;
            subBlocks++;
        }
        position += frames;
    }

    private void applyTimeline(long at, int frames) {
        TahoeLaneTimeline active = timeline;
        if (active == null) return;
        TahoeLaneTimeline.State start = active.at(at);
        TahoeLaneTimeline.State end = active.at(at + frames);
        // 1:1 macOS 25G83 curve values evaluated on <=2.5 ms DF1 sub-blocks.
        requestLowPass = start.lowPass();
        requestHighPass = start.highPass();
        requestGain = Math.max(0, Math.min(4, end.gain()));
        // 25G83 holds the final value after the placement ends. Keep the
        // timeline armed (at() returns the last key) until disarm/reset; a
        // done() bypass here leaked high frequencies while the lane was still
        // fading.
    }

    private void applyRequests() {
        double gain = requestGain;
        double low = requestLowPass;
        double high = requestHighPass;
        if (low != appliedLowPass) {
            lowPass.setCutoff(low);
            appliedLowPass = low;
        }
        if (high != appliedHighPass) {
            highPass.setCutoff(high);
            appliedHighPass = high;
        }
        if (gain != appliedGain) {
            appliedGain = gain;
            targetGain = (float) gain;
        }
        if (log != null && (lowPass.active() || highPass.active())) {
            long now = System.currentTimeMillis();
            boolean first = lastLiveLogMs == 0;
            boolean changedEdge = low != lastLoggedLowPass || high != lastLoggedHighPass;
            if (first || now < lastLiveLogMs || now - lastLiveLogMs >= 1000
                    || (changedEdge && lastLiveLogMs == 0)) {
                lastLiveLogMs = now;
                lastLoggedLowPass = low;
                lastLoggedHighPass = high;
                log.accept("tahoe-lane-dsp-live serial=" + serial
                        + " lp=" + low + " hp=" + high);
            }
        }
    }

    private void applyGain(float[] pcm, int offset, int frames) {
        float gain = currentGain;
        float step = (targetGain - currentGain) / frames;
        int start = offset * channels;
        int end = start + frames * channels;
        for (int index = start; index < end; index += channels) {
            for (int channel = 0; channel < channels; channel++) {
                pcm[index + channel] *= gain;
            }
            gain += step;
        }
    }
}
