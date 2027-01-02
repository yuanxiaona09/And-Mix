package dev.amautomix.diagnostics;

import android.util.Log;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Per-renderer audio processor, implemented as a dynamic proxy.
 *
 *  <p>LSPosed loads modules in their own class loader, which cannot resolve the
 *  app's {@code com.google.android.exoplayer2} classes. Extending
 *  {@code BaseAudioProcessor} therefore fails with {@code NoClassDefFoundError}
 *  before any hook is installed. This class implements the app's
 *  {@code AudioProcessor} interface through {@link Proxy}: the handler lives in
 *  the module loader, the interface and its {@code AudioFormat} cross the
 *  boundary reflectively.
 *
 *  <p>Pipeline: the per-lane transition stage ({@link TahoeLaneDsp}:
 *  high-pass, low-pass, gain) runs at the sink's own input rate. Mixing two
 *  lanes is never done here; AudioFlinger still sums the two AudioTracks.
 */
public final class TahoeAudioProcessor implements InvocationHandler {
    static final int EXO_PCM_24BIT = 0x20000000;
    static final int EXO_PCM_32BIT = 0x30000000;
    private static final String TAG = "AMAutoMixDiag";
    private static final AtomicInteger SERIAL = new AtomicInteger();
    private static final List<WeakReference<TahoeAudioProcessor>> LIVE = new CopyOnWriteArrayList<>();
    private static final ByteBuffer EMPTY = ByteBuffer.allocateDirect(0);
    private static final java.util.List<Object[]> IDENTITY_OWNERS =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    private static volatile boolean observe;
    private static volatile Consumer<String> logSink;

    private static Class<?> formatClass;
    private static java.lang.reflect.Constructor<?> formatCtor;
    private static Object notSet;
    private static Field formatRate;
    private static Field formatChannels;
    private static Field formatEncoding;

    record HqResamplePolicy(boolean enabled, int engine, int targetRate, String outputBits) {}

    private static volatile HqResamplePolicy hqPolicy =
            new HqResamplePolicy(false, TahoeResampler.ENGINE_SOXR, 0, "auto");

    static void setHqResamplePolicy(boolean enabled, int engine, int targetRate, String outputBits) {
        String bits = (outputBits == null || outputBits.isEmpty()) ? "auto" : outputBits;
        hqPolicy = new HqResamplePolicy(enabled, engine, targetRate, bits);
        for (WeakReference<TahoeAudioProcessor> reference : LIVE) {
            TahoeAudioProcessor processor = reference.get();
            if (processor != null) {
                processor.requestHotEngineSwitch(engine);
            }
        }
    }

    static void setObserve(boolean value) {
        observe = value;
    }

    static void setLogSink(Consumer<String> sink) {
        logSink = sink;
    }

    /** Creates the proxy that the app's sink accepts. */
    static TahoeAudioProcessor create(ClassLoader appLoader, Class<?> processorInterface)
            throws ReflectiveOperationException {
        initFormats(appLoader);
        TahoeAudioProcessor handler = new TahoeAudioProcessor();
        handler.proxy = Proxy.newProxyInstance(appLoader, new Class<?>[]{processorInterface}, handler);
        return handler;
    }

    private static synchronized void initFormats(ClassLoader appLoader) throws ReflectiveOperationException {
        if (formatClass != null) return;
        Class<?> type = Class.forName("com.google.android.exoplayer2.audio.AudioProcessor$AudioFormat",
                false, appLoader);
        Field rate = type.getField("sampleRate");
        Field channels = type.getField("channelCount");
        Field encoding = type.getField("encoding");
        Field notSetField = type.getField("NOT_SET");
        notSetField.setAccessible(true);
        formatRate = rate;
        formatChannels = channels;
        formatEncoding = encoding;
        notSet = notSetField.get(null);
        formatCtor = type.getConstructor(int.class, int.class, int.class);
        formatClass = type;
    }

    static List<TahoeAudioProcessor> live() {
        List<TahoeAudioProcessor> result = new ArrayList<>();
        for (WeakReference<TahoeAudioProcessor> reference : LIVE) {
            TahoeAudioProcessor processor = reference.get();
            if (processor == null) {
                LIVE.remove(reference);
            } else if (processor.dsp != null) {
                result.add(processor);
            }
        }
        return result;
    }

    static void bindOwner(Object renderer, TahoeAudioProcessor processor) {
        if (renderer == null || processor == null) return;
        for (Object[] entry : IDENTITY_OWNERS) {
            if (((WeakReference<?>) entry[0]).get() == renderer) IDENTITY_OWNERS.remove(entry);
        }
        IDENTITY_OWNERS.add(new Object[]{
                new WeakReference<>(renderer), new WeakReference<>(processor)});
    }

    static TahoeAudioProcessor forOwner(Object renderer) {
        if (renderer == null) return null;
        for (Object[] entry : IDENTITY_OWNERS) {
            Object owner = ((WeakReference<?>) entry[0]).get();
            if (owner == null) {
                IDENTITY_OWNERS.remove(entry);
                continue;
            }
            if (owner == renderer) {
                Object value = ((WeakReference<?>) entry[1]).get();
                return value instanceof TahoeAudioProcessor processor ? processor : null;
            }
        }
        return null;
    }

    /** True while an outgoing Smart 33/44 lane still owns a reverb tail that
     *  must stay on its AudioTrack. The player's release gate consults this so
     *  fade-reset cannot destroy the 5-6 s AUReverb2 drain. */
    static boolean smartTailReleaseHeld() {
        for (TahoeAudioProcessor processor : live()) {
            if (processor.holdsSmartTail()) return true;
        }
        return false;
    }

    /** Neutralises every live lane. Used when a transition is cancelled without a
     *  sink flush, so no lane is left half-faded. */
    static void disarmAll(String reason) {
        int count = 0;
        for (TahoeAudioProcessor processor : live()) {
            TahoeLaneDsp stage = processor.dsp;
            if (stage != null) {
                if (processor.holdsSmartTail()) {
                    stage.reset();
                    processor.clearEffects(true, false, false);
                    processor.resetGraphBypass();
                    processor.emit("tahoe-smart-tail-arm serial=" + processor.serial
                            + " endFrame=" + processor.smart.endFrame()
                            + " tailEndFrame=" + processor.smart.tailEndFrame());
                } else if (processor.holdsIncomingPitchTail()) {
                    // C26-11: keep the incoming pitch stretcher/ratePlan to finish draining
                    // smoothly, but immediately neutralise Core 26/27 filters & bypass.
                    stage.reset();
                    processor.dsp27Arm = null;
                    processor.dsp27ActiveFrames = 0L;
                    processor.resetGraphBypass();
                    processor.clearEffects(false, true, true);
                    processor.emit("tahoe-pitch-tail-arm serial=" + processor.serial
                            + " rate=" + processor.playbackRate);
                } else if (processor.keepsUnityPitch()) {
                    stage.reset();
                    processor.clearEffects(false, true, false);
                    processor.resetGraphBypass();
                    processor.emit("tahoe-module-pitch-unity serial=" + processor.serial
                            + " inputFrames=" + processor.pitch.inputFrames()
                            + " outputFrames=" + processor.pitch.outputFrames()
                            + " rate=" + processor.playbackRate + " reason=disarm-hold");
                } else {
                    stage.reset();
                    processor.clearEffects(false, false, false);
                    processor.resetGraphBypass();
                }
                count++;
            }
        }
        // Clear every live processor, including an outgoing lane whose DSP was
        // already detached at fade-reset. The summary reads before this call.
        for (WeakReference<TahoeAudioProcessor> reference : LIVE) {
            TahoeAudioProcessor processor = reference.get();
            if (processor != null) processor.resetTransitionFrames();
        }
        if (count > 0) emit("disarm reason=" + reason + " lanes=" + count);
        resetSmartReverbEvidence();
    }

    private final int serial = SERIAL.incrementAndGet();
    private Object proxy;
    private boolean registered;
    private int inRate;
    private int outRate;
    private int inEncoding;
    private int tailRate;
    private int tailEncoding;
    private volatile TahoeResampler tailResampler;
    private ByteBuffer resampleSpare = EMPTY;
    private int channels;
    private int sampleBytes;
    private boolean active;
    private boolean ended;
    private TahoeLaneDsp dsp;
    private record Dsp27Arm(TahoeTransitionPlan plan, int lane, TahoeDsp27.MultiChannel dsp,
                            double startSec, double endSec) {}
    private volatile Dsp27Arm dsp27Arm;
    private long dsp27ActiveFrames = 0L;
    private long dsp27LastLiveLogMs = 0L;
    private TahoeBeatRatePlan ratePlan;
    private TahoeSmartPcm smart;
    private final TahoeGraphBypass graphBypass = new TahoeGraphBypass();
    private double songAtAnchor = Double.NaN;
    private long framesAtAnchor;
    private boolean anchorFromPts;
    /** ExoPlayer period offset: song = presentationTimeUs - rendererOffsetUs,
     *  exactly the host's MediaPeriodHolder.toPeriodTime conversion. */
    private volatile long rendererOffsetUs;
    private long lastPtsUs = Long.MIN_VALUE;
    private volatile long observedPtsUs = Long.MIN_VALUE;
    private volatile long inFramesSinceObservedPts = 0L;
    private volatile boolean exclusiveManagedAlignment = false;
    private volatile java.util.function.IntConsumer exclusivePrerollSink;
    private byte[] rawScratch = new byte[16384];
    private float[] decodeScratch = new float[8192];
    private volatile int lane = -1;
    private boolean firstHitLogged;
    private boolean prerollApplied;
    private double prerollArmedRate = Double.NaN;
    private boolean smartReported;
    private boolean smartTailEntered;
    private long smartTailHoldDeadlineMs;
    private int startCompensationFrames;
    private int startCompensatedTotalFrames;
    private int startDelayFrames;
    private boolean startCompensated;
    private long transitionOriginNs;
    private android.media.AudioTrack leadTrackRef;
    private long leadTransitionStartOutFrame;
    private int leadTrackSampleRate;
    private boolean playoutAligned;
    private double plannedSongStartSec = Double.NaN;
    private volatile double leadPlannedSongStartSec = Double.NaN;
    private volatile long leadStartOutFrame = -1L;
    private int prerollOutputFrames;
    private boolean prerollOffsetMeasured;
    private boolean stopPitchAtUnity;
    private long pitchDrainDeadlineMs;
    /** Transition-scoped DSP frame total. Unlike {@code TahoeLaneDsp.activeFrames}
     *  this survives ExoPlayer's flush/reset and a detached DSP instance, so the
     *  transition summary can still report the outgoing lane after fade-reset. */
    private final TahoeTransitionFrames transitionFrames = new TahoeTransitionFrames();
    /** Song frame after the Smart send_gain ramp (25G83 0 -> 0.75), so the
     *  deltaRms probe measures reverb, not the input HP/LP filter. */
    private long smartProbeFrame = Long.MAX_VALUE;
    private long smartActiveFrames;
    private static final ThreadLocal<Long> BLOCK_PTS = new ThreadLocal<>();
    private static volatile double lastSmartReverbDeltaRms = Double.NaN;
    private static volatile int lastSmartReverbSerial = -1;

    interface ConfigureListener {
        void onConfigured(TahoeAudioProcessor processor, int outputRate, boolean formatChanged);
    }

    private static volatile ConfigureListener configureListener;

    static void setConfigureListener(ConfigureListener listener) {
        configureListener = listener;
    }

    static double lastSmartReverbDeltaRms() {
        return lastSmartReverbDeltaRms;
    }

    /** Clear the one-shot Smart evidence after a summary/disarm so a cancelled
     *  transition cannot report the previous window's deltaRms. */
    static void resetSmartReverbEvidence() {
        lastSmartReverbDeltaRms = Double.NaN;
        lastSmartReverbSerial = -1;
    }

    static int lastSmartReverbSerial() {
        return lastSmartReverbSerial;
    }

    static void setBlockPts(long presentationTimeUs) {
        BLOCK_PTS.set(presentationTimeUs);
    }

    static void clearBlockPts() {
        BLOCK_PTS.remove();
    }
    private ByteBuffer output = EMPTY;
    private ByteBuffer spare = EMPTY;
    private byte[] carry = new byte[0];
    private long framesIn;
    private long framesOut;
    /** Frames that entered the time stretcher. The difference against
     *  {@link #framesOut} is the media delta the sink clock adds back. */
    private long sourceFramesOutRate;
    /** Output frame index of the last block where stretching or drop altered
     *  {@code sourceFramesOutRate - framesOut}, so normal 1.0x playback after
     *  a transition freezes the skipped-frame offset instead of creeping. */
    private long lastDeltaOutFrame;
    /** Internal STFT window latency (window - hop) held inside NewTimePitch;
     *  subtracted from {@code sourceFramesOutRate} so pipeline latency is not
     *  misreported as skipped frames when stretching starts. */
    private int pitchLatencyFrames;
    private long blocks;
    private String loggedState = "gain=1 low=0 high=0";

    /** Hi-res module-owned time stretch (the macOS-style path). The sink's
     *  playback parameters reject float output, so the module applies the rate
     *  curve itself and the clock correction is handled by NativePitchClock. */
    private volatile double playbackRate = 1.0;
    private double rateFirst = Double.NaN, rateLast = Double.NaN;
    private double rateMin = Double.POSITIVE_INFINITY, rateMax = Double.NEGATIVE_INFINITY;
    private long rateChanges;
    private long lastRateTraceNs;
    private long pitchInputFrames;
    private long pitchOutputFrames;
    private TahoePcmProcessor pitch;
    private float[] pitchHistory;
    private int pitchHistoryCount;
    private int pitchHistoryPos;
    private int pitchWindow;
    private static final ThreadLocal<ByteBuffer> PITCHED_OUTPUT = new ThreadLocal<>();

    private TahoeAudioProcessor() {}

    Object proxy() { return proxy; }

    int serial() { return serial; }

    int inputRate() { return inRate; }

    int outputRate() { return outRate; }

    int channels() { return channels; }

    void setPlaybackRate(double rate) {
        traceRate(rate);
    }

    /** Single path for both the direct setter and the per-block ratePlan read,
     *  so pitch telemetry reflects what the time stretcher actually consumed. */
    private void traceRate(double rate) {
        if (!Double.isFinite(rate)) return;
        if (!Double.isFinite(rateFirst)) rateFirst = rate;
        if (Double.isFinite(rateLast) && rate != rateLast) rateChanges++;
        rateLast = rate;
        rateMin = Math.min(rateMin, rate);
        rateMax = Math.max(rateMax, rate);
        playbackRate = rate;
        if (prerollApplied && Math.abs(rate - 1.0) >= 1e-4) prerollArmedRate = rate;
        long now = System.nanoTime();
        if (now - lastRateTraceNs >= 1_000_000_000L) {
            lastRateTraceNs = now;
            emit("tahoe-module-pitch-rate serial=" + serial
                    + " first=" + rateFirst + " last=" + rateLast
                    + " min=" + rateMin + " max=" + rateMax
                    + " changes=" + rateChanges
                    + " stretchedIn=" + pitchInputFrames
                    + " stretchedOut=" + pitchOutputFrames);
        }
    }

    double appliedRateMin() { return Double.isFinite(rateMin) ? rateMin : 1.0; }
    double appliedRateMax() { return Double.isFinite(rateMax) ? rateMax : 1.0; }
    long rateChanges() { return rateChanges; }
    long stretchedIn() { return pitchInputFrames; }
    long stretchedOut() { return pitchOutputFrames; }

    long dspActiveFrames() {
        TahoeLaneDsp stage = dsp;
        long frames = Math.max(transitionFrames.total(), stage == null ? 0 : stage.activeFrames());
        return frames + smartActiveFrames;
    }

    long position() {
        TahoeLaneDsp stage = dsp;
        return stage == null ? 0 : stage.position();
    }

    long framesIn() {
        return framesIn;
    }

    /** Frames published by this lane at the sink output rate. */
    long writtenOutFrames() {
        return framesOut;
    }

    /** Media frames already consumed but not yet represented by played-out
     *  frames, interpolated to the current playout position and scaled to the
     *  sink's output sample rate (tailRate when HQ resampling is active). */
    long skippedOutputFrames(long playedOutFrames) {
        long adjustedSource = (pitch != null && pitchLatencyFrames > 0
                && sourceFramesOutRate >= pitchLatencyFrames)
                ? (sourceFramesOutRate - pitchLatencyFrames) : sourceFramesOutRate;
        long base = TahoeSkippedFrames.atPlayed(adjustedSource, framesOut, lastDeltaOutFrame, playedOutFrames);
        if (base != 0 && tailRate > 0 && outRate > 0 && tailRate != outRate) {
            return Math.round(base * (double) tailRate / outRate);
        }
        return base;
    }

    /** Anchors this lane's source song time to the frame counter. */
    void setSongAnchor(double song, long frames) {
        songAtAnchor = song;
        framesAtAnchor = frames;
        anchorFromPts = true;
    }

    /** Period offset from ExoPlayer's MediaPeriodHolder. A change re-anchors
     *  the PTS so a period/stream switch cannot inherit the previous track's
     *  offset. */
    void setRendererOffset(long offsetUs) {
        if (rendererOffsetUs == offsetUs) return;
        rendererOffsetUs = offsetUs;
        anchorFromPts = true;
        firstHitLogged = false;
    }

    long rendererOffsetUs() {
        return rendererOffsetUs;
    }

    void setLane(int lane) {
        this.lane = lane;
        firstHitLogged = false;
    }

    /** True when the incoming was seeked one stretcher window earlier, so the
     *  first block is a silent pre-roll and the live block must start the
     *  stretcher immediately instead of using the unity warm-up fallback. */
    void setPreRollApplied(boolean applied) {
        prerollApplied = applied;
        if (!applied) prerollArmedRate = Double.NaN;
    }

    /** Called from the AudioTrack.play() hook on the incoming lane. The first
     *  playing lane has already been running; drop the audio that would have
     *  played while this track's play() call blocked, so both lanes' first
     *  audible transient lands on the same physical clock. */
    void noteSinkPlayBlock(long elapsedNs) {
        if (exclusiveManagedAlignment) return;
        if (lane != 1 || startCompensated || outRate <= 0) return;
        int frames = TahoeStartAlignment.framesForDelay(elapsedNs, outRate);
        if (frames <= 0) {
            startCompensated = true;
            return;
        }
        startCompensationFrames += frames;
        startCompensatedTotalFrames += frames;
        startCompensated = true;
        emit("tahoe-start-compensation serial=" + serial + " lane=" + lane
                + " elapsedNs=" + elapsedNs + " frames=" + frames);
    }

    /** Microsecond-exact song time at the end of the most recently queued input
     *  buffer, valid even before {@code armLane} or when {@code active == false}. */
    double observedEndSongSec(long fallbackOffsetUs) {
        long pts = observedPtsUs;
        if (pts == Long.MIN_VALUE) return currentSongTimeSec();
        long off = rendererOffsetUs != 0 ? rendererOffsetUs : fallbackOffsetUs;
        double baseSec = (pts - off) / 1_000_000.0;
        if (inRate > 0 && inFramesSinceObservedPts > 0) {
            baseSec += inFramesSinceObservedPts / (double) inRate;
        }
        return baseSec;
    }

    void setExclusiveManagedAlignment(boolean managed) {
        this.exclusiveManagedAlignment = managed;
        if (!managed) this.exclusivePrerollSink = null;
    }

    void setExclusivePrerollSink(java.util.function.IntConsumer sink) {
        this.exclusivePrerollSink = sink;
    }

    /** Current song time (in seconds) of the last input frame processed on this lane. */
    double currentSongTimeSec() {
        if (!Double.isFinite(songAtAnchor) || inRate <= 0) return Double.NaN;
        return songAtAnchor + (framesIn - framesAtAnchor) / (double) inRate;
    }

    /** Binds the outgoing AudioTrack's hardware playback-head coordinate anchor
     *  for transition t=0 so the incoming lane can phase-lock directly to the
     *  outgoing track's AudioFlinger head regardless of output device latency
     *  (wired 3.5mm, USB DAC, phone speaker, or Bluetooth A2DP). */
    void setLeadTrackAnchor(android.media.AudioTrack leadTrack, long transitionStartOutFrame, int trackRate) {
        leadTrackRef = leadTrack;
        leadTransitionStartOutFrame = transitionStartOutFrame;
        leadTrackSampleRate = trackRate;
        playoutAligned = false;
    }

    /** Records the planned outgoing transition start time so the outgoing lane can
     *  capture its exact output-rate frame coordinate when crossing planOutStart
     *  (immune to NewTimePitch STFT latency and pre-arm tempo stretching). */
    void setLeadPlannedSongStartSec(double songStartSec) {
        leadPlannedSongStartSec = songStartSec;
        leadStartOutFrame = -1L;
    }

    long leadStartOutFrame() {
        return leadStartOutFrame;
    }

    double pitchLatencySec() {
        return (pitch != null && pitchLatencyFrames > 0 && outRate > 0)
                ? (pitchLatencyFrames / (double) outRate) : 0.0;
    }

    /** Records the exact wall-clock origin (t=0) and planned song start of the
     *  current Beat transition on the incoming lane so first playout can cancel
     *  both AudioTrack startup lag and any entrance pre-roll lead-in. */
    void setTransitionOriginNs(long originNs, double songStartSec) {
        transitionOriginNs = originNs;
        plannedSongStartSec = songStartSec;
        prerollOutputFrames = 0;
        prerollOffsetMeasured = false;
        playoutAligned = false;
    }

    void notePlayoutProgress(long playedFrames, long nowNs) {
        notePlayoutProgress(null, playedFrames, nowNs);
    }

    /** One-shot physical playout alignment on the incoming lane.
     *
     *  Primary mode (universal, zero device constants): compares the outgoing
     *  AudioTrack's raw hardware playback head directly against this incoming
     *  AudioTrack's raw hardware playback head at the exact same instant.
     *  Because both tracks share the same AudioFlinger output -> DAC/BT/speaker
     *  pipeline, all downstream hardware/AudioTrack latency cancels out
     *  completely (unlike AudioTrackPositionTracker, which subtracts latency).
     *
     *  Fallback mode: wall-clock origin delta when either AudioTrack is unavailable. */
    void notePlayoutProgress(android.media.AudioTrack followTrack, long playedFrames, long nowNs) {
        if (exclusiveManagedAlignment) return;
        if (lane != 1 || playoutAligned || outRate <= 0) return;

        // Primary: universal lead-track vs follow-track raw AudioTrack head lock.
        android.media.AudioTrack leadTrack = leadTrackRef;
        if (leadTrack != null && leadTrackSampleRate > 0
                && leadTrack.getPlayState() == android.media.AudioTrack.PLAYSTATE_PLAYING
                && followTrack != null && followTrack.getSampleRate() > 0
                && followTrack.getPlayState() == android.media.AudioTrack.PLAYSTATE_PLAYING) {
            long followHead = followTrack.getPlaybackHeadPosition() & 0xFFFFFFFFL;
            if (followHead <= 0) return;
            long leadHead = leadTrack.getPlaybackHeadPosition() & 0xFFFFFFFFL;
            int followRate = followTrack.getSampleRate();
            android.media.AudioTimestamp leadTs = new android.media.AudioTimestamp();
            android.media.AudioTimestamp followTs = new android.media.AudioTimestamp();
            boolean hasLeadTs = leadTrack.getTimestamp(leadTs);
            boolean hasFollowTs = followTrack.getTimestamp(followTs);
            // AudioTimestamp.nanoTime uses CLOCK_MONOTONIC (System.nanoTime()),
            // not nowNs (SystemClock.elapsedRealtimeNanos() / CLOCK_BOOTTIME).
            long monoNowNs = System.nanoTime();
            double leadTsFrame = hasLeadTs
                    ? TahoeStartAlignment.interpolateTimestampFrame(
                            leadTs.framePosition, leadTs.nanoTime, monoNowNs, leadTrackSampleRate)
                    : Double.NaN;
            double followTsFrame = hasFollowTs
                    ? TahoeStartAlignment.interpolateTimestampFrame(
                            followTs.framePosition, followTs.nanoTime, monoNowNs, followRate)
                    : Double.NaN;
            TahoeStartAlignment.PlayoutClock clock = TahoeStartAlignment.selectPlayoutClock(
                    leadHead, leadTsFrame, followHead, followTsFrame, followRate);
            if (clock == null) return;
            playoutAligned = true;
            double leadElapsedSec = (clock.leadFrame() - leadTransitionStartOutFrame) / (double) leadTrackSampleRate;
            double followElapsedSec = (clock.followFrame() / (double) followRate)
                    + (startCompensatedTotalFrames / (double) outRate)
                    - (prerollOutputFrames / (double) outRate);
            double lagSec = leadElapsedSec - followElapsedSec;
            if (Math.abs(leadElapsedSec) < 10.0 && Math.abs(lagSec) > 0.008 && Math.abs(lagSec) <= 1.5) {
                if (lagSec > 0.0) {
                    int frames = (int) Math.round(lagSec * outRate);
                    if (frames > 0) {
                        startCompensationFrames += frames;
                        startCompensatedTotalFrames += frames;
                        emit("tahoe-playout-alignment mode=lead-head-lock action=skip serial=" + serial
                                + " leadMs=" + Math.round(leadElapsedSec * 1000.0)
                                + " followMs=" + Math.round(followElapsedSec * 1000.0)
                                + " prerollMs=" + Math.round(prerollOutputFrames * 1000.0 / outRate)
                                + " lagMs=" + Math.round(lagSec * 1000.0)
                                + " frames=" + frames
                                + " clock=" + clock.source());
                    }
                } else {
                    int frames = (int) Math.round(-lagSec * outRate);
                    if (frames > 0) {
                        startDelayFrames += frames;
                        emit("tahoe-playout-alignment mode=lead-head-lock action=delay serial=" + serial
                                + " leadMs=" + Math.round(leadElapsedSec * 1000.0)
                                + " followMs=" + Math.round(followElapsedSec * 1000.0)
                                + " prerollMs=" + Math.round(prerollOutputFrames * 1000.0 / outRate)
                                + " lagMs=" + Math.round(lagSec * 1000.0)
                                + " frames=" + frames
                                + " clock=" + clock.source());
                    }
                }
            } else {
                emit("tahoe-playout-alignment mode=lead-head-lock action=aligned serial=" + serial
                        + " leadMs=" + Math.round(leadElapsedSec * 1000.0)
                        + " followMs=" + Math.round(followElapsedSec * 1000.0)
                        + " prerollMs=" + Math.round(prerollOutputFrames * 1000.0 / outRate)
                        + " lagMs=" + Math.round(lagSec * 1000.0)
                        + " clock=" + clock.source());
            }
            return;
        }

        if (playedFrames <= 0 || transitionOriginNs <= 0) return;
        playoutAligned = true;
        long elapsedNs = nowNs - transitionOriginNs;
        // playedFrames from playedOutFrames() is converted using processor.outputRate() (outRate).
        long playedNs = Math.round(playedFrames * 1_000_000_000.0 / outRate);
        long droppedNs = Math.round(startCompensatedTotalFrames * 1_000_000_000.0 / outRate);
        long prerollNs = Math.round(prerollOutputFrames * 1_000_000_000.0 / outRate);
        long residualNs = elapsedNs - playedNs - droppedNs + prerollNs;
        if (residualNs > 10_000_000L && residualNs <= 1_500_000_000L) {
            int frames = (int) Math.round(residualNs * outRate / 1_000_000_000.0);
            if (frames > 0) {
                startCompensationFrames += frames;
                startCompensatedTotalFrames += frames;
                emit("tahoe-playout-alignment mode=wall-clock serial=" + serial
                        + " elapsedMs=" + (elapsedNs / 1_000_000L)
                        + " playedMs=" + (playedNs / 1_000_000L)
                        + " droppedMs=" + (droppedNs / 1_000_000L)
                        + " prerollMs=" + (prerollNs / 1_000_000L)
                        + " residualMs=" + (residualNs / 1_000_000L)
                        + " frames=" + frames);
            }
        }
    }

    private boolean holdsIncomingPitchTail() {
        return lane == 1 && pitch != null && ratePlan != null
                && Math.abs(playbackRate - 1.0) >= 1e-4;
    }

    private boolean keepsUnityPitch() {
        return lane == 1 && pitch != null;
    }

    /** New transition only; a configure/flush re-arm must preserve the total. */
    void resetTransitionFrames() {
        transitionFrames.reset();
    }

    private volatile TahoePcmProcessor preallocatedPitch;
    private volatile int preallocatedPitchRate;
    private volatile int preallocatedPitchChannels;

    /** Per-block rate curve for Beat-matched time stretching. Pre-allocates the
     *  native NewTimePitch stream off the audio thread so transition entry avoids
     *  a ~600 KB direct-buffer + FFT twiddle allocation spike. */
    void setRatePlan(TahoeBeatRatePlan plan) {
        ratePlan = plan;
        if (plan == null) {
            preallocatedPitch = null;
            return;
        }
        int rate = outRate;
        int ch = channels;
        if (rate > 0 && ch >= 1 && ch <= TahoeAudioQuality.MAX_CHANNELS
                && (preallocatedPitch == null || preallocatedPitchRate != rate
                    || preallocatedPitchChannels != ch)) {
            try {
                preallocatedPitch = new TahoePcmProcessor(rate, ch, true);
                preallocatedPitchRate = rate;
                preallocatedPitchChannels = ch;
            } catch (RuntimeException ignored) {
                preallocatedPitch = null;
            }
        }
    }

    /** Native Smart outgoing reverb/effect for the current transition.
     *  {@code probeFrame} is after the 25G83 send_gain ramp so deltaRms measures
     *  the reverb return instead of the input HP/LP filter. */
    void setSmartEffect(TahoeSmartPcm effect, long probeFrame) {
        smart = effect;
        smartProbeFrame = probeFrame;
        smartReported = false;
        smartTailEntered = false;
        lastSmartReverbDeltaRms = Double.NaN;
        lastSmartReverbSerial = serial;
        if (effect != null && effect.hasTail()) {
            long frames = Math.max(0, effect.tailEndFrame() - effect.startFrame());
            long rate = outRate > 0 ? outRate : 44100;
            smartTailHoldDeadlineMs = android.os.SystemClock.elapsedRealtime()
                    + frames * 1000L / rate + 2000L;
        } else {
            smartTailHoldDeadlineMs = 0;
        }
    }

    private boolean holdsSmartTail() {
        if (!hasPendingSmartTail()) return false;
        return android.os.SystemClock.elapsedRealtime() < smartTailHoldDeadlineMs;
    }

    private boolean hasPendingSmartTail() {
        return smart != null && smart.hasTail() && !smart.tailFinished()
                && smart.processedThroughFrame() > smart.startFrame()
                && channels > 0 && sampleBytes > 0 && outRate > 0;
    }

    void armDsp27(TahoeTransitionPlan plan, int lane) {
        dsp27Arm = null;
        dsp27ActiveFrames = 0L;
        var ramps = plan.dspRecipe27().ramps(lane);
        if (ramps.isEmpty() || !active || outRate <= 0
                || channels < 1 || channels > TahoeAudioQuality.MAX_CHANNELS) return;
        TahoeDsp27.MultiChannel dsp27;
        try {
            dsp27 = new TahoeDsp27.MultiChannel(outRate, channels, ramps);
        } catch (RuntimeException failure) {
            emit("tahoe-dsp27-arm-skip serial=" + serial + " reason=" + failure.getClass().getSimpleName());
            return;
        }
        var regions = plan.regions();
        double startSec = lane == 0 ? regions.outgoingStart() : regions.incomingStart();
        double endSec = lane == 0 ? regions.outgoingEnd() : regions.incomingEnd();
        dsp27LastLiveLogMs = 0L;
        graphBypass.enable();
        dsp27Arm = new Dsp27Arm(plan, lane, dsp27, startSec, endSec);
        emit("tahoe-dsp27-armed serial=" + serial + " channels=" + channels + " ramps=" + ramps.size()
                + " window=" + fmt(startSec) + "-" + fmt(endSec));
    }

    boolean isDsp27Armed(TahoeTransitionPlan plan, int lane) {
        Dsp27Arm arm = dsp27Arm;
        return arm != null && arm.plan() == plan && arm.lane() == lane && canProcessDsp27();
    }

    boolean isBeatDspGainArmed(TahoeTransitionPlan plan, int targetLane) {
        return plan != null && plan.dspRecipe27() == null
                && plan.algorithm() == TahoePolicySelector.Algorithm.BEAT_MATCHED
                && this.lane == targetLane && !graphBypass.bypassed()
                && dsp != null && dsp.hasTimeline();
    }

    private boolean canProcessDsp27() {
        return active && channels >= 1 && channels <= TahoeAudioQuality.MAX_CHANNELS && !graphBypass.bypassed();
    }

    /** Unbinds the lane plan when a transition is replaced or ends. */
    void clearEffects() {
        clearEffects(false, false, false, false);
    }

    /** Arms a lane for a new transition without tearing down a warm unity
     *  stretcher on an already-playing outgoing lane (zero 74 ms discontinuity). */
    void clearEffectsForArm(int targetLane) {
        clearEffects(false, targetLane == 0 && pitch != null, false, targetLane == 1);
    }

    private void clearEffects(boolean keepSmartTail, boolean keepPitch, boolean keepRatePlan) {
        clearEffects(keepSmartTail, keepPitch, keepRatePlan, false);
    }

    private void clearEffects(boolean keepSmartTail, boolean keepPitch, boolean keepRatePlan,
                              boolean keepLeadAnchor) {
        if (!keepSmartTail) {
            smart = null;
        }
        if (!keepSmartTail && !keepRatePlan) {
            dsp27Arm = null;
            dsp27ActiveFrames = 0L;
        }
        if (!keepRatePlan) {
            ratePlan = null;
            stopPitchAtUnity = false;
            pitchDrainDeadlineMs = 0;
        } else {
            stopPitchAtUnity = true;
            pitchDrainDeadlineMs = android.os.SystemClock.elapsedRealtime() + 12_000L;
        }
        smartProbeFrame = Long.MAX_VALUE;
        prerollApplied = false;
        prerollArmedRate = Double.NaN;
        if (!keepPitch) {
            if (pitch != null) {
                emit("tahoe-module-pitch-stop serial=" + serial
                        + " inputFrames=" + pitch.inputFrames()
                        + " outputFrames=" + pitch.outputFrames()
                        + " rate=" + playbackRate);
            }
            resetPitch();
        }
        if (!keepPitch || !keepRatePlan) {
            rateFirst = Double.NaN;
            rateLast = Double.NaN;
            rateMin = Double.POSITIVE_INFINITY;
            rateMax = Double.NEGATIVE_INFINITY;
            rateChanges = 0;
            pitchInputFrames = 0;
            pitchOutputFrames = 0;
            if (keepPitch) {
                playbackRate = 1.0;
            }
        }
        smartActiveFrames = 0;
        firstHitLogged = false;
        lastPtsUs = Long.MIN_VALUE;
        startCompensationFrames = 0;
        startCompensatedTotalFrames = 0;
        startDelayFrames = 0;
        startCompensated = false;
        transitionOriginNs = 0;
        if (!keepLeadAnchor) {
            if (!keepPitch && !keepSmartTail && !keepRatePlan) {
                lane = -1;
            }
            leadTrackRef = null;
            leadTransitionStartOutFrame = 0;
            leadTrackSampleRate = 0;
        }
        plannedSongStartSec = Double.NaN;
        leadPlannedSongStartSec = Double.NaN;
        leadStartOutFrame = -1L;
        prerollOutputFrames = 0;
        prerollOffsetMeasured = false;
        playoutAligned = false;
        if (!keepSmartTail) {
            smartTailEntered = false;
            smartTailHoldDeadlineMs = 0;
        }
    }

    private double currentSong() {
        if (anchorFromPts) {
            Long pts = BLOCK_PTS.get();
            if (pts != null) {
                lastPtsUs = pts;
                // Same formula as MediaPeriodHolder.toPeriodTime / .241's
                // filterOutput: the renderer position is global, the timeline
                // anchor is per-song.
                songAtAnchor = TahoeDspClock.songSeconds(pts, rendererOffsetUs);
                framesAtAnchor = framesIn;
                anchorFromPts = false;
            }
        }
        if (!Double.isFinite(songAtAnchor) || inRate <= 0) return Double.NaN;
        return songAtAnchor + (framesIn - framesAtAnchor) / (double) inRate;
    }

    void armTimeline(TahoeLaneTimeline timeline) {
        TahoeLaneDsp stage = dsp;
        if (stage == null || timeline == null) return;
        stage.setTimeline(timeline);
        graphBypass.enable();
        emit("tahoe-graph-bypass serial=" + serial + " bypa=0 source=arm");
        emit("tahoe-lane-armed serial=" + serial + " start=" + timeline.startFrame()
                + " end=" + timeline.endFrame());
    }

    void clearTimeline() {
        TahoeLaneDsp stage = dsp;
        if (stage != null) stage.clearTimeline();
        resetGraphBypass();
    }

    void resetGraphBypass() {
        if (graphBypass.bypassed()) return;
        graphBypass.reset();
        emit("tahoe-graph-bypass serial=" + serial + " bypa=1 source=reset");
    }

    void setGain(double gain) {
        TahoeLaneDsp stage = dsp;
        if (stage == null) return;
        stage.setGain(gain);
        logState();
    }

    void setLowPass(double hz) {
        TahoeLaneDsp stage = dsp;
        if (stage == null) return;
        stage.setLowPass(hz);
        logState();
    }

    void setHighPass(double hz) {
        TahoeLaneDsp stage = dsp;
        if (stage == null) return;
        stage.setHighPass(hz);
        logState();
    }

    private void logState() {
        TahoeLaneDsp stage = dsp;
        if (stage == null) return;
        String state = stage.state();
        if (state.equals(loggedState)) return;
        loggedState = state;
        emit("tahoe-lane-dsp serial=" + serial + " " + state);
    }

    private static void emit(String message) {
        Log.i(TAG, "tahoe-processor " + message);
        var sink = logSink;
        if (sink != null) {
            try {
                sink.accept(message);
            } catch (RuntimeException ignored) {
                // Diagnostics must never break playback.
            }
        }
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) {
        String name = method.getName();
        if (name.equals("configure") || name.equals("isActive") || name.equals("flush")) {
            emit("invoke serial=" + serial + " method=" + name + " active=" + active);
        }
        switch (name) {
            case "configure":
                emit("enter-configure observe=" + observe + " preset=0");
                return configure(args[0]);
            case "isActive":
                return active;
            case "queueInput":
                queueInput((ByteBuffer) args[0]);
                return null;
            case "getOutput":
                return takeOutput();
            case "queueEndOfStream":
                ended = true;
                if (pitch != null) {
                    emit("tahoe-module-pitch-finish serial=" + serial
                            + " inputFrames=" + pitch.inputFrames()
                            + " outputFrames=" + pitch.outputFrames()
                            + " rate=" + playbackRate);
                }
                return null;
            case "isEnded":
                return ended && !output.hasRemaining() && !holdsSmartTail();
            case "flush":
                flushState();
                return null;
            case "reset":
                resetState();
                return null;
            case "equals":
                return proxy == args[0];
            case "hashCode":
                return System.identityHashCode(proxy);
            case "toString":
                return "TahoeAudioProcessor#" + serial;
            default:
                return null;
        }
    }

    private Object configure(Object format) {
        int inputRateHz;
        int inputChannels;
        int inputEncoding;
        try {
            inputRateHz = formatRate.getInt(format);
            inputChannels = formatChannels.getInt(format);
            inputEncoding = formatEncoding.getInt(format);
        } catch (IllegalAccessException failure) {
            return notSet;
        }
        int bytes = sampleBytes(inputEncoding);
        boolean supported = bytes > 0;
        boolean valid = supported && inputRateHz > 0
                && inputChannels >= 1 && inputChannels <= TahoeAudioQuality.MAX_CHANNELS;
        boolean dspReconfigure = dsp == null || inputRateHz != outRate
                || inputChannels != channels;
        if (valid && active && !dspReconfigure && inputEncoding == inEncoding && holdsSmartTail()) {
            if ((tailRate != inRate || tailEncoding != inEncoding) && formatCtor != null) {
                try {
                    return formatCtor.newInstance(tailRate, channels, tailEncoding);
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // Fall through to normal reconfigure if format construction fails.
                }
            } else {
                return format;
            }
        }
        if (!valid || dspReconfigure) dsp27Arm = null;
        inRate = inputRateHz;
        outRate = inputRateHz;
        inEncoding = inputEncoding;
        tailRate = inputRateHz;
        tailEncoding = inputEncoding;
        closeTailResampler();
        channels = inputChannels;
        if (inputChannels > 2) {
            exclusiveManagedAlignment = false;
            exclusivePrerollSink = null;
        }
        sampleBytes = bytes;
        carry = new byte[0];
        framesIn = 0;
        framesOut = 0;
        sourceFramesOutRate = 0;
        lastDeltaOutFrame = 0;
        pitchLatencyFrames = 0;
        blocks = 0;
        output = EMPTY;
        ended = false;
        if (!valid) {
            dsp = null;
            active = false;
            if (observe) {
                emit("configure in=" + inputRateHz + "/" + inputChannels + "/"
                        + encodingName(inputEncoding) + " target=0"
                        + " decision=bypass reason=" + (supported ? "rate-ok-or-disabled" : "encoding"));
            }
            return notSet;
        }
        if (dspReconfigure) {
            // A new output rate needs new DSP coefficients/history state.
            dsp = new TahoeLaneDsp(channels, outRate, serial, TahoeAudioProcessor::emit);
        } else if (dsp != null) {
            // Same format: this is ExoPlayer's normal seamless reconfigure.
            // Discard buffered/filter state but keep the active lane timeline.
            dsp.resetStream();
        }
        double armedRate = playbackRate;
        resetPitch();
        // A configure can arrive after armLane's entrance pre-roll. resetPitch()
        // must not discard the armed first-step rate, or block 1 falls back to
        // unity and leaves the 3339/3293-frame NewTimePitch cold start in the
        // first live block.
        if (prerollApplied && Double.isFinite(armedRate) && armedRate > 0) {
            playbackRate = armedRate;
        }
        anchorFromPts = true;
        framesAtAnchor = 0;
        active = true;
        ConfigureListener listener = configureListener;
        if (listener != null) listener.onConfigured(this, outRate, dspReconfigure);
        if (!registered) {
            registered = true;
            LIVE.add(new WeakReference<>(this));
        }
        HqResamplePolicy policy = hqPolicy;
        if (policy.enabled() && TahoeResampler.isNativeLoaded() && formatCtor != null && inputChannels <= 2) {
            int desiredRate = (policy.targetRate() >= 8_000 && policy.targetRate() <= 192_000)
                    ? policy.targetRate() : inputRateHz;
            int desiredEncoding = resolveTailEncoding(inputEncoding, policy.outputBits());
            if (desiredRate != inputRateHz || desiredEncoding != inputEncoding) {
                try {
                    TahoeResampler resampler = new TahoeResampler(
                            policy.engine(), inputRateHz, desiredRate, inputChannels, TahoeResampler.QUALITY_VHQ);
                    Object outFormat = formatCtor.newInstance(desiredRate, inputChannels, desiredEncoding);
                    tailResampler = resampler;
                    tailRate = desiredRate;
                    tailEncoding = desiredEncoding;
                    emit("configure in=" + inputRateHz + "/" + inputChannels + "/"
                            + encodingName(inputEncoding) + " target=" + desiredRate + "/"
                            + encodingName(desiredEncoding) + " engine="
                            + TahoeResampler.engineName(policy.engine())
                            + " decision=hq-resample serial=" + serial);
                    return outFormat;
                } catch (ReflectiveOperationException | RuntimeException failure) {
                    closeTailResampler();
                    tailRate = inputRateHz;
                    tailEncoding = inputEncoding;
                    emit("configure in=" + inputRateHz + "/" + inputChannels + "/"
                            + encodingName(inputEncoding) + " target=" + desiredRate
                            + " decision=hq-resample-fallback reason=" + failure.getClass().getSimpleName()
                            + " serial=" + serial);
                }
            }
        }
        emit("configure in=" + inputRateHz + "/" + inputChannels + "/"
                + encodingName(inputEncoding) + " target=" + tailRate
                + " decision=passthrough serial=" + serial);
        return format;
    }

    private void queueInput(ByteBuffer input) {
        Long incomingBlockPts = BLOCK_PTS.get();
        if (!active) {
            int remaining = input.remaining();
            int fBytes = channels * sampleBytes;
            int obsFrames = fBytes > 0 ? (remaining / fBytes) : 0;
            if (incomingBlockPts != null) {
                observedPtsUs = incomingBlockPts;
                inFramesSinceObservedPts = obsFrames;
            } else if (observedPtsUs != Long.MIN_VALUE) {
                inFramesSinceObservedPts += obsFrames;
            }
            if (remaining <= 0) {
                input.position(input.limit());
                return;
            }
            replaceOutput(remaining).put(input).flip();
            return;
        }
        int frameBytes = channels * sampleBytes;
        int available = carry.length + input.remaining();
        int frames = available / frameBytes;
        if (frames <= 0) {
            carry = appendBytes(carry, input);
            input.position(input.limit());
            return;
        }
        if (incomingBlockPts != null) {
            observedPtsUs = incomingBlockPts;
            inFramesSinceObservedPts = frames;
        } else if (observedPtsUs != Long.MIN_VALUE) {
            inFramesSinceObservedPts += frames;
        }
        int bytesIn = frames * frameBytes;
        int prevCarryLen = carry.length;
        if (rawScratch.length < bytesIn) {
            rawScratch = new byte[Math.max(bytesIn, rawScratch.length * 2)];
        }
        if (prevCarryLen > 0) {
            System.arraycopy(carry, 0, rawScratch, 0, prevCarryLen);
        }
        int bulkCopy = bytesIn - prevCarryLen;
        if (bulkCopy > 0) {
            input.get(rawScratch, prevCarryLen, bulkCopy);
        }
        int leftover = available - bytesIn;
        if (leftover > 0) {
            byte[] rest = new byte[leftover];
            input.get(rest, 0, leftover);
            carry = rest;
        } else if (prevCarryLen > 0) {
            carry = new byte[0];
        }

        float[] pcm = decodeIntoScratch(rawScratch, frames);
        double song = currentSong();
        double plannedRate = Double.NaN;
        if (ratePlan != null && Double.isFinite(song)) {
            plannedRate = ratePlan.rateAtSongHoldingTail(song);
            if (Double.isFinite(plannedRate) && plannedRate > 0.2 && plannedRate < 5.0)
                traceRate(plannedRate);
        }
        if (lane == 1 && !prerollOffsetMeasured && Double.isFinite(plannedSongStartSec)
                && Double.isFinite(song) && outRate > 0) {
            prerollOffsetMeasured = true;
            // NewTimePitch is causal: output frame 0 corresponds to input frame 0
            // (the pre-roll song time), not the tail of the first STFT window.
            // So the full (plannedSongStartSec - song) span is actually rendered
            // at the start of the incoming stream and must be subtracted in
            // notePlayoutProgress() (and added to exclusive drop delta) to land
            // plannedSongStartSec on t=0.
            double leadSec = plannedSongStartSec - song;
            if (Math.abs(leadSec) > 0.001 && Math.abs(leadSec) < 0.5) {
                double initialRate = Double.isFinite(plannedRate) && plannedRate > 0.2 && plannedRate < 5.0
                        ? plannedRate : playbackRate;
                if (!Double.isFinite(initialRate) || initialRate <= 0.2 || initialRate >= 5.0) {
                    initialRate = 1.0;
                }
                prerollOutputFrames = (int) Math.round(leadSec * outRate / initialRate);
                java.util.function.IntConsumer sink = exclusivePrerollSink;
                if (sink != null) {
                    int sinkRate = tailRate > 0 ? tailRate : outRate;
                    int sinkPrerollFrames = (int) Math.round(leadSec * sinkRate / initialRate);
                    sink.accept(sinkPrerollFrames);
                }
            }
        }
        if (lane == 0 && leadStartOutFrame < 0 && Double.isFinite(leadPlannedSongStartSec)
                && Double.isFinite(song) && inRate > 0 && outRate > 0 && frames > 0) {
            double blockEndSong = song + frames / (double) inRate;
            if (blockEndSong >= leadPlannedSongStartSec) {
                double offsetSec = leadPlannedSongStartSec - song;
                long baseOut = framesOut + Math.round(offsetSec * outRate);
                if (pitch != null && pitchLatencyFrames > 0) {
                    baseOut += pitchLatencyFrames;
                }
                leadStartOutFrame = Math.max(0L, baseOut);
            }
        }
        float[] out = pcm;
        int produced = frames;
        int resampledFrames = produced;
        boolean pitched = false;
        double renderedStartRate = 1.0;
        Dsp27Arm arm27 = dsp27Arm;
        if (sampleBytes >= 2 && produced > 0) {
            ByteBuffer previous = PITCHED_OUTPUT.get();
            boolean already = previous == input;
            if (already) PITCHED_OUTPUT.remove();
            if (!already) {
                double rate = TahoePitchWarmup.prerollRate(prerollApplied, playbackRate, plannedRate);
                if (prerollApplied && Math.abs(rate - 1.0) < 1e-4
                        && Double.isFinite(prerollArmedRate)) {
                    rate = prerollArmedRate;
                }
                if (Math.abs(rate - playbackRate) >= 1e-9) traceRate(rate);
                try {
                    if (pitch == null && Math.abs(rate - 1.0) >= 1e-4) {
                        if (prerollApplied
                                || TahoePitchWarmup.shouldStartPitch(rate, pitchHistoryCount, pitchWindow)) {
                            startPitch(rate);
                            if (prerollApplied) {
                                emit("tahoe-preroll-pitch-start serial=" + serial
                                        + " rate=" + rate + " framesIn=" + frames
                                        + " history=" + pitchHistoryCount);
                                prerollApplied = false;
                                prerollArmedRate = Double.NaN;
                            }
                        } else {
                            // Fallback only when entrance pre-roll could not be
                            // applied (e.g. incomingStart < one window): pass
                            // this block at unity while its samples become the
                            // FFT history; the next block primes and stretches.
                            rate = 1.0;
                        }
                    }
                    boolean pastPlanEnd = ratePlan != null && Double.isFinite(song)
                            && Double.isFinite(ratePlan.endSong()) && song >= ratePlan.endSong();
                    if (stopPitchAtUnity && pitch != null
                            && (Math.abs(rate - 1.0) < 1e-4
                                || pastPlanEnd
                                || android.os.SystemClock.elapsedRealtime() >= pitchDrainDeadlineMs)) {
                        emit("tahoe-module-pitch-unity serial=" + serial
                                + " inputFrames=" + pitch.inputFrames()
                                + " outputFrames=" + pitch.outputFrames()
                                + " rate=" + rate + " reason=unity-reached");
                        // Keep the stretcher in Apple's zero-FFT unity overlap-add
                        // path (nominal_input == output) rather than dropping the
                        // ~3072-frame buffered window mid-song.
                        ratePlan = null;
                        playbackRate = 1.0;
                        rate = 1.0;
                        stopPitchAtUnity = false;
                        pitchDrainDeadlineMs = 0;
                        TahoeLaneDsp tailDsp = dsp;
                        if (tailDsp != null) tailDsp.reset();
                        transitionFrames.reset();
                        dsp27Arm = null;
                        dsp27ActiveFrames = 0L;
                        resetGraphBypass();
                    }
                    if (pitch != null) {
                        float[] stretched;
                        renderedStartRate = rate;
                        if (ratePlan != null && Double.isFinite(song) && inRate > 0 && produced > 512) {
                            // Feed NewTimePitch in 512-frame (~10.67 ms) hops so tempo ramps
                            // update smoothly every STFT hop instead of jumping every 85.3 ms.
                            int hop = 512;
                            float[] acc = new float[produced * channels * 2 + 4096 * channels];
                            int accSamples = 0;
                            int off = 0;
                            while (off < produced) {
                                int chunk = Math.min(hop, produced - off);
                                double hopSong = song + (off / (double) inRate);
                                double hopRate = ratePlan.rateAtSongHoldingTail(hopSong);
                                if (!Double.isFinite(hopRate) || hopRate <= 0.2 || hopRate >= 5.0) {
                                    hopRate = rate;
                                }
                                if (off == 0) renderedStartRate = hopRate;
                                traceRate(hopRate);
                                float[] slice = java.util.Arrays.copyOfRange(
                                        out, off * channels, (off + chunk) * channels);
                                float[] piece = pitch.stretch(slice, chunk, hopRate);
                                if (piece.length > 0) {
                                    if (accSamples + piece.length > acc.length) {
                                        acc = java.util.Arrays.copyOf(acc,
                                                Math.max(acc.length * 2, accSamples + piece.length));
                                    }
                                    System.arraycopy(piece, 0, acc, accSamples, piece.length);
                                    accSamples += piece.length;
                                }
                                off += chunk;
                            }
                            stretched = accSamples == 0 ? new float[0]
                                    : java.util.Arrays.copyOf(acc, accSamples);
                        } else {
                            stretched = pitch.stretch(out, produced, rate);
                        }
                        pitched = true;
                        if (stretched.length == 0) {
                            produced = 0;
                        } else {
                            pitchInputFrames += produced;
                            out = stretched;
                            produced = stretched.length / channels;
                            pitchOutputFrames += produced;
                        }
                    } else {
                        remember(out, produced);
                    }
                } catch (RuntimeException error) {
                    // Never let the pitch path take playback down; fall back to
                    // the untouched resampled audio for this track.
                    pitch = null;
                    pitched = false;
                    emit("tahoe-module-pitch-error serial=" + serial + " error=" + error);
                }
            }
        }
        if (startCompensationFrames > 0 && produced > 0) {
            int drop = Math.min(startCompensationFrames, produced);
            startCompensationFrames -= drop;
            if (drop == produced) {
                emit("tahoe-start-compensation-drop serial=" + serial + " frames=" + drop
                        + " remaining=" + startCompensationFrames);
                produced = 0;
            } else {
                out = java.util.Arrays.copyOfRange(out, drop * channels, out.length);
                produced -= drop;
                emit("tahoe-start-compensation-drop serial=" + serial + " frames=" + drop
                        + " remaining=" + startCompensationFrames);
            }
        }
        if (startDelayFrames > 0 && produced > 0) {
            int pad = startDelayFrames;
            startDelayFrames = 0;
            float[] padded = new float[(pad + produced) * channels];
            System.arraycopy(out, 0, padded, pad * channels, produced * channels);
            out = padded;
            produced += pad;
            emit("tahoe-start-compensation-delay serial=" + serial + " frames=" + pad);
        }
        // Fast zero-reencode path during steady-state non-transition playback:
        // copy raw input bytes directly instead of re-quantizing float[] -> PCM.
        if (out == pcm && produced == frames && dsp == null && arm27 == null && smart == null && !pitched) {
            sourceFramesOutRate += resampledFrames;
            framesIn += frames;
            framesOut += produced;
            blocks++;
            if (blocks == 1 || blocks % 250 == 0) {
                emit("resample serial=" + serial + " in=" + inRate + " out=" + outRate
                        + " framesIn=" + framesIn + " framesOut=" + framesOut
                        + " pitch=false");
            }
            ByteBuffer fastTarget = replaceOutput(bytesIn);
            fastTarget.put(rawScratch, 0, bytesIn);
            fastTarget.flip();
            applyTailResample(fastTarget, produced);
            return;
        }
        sourceFramesOutRate += resampledFrames;
        framesIn += frames;
        framesOut += produced;
        if (resampledFrames != produced) {
            lastDeltaOutFrame = framesOut;
        }
        blocks++;
        if (produced <= 0) {
            output = EMPTY;
            return;
        }
        if (blocks <= 3 || blocks % 512 == 0) {
            emit("resample serial=" + serial + " in=" + inRate + " out=" + outRate
                    + " framesIn=" + framesIn + " framesOut=" + framesOut
                    + " pitch=" + (pitch != null));
        }
        double blockRate = Double.isFinite(renderedStartRate) && renderedStartRate > 0.1 && renderedStartRate < 4.0
                ? renderedStartRate : playbackRate;
        double latencySec = (pitched && pitch != null && pitchLatencyFrames > 0 && outRate > 0)
                ? (pitchLatencyFrames / (double) outRate) * blockRate : 0.0;
        double renderedSong = Double.isFinite(song) ? Math.max(0.0, song - latencySec) : song;
        // C27-07: run Core 27 DSP graph AFTER pitch.stretch (matching macOS
        // AVMutableComposition CMTimeMapping -> MTAudioProcessingTap AUDSPGraph).
        // For outgoing lane (lane == 0), continue holding the final ramp state
        // (out_gain = 0.0 / low-pass = 200 Hz) past endSec until fade-reset
        // disarms dsp27Arm, matching macOS track truncation and Core 26's
        // TahoeLaneDsp so ExoPlayer's ~350 ms post-window drain never unmutes.
        if (arm27 != null && canProcessDsp27() && Double.isFinite(renderedSong) && produced > 0) {
            double blockEndSong = renderedSong + (outRate > 0 ? (produced / (double) outRate) * blockRate : 0.0);
            if (blockEndSong >= arm27.startSec() && (arm27.lane() == 0 || renderedSong <= arm27.endSec())) {
                if (!firstHitLogged && blockEndSong >= arm27.startSec()) {
                    firstHitLogged = true;
                    emit("tahoe-dsp27-first-hit lane=" + lane + " serial=" + serial
                            + " rawPtsUs=" + lastPtsUs + " offsetUs=" + rendererOffsetUs
                            + " songS=" + fmt(renderedSong)
                            + " rate=" + fmt(blockRate)
                            + " window=" + fmt(arm27.startSec()) + "-" + fmt(arm27.endSec()));
                }
                TahoeDsp27.MultiChannel dsp27 = arm27.dsp();
                dsp27.processInterleaved(out, 0, produced, renderedSong, blockRate);
                dsp27ActiveFrames += produced;
                transitionFrames.observe(dsp27ActiveFrames);
                double lp = dsp27.lastLpHz();
                double hp = dsp27.lastHpHz();
                if (lp > 0.0 || hp > 0.0) {
                    long nowMs = System.currentTimeMillis();
                    if (dsp27LastLiveLogMs == 0L || nowMs < dsp27LastLiveLogMs || nowMs - dsp27LastLiveLogMs >= 1000L) {
                        dsp27LastLiveLogMs = nowMs;
                        emit("tahoe-dsp27-live lane=" + lane + " serial=" + serial
                                + " songS=" + fmt(renderedSong) + " lp=" + fmt(lp) + " hp=" + fmt(hp));
                    }
                }
            }
        }
        if (arm27 == null && dsp != null && !graphBypass.bypassed()) {
            if (Double.isFinite(renderedSong)) {
                long songFrame = TahoeDspClock.frame(renderedSong, outRate);
                dsp.setTimelinePosition(songFrame, blockRate);
                if (!firstHitLogged && dsp.hit(songFrame)) {
                    firstHitLogged = true;
                    emit("tahoe-dsp-first-hit lane=" + lane + " serial=" + serial
                            + " rawPtsUs=" + lastPtsUs + " offsetUs=" + rendererOffsetUs
                            + " songS=" + fmt(renderedSong)
                            + " window=" + fmt(dsp.windowStart() / (double) outRate)
                            + "-" + fmt(dsp.windowEnd() / (double) outRate)
                            + " songFrame=" + songFrame);
                }
            }
            dsp.process(out, produced);
            // Keep a transition-scoped total independent of the DSP instance
            // lifetime. activeFrames is lost when ExoPlayer detaches/reset the
            // processor at fade-reset, which previously made Beat summaries read 0.
            transitionFrames.observe(dsp.activeFrames());
        }
        boolean isInt32 = inEncoding == android.media.AudioFormat.ENCODING_PCM_32BIT
                || inEncoding == EXO_PCM_32BIT;
        if (isInt32 && smart != null && Double.isFinite(song)) {
            long smartFrame = TahoeDspClock.frame(song, outRate);
            long firstEffectFrame = Math.max(smartFrame, smart.startFrame());
            long endEffectFrame = Math.min(smartFrame + produced, smart.endFrame());
            if (endEffectFrame > firstEffectFrame)
                smartActiveFrames += endEffectFrame - firstEffectFrame;
            int totalSamples = produced * channels;
            ByteBuffer floatView = ByteBuffer.allocate(totalSamples * Float.BYTES)
                    .order(ByteOrder.nativeOrder());
            floatView.asFloatBuffer().put(out, 0, totalSamples);
            floatView.position(0).limit(totalSamples * Float.BYTES);
            byte[] before = null;
            if (!smartReported && smartProbeFrame >= smartFrame
                    && smartProbeFrame < smartFrame + produced) {
                before = new byte[floatView.remaining()];
                floatView.duplicate().get(before);
            }
            try {
                if (!smart.process(floatView, produced, Float.BYTES, smartFrame)) {
                    emit("tahoe-smart-effect-rejected serial=" + serial);
                    smart = null;
                } else {
                    floatView.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer().get(out, 0, totalSamples);
                    if (smart.tailEntered() && !smartTailEntered) {
                        smartTailEntered = true;
                        emit("tahoe-smart-tail-enter serial=" + serial
                                + " endFrame=" + smart.endFrame()
                                + " tailEndFrame=" + smart.tailEndFrame());
                    }
                    if (before != null) {
                        double delta = differenceRms(before, floatView, Float.BYTES);
                        if (Double.isFinite(delta)) {
                            lastSmartReverbDeltaRms = delta;
                            lastSmartReverbSerial = serial;
                            smartReported = true;
                            emit("tahoe-smart-effect-live serial=" + serial + " frames=" + produced
                                    + " selframe=" + smartFrame + " probeFrame=" + smartProbeFrame
                                    + " deltaRms=" + delta);
                        }
                    }
                }
            } catch (RuntimeException failure) {
                emit("tahoe-smart-effect-error serial=" + serial
                        + " reason=" + failure.getClass().getSimpleName());
                smart = null;
            }
        }
        if (smart == null && tailResampler != null) {
            // Feed unclipped float32 directly into SoXR / Kaiser-Sinc instead of
            // quantizing and hard-clipping to intermediate PCM16 first.
            ByteBuffer floatTarget = replaceOutput(produced * channels * Float.BYTES);
            floatTarget.asFloatBuffer().put(out, 0, produced * channels);
            floatTarget.position(0).limit(produced * channels * Float.BYTES);
            ByteBuffer resampled = applyTailResampleWithEncoding(
                    floatTarget, produced, android.media.AudioFormat.ENCODING_PCM_FLOAT);
            if (resampled != floatTarget) {
                if (pitched) PITCHED_OUTPUT.set(resampled);
                return;
            }
        }
        var target = replaceOutput(produced * frameBytes);
        encode(out, produced * channels, target);
        target.flip();
        if (!isInt32 && smart != null && Double.isFinite(song)) {
            // Use the same song clock as the DSP/filters. A separate framesIn
            // anchor drifted across a flush and could not follow a seek.
            long smartFrame = TahoeDspClock.frame(song, outRate);
            long firstEffectFrame = Math.max(smartFrame, smart.startFrame());
            long endEffectFrame = Math.min(smartFrame + produced, smart.endFrame());
            if (endEffectFrame > firstEffectFrame)
                smartActiveFrames += endEffectFrame - firstEffectFrame;
            byte[] before = null;
            if (!smartReported && smartProbeFrame >= smartFrame
                    && smartProbeFrame < smartFrame + produced) {
                before = new byte[target.remaining()];
                target.duplicate().get(before);
            }
            try {
                if (!smart.process(target, produced, sampleBytes, smartFrame)) {
                    emit("tahoe-smart-effect-rejected serial=" + serial);
                    smart = null;
                } else if (smart.tailEntered() && !smartTailEntered) {
                    smartTailEntered = true;
                    emit("tahoe-smart-tail-enter serial=" + serial
                            + " endFrame=" + smart.endFrame()
                            + " tailEndFrame=" + smart.tailEndFrame());
                    if (before != null) {
                        double delta = differenceRms(before, target, sampleBytes);
                        if (Double.isFinite(delta)) {
                            lastSmartReverbDeltaRms = delta;
                            lastSmartReverbSerial = serial;
                            smartReported = true;
                            emit("tahoe-smart-effect-live serial=" + serial + " frames=" + produced
                                    + " selframe=" + smartFrame + " probeFrame=" + smartProbeFrame
                                    + " deltaRms=" + delta);
                        }
                    }
                } else if (before != null) {
                    double delta = differenceRms(before, target, sampleBytes);
                    if (Double.isFinite(delta)) {
                        lastSmartReverbDeltaRms = delta;
                        lastSmartReverbSerial = serial;
                        smartReported = true;
                        emit("tahoe-smart-effect-live serial=" + serial + " frames=" + produced
                                + " selframe=" + smartFrame + " probeFrame=" + smartProbeFrame
                                + " deltaRms=" + delta);
                    }
                }
            } catch (RuntimeException failure) {
                emit("tahoe-smart-effect-error serial=" + serial
                        + " reason=" + failure.getClass().getSimpleName());
                smart = null;
            }
            if (smart != null && smart.tailFinished()) {
                emit("tahoe-smart-tail-done serial=" + serial
                        + " tailEndFrame=" + smart.tailEndFrame());
                smart = null;
                smartTailEntered = false;
                smartTailHoldDeadlineMs = 0;
            }
        }
        target = applyTailResample(target, produced);
        if (pitched) PITCHED_OUTPUT.set(target);
    }

    private ByteBuffer takeOutput() {
        if (!output.hasRemaining() && ended && holdsSmartTail()) {
            return drainSmartTailBlock();
        }
        ByteBuffer result = output;
        output = EMPTY;
        return result;
    }

    private ByteBuffer drainSmartTailBlock() {
        TahoeSmartPcm effect = smart;
        if (effect == null) return EMPTY;
        long nextFrame = effect.processedThroughFrame();
        long remaining = effect.tailEndFrame() - nextFrame;
        if (nextFrame <= effect.startFrame() || remaining <= 0) {
            smart = null;
            smartTailEntered = false;
            smartTailHoldDeadlineMs = 0;
            return EMPTY;
        }
        int chunk = (int) Math.min(2048L, remaining);
        int byteCount = chunk * channels * sampleBytes;
        ByteBuffer target = replaceOutput(byteCount);
        for (int i = 0; i < byteCount; i++) target.put((byte) 0);
        target.flip();
        try {
            if (!effect.process(target, chunk, sampleBytes, nextFrame)) {
                emit("tahoe-smart-effect-rejected serial=" + serial);
                smart = null;
                smartTailEntered = false;
                smartTailHoldDeadlineMs = 0;
                output = EMPTY;
                return EMPTY;
            }
        } catch (RuntimeException failure) {
            emit("tahoe-smart-effect-error serial=" + serial
                    + " reason=" + failure.getClass().getSimpleName());
            smart = null;
            smartTailEntered = false;
            smartTailHoldDeadlineMs = 0;
            output = EMPTY;
            return EMPTY;
        }
        if (effect.tailEntered() && !smartTailEntered) {
            smartTailEntered = true;
            emit("tahoe-smart-tail-enter serial=" + serial
                    + " endFrame=" + effect.endFrame()
                    + " tailEndFrame=" + effect.tailEndFrame());
        }
        if (effect.tailFinished()) {
            emit("tahoe-smart-tail-done serial=" + serial
                    + " tailEndFrame=" + effect.tailEndFrame());
            smart = null;
            smartTailEntered = false;
            smartTailHoldDeadlineMs = 0;
        }
        output = EMPTY;
        return applyTailResample(target, chunk);
    }

    private void requestHotEngineSwitch(int engine) {
        TahoeResampler resampler = tailResampler;
        if (resampler != null && resampler.engine() != engine) {
            resampler.requestEngineSwitch(engine);
            emit("tahoe-hq-engine-hot-switch serial=" + serial
                    + " engine=" + TahoeResampler.engineName(engine));
        }
    }

    private void closeTailResampler() {
        TahoeResampler resampler = tailResampler;
        tailResampler = null;
        if (resampler != null) {
            resampler.close();
        }
    }

    private ByteBuffer applyTailResample(ByteBuffer stage1Out, int stage1Frames) {
        return applyTailResampleWithEncoding(stage1Out, stage1Frames, inEncoding);
    }

    private ByteBuffer applyTailResampleWithEncoding(ByteBuffer stage1Out, int stage1Frames, int srcEncoding) {
        TahoeResampler resampler = tailResampler;
        if (resampler == null || stage1Frames <= 0 || !stage1Out.hasRemaining()) {
            return stage1Out;
        }
        int outSampleBytes = sampleBytes(tailEncoding);
        if (outSampleBytes <= 0) return stage1Out;
        int maxOutFrames = resampler.maxOutputFrames(stage1Frames);
        int needBytes = maxOutFrames * channels * outSampleBytes;
        if (resampleSpare.capacity() < needBytes) {
            resampleSpare = ByteBuffer.allocateDirect(needBytes).order(ByteOrder.nativeOrder());
        } else {
            resampleSpare.clear();
        }
        int produced = resampler.processBytes(stage1Out, stage1Frames, srcEncoding,
                resampleSpare, tailEncoding);
        if (produced < 0) {
            return stage1Out;
        }
        resampleSpare.flip();
        output = resampleSpare;
        return resampleSpare;
    }

    private static int resolveTailEncoding(int inputEncoding, String outputBits) {
        return TahoeResampler.resolveSystemTailEncoding(inputEncoding, outputBits);
    }

    private ByteBuffer replaceOutput(int size) {
        if (spare.capacity() < size) {
            spare = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
        } else {
            spare.clear();
        }
        output = spare;
        return spare;
    }

    private void resetPitch() {
        pitch = null;
        pitchLatencyFrames = 0;
        pitchHistory = null;
        pitchHistoryCount = 0;
        pitchHistoryPos = 0;
        pitchWindow = sampleBytes >= 2 ? TahoePcmStream.windowFrames(outRate) : 0;
        playbackRate = 1.0;
        PITCHED_OUTPUT.remove();
    }

    private void startPitch(double rate) {
        TahoePcmProcessor ready = preallocatedPitch;
        boolean reused = ready != null && preallocatedPitchRate == outRate
                && preallocatedPitchChannels == channels;
        if (reused) {
            preallocatedPitch = null;
            pitch = ready;
        } else {
            pitch = new TahoePcmProcessor(outRate, channels, true);
        }
        if (pitchHistoryCount > 0) pitch.prime(linearHistory(), pitchHistoryCount, rate);
        pitchLatencyFrames = pitchWindow > 0 ? Math.max(0, pitchWindow - (pitchWindow / 8)) : 0;
        emit("tahoe-module-pitch-start serial=" + serial + " hz=" + outRate
                + " channels=" + channels + " rate=" + rate
                + " history=" + pitchHistoryCount + " preallocated=" + reused);
    }

    private void remember(float[] pcm, int frames) {
        if (pitchWindow <= 0) return;
        if (pitchHistory == null) pitchHistory = new float[pitchWindow * channels];
        int capacity = pitchHistory.length;
        int samples = frames * channels;
        for (int i = 0; i < samples; i++) {
            pitchHistory[pitchHistoryPos] = pcm[i];
            pitchHistoryPos = (pitchHistoryPos + 1) % capacity;
        }
        pitchHistoryCount = Math.min(pitchWindow, pitchHistoryCount + frames);
    }

    private float[] linearHistory() {
        float[] result = new float[pitchHistoryCount * channels];
        int capacity = pitchHistory.length;
        int start = (pitchHistoryPos - result.length + capacity * 2) % capacity;
        for (int i = 0; i < result.length; i++) {
            result[i] = pitchHistory[(start + i) % capacity];
        }
        return result;
    }

    /** ExoPlayer flush: discard buffered PCM and filter delay lines. The active
     *  transition plan (timeline/ratePlan/smart) is owned by the transition, not
     *  the stream, so it survives; only reset()/disarmAll() unbind it. */
    private void flushState() {
        carry = new byte[0];
        framesIn = 0;
        framesOut = 0;
        sourceFramesOutRate = 0;
        lastDeltaOutFrame = 0;
        pitchLatencyFrames = 0;
        blocks = 0;
        ended = false;
        output = EMPTY;
        if (dsp != null) dsp.resetStream();
        Dsp27Arm arm27 = dsp27Arm;
        if (arm27 != null) arm27.dsp().reset();
        if (tailResampler != null) tailResampler.flush();
        loggedState = "gain=1 low=0 high=0";
        pitch = null;
        pitchHistoryCount = 0;
        pitchHistoryPos = 0;
        // A flush after armLane is part of the entrance pre-roll, not a cancel.
        // Keep the armed initial rate so block 1 (the silent pre-roll block)
        // starts the stretcher and consumes its window-hop cold start there.
        if (!prerollApplied) playbackRate = 1.0;
        if (smart != null && !holdsSmartTail()) smart.reset();
        anchorFromPts = true;
        framesAtAnchor = 0;
        observedPtsUs = Long.MIN_VALUE;
        inFramesSinceObservedPts = 0L;
        leadStartOutFrame = -1L;
        PITCHED_OUTPUT.remove();
    }

    private void resetState() {
        flushState();
        closeTailResampler();
        active = false;
        lane = -1;
        dsp = null;
        dsp27Arm = null;
        smart = null;
        ratePlan = null;
        preallocatedPitch = null;
        resetGraphBypass();
        smartTailEntered = false;
        smartTailHoldDeadlineMs = 0;
        smartProbeFrame = Long.MAX_VALUE;
        songAtAnchor = Double.NaN;
        framesAtAnchor = 0;
        prerollApplied = false;
        prerollArmedRate = Double.NaN;
        playbackRate = 1.0;
        stopPitchAtUnity = false;
        pitchDrainDeadlineMs = 0;
        transitionOriginNs = 0;
        leadTrackRef = null;
        leadTransitionStartOutFrame = 0;
        leadTrackSampleRate = 0;
        startDelayFrames = 0;
        plannedSongStartSec = Double.NaN;
        leadPlannedSongStartSec = Double.NaN;
        leadStartOutFrame = -1L;
        prerollOutputFrames = 0;
        prerollOffsetMeasured = false;
        playoutAligned = false;
    }

    private static String fmt(double value) {
        return Double.isFinite(value) ? String.format(java.util.Locale.ROOT, "%.3f", value) : "?";
    }

    private static double differenceRms(byte[] before, ByteBuffer after, int sampleBytes) {
        if (before == null || before.length == 0 || sampleBytes <= 0) return Double.NaN;
        ByteBuffer old = ByteBuffer.wrap(before).order(ByteOrder.nativeOrder());
        ByteBuffer now = after.duplicate().order(ByteOrder.nativeOrder());
        int samples = Math.min(before.length, now.remaining()) / sampleBytes;
        if (samples <= 0) return Double.NaN;
        double sum = 0;
        for (int i = 0; i < samples; i++) {
            double delta = sample(old, sampleBytes) - sample(now, sampleBytes);
            sum += delta * delta;
        }
        return Math.sqrt(sum / samples);
    }

    private static double sample(ByteBuffer buffer, int sampleBytes) {
        if (sampleBytes == Short.BYTES) return buffer.getShort() / 32768.0;
        if (sampleBytes == 3) {
            int value = (buffer.get() & 0xff) | ((buffer.get() & 0xff) << 8) | ((buffer.get() & 0xff) << 16);
            if ((value & 0x800000) != 0) value |= 0xff000000;
            return value / 8388608.0;
        }
        return buffer.getFloat();
    }

    private float[] decodeIntoScratch(byte[] raw, int frames) {
        int needed = frames * channels;
        if (decodeScratch.length < needed) {
            decodeScratch = new float[Math.max(needed, decodeScratch.length * 2)];
        }
        var view = ByteBuffer.wrap(raw, 0, frames * channels * sampleBytes).order(ByteOrder.nativeOrder());
        boolean isInt32 = inEncoding == android.media.AudioFormat.ENCODING_PCM_32BIT
                || inEncoding == EXO_PCM_32BIT;
        for (int i = 0; i < needed; i++) {
            decodeScratch[i] = switch (sampleBytes) {
                case 2 -> view.getShort() / 32768.0f;
                case 3 -> {
                    int value = (view.get() & 0xff) | (view.get() & 0xff) << 8 | (view.get() & 0xff) << 16;
                    if ((value & 0x800000) != 0) value |= 0xff000000;
                    yield value / 8388608.0f;
                }
                default -> isInt32 ? (float) (view.getInt() / 2147483648.0) : view.getFloat();
            };
        }
        return decodeScratch;
    }

    private void encode(float[] pcm, int count, ByteBuffer target) {
        boolean isInt32 = inEncoding == android.media.AudioFormat.ENCODING_PCM_32BIT
                || inEncoding == EXO_PCM_32BIT;
        for (int i = 0; i < count; i++) {
            float raw = pcm[i];
            if (sampleBytes == 4 && !isInt32) {
                target.putFloat(Float.isFinite(raw) ? raw : 0f);
                continue;
            }
            float value = Math.max(-1f, Math.min(1f, raw));
            switch (sampleBytes) {
                case 2 -> target.putShort((short) Math.round(value * 32767f));
                case 3 -> {
                    int sample = Math.round(value * 8388607f);
                    target.put((byte) sample).put((byte) (sample >> 8)).put((byte) (sample >> 16));
                }
                default -> target.putInt((int) Math.round(value * 2147483647.0));
            }
        }
    }

    private static byte[] appendBytes(byte[] head, ByteBuffer input) {
        byte[] merged = new byte[head.length + input.remaining()];
        System.arraycopy(head, 0, merged, 0, head.length);
        input.get(merged, head.length, input.remaining());
        return merged;
    }

    private static int sampleBytes(int encoding) {
        if (encoding == android.media.AudioFormat.ENCODING_PCM_16BIT) return 2;
        if (encoding == EXO_PCM_24BIT || encoding == android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED) return 3;
        if (encoding == android.media.AudioFormat.ENCODING_PCM_FLOAT
                || encoding == android.media.AudioFormat.ENCODING_PCM_32BIT
                || encoding == EXO_PCM_32BIT) return 4;
        return 0;
    }

    private static String encodingName(int encoding) {
        return switch (encoding) {
            case android.media.AudioFormat.ENCODING_PCM_16BIT -> "pcm16";
            case EXO_PCM_24BIT, android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED -> "pcm24";
            case EXO_PCM_32BIT, android.media.AudioFormat.ENCODING_PCM_32BIT -> "pcm32";
            case android.media.AudioFormat.ENCODING_PCM_FLOAT -> "float32";
            default -> "0x" + Integer.toHexString(encoding);
        };
    }
}
