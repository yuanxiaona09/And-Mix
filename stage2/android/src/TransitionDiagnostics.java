package dev.amautomix.diagnostics;

import android.app.Application;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.PlaybackParams;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedModule;

public final class TransitionDiagnostics extends XposedModule {
    private static final String TARGET = "com.apple.android.music";
    private static final String TAG = "AMAutoMixDiag";
    private final java.util.concurrent.atomic.AtomicLong planningEpoch = new java.util.concurrent.atomic.AtomicLong();
    /** Reflection handles captured by the recipe-timing probe so the pair
     *  analysis can also run from the composer entry that we own, instead of
     *  depending on the app calling setAutomations. */
    private Method pairGetAnalysis, pairGetId, pairGetBeats, pairGetBeatTimes, pairGetBarTimes,
            pairGetLoudness, pairGetLoudnessValues, pairGetStoreId;
    private final java.util.WeakHashMap<Object, Long> observedPairSequence = new java.util.WeakHashMap<>();
    private final java.util.Map<Object, PlacementRequest> latestPlacements = java.util.Collections.synchronizedMap(new WeakHashMap<>());
    private final ThreadLocal<PlacementRequest> runningPlacement = new ThreadLocal<>();
    private record SmartCandidate(long request, int style, int lead, int follow,
                                  TahoeSmartCrossFade.StylingRegions regions) {}
    private record SmartRequest(long sequence, int lead, int follow, long outgoingUs,
                                Long assetDurationUs, SmartCandidate candidate) {
        boolean matches(int leadItem, int followItem, Long assetUs) {
            return lead == leadItem && follow == followItem && java.util.Objects.equals(assetDurationUs, assetUs);
        }

        SmartRequest withCandidate(int style, TahoeSmartCrossFade.StylingRegions regions) {
            if (assetDurationUs != null && TahoeSmartCrossFade.outgoingAfterPlacement(
                    regions, outgoingUs, assetDurationUs / 1_000_000.0,
                    TahoePolicyRequest.DEFAULT_SAFETY_MARGIN_SECONDS)
                    != TahoeSmartCrossFade.AfterPlacement.ALLOWED) return this;
            return new SmartRequest(sequence, lead, follow, outgoingUs, assetDurationUs,
                                    new SmartCandidate(sequence, style, lead, follow, regions));
        }

        SmartRequest withoutCandidate() {
            return candidate == null ? this
                    : new SmartRequest(sequence, lead, follow, outgoingUs, assetDurationUs, null);
        }
    }
    private record SmartSinkBinding(SmartCandidate candidate, long rendererOffsetUs) {}
    private static final class SmartOutgoing {
        TahoeSmartPcm pcm;
        int sampleBytes;
        int sampleRate;
        final int style;
        final double incomingStartSeconds;
        final double incomingEndSeconds;
        final long rendererOffsetUs;
        final double effectStartSeconds;
        final double effectEndSeconds;
        final long request;
        long lastSubmissionUs = Long.MIN_VALUE;
        int lastFrames = -1;
        int probeLeft = 8;
        byte[] probePrev;
        long probePrevFrame;
        int probePrevFrames;

        SmartOutgoing(TahoeSmartPcm pcm, long rendererOffsetUs, double effectStartSeconds,
                      double effectEndSeconds, long request, int sampleBytes, int sampleRate,
                      int style, double incomingStartSeconds, double incomingEndSeconds) {
            this.pcm = pcm;
            this.rendererOffsetUs = rendererOffsetUs;
            this.effectStartSeconds = effectStartSeconds;
            this.effectEndSeconds = effectEndSeconds;
            this.request = request;
            this.sampleBytes = sampleBytes;
            this.sampleRate = sampleRate;
            this.style = style;
            this.incomingStartSeconds = incomingStartSeconds;
            this.incomingEndSeconds = incomingEndSeconds;
        }

        void adopt(TahoeSmartPcm pcm, int sampleBytes, int sampleRate) {
            this.pcm = pcm;
            this.sampleBytes = sampleBytes;
            this.sampleRate = sampleRate;
            this.lastSubmissionUs = Long.MIN_VALUE;
            this.lastFrames = -1;
        }

        long rendererOffsetUs() { return rendererOffsetUs; }
        double effectStartSeconds() { return effectStartSeconds; }
        double effectEndSeconds() { return effectEndSeconds; }
        long request() { return request; }
        TahoeSmartPcm pcm() { return pcm; }
    }
    private static final class SmartIncomingVolume {
        final Object controller;
        final Object holder;
        final Object renderer;
        boolean reportedSuppression;

        SmartIncomingVolume(Object controller, Object holder, Object renderer) {
            this.controller = controller;
            this.holder = holder;
            this.renderer = renderer;
        }
    }
    private static final class SmartEarlyBinding {
        final SmartSinkBinding binding;
        final AudioTrack track;
        final Object incoming;
        final int sampleRate;
        final TahoeSmartPcm shadow;
        final ByteBuffer scratch = ByteBuffer.allocateDirect(32 * 1024).order(ByteOrder.nativeOrder());
        boolean reported;
        long checkedFrames;
        long lastDifferenceFrame = -1;
        boolean continuityReported;
        boolean live;
        ByteBuffer lastInput;
        long lastPresentationUs;

        SmartEarlyBinding(SmartSinkBinding binding, AudioTrack track, Object incoming, int sampleRate) {
            this.binding = binding;
            this.track = track;
            this.incoming = incoming;
            this.sampleRate = sampleRate;
            var candidate = binding.candidate();
            var regions = candidate.regions();
            int ch = (track != null && track.getChannelCount() > 0) ? track.getChannelCount() : 2;
            shadow = new TahoeSmartPcm(candidate.style(), sampleRate, ch,
                    regions.outgoingStart(), regions.outgoingEnd(),
                    regions.incomingStart(), regions.incomingEnd());
        }
    }
    private final WeakHashMap<Object, SmartRequest> smartRequests = new WeakHashMap<>();
    private String smartEntranceSkipKey;
    private long smartEntranceSkipAtMs;
    private int smartEntranceSkipSuppressed;
    private void emitSmartEntranceSkip(String key, String message) {
        long now = SystemClock.elapsedRealtime();
        boolean same = key.equals(smartEntranceSkipKey);
        if (same && now - smartEntranceSkipAtMs < 2000) {
            smartEntranceSkipSuppressed++;
            return;
        }
        int suppressed = same ? smartEntranceSkipSuppressed : 0;
        smartEntranceSkipKey = key;
        smartEntranceSkipAtMs = now;
        smartEntranceSkipSuppressed = 0;
        emit(message + (suppressed > 0 ? " suppressed=" + suppressed : ""));
    }
    private final TahoePlaybackContexts playbackContexts = new TahoePlaybackContexts();
    private record ClockPair(Object outgoing, Object incoming) {}
    private final WeakHashMap<Object, ClockPair> observedClockPairs = new WeakHashMap<>();
    private static final class ClockObservation {
        final Object outgoing, incoming;
        final long request;
        final TahoeSmartClockPlan plan;
        String previousPhase;
        boolean crossedEnd;
        ClockObservation(Object outgoing, Object incoming, long request, TahoeSmartClockPlan plan) {
            this.outgoing = outgoing;
            this.incoming = incoming;
            this.request = request;
            this.plan = plan;
        }
    }
    private final java.util.Map<Object, ClockObservation> clockObservations =
            java.util.Collections.synchronizedMap(new WeakHashMap<>());
    /** Per-build obfuscated symbol table for supported Apple Music builds. */
    private record HostSymbols(
            long build,
            String versionName,
            String okCall,
            String okClient,
            String okRequest,
            String okResponse,
            String okResponseBuilder,
            String okBody,
            String okCallback,
            String okNewCallMethod,
            String okExecuteMethod,
            String okEnqueueMethod,
            String okReqBuilderUrlMethod,
            String okBodyStringMethod,
            String seqClass,
            String seqHelperClass,
            String seqConsumeMethod,
            String jvmStreamsClass,
            String jvmStreamsDecodeMethod,
            String jsonStreamParamClass,
            String deserStrategyClass,
            String decodeSeqModeClass,
            String serialDescriptorClass,
            String jsonClass,
            String jsonNamesMapClass,
            String jsonTreeDecoderClass,
            String jsonTreeEndMethod,
            String jsonObjectClass,
            String analysisHolderClass,
            String analysisRequestSourceClass,
            String analysisContinuationClass) {
        static final String SUPPORTED_BUILDS = "1626,1629,1631,1635";

        static final HostSymbols BUILD_1626 = new HostSymbols(
                1626L, "7.0.3",
                "nk.e", "jk.y", "jk.A", "jk.D", "jk.D$a", "jk.F", "jk.f",
                "a", "d", "z0", "h", "i",
                "Fj.i", "Fj.t", "D", "Fd.d", "f", "gk.r", "bk.c", "gk.b",
                "dk.e", "gk.c", "hk.B", "hk.I", "c", "gk.y",
                "n9.d", "o9.g", "gi.c");

        static final HostSymbols BUILD_1629 = new HostSymbols(
                1629L, "7.1.0-beta",
                "g8h", "eze", "cvh", "wxh", "wxh$a", "zxh", "kt2",
                "b", "d", "I", "g", "j",
                "x0j", "l1j", "m", "hea", "c", "u7a", "m36", "pj5",
                "o1j", "u7a", "aaa", "kba", "h", "gaa",
                "wf1", "e5k", "mw4");

        static final HostSymbols BUILD_1631 = new HostSymbols(
                1631L, "7.1.0-beta",
                "dah", "a0f", "cxh", "wzh", "wzh$a", "zzh", "vt2",
                "b", "d", "I", "g", "j",
                "d2j", "q2j", "m", "bq", "e", "s8a", "m46", "lk5",
                "t2j", "s8a", "aba", "jca", "h", "gba",
                "xf1", "w5k", "fx4");

        static final HostSymbols BUILD_1635 = new HostSymbols(
                1635L, "7.1.0",
                "l9h", "jze", "qwh", "lzh", "lzh$a", "ozh", "rt2",
                "b", "d", "I", "g", "j",
                "c2j", "q2j", "k", "pb9", "c", "w8a", "i46", "hk5",
                "t2j", "w8a", "eba", "nca", "h", "kba",
                "vf1", "n6k", "dx4");

        static HostSymbols forBuild(long versionCode) {
            if (versionCode == BUILD_1626.build) return BUILD_1626;
            if (versionCode == BUILD_1629.build) return BUILD_1629;
            if (versionCode == BUILD_1631.build) return BUILD_1631;
            if (versionCode == BUILD_1635.build) return BUILD_1635;
            return null;
        }
    }

    private volatile HostSymbols hostSymbols = HostSymbols.BUILD_1626;
    /** Short anti-click ramp (5 ms at 48 kHz); not a musical fade. */
    private static final long DECLICK_FRAMES = 240;
    /** Guard for the experimental per-lane time-stretch inside the shared mixer. */
    private static final boolean SHARED_INCOMING_SPEED_ENABLED = false;
    /** Decoder-buffer intake is disabled: stealing ExoPlayer's incoming buffers
     *  broke handoff (fast-forward then stop). Revisit with a dedicated output. */
    private static final boolean SHARED_DECODED_INTAKE_ENABLED = false;
    /** Route the shared mix through a module-owned AudioTrack instead of the
     *  lead track; required for float/mixed-rate output ownership. */
    private static final boolean MODULE_OWNED_OUTPUT_ENABLED = false;
    /** Inject the per-renderer AudioProcessor. Phase 2 enables the module DSP. */
    private static final boolean PROCESSOR_INJECTION_ENABLED = true;
    /** Phase 4/6: arm processor lane timelines from the resolved plan. Phase 2
     *  enables the filter/rate/reverb lane while native owns crossfade gain. */
    private static final boolean PROCESSOR_AUTOMATION_ENABLED = true;
    /** Phase 1 (.242): restore Apple's native LevelComposer/RenderingSpecs path.
     *  The module keeps planning in shadow mode and no longer suppresses the
     *  host transition. */
    private static final boolean NATIVE_COMPOSER_TRANSITION_ENABLED = true;
    /** Phase 1: the host renderer position is authoritative. No shared-tail
     *  clock cut and no song-time remapping while shared output is retired. */
    private static final boolean HOST_CLOCK_OWNER = true;
    /** Phase 2 (.243): inject the 25G83 transition window into the host's
     *  PlayerAudioFadeControl, including late policy publication. */
    private static final boolean NATIVE_WINDOW_BRIDGE_ENABLED = true;
    /** Phase 2: native PlayerAudioFadeControl remains the only renderer-volume
     *  writer; the module supplies the 25G83 gain scalar at that call site. */
    private static final boolean GAIN_PROVIDER_ENABLED = true;
    /** Phase 2: one human-readable summary per completed transition. */
    private static final boolean TRANSITION_SUMMARY_ENABLED = true;
    /** Android PlayerAudioFadeControl.CROSS_POINT_TOLERANCE_US. */
    private static final long ENTRANCE_WINDOW_US = 100_000L;

    /** Immutable 25G83 window written into PlayerAudioFadeControl. Times are in
     *  the outgoing period's song-time base, matching doFadeOut/doFadeIn. */
    private record NativeWindow(Object leadItem, Object followItem,
                                long outStartUs, long outDurationUs,
                                long inStartUs, long inDurationUs,
                                long secondTrackOffsetUs,
                                TahoeTransitionPlan plan, String algorithm,
                                long outUnderruns, long inUnderruns) {}
    private record GainOverride(Object renderer, float gain, NativeWindow window,
                                int lane, String phase, double songDelta) {}
    private static final java.util.WeakHashMap<Object, NativeWindow> NATIVE_WINDOWS =
            new java.util.WeakHashMap<>();
    private record PendingLaneArm(TahoeTransitionPlan plan, int lane, Object holder, NativeWindow window) {}
    private final java.util.Map<TahoeAudioProcessor, PendingLaneArm> pendingLaneArms =
            java.util.Collections.synchronizedMap(new WeakHashMap<>());
    /** Last successfully armed lane plan per processor. ExoPlayer reconfigures
     *  the sink (configure/flush) inside the transition; the configure callback
     *  re-projects this plan at the new rate instead of losing the DSP window. */
    private record LaneArm(TahoeTransitionPlan plan, int lane, long rendererOffsetUs,
                           Object holder, NativeWindow window) {}
    private final java.util.Map<TahoeAudioProcessor, LaneArm> armedLanes =
            java.util.Collections.synchronizedMap(new WeakHashMap<>());
    /** Direct lead/follow processor references per fade control. The summary
     *  must read these before the reset path drops the renderer slots. */
    private static final java.util.Map<Object, Object[]> ACTIVE_LANE_PROCESSORS =
            java.util.Collections.synchronizedMap(new WeakHashMap<>());
    /** The window object survives until the reset hook, so attaching the lane
     *  processors here avoids the control/renderer key changing at reset time. */
    private static final java.util.Map<NativeWindow, Object[]> WINDOW_PROCESSORS =
            java.util.Collections.synchronizedMap(new WeakHashMap<>());
    /** Physical AudioTrack -> the lane processor that owns its PCM. Used by the
     *  play() hook to compensate the incoming lane's blocking start delay. */
    private static final java.util.Map<Object, TahoeAudioProcessor> TRACK_PROCESSORS =
            java.util.Collections.synchronizedMap(new WeakHashMap<>());
    /** Transition-owned lane references. A deferred arm can leave a null slot
     *  in WINDOW_PROCESSORS; this object is filled as each lane actually arms
     *  and is the summary's primary lookup. */
    private static final java.util.Map<NativeWindow, LaneCounter> WINDOW_LANE_COUNTERS =
            java.util.Collections.synchronizedMap(new WeakHashMap<>());
    private static final class LaneCounter {
        private TahoeAudioProcessor lead;
        private TahoeAudioProcessor follow;
        synchronized void set(int lane, TahoeAudioProcessor processor) {
            if (processor == null) return;
            if (lane == 0) lead = processor; else if (lane == 1) follow = processor;
        }
        synchronized TahoeAudioProcessor lead() { return lead; }
        synchronized TahoeAudioProcessor follow() { return follow; }
    }
    private final ThreadLocal<GainOverride> gainOverride = new ThreadLocal<>();
    /** Per-transition lane/phase bits: lane0 active=1, lane1 active=2,
     *  lane0 tail=4, lane1 tail=8. */
    private final java.util.WeakHashMap<NativeWindow, Integer> gainLogState =
            new java.util.WeakHashMap<>();
    private static Method NATIVE_IS_CROSSFADE_IN_PROGRESS;
    private static java.lang.reflect.Field NATIVE_TRANSITIONS_MAP;
    private static java.lang.reflect.Field NATIVE_SECOND_TRACK_OFFSET;
    private static java.lang.reflect.Field NATIVE_TRANSITION_DATA_AVAILABLE;
    private static java.lang.reflect.Constructor<?> NATIVE_TRANSITION_CTOR;
    private static Object NATIVE_FADE_OUT, NATIVE_FADE_IN, NATIVE_LINEAR;
    private static Method NATIVE_TRANSITION_START, NATIVE_TRANSITION_DURATION;
    private static java.lang.reflect.Field FADE_RENDERERS_FIELD;
    private static java.lang.reflect.Field RENDERER_AUDIO_SINK_FIELD;
    private static volatile java.lang.reflect.Field MEDIA_CODEC_AUDIO_SINK_FIELD;
    private static java.lang.reflect.Field SINK_AUDIO_TRACK_FIELD;
    private static java.lang.reflect.Field NATIVE_FADE_OUT_PERIOD;
    private static java.lang.reflect.Field NATIVE_FADE_IN_PERIOD;
    private static Method NATIVE_RENDERER_OFFSET;
    private static java.lang.reflect.Field NATIVE_PERIOD_SOURCE;
    private static Method NATIVE_MEDIA_SEEK;
    private static java.lang.reflect.Field NATIVE_PERIOD_INFO;
    private static java.lang.reflect.Field NATIVE_START_POSITION;
    private static Method NATIVE_UPDATE_INFO_START;
    /** Read-only probe for gain ownership: log AudioTrack volume changes so we
     *  can see where Apple applies the crossfade gain. */
    private static final boolean GAIN_OWNERSHIP_PROBE = true;
    /** Debug gate: legacy style8 incoming executor. When false the app keeps its
     *  native crossfade and the module only observes, which isolates the
     *  processor path from the old executor. */
    // Measured on the 44.1 kHz USB DAC fixture with two independent AudioTracks.
    /** Inherited 0.3.160 USB-DAC fixture preroll (originally calibrated for a
     *  44.1 kHz headset). It is only the cold-start default: the startup-phase
     *  calibration replaces it from the measured headRelativeUs on the first
     *  transition, so later transitions use this device's own value. */
    private static final long USB_DAC_FIXTURE_PREROLL_US = 191_000;
    private static volatile long followStartupUs = USB_DAC_FIXTURE_PREROLL_US;
    private static volatile java.io.File followStartupFile;
    private static volatile java.io.File flexLocalDataDir;
    private final java.util.Set<String> flexDiskChecked =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private final java.util.Set<String> vocalDiskChecked =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private final AtomicBoolean vocalStreamMissedLogged = new AtomicBoolean();
    private final java.util.Set<String> flexOnlineRefreshed =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    // Initialization from entrance release to the first AudioTrack.play on the A2DP fixture.
    private static final long A2DP_INCOMING_STARTUP_US = 40_000;
    // Verified current signing certificate on Android 13 and later.
    private static final byte[] SIGNER = hex(
            "771d8674d3d9837c9edf11b11873443998f19105abcecab425ed9b8e6fefff9b");
    private static final byte[] ORIGINAL_SIGNER = hex(
            "88ba590ec2e1ea33c4458daf59489faee2cef297a9b4071e18cf82ef531100aa");

    private final WeakHashMap<Object, Integer> ids = new WeakHashMap<>();
    private final WeakHashMap<AudioTrack, SinkStats> sinks = new WeakHashMap<>();
    private final WeakHashMap<AudioTrack, Integer> outgoingMutedTracks = new WeakHashMap<>();
    private final WeakHashMap<Object, long[]> volumeProbeLog = new WeakHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final android.util.LruCache<Integer, Long> catalogDurations = new android.util.LruCache<>(256);
    private final android.util.LruCache<String, Long> responseDurations = new android.util.LruCache<>(32);
    /** 25G83 SongAttributes.supportsSmartTransitions (+0x184) keyed by catalog song id. */
    private final android.util.LruCache<String, Boolean> smartTransitionsSupportBySong =
            new android.util.LruCache<>(64);
    /** 25G83/26B131 SongAttributes.spatialOffsets keyed by catalog song id. */
    private final android.util.LruCache<String, TahoeSpatialTiming.SpatialOffsets> spatialOffsetsBySong =
            new android.util.LruCache<>(64);
    private final AtomicBoolean candidateProbeRunning = new AtomicBoolean();
    private PendingCandidatePair pendingCandidatePair;
    /** Last submitted pair, retained solely so late vocal/genre analysis can
     *  refresh the same inputs before the crossfade starts. */
    private PendingCandidatePair lastCandidatePair;
    private volatile TahoeBeatMatchedPlan beatMatchedPlan;
    // Shared across module instances; sink identity is process-wide.
    private static final Map<Object, String> SINK_FORMATS =
            java.util.Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Integer> SINK_CHANNELS =
            java.util.Collections.synchronizedMap(new WeakHashMap<>());
    /** Sink to module processor, filled in at setListener time. Used to push the
     *  hi-res rate curve into the module for the macOS-style path. */
    private static final Map<Object, TahoeAudioProcessor> SINK_PROCESSORS =
            java.util.Collections.synchronizedMap(new WeakHashMap<>());
    /** Each DefaultAudioSink owns its own AudioProcessorChain; the skipped-frame
     *  hook resolves the chain back to that sink and processor. */
    private static final Map<Object, TahoeAudioProcessor> CHAIN_PROCESSORS =
            java.util.Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Object> CHAIN_SINKS =
            java.util.Collections.synchronizedMap(new WeakHashMap<>());
    private static final java.util.Set<Class<?>> CHAIN_HOOKED =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private static java.lang.reflect.Field SINK_POSITION_TRACKER_FIELD;
    private static Method TRACK_POSITION_METHOD;
    private static volatile long lastSkippedFrameLogMs;
    private static volatile long lastClockSkipActiveMs;
    private static volatile long lastClockBridgeLogMs;
    private static volatile long lastClockBridgeActiveMs;
    private static volatile long clockBridgeBaseOffsetMs;
    private static volatile long lastClockBridgeLocalMs;
    private static final ThreadLocal<Boolean> IN_CLOCK_BRIDGE = ThreadLocal.withInitial(() -> Boolean.FALSE);
    // Set while the two crossfading tracks use different output formats; the
    // ported band filters are defined for one shared format, so applying them
    // to only one side produces an audible one-sided sweep. Gains and timing
    // still run.
    /** Debug only: let the sink time-stretch a pair whose tracks still differ in
     *  sample rate, to test the system speed path without our resampler. */
    private static final boolean SPEED_ALLOW_MIXED_RATE_TEST = false;
    /** Debug: replace every scheduled rate with this constant (0 disables). */
    private static final float SPEED_DEBUG_CONSTANT_RATE = 0f;
    /** Force the sink to accept AudioTrack playback parameters instead of
     *  routing speed through Sonic. */
    private static final boolean SPEED_PLAYBACK_PARAMS_ENABLED = false;
    /** macOS-style hi-res path: when the sink rejects playback parameters for
     *  float output, the module applies the rate curve itself in float and keeps
     *  writing float to AudioTrack. */
    private static final boolean HI_RES_MODULE_PITCH_ENABLED = true;
    private static volatile boolean mixedFormatTransition;
    private static volatile boolean mixedRateTransition;
    // Shadow feature preflight: log-only until later phases start acting on it.
    private volatile String lastFeatureDecision;
    private volatile Boolean lastAutoMixGate;
    // Raw recipe result is separate from algorithm eligibility/live publication.
    private record BeatRecipeResult(PlacementRequest placement, boolean pending, TahoeBeatMatchedPlan proposal) {}
    private volatile BeatRecipeResult beatRecipeResult;
    private sealed interface PolicyPayload permits BeatPolicyPayload, SmartPolicyPayload, DeadAirPolicyPayload, FallbackPolicyPayload {}
    private record BeatPolicyPayload(TahoeBeatMatchedPlan plan,
                                     TahoeTransitionPlan.DspRecipe27 dspRecipe27) implements PolicyPayload {}
    private record SmartPolicyPayload(int lead, int follow, TahoeSmartCrossFade.StylingRegions regions)
            implements PolicyPayload {}
    private record DeadAirPolicyPayload(int lead, int follow, TahoeDuration.DeadAirRegions regions)
            implements PolicyPayload {}
    private record FallbackPolicyPayload(int lead, int follow, TahoeDuration.FallbackRegions regions)
            implements PolicyPayload {}

    private void probeFallbackCandidate(PlacementRequest placement, int leadId, int followId) {
        if (!FallbackPlaybackFixture.ALL_STYLES || placement == null) return;
        var durations = tahoeDuration == null ? null
                : tahoeDuration.fallbackCandidateDurations(placement.leadItem(), placement.followItem());
        var regions = durations == null ? null
                : TahoeDuration.fallbackRegions(durations.leadSeconds(), durations.followSeconds());
        List<TahoePolicySelector.Candidate<PolicyPayload>> candidates = regions == null ? List.of()
                : List.of(new TahoePolicySelector.Candidate<>(TahoePolicySelector.Algorithm.FALLBACK, 1,
                        TahoeLowerPolicyScore.score(TahoePolicySelector.Algorithm.FALLBACK,
                                regions.leadEnd() - regions.followEnd(), true),
                        new FallbackPolicyPayload(leadId, followId, regions)));
        publishPolicyCandidates(placement, TahoePolicySelector.Algorithm.FALLBACK, durations != null, candidates);
        emit("tahoe-fallback-candidate request=" + placement.sequence() + " leadItem=" + leadId
                + " followItem=" + followId + " durationInputs=" + (durations != null) + " regions=" + regions
                + " placement=natural-late-to-early-diagnostic admission=unresolved");
    }

    private static final class PolicySession {
        private final PlacementRequest placement;
        private final TahoePolicyLedger<PolicyPayload> ledger;
        private final TahoePolicyRequest request;
        Boolean leadStructure, followStructure, leadLoudness, followLoudness;
        Boolean beatProposalReady;
        TahoePolicySelector.Admission beatAdmission;
        /** True once the Beat provider produced its final answer for this pair
         *  (a proposal or a completed empty ranking). Smart must wait for it so
         *  a pair never publishes Smart first and Beat second. */
        boolean beatConcluded;
        TahoeMusicalInput leadMusic, followMusic;
        boolean leadTempoObserved, followTempoObserved;
        int leadTempoSegmentCount = -1;
        Double leadFirstBpm, followFirstBpm;
        Long leadTimeSignature, followTimeSignature;
        TahoeGenreRule.GenreTree leadGenre, followGenre;
        String leadGenreStatus = "unresolved", followGenreStatus = "unresolved";
        PolicySession(PlacementRequest placement, TahoePolicyLedger<PolicyPayload> ledger) {
            this.placement = placement; this.ledger = ledger;
            request = TahoePolicyRequest.naturalFullComplexity(
                    placement.outgoingUs(), placement.assetDurationUs(),
                    placement.incomingAssetDurationUs(),
                    TahoePolicyRequest.DEFAULT_SAFETY_MARGIN_SECONDS);
        }
        PlacementRequest placement() { return placement; }
        TahoePolicyLedger<PolicyPayload> ledger() { return ledger; }
        Boolean beatSpecific() {
            return TahoePolicyQualification.conjunction(
                    TahoeMusicalInput.beatPreference(leadMusic, followMusic),
                    tempoSpecific(), timeSignatureSpecific());
        }
        Boolean tempoSpecific() {
            return TahoeBeatCompatibility.tempoPreGate(
                    leadTempoObserved, followTempoObserved,
                    leadTempoSegmentCount, leadFirstBpm, followFirstBpm,
                    (lead, follow) -> TahoeDuration.tempoCompatibilityRelationship(lead, follow, 1));
        }
        Boolean timeSignatureSpecific() {
            // A structure without two usable downbeats has no time-signature
            // observation; the original treats an unavailable signature as
            // compatible rather than as a known rejection.
            return TahoeBeatCompatibility.timeSignatureCompatible(
                    leadTimeSignature, followTimeSignature);
        }
        Boolean genre(TahoePolicySelector.Algorithm algorithm) {
            return genre(algorithm, false);
        }
        Boolean genre(TahoePolicySelector.Algorithm algorithm, boolean core27) {
            // 25G83 0x27ece3810 rejects absent genres on all 4 strategies;
            // 26B131 0x2dccda940 allows absent genres on mode=1 (Fallback) only.
            // Treat "genre-not-observed" as PENDING (null) while that track's
            // Flex/Catalog fetch has not yet delivered structure/loudness; once
            // "no-genre-ids" is observed or both analysis inputs are already
            // present without genres, treat as absent so gating never hangs.
            boolean leadAbsent = "no-genre-ids".equals(leadGenreStatus)
                    || ("genre-not-observed".equals(leadGenreStatus)
                        && Boolean.TRUE.equals(leadStructure) && Boolean.TRUE.equals(leadLoudness));
            boolean followAbsent = "no-genre-ids".equals(followGenreStatus)
                    || ("genre-not-observed".equals(followGenreStatus)
                        && Boolean.TRUE.equals(followStructure) && Boolean.TRUE.equals(followLoudness));
            if (leadGenre == null && !leadAbsent) return null;
            if (followGenre == null && !followAbsent) return null;
            if (leadGenre == null || followGenre == null) {
                return TahoeGenreRule.allowsAbsent(algorithm, core27);
            }
            return TahoeGenreRule.allows(algorithm, leadGenre, followGenre);
        }
        Boolean analysis(TahoePolicySelector.Algorithm algorithm) {
            return TahoePolicyQualification.analysisPrerequisites(algorithm,
                    leadStructure, followStructure, leadLoudness, followLoudness, beatSpecific());
        }
    }
    private void observePolicyAnalysis(PlacementRequest placement, FlexTempo leadTempo, FlexTempo followTempo,
            ByteBuffer leadMap, ByteBuffer followMap) {
        if (!FallbackPlaybackFixture.ALL_STYLES || placement == null) return;
        synchronized (latestPlacements) {
            var session = allStylePolicies.get(placement.control());
            if (!isCurrentPlacement(placement) || session == null || session.placement() != placement) return;
            // Adapter success proves presence. Missing/failed Android projection
            // does not prove the original optional would be absent.
            if (leadTempo != null) session.leadStructure = true;
            if (followTempo != null) session.followStructure = true;
            if (leadMap != null) session.leadLoudness = true;
            if (followMap != null) session.followLoudness = true;
        }
    }
    private static java.util.Set<Integer> parseGenreIdSet(CatalogGenres genres) {
        if (genres == null || genres.ids() == null || genres.ids().isEmpty()) {
            return java.util.Set.of();
        }
        var out = new java.util.HashSet<Integer>(genres.ids().size() * 2);
        for (String raw : genres.ids()) {
            if (raw == null || raw.isEmpty()) continue;
            try {
                out.add(Integer.parseInt(raw.trim()));
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    private static String genreDebug(CatalogGenres genres) {
        if (genres == null) return "unobserved";
        var ids = genres.ids();
        var parents = new java.util.HashMap<String, String>();
        for (var pair : genres.parentPairs()) {
            int split = pair.indexOf(':');
            if (split > 0 && split + 1 < pair.length())
                parents.put(pair.substring(0, split), pair.substring(split + 1));
        }
        String root = null;
        int roots = 0;
        for (var id : ids) {
            if (!parents.containsKey(id)) {
                root = id;
                roots++;
            }
        }
        if (roots != 1) root = null;
        String main = null;
        for (var id : ids) {
            if (!id.equals(root)) {
                main = id;
                break;
            }
        }
        if (main == null) main = root;
        int specific = 0;
        for (var id : ids) if (!id.equals(root)) specific++;
        return "ids=" + ids + " parents=" + genres.parentPairs()
                + " root=" + root + " main=" + main + " mainRule=first-non-root"
                + " mainAmbiguous=" + (specific > 1)
                + " complete=" + genres.complete();
    }

    private static String songInfo(Object item) {
        if (item == null) return "item=null";
        try {
            String title = reflectString(item, "getTitle");
            String artist = reflectString(item, "getArtistName");
            String album = reflectString(item, "getAlbumTitle");
            String storeId = reflectString(item, "getSubscriptionStoreId");
            long durationMs = -1;
            try { durationMs = ((Number) item.getClass().getMethod("getDuration").invoke(item)).longValue(); }
            catch (ReflectiveOperationException ignored) {}
            return "title=\"" + safeLog(title) + "\" artist=\"" + safeLog(artist)
                    + "\" album=\"" + safeLog(album) + "\" durationMs=" + durationMs
                    + " storeId=" + safeLog(storeId);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return "unavailable reason=" + failure.getClass().getSimpleName();
        }
    }

    private static String reflectString(Object item, String method) throws ReflectiveOperationException {
        Object value = item.getClass().getMethod(method).invoke(item);
        return value == null ? null : value.toString();
    }

    private static String safeLog(String value) {
        if (value == null) return "";
        String text = value.replace('\n', ' ').replace('\r', ' ').replace('"', '\'');
        return text.length() > 120 ? text.substring(0, 120) + "..." : text;
    }

    private static String musicalScalar(TahoeMusicalInput input, boolean acousticness) {
        if (input == null) return "unresolved";
        boolean known = acousticness ? input.acousticnessKnown() : input.danceabilityKnown();
        Double value = acousticness ? input.acousticness() : input.danceability();
        return known ? (value == null ? "absent" : Double.toString(value)) : "unresolved";
    }
    private void observePolicyTempos(PlacementRequest placement, FlexTempo lead, FlexTempo follow) {
        if (!FallbackPlaybackFixture.ALL_STYLES || placement == null) return;
        boolean updated = false;
        synchronized (latestPlacements) {
            var session = allStylePolicies.get(placement.control());
            if (!isCurrentPlacement(placement) || session == null || session.placement() != placement) return;
            if (lead != null) {
                session.leadTempoObserved = true;
                session.leadTempoSegmentCount = lead.segments().size();
            }
            if (follow != null) {
                session.followTempoObserved = true;
            }
            session.leadFirstBpm = firstBpm(lead);
            session.followFirstBpm = firstBpm(follow);
            session.leadTimeSignature = lead == null ? null : TahoeFlexEvent.firstTimeSignature(lead.events());
            session.followTimeSignature = follow == null ? null : TahoeFlexEvent.firstTimeSignature(follow.events());
            updated = true;
        }
        if (updated) reconsiderPolicyLateInput(placement);
    }

    private static Double firstBpm(FlexTempo tempo) {
        if (tempo == null || tempo.segments().isEmpty()) return null;
        double bpm = tempo.segments().get(0).bpm();
        return Double.isFinite(bpm) && bpm > 0 ? bpm : null;
    }

    private FlexTempo tempoFor(String storeId) {
        if (storeId == null) return null;
        FlexTempo tempo = flexTempoBySong.get(storeId);
        if (tempo == null && loadFlexLocalDataIfPresent(storeId)) {
            tempo = flexTempoBySong.get(storeId);
        }
        return tempo != null ? tempo : fallbackTempoBySong.get(storeId);
    }

    private final java.util.Set<String> metaDiskChecked = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Set<String> spatialMetaFetched = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private void loadMetaLocalDataIfPresent(String storeId) {
        if (storeId == null || !storeId.matches("[0-9]{1,20}")) return;
        java.io.File dir = flexLocalDataDir;
        if (dir == null || !metaDiskChecked.add(storeId)) return;
        java.io.File metaFile = new java.io.File(dir, storeId + "_meta.json");
        if (metaFile.isFile() && metaFile.length() > 0 && metaFile.length() <= 1024 * 1024) {
            try {
                byte[] metaBytes = java.nio.file.Files.readAllBytes(metaFile.toPath());
                emitFlexAnalysisShape(new org.json.JSONObject(
                        new String(metaBytes, java.nio.charset.StandardCharsets.UTF_8)), 0, storeId);
            } catch (Exception ignored) {
                // Best effort only.
            }
        }
    }

    private boolean loadFlexLocalDataIfPresent(String storeId) {
        if (storeId == null || !storeId.matches("[0-9]{1,20}")) return false;
        loadMetaLocalDataIfPresent(storeId);
        if (flexTempoBySong.get(storeId) != null) return true;
        java.io.File dir = flexLocalDataDir;
        if (dir == null || !flexDiskChecked.add(storeId)) return false;
        java.io.File file = new java.io.File(dir, storeId + ".json");
        if (!file.isFile()) return false;
        long len = file.length();
        if (len <= 0 || len > 1024 * 1024) return false;
        try {
            byte[] bytes = java.nio.file.Files.readAllBytes(file.toPath());
            int parsed = emitFlexAnalysisShape(new org.json.JSONObject(
                    new String(bytes, java.nio.charset.StandardCharsets.UTF_8)), 0, storeId);
            boolean hit = (parsed & 1) != 0 && flexTempoBySong.get(storeId) != null;
            if (hit) emit("tahoe-flex-local-hit store=" + storeId + " bytes=" + bytes.length);
            return hit;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void persistFlexLocalData(String storeId, String suffix, byte[] bytes) {
        java.io.File dir = flexLocalDataDir;
        if (dir == null || storeId == null || !storeId.matches("[0-9]{1,20}")
                || bytes == null || bytes.length == 0 || bytes.length > 1024 * 1024) return;
        byte[] copy = bytes.clone();
        Thread thread = new Thread(() -> {
            try {
                if (!dir.isDirectory() && !dir.mkdirs()) return;
                java.io.File dst = new java.io.File(dir, storeId + suffix);
                if (dst.isFile() && dst.length() == copy.length) {
                    try {
                        byte[] existing = java.nio.file.Files.readAllBytes(dst.toPath());
                        if (java.util.Arrays.equals(existing, copy)) {
                            emit("tahoe-flex-local-unchanged store=" + storeId + " suffix=" + suffix
                                    + " bytes=" + copy.length);
                            return;
                        }
                    } catch (Exception ignored) {
                        // Fall through to replace.
                    }
                }
                java.io.File tmp = new java.io.File(dir, storeId + suffix + ".tmp");
                try (var out = new java.io.FileOutputStream(tmp, false)) {
                    out.write(copy);
                }
                if (!tmp.renameTo(dst)) {
                    try (var out = new java.io.FileOutputStream(dst, false)) {
                        out.write(copy);
                    }
                    tmp.delete();
                }
                flexDiskChecked.remove(storeId);
                emit("tahoe-flex-local-updated store=" + storeId + " suffix=" + suffix
                        + " bytes=" + copy.length);
            } catch (Exception ignored) {
                // Best effort only.
            }
        }, "am-flex-local-save");
        thread.setDaemon(true);
        thread.start();
    }

    /** Android AudioAnalysis always carries bar and beat milliseconds even when
     *  the optional flexml resource is absent. Build the same bar-domain event
     *  table from those arrays so natural playback can still plan; real flexml
     *  events replace this fallback as soon as they arrive. */
    private static FlexTempo fallbackTempo(Integer[] beats, Integer[] bars, long durationMs) {
        if (bars == null || bars.length < 5) return null;
        var times = new java.util.TreeMap<Double, Integer>();
        if (beats != null) {
            for (Integer beat : beats) {
                if (beat == null || beat < 0) continue;
                times.putIfAbsent(beat / 1000.0, 0);
            }
        }
        int barCount = 0;
        for (Integer bar : bars) {
            if (bar == null || bar < 0) continue;
            int scale = barCount > 0 && barCount % 16 == 0 ? 3 : 1;
            times.put(bar / 1000.0, scale);
            barCount++;
        }
        if (barCount < 5 || times.isEmpty()) return null;
        var events = new ArrayList<TahoeFlexEvent>(times.size());
        for (var entry : times.entrySet()) {
            events.add(new TahoeFlexEvent(entry.getKey(), entry.getValue(), 0.0));
        }
        int firstBar = -1, lastBar = -1;
        for (int index = 0; index < events.size(); index++) {
            if (events.get(index).scale() < 1) continue;
            if (firstBar < 0) firstBar = index;
            lastBar = index;
        }
        if (firstBar < 0 || lastBar <= firstBar) return null;
        double firstBeatTime = Double.NaN, lastBeatTime = Double.NaN;
        int beatIntervals = 0;
        double previousBeat = Double.NaN;
        for (var event : events) {
            if (event.scale() != 0) continue;
            if (!Double.isFinite(previousBeat)) {
                firstBeatTime = event.time();
            } else {
                lastBeatTime = event.time();
                beatIntervals++;
            }
            previousBeat = event.time();
        }
        double bpm = 120.0;
        if (beatIntervals > 0 && Double.isFinite(firstBeatTime)
                && lastBeatTime > firstBeatTime) {
            bpm = 60.0 * beatIntervals / (lastBeatTime - firstBeatTime);
        } else if (lastBar > firstBar) {
            double barsSpan = events.get(lastBar).time() - events.get(firstBar).time();
            if (barsSpan > 0) bpm = 60.0 * (lastBar - firstBar) * 4.0 / barsSpan;
        }
        if (!Double.isFinite(bpm) || bpm <= 0) return null;
        var segment = new TahoeDuration.TempoSegment(firstBar, lastBar, bpm);
        var stable = TahoeFlexEvent.stableRanges(events, List.of(segment));
        if (stable == null || stable.isEmpty()) {
            int firstNonShort = -1, lastNonShort = -1, nonShort = -1;
            for (int index = 0; index < events.size(); index++) {
                if (events.get(index).scale() == 0) continue;
                nonShort++;
                if (index == firstBar) firstNonShort = nonShort;
                if (index == lastBar) lastNonShort = nonShort;
            }
            if (firstNonShort < 0 || lastNonShort < firstNonShort) return null;
            stable = List.of(new TahoeFlexEvent.StableRange(firstBar, firstNonShort,
                    events.get(firstBar).time(), lastNonShort));
        }
        return new FlexTempo(List.copyOf(events), List.of(segment), List.copyOf(stable));
    }

    private void observePolicyGenres(PlacementRequest placement, String leadCatalogId, String followCatalogId) {
        if (!FallbackPlaybackFixture.ALL_STYLES || placement == null) return;
        boolean updated = false;
        synchronized (latestPlacements) {
            var session = allStylePolicies.get(placement.control());
            if (!isCurrentPlacement(placement) || session == null || session.placement() != placement) return;
            var lead = genreTree(catalogGenresBySong.get(leadCatalogId));
            var follow = genreTree(catalogGenresBySong.get(followCatalogId));
            session.leadGenreStatus = lead.reason();
            session.followGenreStatus = follow.reason();
            session.leadGenre = ruleTree(lead.tree());
            session.followGenre = ruleTree(follow.tree());
            emit("tahoe-policy-genre request=" + placement.sequence()
                    + " leadStatus=" + lead.reason() + " followStatus=" + follow.reason()
                    + " leadMain=" + (lead.tree() == null ? "-" : lead.tree().mainId())
                    + " followMain=" + (follow.tree() == null ? "-" : follow.tree().mainId())
                    + " leadSignificant=" + (lead.tree() == null ? "-" : lead.tree().significantIds())
                    + " followSignificant=" + (follow.tree() == null ? "-" : follow.tree().significantIds()));
            updated = true;
        }
        if (updated) reconsiderPolicyLateInput(placement);
    }

    private static TahoeGenreRule.GenreTree ruleTree(TahoeGenreHierarchy.Tree tree) {
        if (tree == null) return null;
        return new TahoeGenreRule.GenreTree(
                tree.mainId(), tree.descendantIds(), tree.significantIds());
    }

    private static TahoeGenreHierarchy.Result genreTree(CatalogGenres genres) {
        if (genres == null) return TahoeGenreHierarchy.Result.unresolved("genre-not-observed", List.of());
        if (!genres.complete()) return TahoeGenreHierarchy.Result.unresolved("genre-incomplete", List.of());
        var parents = new java.util.LinkedHashMap<String, String>();
        for (String pair : genres.parentPairs()) {
            int split = pair.indexOf(':');
            if (split <= 0 || split == pair.length() - 1) continue;
            parents.put(pair.substring(0, split), pair.substring(split + 1));
        }
        return TahoeGenreHierarchy.build(genres.ids(), parents);
    }

    private void observePolicyMusicalInputs(PlacementRequest placement, TahoeMusicalInput lead,
            TahoeMusicalInput follow) {
        if (!FallbackPlaybackFixture.ALL_STYLES || placement == null) return;
        boolean updated = false;
        synchronized (latestPlacements) {
            var session = allStylePolicies.get(placement.control());
            if (!isCurrentPlacement(placement) || session == null || session.placement() != placement) return;
            // A null input means the Android model could not be resolved and must
            // stay unresolved, never be fed as an absent original optional.
            session.leadMusic = lead;
            session.followMusic = follow;
            updated = true;
        }
        if (updated) reconsiderPolicyLateInput(placement);
    }
    // Protected by latestPlacements, including result validation and invalidation.
    private final WeakHashMap<Object, PolicySession> allStylePolicies = new WeakHashMap<>();
    // One publication gate per placement occurrence; decision only, no audio executor yet.
    private final WeakHashMap<Object, TahoePolicyPublication<PolicyPayload>> allStylePublications =
            new WeakHashMap<>();
    // Set when the unified ledger selected a Beat plan; legacy Style8 must not
    // overwrite that plan afterwards.
    private volatile PlacementRequest policyBeatPublication;
    private volatile PlacementRequest policyEmptyPublication;
    /** The one plan currently published for a placement occurrence. A later
     *  publication is either a replacement before arming, or ignored once the
     *  execution has armed. Kept in addition to the policy gate so no second
     *  executor can stay live for the same pair. */
    private volatile PlacementRequest activePlanPlacement;
    private volatile String activePlanAlgorithm;
    private Boolean smartTransitionsSupport(Object item) {
        if (item == null || pairGetStoreId == null) return null;
        try {
            Object raw = pairGetStoreId.invoke(item);
            if (raw == null) return null;
            String storeId = raw.toString();
            if (storeId.isEmpty()) return null;
            return smartTransitionsSupportBySong.get(storeId);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return null;
        }
    }

    private void refreshPolicyPrerequisites(PolicySession session) {
        var placement = session.placement();
        // 25G83 loadTransitionData: non-double-subscription -> .fallback;
        // spatialized + missing edit list -> .crossFadeWithEffects (Smart).
        // Android 7.0.3 exposes subscription state only; stereo is non-spatial.
        var assetFacts = TahoeAssetComplexity.facts(placement.leadItem(), placement.followItem());
        int allowed = assetFacts.allowedMask();
        Boolean leadSmartSupport = smartTransitionsSupport(placement.leadItem());
        Boolean followSmartSupport = smartTransitionsSupport(placement.followItem());
        boolean leadSpatial = isSpatialHolder(placement.control(), placement.leadHolder());
        boolean followSpatial = isSpatialHolder(placement.control(), placement.followHolder());
        TahoeSpatialTiming.SpatialOffsets leadSpatialOff = spatialOffsetsFor(placement.leadItem());
        TahoeSpatialTiming.SpatialOffsets followSpatialOff = spatialOffsetsFor(placement.followItem());
        if (leadSpatial && leadSpatialOff == null) ensureSpatialMetaForItem(placement.leadItem());
        if (followSpatial && followSpatialOff == null) ensureSpatialMetaForItem(placement.followItem());
        int mask = -1;
        if (tahoeDuration != null) {
            String leadStoreId = null, followStoreId = null;
            try { leadStoreId = reflectString(placement.leadItem(), "getSubscriptionStoreId"); } catch (ReflectiveOperationException ignored) {}
            try { followStoreId = reflectString(placement.followItem(), "getSubscriptionStoreId"); } catch (ReflectiveOperationException ignored) {}
            Long leadCatalogMs = catalogDuration(id(placement.leadItem()), leadStoreId);
            Long followCatalogMs = catalogDuration(id(placement.followItem()), followStoreId);
            mask = tahoeDuration.pairDurationComplexities(
                    placement.leadItem(), placement.followItem(),
                    leadCatalogMs, followCatalogMs,
                    leadSpatial, leadSpatialOff,
                    followSpatial, followSpatialOff);
        }
        boolean leadSpatialEnforced = leadSpatial && (leadSpatialOff != null || isSpatialMetaFetched(placement.leadItem()));
        boolean followSpatialEnforced = followSpatial && (followSpatialOff != null || isSpatialMetaFetched(placement.followItem()));
        int spatialMask = TahoeSpatialTiming.pairAllowedMask(
                leadSpatialEnforced, leadSpatialOff, followSpatialEnforced, followSpatialOff);
        if (leadSpatial || followSpatial) {
            emit("tahoe-spatial-gate leadItem=" + id(placement.leadItem())
                    + " followItem=" + id(placement.followItem())
                    + " leadSpatial=" + leadSpatial + " followSpatial=" + followSpatial
                    + " leadOffsets=" + (leadSpatialOff != null)
                    + " followOffsets=" + (followSpatialOff != null)
                    + " enforced=" + leadSpatialEnforced + "/" + followSpatialEnforced
                    + " spatialMask=" + spatialMask);
        }
        int effectiveMask = TahoeAssetComplexity.applySmartTransitionsGate(
                (mask < 0 ? allowed : mask & allowed) & spatialMask, leadSmartSupport, followSmartSupport);
        if (TahoeAssetComplexity.smartTransitionsBlocked(leadSmartSupport, followSmartSupport)) {
            emit("tahoe-smart-transitions-gate blocked=true leadItem=" + id(placement.leadItem())
                    + " followItem=" + id(placement.followItem())
                    + " leadSupported=" + leadSmartSupport
                    + " followSupported=" + followSmartSupport);
        }
        boolean core27 = settings != null && settings.isCore27();
        for (var algorithm : TahoeTransitionStrategy.OUTER_ORDER) {
            // Explicit full-complexity module request; genre and Beat-specific
            // qualification remain unresolved. Candidate cuts never supply currentTime.
            Boolean remaining = TahoePolicyQualification.conjunction(session.analysis(algorithm),
                    session.request.validAfterRequest(), session.genre(algorithm, core27));
            var admission = TahoePolicyQualification.evaluate(algorithm,
                    session.request.placementTag(), session.request.maximumComplexity(), effectiveMask, remaining);
            if (algorithm == TahoePolicySelector.Algorithm.BEAT_MATCHED)
                session.beatAdmission = admission;
            session.ledger().admit(placement, algorithm, admission);
        }
    }

    /** Once an algorithm is published, it owns this placement. A non-Smart
     * decision must not be raced by a Smart entrance armed from raw scoring. */
    private void claimPlacementExecution(PlacementRequest placement,
                                         TahoePolicySelector.Algorithm algorithm) {
        if (placement == null || algorithm == TahoePolicySelector.Algorithm.SMART) return;
        synchronized (smartRequests) {
            var current = smartRequests.get(placement.control());
            if (current == null || current.candidate() == null) return;
            if (current.candidate().lead() != id(placement.leadItem())
                    || current.candidate().follow() != id(placement.followItem())) return;
            smartRequests.put(placement.control(), current.withoutCandidate());
            emit("tahoe-smart-superseded request=" + placement.sequence()
                    + " reason=policy-selected-" + algorithm
                    + " style=" + current.candidate().style());
        }
    }

    /** The frozen contract for the current pair occurrence. Decision-time
     *  planner output; the execution layer must consult this, not re-derive. */
    private volatile TahoeTransitionPlan frozenPlan;

    /** End states are part of the macOS contract too. They are predicted here
     *  from the same contexts the executor will use, so a consumer never has to
     *  re-derive them from a second plan. */
    private TahoeSmartClockPlan.PlaybackEndState[] planEndStates(PlacementRequest placement,
            double outgoingStart, double outgoingEnd, double incomingStart, double incomingEnd) {
        if (placement == null) return null;
        Object lead = placement.leadHolder();
        Object follow = placement.followHolder();
        if (lead == null || follow == null || lead == follow) return null;
        try {
            var contexts = playbackContexts.snapshot(lead, follow);
            if (!contexts.known()) return null;
            var clock = TahoeSmartClockPlan.noRate(outgoingStart, outgoingEnd, incomingStart, incomingEnd,
                    contexts.outgoing().previous(), contexts.incoming().previous());
            if (clock == null) return null;
            return new TahoeSmartClockPlan.PlaybackEndState[]{
                    clock.outgoingEndState(), clock.incomingEndState()};
        } catch (RuntimeException | LinkageError failure) {
            emit("tahoe-plan-endstate-unavailable request=" + placement.sequence()
                    + " reason=" + failure.getClass().getSimpleName());
            return null;
        }
    }

    private static Object audioSinkOf(Object renderer) throws IllegalAccessException {
        if (renderer == null) return null;
        java.lang.reflect.Field f1 = RENDERER_AUDIO_SINK_FIELD;
        if (f1 != null && f1.getDeclaringClass().isInstance(renderer)) return f1.get(renderer);
        java.lang.reflect.Field f2 = MEDIA_CODEC_AUDIO_SINK_FIELD;
        if (f2 != null && f2.getDeclaringClass().isInstance(renderer)) return f2.get(renderer);
        return null;
    }

    private boolean isSpatialMetaFetched(Object item) {
        if (item == null) return true;
        try {
            String storeId = reflectString(item, "getSubscriptionStoreId");
            return storeId == null || storeId.isEmpty() || spatialMetaFetched.contains(storeId);
        } catch (ReflectiveOperationException ignored) {
            return true;
        }
    }

    private TahoeSpatialTiming.SpatialOffsets spatialOffsetsFor(Object item) {
        if (item == null) return null;
        String storeId;
        try {
            storeId = reflectString(item, "getSubscriptionStoreId");
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
        if (storeId == null || storeId.isEmpty()) return null;
        TahoeSpatialTiming.SpatialOffsets offsets = spatialOffsetsBySong.get(storeId);
        if (offsets == null) {
            loadMetaLocalDataIfPresent(storeId);
            offsets = spatialOffsetsBySong.get(storeId);
        }
        return offsets;
    }

    private final WeakHashMap<Object, Boolean> spatialReevaluated = new WeakHashMap<>();
    private volatile java.lang.reflect.Field cachedTrackSelectorResultField;
    private volatile java.lang.reflect.Field cachedSelectionsField;
    private volatile Method cachedSelectionsGetAll;
    private volatile Method cachedSelectedFormat;
    private volatile java.lang.reflect.Field cachedFormatMimeField;
    private volatile java.lang.reflect.Field cachedFormatCodecsField;
    private volatile java.lang.reflect.Field cachedFormatChannelsField;

    private Boolean holderTrackSelectorSpatialState(Object holder) {
        if (holder == null) return null;
        try {
            var tsrField = cachedTrackSelectorResultField;
            if (tsrField == null) {
                tsrField = holder.getClass().getDeclaredField("trackSelectorResult");
                tsrField.setAccessible(true);
                cachedTrackSelectorResultField = tsrField;
            }
            Object tsr = tsrField.get(holder);
            if (tsr == null) return null;
            var selField = cachedSelectionsField;
            if (selField == null) {
                selField = tsr.getClass().getDeclaredField("selections");
                selField.setAccessible(true);
                cachedSelectionsField = selField;
            }
            Object selArr = selField.get(tsr);
            if (selArr == null) return null;
            var getAll = cachedSelectionsGetAll;
            if (getAll == null) {
                getAll = selArr.getClass().getMethod("getAll");
                cachedSelectionsGetAll = getAll;
            }
            Object[] selections = (Object[]) getAll.invoke(selArr);
            if (selections == null) return null;
            boolean sawStereo = false;
            for (Object sel : selections) {
                if (sel == null) continue;
                var getFmt = cachedSelectedFormat;
                if (getFmt == null || !getFmt.getDeclaringClass().isInstance(sel)) {
                    getFmt = sel.getClass().getMethod("getSelectedFormat");
                    cachedSelectedFormat = getFmt;
                }
                Object fmt = getFmt.invoke(sel);
                if (fmt == null) continue;
                var mimeF = cachedFormatMimeField;
                var codecsF = cachedFormatCodecsField;
                var chF = cachedFormatChannelsField;
                if (mimeF == null || codecsF == null || chF == null) {
                    Class<?> fc = fmt.getClass();
                    mimeF = fc.getField("sampleMimeType");
                    codecsF = fc.getField("codecs");
                    chF = fc.getField("channelCount");
                    cachedFormatMimeField = mimeF;
                    cachedFormatCodecsField = codecsF;
                    cachedFormatChannelsField = chF;
                }
                String mime = (String) mimeF.get(fmt);
                String codecs = (String) codecsF.get(fmt);
                int ch = chF.getInt(fmt);
                Boolean spatial = TahoeSpatialTiming.isSpatialAudioFormat(mime, codecs, ch);
                if (Boolean.TRUE.equals(spatial)) return Boolean.TRUE;
                if (Boolean.FALSE.equals(spatial)) sawStereo = true;
            }
            return sawStereo ? Boolean.FALSE : null;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    /** Returns {@code null} when holder is not yet prepared ({@code rendererIndex < 0}
     *  and no track selection yet), {@code true} when spatial/multichannel,
     *  {@code false} when stereo. */
    private Boolean holderSpatialState(Object control, Object holder) {
        if (control == null || holder == null) return null;
        Boolean trackState = holderTrackSelectorSpatialState(holder);
        if (trackState != null) return trackState;
        java.lang.reflect.Field rField = cachedRenderersField;
        Method rIdx = cachedRendererIndex;
        try {
            if (rField != null && rIdx != null) {
                Object[] renderers = (Object[]) rField.get(control);
                int idx = (Integer) rIdx.invoke(holder);
                if (renderers != null && idx >= 0 && idx < renderers.length) {
                    Object renderer = renderers[idx];
                    if (renderer != null) {
                        Object sink = audioSinkOf(renderer);
                        Integer ch = sink == null ? null : SINK_CHANNELS.get(sink);
                        if (ch != null) return ch > 2;
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {}
        return null;
    }

    private boolean isSpatialHolder(Object control, Object holder) {
        return Boolean.TRUE.equals(holderSpatialState(control, holder));
    }

    /** Re-evaluates spatial prerequisites & plan alignment once {@code followHolder}
     *  finishes preparing its track selection / audio renderer (before arming). */
    private void reevaluateSpatialOnPrepared(Object control, Object incoming) {
        if (control == null || incoming == null) return;
        synchronized (spatialReevaluated) {
            if (spatialReevaluated.containsKey(incoming)) return;
        }
        boolean armed;
        synchronized (armedTransitions) {
            armed = armedTransitions.get(control) == incoming;
        }
        if (armed) return;
        PlacementRequest latest;
        synchronized (latestPlacements) {
            latest = latestPlacements.get(control);
        }
        if (latest == null || latest.followHolder() != incoming) return;
        Boolean followState = holderSpatialState(control, incoming);
        if (followState == null) return;
        boolean leadSpatial = isSpatialHolder(control, latest.leadHolder());
        if (!leadSpatial && !Boolean.TRUE.equals(followState)) {
            return;
        }
        synchronized (spatialReevaluated) {
            if (spatialReevaluated.put(incoming, Boolean.TRUE) != null) return;
        }
        synchronized (latestPlacements) {
            if (activePlanPlacement == latest
                    || (activePlanPlacement != null && activePlanPlacement.control() == control)) {
                activePlanPlacement = null;
                activePlanAlgorithm = null;
                frozenPlan = null;
                beatMatchedPlan = null;
                sampledBeatMatchedPlan = null;
                policyBeatPublication = null;
                policyEmptyPublication = null;
            }
            allStylePublications.put(control, new TahoePolicyPublication<>(latest));
        }
        clearNativeWindowInHost(control);
        synchronized (smartRequests) {
            var prior = smartRequests.get(control);
            if (prior != null && prior.candidate() != null) {
                smartRequests.put(control, prior.withoutCandidate());
            }
        }
        disarmPreArmedOutgoingLane(control, latest.leadHolder());
        emit("tahoe-spatial-reevaluate request=" + latest.sequence()
                + " leadSpatial=" + leadSpatial
                + " followSpatial=" + followState);
        reconsiderPolicyLateInput(latest);
    }

    private TahoeSpatialTiming.MappedRegions resolveSpatialMapping(
            PlacementRequest placement, TahoePolicySelector.Algorithm algorithm,
            double outStart, double outEnd, double inStart, double inEnd) {
        if (placement == null || algorithm == TahoePolicySelector.Algorithm.FALLBACK) return null;
        boolean leadSpatial = isSpatialHolder(placement.control(), placement.leadHolder());
        boolean followSpatial = isSpatialHolder(placement.control(), placement.followHolder());
        if (!leadSpatial && !followSpatial) return null;
        var leadOff = spatialOffsetsFor(placement.leadItem());
        var followOff = spatialOffsetsFor(placement.followItem());
        double leadDur = resolveSpatialSongDurationSec(placement.leadItem(), placement.assetDurationUs(), leadSpatial, leadOff);
        double followDur = resolveSpatialSongDurationSec(placement.followItem(), placement.incomingAssetDurationUs(), followSpatial, followOff);
        boolean allowTruncation = algorithm != TahoePolicySelector.Algorithm.BEAT_MATCHED;
        return TahoeSpatialTiming.mapAndValidate(
                outStart, outEnd, inStart, inEnd,
                leadSpatial, leadOff, leadDur,
                followSpatial, followOff, followDur,
                allowTruncation);
    }

    private TahoeTransitionPlan applySpatialAlignmentIfNeeded(
            PlacementRequest placement, TahoePolicySelector.Algorithm algorithm, TahoeTransitionPlan plan) {
        return applySpatialAlignmentIfNeeded(placement, algorithm, plan, null);
    }

    private TahoeTransitionPlan applySpatialAlignmentIfNeeded(
            PlacementRequest placement, TahoePolicySelector.Algorithm algorithm, TahoeTransitionPlan plan,
            TahoeSpatialTiming.MappedRegions[] outMapped) {
        if (plan == null || placement == null || algorithm == TahoePolicySelector.Algorithm.FALLBACK) {
            return plan;
        }
        boolean leadSpatial = isSpatialHolder(placement.control(), placement.leadHolder());
        boolean followSpatial = isSpatialHolder(placement.control(), placement.followHolder());
        if (!leadSpatial && !followSpatial) return plan;
        var mapped = resolveSpatialMapping(placement, algorithm,
                plan.regions().outgoingStart(), plan.regions().outgoingEnd(),
                plan.regions().incomingStart(), plan.regions().incomingEnd());
        if (mapped == null) {
            emit("tahoe-spatial-region-rejected request=" + placement.sequence()
                    + " algorithm=" + algorithm + " style=" + plan.style()
                    + " leadSpatial=" + leadSpatial + " followSpatial=" + followSpatial);
            return null;
        }
        if (outMapped != null && outMapped.length > 0) {
            outMapped[0] = mapped;
        }
        TahoeTransitionPlan aligned = plan.withSpatialAlignment(mapped);
        emit("tahoe-spatial-aligned request=" + placement.sequence()
                + " algorithm=" + algorithm + " style=" + plan.style()
                + " leadSpatial=" + leadSpatial + " followSpatial=" + followSpatial
                + " out=" + fmt(mapped.outgoingStart()) + "-" + fmt(mapped.outgoingEnd())
                + " in=" + fmt(mapped.incomingStart()) + "-" + fmt(mapped.incomingEnd())
                + " trunc=" + fmt(mapped.leadingTruncation()) + "/" + fmt(mapped.trailingTruncation()));
        return aligned;
    }

    private double resolveSpatialSongDurationSec(Object item, Long placementDurUs,
                                                 boolean spatial, TahoeSpatialTiming.SpatialOffsets offsets) {
        Long observedUs = tahoeDuration == null ? null : tahoeDuration.observedAssetDurationUs(item);
        if (observedUs != null && observedUs > 0L) {
            return observedUs / 1_000_000.0;
        }
        if (placementDurUs != null && placementDurUs > 0L) {
            double stereoSec = placementDurUs / 1_000_000.0;
            return (spatial && offsets != null) ? offsets.expectedSpatialDuration(stereoSec) : stereoSec;
        }
        return Double.POSITIVE_INFINITY;
    }

    private TahoeTransitionPlan buildPlan(PlacementRequest placement,
                                          TahoePolicySelector.Algorithm algorithm,
                                          TahoePolicySelector.Candidate<PolicyPayload> candidate) {
        return buildPlan(placement, algorithm, candidate, null);
    }

    private TahoeTransitionPlan buildPlan(PlacementRequest placement,
                                          TahoePolicySelector.Algorithm algorithm,
                                          TahoePolicySelector.Candidate<PolicyPayload> candidate,
                                          TahoeSpatialTiming.MappedRegions[] outMapped) {
        try {
            TahoeTransitionPlan built = null;
            if (candidate.payload() instanceof BeatPolicyPayload beat) {
                var plan = beat.plan();
                var ends = beat.dspRecipe27() == null
                        ? planEndStates(placement, plan.outgoing().songStart(), plan.outgoing().songEnd(),
                                plan.incoming().songStart(), plan.incoming().songEnd())
                        : null;
                built = TahoeTransitionPlan.beat(plan,
                        ends == null ? null : ends[0], ends == null ? null : ends[1], beat.dspRecipe27());
            } else if (candidate.payload() instanceof SmartPolicyPayload smart) {
                List<TahoeDuration.SmartAutomation> automations;
                try {
                    automations = TahoeDuration.smartAutomations(candidate.styleId(), smart.regions());
                } catch (RuntimeException | LinkageError failure) {
                    automations = List.of();
                }
                var ends = planEndStates(placement, smart.regions().outgoingStart(),
                        smart.regions().outgoingEnd(), smart.regions().incomingStart(),
                        smart.regions().incomingEnd());
                built = TahoeTransitionPlan.smart(smart.lead(), smart.follow(), candidate.styleId(),
                        smart.regions(), automations,
                        ends == null ? null : ends[0], ends == null ? null : ends[1]);
            } else if (candidate.payload() instanceof DeadAirPolicyPayload deadAir) {
                var regions = deadAir.regions();
                var ends = planEndStates(placement, regions.leadStart(), regions.leadEnd(),
                        regions.followStart(), regions.followEnd());
                var deadAirPlan = TahoeTransitionPlans.deadAir(
                        deadAir.lead(), deadAir.follow(), regions);
                if (deadAirPlan != null) {
                    built = TahoeTransitionPlan.deadAir(deadAirPlan,
                            ends == null ? null : ends[0], ends == null ? null : ends[1]);
                } else {
                    built = TahoeTransitionPlan.regionsOnly(algorithm, candidate.styleId(),
                            deadAir.lead(), deadAir.follow(), regions.leadStart(), regions.leadEnd(),
                            regions.followStart(), regions.followEnd(),
                            ends == null ? null : ends[0], ends == null ? null : ends[1]);
                }
            } else if (candidate.payload() instanceof FallbackPolicyPayload fallback) {
                var regions = fallback.regions();
                var ends = planEndStates(placement, regions.leadStart(), regions.leadEnd(),
                        regions.followStart(), regions.followEnd());
                built = TahoeTransitionPlan.regionsOnly(algorithm, candidate.styleId(),
                        fallback.lead(), fallback.follow(), regions.leadStart(), regions.leadEnd(),
                        regions.followStart(), regions.followEnd(),
                        ends == null ? null : ends[0], ends == null ? null : ends[1]);
            }
            return applySpatialAlignmentIfNeeded(placement, algorithm, built, outMapped);
        } catch (RuntimeException | LinkageError failure) {
            emit("tahoe-plan-build-failed request=" + (placement == null ? -1 : placement.sequence())
                    + " reason=" + failure.getClass().getSimpleName());
        }
        return null;
    }

    /** One line that answers "why this pair did or did not transition" without
     *  re-reading the whole log. Emitted with the frozen decision. */
    private String analysisSummary(PlacementRequest placement) {
        if (placement == null) return "analysis=no-placement";
        var session = allStylePolicies.get(placement.control());
        if (session == null || session.placement() != placement) return "analysis=no-session";
        return "leadTempo=" + (session.leadFirstBpm != null)
                + " followTempo=" + (session.followFirstBpm != null)
                + " structure=" + session.leadStructure + "/" + session.followStructure
                + " loudness=" + session.leadLoudness + "/" + session.followLoudness
                + " genre=" + session.leadGenreStatus + "/" + session.followGenreStatus
                + " beatSpecific=" + session.beatSpecific()
                + " beatConcluded=" + session.beatConcluded
                + " beatProposal=" + session.beatProposalReady;
    }

    /** One frozen plan per placement occurrence. The first publication freezes
     *  the plan; a different algorithm may replace it only before the executor
     *  arms (the lane timelines are still unset). After arming, the plan is
     *  immutable and the later publication is ignored. This is what makes
     *  "Smart or Beat or none" binary: two executors never stay live. */
    /** Stores the 25G83 window for one control. The native callback may run
     *  before the Beat/Smart policy publishes; storing here lets the playback
     *  thread inject it at the next maybeStartCrossFading boundary. */
    private void publishNativeWindow(PlacementRequest placement, TahoeTransitionPlan plan,
                                     String algorithm) {
        if (!NATIVE_WINDOW_BRIDGE_ENABLED || placement == null || plan == null) return;
        if (plan.algorithm() != TahoePolicySelector.Algorithm.SMART
                && plan.algorithm() != TahoePolicySelector.Algorithm.BEAT_MATCHED
                && plan.algorithm() != TahoePolicySelector.Algorithm.DEAD_AIR
                && plan.algorithm() != TahoePolicySelector.Algorithm.FALLBACK) {
            synchronized (NATIVE_WINDOWS) { NATIVE_WINDOWS.remove(placement.control()); }
            return;
        }
        TahoeNativeWindowBridge.Window derived = TahoeNativeWindowBridge.windowFor(plan);
        if (derived == null) return;
        NativeWindow window = new NativeWindow(placement.leadItem(), placement.followItem(),
                derived.outStartUs(), derived.outDurationUs(), derived.inStartUs(),
                derived.inDurationUs(), derived.secondTrackOffsetUs(), plan, algorithm, -1, -1);
        synchronized (NATIVE_WINDOWS) { NATIVE_WINDOWS.put(placement.control(), window); }
        emit("tahoe-native-window-ready request=" + placement.sequence()
                + " algorithm=" + algorithm + " style=" + plan.style()
                + " outStartUs=" + window.outStartUs() + " outDurationUs=" + window.outDurationUs()
                + " inStartUs=" + window.inStartUs() + " inDurationUs=" + window.inDurationUs()
                + " offsetUs=" + window.secondTrackOffsetUs());
    }

    private static TahoeDuration.StyleEightGain laneGain(TahoeTransitionPlan plan, int lane) {
        return TahoeNativeWindowBridge.laneGain(plan, lane);
    }

    private static TahoeDuration.SmartAutomation smartGain(TahoeTransitionPlan plan) {
        return TahoeNativeWindowBridge.smartGain(plan);
    }

    /** Called on the playback thread before native maybeStartCrossFading. */
    private void injectNativeWindow(Object control, Object outgoing, Object incoming,
                                    Method periodItem) {
        if (!NATIVE_WINDOW_BRIDGE_ENABLED || control == null) return;
        NativeWindow window;
        synchronized (NATIVE_WINDOWS) { window = NATIVE_WINDOWS.get(control); }
        if (window == null || !windowMatches(window, control, outgoing, incoming, periodItem)) return;
        try {
            if (shouldSkipForExclusiveRateMismatch(control, outgoing, incoming, "native-window")) {
                synchronized (NATIVE_WINDOWS) { NATIVE_WINDOWS.remove(control); }
                if (NATIVE_TRANSITION_DATA_AVAILABLE != null) {
                    NATIVE_TRANSITION_DATA_AVAILABLE.setBoolean(control, false);
                }
                return;
            }
            if ((Boolean) NATIVE_IS_CROSSFADE_IN_PROGRESS.invoke(control)) {
                emit("tahoe-native-window-skip reason=in-progress source=25g83-late");
                return;
            }
            writeNativeWindow(control, window, "25g83-late");
        } catch (ReflectiveOperationException | RuntimeException failure) {
            emit("tahoe-native-window-error reason=" + failure.getClass().getSimpleName());
        }
    }

    /** Execution-layer guard: if Exclusive output is ON without HQ Resample and
     *  the two tracks have different sample rates, skip the entire transition
     *  execution layer so playback falls back to no-transition and the DAC
     *  switches clock cleanly to the second track's sample rate. */
    private boolean shouldSkipForExclusiveRateMismatch(Object control, Object outgoing,
                                                       Object incoming, String stage) {
        ModuleSettings.Snapshot snap = settings;
        if (snap == null || !snap.exclusive() || snap.hqResample()) return false;
        int leadRate = resolveHolderInputRate(control, outgoing);
        int followRate = resolveHolderInputRate(control, incoming);
        if (AutoMixGate.shouldSkipExecutionForExclusiveRateMismatch(
                snap.exclusive(), snap.hqResample(), leadRate, followRate)) {
            emit("tahoe-transition-skipped stage=" + stage
                    + " reason=exclusive-rate-mismatch-no-hq leadRate=" + leadRate
                    + " followRate=" + followRate);
            return true;
        }
        return false;
    }

    private volatile java.lang.reflect.Field cachedRenderersField;
    private volatile Method cachedRendererIndex;
    private volatile java.lang.reflect.Field cachedAudioSinkField;
    private volatile java.lang.reflect.Field cachedTrackField;

    private int resolveHolderInputRate(Object control, Object holder) {
        java.lang.reflect.Field rField = cachedRenderersField;
        Method rIdx = cachedRendererIndex;
        if (control == null || holder == null || rField == null || rIdx == null) return 0;
        try {
            Object[] renderers = (Object[]) rField.get(control);
            if (renderers == null) return 0;
            int idx = (Integer) rIdx.invoke(holder);
            if (idx < 0 || idx >= renderers.length) return 0;
            Object renderer = renderers[idx];
            TahoeAudioProcessor proc = TahoeAudioProcessor.forOwner(renderer);
            if (proc != null && proc.inputRate() > 0) return proc.inputRate();
            java.lang.reflect.Field trkF = cachedTrackField;
            if (trkF != null) {
                Object sink = audioSinkOf(renderer);
                AudioTrack track = sink == null ? null : (AudioTrack) trkF.get(sink);
                if (track != null && track.getSampleRate() > 0) return track.getSampleRate();
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {}
        return 0;
    }

    private final java.util.Map<Integer, String> itemStoreIdById = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<Integer, String>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(java.util.Map.Entry<Integer, String> eldest) {
                    return size() > 256;
                }
            });

    private String storeIdOfItem(Object item) {
        if (item == null) return null;
        int itemId = id(item);
        String cached = itemStoreIdById.get(itemId);
        if (cached != null) return cached.isEmpty() ? null : cached;
        try {
            String s = reflectString(item, "getSubscriptionStoreId");
            if (s != null && !s.isEmpty()) {
                itemStoreIdById.put(itemId, s);
                return s;
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {}
        return null;
    }

    private boolean itemMatchesId(Object item, int plannedId) {
        if (item == null || plannedId <= 0) return false;
        if (id(item) == plannedId) return true;
        String plannedStore = itemStoreIdById.get(plannedId);
        if (plannedStore == null || plannedStore.isEmpty()) return false;
        String actualStore = storeIdOfItem(item);
        return plannedStore.equals(actualStore);
    }

    private static boolean sameSongItem(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        try {
            String sa = reflectString(a, "getSubscriptionStoreId");
            String sb = reflectString(b, "getSubscriptionStoreId");
            return sa != null && !sa.isEmpty() && sa.equals(sb);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return false;
        }
    }

    private boolean windowMatches(NativeWindow window, Object control, Object outgoing, Object incoming,
                                  Method periodItem) {
        try {
            return sameSongItem(window.leadItem(), periodItem.invoke(control, outgoing))
                    && sameSongItem(window.followItem(), periodItem.invoke(control, incoming));
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return false;
        }
    }

    private boolean windowMatchesHolder(NativeWindow window, Object control, Object holder,
                                        boolean incoming, Method periodItem) {
        try {
            Object item = periodItem.invoke(control, holder);
            return incoming
                    ? sameSongItem(window.followItem(), item)
                    : sameSongItem(window.leadItem(), item);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return false;
        }
    }

    private boolean isPolicyEmptyPair(Object control, Object leadItem, Object followItem) {
        if (!active) return false;
        PlacementRequest empty = policyEmptyPublication;
        if (empty == null || control == null || leadItem == null || followItem == null) return false;
        if (empty.control() != control) return false;
        NativeWindow window;
        synchronized (NATIVE_WINDOWS) { window = NATIVE_WINDOWS.get(control); }
        if (window != null && sameSongItem(window.leadItem(), leadItem)
                && sameSongItem(window.followItem(), followItem)) {
            return false;
        }
        return sameSongItem(empty.leadItem(), leadItem)
                && sameSongItem(empty.followItem(), followItem);
    }

    private void clearNativeWindowInHost(Object control) {
        if (control == null) return;
        synchronized (NATIVE_WINDOWS) { NATIVE_WINDOWS.remove(control); }
        try {
            synchronized (control) {
                if (NATIVE_TRANSITION_DATA_AVAILABLE != null) {
                    NATIVE_TRANSITION_DATA_AVAILABLE.setBoolean(control, false);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {}
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void writeNativeWindow(Object control, NativeWindow window, String source)
            throws ReflectiveOperationException {
        if (NATIVE_TRANSITION_CTOR == null) return;
        synchronized (control) {
        Object out = NATIVE_TRANSITION_CTOR.newInstance(NATIVE_LINEAR,
                window.outStartUs(), window.outDurationUs());
        Object in = NATIVE_TRANSITION_CTOR.newInstance(NATIVE_LINEAR,
                window.inStartUs(), window.inDurationUs());
        java.util.Map map = (java.util.Map) NATIVE_TRANSITIONS_MAP.get(control);
        if (map == null) return;
        Object currentOut = map.get(NATIVE_FADE_OUT);
        Object currentIn = map.get(NATIVE_FADE_IN);
        if (currentOut != null && currentIn != null
                && (long) NATIVE_TRANSITION_START.invoke(currentOut) == window.outStartUs()
                && (long) NATIVE_TRANSITION_DURATION.invoke(currentOut) == window.outDurationUs()
                && (long) NATIVE_TRANSITION_START.invoke(currentIn) == window.inStartUs()
                && (long) NATIVE_TRANSITION_DURATION.invoke(currentIn) == window.inDurationUs()) {
            NATIVE_SECOND_TRACK_OFFSET.setLong(control, window.secondTrackOffsetUs());
            NATIVE_TRANSITION_DATA_AVAILABLE.setBoolean(control, true);
            return;
        }
        map.put(NATIVE_FADE_OUT, out);
        map.put(NATIVE_FADE_IN, in);
        NATIVE_SECOND_TRACK_OFFSET.setLong(control, window.secondTrackOffsetUs());
        NATIVE_TRANSITION_DATA_AVAILABLE.setBoolean(control, true);
        emit("tahoe-native-window source=" + source + " lead=" + window.plan().lead()
                + " follow=" + window.plan().follow() + " style=" + window.plan().style()
                + " out=" + window.outStartUs() + "+" + window.outDurationUs()
                + " in=" + window.inStartUs() + "+" + window.inDurationUs()
                + " offsetUs=" + window.secondTrackOffsetUs());
        }
    }

    /** Selects the host renderer gain for the current outgoing song second. */
    private float transitionGain(NativeWindow window, int lane, double songDelta, Object renderer) {
        TahoeTransitionPlan plan = window.plan();
        TahoeAudioProcessor processor = renderer == null ? null : TahoeAudioProcessor.forOwner(renderer);
        boolean dsp27Armed = processor != null && plan.dspRecipe27() != null
                && processor.isDsp27Armed(plan, lane);
        boolean beatDspGainArmed = processor != null
                && processor.isBeatDspGainArmed(plan, lane);
        return TahoeNativeWindowBridge.gain(plan, lane, songDelta,
                TahoeAudioProcessor.smartTailReleaseHeld(), dsp27Armed, beatDspGainArmed);
    }

    private void emitTransitionSummary(Object control, NativeWindow window, String reason) {
        if (!TRANSITION_SUMMARY_ENABLED || window == null) return;
        TahoeTransitionPlan plan = window.plan();
        if (plan == null) return;
        double rateMin = 1, rateMax = 1;
        for (var ramp : plan.outgoingRates()) {
            rateMin = Math.min(rateMin, Math.min(ramp.startRate(), ramp.endRate()));
            rateMax = Math.max(rateMax, Math.max(ramp.startRate(), ramp.endRate()));
        }
        for (var ramp : plan.incomingRates()) {
            rateMin = Math.min(rateMin, Math.min(ramp.startRate(), ramp.endRate()));
            rateMax = Math.max(rateMax, Math.max(ramp.startRate(), ramp.endRate()));
        }
        double lpMin = Double.NaN, lpMax = Double.NaN, hpMin = Double.NaN, hpMax = Double.NaN;
        for (var effect : plan.effects()) {
            if (effect.kind() == 1) {
                lpMin = Double.isNaN(lpMin) ? effect.first() : Math.min(lpMin, effect.first());
                lpMax = Double.isNaN(lpMax) ? effect.last() : Math.max(lpMax, effect.last());
            } else if (effect.kind() == 2) {
                hpMin = Double.isNaN(hpMin) ? effect.first() : Math.min(hpMin, effect.first());
                hpMax = Double.isNaN(hpMax) ? effect.last() : Math.max(hpMax, effect.last());
            }
        }
        boolean reverb = plan.style() == 33 || plan.style() == 44 || plan.style() == 11;
        double reverbDelta = TahoeAudioProcessor.lastSmartReverbDeltaRms();
        // A cancelled Smart transition must not report the previous
        // transition's static delta. Only a live effect this window is evidence.
        String reverbEvidence = reverb && Double.isFinite(reverbDelta)
                ? "on(deltaRms=" + fmt(reverbDelta) + ")" : "off";
        long underruns = 0;
        try {
            Object[] array = (Object[]) FADE_RENDERERS_FIELD.get(control);
            java.util.Set<Object> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (Object audioRenderer : array) {
                if (audioRenderer == null || !seen.add(audioRenderer)) continue;
                Object sinkObject = audioSinkOf(audioRenderer);
                if (sinkObject == null) continue;
                AudioTrack track = (AudioTrack) SINK_AUDIO_TRACK_FIELD.get(sinkObject);
                if (track != null) underruns += track.getUnderrunCount();
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            underruns = -1;
        }
        LaneTotals totals = laneTotals(window);
        emit("tahoe-transition-summary pair=" + plan.lead() + ">" + plan.follow()
                + " algorithm=" + plan.algorithm() + " style=" + plan.style()
                + " window=" + fmt(plan.regions().outgoingStart()) + "-" + fmt(plan.regions().outgoingEnd())
                + " duration=" + fmt(plan.regions().outgoingEnd() - plan.regions().outgoingStart()) + "s"
                + " rate=" + fmt(rateMin) + "-" + fmt(rateMax)
                + " appliedRate=" + fmt(totals.appliedMin()) + "-" + fmt(totals.appliedMax())
                + " rateChanges=" + totals.rateChanges()
                + " stretched=" + totals.stretchedIn() + "/" + totals.stretchedOut()
                + " filters=out[" + describeFilters(plan, 0) + "]"
                + " in[" + describeFilters(plan, 1) + "]"
                + " reverb=" + reverbEvidence
                + " outDspFrames=" + totals.outFrames() + " inDspFrames=" + totals.inFrames()
                + " gainOwner=native underruns=" + underruns
                + " reason=" + reason);
    }

    private static String describeFilters(TahoeTransitionPlan plan, int lane) {
        StringBuilder result = new StringBuilder();
        for (var effect : plan.effects()) {
            if (effect.lane() != lane || (effect.kind() != 1 && effect.kind() != 2)) continue;
            if (result.length() > 0) result.append(';');
            result.append(effect.kind() == 1 ? "lp:" : "hp:")
                    .append(fmt(effect.first())).append("->").append(fmt(effect.last()))
                    .append('@').append(fmt(effect.start())).append('-').append(fmt(effect.end()));
        }
        return result.length() == 0 ? "none" : result.toString();
    }

    private record LaneTotals(long outFrames, long inFrames,
                              double appliedMin, double appliedMax,
                              long rateChanges, long stretchedIn, long stretchedOut) {}

    /** Sums the real per-lane DSP/stretch counters for the renderers backing
     *  this transition. A zero inDspFrames is the proof that the incoming lane
     *  was armed but never modified PCM. */
    private LaneTotals laneTotals(NativeWindow window) {
        long out = 0, in = 0, changes = 0, stretchedIn = 0, stretchedOut = 0;
        double min = Double.NaN, max = Double.NaN;
        TahoeAudioProcessor lead = null;
        TahoeAudioProcessor follow = null;
        LaneCounter counter = WINDOW_LANE_COUNTERS.get(window);
        if (counter != null) {
            lead = counter.lead();
            follow = counter.follow();
        }
        synchronized (WINDOW_PROCESSORS) {
            Object[] active = WINDOW_PROCESSORS.get(window);
            if (active != null) {
                if (lead == null && active[0] instanceof TahoeAudioProcessor value) lead = value;
                if (follow == null && active[1] instanceof TahoeAudioProcessor value) follow = value;
            }
        }
        if (lead == null && follow == null) {
            synchronized (ACTIVE_LANE_PROCESSORS) {
                if (ACTIVE_LANE_PROCESSORS.size() == 1) {
                    Object[] active = ACTIVE_LANE_PROCESSORS.values().iterator().next();
                    if (active[0] instanceof TahoeAudioProcessor value) lead = value;
                    if (active[1] instanceof TahoeAudioProcessor value) follow = value;
                }
            }
        }
        if (lead != null) out = lead.dspActiveFrames();
        if (follow != null) in = follow.dspActiveFrames();
        for (TahoeAudioProcessor processor : new TahoeAudioProcessor[]{lead, follow}) {
            if (processor == null) continue;
            min = Double.isNaN(min) ? processor.appliedRateMin()
                    : Math.min(min, processor.appliedRateMin());
            max = Double.isNaN(max) ? processor.appliedRateMax()
                    : Math.max(max, processor.appliedRateMax());
            changes += processor.rateChanges();
            stretchedIn += processor.stretchedIn();
            stretchedOut += processor.stretchedOut();
        }
        emit("tahoe-summary-lanes lead=" + (lead == null ? "null" : lead.serial())
                + " follow=" + (follow == null ? "null" : follow.serial())
                + " out=" + out + " in=" + in);
        return new LaneTotals(out, in, min, max, changes, stretchedIn, stretchedOut);
    }

    private boolean freezePlan(PlacementRequest placement, TahoePolicySelector.Algorithm algorithm,
                               int style, TahoeTransitionPlan plan) {
        if (placement == null) return false;
        String name = algorithm.name();
        synchronized (latestPlacements) {
            // A late occurrence must not replace a still-valid Smart/Beat plan
            // with the no-transition fallback. The candidate/recipe window was
            // computed for the song pair; if its end is still ahead of the late
            // request, keeping it is the only way the transition can happen.
            if (frozenPlan != null && activePlanPlacement != null && activePlanPlacement != placement
                    && sameFrozenPair(placement)
                    && (frozenPlan.algorithm() == TahoePolicySelector.Algorithm.SMART
                        || frozenPlan.algorithm() == TahoePolicySelector.Algorithm.BEAT_MATCHED)
                    && (algorithm == TahoePolicySelector.Algorithm.DEAD_AIR
                        || algorithm == TahoePolicySelector.Algorithm.FALLBACK)
                    && frozenPlan.regions().outgoingEnd() > placement.outgoingUs() / 1_000_000.0) {
                emit("tahoe-plan-kept request=" + placement.sequence() + " existing=" + activePlanAlgorithm
                        + " existingRequest=" + activePlanPlacement.sequence()
                        + " rejected=" + name + " reason=window-still-valid");
                return false;
            }
            if (activePlanPlacement != placement || activePlanAlgorithm == null) {
                activePlanPlacement = placement;
                activePlanAlgorithm = name;
                frozenPlan = plan;
                emit("tahoe-plan request=" + placement.sequence() + " state=frozen "
                        + (plan == null ? "algorithm=" + name + " style=" + style : plan.describe()));
                emit("tahoe-decision-summary request=" + placement.sequence()
                        + " decision=" + name + " style=" + style
                        + " " + analysisSummary(placement));
                publishNativeWindow(placement, plan, name);
                preArmOutgoingLane(placement, plan);
                return true;
            }
            if (name.equals(activePlanAlgorithm) && sameFrozenWindow(frozenPlan, plan)) return true;
            boolean armed;
            synchronized (armedTransitions) {
                armed = armedTransitions.get(placement.control()) == placement.followHolder();
            }
            if (armed) {
                emit("tahoe-plan-ignored request=" + placement.sequence() + " algorithm=" + name
                        + " style=" + style + " frozen=" + activePlanAlgorithm + " reason=armed");
                return false;
            }
            emit("tahoe-plan-replaced request=" + placement.sequence() + " from=" + activePlanAlgorithm
                    + " to=" + name + " style=" + style);
            emit("tahoe-plan request=" + placement.sequence() + " state=replaced "
                    + (plan == null ? "algorithm=" + name + " style=" + style : plan.describe()));
            activePlanAlgorithm = name;
            frozenPlan = plan;
            if (algorithm == TahoePolicySelector.Algorithm.SMART) {
                // Replacing the pending Beat plan: its executor artifacts must
                // not survive into the Smart execution.
                beatMatchedPlan = null;
                sampledBeatMatchedPlan = null;
            }
            publishNativeWindow(placement, plan, name);
            preArmOutgoingLane(placement, plan);
            return true;
        }
    }

    private static boolean sameFrozenWindow(TahoeTransitionPlan a, TahoeTransitionPlan b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.style() == b.style()
                && a.lead() == b.lead()
                && a.follow() == b.follow()
                && java.util.Objects.equals(a.dspRecipe27(), b.dspRecipe27())
                && Math.abs(a.regions().outgoingStart() - b.regions().outgoingStart()) <= 1e-3
                && Math.abs(a.regions().outgoingEnd() - b.regions().outgoingEnd()) <= 1e-3
                && Math.abs(a.regions().incomingStart() - b.regions().incomingStart()) <= 1e-3
                && Math.abs(a.regions().incomingEnd() - b.regions().incomingEnd()) <= 1e-3;
    }

    /** Execution gate: a runtime beat plan may only run when the frozen
     *  contract for this occurrence names the same windows. A missing or stale
     *  contract falls back to no transition, never to the host's own engine. */
    private boolean executionPlanAllowed(TahoeBeatMatchedPlan target) {
        if (target == null) return false;
        TahoeTransitionPlan frozen = frozenPlan;
        if (frozen == null) {
            emit("tahoe-execution-blocked reason=no-frozen-plan style=" + target.style());
            return false;
        }
        if (frozen.style() != target.style() || frozen.lead() != target.lead()
                || frozen.follow() != target.follow()) {
            emit("tahoe-execution-blocked reason=plan-mismatch frozenStyle=" + frozen.style()
                    + " runtimeStyle=" + target.style());
            return false;
        }
        if (Math.abs(frozen.regions().outgoingStart() * 1_000_000 - target.leadStartUs()) > 2000
                || Math.abs(frozen.regions().incomingStart() * 1_000_000 - target.followStartUs()) > 2000
                || Math.abs(frozen.regions().incomingEnd() * 1_000_000 - target.followEndUs()) > 2000) {
            emit("tahoe-execution-blocked reason=plan-mismatch frozenStyle=" + frozen.style()
                    + " runtimeStyle=" + target.style());
            return false;
        }
        return true;
    }

    /** Evaluates the publication gate after one provider update. While the Beat
     *  provider has not concluded, a Smart result is held instead of published,
     *  so one pair never produces a Smart plan and then a Beat plan. The held
     *  result is not recorded by the gate, so the Beat update can publish it. */
    private TahoePolicyPublication.Decision<PolicyPayload> evaluateDecision(
            PolicySession session, TahoePolicyPublication<PolicyPayload> publication,
            PlacementRequest placement, TahoePolicyLedger.Snapshot<PolicyPayload> snapshot) {
        if (publication == null)
            return new TahoePolicyPublication.Decision<>(TahoePolicyPublication.State.STALE,
                    snapshot == null ? -1 : snapshot.revision(), null, null);
        if (shouldDeferSmart(session, snapshot)) {
            emit("tahoe-plan-deferred request=" + placement.sequence()
                    + " algorithm=SMART style=" + snapshot.result().candidate().styleId()
                    + " reason=beat-pending");
            return new TahoePolicyPublication.Decision<>(TahoePolicyPublication.State.WAIT,
                    snapshot.revision(), TahoePolicySelector.Algorithm.SMART, null);
        }
        return publication.evaluate(placement, snapshot);
    }

    private static boolean shouldDeferSmart(PolicySession session,
                                            TahoePolicyLedger.Snapshot<PolicyPayload> snapshot) {
        if (!(FallbackPlaybackFixture.ALL_STYLES && session != null && !session.beatConcluded
                && Boolean.TRUE.equals(session.leadStructure)
                && Boolean.TRUE.equals(session.followStructure)
                && snapshot != null && snapshot.result() != null
                && snapshot.result().status() == TahoePolicySelector.Status.SELECTED
                && snapshot.result().algorithm() == TahoePolicySelector.Algorithm.SMART))
            return false;
        // Only hold Smart while Beat can still win. A null proposalReady means
        // the Beat provider has not answered for this occurrence yet; .239
        // published Smart 44 24 ms before the Beat 8 proposal and lost it.
        return session.beatAdmission == TahoePolicySelector.Admission.ELIGIBLE
                && (!session.beatConcluded || session.beatProposalReady == null);
    }

    /** macOS freezes one Transition per song pair. A later placement for the
     *  same pair is only a timing probe; it must not run a new algorithm
     *  selection or replace the frozen plan. */
    private boolean sameFrozenPair(PlacementRequest placement) {
        PlacementRequest active = activePlanPlacement;
        TahoeTransitionPlan plan = frozenPlan;
        if (active == null || plan == null || placement == null) return false;
        if (plan.algorithm() != TahoePolicySelector.Algorithm.SMART
                && plan.algorithm() != TahoePolicySelector.Algorithm.BEAT_MATCHED) return false;
        if (active.control() != placement.control()
                || active.leadItem() != placement.leadItem()
                || active.followItem() != placement.followItem()) return false;
        return plan.regions().outgoingEnd() > placement.outgoingUs() / 1_000_000.0;
    }

    private boolean queryCrossFadeInProgress(PlacementRequest placement) {
        if (NATIVE_IS_CROSSFADE_IN_PROGRESS == null || placement == null || placement.control() == null) {
            return false;
        }
        // Never invoke synchronized PlayerAudioFadeControl methods while holding
        // latestPlacements (ExoPlayer acquires control -> latestPlacements).
        if (Thread.holdsLock(latestPlacements)) {
            emit("tahoe-crossfade-state-unavailable request=" + placement.sequence()
                    + " reason=lock-order-guard");
            return false;
        }
        try {
            return (Boolean) NATIVE_IS_CROSSFADE_IN_PROGRESS.invoke(placement.control());
        } catch (ReflectiveOperationException | RuntimeException failure) {
            emit("tahoe-crossfade-state-unavailable request=" + placement.sequence()
                    + " reason=" + failure.getClass().getSimpleName());
            return false;
        }
    }

    /** A Beat proposal that arrives while Smart is still only preparing must be
     *  allowed through the pair-frozen guard. Once Smart is admitted the plan is
     *  immutable until the host retires it. */
    private boolean mayReplaceFrozenPlan(TahoePolicyPublication.Decision<PolicyPayload> decision,
                                         PlacementRequest placement,
                                         boolean crossFadeInProgress) {
        TahoeTransitionPlan plan = frozenPlan;
        PlacementRequest active = activePlanPlacement;
        if (plan == null || active == null || decision == null) return false;
        boolean admitted = admittedPairs.contains(pairKey(id(active.leadItem()), id(active.followItem())));
        return TahoePolicyReplacement.mayReplaceFrozen(
                plan.algorithm(), decision.algorithm(), admitted, crossFadeInProgress);
    }

    private void applyPolicyDecision(TahoePolicyPublication.Decision<PolicyPayload> decision,
                                     PlacementRequest placement,
                                     boolean crossFadeInProgress) {
        if (decision.state() == TahoePolicyPublication.State.EMPTY) {
            if (!sameFrozenPair(placement)) {
                clearNativeWindowInHost(placement.control());
                beatMatchedPlan = null;
                sampledBeatMatchedPlan = null;
            }
            if (policyEmptyPublication != placement) {
                policyEmptyPublication = placement;
                emit("tahoe-no-transition request=" + placement.sequence()
                        + " reason=all-ineligible");
                emit("tahoe-decision-summary request=" + placement.sequence()
                        + " decision=NONE reason=all-ineligible " + analysisSummary(placement));
            }
            return;
        }
        if (decision.state() == TahoePolicyPublication.State.PUBLISH && sameFrozenPair(placement)
                && !mayReplaceFrozenPlan(decision, placement, crossFadeInProgress)) {
            emit("tahoe-decision-reused request=" + placement.sequence()
                    + " frozenRequest=" + activePlanPlacement.sequence()
                    + " frozen=" + activePlanAlgorithm
                    + " late=" + decision.algorithm()
                    + (decision.candidate() == null ? "" : " style=" + decision.candidate().styleId())
                    + " reason=pair-frozen mode=diagnostic-only");
            return;
        }
        var mappedOut = new TahoeSpatialTiming.MappedRegions[1];
        if (decision.state() == TahoePolicyPublication.State.PUBLISH && decision.candidate() != null) {
            policyEmptyPublication = null;
            var plan = buildPlan(placement, decision.algorithm(), decision.candidate(), mappedOut);
            if (plan == null) {
                var session = allStylePolicies.get(placement.control());
                if (session != null && session.placement() == placement) {
                    session.ledger().admit(placement, decision.algorithm(),
                            TahoePolicySelector.Admission.INELIGIBLE);
                    var nextSnapshot = policySnapshot(session);
                    var nextPub = allStylePublications.get(placement.control());
                    var nextDecision = evaluateDecision(session, nextPub, placement, nextSnapshot);
                    if (nextDecision != null && nextDecision.algorithm() != decision.algorithm()) {
                        applyPolicyDecision(nextDecision, placement, crossFadeInProgress);
                    }
                }
                return;
            }
            if (!freezePlan(placement, decision.algorithm(), decision.candidate().styleId(), plan)) return;
            claimPlacementExecution(placement, decision.algorithm());
        } else if (decision.state() == TahoePolicyPublication.State.PUBLISH) {
            claimPlacementExecution(placement, decision.algorithm());
        }
        if (decision.state() == TahoePolicyPublication.State.PUBLISH
                && decision.algorithm() == TahoePolicySelector.Algorithm.BEAT_MATCHED
                && decision.candidate() != null
                && decision.candidate().payload() instanceof BeatPolicyPayload beat) {
            var mapped = mappedOut[0];
            TahoeBeatMatchedPlan alignedBeat = mapped == null ? beat.plan() : beat.plan().withSpatialAlignment(mapped);
            beatMatchedPlan = alignedBeat;
            policyBeatPublication = placement;
            emit("tahoe-policy-executor request=" + placement.sequence()
                    + " algorithm=BEAT_MATCHED style=" + alignedBeat.style()
                    + " executor=shared-beat-plan");
            emit("tahoe-beat-clock " + TahoeBeatClock.describe(alignedBeat));
            emitBeatTimelines(placement, alignedBeat);
        }
        if (decision.state() == TahoePolicyPublication.State.PUBLISH
                && decision.algorithm() == TahoePolicySelector.Algorithm.SMART
                && decision.candidate() != null) {
            // Hand the selected Smart payload to the existing Smart request slot
            // so the legacy Smart executor consumes the same style/regions.
            boolean bound = false;
            if (decision.candidate().payload() instanceof SmartPolicyPayload smart) {
                var frozen = frozenPlan;
                var alignedRegions = (frozen != null && frozen.algorithm() == TahoePolicySelector.Algorithm.SMART
                        && frozen.lead() == smart.lead() && frozen.follow() == smart.follow())
                        ? new TahoeSmartCrossFade.StylingRegions(
                                frozen.regions().outgoingStart(), frozen.regions().outgoingEnd(),
                                frozen.regions().incomingStart(), frozen.regions().incomingEnd())
                        : smart.regions();
                synchronized (smartRequests) {
                    var prior = smartRequests.get(placement.control());
                    if (prior != null && prior.lead() == smart.lead()
                            && prior.follow() == smart.follow()) {
                        var next = prior.withCandidate(decision.candidate().styleId(), alignedRegions);
                        if (next.candidate() != null) {
                            smartRequests.put(placement.control(), next);
                            bound = true;
                        }
                    }
                }
            }
            policyBeatPublication = placement;
            emit("tahoe-policy-executor request=" + placement.sequence()
                    + " algorithm=SMART style=" + decision.candidate().styleId()
                    + (bound ? " executor=legacy-smart"
                             : " executor=legacy-smart-unbound reason=placement-or-duration"));
        }
        if (decision.state() == TahoePolicyPublication.State.PUBLISH
                && decision.algorithm() == TahoePolicySelector.Algorithm.FALLBACK
                && decision.candidate() != null
                && decision.candidate().payload() instanceof FallbackPolicyPayload fallback) {
            policyBeatPublication = placement;
            emit("tahoe-policy-executor request=" + placement.sequence()
                    + " algorithm=FALLBACK style=" + decision.candidate().styleId()
                    + " executor=native-window-fallback regions=" + fallback.regions());
        }
        if (decision.state() == TahoePolicyPublication.State.PUBLISH
                && decision.algorithm() == TahoePolicySelector.Algorithm.DEAD_AIR
                && decision.candidate() != null
                && decision.candidate().payload() instanceof DeadAirPolicyPayload deadAir) {
            var plan = TahoeTransitionPlans.deadAir(
                    deadAir.lead(), deadAir.follow(), deadAir.regions());
            if (plan != null) {
                var mapped = mappedOut[0];
                beatMatchedPlan = mapped == null ? plan : plan.withSpatialAlignment(mapped);
                policyBeatPublication = placement;
                emit("tahoe-policy-executor request=" + placement.sequence()
                        + " algorithm=DEAD_AIR style=0 executor=native-window-dead-air"
                        + " regions=" + deadAir.regions());
            } else {
                emit("tahoe-policy-executor request=" + placement.sequence()
                        + " algorithm=DEAD_AIR style=0 executor=unbound-nonlinear-gain");
            }
        }
    }

    private TahoePolicyLedger.Snapshot<PolicyPayload> policySnapshot(PolicySession session) {
        if (settings != null && settings.isCore27()) {
            var p = session.placement();
            double outSec = 0.0;
            double inSec = 0.0;
            if (p != null) {
                String leadStoreId = null, followStoreId = null;
                try { leadStoreId = reflectString(p.leadItem(), "getSubscriptionStoreId"); } catch (ReflectiveOperationException ignored) {}
                try { followStoreId = reflectString(p.followItem(), "getSubscriptionStoreId"); } catch (ReflectiveOperationException ignored) {}
                Long leadCatMs = catalogDuration(id(p.leadItem()), leadStoreId);
                Long followCatMs = catalogDuration(id(p.followItem()), followStoreId);
                outSec = (leadCatMs != null && leadCatMs > 0L) ? (leadCatMs / 1000.0)
                        : (p.assetDurationUs() != null ? p.assetDurationUs() / 1_000_000.0 : 0.0);
                inSec = (followCatMs != null && followCatMs > 0L) ? (followCatMs / 1000.0)
                        : (p.incomingAssetDurationUs() != null ? p.incomingAssetDurationUs() / 1_000_000.0 : 0.0);
            }
            return session.ledger().snapshotCore27(TahoePlanner27.pairSelectorSeed(outSec, inSec));
        }
        return session.ledger().snapshot();
    }

    private void reconsiderPolicyLateInput(PlacementRequest placement) {
        if (!FallbackPlaybackFixture.ALL_STYLES || placement == null) return;
        boolean crossFadeInProgress = queryCrossFadeInProgress(placement);
        synchronized (latestPlacements) {
            var session = allStylePolicies.get(placement.control());
            if (!isCurrentPlacement(placement) || session == null || session.placement() != placement) return;
            refreshPolicyPrerequisites(session);
            boolean core27 = settings != null && settings.isCore27();
            var snapshot = policySnapshot(session);
            var publication = allStylePublications.get(placement.control());
            var decision = evaluateDecision(session, publication, placement, snapshot);
            applyPolicyDecision(decision, placement, crossFadeInProgress);
            var algorithm = snapshot.result().algorithm() == null
                    ? TahoePolicySelector.Algorithm.BEAT_MATCHED : snapshot.result().algorithm();
            var provider = snapshot.providers().get(algorithm);
            emit("tahoe-policy-snapshot request=" + placement.sequence() + " revision=" + snapshot.revision()
                    + " inputAlgorithm=LATE_INPUT complete=" + provider.complete()
                    + " rawCandidates=-1 candidates=" + provider.candidates().size()
                    + " placementFilter=outgoing-after-incoming-inSong"
                    + " status=" + snapshot.result().status() + " waitingAlgorithm=" + snapshot.result().algorithm()
                    + " admission=" + provider.admission()
                    + " placementTag=" + session.request.placementTag()
                    + " requestedMaximum=" + session.request.maximumComplexity() + " maximumSource=module-full-complexity"
                    + " afterRequestValid=" + session.request.validAfterRequest()
                    + " analysisPrerequisites=" + session.analysis(algorithm)
                    + " beatPreference=" + session.beatSpecific()
                    + " genre=" + session.genre(algorithm, core27)
                    + " genreStatus=" + session.leadGenreStatus + "/" + session.followGenreStatus
                    + " otherQualification=unresolved publication=diagnostic");
        }
    }

    private void publishPolicyCandidates(PlacementRequest placement, TahoePolicySelector.Algorithm algorithm,
            boolean complete, List<TahoePolicySelector.Candidate<PolicyPayload>> candidates) {
        if (!FallbackPlaybackFixture.ALL_STYLES || placement == null) return;
        boolean crossFadeInProgress = queryCrossFadeInProgress(placement);
        synchronized (latestPlacements) {
            var session = allStylePolicies.get(placement.control());
            if (!isCurrentPlacement(placement) || session == null || session.placement() != placement) {
                emit("tahoe-policy-input-discarded request=" + placement.sequence() + " algorithm=" + algorithm
                        + " reason=stale-placement");
                return;
            }
            refreshPolicyPrerequisites(session);
            int rawCount = candidates.size();
            if (algorithm != TahoePolicySelector.Algorithm.BEAT_MATCHED) {
                var accepted = new ArrayList<TahoePolicySelector.Candidate<PolicyPayload>>();
                for (var candidate : candidates) {
                    double start, end, incomingEnd;
                    var payload = candidate.payload();
                    if (payload instanceof SmartPolicyPayload smart) {
                        start = smart.regions().outgoingStart(); end = smart.regions().outgoingEnd();
                        incomingEnd = smart.regions().incomingEnd();
                    } else if (payload instanceof DeadAirPolicyPayload deadAir) {
                        start = deadAir.regions().leadStart(); end = deadAir.regions().leadEnd();
                        incomingEnd = deadAir.regions().followEnd();
                    } else if (payload instanceof FallbackPolicyPayload fallback) {
                        start = fallback.regions().leadStart(); end = fallback.regions().leadEnd();
                        incomingEnd = fallback.regions().followEnd();
                    } else throw new IllegalArgumentException("Unexpected policy payload");
                    var after = session.request.candidateBounds(start, end, incomingEnd);
                    if (after == TahoePolicySelector.Admission.ELIGIBLE) accepted.add(candidate);
                    else if (after == TahoePolicySelector.Admission.UNKNOWN) complete = false;
                }
                candidates = accepted;
            }
            // Beat was filtered per prepared pair before ranking; filtering only
            // its winning plan here would incorrectly discard valid runners-up.
            session.ledger().candidates(placement, algorithm, complete, candidates);
            boolean core27 = settings != null && settings.isCore27();
            var snapshot = policySnapshot(session);
            var publication = allStylePublications.get(placement.control());
            var decision = evaluateDecision(session, publication, placement, snapshot);
            emit("tahoe-policy-publication request=" + placement.sequence() + " revision=" + decision.revision()
                    + " state=" + decision.state() + " algorithm=" + decision.algorithm()
                    + " style=" + (decision.candidate() == null ? "-" : decision.candidate().styleId())
                    + " score=" + (decision.candidate() == null ? "-" : decision.candidate().score())
                    + " publication=decision-only executor=legacy-style8-or-smart");
            applyPolicyDecision(decision, placement, crossFadeInProgress);
            emit("tahoe-policy-snapshot request=" + placement.sequence() + " revision=" + snapshot.revision()
                    + " inputAlgorithm=" + algorithm + " complete=" + complete + " rawCandidates=" + rawCount
                    + " candidates=" + candidates.size() + " placementFilter=outgoing-after-incoming-inSong"
                    + " status=" + snapshot.result().status() + " waitingAlgorithm=" + snapshot.result().algorithm()
                    + " admission=" + snapshot.providers().get(algorithm).admission()
                    + " placementTag=" + session.request.placementTag()
                    + " requestedMaximum=" + session.request.maximumComplexity() + " maximumSource=module-full-complexity"
                    + " afterRequestValid=" + session.request.validAfterRequest()
                    + " analysisPrerequisites=" + session.analysis(algorithm)
                    + " beatPreference=" + session.beatSpecific()
                    + " genre=" + session.genre(algorithm, core27)
                    + " genreStatus=" + session.leadGenreStatus + "/" + session.followGenreStatus
                    + " otherQualification=unresolved publication=diagnostic");
        }
    }

    private record FilterClockPreview(java.lang.ref.WeakReference<Object> controller,
                                      TahoeBeatMatchedPlan target, AudioTrack track,
                                      int routeId, long originUs, TransitionFilter filter) {
        boolean matches(TahoeBeatMatchedPlan candidate, AudioTrack currentTrack) {
            if (target != candidate || track != currentTrack) return false;
            var route = track.getRoutedDevice();
            return route != null && route.getId() == routeId;
        }
    }
    private TahoeBeatMatchedPlan sampledBeatMatchedPlan;
    private record EntranceSeek(Object holder, long songStartUs, long rendererStartUs, long originNs) {}
    private EntranceSeek pendingEntranceSeek;
    private volatile EntranceSeek appliedEntranceSeek;
    private record IncomingPreroll(long songStartUs, long startUs, long rendererOffsetUs) {}
    private final java.util.Map<Object, IncomingPreroll> incomingPrerolls =
            java.util.Collections.synchronizedMap(new WeakHashMap<>());
    private long smartPcmToastRequest = -1;
    private volatile boolean active;
    private static volatile long lastSmartIdleMs;
    private static volatile long lastBufferPathLogMs;
    private static volatile long lastCrossFadeGateMs;
    /** One readable line per decision/execution event, so the three timelines
     *  (local decision, module decision, actual result) can be compared at once. */
    private static void timeline(String kind, long request, double t, int lane, String text) {
        emit("tahoe-timeline request=" + request + " kind=" + kind
                + " t=" + String.format(Locale.ROOT, "%.3f", t)
                + " lane=" + lane + " " + text);
    }
    private static String fmt(double value) {
        return Double.isFinite(value) ? String.format(Locale.ROOT, "%.3f", value) : "?";
    }
    /** Request id the runtime events belong to (set when a decision is published). */
    private volatile long timelineRequest = -1;
    private volatile long lastMappedTimelineNs = Long.MIN_VALUE;

    /** Installs the A1 position correction at the renderer's public clock exit.
     *  Every consumer (UI, lyrics, MediaSession, statistics, cast) reads this
     *  same value, so one hook covers them all. */
    private void installPositionCorrectionProbe(ClassLoader loader) {
        try {
            Class<?> renderer = Class.forName(TARGET + ".playback.renderer.SVAudioRendererV2",
                    false, loader);
            hook(exact(renderer, "getPositionUs", long.class))
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        return result instanceof Long value
                                ? correctPosition(chain.getThisObject(), value) : result;
                    });
            emit("tahoe-position-correction-ready");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            emit("tahoe-position-correction-disabled reason=" + failure.getClass().getSimpleName());
        }
    }

    /** A1 position correction: the host still owns the clock, but its renderer
     *  position counts output frames. During a stretched lane, map those frames
     *  back to song seconds so UI/lyrics/statistics read the audible position. */
    private long correctPosition(Object renderer, long rendererUs) {
        // Phase 2: the host renderer position is authoritative.
        return rendererUs;
    }

    /** Selects the lane by its planned output window. Outgoing and incoming
     *  windows are on different song ranges, so one renderer position belongs
     *  to exactly one lane. Outside both, the host value is already song time. */
    private static int laneFor(TahoeTransitionPlan plan, double output) {
        double outgoingStart = plan.regions().outgoingStart();
        double outgoingEnd = plan.outgoingOutputEnd(outgoingStart);
        if (output >= outgoingStart && output < outgoingEnd) return 0;
        double incomingStart = plan.regions().incomingStart();
        double incomingEnd = plan.incomingOutputEnd(incomingStart);
        if (output >= incomingStart && output < incomingEnd) return 1;
        return -1;
    }

    private void sampleMappedTimeline(TahoeTransitionPlan plan, int lane, double output,
                                      double song, double rate) {
        long now = System.nanoTime();
        long previous = lastMappedTimelineNs;
        if (previous != Long.MIN_VALUE && now - previous < 1_000_000_000L) return;
        lastMappedTimelineNs = now;
        long request = activePlanPlacement == null ? -1 : activePlanPlacement.sequence();
        timeline("U", request, output, lane, "song=" + fmt(song)
                + " rate=" + fmt(rate) + " algorithm=" + plan.algorithm()
                + " source=host-clock mapped=true");
    }
    private void emitCrossFadeGate(String reason, String fields) {
        long nowMs = android.os.SystemClock.elapsedRealtime();
        if (nowMs - lastCrossFadeGateMs < 1000) return;
        lastCrossFadeGateMs = nowMs;
        emit("tahoe-smart-crossfade-gate reason=" + reason + " " + fields);
    }
    private static volatile long lastRateMismatchMs;
    private static void emitCrossFadeRateMismatch(int sink, int inputHz, int trackHz) {
        long nowMs = android.os.SystemClock.elapsedRealtime();
        if (nowMs - lastRateMismatchMs < 2000) return;
        lastRateMismatchMs = nowMs;
        emit("tahoe-smart-rate-mismatch sink=" + sink + " inputHz=" + inputHz
                + " trackHz=" + trackHz + " ratio=" + ((double) inputHz / Math.max(1, trackHz)));
    }
    /** Written frames come from AudioTrack.getWrittenFrames() at the output rate;
     *  PCM timeline math needs frames at the sink input rate. */
    private static long inputFrames(AudioTrack track, int inputRate, long writtenFrames) {
        int outputRate = track == null ? 0 : track.getSampleRate();
        if (outputRate <= 0 || inputRate <= 0 || outputRate == inputRate) return writtenFrames;
        return Math.round(writtenFrames * (double) inputRate / outputRate);
    }
    private String durationStatus = "pending";
    private String queueSourceStatus = "pending";
    private TahoeDuration tahoeDuration;
    private Application application;
    private volatile ModuleSettings.Snapshot settings;
    private volatile boolean nativeCrossFadeEnabled = true;
    private volatile boolean hiResLosslessEnabled = false;
    private volatile boolean dolbyAtmosEnabled = false;
    private volatile long lastSmartTailGateLogNs = 0L;

    private boolean isAutoMixEffectivelyEnabled(ModuleSettings.Snapshot snap) {
        if (hiResLosslessEnabled) return false;
        return snap == null || snap.autoMix();
    }

    private static int querySystemMixRate(android.content.Context context) {
        if (context != null) {
            try {
                var manager = (android.media.AudioManager) context.getSystemService(
                        android.content.Context.AUDIO_SERVICE);
                if (manager != null) {
                    String prop = manager.getProperty(android.media.AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE);
                    if (prop != null && !prop.isEmpty()) {
                        int parsed = Integer.parseInt(prop.trim());
                        if (parsed >= 8_000 && parsed <= 192_000) return parsed;
                    }
                }
            } catch (RuntimeException ignored) {}
        }
        return 48_000;
    }

    private final TahoeExclusiveOutput exclusiveOutput = new TahoeExclusiveOutput(TransitionDiagnostics::emit);
    private volatile java.lang.ref.WeakReference<android.app.Activity> resumedHostActivityRef;
    private static final ThreadLocal<Boolean> INTERNAL_VOLUME_STREAM_CALL =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    private void syncHostActivityVolumeControlStream() {
        var ref = resumedHostActivityRef;
        android.app.Activity activity = ref != null ? ref.get() : null;
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        int desired = exclusiveOutput.shouldUseRemoteVolumeBar()
                ? android.media.AudioManager.USE_DEFAULT_STREAM_TYPE
                : android.media.AudioManager.STREAM_MUSIC;
        Runnable apply = () -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            INTERNAL_VOLUME_STREAM_CALL.set(Boolean.TRUE);
            try {
                if (activity.getVolumeControlStream() != desired) {
                    activity.setVolumeControlStream(desired);
                }
            } catch (Throwable ignored) {
            } finally {
                INTERNAL_VOLUME_STREAM_CALL.remove();
            }
        };
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            apply.run();
        } else {
            activity.runOnUiThread(apply);
        }
    }

    private void applyHqResamplePolicy(android.content.Context context, ModuleSettings.Snapshot snap) {
        if (snap == null) return;
        exclusiveOutput.attach(context);
        exclusiveOutput.setPolicy(snap.exclusive(), snap.outputBits(), snap.exclusiveVolMode(),
                snap.exclusiveUltrasonicKeepAlive());
        syncHostActivityVolumeControlStream();
        boolean effectiveAutoMix = isAutoMixEffectivelyEnabled(snap);
        boolean hqLockedByTransition = snap.exclusive() && (effectiveAutoMix || nativeCrossFadeEnabled);
        boolean effectiveHq = snap.hqResample() || hqLockedByTransition;
        int sysRate = querySystemMixRate(context);
        int targetRate = snap.resolveHqTargetRate(sysRate, effectiveAutoMix);
        int engine = TahoeResampler.parseEngine(snap.resampleEngine());
        TahoeAudioProcessor.setHqResamplePolicy(effectiveHq, engine, targetRate, snap.outputBits());
        emit("tahoe-hq-policy enabled=" + effectiveHq
                + " engine=" + TahoeResampler.engineName(engine)
                + " targetRate=" + targetRate
                + " presetRate=" + ModuleSettings.rateName(snap.presetRate())
                + " systemMixRate=" + sysRate
                + " bits=" + snap.outputBits()
                + " exclusive=" + snap.exclusive()
                + " nativeCrossFade=" + nativeCrossFadeEnabled
                + " hiResLossless=" + hiResLosslessEnabled);
    }

    private static final class SinkStats {
        long lastMs;
        long units;
    }

    private record Probe(Method method, Hooker observer) {}
    private record PendingCandidatePair(int lead, int follow, String leadStoreId, String followStoreId,
                                        List<TahoeVocalInterval> vocals, Float[] loudness, Float[] leadLoudness,
                                        List<TahoeVocalInterval> leadVocals,
                                        TahoeMusicalInput leadMusic, TahoeMusicalInput followMusic,
                                        String leadAnalysisId, String followAnalysisId,
                                        PlacementRequest placement, boolean retryLoudness) {}

    private static final class GainClockTrace {
        final Object outgoing;
        final Object incoming;
        final Object outgoingSink;
        final Object incomingSink;
        final Object outgoingRenderer;
        final Object incomingRenderer;
        final TahoeBeatMatchedPlan target;
        int boundaries;
        final double[] previousTransition = {Double.NaN, Double.NaN};
        long outgoingPlayoutUs = Long.MIN_VALUE;
        long playoutOriginUs = Long.MIN_VALUE;
        long firstIncomingSongUs = Long.MIN_VALUE;
        long lastPhaseSampleUs = Long.MIN_VALUE;
        long startupPhaseStartNs;
        long lastStartupPhaseNs;
        long releaseNs;
        boolean startupMeasured;
        boolean startupCalibrated;
        boolean sharedOutputWindowReported;
        FirstPcmPreview firstPcmPreview;
        boolean previewMixReported;
        final AudioTimestamp outputTimestamp = new AudioTimestamp();
        final TahoeDuration.StyleEightGain outgoingGain;
        final TahoeDuration.StyleEightGain incomingGain;
        AudioTrack frameGainTrack;
        boolean tailFramesReported;
        TransitionFilter outgoingFilter;
        FilterClockPreview filterPreview;
        final TransitionFilter incomingFilter;

        GainClockTrace(Object outgoing, Object incoming, Object outgoingSink, Object incomingSink,
                       Object outgoingRenderer, Object incomingRenderer, TahoeBeatMatchedPlan target,
                       FilterClockPreview filterPreview) {
            this.outgoing = outgoing;
            this.incoming = incoming;
            this.outgoingSink = outgoingSink;
            this.incomingSink = incomingSink;
            this.outgoingRenderer = outgoingRenderer;
            this.incomingRenderer = incomingRenderer;
            this.target = target;
            this.filterPreview = filterPreview;
            outgoingGain = target.gains().stream().filter(gain -> gain.lane() == 0
                    && gain.atTransitionTime(gain.start()) == 1f && gain.atTransitionTime(gain.end()) == 0f)
                    .findFirst().orElse(null);
            incomingGain = target.gains().stream().filter(gain -> gain.lane() == 1).findFirst().orElse(null);
            outgoingFilter = filterPreview == null
                    ? new TransitionFilter(target.outgoing(), target.effects(), false) : filterPreview.filter();
            incomingFilter = new TransitionFilter(target.incoming(), target.effects(), true);
        }
    }

    private record PcmInputFormat(int sampleRate, int channels, int trimStartFrames, int trimEndFrames) {}

    private record FirstPcmPreview(int bytes, long rawChecksum, long filteredChecksum) {}

    private record DeferredPcmBlock(ByteBuffer data, long presentationUs) {}

    private static final class DeferredIncomingPcm {
        static final int MAX_BLOCKS = 6;
        final java.util.ArrayDeque<DeferredPcmBlock> blocks = new java.util.ArrayDeque<>();
        final long presentationUs;
        final PcmInputFormat format;
        final int trimStart;
        final int trimEnd;
        boolean previewAttempted;
        TahoePcmProcessor processor;
        TransitionFilter filter;
        DeferredPcmBlock lastPrepared;

        DeferredIncomingPcm(ByteBuffer source, long presentationUs, PcmInputFormat format, int trimStart, int trimEnd) {
            this.presentationUs = presentationUs;
            this.format = format;
            this.trimStart = trimStart;
            this.trimEnd = trimEnd;
            add(source, presentationUs);
        }

        DeferredPcmBlock add(ByteBuffer source, long presentationUs) {
            var data = ByteBuffer.allocateDirect(source.remaining()).order(ByteOrder.nativeOrder());
            data.put(source.duplicate()).flip();
            var block = new DeferredPcmBlock(data, presentationUs);
            blocks.addLast(block);
            return block;
        }
    }



    private static double pcmDbfs(ByteBuffer pcm, int offset, int samples, int sampleBytes) {
        double squares = 0;
        for (int i = 0; i < samples; i++) {
            int index = offset + i * sampleBytes;
            float value = sampleBytes == 2 ? pcm.getShort(index) / 32768.0f : pcm.getFloat(index);
            squares += (double) value * value;
        }
        return 10.0 * Math.log10(squares / samples);
    }

    /** Filters accept integer 16-bit and float PCM at any supported rate. */
    private static boolean filterEncodingSupported(int encoding, int rate, int channels) {
        return FilterAdmission.supported(encoding, rate, channels);
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        INSTANCE = this;
        log(Log.INFO, TAG, "tahoe-framework-log module=" + param.getProcessName()
                + " api=" + getApiVersion() + " framework=" + getFrameworkName()
                + " " + getFrameworkVersion());
        Log.e(TAG, "tahoe-probe-loaded-e process=" + param.getProcessName());
        Log.i(TAG, "tahoe-module-loaded process=" + param.getProcessName()
                + " system=" + param.isSystemServer());
    }

    private static volatile TransitionDiagnostics INSTANCE;

    @Override
    public void onPackageReady(PackageReadyParam param) {
        log(Log.INFO, TAG, "tahoe-framework-package pkg=" + param.getPackageName()
                + " first=" + param.isFirstPackage());
        Log.e(TAG, "tahoe-probe-package-e pkg=" + param.getPackageName()
                + " first=" + param.isFirstPackage());
        Log.i(TAG, "tahoe-package-ready pkg=" + param.getPackageName()
                + " process=" + param.getApplicationInfo().processName
                + " first=" + param.isFirstPackage());
        if (!TARGET.equals(param.getPackageName()) || !param.isFirstPackage()
                || !TARGET.equals(param.getApplicationInfo().processName)) {
            return;
        }
        try {
            ClassLoader loader = param.getClassLoader();
            Class<?> application = Class.forName(TARGET + ".AppleMusicApplication", false, loader);
            Method create = exact(application, "onCreate", void.class);
            hook(create).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                try {
                    Application app = (Application) chain.getThisObject();
                    PackageManager pm = app.getPackageManager();
                    long version = pm.getPackageInfo(TARGET, 0).getLongVersionCode();
                    HostSymbols matchedSymbols = HostSymbols.forBuild(version);
                    boolean signerMatches = matchedSymbols != null && hostSignerMatches(app, pm, version);
                    if (matchedSymbols != null && signerMatches) {
                        this.hostSymbols = matchedSymbols;
                        this.application = app;
                        openDiagnosticLog(app);
                        Log.e(TAG, "tahoe-probe-application-e version=" + version
                                + " hostVersion=" + matchedSymbols.versionName());
                        probeRunningVersion(app);
                        probeAmPlusPlusCompat(app, loader, matchedSymbols);
                        installLocalClockBridge(loader, matchedSymbols);
                        HostSettingsEntry.install(this, loader, matchedSymbols.build(), TransitionDiagnostics::emit);
                        TahoeHiResGate.install(this, loader, enabled -> {
                            boolean next = Boolean.TRUE.equals(enabled);
                            if (hiResLosslessEnabled != next) {
                                hiResLosslessEnabled = next;
                                ModuleSettings.Snapshot snap = this.settings;
                                if (snap != null) {
                                    applyHqResamplePolicy(app, snap);
                                    broadcastRuntimeStatus(app, null);
                                }
                            }
                        }, atmosEnabled -> {
                            boolean next = Boolean.TRUE.equals(atmosEnabled);
                            if (dolbyAtmosEnabled != next) {
                                dolbyAtmosEnabled = next;
                                ModuleSettings.Snapshot snap = this.settings;
                                if (snap != null) {
                                    if (next && snap.exclusive()) {
                                        ModuleSettings.Snapshot disabled = snap.withExclusive(false);
                                        this.settings = disabled;
                                        ModuleSettings.writeLocalMirror(app, disabled);
                                        applyHqResamplePolicy(app, disabled);
                                    }
                                    broadcastRuntimeStatus(app, null);
                                }
                            }
                        }, TransitionDiagnostics::emit);
                        exclusiveOutput.setVolumeChangeListener(() -> broadcastRuntimeStatus(app));
                        exclusiveOutput.setRemoteVolumeRouteListener(this::syncHostActivityVolumeControlStream);
                        app.registerActivityLifecycleCallbacks(new android.app.Application.ActivityLifecycleCallbacks() {
                            @Override public void onActivityCreated(android.app.Activity activity, android.os.Bundle savedInstanceState) {}
                            @Override public void onActivityStarted(android.app.Activity activity) {}
                            @Override public void onActivityResumed(android.app.Activity activity) {
                                resumedHostActivityRef = new java.lang.ref.WeakReference<>(activity);
                                syncHostActivityVolumeControlStream();
                            }
                            @Override public void onActivityPaused(android.app.Activity activity) {
                                var ref = resumedHostActivityRef;
                                if (ref != null && ref.get() == activity) resumedHostActivityRef = null;
                            }
                            @Override public void onActivityStopped(android.app.Activity activity) {}
                            @Override public void onActivitySaveInstanceState(android.app.Activity activity, android.os.Bundle outState) {}
                            @Override public void onActivityDestroyed(android.app.Activity activity) {
                                var ref = resumedHostActivityRef;
                                if (ref != null && ref.get() == activity) resumedHostActivityRef = null;
                            }
                        });
                        String settingsSource = null;
                        ModuleSettings.Snapshot remoteSnap = null;
                        try {
                            android.content.SharedPreferences remote = getRemotePreferences(ModuleSettings.PREFS);
                            if (remote != null) {
                                if (remote.contains(ModuleSettings.AUTO_MIX)) {
                                    remoteSnap = ModuleSettings.read(remote);
                                }
                                remote.registerOnSharedPreferenceChangeListener((prefs, key) -> {
                                    ModuleSettings.Snapshot updated = clampExclusiveToDac(app, ModuleSettings.read(prefs));
                                    this.settings = updated;
                                    ModuleSettings.writeLocalMirror(app, updated);
                                    applyHqResamplePolicy(app, updated);
                                    broadcastRuntimeStatus(app);
                                    emit("tahoe-settings autoMix=" + updated.autoMix()
                                            + " mode=" + updated.autoMixMode()
                                            + " hqResample=" + updated.hqResample()
                                            + " exclusive=" + updated.exclusive()
                                            + " engine=" + updated.resampleEngine()
                                            + " preset=" + ModuleSettings.rateName(updated.presetRate())
                                            + " exclusiveRate=" + updated.resolveExclusiveRate()
                                            + " outputBits=" + updated.outputBits() + " source=remote-prefs-live");
                                });
                            }
                        } catch (Throwable failure) {
                            emit("tahoe-settings-remote-error " + failure.getClass().getSimpleName());
                        }
                        ModuleSettings.Snapshot providerSnap = ModuleSettings.readProvider(app);
                        ModuleSettings.Snapshot globalSnap = ModuleSettings.readGlobal(app);
                        ModuleSettings.Snapshot localSnap = ModuleSettings.readLocalMirror(app);
                        ModuleSettings.Snapshot chosen = null;
                        if (remoteSnap != null) { chosen = remoteSnap; settingsSource = "remote-prefs"; }
                        if (providerSnap != null && (chosen == null || providerSnap.updatedAt() > chosen.updatedAt())) {
                            chosen = providerSnap; settingsSource = "provider";
                        }
                        if (globalSnap != null && (chosen == null || globalSnap.updatedAt() > chosen.updatedAt())) {
                            chosen = globalSnap; settingsSource = "global";
                        }
                        if (localSnap != null && (chosen == null || localSnap.updatedAt() > chosen.updatedAt())) {
                            chosen = localSnap; settingsSource = "local-mirror";
                        }
                        this.settings = chosen;
                        if (settings != null) {
                            // Exclusive mode is session-scoped: always starts OFF after AM restart
                            // because exclusive USB/DAC access must be explicitly requested per session.
                            if (settings.exclusive()) {
                                settings = settings.withExclusive(false);
                            }
                            if (!"local-mirror".equals(settingsSource)
                                    && (localSnap == null || settings.updatedAt() > localSnap.updatedAt())) {
                                ModuleSettings.writeLocalMirror(app, settings);
                            }
                            applyHqResamplePolicy(app, settings);
                            if (!settings.exclusive()) {
                                Thread recover = new Thread(() -> {
                                    if (TahoeUacOutput.recoverOrphanedKernelDriver(app, TransitionDiagnostics::emit)) {
                                        broadcastRuntimeStatus(app, "已自动归还上次异常退出遗留的 USB DAC 驱动");
                                    }
                                }, "am-uac-recover");
                                recover.setDaemon(true);
                                recover.start();
                            }
                            broadcastRuntimeStatus(app);
                            emit("tahoe-settings autoMix=" + settings.autoMix()
                                    + " mode=" + settings.autoMixMode()
                                    + " hqResample=" + settings.hqResample()
                                    + " exclusive=" + settings.exclusive()
                                    + " engine=" + settings.resampleEngine()
                                    + " preset=" + ModuleSettings.rateName(settings.presetRate())
                                    + " exclusiveRate=" + settings.resolveExclusiveRate()
                                    + " outputBits=" + settings.outputBits()
                                    + " source=" + settingsSource);
                        } else {
                            emit("tahoe-settings unavailable using-defaults autoMix=true");
                        }
                        try {
                            app.registerReceiver(new android.content.BroadcastReceiver() {
                                @Override public void onReceive(android.content.Context context, android.content.Intent intent) {
                                    handleLiveSettingsUpdate(app, ModuleSettings.fromIntent(intent), "broadcast");
                                }
                            }, new android.content.IntentFilter(ModuleSettings.ACTION),
                                    android.content.Context.RECEIVER_EXPORTED);
                            app.registerReceiver(new android.content.BroadcastReceiver() {
                                @Override public void onReceive(android.content.Context context, android.content.Intent intent) {
                                    broadcastRuntimeStatus(app, null);
                                }
                            }, new android.content.IntentFilter(ModuleSettings.ACTION_STATUS_REQUEST),
                                    android.content.Context.RECEIVER_EXPORTED);
                            app.registerReceiver(new android.content.BroadcastReceiver() {
                                @Override public void onReceive(android.content.Context context, android.content.Intent intent) {
                                    handleUsbPermissionResult(app, intent);
                                }
                            }, new android.content.IntentFilter(ModuleSettings.ACTION_USB_PERMISSION),
                                    android.content.Context.RECEIVER_EXPORTED);
                            app.registerReceiver(new android.content.BroadcastReceiver() {
                                @Override public void onReceive(android.content.Context context, android.content.Intent intent) {
                                    if (intent == null) return;
                                    String volMode = intent.getStringExtra(ModuleSettings.EXTRA_VOL_MODE);
                                    if (volMode != null && !volMode.isEmpty()) {
                                        exclusiveOutput.setDacVolumeMode(volMode);
                                    }
                                    int volPct = intent.getIntExtra(ModuleSettings.EXTRA_VOL_PERCENT, -1);
                                    if (volPct >= 0) {
                                        exclusiveOutput.setDacVolumePercent(volPct);
                                    }
                                    if (intent.getBooleanExtra("reply", false)) {
                                        broadcastRuntimeStatus(app, null);
                                    }
                                }
                            }, new android.content.IntentFilter(ModuleSettings.ACTION_SET_DAC_VOLUME),
                                    android.content.Context.RECEIVER_EXPORTED);
                            app.registerReceiver(new android.content.BroadcastReceiver() {
                                @Override public void onReceive(android.content.Context context, android.content.Intent intent) {
                                    if (intent == null) return;
                                    String token = intent.getStringExtra(ModuleSettings.EXTRA_LOG_TOKEN);
                                    if (token != null && !token.isEmpty()) {
                                        handleRootlessLogExport(app, token);
                                    }
                                }
                            }, new android.content.IntentFilter(ModuleSettings.ACTION_EXPORT_LOG),
                                    android.content.Context.RECEIVER_EXPORTED);
                        } catch (RuntimeException failure) {
                            emit("tahoe-settings-receiver-error " + failure.getClass().getSimpleName());
                        }
                        install(loader);
                        installRouteMonitor();
                    } else {
                        Log.e(TAG, "tahoe-probe-disabled version=" + version
                                + " expected=" + HostSymbols.SUPPORTED_BUILDS + " signer=" + signerMatches);
                        emit("disabled reason=build-or-signer observedBuild=" + version
                                + " expectedTargetBuilds=" + HostSymbols.SUPPORTED_BUILDS
                                + " signerMatches=" + signerMatches);
                    }
                } catch (Exception | LinkageError failure) {
                    emit("disabled reason=" + failure.getClass().getSimpleName()
                            + " detail=" + failure + " at=" + firstFrame(failure));
                }
                return chain.proceed();
            });
        } catch (Exception | LinkageError failure) {
            emit("disabled reason=" + failure.getClass().getSimpleName()
                    + " detail=" + failure + " at=" + firstFrame(failure));
        }
    }

    @SuppressWarnings("deprecation") // Android 13 also needs GET_SIGNATURES to collect archive certificates.
    private boolean hostSignerMatches(Application app, PackageManager pm, long version)
            throws NoSuchAlgorithmException {
        byte[] expected = Build.VERSION.SDK_INT >= 33 ? SIGNER : ORIGINAL_SIGNER;
        if (pm.hasSigningCertificate(TARGET, expected, PackageManager.CERT_INPUT_SHA256)) {
            return true;
        }
        if (!"NPatch".equalsIgnoreCase(getFrameworkName())) {
            return false;
        }

        // NPatch loads the original APK while PackageManager sees the re-signed install.
        var archive = pm.getPackageArchiveInfo(app.getPackageCodePath(),
                PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES);
        if (archive == null || !TARGET.equals(archive.packageName)
                || version != archive.getLongVersionCode() || archive.signingInfo == null) {
            return false;
        }
        Signature[] signers = archive.signingInfo.getApkContentsSigners();
        return signers != null && signers.length == 1 && MessageDigest.isEqual(expected,
                MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray()));
    }

    private static String firstFrame(Throwable failure) {
        StackTraceElement[] frames = failure.getStackTrace();
        return frames.length == 0 ? "?" : frames[0].toString();
    }

    @SuppressWarnings("unchecked")
    private void install(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> fade = Class.forName(TARGET + ".playback.player.PlayerAudioFadeControl", false, loader);
        Class<?> fadeTransition = Class.forName(
                "com.google.android.exoplayer2.AudioFadeControl$AudioFadeTransition", false, loader);
        Class<?> fadeEffect = Class.forName(
                "com.google.android.exoplayer2.AudioFadeControl$FadeEffectType", false, loader);
        Class<?> fadeType = Class.forName(
                "com.google.android.exoplayer2.AudioFadeControl$FadeType", false, loader);
        NATIVE_TRANSITION_CTOR = fadeTransition.getConstructor(fadeEffect, long.class, long.class);
        NATIVE_TRANSITION_START = fadeTransition.getMethod("getStartUs");
        NATIVE_TRANSITION_DURATION = fadeTransition.getMethod("getDurationUs");
        NATIVE_LINEAR = Enum.valueOf((Class<Enum>) fadeEffect, "LINEAR");
        NATIVE_FADE_OUT = Enum.valueOf((Class<Enum>) fadeType, "FADE_OUT");
        NATIVE_FADE_IN = Enum.valueOf((Class<Enum>) fadeType, "FADE_IN");
        NATIVE_TRANSITIONS_MAP = fade.getDeclaredField("transitionsMap");
        NATIVE_TRANSITIONS_MAP.setAccessible(true);
        NATIVE_SECOND_TRACK_OFFSET = fade.getDeclaredField("secondTrackOffsetUs");
        NATIVE_SECOND_TRACK_OFFSET.setAccessible(true);
        NATIVE_TRANSITION_DATA_AVAILABLE = fade.getDeclaredField("transitionDataAvailable");
        NATIVE_TRANSITION_DATA_AVAILABLE.setAccessible(true);
        NATIVE_IS_CROSSFADE_IN_PROGRESS = fade.getMethod("isCrossFadeInProgress");
        NATIVE_IS_CROSSFADE_IN_PROGRESS.setAccessible(true);
        NATIVE_FADE_OUT_PERIOD = fade.getDeclaredField("fadeOutPeriodHolder");
        NATIVE_FADE_OUT_PERIOD.setAccessible(true);
        NATIVE_FADE_IN_PERIOD = fade.getDeclaredField("fadeInPeriodHolder");
        NATIVE_FADE_IN_PERIOD.setAccessible(true);
        Class<?> period = Class.forName("com.google.android.exoplayer2.MediaPeriodHolder", false, loader);
        Class<?> item = Class.forName(TARGET + ".playback.model.PlayerMediaItem", false, loader);
        Class<?> analysis = Class.forName(TARGET + ".mediaapi.models.AudioAnalysis", false, loader);
        Class<?> phase = Class.forName("com.google.android.exoplayer2.AudioFadeControl$FadePhase", false, loader);
        Class<?> player = Class.forName("com.google.android.exoplayer2.ExoPlayerImplInternal", false, loader);
        Method rendererIndex = exact(period, "getRendererIdx", int.class);
        Method periodItem = exact(fade, "getPlayerMediaItemFromPeriodHolder", item, period);
        periodItem.setAccessible(true);
        Method transitionMode = exact(fade, "isSeamlessTransitionEnabled", boolean.class);
        transitionMode.setAccessible(true);
        Class<?> mediaPeriod = Class.forName("com.google.android.exoplayer2.source.MediaPeriod", false, loader);
        var periodSource = period.getField("mediaPeriod");
        Method bufferedPosition = mediaPeriod.getMethod("getBufferedPositionUs");
        Method periodStart = exact(period, "getStartPositionRendererTime", long.class);
        Method rendererOffset = exact(period, "getRendererOffset", long.class);
        NATIVE_RENDERER_OFFSET = rendererOffset;
        Method leadPosition = exact(period, "toPeriodTime", long.class, long.class);
        Method holderBuffered = exact(period, "getBufferedPositionUs", long.class);
        var holderPrepared = period.getField("prepared");
        Method seek = mediaPeriod.getMethod("seekToUs", long.class);
        var periodInfo = period.getField("info");
        var startPosition = periodInfo.getType().getField("startPositionUs");
        Method updateInfoStart = periodInfo.getType().getMethod("copyWithStartPositionUs", long.class);
        Method updateOffset = period.getMethod("setRendererOffset", long.class);
        NATIVE_PERIOD_SOURCE = periodSource;
        NATIVE_MEDIA_SEEK = seek;
        NATIVE_PERIOD_INFO = periodInfo;
        NATIVE_START_POSITION = startPosition;
        NATIVE_UPDATE_INFO_START = updateInfoStart;
        var crossPoint = fade.getDeclaredField("secondTrackOffsetUs");
        crossPoint.setAccessible(true);
        Hooker startObserver = pairEvent("start", rendererIndex, transitionMode, periodItem, true, true);
        ThreadLocal<Chain> schedulingCall = new ThreadLocal<>();

        for (Method method : player.getDeclaredMethods()) {
            if (!List.of("seekToInternal", "prepareInternal", "resetInternal",
                         "stopInternal", "setShuffleModeEnabledInternal",
                         "releaseInternal", "reselectTracksInternal", "invalidateMediaPeriodQueueInternal",
                         "resetRendererPosition", "setPlaybackParametersInternal", "setRepeatModeInternal")
                         .contains(method.getName())) continue;
            hook(method).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                synchronized (latestPlacements) {
                    planningEpoch.incrementAndGet();
                    latestPlacements.clear();
                    allStylePolicies.values().forEach(session -> session.ledger().invalidate());
                    allStylePolicies.clear();
                    allStylePublications.clear();
                    policyBeatPublication = null;
                    policyEmptyPublication = null;
                    activePlanPlacement = null;
                    activePlanAlgorithm = null;
                    frozenPlan = null;
                    beatMatchedPlan = null;
                    beatRecipeResult = null;
                    synchronized (smartRequests) { smartRequests.clear(); }
                }
                synchronized (this) { pendingCandidatePair = null; }
                synchronized (armedTransitions) { armedTransitions.clear(); }
                switch (method.getName()) {
                    case "seekToInternal", "resetInternal", "stopInternal", "releaseInternal" ->
                            clearTransitionArms();
                }
                admittedPairs.clear();
                exclusiveOutput.clearArmedTransition();
                playbackContexts.invalidate();
                clockObservations.clear();
                synchronized (observedClockPairs) { observedClockPairs.clear(); }
                emit("tahoe-clock-context-invalidated reason=" + method.getName() + " mode=shadow");
                return chain.proceed();
            });
            emit("tahoe-clock-context-hook method=" + method.getName());
        }

        try {
            Method computeJob = fade.getDeclaredMethod("computeTransitionJob", period, period);
            Class<?> task = Class.forName(fade.getName() + "$computeTransitionJob$1", false, loader);
            Class<?> continuation = Class.forName("kotlin.coroutines.Continuation", false, loader);
            var taskConstructor = task.getDeclaredConstructor(fade, period, period, continuation);
            Method createTask = exact(task, "create", continuation, Object.class, continuation);
            Method runTask = exact(task, "invokeSuspend", Object.class, Object.class);
            var taskRequests = java.util.Collections.synchronizedMap(
                    new WeakHashMap<Object, PlacementRequest>());
            var requestSequence = new java.util.concurrent.atomic.AtomicLong();
            var submittingPlacement = new ThreadLocal<PlacementRequest>();
            hook(taskConstructor).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                PlacementRequest request = submittingPlacement.get();
                if (request != null && chain.getArg(0) == request.control() && chain.getArg(3) == null) {
                    taskRequests.put(chain.getThisObject(), request);
                }
                return result;
            });
            hook(createTask).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                PlacementRequest request = taskRequests.get(chain.getThisObject());
                if (request != null && task.isInstance(result)) taskRequests.put(result, request);
                return result;
            });
            hook(runTask).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                PlacementRequest previous = runningPlacement.get();
                PlacementRequest request = taskRequests.remove(chain.getThisObject());
                runningPlacement.set(request);
                try {
                    return chain.proceed();
                } finally {
                    if (previous == null) runningPlacement.remove();
                    else runningPlacement.set(previous);
                }
            });
            hook(computeJob).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Chain start = schedulingCall.get();
                PlacementRequest request = null;
                if (active && start != null && start.getThisObject() == chain.getThisObject()
                        && start.getArg(0) == chain.getArg(0) && start.getArg(1) == chain.getArg(1)) {
                    try {
                        long rendererUs = (Long) start.getArg(2);
                        long outgoingUs = (Long) leadPosition.invoke(chain.getArg(0), rendererUs);
                        Object control = chain.getThisObject();
                        Object lead = periodItem.invoke(control, chain.getArg(0));
                        Object follow = periodItem.invoke(control, chain.getArg(1));
                        storeIdOfItem(lead);
                        storeIdOfItem(follow);
                        Long assetDurationUs = tahoeDuration == null ? null
                                : TahoeDuration.policyDurationUs(
                                        tahoeDuration.observedAssetDurationUs(lead),
                                        tahoeDuration.catalogDurationUs(lead));
                        Long incomingAssetDurationUs = tahoeDuration == null ? null
                                : TahoeDuration.policyDurationUs(
                                        tahoeDuration.observedAssetDurationUs(follow),
                                        tahoeDuration.catalogDurationUs(follow));
                        boolean duplicatePlacement;
                        String occurrenceNote = "new";
                        // Publish the occurrence and its candidate slot under one epoch lock.
                        synchronized (latestPlacements) {
                            PlacementRequest probe = new PlacementRequest(0, planningEpoch.get(),
                                    outgoingUs, assetDurationUs, incomingAssetDurationUs,
                                    control, lead, follow, chain.getArg(0), chain.getArg(1));
                            var priorPlacement = latestPlacements.get(control);
                            // Two probes for the same transition can differ by a few
                            // milliseconds of renderer position. Treat that as the same
                            // occurrence so already-computed inputs are not discarded.
                            boolean refreshedOccurrence = priorPlacement != null
                                    && priorPlacement.refreshedOccurrence(probe, 100_000L);
                            duplicatePlacement = priorPlacement != null
                                    && (priorPlacement.sameOccurrence(probe) || refreshedOccurrence);
                            if (duplicatePlacement) occurrenceNote = refreshedOccurrence
                                    ? (priorPlacement.epoch() == probe.epoch() ? "refresh-same-epoch" : "refresh-epoch-changed")
                                    : "same-occurrence";
                            if (duplicatePlacement) {
                                // The same controller/holders/current time/durations was
                                // submitted twice; keep the results already computed for it.
                                request = priorPlacement;
                            } else {
                                request = new PlacementRequest(requestSequence.incrementAndGet(), probe.epoch(),
                                        probe.outgoingUs(), probe.assetDurationUs(), probe.incomingAssetDurationUs(),
                                        probe.control(), probe.leadItem(), probe.followItem(),
                                        probe.leadHolder(), probe.followHolder());
                                boolean samePair = priorPlacement != null
                                        && priorPlacement.leadItem() == request.leadItem()
                                        && priorPlacement.followItem() == request.followItem();
                                boolean keepFrozen = samePair && activePlanPlacement != null
                                        && frozenPlan != null
                                        && (frozenPlan.algorithm() == TahoePolicySelector.Algorithm.SMART
                                            || frozenPlan.algorithm() == TahoePolicySelector.Algorithm.BEAT_MATCHED)
                                        && frozenPlan.regions().outgoingEnd() > outgoingUs / 1_000_000.0;
                                if (keepFrozen) {
                                    // macOS freezes one Transition per song pair. A later
                                    // placement for the same pair is a timing probe, not a
                                    // new ledger/publication/algorithm selection.
                                    emit("tahoe-decision-reused request=" + request.sequence()
                                            + " frozenRequest=" + activePlanPlacement.sequence()
                                            + " frozen=" + activePlanAlgorithm
                                            + " reason=same-pair-frozen mode=timing-only");
                                    occurrenceNote = "same-pair-frozen";
                                    request = activePlanPlacement;
                                } else {
                                    latestPlacements.put(control, request);
                                    policyBeatPublication = null;
                    policyEmptyPublication = null;
                                    if (!samePair) {
                                        activePlanPlacement = null;
                                        activePlanAlgorithm = null;
                                        frozenPlan = null;
                                    }
                                    if (FallbackPlaybackFixture.ALL_STYLES) {
                                        var priorPolicy = allStylePolicies.put(control,
                                                new PolicySession(request, new TahoePolicyLedger<>(request)));
                                        allStylePublications.put(control, new TahoePolicyPublication<>(request));
                                        if (priorPolicy != null) priorPolicy.ledger().invalidate();
                                    }
                                    if (priorPlacement == null || priorPlacement.leadHolder() != request.leadHolder()
                                            || priorPlacement.followHolder() != request.followHolder()) {
                                        beatMatchedPlan = null;
                                        beatRecipeResult = null;
                                        sampledBeatMatchedPlan = null;
                                        synchronized (smartRequests) { smartRequests.remove(control); }
                                    }
                                    synchronized (smartRequests) {
                                        int leadId = id(lead), followId = id(follow);
                                        // A new occurrence must not inherit the previous occurrence's
                                        // Smart regions: its startUs belongs to the old playback position.
                                        smartRequests.put(control, new SmartRequest(request.sequence(),
                                                leadId, followId, outgoingUs, assetDurationUs, null));
                                    }
                                    synchronized (observedClockPairs) { observedClockPairs.remove(control); }
                                    clockObservations.remove(control);
                                }
                            }
                        }
                        emit("tahoe-placement-request request=" + request.sequence()
                                + " leadItem=" + id(lead) + " followItem=" + id(follow)
                                + " rendererUs=" + rendererUs + " outgoingPeriodUs=" + outgoingUs
                                + " outgoingAssetDurationUs=" + assetDurationUs
                                + " incomingAssetDurationUs=" + request.incomingAssetDurationUs()
                                + " duplicate=" + duplicatePlacement + " occurrence=" + occurrenceNote);
                    } catch (ReflectiveOperationException | RuntimeException failure) {
                        emit("tahoe-placement-request-error reason=" + failure.getClass().getSimpleName());
                    }
                }
                PlacementRequest previous = submittingPlacement.get();
                submittingPlacement.set(request);
                try {
                    return chain.proceed();
                } finally {
                    if (previous == null) submittingPlacement.remove();
                    else submittingPlacement.set(previous);
                }
            });
        } catch (ReflectiveOperationException | RuntimeException failure) {
            emit("tahoe-placement-probe-unavailable reason=" + failure.getClass().getSimpleName());
        }

        List<Probe> probes = List.of(
                new Probe(exact(fade, "prepareForCrossFade", void.class, period, period),
                        pairEvent("prepare", rendererIndex, transitionMode, null, false, false)),
                new Probe(exact(fade, "maybeStartCrossFading", boolean.class, period, period, long.class),
                        chain -> {
                            Object control = chain.getThisObject();
                            Object outgoing = chain.getArg(0);
                            Object incoming = chain.getArg(1);
                            if (outgoing != null && incoming != null && holderPrepared.getBoolean(incoming)) {
                                reevaluateSpatialOnPrepared(control, incoming);
                            }
                            var target = beatMatchedPlan;
                            injectNativeWindow(control, outgoing, incoming, periodItem);
                            Object outgoingItem = outgoing != null ? periodItem.invoke(control, outgoing) : null;
                            Object incomingItem = incoming != null ? periodItem.invoke(control, incoming) : null;
                            if (isPolicyEmptyPair(control, outgoingItem, incomingItem)) {
                                clearNativeWindowInHost(control);
                                return Boolean.FALSE;
                            }
                            if (active && target != null && !target.sameTiming(sampledBeatMatchedPlan)
                                    && outgoing != null && incoming != null) {
                                try {
                                    long leadUs = (Long) leadPosition.invoke(outgoing, chain.getArg(2));
                                    if (leadUs >= target.leadStartUs()
                                            && itemMatchesId(outgoingItem, target.lead())
                                            && itemMatchesId(incomingItem, target.follow())) {
                                        sampledBeatMatchedPlan = target;
                                        long bufferedUs = (Long) holderBuffered.invoke(incoming);
                                        boolean prepared = holderPrepared.getBoolean(incoming);
                                        var leadStep = target.outgoing().atSongTime(leadUs / 1_000_000.0);
                                        long transitionOriginUs = (Long) chain.getArg(2) - leadUs
                                                + target.leadStartUs()
                                                - Math.round(target.outgoing().transitionStart() * 1_000_000);
                                        long followRendererStartUs = transitionOriginUs
                                                + Math.round(target.incoming().transitionStart() * 1_000_000);
                                        emit("tahoe-style8-buffer-at-start leadItem=" + target.lead()
                                                + " followItem=" + target.follow() + " leadUs=" + leadUs
                                                + " plannedLeadUs=" + target.leadStartUs()
                                                + " followPrepared=" + prepared + " followBufferedUs=" + bufferedUs
                                                + " followStartUs=" + target.followStartUs()
                                                + " followEndUs=" + target.followEndUs()
                                                + " followRendererStartUs=" + followRendererStartUs
                                                + " plannedFollowOffsetUs=" + (followRendererStartUs - target.followStartUs())
                                                + " plannedLeadRate=" + (leadStep == null ? "-" : leadStep.rate())
                                                + " coversStart=" + (prepared && bufferedUs >= target.followStartUs())
                                                + " coversEnd=" + (prepared && bufferedUs >= target.followEndUs()));
                                    }
                                } catch (ReflectiveOperationException | RuntimeException failure) {
                                    sampledBeatMatchedPlan = target;
                                    emit("tahoe-style8-buffer-error reason=" + failure.getClass().getSimpleName());
                                }
                            }
                            long plannedRendererStartUs = Long.MIN_VALUE;
                            long beatIncomingDeltaUs = 0L;
                            long previousCrossPoint = Long.MIN_VALUE;
                            SmartCandidate smartEntrance = null;
                            long requestedFollowUs = Long.MIN_VALUE;
                            if (FallbackPlaybackFixture.STYLE_EIGHT_SEEK && target != null
                                    && outgoing != null && incoming != null
                                    && holderPrepared.getBoolean(incoming)
                                    && itemMatchesId(outgoingItem, target.lead())
                                    && itemMatchesId(incomingItem, target.follow())) {
                                long rendererUs = (Long) chain.getArg(2);
                                long leadUs = (Long) leadPosition.invoke(outgoing, rendererUs);
                                TahoeTransitionPlan alignedBeat = frozenPlan;
                                boolean useAlignedBeat = alignedBeat != null
                                        && (alignedBeat.algorithm() == TahoePolicySelector.Algorithm.BEAT_MATCHED
                                            || alignedBeat.algorithm() == TahoePolicySelector.Algorithm.DEAD_AIR)
                                        && alignedBeat.lead() == target.lead()
                                        && alignedBeat.follow() == target.follow()
                                        && alignedBeat.endpoints().leadStartUs() > 0;
                                long alignedLeadStartUs = useAlignedBeat
                                        ? alignedBeat.endpoints().leadStartUs() : target.leadStartUs();
                                long alignedFollowStartUs = useAlignedBeat
                                        ? alignedBeat.endpoints().followStartUs() : target.followStartUs();
                                double leadShiftSec = (alignedLeadStartUs - target.leadStartUs()) / 1_000_000.0;
                                double incomingStart = target.incoming().transitionStart();
                                long incomingTriggerLeadUs = incomingStart > target.outgoing().transitionStart() + 1e-3
                                        ? Math.round((target.outgoing().songTimeAtTransitionTime(incomingStart) + leadShiftSec) * 1_000_000.0)
                                        : alignedLeadStartUs;
                                long sinceIncomingStartUs = leadUs - incomingTriggerLeadUs;
                                if (sinceIncomingStartUs >= 0 && sinceIncomingStartUs < ENTRANCE_WINDOW_US) {
                                    plannedRendererStartUs = rendererUs - sinceIncomingStartUs;
                                    beatIncomingDeltaUs = sinceIncomingStartUs;
                                    requestedFollowUs = alignedFollowStartUs;
                                    previousCrossPoint = crossPoint.getLong(control);
                                    crossPoint.setLong(control, incomingTriggerLeadUs);
                                }
                            }
                            if (FallbackPlaybackFixture.SMART_ENTRANCE && active
                                    && plannedRendererStartUs == Long.MIN_VALUE
                                    && outgoing != null && incoming != null && holderPrepared.getBoolean(incoming)) {
                                SmartRequest request;
                                synchronized (smartRequests) {
                                    request = smartRequests.get(control);
                                }
                                var smart = request == null ? null : request.candidate();
                                if (smart != null && itemMatchesId(outgoingItem, smart.lead())
                                        && itemMatchesId(incomingItem, smart.follow())) {
                                    var regions = smart.regions();
                                    TahoeTransitionPlan alignedSmart = frozenPlan;
                                    boolean useAlignedSmart = alignedSmart != null
                                            && alignedSmart.algorithm() == TahoePolicySelector.Algorithm.SMART
                                            && alignedSmart.lead() == smart.lead()
                                            && alignedSmart.follow() == smart.follow();
                                    double smartOutStart = useAlignedSmart
                                            ? alignedSmart.regions().outgoingStart() : regions.outgoingStart();
                                    double smartInStart = useAlignedSmart
                                            ? alignedSmart.regions().incomingStart() : regions.incomingStart();
                                    double smartInEnd = useAlignedSmart
                                            ? alignedSmart.regions().incomingEnd() : regions.incomingEnd();
                                    long startUs = Math.round(smartOutStart * 1_000_000);
                                    long rendererUs = (Long) chain.getArg(2);
                                    long leadUs = (Long) leadPosition.invoke(outgoing, rendererUs);
                                    long sinceStartUs = leadUs - startUs;
                                    long bufferedUs = (Long) holderBuffered.invoke(incoming);
                                    long neededUs = Math.round(smartInEnd * 1_000_000);
                                    if (sinceStartUs >= 0 && sinceStartUs < ENTRANCE_WINDOW_US) {
                                        plannedRendererStartUs = rendererUs - sinceStartUs;
                                        requestedFollowUs = Math.round(smartInStart * 1_000_000);
                                        previousCrossPoint = crossPoint.getLong(control);
                                        crossPoint.setLong(control, startUs);
                                        smartEntrance = smart;
                                    } else {
                                        emitSmartEntranceSkip("window:" + smart.request(),
                                                "tahoe-smart-entrance-skip request=" + smart.request()
                                                + " reason=window sinceStartUs=" + sinceStartUs
                                                + " bufferedUs=" + bufferedUs + " neededUs=" + neededUs
                                                + " leadUs=" + leadUs + " startUs=" + startUs);
                                    }
                                } else {
                                    boolean smartLeadMatch = smart != null && itemMatchesId(outgoingItem, smart.lead());
                                    boolean smartFollowMatch = smart != null && itemMatchesId(incomingItem, smart.follow());
                                    emitSmartEntranceSkip("candidate:" + (request == null ? -1 : request.sequence())
                                                    + ":" + (smart != null) + ":"
                                                    + smartLeadMatch + ":" + smartFollowMatch,
                                            "tahoe-smart-entrance-skip request="
                                            + (request == null ? -1 : request.sequence())
                                            + " reason=candidate smart=" + (smart != null)
                                            + " leadMatch=" + smartLeadMatch
                                            + " followMatch=" + smartFollowMatch);
                                }
                            } else if (FallbackPlaybackFixture.SMART_ENTRANCE && active
                                    && plannedRendererStartUs == Long.MIN_VALUE
                                    && outgoing != null && incoming != null) {
                                emitSmartEntranceSkip("not-prepared:" + id(incoming) + ":"
                                                + holderPrepared.getBoolean(incoming),
                                        "tahoe-smart-entrance-skip follow=" + id(incoming)
                                        + " reason=not-prepared prepared=" + holderPrepared.getBoolean(incoming));
                            } else if (FallbackPlaybackFixture.SMART_ENTRANCE && active
                                    && incoming == null) {
                                long nowMs = android.os.SystemClock.elapsedRealtime();
                                if (nowMs - lastSmartIdleMs >= 1000) {
                                    lastSmartIdleMs = nowMs;
                                    emit("tahoe-smart-entrance-idle reason=no-incoming outgoing="
                                            + id(outgoing));
                                }
                            }
                            Object result;
                            Chain previousSchedulingCall = schedulingCall.get();
                            schedulingCall.set(chain);
                            try {
                                result = startObserver.intercept(chain);
                            } finally {
                                if (previousSchedulingCall == null) schedulingCall.remove();
                                else schedulingCall.set(previousSchedulingCall);
                                if (plannedRendererStartUs != Long.MIN_VALUE) crossPoint.setLong(control, previousCrossPoint);
                            }
                            if (FallbackPlaybackFixture.STYLE_EIGHT_SEEK && Boolean.TRUE.equals(result)) {
                                if (active && outgoing != null && incoming != null) {
                                    observeSmartClockStart(control, outgoing, incoming,
                                            periodItem.invoke(control, outgoing),
                                            periodItem.invoke(control, incoming), smartEntrance);
                                }
                                pendingEntranceSeek = null;
                                appliedEntranceSeek = null;
                                if (smartEntrance != null) {
                                    pendingEntranceSeek = new EntranceSeek(incoming, requestedFollowUs,
                                            plannedRendererStartUs, 0);
                                    emit("tahoe-smart-entrance-trigger request=" + smartEntrance.request()
                                            + " plannedRendererStartUs=" + plannedRendererStartUs
                                            + " followSongUs=" + requestedFollowUs);
                                    timeline("R", smartEntrance.request(), requestedFollowUs / 1_000_000.0, 2,
                                            "enter rendererUs=" + plannedRendererStartUs
                                                    + " followSongUs=" + requestedFollowUs);
                                } else if (plannedRendererStartUs != Long.MIN_VALUE
                                        && target != null && outgoing != null && incoming != null
                                        && itemMatchesId(outgoingItem, target.lead())
                                        && itemMatchesId(incomingItem, target.follow())) {
                                    long originNs = SystemClock.elapsedRealtimeNanos() - beatIncomingDeltaUs * 1000L;
                                    long followSeekUs = requestedFollowUs != Long.MIN_VALUE
                                            ? requestedFollowUs : target.followStartUs();
                                    pendingEntranceSeek = new EntranceSeek(incoming, followSeekUs,
                                            plannedRendererStartUs, originNs);
                                    emit("tahoe-entrance-trigger early=true plannedRendererStartUs="
                                            + plannedRendererStartUs + " followStartUs=" + followSeekUs);
                                    timeline("R", timelineRequest, followSeekUs / 1_000_000.0, 2,
                                            "enter early rendererUs=" + plannedRendererStartUs
                                                    + " followStartUs=" + followSeekUs);
                                } else if (target != null) {
                                    emit("tahoe-entrance-fallback reason=planned-trigger-not-applied");
                                }
                            }
                            return result;
                        }),
                new Probe(exact(fade, "setCrossFadeInProgress", boolean.class, period, period, long.class),
                        pairEvent("in-progress", rendererIndex, transitionMode, null, true, true)),
                // Phase 1 (.242): Apple's LevelComposer -> CrossfadeRecipe ->
                // RenderingSpecs -> setAutomations path is the single transition
                // owner. The module only observes it.
                new Probe(exact(fade, "setComposerTransition", boolean.class, item, item),
                        chain -> {
                            int leadId = id(chain.getArg(0));
                            int followId = id(chain.getArg(1));
                            observeComposerPair(chain.getThisObject(), chain.getArg(0), chain.getArg(1));
                            long key = pairKey(leadId, followId);
                            if (isPolicyEmptyPair(chain.getThisObject(), chain.getArg(0), chain.getArg(1))) {
                                clearNativeWindowInHost(chain.getThisObject());
                                emit("tahoe-native-transition-suppressed reason=policy-empty"
                                        + " lead=" + leadId + " follow=" + followId);
                                return Boolean.FALSE;
                            }
                            if (NATIVE_COMPOSER_TRANSITION_ENABLED) {
                                Object result;
                                try {
                                    result = chain.proceed();
                                } catch (Throwable failure) {
                                    emit("tahoe-native-transition-error reason="
                                            + failure.getClass().getSimpleName()
                                            + " lead=" + leadId + " follow=" + followId);
                                    throw failure;
                                }
                                emit("tahoe-native-transition-restored result=" + result
                                        + " lead=" + leadId + " follow=" + followId
                                        + " admitted=" + admittedPairs.contains(key));
                                Object control = chain.getThisObject();
                                NativeWindow window;
                                synchronized (NATIVE_WINDOWS) { window = NATIVE_WINDOWS.get(control); }
                                if (window != null && window.leadItem() == chain.getArg(0)
                                        && window.followItem() == chain.getArg(1)) {
                                    try {
                                        if (!(Boolean) NATIVE_IS_CROSSFADE_IN_PROGRESS.invoke(control))
                                            writeNativeWindow(control, window, "25g83");
                                    } catch (ReflectiveOperationException | RuntimeException failure) {
                                        emit("tahoe-native-window-error reason="
                                                + failure.getClass().getSimpleName());
                                    }
                                }
                                return result;
                            }
                            emit("tahoe-native-transition-suppressed reason=module-owns-transition"
                                    + " lead=" + leadId + " follow=" + followId
                                    + " admitted=" + admittedPairs.contains(key));
                            return Boolean.FALSE;
                        }),
                new Probe(exact(fade, "getAudioAnalysis", analysis, item), resultEvent("analysis")),
                new Probe(exact(fade, "setCrossFadeState", void.class, int.class), chain -> {
                    Object arg = chain.getArg(0);
                    if (arg instanceof Integer state) {
                        boolean enabled = state != 0;
                        if (nativeCrossFadeEnabled != enabled) {
                            nativeCrossFadeEnabled = enabled;
                            if (settings != null && application != null) {
                                applyHqResamplePolicy(application, settings);
                                broadcastRuntimeStatus(application, null);
                            }
                        }
                    }
                    return argumentEvent("mode").intercept(chain);
                }),
                new Probe(exact(fade, "reset", void.class), chain -> {
                    Object resetControl = chain.getThisObject();
                    NativeWindow resetWindow;
                    synchronized (NATIVE_WINDOWS) { resetWindow = NATIVE_WINDOWS.remove(resetControl); }
                    synchronized (armedTransitions) { armedTransitions.remove(resetControl); }
                    clearTransitionArms();
                    exclusiveOutput.clearArmedTransition();
                    // Emit the summary for every reset window, including the first and last pair.
                    if (resetWindow != null) {
                        emitTransitionSummary(resetControl, resetWindow, "reset");
                        synchronized (WINDOW_PROCESSORS) { WINDOW_PROCESSORS.remove(resetWindow); }
                        synchronized (WINDOW_LANE_COUNTERS) { WINDOW_LANE_COUNTERS.remove(resetWindow); }
                    }
                    synchronized (ACTIVE_LANE_PROCESSORS) { ACTIVE_LANE_PROCESSORS.remove(resetControl); }
                    TahoeAudioProcessor.disarmAll("fade-reset");
                    admittedPairs.clear();
                    return stateEvent("transition-reset").intercept(chain);
                }),
                new Probe(exact(player, "shouldLoadNextMediaPeriodWithCrossFade", boolean.class),
                        rateLimitedTrueEvent("next-load")),
                new Probe(exact(player, "updateFadeInPeriodRenderers", void.class, period), chain -> {
                    Object incoming = chain.getArg(0);
                    if (active && incoming != null) {
                        try {
                            Object source = periodSource.get(incoming);
                            EntranceSeek entrance = pendingEntranceSeek;
                            if (FallbackPlaybackFixture.STYLE_EIGHT_SEEK
                                    && entrance != null && entrance.holder() == incoming) {
                                pendingEntranceSeek = null;
                                long requestedUs = entrance.songStartUs();
                                if (holderPrepared.getBoolean(incoming)) {
                                    Object info = periodInfo.get(incoming);
                                    long oldStartUs = startPosition.getLong(info);
                                    long oldOffsetUs = (Long) rendererOffset.invoke(incoming);
                                    long nativeStartUs = (Long) periodStart.invoke(incoming);
                                    long chosenStartUs = entrance.rendererStartUs() == Long.MIN_VALUE
                                            ? nativeStartUs : entrance.rendererStartUs();
                                    Object updatedInfo = updateInfoStart.invoke(info, requestedUs);
                                    long actualUs = (Long) seek.invoke(source, requestedUs);
                                    if (actualUs == requestedUs) {
                                        try {
                                            updateOffset.invoke(incoming, chosenStartUs - actualUs);
                                            periodInfo.set(incoming, updatedInfo);
                                        } catch (ReflectiveOperationException | RuntimeException failure) {
                                            try {
                                                updateOffset.invoke(incoming, oldOffsetUs);
                                            } finally {
                                                seek.invoke(source, oldStartUs);
                                            }
                                            throw failure;
                                        }
                                        incomingPrerolls.remove(incoming);
                                        appliedEntranceSeek = entrance;
                                        emit("tahoe-entrance-seek appliedUs=" + actualUs
                                                + " nativeRendererStartUs=" + nativeStartUs
                                                + " chosenRendererStartUs=" + chosenStartUs);
                                        timeline("R", timelineRequest, actualUs / 1_000_000.0, 2,
                                                "seek appliedUs=" + actualUs
                                                        + " rendererUs=" + chosenStartUs);
                                    } else {
                                        long restoredUs = (Long) seek.invoke(source, oldStartUs);
                                        if (restoredUs != oldStartUs) incomingPrerolls.remove(incoming);
                                        emit("tahoe-entrance-seek rejectedUs=" + actualUs
                                                + " restoredUs=" + restoredUs);
                                    }
                                }
                            }
                            emit("fade-in-renderer-input follow=" + id(incoming)
                                    + " source=" + id(source)
                                    + " bufferedUs=" + bufferedPosition.invoke(source)
                                    + " startRendererUs=" + periodStart.invoke(incoming)
                                    + " rendererOffsetUs=" + rendererOffset.invoke(incoming));
                        } catch (ReflectiveOperationException | RuntimeException failure) {
                            emit("fade-in-renderer-input-error reason=" + failure.getClass().getSimpleName());
                        }
                    }
                    return chain.proceed();
                }),
                new Probe(exact(AudioTrack.class, "write", int.class, ByteBuffer.class, int.class, int.class),
                        this::observeWrite),
                new Probe(exact(AudioTrack.class, "write", int.class, byte[].class, int.class, int.class, int.class),
                        this::observeWrite),
                new Probe(exact(AudioTrack.class, "write", int.class, short[].class, int.class, int.class, int.class),
                        this::observeWrite),
                new Probe(exact(AudioTrack.class, "write", int.class, float[].class, int.class, int.class, int.class),
                        this::observeWrite),
                new Probe(exact(AudioTrack.class, "play", void.class), this::observeSinkPlay),
                new Probe(exact(AudioTrack.class, "pause", void.class), this::observeSinkPause),
                new Probe(exact(AudioTrack.class, "flush", void.class), this::observeSinkFlush),
                new Probe(exact(AudioTrack.class, "stop", void.class), this::observeSinkStop),
                new Probe(exact(AudioTrack.class, "setVolume", int.class, float.class), this::observeTailVolume),
                new Probe(exact(AudioTrack.class, "release", void.class), this::observeSinkRelease),
                new Probe(exact(AudioTrack.class, "getPlayState", int.class),
                        this::observePlayState),
                new Probe(exact(AudioTrack.class, "getPlaybackHeadPosition", int.class),
                        this::observePlaybackHeadPosition),
                new Probe(exact(AudioTrack.class, "getTimestamp", boolean.class, android.media.AudioTimestamp.class),
                        this::observeTimestamp),
                new Probe(exact(AudioTrack.class, "setPlaybackParams", void.class, PlaybackParams.class),
                        this::observeRate),
                new Probe(exact(android.media.session.MediaSession.class, "setActive", void.class, boolean.class),
                        this::observeMediaSessionSetActive),
                new Probe(exact(android.media.session.MediaSession.class, "setPlaybackState", void.class,
                        android.media.session.PlaybackState.class),
                        this::observeMediaSessionSetPlaybackState),
                new Probe(exact(android.media.session.MediaSession.class, "setPlaybackToLocal", void.class,
                        android.media.AudioAttributes.class),
                        this::observeMediaSessionSetPlaybackToLocal),
                new Probe(exact(android.media.session.MediaSession.class, "setPlaybackToRemote", void.class,
                        android.media.VolumeProvider.class),
                        this::observeMediaSessionSetPlaybackToRemote),
                new Probe(exact(android.media.session.MediaSession.class, "release", void.class),
                        this::observeMediaSessionRelease),
                new Probe(exact(android.app.Activity.class, "setVolumeControlStream", void.class, int.class),
                        this::observeActivitySetVolumeControlStream));
        exact(fade, "getCrossFadePhase", phase);

        List<HookHandle> installed = new ArrayList<>();
        try {
            for (Probe probe : probes) {
                installed.add(hook(probe.method()).setExceptionMode(ExceptionMode.PROTECTIVE)
                        .intercept(probe.observer()));
            }
        } catch (RuntimeException | LinkageError failure) {
            installed.forEach(HookHandle::unhook);
            throw failure;
        }
        try {
            installClockEndpointProbe(loader, fade, period, player, rendererIndex, leadPosition);
            emit("tahoe-clock-endpoint-ready mode=shadow");
        } catch (ReflectiveOperationException | LinkageError failure) {
            emit("tahoe-clock-endpoint-disabled reason=" + failure.getClass().getSimpleName());
        }
        try {
            installFeatureProbe(loader, fade, analysis);
            emit("feature-input-ready");
        } catch (Exception | LinkageError failure) {
            emit("feature-input-disabled reason=" + failure.getClass().getSimpleName());
        }
        try {
            installIncomingBufferProbe(loader, fade, period, player, rendererIndex);
            emit("incoming-buffer-ready");
        } catch (ReflectiveOperationException | LinkageError failure) {
            emit("incoming-buffer-disabled reason=" + failure.getClass().getSimpleName());
        }
        try {
            installCatalogDurationProbe(loader, item);
            emit("catalog-duration-ready");
        } catch (ReflectiveOperationException | LinkageError failure) {
            emit("catalog-duration-disabled reason=" + failure.getClass().getSimpleName());
        }
        try {
            installRecipeTimingProbe(loader, fade, item);
            emit("recipe-timing-ready");
        } catch (ReflectiveOperationException | LinkageError failure) {
            emit("recipe-timing-disabled reason=" + failure.getClass().getSimpleName());
        }
        try {
            installAnalysisKeyProbe(loader);
            emit("analysis-key-ready");
        } catch (Exception | LinkageError failure) {
            emit("analysis-key-disabled reason=" + failure.getClass().getSimpleName());
        }
        try {
            installAnalysisHttpProbe(loader);
            emit("analysis-http-ready");
        } catch (Exception | LinkageError failure) {
            emit("analysis-http-disabled reason=" + failure.getClass().getSimpleName());
        }
        try {
            installFlexAnalysisProbe(loader);
        } catch (Exception | LinkageError failure) {
            emit("flex-analysis-disabled reason=" + failure.getClass().getSimpleName());
        }
        try {
            Class<?> adapter = loader.loadClass(TARGET + ".typeadapter.GenreLinkTypeAdapter");
            Class<?> link = loader.loadClass(TARGET + ".model.Link");
            Class<?> reader = loader.loadClass("com.google.gson.stream.JsonReader");
            Method linkId = link.getMethod("getId");
            Method children = link.getMethod("getChildren");
            hook(exact(adapter, "read", link, reader)).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object value = chain.proceed();
                if (value != null && children.invoke(value) instanceof List<?> links && !links.isEmpty()) {
                    Object id = linkId.invoke(value);
                    emit("tahoe-genre-link-tree children=" + links.size()
                            + " numericParent=" + (id instanceof String s && s.matches("[0-9]+")));
                }
                return value;
            });
        } catch (Exception | LinkageError failure) {
            emit("tahoe-genre-link-disabled reason=" + failure.getClass().getSimpleName());
        }
        List<HookHandle> rateHandles = new ArrayList<>();
        try {
            new RateTrace(loader, this::id, TransitionDiagnostics::emit,
                    (method, observer) -> rateHandles.add(hook(method)
                            .setExceptionMode(ExceptionMode.PROTECTIVE).intercept(observer)));
            emit("rate-ready probes=" + rateHandles.size());
        } catch (Exception | LinkageError failure) {
            rateHandles.forEach(HookHandle::unhook);
            emit("rate-disabled reason=" + failure.getClass().getSimpleName());
        }
        try {
            String apkPath = getModuleApplicationInfo().sourceDir;
            tahoeDuration = new TahoeDuration(apkPath);
            emit("tahoe-duration-ready");
            if (TahoeResampler.loadFromApk(apkPath)) {
                emit("tahoe-hq-resample-ready");
            } else {
                emit("tahoe-hq-resample-disabled reason=" + TahoeResampler.loadError());
            }
        } catch (RuntimeException | LinkageError failure) {
            emit("tahoe-duration-disabled reason=" + failure.getClass().getSimpleName());
        }
        if (tahoeDuration != null) {
            emit("tahoe-fallback-disabled reason=policy-owns-decisions");
        }
        try {
            installDurationProbe(loader, item);
            durationStatus = "ready";
            emit("duration-ready");
        } catch (Exception | LinkageError failure) {
            durationStatus = failure.getClass().getSimpleName();
            emit("duration-disabled reason=" + durationStatus);
        }
        try {
            installQueueSourceProbes(loader, item);
        installProcessorInjection(loader);
            installPositionCorrectionProbe(loader);
            queueSourceStatus = "ready";
        } catch (Exception | LinkageError failure) {
            queueSourceStatus = failure.getClass().getSimpleName();
            emit("queue-source-disabled reason=" + queueSourceStatus);
        }
        active = true;
        emit("ready build=" + hostSymbols.build() + " hostVersion=" + hostSymbols.versionName()
                + " moduleVersion=" + FallbackPlaybackFixture.MODULE_VERSION
                + " api=" + getApiVersion() + " probes=" + probes.size()
                + " allStyles=" + FallbackPlaybackFixture.ALL_STYLES);
        if (FallbackPlaybackFixture.ALL_STYLES) {
            emit("tahoe-decision-coverage algorithms=BEAT_MATCHED,SMART,DEAD_AIR,FALLBACK"
                    + " beatStyles=8,9,12 beatStylesDeclaredEmpty=3,6"
                    + " smartStyles=3,33,4,44 nativeComposer=restored"
                    + " legacySmart=shadow legacyStyle8=shadow"
                    + " fallbackExecutor=native deadAirExecutor=native");
            emit("tahoe-phase1-native-lifecycle sharedOutput=off moduleGain=off moduleDsp=off"
                    + " hostClock=on entranceSeek=" + FallbackPlaybackFixture.STYLE_EIGHT_SEEK);
            emit("tahoe-phase2-native-dsp gainOwner=native windowBridge=" + NATIVE_WINDOW_BRIDGE_ENABLED
                    + " processorInjection=" + PROCESSOR_INJECTION_ENABLED
                    + " processorAutomation=" + PROCESSOR_AUTOMATION_ENABLED
                    + " summary=" + TRANSITION_SUMMARY_ENABLED);
            emit("tahoe-route writers=1 mode=host-track moduleOwnedOutput="
                    + MODULE_OWNED_OUTPUT_ENABLED + " exclusive="
                    + (featureSwitches().exclusive() ? "on" : "off"));
        }
    }

    private void installQueueSourceProbes(ClassLoader loader, Class<?> item)
            throws ReflectiveOperationException {
        String exo = "com.google.android.exoplayer2.";
        String media = TARGET + ".playback.player.mediasource.";
        Class<?> queue = loader.loadClass(media + "PlaybackQueueMediaSource");
        Class<?> caller = loader.loadClass(media + "SourceTimelineCaller");
        Class<?> source = loader.loadClass(exo + "source.MediaSource");
        Class<?> timeline = loader.loadClass(exo + "Timeline");
        Method create = exact(queue, "createMediaSource", source, item, String.class);
        Method refresh = exact(caller, "onSourceInfoRefreshed", void.class, source, timeline);
        Class<?> window = loader.loadClass(exo + "Timeline$Window");
        Method count = timeline.getMethod("getWindowCount");
        Method getWindow = timeline.getMethod("getWindow", int.class, window);
        var constructor = window.getConstructor();
        var duration = window.getField("durationUs");

        hook(refresh).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            if (active) {
                try {
                    Object update = chain.getArg(1);
                    if ((int) count.invoke(update) > 0) {
                        Object entry = getWindow.invoke(update, 0, constructor.newInstance());
                        emit("queue-timeline source=" + id(chain.getArg(0))
                                + " windowUs=" + duration.getLong(entry)
                                + " timeline=" + update.getClass().getSimpleName()
                                + " durationProbe=" + durationStatus);
                    }
                } catch (ReflectiveOperationException | RuntimeException failure) {
                    emit("queue-timeline-error reason=" + failure.getClass().getSimpleName());
                }
            }
            return chain.proceed();
        });
        create.setAccessible(true);
        hook(create).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            if (active && result != null) {
                if (tahoeDuration != null) tahoeDuration.forget(chain.getArg(0));
                emit("queue-source item=" + id(chain.getArg(0)) + " source=" + id(result)
                        + " kind=" + result.getClass().getSimpleName()
                        + " durationProbe=" + durationStatus);
            }
            return result;
        });
    }

    private void installDurationProbe(ClassLoader loader, Class<?> item)
            throws ReflectiveOperationException {
        String exo = "com.google.android.exoplayer2.";
        Class<?> source = loader.loadClass(exo + "source.MediaSource");
        Class<?> timeline = loader.loadClass(exo + "Timeline");
        Class<?> window = loader.loadClass(exo + "Timeline$Window");
        Class<?> asset = loader.loadClass(
                TARGET + ".playback.player.mediasource.PlaybackAssetMediaSource");
        var mediaItem = asset.getDeclaredField("mediaItem");
        mediaItem.setAccessible(true);
        var windowConstructor = window.getConstructor();
        var duration = window.getField("durationUs");
        var dynamic = window.getField("isDynamic");
        Method count = timeline.getMethod("getWindowCount");
        Method readWindow = timeline.getMethod("getWindow", int.class, window);
        Method metadataDuration = item.getMethod("getDuration");
        hook(exact(asset, "onSourceInfoRefreshed", void.class, source, timeline))
                .setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    if (active) {
                        try {
                            Object upstream = chain.getArg(1);
                            if ((int) count.invoke(upstream) > 0) {
                                Object entry = readWindow.invoke(upstream, 0, windowConstructor.newInstance());
                                Object media = mediaItem.get(chain.getThisObject());
                                long metadataMs = (long) metadataDuration.invoke(media);
                                long upstreamUs = duration.getLong(entry);
                                boolean isDynamic = dynamic.getBoolean(entry);
                                if (tahoeDuration != null) {
                                    // Apple Music streams HLS, so the duration must also be
                                    // observed for HlsMediaSource. Dynamic windows store -1 and
                                    // are rejected by observedAssetDurationUs.
                                    tahoeDuration.observe(media, metadataMs, upstreamUs, isDynamic);
                                }
                                emit("asset-duration item=" + id(media)
                                        + " source=" + id(chain.getArg(0))
                                        + " kind=" + chain.getArg(0).getClass().getSimpleName()
                                        + " metadataMs=" + metadataMs
                                        + " upstreamUs=" + upstreamUs
                                        + " dynamic=" + isDynamic);
                            }
                        } catch (ReflectiveOperationException | RuntimeException failure) {
                            emit("duration-error reason=" + failure.getClass().getSimpleName());
                        }
                    }
                    return chain.proceed();
                });
    }

    private Hooker pairEvent(String event, Method rendererIndex, Method mode,
                             Method periodItem, boolean hasPosition, boolean trueOnly) {
        return chain -> {
            Object result = chain.proceed();
            if (active && (!trueOnly || Boolean.TRUE.equals(result))) {
                Object outgoing = chain.getArg(0);
                Object incoming = chain.getArg(1);
                emit(event + " lead=" + id(outgoing) + " follow=" + id(incoming)
                        + " leadRenderer=" + renderer(outgoing, rendererIndex)
                        + " followRenderer=" + renderer(incoming, rendererIndex)
                        + " seamless=" + mode.invoke(chain.getThisObject())
                        + (hasPosition ? " rendererUs=" + chain.getArg(2) : ""));
                if (hasPosition && outgoing != null && incoming != null) {
                    try {
                        Class<?> holder = rendererIndex.getDeclaringClass();
                        Method toPeriod = holder.getMethod("toPeriodTime", long.class);
                        Method start = holder.getMethod("getStartPositionRendererTime");
                        long rendererUs = (Long) chain.getArg(2);
                        long incomingStartRendererUs = (Long) start.invoke(incoming);
                        emit("transition-period-time event=" + event
                                + " lead=" + id(outgoing) + " follow=" + id(incoming)
                                + " rendererUs=" + rendererUs
                                + " leadPositionUs=" + toPeriod.invoke(outgoing, rendererUs)
                                + " followPositionUs=" + toPeriod.invoke(incoming, rendererUs)
                                + " followStartUs=" + toPeriod.invoke(incoming, incomingStartRendererUs));
                        if (periodItem != null) {
                            Object fade = chain.getThisObject();
                            emit("transition-start-items lead=" + id(outgoing) + " follow=" + id(incoming)
                                    + " leadItem=" + id(periodItem.invoke(fade, outgoing))
                                    + " followItem=" + id(periodItem.invoke(fade, incoming)));
                        }
                    } catch (ReflectiveOperationException | LinkageError failure) {
                        emit("transition-period-time-error reason=" + failure.getClass().getSimpleName());
                    }
                }
            }
            return result;
        };
    }

    private static final class AnalysisDecode {
        final String source;
        boolean vocals;
        boolean loudness;
        int attributeObjects;

        AnalysisDecode(String source) {
            this.source = source;
        }
    }

    private final ThreadLocal<AnalysisDecode> analysisDecode = new ThreadLocal<>();

    private record FlexTempo(List<TahoeFlexEvent> events, List<TahoeDuration.TempoSegment> segments,
                             List<TahoeFlexEvent.StableRange> stableRanges) {}

    // Raw catalog relationship evidence only: this is not a Tahoe GenreTree.
    private record CatalogGenres(List<String> ids, List<String> parentPairs, boolean complete) {}
    private final android.util.LruCache<String, CatalogGenres> catalogGenresBySong =
            new android.util.LruCache<>(32);

    private final android.util.LruCache<String, FlexTempo> flexTempoBySong =
            new android.util.LruCache<>(16);
    /** Bar/beat fallback derived from AudioAnalysis when the flexml endpoint has
     *  no resource for one side. Real flexml data always takes precedence. */
    private final android.util.LruCache<String, FlexTempo> fallbackTempoBySong =
            new android.util.LruCache<>(16);
    /** Upgraded once the mirrored analysis HTTP stack is captured: fetches the
     *  flexml payload for a catalog id even when the app serves it from cache. */
    private volatile java.util.function.Function<String, Boolean> flexAnalysisFetch;
    /** Fetches catalog song metadata with {@code extend=supportsSmartTransitions,spatialOffsets}
     *  using any captured Apple Music catalog HTTP client/headers. */
    private volatile java.util.function.Function<String, Boolean> spatialMetaFetch;

    private static String spatialMetaUrlFor(String exampleUrl, String catalogId) {
        if (exampleUrl == null || catalogId == null || !catalogId.matches("[0-9]{1,20}")) return null;
        android.net.Uri uri = android.net.Uri.parse(exampleUrl);
        String path = uri.getEncodedPath();
        if (!"https".equals(uri.getScheme()) || path == null) return null;
        int idx = path.indexOf("/v1/catalog/");
        if (idx < 0) return null;
        int sfStart = idx + "/v1/catalog/".length();
        int sfEnd = path.indexOf('/', sfStart);
        if (sfEnd <= sfStart) return null;
        String basePath = path.substring(0, sfEnd) + "/songs";
        var builder = uri.buildUpon().encodedPath(basePath).clearQuery();
        for (String key : uri.getQueryParameterNames()) {
            if ("include".equals(key) || "extend".equals(key) || "ids".equals(key)) continue;
            for (String value : uri.getQueryParameters(key)) builder.appendQueryParameter(key, value);
        }
        builder.appendQueryParameter("ids", catalogId);
        builder.appendQueryParameter("include", "raw-genres");
        builder.appendQueryParameter("extend", "supportsSmartTransitions,spatialOffsets");
        return builder.build().toString();
    }

    private void ensureSpatialMetaForItem(Object item) {
        if (item == null) return;
        try {
            String storeId = reflectString(item, "getSubscriptionStoreId");
            ensureSpatialMetaById(storeId);
        } catch (ReflectiveOperationException ignored) {}
    }

    private void ensureSpatialMetaById(String storeId) {
        if (storeId == null || !storeId.matches("[0-9]{1,20}")) return;
        if (spatialOffsetsBySong.get(storeId) != null || spatialMetaFetched.contains(storeId)) return;
        var fetch = spatialMetaFetch;
        if (fetch != null && fetch.apply(storeId)) {
            emit("tahoe-spatial-meta-requested store=" + storeId);
        }
    }

    /** Builds a direct flexml-analysis URL for one catalog id, reusing the
     *  query parameters (storefront/language) of an observed analysis URL. */
    private static String flexAnalysisUrlFor(String exampleUrl, String catalogId) {
        if (exampleUrl == null || catalogId == null || !catalogId.matches("[0-9]{1,20}")) return null;
        android.net.Uri uri = android.net.Uri.parse(exampleUrl);
        String path = uri.getEncodedPath();
        if (!"https".equals(uri.getScheme()) || path == null) return null;
        String basePath;
        if (path.matches(".*/songs/[0-9]+/audio-analysis")) {
            basePath = path.substring(0, path.lastIndexOf("/songs/") + 6)
                    + catalogId + "/flexml-analysis";
        } else if (path.endsWith("/songs")) {
            basePath = path + "/" + catalogId + "/flexml-analysis";
        } else {
            return null;
        }
        var builder = uri.buildUpon().encodedPath(basePath).clearQuery();
        for (String key : uri.getQueryParameterNames()) {
            if ("include".equals(key) || "extend".equals(key) || "ids".equals(key)) continue;
            for (String value : uri.getQueryParameters(key)) builder.appendQueryParameter(key, value);
        }
        return builder.build().toString();
    }

    private void installFlexAnalysisProbe(ClassLoader loader) throws ReflectiveOperationException {
        HostSymbols sym = this.hostSymbols;
        Class<?> call = Class.forName(sym.okCall(), false, loader);
        Class<?> client = Class.forName(sym.okClient(), false, loader);
        Class<?> request = Class.forName(sym.okRequest(), false, loader);
        Class<?> response = Class.forName(sym.okResponse(), false, loader);
        Class<?> body = Class.forName(sym.okBody(), false, loader);
        Method newCall = exact(client, sym.okNewCallMethod(), call, request);
        Method execute = exact(call, sym.okExecuteMethod(), response);
        Method enqueue = exact(call, sym.okEnqueueMethod(), void.class, Class.forName(sym.okCallback(), false, loader));
        Method copy = request.getMethod("b");
        Method setUrl = exact(copy.getReturnType(), sym.okReqBuilderUrlMethod(), void.class, String.class);
        Method build = exact(copy.getReturnType(), "b", request);
        Method read = exact(body, "a", java.io.InputStream.class);
        var original = call.getField("b");
        var callClient = call.getField("a");
        var url = request.getField("a");
        var method = request.getField("b");
        var status = response.getField("d");
        var responseBody = response.getField("g");
        var attempted = new java.util.LinkedHashMap<String, Long>();
        var inFlight = new java.util.HashSet<String>();
        var sequence = new java.util.concurrent.atomic.AtomicInteger();
        var workers = new java.util.concurrent.ThreadPoolExecutor(1, 1, 30,
                java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.ArrayBlockingQueue<Runnable>(16), runnable -> {
                    var thread = new Thread(runnable, "am-flex-analysis");
                    thread.setDaemon(true);
                    return thread;
                }, new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
        workers.allowCoreThreadTimeOut(true);
        var lastAnalysisUrl = new java.util.concurrent.atomic.AtomicReference<String>();
        var lastAnalysisSource = new java.util.concurrent.atomic.AtomicReference<Object>();
        var lastAnalysisClient = new java.util.concurrent.atomic.AtomicReference<Object>();
        // One shared scheduler for both the mirrored app request and our own
        // proactive fetch. The template request/client come from the last real
        // analysis GET, so headers and storefront parameters are preserved.
        var scheduleFetchRef = new java.util.concurrent.atomic.AtomicReference<java.util.function.Function<String, Boolean>>();
        java.util.function.Function<String, Boolean> scheduleFetch = target -> {
            Object src = lastAnalysisSource.get();
            Object clientObj = lastAnalysisClient.get();
            if (src == null || clientObj == null || target == null) return false;
            final int requestNumber;
            synchronized (attempted) {
                Long last = attempted.get(target);
                long now = SystemClock.elapsedRealtime();
                if (inFlight.contains(target) || (last != null && now - last < 15 * 60 * 1000L)) return false;
                requestNumber = sequence.incrementAndGet();
                inFlight.add(target);
            }
            try {
                workers.execute(() -> {
                    boolean responseComplete = false;
                    boolean retryingFallback = false;
                    try {
                        Object builder = copy.invoke(src);
                        setUrl.invoke(builder, target);
                        Object flexCall = newCall.invoke(clientObj, build.invoke(builder));
                        Object reply = execute.invoke(flexCall);
                        try {
                            int code = status.getInt(reply);
                            emit("flex-analysis-response request=" + requestNumber + " status=" + code);
                            Object payload = responseBody.get(reply);
                            if (payload != null && code >= 200 && code < 300) {
                                try (var stream = (java.io.InputStream) read.invoke(payload)) {
                                    byte[] bytes = stream.readNBytes(1024 * 1024 + 1);
                                    if (bytes.length > 1024 * 1024) {
                                        emit("flex-analysis-shape skipped=body-limit");
                                    } else {
                                        String catalogId = flexCatalogId(target);
                                        int parsedMask = emitFlexAnalysisShape(new org.json.JSONObject(
                                                new String(bytes, java.nio.charset.StandardCharsets.UTF_8)),
                                                requestNumber, catalogId);
                                        if (catalogId != null) {
                                            if ((parsedMask & 1) != 0) {
                                                flexOnlineRefreshed.add(catalogId);
                                                persistFlexLocalData(catalogId, ".json", bytes);
                                            } else if ((parsedMask & 2) != 0) {
                                                persistFlexLocalData(catalogId, "_meta.json", bytes);
                                            }
                                            if ((target.contains("include=raw-genres") || target.contains("include=genres"))
                                                    && catalogGenresBySong.get(catalogId) == null) {
                                                catalogGenresBySong.put(catalogId,
                                                        new CatalogGenres(List.of(), List.of(), true));
                                                refreshCandidatePairInputs(catalogId, null);
                                            }
                                        }
                                        responseComplete = true;
                                    }
                                }
                            } else if ((code == 400 || code == 404) && target.contains("include=raw-genres")) {
                                String fallbackTarget = target.replace("include=raw-genres", "include=genres");
                                emit("flex-raw-genres-fallback request=" + requestNumber + " status=" + code);
                                var retry = scheduleFetchRef.get();
                                if (retry != null && retry.apply(fallbackTarget)) {
                                    retryingFallback = true;
                                }
                            }
                        } finally {
                            ((java.io.Closeable) reply).close();
                        }
                    } catch (Exception failure) {
                        Throwable cause = failure instanceof java.lang.reflect.InvocationTargetException
                                ? failure.getCause() : failure;
                        emit("flex-analysis-error reason=" + cause.getClass().getSimpleName());
                    } finally {
                        if (!responseComplete && !retryingFallback) {
                            String failedId = flexCatalogId(target);
                            if (failedId != null && spatialMetaFetched.add(failedId)) {
                                refreshCandidatePairInputs(failedId, null);
                            }
                        }
                        synchronized (attempted) {
                            inFlight.remove(target);
                            attempted.put(target, SystemClock.elapsedRealtime()
                                    - (responseComplete ? 0 : 14 * 60 * 1000L));
                            while (attempted.size() > 256) attempted.remove(attempted.keySet().iterator().next());
                        }
                    }
                });
                return true;
            } catch (java.util.concurrent.RejectedExecutionException full) {
                synchronized (attempted) { inFlight.remove(target); }
                emit("flex-analysis-deferred reason=queue-full request=" + requestNumber);
                return false;
            }
        };
        scheduleFetchRef.set(scheduleFetch);
        flexAnalysisFetch = storeId -> {
            String example = lastAnalysisUrl.get();
            String target = flexAnalysisUrlFor(example, storeId);
            return target != null && scheduleFetch.apply(target);
        };
        spatialMetaFetch = storeId -> {
            String example = lastAnalysisUrl.get();
            String target = spatialMetaUrlFor(example, storeId);
            return target != null && scheduleFetch.apply(target);
        };
        Hooker probe = chain -> {
            if (active) {
                Object source = original.get(chain.getThisObject());
                if ("GET".equals(method.get(source))) {
                    String requestUrl = url.get(source).toString();
                    var targets = flexAnalysisUrls(requestUrl);
                    if (!targets.isEmpty()) {
                        lastAnalysisUrl.set(requestUrl);
                        lastAnalysisSource.set(source);
                        lastAnalysisClient.set(callClient.get(chain.getThisObject()));
                    } else if (lastAnalysisUrl.get() == null
                            && requestUrl.startsWith("https://")
                            && requestUrl.contains("music.apple.com/v1/catalog/")) {
                        lastAnalysisUrl.set(requestUrl);
                        lastAnalysisSource.set(source);
                        lastAnalysisClient.set(callClient.get(chain.getThisObject()));
                    }
                    for (String target : targets) scheduleFetch.apply(target);
                }
            }
            return chain.proceed();
        };
        hook(enqueue).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(probe);
        hook(execute).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(probe);
        emit("flex-analysis-probe installed=true");
    }

    private static List<String> flexAnalysisUrls(String url) {
        android.net.Uri uri = android.net.Uri.parse(url);
        String path = uri.getEncodedPath();
        if (!"https".equals(uri.getScheme()) || path == null) return List.of();
        if (path.matches(".*/songs/[0-9]+/audio-analysis")) {
            var parts = uri.getPathSegments();
            String catalogId = parts.get(parts.size() - 2);
            var builder = uri.buildUpon().encodedPath(path.substring(0, path.lastIndexOf("/songs/") + 6))
                    .clearQuery();
            for (String key : uri.getQueryParameterNames()) {
                if ("include".equals(key) || "extend".equals(key) || "ids".equals(key)) continue;
                for (String value : uri.getQueryParameters(key)) builder.appendQueryParameter(key, value);
            }
            var collection = builder.appendQueryParameter("ids", catalogId)
                    .appendQueryParameter("include", "flexml-analysis")
                    .appendQueryParameter("extend", "supportsSmartTransitions,spatialOffsets").build();
            return flexEndpoints(collection, catalogId);
        }
        if (!path.endsWith("/songs") || !"audio-analysis".equals(uri.getQueryParameter("include"))) return List.of();
        String ids = uri.getQueryParameter("ids");
        if (ids == null || !ids.matches("[0-9]+(,[0-9]+)*")) return List.of();
        var builder = uri.buildUpon().clearQuery();
        for (String key : uri.getQueryParameterNames()) {
            if ("include".equals(key) || "extend".equals(key) || "ids".equals(key)) continue;
            for (String value : uri.getQueryParameters(key)) builder.appendQueryParameter(key, value);
        }
        var base = builder.appendQueryParameter("include", "flexml-analysis")
                .appendQueryParameter("extend", "supportsSmartTransitions,spatialOffsets").build();
        var targets = new ArrayList<String>(8);
        var catalogIds = ids.split(",", 5);
        for (int i = 0; i < Math.min(4, catalogIds.length); i++) {
            var collection = base.buildUpon().appendQueryParameter("ids", catalogIds[i]).build();
            targets.addAll(flexEndpoints(collection, catalogIds[i]));
        }
        return targets;
    }

    private static List<String> flexEndpoints(android.net.Uri collection, String catalogId) {
        var direct = collection.buildUpon().appendPath(catalogId).appendPath("flexml-analysis").clearQuery();
        for (String key : collection.getQueryParameterNames()) {
            if ("include".equals(key) || "ids".equals(key) || "extend".equals(key)) continue;
            for (String value : collection.getQueryParameters(key)) direct.appendQueryParameter(key, value);
        }
        if (FallbackPlaybackFixture.ALL_STYLES) {
            // Reuse the captured catalog request/client and its original authority.
            // 25G83/24B156 _SonicKit_MusicKit requests include[songs]=raw-genres
            // and extend[songs]=supportsSmartTransitions for full genre hierarchy
            // and smart-transition admission.
            var genres = collection.buildUpon().clearQuery();
            for (String key : collection.getQueryParameterNames()) {
                if ("include".equals(key) || "extend".equals(key)) continue;
                for (String value : collection.getQueryParameters(key)) genres.appendQueryParameter(key, value);
            }
            genres.appendQueryParameter("include", "raw-genres");
            genres.appendQueryParameter("extend", "supportsSmartTransitions,spatialOffsets");
            return List.of(collection.toString(), direct.build().toString(), genres.build().toString());
        }
        return List.of(collection.toString(), direct.build().toString());
    }

    private static String flexCatalogId(String target) {
        var uri = android.net.Uri.parse(target);
        String id = uri.getQueryParameter("ids");
        if (id != null) return id;
        var path = uri.getPathSegments();
        return path.get(path.size() - 2);
    }

    private final java.util.concurrent.atomic.AtomicBoolean contentDatabaseProbe =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** Diagnostic only: locate the app's content database and log table/column
     * names. No row bodies, credentials or headers are exported. */
    private void summarizeStoredJson(String label, String json) {
        if (json == null || json.isEmpty()) return;
        try {
            var trimmed = json.trim();
            Object root = trimmed.startsWith("[") ? new org.json.JSONArray(trimmed)
                    : new org.json.JSONObject(trimmed);
            if (root instanceof org.json.JSONObject object) {
                emit("tahoe-content-json source=" + label + " type=object keys=" + jsonKeys(object)
                        + " genres=" + summarizeGenreValue(object.opt("genres")));
                var attributes = object.optJSONObject("attributes");
                if (attributes != null)
                    emit("tahoe-content-json source=" + label + " attributesKeys=" + jsonKeys(attributes)
                            + " genres=" + summarizeGenreValue(attributes.opt("genres"))
                            + " genreNames=" + summarizeGenreValue(attributes.opt("genreNames")));
            } else if (root instanceof org.json.JSONArray array) {
                var keys = new ArrayList<String>();
                for (int i = 0; i < Math.min(3, array.length()); i++) {
                    var element = array.optJSONObject(i);
                    if (element != null) keys.add(jsonKeys(element).toString());
                }
                emit("tahoe-content-json source=" + label + " type=array length=" + array.length()
                        + " elementKeys=" + keys + " genres=" + summarizeGenreValue(array));
            }
        } catch (org.json.JSONException | RuntimeException failure) {
            emit("tahoe-content-json source=" + label
                    + " error=" + failure.getClass().getSimpleName() + " length=" + json.length());
        }
    }

    private static java.util.List<String> jsonKeys(org.json.JSONObject object) {
        var keys = new ArrayList<String>();
        for (var iterator = object.keys(); iterator.hasNext(); )
            keys.add(String.valueOf(iterator.next()));
        return keys;
    }

    private static String summarizeGenreValue(Object value) {
        if (value == null || value == org.json.JSONObject.NULL) return "absent";
        if (value instanceof org.json.JSONArray array) {
            var ids = new ArrayList<String>();
            int subgenres = 0;
            for (int i = 0; i < Math.min(8, array.length()); i++) {
                var element = array.optJSONObject(i);
                if (element == null) continue;
                String id = element.optString("id");
                if (!id.isEmpty()) ids.add(id);
                if (element.has("subgenres")) subgenres++;
            }
            return "array length=" + array.length() + " ids=" + ids + " subgenresFields=" + subgenres;
        }
        if (value instanceof org.json.JSONObject object)
            return "object keys=" + jsonKeys(object);
        return "scalar";
    }

    private void probeContentStorageDatabases(String catalogId) {
        // One-time schema dump disabled in production builds to keep diagnostic logs compact.
        contentDatabaseProbe.set(true);
    }

    private int emitFlexAnalysisShape(org.json.JSONObject response, int requestNumber, String catalogId) {
        int resources = 0;
        int events = 0;
        int timedAndScaled = 0;
        int videoTimes = 0;
        int videoScores = 0;
        int mismatchedVideoArrays = 0;
        int tahoeTempoSpans = 0;
        int[] tahoeEventsByScale = new int[4];
        int relationships = 0;
        FlexTempo songTempo = null;
        long catalogMs = -1;
        boolean parsedCatalogGenres = false;
        Boolean parsedSmartTransitionsSupport = null;
        boolean parsedSpatialMeta = false;
        for (String field : List.of("data", "included")) {
            var entries = response.optJSONArray(field);
            if (entries == null) continue;
            for (int i = 0; i < entries.length(); i++) {
                var resource = entries.optJSONObject(i);
                if (resource == null) continue;
                if ("data".equals(field) && "songs".equals(resource.optString("type"))
                        && catalogId.equals(resource.optString("id"))) {
                    var songAttributes = resource.optJSONObject("attributes");
                    if (songAttributes != null && songAttributes.opt("durationInMillis") instanceof Number duration) {
                        catalogMs = duration.longValue();
                    }
                    if (songAttributes != null && songAttributes.opt("supportsSmartTransitions") instanceof Boolean support) {
                        parsedSmartTransitionsSupport = support;
                        smartTransitionsSupportBySong.put(catalogId, support);
                        emit("tahoe-smart-transitions-support request=" + requestNumber
                                + " catalogId=" + catalogId + " supported=" + support);
                    }
                    var spatialObj = songAttributes == null ? null : songAttributes.optJSONObject("spatialOffsets");
                    var parsedSpatial = TahoeSpatialTiming.parseJson(spatialObj);
                    if ((requestNumber > 0 || parsedSpatial != null) && spatialMetaFetched.add(catalogId)) {
                        parsedSpatialMeta = true;
                    }
                    if (parsedSpatial != null) {
                        spatialOffsetsBySong.put(catalogId, parsedSpatial);
                        parsedSpatialMeta = true;
                        emit("tahoe-spatial-offsets request=" + requestNumber
                                + " catalogId=" + catalogId
                                + " closeMatch=" + parsedSpatial.isCloseMatch()
                                + " timeDriftSec=" + parsedSpatial.timeDriftSec()
                                + " startOffsetSec=" + parsedSpatial.startOffsetSec()
                                + " endOffsetSec=" + parsedSpatial.endOffsetSec()
                                + " points=" + parsedSpatial.points().size());
                    }
                    var genreNames = songAttributes == null ? null : songAttributes.optJSONArray("genreNames");
                    var songRelationships = resource.optJSONObject("relationships");
                    var rawGenres = songRelationships == null ? null : songRelationships.optJSONObject("raw-genres");
                    var genres = rawGenres != null ? rawGenres
                            : (songRelationships == null ? null : songRelationships.optJSONObject("genres"));
                    String genreSource = rawGenres != null ? "raw-genres" : (genres != null ? "genres" : "none");
                    var genreData = genres == null ? null : genres.optJSONArray("data");
                    int numericIds = 0;
                    var observedIds = new ArrayList<String>();
                    int parentIds = 0;
                    int subgenreRelationships = 0;
                    int childRelationships = 0;
                    int parentRelationships = 0;
                    var parentPairs = new ArrayList<String>();
                    var relationshipKeys = new java.util.TreeSet<String>();
                    boolean completeGenres = genreData != null && genreData.length() <= 128
                            && !genres.has("next");
                    if (genreData != null) {
                        for (int j = 0; j < Math.min(128, genreData.length()); j++) {
                            var genre = genreData.optJSONObject(j);
                            String genreId = genre == null ? "" : genre.optString("id");
                            if (genre != null && "genres".equals(genre.optString("type"))
                                    && genreId.matches("[0-9]{1,20}")) {
                                numericIds++;
                                if (!observedIds.contains(genreId)) observedIds.add(genreId);
                            } else completeGenres = false;
                            if (genre == null) continue;
                            var genreAttributes = genre.optJSONObject("attributes");
                            String parentId = genreAttributes == null ? "" : genreAttributes.optString("parentId");
                            if (parentId.matches("[0-9]{1,20}")) parentIds++;
                            if (parentId.matches("[0-9]{1,20}") && genreId.matches("[0-9]{1,20}"))
                                parentPairs.add(genreId + ":" + parentId);
                            var genreRelationships = genre.optJSONObject("relationships");
                            if (genreRelationships != null) {
                                for (var keys = genreRelationships.keys(); keys.hasNext(); )
                                    relationshipKeys.add(String.valueOf(keys.next()));
                                if (genreRelationships.optJSONObject("subgenres") != null) subgenreRelationships++;
                                if (genreRelationships.optJSONObject("children") != null) childRelationships++;
                                if (genreRelationships.optJSONObject("parent") != null) parentRelationships++;
                            }
                        }
                        if (FallbackPlaybackFixture.ALL_STYLES) {
                            parsedCatalogGenres = parsedCatalogGenres || !observedIds.isEmpty();
                            catalogGenresBySong.put(catalogId, new CatalogGenres(
                                    List.copyOf(observedIds), List.copyOf(parentPairs), completeGenres));
                            refreshCandidatePairInputs(catalogId, null);
                            emit("tahoe-catalog-genre-input request=" + requestNumber + " catalogId=" + catalogId
                                    + " ids=" + observedIds + " complete=" + completeGenres
                                    + " tree=unresolved admission=unresolved");
                            emit("tahoe-catalog-genre-hierarchy request=" + requestNumber + " catalogId=" + catalogId
                                    + " source=" + genreSource
                                    + " genreResources=" + Math.min(128, genreData.length())
                                    + " parentIds=" + parentIds
                                    + " idParentPairs=" + parentPairs
                                    + " relationshipKeys=" + relationshipKeys
                                    + " subgenreRelationships=" + subgenreRelationships
                                    + " childRelationships=" + childRelationships
                                    + " parentRelationships=" + parentRelationships
                                    + " hierarchy=" + (parentIds > 0 || subgenreRelationships > 0
                                            || childRelationships > 0 ? "observed-unparsed" : "absent")
                                    + " tree=unresolved");
                        }
                        probeContentStorageDatabases(catalogId);
                    }
                    emit("flex-catalog-genre-shape request=" + requestNumber
                            + " names=" + (genreNames == null ? -1 : genreNames.length())
                            + " relationship=" + (genres != null)
                            + " resources=" + (genreData == null ? -1 : genreData.length())
                            + " numericIds=" + numericIds);
                }
                var relations = resource.optJSONObject("relationships");
                if (relations != null && relations.has("flexml-analysis")) relationships++;
                if (!"flexml-analysis".equals(resource.optString("type"))) continue;
                resources++;
                var attributes = resource.optJSONObject("attributes");
                if (attributes == null) continue;
                var rhythm = attributes.optJSONArray("events");
                if (rhythm != null) {
                    events += rhythm.length();
                    for (int j = 0; j < rhythm.length(); j++) {
                        var event = rhythm.optJSONObject(j);
                        if (event != null && Double.isFinite(event.optDouble("time", Double.NaN))
                                && !event.isNull("timeScale")) timedAndScaled++;
                    }
                }
                var video = attributes.optJSONObject("videoEvents");
                var times = video == null ? null : video.optJSONArray("timeInSeconds");
                var scores = video == null ? null : video.optJSONArray("score");
                if (times != null) videoTimes += times.length();
                if (scores != null) videoScores += scores.length();
                if (times == null && scores == null) continue;
                if (times == null || scores == null || times.length() != scores.length()) {
                    mismatchedVideoArrays++;
                    continue;
                }
                var decoded = TahoeFlexEvent.decode(times, scores);
                for (var event : decoded) tahoeEventsByScale[event.scale()]++;
                var downbeats = TahoeFlexEvent.downbeats(decoded);
                var firstPhrase = TahoeFlexEvent.firstPhraseDownbeat(downbeats);
                var structure = TahoeFlexEvent.songStructure(decoded);
                emit("flex-analysis-downbeats request=" + requestNumber + " count=" + downbeats.size()
                        + " bars=" + structure.bars().size()
                        + " segments=" + structure.segments().size()
                        + " sections=" + structure.sections().size()
                        + " firstPhraseIndex=" + (firstPhrase == null ? -1 : firstPhrase.nonShortOrdinal())
                        + " firstPhraseBeat=" + (firstPhrase == null ? -1 : firstPhrase.eventOrdinal()));
                var spans = TahoeFlexEvent.tempoSpans(decoded);
                tahoeTempoSpans += spans.size();
                if (tahoeDuration != null) {
                    var segments = TahoeDuration.tempoSegments(spans);
                    var stableRanges = segments == null ? null : TahoeFlexEvent.stableRanges(decoded, segments);
                    if (stableRanges != null) {
                        songTempo = new FlexTempo(List.copyOf(decoded), List.copyOf(segments),
                                List.copyOf(stableRanges));
                    }
                    emit("flex-analysis-segments request=" + requestNumber + " spans=" + spans.size()
                            + " valid=" + (segments != null)
                            + " count=" + (segments == null ? 0 : segments.size())
                            + " stableRanges=" + (stableRanges == null ? -1 : stableRanges.size()));
                }
            }
        }
        int parsedMask = 0;
        if (catalogMs > 0) {
            responseDurations.put(catalogId, catalogMs);
            parsedMask |= 2;
        }
        if (parsedCatalogGenres || parsedSmartTransitionsSupport != null || parsedSpatialMeta) parsedMask |= 2;
        if (requestNumber > 0 && parsedSpatialMeta) {
            reevaluateSpatialOnMetaArrival(catalogId);
        }
        if (Boolean.FALSE.equals(parsedSmartTransitionsSupport) || parsedSpatialMeta) {
            refreshCandidatePairInputs(catalogId, null);
        }
        if (resources == 1 && songTempo != null) {
            flexTempoBySong.put(catalogId, songTempo);
            refreshFlexInput(catalogId);
            parsedMask |= 1;
        }
        resumeCandidatePair();
        emit("flex-catalog-duration request=" + requestNumber + " catalogMs=" + catalogMs
                + " planningDurationSource=" + (catalogMs > 0
                        ? "catalog-song-attributes-durationInMillis" : "unresolved")
                + " assetDurationKeptSeparate=true");
        emit("flex-analysis-shape request=" + requestNumber + " relationships=" + relationships + " resources=" + resources
                + " events=" + events + " timedAndScaled=" + timedAndScaled + " videoTimes=" + videoTimes
                + " videoScores=" + videoScores + " mismatchedVideoArrays=" + mismatchedVideoArrays
                + " tahoeShort=" + tahoeEventsByScale[0] + " tahoeMedium=" + tahoeEventsByScale[1]
                + " tahoeLong=" + tahoeEventsByScale[2] + " tahoeExtraLong=" + tahoeEventsByScale[3]
                + " tahoeTempoSpans=" + tahoeTempoSpans);
        return parsedMask;
    }

    private void installAnalysisHttpProbe(ClassLoader loader) throws ReflectiveOperationException {
        HostSymbols sym = this.hostSymbols;
        Class<?> builder = Class.forName(sym.okResponseBuilder(), false, loader);
        Class<?> response = Class.forName(sym.okResponse(), false, loader);
        Class<?> body = Class.forName(sym.okBody(), false, loader);
        Class<?> request = Class.forName(sym.okRequest(), false, loader);
        var requestField = response.getField("a");
        var urlField = request.getField("a");
        var bodyField = response.getField("g");
        var statusField = response.getField("d");
        var networkField = response.getField("h");
        var cacheField = response.getField("j");
        var origins = new java.util.WeakHashMap<Object, String>();
        Method build = exact(builder, "a", response);
        Method read = exact(body, sym.okBodyStringMethod(), String.class);
        Method stream = exact(body, "a", java.io.InputStream.class);
        Class<?> sequence = Class.forName(sym.seqClass(), false, loader);
        Method decode = exact(Class.forName(sym.jvmStreamsClass(), false, loader), sym.jvmStreamsDecodeMethod(), sequence,
                Class.forName(sym.jsonStreamParamClass(), false, loader), java.io.InputStream.class,
                Class.forName(sym.deserStrategyClass(), false, loader), Class.forName(sym.decodeSeqModeClass(), false, loader));
        Method consume = Class.forName(sym.seqHelperClass(), false, loader).getMethod(sym.seqConsumeMethod(), sequence);
        if (consume.getReturnType() != Object.class) throw new NoSuchMethodException(sym.seqConsumeMethod());
        hook(build).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            if (!active) return result;
            String url = urlField.get(requestField.get(result)).toString();
            if (!url.contains("/songs") || !url.contains("audio-analysis")) return result;
            Object responseBody = bodyField.get(result);
            boolean cached = cacheField.get(result) != null;
            boolean network = networkField.get(result) != null;
            if (cached || network) {
                String source = cached ? (network ? "revalidated-cache" : "http-cache") : "network";
                emit("analysis-http-response source=" + source + " status=" + statusField.getInt(result)
                        + " hasBody=" + (responseBody != null));
                if (responseBody != null) {
                    synchronized (origins) {
                        origins.put(responseBody, source);
                    }
                }
            }
            return result;
        });
        hook(read).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            String source;
            synchronized (origins) {
                source = origins.remove(chain.getThisObject());
            }
            if (source != null && result instanceof String json) {
                emit("analysis-http source=" + source
                        + " vocalActivityKey=" + json.contains("\"vocalActivity\"")
                        + " vocalActivitiesKey=" + json.contains("\"vocalActivities\"")
                        + " loudnessCurveKey=" + json.contains("\"loudnessCurve\""));
            }
            return result;
        });
        hook(stream).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            synchronized (origins) {
                String source = origins.get(chain.getThisObject());
                if (source != null && result != null) origins.put(result, source);
            }
            return result;
        });
        hook(decode).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            synchronized (origins) {
                String source = origins.remove(chain.getArg(1));
                if (source != null && result != null) origins.put(result, source);
            }
            return result;
        });
        hook(consume).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            String source;
            synchronized (origins) {
                source = origins.remove(chain.getArg(0));
            }
            if (source == null) return chain.proceed();
            AnalysisDecode previous = analysisDecode.get();
            AnalysisDecode current = new AnalysisDecode(source);
            analysisDecode.set(current);
            try {
                Object result = chain.proceed();
                emit("analysis-http-stream source=" + current.source + " vocalKey=" + current.vocals
                        + " loudnessCurveKey=" + current.loudness
                        + " attributeObjects=" + current.attributeObjects);
                return result;
            } finally {
                if (previous == null) analysisDecode.remove();
                else analysisDecode.set(previous);
            }
        });
    }

    private final android.util.LruCache<String, List<TahoeVocalInterval>> vocalsByAnalysisId =
            new android.util.LruCache<>(128);

    private List<TahoeVocalInterval> vocalsFor(String analysisId) {
        if (analysisId == null) return null;
        List<TahoeVocalInterval> intervals = vocalsByAnalysisId.get(analysisId);
        if (intervals == null && loadVocalsLocalDataIfPresent(analysisId)) {
            intervals = vocalsByAnalysisId.get(analysisId);
        }
        return intervals;
    }

    private boolean loadVocalsLocalDataIfPresent(String analysisId) {
        if (analysisId == null || !analysisId.matches("[0-9]{1,20}")) return false;
        if (vocalsByAnalysisId.get(analysisId) != null) return true;
        java.io.File dir = flexLocalDataDir;
        if (dir == null || !vocalDiskChecked.add(analysisId)) return false;
        java.io.File file = new java.io.File(dir, analysisId + "_vocals.json");
        if (!file.isFile()) return false;
        long len = file.length();
        if (len <= 0 || len > 1024 * 1024) return false;
        try {
            byte[] bytes = java.nio.file.Files.readAllBytes(file.toPath());
            org.json.JSONArray entries = new org.json.JSONArray(
                    new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
            List<TahoeVocalInterval> decoded = new ArrayList<>(entries.length());
            for (int i = 0; i < entries.length(); i++) {
                org.json.JSONArray tuple = entries.getJSONArray(i);
                if (tuple.length() != 3) return false;
                double start = tuple.getDouble(0);
                double end = tuple.getDouble(1);
                double rawStrength = tuple.getDouble(2);
                int strength = (int) rawStrength;
                if (!Double.isFinite(start) || !Double.isFinite(end) || !Double.isFinite(rawStrength)
                        || start < 0 || end <= start || rawStrength != strength || strength < 0 || strength >= 5) {
                    return false;
                }
                decoded.add(new TahoeVocalInterval(start, end, strength));
            }
            vocalsByAnalysisId.put(analysisId, List.copyOf(decoded));
            vocalDiskChecked.remove(analysisId);
            emit("tahoe-vocal-local-hit id=" + analysisId + " intervals=" + decoded.size());
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void persistVocalsLocalData(String analysisId, List<TahoeVocalInterval> intervals) {
        java.io.File dir = flexLocalDataDir;
        if (dir == null || analysisId == null || !analysisId.matches("[0-9]{1,20}")
                || intervals == null) return;
        List<TahoeVocalInterval> copy = List.copyOf(intervals);
        Thread thread = new Thread(() -> {
            try {
                org.json.JSONArray payload = new org.json.JSONArray();
                for (TahoeVocalInterval interval : copy) {
                    org.json.JSONArray tuple = new org.json.JSONArray();
                    tuple.put(interval.startSeconds());
                    tuple.put(interval.endSeconds());
                    tuple.put(interval.strength());
                    payload.put(tuple);
                }
                byte[] bytes = payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                if (bytes.length == 0 || bytes.length > 1024 * 1024) return;
                if (!dir.isDirectory() && !dir.mkdirs()) return;
                java.io.File dst = new java.io.File(dir, analysisId + "_vocals.json");
                if (dst.isFile() && dst.length() == bytes.length) {
                    try {
                        byte[] existing = java.nio.file.Files.readAllBytes(dst.toPath());
                        if (java.util.Arrays.equals(existing, bytes)) {
                            vocalDiskChecked.remove(analysisId);
                            emit("tahoe-vocal-local-unchanged id=" + analysisId
                                    + " intervals=" + copy.size() + " bytes=" + bytes.length);
                            return;
                        }
                    } catch (Exception ignored) {
                        // Fall through to replace.
                    }
                }
                java.io.File tmp = new java.io.File(dir, analysisId + "_vocals.json.tmp");
                try (var out = new java.io.FileOutputStream(tmp, false)) {
                    out.write(bytes);
                }
                if (!tmp.renameTo(dst)) {
                    try (var out = new java.io.FileOutputStream(dst, false)) {
                        out.write(bytes);
                    }
                    tmp.delete();
                }
                vocalDiskChecked.remove(analysisId);
                emit("tahoe-vocal-local-updated id=" + analysisId
                        + " intervals=" + copy.size() + " bytes=" + bytes.length);
            } catch (Exception ignored) {
                // Best effort only.
            }
        }, "am-vocal-local-save");
        thread.setDaemon(true);
        thread.start();
    }

    private void installAnalysisKeyProbe(ClassLoader loader) throws ReflectiveOperationException {
        HostSymbols sym = this.hostSymbols;
        Class<?> descriptor = Class.forName(sym.serialDescriptorClass(), false, loader);
        Class<?> json = Class.forName(sym.jsonClass(), false, loader);
        Class<?> names = Class.forName(sym.jsonNamesMapClass(), false, loader);
        Method serialName = exact(descriptor, "h", String.class);
        Class<?> tree = Class.forName(sym.jsonTreeDecoderClass(), false, loader);
        Class<?> jsonObject = Class.forName(sym.jsonObjectClass(), false, loader);
        var objectField = tree.getField("g");
        var members = jsonObject.getField("a");
        Method finishTree = exact(tree, sym.jsonTreeEndMethod(), void.class, descriptor);
        hook(finishTree).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            AnalysisDecode current = analysisDecode.get();
            if ((TARGET + ".mediaapi.models.AudioAnalysis")
                    .equals(serialName.invoke(chain.getArg(0)))) {
                Object object = objectField.get(chain.getThisObject());
                if (members.get(object) instanceof java.util.Map<?, ?> entity
                        && jsonObject.isInstance(entity.get("attributes"))
                        && members.get(entity.get("attributes")) instanceof java.util.Map<?, ?> fields) {
                    boolean hasVocalField = fields.containsKey("vocalActivity")
                            || fields.containsKey("vocalActivities");
                    if (current != null || hasVocalField) {
                        String source = current != null ? current.source : "untracked";
                        if (current != null) {
                            current.attributeObjects++;
                            current.vocals |= hasVocalField;
                            current.loudness |= fields.containsKey("loudnessCurve");
                            Object phrases = fields.get("phrases");
                            int phraseCount = -1;
                            int phraseBounds = 0;
                            if (phrases instanceof List<?> entries) {
                                phraseCount = entries.size();
                                for (Object entry : entries) {
                                    if (jsonObject.isInstance(entry)
                                            && members.get(entry) instanceof java.util.Map<?, ?> interval
                                            && interval.containsKey("startInMilliseconds")
                                            && interval.containsKey("endInMilliseconds")) {
                                        phraseBounds++;
                                    }
                                }
                            }
                            emit("analysis-phrase-shape source=" + source
                                    + " phraseKey=" + fields.containsKey("phrases")
                                    + " phrases=" + phraseCount + " withBounds=" + phraseBounds);
                        } else if (vocalStreamMissedLogged.compareAndSet(false, true)) {
                            emit("analysis-http-stream-missed source=untracked");
                        }
                        String id = String.valueOf(entity.get("id"));
                        if (id.matches("\"[0-9]+\"")) {
                            id = id.substring(1, id.length() - 1);
                            vocalsByAnalysisId.remove(id);
                        } else {
                            id = null;
                        }
                        for (String key : List.of("vocalActivity", "vocalActivities")) {
                            if (!fields.containsKey(key)) continue;
                            Object value = fields.get(key);
                            int intervals = -1;
                            int complete = 0;
                            int validTimes = 0;
                            int unknownStrength = 0;
                            int[] strengths = new int[5];
                            int[] alternateStrengths = new int[4];
                            List<TahoeVocalInterval> decoded = new ArrayList<>();
                            if (value instanceof List<?> entries) {
                                intervals = entries.size();
                                for (Object entry : entries) {
                                    if (jsonObject.isInstance(entry)
                                            && members.get(entry) instanceof java.util.Map<?, ?> interval
                                            && interval.containsKey("startInMilliseconds")
                                            && interval.containsKey("endInMilliseconds")
                                            && interval.containsKey("strength")) {
                                        complete++;
                                        double start = Double.NaN;
                                        double end = Double.NaN;
                                        try {
                                            start = Double.parseDouble(String.valueOf(interval.get("startInMilliseconds")));
                                            end = Double.parseDouble(String.valueOf(interval.get("endInMilliseconds")));
                                            if (Double.isFinite(start) && Double.isFinite(end) && start >= 0 && end > start) {
                                                validTimes++;
                                            }
                                        } catch (NumberFormatException ignored) {
                                            // Count malformed or nonnumeric intervals without logging their values.
                                        }
                                        int bucket = switch (String.valueOf(interval.get("strength"))) {
                                            case "\"veryLow\"" -> 0;
                                            case "\"low\"" -> 1;
                                            case "\"medium\"" -> 2;
                                            case "\"high\"" -> 3;
                                            case "\"veryHigh\"" -> 4;
                                            case "\"very-low\"" -> 5;
                                            case "\"very-high\"" -> 6;
                                            case "\"very_low\"" -> 7;
                                            case "\"very_high\"" -> 8;
                                            default -> -1;
                                        };
                                        if (bucket < 0) unknownStrength++;
                                        else if (bucket < strengths.length) strengths[bucket]++;
                                        else alternateStrengths[bucket - strengths.length]++;
                                        int tahoeStrength = bucket == 5 ? 0 : bucket == 6 ? 4 : bucket;
                                        if (tahoeStrength >= 0 && tahoeStrength < 5
                                                && Double.isFinite(start) && Double.isFinite(end)
                                                && start >= 0 && end > start) {
                                            decoded.add(new TahoeVocalInterval(start / 1000.0, end / 1000.0, tahoeStrength));
                                        }
                                    }
                                }
                            }
                            if (id != null && decoded.size() == intervals) {
                                List<TahoeVocalInterval> copy = List.copyOf(decoded);
                                vocalsByAnalysisId.put(id, copy);
                                persistVocalsLocalData(id, copy);
                                refreshCandidatePairInputs(null, id);
                            }
                            emit("analysis-vocal-join eligible=" + (id != null && decoded.size() == intervals));
                            emit("analysis-vocal-shape source=" + source + " field=" + key
                                    + " intervals=" + intervals + " completeKeys=" + complete
                                    + " validTimes=" + validTimes + " unknownStrength=" + unknownStrength
                                    + " strengthCounts=" + java.util.Arrays.toString(strengths).replace(" ", "")
                                    + " alternateCounts=" + java.util.Arrays.toString(alternateStrengths).replace(" ", ""));
                        }
                    }
                }
            }
            return chain.proceed();
        });
        Method lookup = exact(names, "a", int.class, descriptor, json, String.class);
        Class<?> holder = Class.forName(sym.analysisHolderClass(), false, loader);
        Class<?> analysis = Class.forName(TARGET + ".mediaapi.models.AudioAnalysis", false, loader);
        Method readCache = exact(holder, "e", analysis, String.class);
        Class<?> beats = Class.forName(TARGET + ".mediaapi.models.audioanalysis.attributes.Beats", false, loader);
        Method getBeats = exact(analysis, "getBeats", beats);
        Method getBeatTimes = exact(beats, "getBeatsInMilliseconds", Integer[].class);
        Method getBarTimes = exact(beats, "getBarsInMilliseconds", Integer[].class);
        Class<?> requestSource = Class.forName(sym.analysisRequestSourceClass(), false, loader);
        Class<?> continuation = Class.forName(sym.analysisContinuationClass(), false, loader);
        Method fetchAnalysis = exact(holder, "c", Object.class,
                List.class, requestSource, boolean.class, continuation);
        ThreadLocal<java.util.Set<?>> fetchIds = new ThreadLocal<>();
        android.util.LruCache<String, Long> refreshAttempts = new android.util.LruCache<>(128);
        hook(fetchAnalysis).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            if (!active || Boolean.TRUE.equals(chain.getArg(2))
                    || !(chain.getArg(0) instanceof List<?> ids)) return chain.proceed();
            java.util.Set<?> previous = fetchIds.get();
            fetchIds.set(new java.util.HashSet<>(ids));
            try {
                return chain.proceed();
            } finally {
                if (previous == null) fetchIds.remove();
                else fetchIds.set(previous);
            }
        });
        ThreadLocal<Boolean> readingCache = new ThreadLocal<>();
        hook(readCache).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Boolean previous = readingCache.get();
            readingCache.set(true);
            try {
                Object result = chain.proceed();
                if (active && result != null && chain.getArg(0) instanceof String analysisId) {
                    List<TahoeVocalInterval> intervals = vocalsFor(analysisId);
                    java.util.Set<?> requested = fetchIds.get();
                    if (intervals == null && requested != null && requested.contains(analysisId)
                            && !"0".equals(analysisId)) {
                        long now = SystemClock.elapsedRealtime();
                        synchronized (refreshAttempts) {
                            Long last = refreshAttempts.get(analysisId);
                            if (last == null || now - last >= 15 * 60 * 1000L) {
                                refreshAttempts.put(analysisId, now);
                                emit("analysis-vocal-refresh queued=true");
                                // Only the repository's request selection sees a miss.
                                return null;
                            }
                        }
                    }
                    emit("analysis-vocal-cache hit=" + (intervals != null)
                            + " intervals=" + (intervals == null ? -1 : intervals.size()));
                    if (intervals != null) {
                        try {
                            probeTahoeVocals(intervals, getBeats.invoke(result), getBeatTimes, getBarTimes, "analysis-cache");
                        } catch (ReflectiveOperationException | LinkageError failure) {
                            emit("tahoe-vocal-shadow-error reason=" + failure.getClass().getSimpleName());
                        }
                    }
                }
                return result;
            } finally {
                if (previous == null) readingCache.remove();
                else readingCache.set(previous);
            }
        });
        hook(lookup).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            if (!active) return result;
            Object key = chain.getArg(2);
            if (("vocalActivity".equals(key) || "vocalActivities".equals(key)
                    || "loudnessCurve".equals(key))
                    && (TARGET + ".mediaapi.models.internals.Attributes")
                    .equals(serialName.invoke(chain.getArg(0)))) {
                AnalysisDecode current = analysisDecode.get();
                boolean cached = Boolean.TRUE.equals(readingCache.get());
                if (current != null && !cached) {
                    if ("loudnessCurve".equals(key)) current.loudness = true;
                    else current.vocals = true;
                }
                emit("analysis-key field=" + key + " recognized=" + !Integer.valueOf(-3).equals(result)
                        + " source=" + (cached ? "analysis-cache" : current == null ? "unclassified" : current.source));
            }
            return result;
        });
    }

    private void probeTahoeVocals(List<TahoeVocalInterval> vocals, Object grid, Method getBeatTimes,
                                  Method getBarTimes, String source) throws ReflectiveOperationException {
        if (tahoeDuration == null || vocals == null) return;
        Integer[] beatTimes = grid == null ? null : (Integer[]) getBeatTimes.invoke(grid);
        Integer[] barTimes = grid == null ? null : (Integer[]) getBarTimes.invoke(grid);
        if (beatTimes == null || barTimes == null) {
            emit("tahoe-vocal-candidates-skipped source=" + source
                    + " intervals=" + vocals.size()
                    + " hasBeats=" + (beatTimes != null) + " hasBars=" + (barTimes != null));
            return;
        }

        // Tahoe considers all vocals from time zero through the lead beat. The
        // validated strengths are 0-4, so the first qualifying interval sets the threshold.
        double firstSignificantSeconds = Double.POSITIVE_INFINITY;
        for (TahoeVocalInterval interval : vocals) {
            if (interval.startSeconds() < firstSignificantSeconds
                    && TahoeDuration.significantVocalInterval(interval.startSeconds(),
                            interval.endSeconds(), interval.strength(), interval.startSeconds())) {
                firstSignificantSeconds = interval.startSeconds();
            }
        }
        boolean hasPenalty = TahoeDuration.vocalScoreFactor(true) < TahoeDuration.vocalScoreFactor(false);

        int beatIndex = 0;
        int candidates = 0;
        int penalized = 0;
        int firstPenalizedCandidate = -1;
        for (Integer bar : barTimes) {
            if (bar == null) continue;
            while (beatIndex < beatTimes.length
                    && (beatTimes[beatIndex] == null || beatTimes[beatIndex] < bar)) {
                beatIndex++;
            }
            if (beatIndex == beatTimes.length) break;
            if (beatIndex < 4 || !bar.equals(beatTimes[beatIndex])) continue;
            Integer leadBeat = beatTimes[beatIndex - 4];
            if (leadBeat == null || leadBeat < 0 || leadBeat >= bar) continue;

            if (hasPenalty && leadBeat / 1000.0 >= firstSignificantSeconds) {
                if (firstPenalizedCandidate < 0) firstPenalizedCandidate = candidates;
                penalized++;
            }
            candidates++;
        }
        emit("tahoe-vocal-candidates source=" + source + " intervals=" + vocals.size()
                + " candidates=" + candidates + " penalized=" + penalized
                + " firstPenalizedCandidate=" + firstPenalizedCandidate);
    }

    private void installFeatureProbe(ClassLoader loader, Class<?> fade, Class<?> analysis)
            throws ReflectiveOperationException {
        Class<?> feature = Class.forName(TARGET + ".renderer.javanative.Feature$FeatureNativePtr", false, loader);
        String attributes = TARGET + ".mediaapi.models.audioanalysis.attributes.";
        Class<?> beats = Class.forName(attributes + "Beats", false, loader);
        Class<?> curve = Class.forName(attributes + "LoudnessCurve", false, loader);
        Method prepare = exact(fade, "prepareFeature", feature, analysis, long.class);
        Method getBeats = exact(analysis, "getBeats", beats);
        Method getBeatTimes = exact(beats, "getBeatsInMilliseconds", Integer[].class);
        Method getBarTimes = exact(beats, "getBarsInMilliseconds", Integer[].class);
        Method getAnalysisId = analysis.getMethod("getId");
        Method getCurve = exact(analysis, "getLoudnessCurve", curve);
        Method getValues = exact(curve, "getValue", Float[].class);
        hook(prepare).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            if (!active) return result;
            Object input = chain.getArg(0);
            try {
                Object grid = input == null ? null : getBeats.invoke(input);
                Object loudness = input == null ? null : getCurve.invoke(input);
                String analysisId = input == null ? null : (String) getAnalysisId.invoke(input);
                List<TahoeVocalInterval> vocals = vocalsFor(analysisId);
                probeTahoeVocals(vocals, grid, getBeatTimes, getBarTimes, "feature");
                int sampleCount = arrayLength(getValues, loudness);
                long durationMs = (Long) chain.getArg(1);
                double frequency = tahoeDuration == null ? 0.0
                        : tahoeDuration.loudnessFrequency(sampleCount, durationMs);
                emit("feature-input analysis=" + (input != null)
                        + " beats=" + arrayLength(getBeatTimes, grid)
                        + " bars=" + arrayLength(getBarTimes, grid)
                        + " vocals=" + (vocals == null ? -1 : vocals.size())
                        + " loudness=" + sampleCount
                        + " durationArg=" + durationMs
                        + " tahoeLoudnessHz=" + frequency);
            } catch (Exception | LinkageError failure) {
                emit("feature-input-error reason=" + failure.getClass().getSimpleName());
            }
            return result;
        });
    }

    private static final class ScheduledSinkRate {
        final TahoeDuration.ScheduleLane lane;
        final long offsetUs;
        final Object baseline;
        final boolean outgoing;
        TahoeDuration.ScheduleStep last;
        boolean started;
        int updates;
        Object sonic;
        float sonicRate;
        TahoePcmHistory history;
        Object currentSink;
        boolean nativeStarted;
        boolean nativeSkipLogged;

        ScheduledSinkRate(TahoeDuration.ScheduleLane lane, long offsetUs, Object baseline, boolean outgoing) {
            this.lane = lane;
            this.offsetUs = offsetUs;
            this.baseline = baseline;
            this.outgoing = outgoing;
        }
    }

    private void showTransitionToast(TahoeDuration.ScheduleLane lane) {
        String message = String.format(Locale.ROOT, "进入过渡\n前一首加速倍率 %.3f× → %.3f×",
                lane.firstRate(), lane.lastRate());
        showTransitionToast(message);
    }

    private void showTransitionToast(String message) {
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                Toast.makeText(application, message, Toast.LENGTH_SHORT).show();
                emit("tahoe-transition-toast queued=true");
            } catch (RuntimeException failure) {
                emit("tahoe-transition-toast-error reason=" + failure.getClass().getSimpleName());
            }
        });
    }

    private static final class NativePitchClock {
        long checkpointUs;
        final TahoePcmClock clock;
        boolean bound;
        boolean reportedCorrection;
        boolean stale;

        NativePitchClock(long checkpointUs, TahoePcmClock clock) {
            this.checkpointUs = checkpointUs;
            this.clock = clock;
        }
    }

    private static final class IncomingBuffer {
        final int period;
        final long rendererOffsetUs;
        final TahoeDuration.ScheduleLane lane;
        java.lang.ref.WeakReference<Object> clockOwner;
        long releaseUs;
        long armedAtNs;
        long expectedFirstSongUs;
        boolean retainedInitialFlush;
        boolean waited;
        boolean firstReported;
        ClockObservation smartClock;
        boolean smartPlacementReported;
        TahoeDuration.SmartAutomation smartGain;
        SmartIncomingVolume smartVolume;
        ByteBuffer lastSmartGainBuffer;
        long lastSmartGainPresentationUs;
        int a2dpTrackId;
        long a2dpHeadUs = Long.MIN_VALUE;
        long a2dpHeadReadNs;
        int a2dpHeadUpdates;

        IncomingBuffer(int period, long rendererOffsetUs, TahoeDuration.ScheduleLane lane) {
            this.period = period;
            this.rendererOffsetUs = rendererOffsetUs;
            this.lane = lane;
        }
    }

    private void installIncomingBufferProbe(ClassLoader loader, Class<?> fade, Class<?> period, Class<?> player,
                                            Method rendererIndex) throws ReflectiveOperationException {
        String audio = "com.google.android.exoplayer2.audio.";
        Class<?> renderer = Class.forName(TARGET + ".playback.renderer.SVAudioRendererV2", false, loader);
        Class<?> sink = Class.forName(audio + "DefaultAudioSink", false, loader);
        var renderers = fade.getDeclaredField("renderers");
        var audioSink = renderer.getDeclaredField("audioSink");
        FADE_RENDERERS_FIELD = renderers;
        RENDERER_AUDIO_SINK_FIELD = audioSink;
        Class<?> mcRendererRef = null;
        try {
            Class<?> mcRenderer = Class.forName(audio + "MediaCodecAudioRenderer", false, loader);
            mcRendererRef = mcRenderer;
            var mcAudioSink = mcRenderer.getDeclaredField("audioSink");
            mcAudioSink.setAccessible(true);
            MEDIA_CODEC_AUDIO_SINK_FIELD = mcAudioSink;
            Method mcOnStreamChanged = null;
            for (Class<?> cur = mcRenderer; cur != null && mcOnStreamChanged == null; cur = cur.getSuperclass()) {
                for (Method m : cur.getDeclaredMethods()) {
                    if (m.getName().equals("onStreamChanged")
                            && m.getParameterCount() >= 2
                            && m.getParameterTypes()[1] == long.class) {
                        mcOnStreamChanged = m;
                        break;
                    }
                }
            }
            if (mcOnStreamChanged != null) {
                mcOnStreamChanged.setAccessible(true);
                hook(mcOnStreamChanged).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object rendererObject = chain.getThisObject();
                    try {
                        Object s = audioSinkOf(rendererObject);
                        if (s != null) SINK_CHANNELS.remove(s);
                    } catch (ReflectiveOperationException | RuntimeException ignored) {}
                    long offsetUs = (Long) chain.getArg(1);
                    TahoeAudioProcessor processor = TahoeAudioProcessor.forOwner(rendererObject);
                    if (processor != null) {
                        processor.setRendererOffset(offsetUs);
                        emit("tahoe-dsp-stream-offset serial=" + processor.serial()
                                + " kind=media-codec-audio offsetUs=" + offsetUs);
                    }
                    return chain.proceed();
                });
            }
        } catch (ReflectiveOperationException | RuntimeException failure) {
            emit("tahoe-media-codec-renderer-hook-skip reason=" + failure.getClass().getSimpleName());
        }
        final Class<?> mcRendererClass = mcRendererRef;
        TahoeAudioProcessor.setConfigureListener(this::onProcessorConfigured);
        var soundCheckEnabled = renderer.getDeclaredField("isSoundCheckEnabled");
        var soundCheckGain = renderer.getDeclaredField("soundCheckGain");
        var playbackClock = player.getDeclaredField("rendererPositionUs");
        playbackClock.setAccessible(true);
        renderers.setAccessible(true);
        audioSink.setAccessible(true);
        soundCheckEnabled.setAccessible(true);
        soundCheckGain.setAccessible(true);
        Method offset = period.getMethod("getRendererOffset");
        offset.setAccessible(true);
        Class<?> item = loader.loadClass(TARGET + ".playback.model.PlayerMediaItem");
        Method periodItem = exact(fade, "getPlayerMediaItemFromPeriodHolder", item, period);
        periodItem.setAccessible(true);
        Method attach = exact(fade, "prepareForCrossFade", void.class, period, period);
        Method buffer = exact(sink, "handleBuffer", boolean.class, ByteBuffer.class, long.class);
        var smartSinks = java.util.Collections.synchronizedMap(new WeakHashMap<Object, SmartSinkBinding>());
        var smartOutgoing = java.util.Collections.synchronizedMap(new WeakHashMap<Object, SmartOutgoing>());
        var smartOutgoingStarted = java.util.Collections.synchronizedSet(
                java.util.Collections.newSetFromMap(new WeakHashMap<Object, Boolean>()));
        var smartVolumes = new WeakHashMap<Object, SmartIncomingVolume>();
        var smartEarlySinks = new WeakHashMap<Object, SmartEarlyBinding>();
        Method periodTime = exact(period, "toPeriodTime", long.class, long.class);
        Method smartBuffered = exact(period, "getBufferedPositionUs", long.class);
        WeakHashMap<Object, GainClockTrace> gainClocks = new WeakHashMap<>();
        WeakHashMap<Object, GainClockTrace> outgoingGainSinks = new WeakHashMap<>();
        WeakHashMap<Object, GainClockTrace> incomingPhaseSinks = new WeakHashMap<>();
        var positionTracker = sink.getDeclaredField("audioTrackPositionTracker");
        positionTracker.setAccessible(true);
        SINK_POSITION_TRACKER_FIELD = positionTracker;
        var outputTrack = sink.getDeclaredField("audioTrack");
        SINK_AUDIO_TRACK_FIELD = outputTrack;
        outputTrack.setAccessible(true);
        var sinkOutputBuffer = sink.getDeclaredField("outputBuffer");
        sinkOutputBuffer.setAccessible(true);
        var tunneling = sink.getDeclaredField("tunneling");
        tunneling.setAccessible(true);
        var stoppedOutput = sink.getDeclaredField("stoppedAudioTrack");
        stoppedOutput.setAccessible(true);
        Method writtenFrames = exact(sink, "getWrittenFrames", long.class);
        writtenFrames.setAccessible(true);
        var outputStartMediaUs = sink.getDeclaredField("startMediaTimeUs");
        var outputStartState = sink.getDeclaredField("startMediaTimeState");
        var outputParametersPosition = sink.getDeclaredField("playbackParametersPositionUs");
        var outputParametersOffset = sink.getDeclaredField("playbackParametersOffsetUs");
        var controllingFade = player.getDeclaredField("audioFadeControl");
        var outputProcessorChain = sink.getDeclaredField("audioProcessorChain");
        Method skippedFrames = outputProcessorChain.getType().getMethod("getSkippedOutputFrameCount");
        skippedFrames.setAccessible(true);
        for (var field : List.of(outputStartMediaUs, outputStartState,
                outputParametersPosition, outputParametersOffset, controllingFade,
                outputProcessorChain)) field.setAccessible(true);
        Method trackPosition = exact(positionTracker.getType(), "getCurrentPositionUs", long.class, boolean.class);
        trackPosition.setAccessible(true);
        TRACK_POSITION_METHOD = trackPosition;
        Method sinkPosition = exact(sink, "getCurrentPositionUs", long.class, boolean.class);
        sinkPosition.setAccessible(true);
        WeakHashMap<Object, FilterClockPreview> filterClockPreviews = new WeakHashMap<>();
        ThreadLocal<long[]> filterClockSample = new ThreadLocal<>();
        var gainCadence = fade.getDeclaredField("msBetweenMessages");
        gainCadence.setAccessible(true);
        var sinkVolume = sink.getDeclaredField("volume");
        sinkVolume.setAccessible(true);
        // -----------------------------------------------------------------
        // The host owns the two-renderer lifecycle; this method only installs
        // the PTS anchor, per-renderer DSP arming, and the gain value provider.
        // -----------------------------------------------------------------
        hook(exact(sink, "configure", void.class, int.class, int.class, int.class, int.class,
                int[].class, int.class, int.class))
                .setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object owner = chain.getThisObject();
                    Object result = chain.proceed();
                    int encoding = (Integer) chain.getArg(0);
                    int channels = (Integer) chain.getArg(1);
                    int rate = (Integer) chain.getArg(2);
                    String format = TahoeAudioQuality.encodingName(encoding) + "/" + rate + "/" + channels;
                    SINK_FORMATS.put(owner, format);
                    SINK_CHANNELS.put(owner, channels);
                            AudioTrack track = (AudioTrack) outputTrack.get(owner);
                    emit("tahoe-sink-configure object=" + id(owner) + " format=" + format
                            + " track=" + (track == null ? "none" : id(track))
                            + " playState=" + (track == null ? -1 : track.getPlayState()));
                    return result;
                });
        hook(exact(sink, "initialize", void.class, long.class))
                .setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object owner = chain.getThisObject();
                    Object result = chain.proceed();
                    AudioTrack track = (AudioTrack) outputTrack.get(owner);
                    emit("tahoe-entrance-sink-initialize sink=" + id(owner)
                            + " track=" + (track == null ? "none" : id(track))
                            + " presentationUs=" + chain.getArg(0));
                    return result;
                });
        // The sink's handleBuffer is the only place that carries a media PTS
        // immediately before the AudioProcessor chain runs. Publish it for the
        // DSP so automation is evaluated on media time, never on wall clock.
        hook(buffer).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object owner = chain.getThisObject();
            TahoeAudioProcessor processor = SINK_PROCESSORS.get(owner);
            if (processor != null) {
                try {
                    AudioTrack track = (AudioTrack) outputTrack.get(owner);
                    if (track != null) TRACK_PROCESSORS.put(track, processor);
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // Binding is best-effort; the play() hook has a second path.
                }
            }
            TahoeAudioProcessor.setBlockPts((Long) chain.getArg(1));
            try {
                return chain.proceed();
            } finally {
                TahoeAudioProcessor.clearBlockPts();
            }
        });
        hook(exact(sink, "flush", void.class)).setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    TahoeAudioProcessor.clearBlockPts();
                    return chain.proceed();
                });
        // Renderer.onStreamChanged(Format[], offsetUs) is the native point where
        // a new period's renderer offset becomes known. Refresh it and re-anchor
        // so a period switch cannot inherit the previous track's offset.
        Method onStreamChanged = java.util.Arrays.stream(renderer.getMethods())
                .filter(method -> method.getName().equals("onStreamChanged")
                        && method.getParameterCount() == 2
                        && method.getParameterTypes()[1] == long.class)
                .findFirst().orElse(null);
        if (onStreamChanged != null) {
            hook(onStreamChanged).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object rendererObject = chain.getThisObject();
                Object s = audioSinkOf(rendererObject);
                if (s != null) SINK_CHANNELS.remove(s);
                long offsetUs = (Long) chain.getArg(1);
                TahoeAudioProcessor processor = TahoeAudioProcessor.forOwner(rendererObject);
                if (processor != null) {
                    processor.setRendererOffset(offsetUs);
                    emit("tahoe-dsp-stream-offset serial=" + processor.serial()
                            + " offsetUs=" + offsetUs);
                }
                return chain.proceed();
            });
        }
        // prepareForCrossFade is called immediately before the native fade
        // starts; arm the per-renderer DSP here without touching gain.
        cachedRenderersField = renderers;
        cachedRendererIndex = rendererIndex;
        cachedAudioSinkField = audioSink;
        cachedTrackField = outputTrack;
        hook(attach).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            Object incoming = chain.getArg(1);
            if (active && incoming != null) {
                armProcessorTransition(chain.getThisObject(), chain.getArg(0), incoming,
                        renderers, rendererIndex, audioSink, outputTrack, writtenFrames, periodItem);
            }
            return result;
        });
        // Gain value provider. Native doFadeIn/doFadeOut still make the single
        // handleMessage(2, gain) call. Use the legacy curve when the renderer's
        // processor does not own the gain for this frozen transition.
        for (boolean incoming : new boolean[]{false, true}) {
            hook(exact(fade, incoming ? "doFadeIn" : "doFadeOut", float.class, period, long.class))
                    .setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                        Object control = chain.getThisObject();
                        Object holder = chain.getArg(0);
                        NativeWindow window;
                        synchronized (NATIVE_WINDOWS) { window = NATIVE_WINDOWS.get(control); }
                        if (GAIN_PROVIDER_ENABLED && window != null && holder != null
                                && windowMatchesHolder(window, control, holder, incoming, periodItem)) {
                            Object leadHolder = incoming
                                    ? NATIVE_FADE_OUT_PERIOD.get(control) : holder;
                            if (leadHolder != null) {
                                long leadUs = (Long) periodTime.invoke(leadHolder, chain.getArg(1));
                                double songDelta = leadUs / 1_000_000.0
                                        - window.plan().regions().outgoingStart();
                                int lane = incoming ? 1 : 0;
                                boolean needsProcessorGain = window.plan().dspRecipe27() != null
                                        || window.plan().algorithm() == TahoePolicySelector.Algorithm.BEAT_MATCHED;
                                float gain = needsProcessorGain ? Float.NaN
                                        : transitionGain(window, lane, songDelta, null);
                                if (needsProcessorGain || Float.isFinite(gain)) {
                                    Object[] array = (Object[]) renderers.get(control);
                                    int index = (Integer) rendererIndex.invoke(holder);
                                    if (index >= 0 && index < array.length
                                            && (renderer.isInstance(array[index])
                                                || (mcRendererClass != null && mcRendererClass.isInstance(array[index])))) {
                                        if (needsProcessorGain) {
                                            gain = transitionGain(window, lane, songDelta, array[index]);
                                            if (!Float.isFinite(gain)) return chain.proceed();
                                        }
                                        double windowSpan = window.plan().regions().outgoingEnd()
                                                - window.plan().regions().outgoingStart();
                                        boolean tail = window.plan().algorithm()
                                                == TahoePolicySelector.Algorithm.SMART
                                                && lane == 0 && songDelta > windowSpan + 0.005;
                                        gainOverride.set(new GainOverride(array[index], gain, window,
                                                lane, tail ? "tail" : "active", songDelta));
                                        try {
                                            return chain.proceed();
                                        } finally {
                                            gainOverride.remove();
                                        }
                                    }
                                }
                            }
                        }
                        return chain.proceed();
                    });
        }
        hook(exact(renderer, "handleMessage", void.class, int.class, Object.class))
                .setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    if ((Integer) chain.getArg(0) == 2) {
                        var override = gainOverride.get();
                        if (override != null && override.renderer() == chain.getThisObject()) {
                            logGainOverride(override);
                            return chain.proceed(new Object[]{2, override.gain()});
                        }
                    }
                    return chain.proceed();
                });
        if (mcRendererClass != null) {
            try {
                hook(exact(mcRendererClass, "handleMessage", void.class, int.class, Object.class))
                        .setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                            if ((Integer) chain.getArg(0) == 2) {
                                var override = gainOverride.get();
                                if (override != null && override.renderer() == chain.getThisObject()) {
                                    logGainOverride(override);
                                    return chain.proceed(new Object[]{2, override.gain()});
                                }
                            }
                            return chain.proceed();
                        });
            } catch (ReflectiveOperationException | RuntimeException failure) {
                emit("tahoe-media-codec-handle-message-skip reason=" + failure.getClass().getSimpleName());
            }
            // Apple Music 7.1.0 (1635 / 7.1.0-beta): SVMediaCodecAudioRenderer overrides
            // handleMessage(int, Object) and handles msg == 2 directly without calling super.
            try {
                Class<?> svMcRenderer = Class.forName(
                        TARGET + ".playback.renderer.SVMediaCodecAudioRenderer", false, loader);
                Method svHandle = svMcRenderer.getDeclaredMethod("handleMessage", int.class, Object.class);
                svHandle.setAccessible(true);
                hook(svHandle).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    if ((Integer) chain.getArg(0) == 2) {
                        var override = gainOverride.get();
                        if (override != null && override.renderer() == chain.getThisObject()) {
                            logGainOverride(override);
                            return chain.proceed(new Object[]{2, override.gain()});
                        }
                    }
                    return chain.proceed();
                });
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // 1626/1629/1631 do not override handleMessage on SVMediaCodecAudioRenderer.
            }
        }
    }

    private void logGainOverride(GainOverride override) {
        int bit = (override.lane() == 0 ? 1 : 2)
                * ("tail".equals(override.phase()) ? 4 : 1);
        synchronized (gainLogState) {
            Integer previous = gainLogState.get(override.window());
            int seen = previous == null ? 0 : previous;
            if ((seen & bit) != 0) return;
            gainLogState.put(override.window(), seen | bit);
        }
        emit("tahoe-gain-override lane=" + override.lane()
                + " phase=" + override.phase()
                + " gain=" + override.gain()
                + " songDelta=" + override.songDelta());
    }

    private void installCatalogDurationProbe(ClassLoader loader, Class<?> item)
            throws ReflectiveOperationException {
        String model = TARGET + ".playback.model.";
        Class<?> mapper = Class.forName(model + "MediaEntityToStoreMediaItemExtensionKt", false, loader);
        Class<?> storeItem = Class.forName(model + "StoreMediaItem", false, loader);
        Class<?> entity = Class.forName(TARGET + ".mediaapi.models.MediaEntity", false, loader);
        Method convert = exact(mapper, "toStoreMediaItem", storeItem, entity);
        Method duration = item.getMethod("getDuration");
        Method relationships = entity.getMethod("getRelationships");
        Method attributes = entity.getMethod("getAttributes");
        Method genreNames = attributes.getReturnType().getMethod("getGenreNames");
        Class<?> relationship = loader.loadClass(TARGET + ".mediaapi.models.internals.Relationship");
        Method entities = relationship.getMethod("getEntities");
        Method catalogId = entity.getMethod("getId");
        hook(convert).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            if (result != null) {
                long millis = (Long) duration.invoke(result);
                if (millis > 0) {
                    catalogDurations.put(id(result), millis);
                    resumeCandidatePair();
                    try {
                        Object source = chain.getArg(0);
                        var links = (java.util.Map<?, ?>) relationships.invoke(source);
                        Object genreLink = links == null ? null : links.get("genres");
                        Object attr = attributes.invoke(source);
                        var names = attr == null ? null : (String[]) genreNames.invoke(attr);
                        var entries = genreLink == null ? null : (Object[]) entities.invoke(genreLink);
                        int numericIds = 0;
                        if (entries != null) {
                            for (Object entry : entries) {
                                if (entry != null && catalogId.invoke(entry) instanceof String value
                                        && !value.isEmpty() && value.chars().allMatch(c -> c >= '0' && c <= '9')) {
                                    numericIds++;
                                }
                            }
                        }
                        emit("tahoe-catalog-genre-shape item=" + id(result)
                                + " names=" + (names == null ? -1 : names.length)
                                + " genreRelationship=" + (genreLink != null)
                                + " resources=" + (entries == null ? -1 : entries.length)
                                + " numericIds=" + numericIds);
                    } catch (ReflectiveOperationException | RuntimeException failure) {
                        emit("tahoe-catalog-genre-error reason=" + failure.getClass().getSimpleName());
                    }
                }
            }
            return result;
        });
    }

    private boolean isCurrentPlacement(PlacementRequest request) {
        if (request == null || request.epoch() != planningEpoch.get()) return false;
        var latest = latestPlacements.get(request.control());
        return latest != null && latest.epoch() == request.epoch()
                && latest.leadItem() == request.leadItem() && latest.followItem() == request.followItem()
                && latest.leadHolder() == request.leadHolder() && latest.followHolder() == request.followHolder()
                && java.util.Objects.equals(latest.assetDurationUs(), request.assetDurationUs())
                && java.util.Objects.equals(latest.incomingAssetDurationUs(), request.incomingAssetDurationUs());
    }

    private Long catalogDuration(int itemId, String catalogId) {
        Long responseMs = catalogId == null ? null : responseDurations.get(catalogId);
        return responseMs != null ? responseMs : catalogDurations.get(itemId);
    }

    private void submitCandidatePair(PendingCandidatePair pair) {
        synchronized (this) {
            pendingCandidatePair = pair;
            lastCandidatePair = pair;
        }
        resumeCandidatePair();
    }

    /** Late vocal/genre joins must refresh the same pair before the crossfade.
     *  Never changes a window once PlayerAudioFadeControl is in progress. */
    private void refreshCandidatePairInputs(String catalogId, String analysisId) {
        PendingCandidatePair pair;
        synchronized (this) {
            pair = lastCandidatePair;
        }
        if (pair == null) return;
        boolean analysisMatch = analysisId == null
                || analysisId.equals(pair.leadAnalysisId())
                || analysisId.equals(pair.followAnalysisId());
        boolean catalogMatch = catalogId == null
                || catalogId.equals(pair.leadStoreId())
                || catalogId.equals(pair.followStoreId());
        if (!analysisMatch || !catalogMatch) return;
        boolean missingVocals = pair.vocals() == null || pair.leadVocals() == null;
        if (!missingVocals && analysisId == null && catalogId == null) return;
        Object control = pair.placement() == null ? null : pair.placement().control();
        if (control != null && NATIVE_IS_CROSSFADE_IN_PROGRESS != null) {
            try {
                if ((Boolean) NATIVE_IS_CROSSFADE_IN_PROGRESS.invoke(control)) {
                    emit("tahoe-candidate-refresh-skip reason=crossfade-in-progress"
                            + " leadItem=" + pair.lead() + " followItem=" + pair.follow());
                    return;
                }
            } catch (ReflectiveOperationException | RuntimeException failure) {
                emit("tahoe-candidate-refresh-skip reason=state-unavailable");
                return;
            }
        }
        List<TahoeVocalInterval> followVocals = pair.followAnalysisId() == null
                ? pair.vocals() : vocalsFor(pair.followAnalysisId());
        List<TahoeVocalInterval> leadVocals = pair.leadAnalysisId() == null
                ? pair.leadVocals() : vocalsFor(pair.leadAnalysisId());
        var refreshed = new PendingCandidatePair(pair.lead(), pair.follow(),
                pair.leadStoreId(), pair.followStoreId(), followVocals, pair.loudness(),
                pair.leadLoudness(), leadVocals, pair.leadMusic(), pair.followMusic(),
                pair.leadAnalysisId(), pair.followAnalysisId(), pair.placement(), pair.retryLoudness());
        emit("tahoe-candidate-refresh reason=" + (analysisId != null ? "vocal-join" : "genre-join")
                + " leadItem=" + pair.lead() + " followItem=" + pair.follow()
                + " followVocals=" + (followVocals == null ? -1 : followVocals.size())
                + " followGenre=" + (catalogId == null ? "unchanged" : catalogId));
        synchronized (this) {
            if (lastCandidatePair != pair) return;
            pendingCandidatePair = refreshed;
            lastCandidatePair = refreshed;
        }
        resumeCandidatePair();
    }

    /** Real flexml data arriving after the AudioAnalysis fallback planned the
     *  pair. Re-run the same pair before either lane is armed; an in-progress
     *  crossfade is never rebuilt. */
    private void refreshFlexInput(String storeId) {
        PendingCandidatePair pair;
        synchronized (this) {
            pair = lastCandidatePair;
        }
        if (pair == null || storeId == null
                || (!storeId.equals(pair.leadStoreId()) && !storeId.equals(pair.followStoreId())))
            return;
        Object control = pair.placement() == null ? null : pair.placement().control();
        if (control != null && NATIVE_IS_CROSSFADE_IN_PROGRESS != null) {
            try {
                if ((Boolean) NATIVE_IS_CROSSFADE_IN_PROGRESS.invoke(control)) {
                    emit("tahoe-candidate-refresh-skip reason=crossfade-in-progress"
                            + " leadItem=" + pair.lead() + " followItem=" + pair.follow());
                    return;
                }
            } catch (ReflectiveOperationException | RuntimeException failure) {
                emit("tahoe-candidate-refresh-skip reason=state-unavailable");
                return;
            }
        }
        synchronized (this) {
            if (lastCandidatePair != pair) return;
            pendingCandidatePair = pair;
        }
        emit("tahoe-candidate-refresh reason=flex-join leadItem=" + pair.lead()
                + " followItem=" + pair.follow() + " store=" + storeId);
        resumeCandidatePair();
    }

    private void resumeCandidatePair() {
        PendingCandidatePair pair;
        synchronized (this) {
            pair = pendingCandidatePair;
            if (pair == null || candidateProbeRunning.get()) return;
        }
        var lead = pair.leadStoreId() == null ? null : tempoFor(pair.leadStoreId());
        var follow = pair.followStoreId() == null ? null : tempoFor(pair.followStoreId());
        var leadMs = catalogDuration(pair.lead(), pair.leadStoreId());
        var followMs = catalogDuration(pair.follow(), pair.followStoreId());
        if (leadMs == null && pair.placement() != null && pair.placement().assetDurationUs() != null)
            leadMs = pair.placement().assetDurationUs() / 1000;
        if (followMs == null && pair.placement() != null && pair.placement().incomingAssetDurationUs() != null)
            followMs = pair.placement().incomingAssetDurationUs() / 1000;
        if (lead == null || follow == null || leadMs == null || followMs == null) return;
        synchronized (this) {
            if (pendingCandidatePair != pair || candidateProbeRunning.get()) return;
            pendingCandidatePair = null;
        }
        probeFlexCandidates(pair, lead, follow, leadMs, followMs);
    }

    /** Scores each recipe's prepared pair; never reuse Style8 bounds for12.
     * Legacy live publication below remains separate until unified plan ownership. */
    private void rankPreparedBeatRecipes(TahoeBeatRanking<TahoeBeatCandidate> ranking,
            PendingCandidatePair pending, FlexTempo lead, FlexTempo follow,
            TahoeDuration.CandidateTempos leadTempos, TahoeDuration.CandidateTempos followTempos,
            TahoeDuration.Candidate outgoing, TahoeDuration.Candidate incoming,
            TahoeDuration.BoundaryTable followBoundaries, int multiplier,
            int leadIndex, int followIndex, ByteBuffer vocalMap, int vocalCount,
            ByteBuffer leadLoudnessMap, ByteBuffer loudnessMap, int loudnessCount,
            List<TahoeClassificationOverlap.VocalRegion> leadRegions,
            List<TahoeClassificationOverlap.VocalRegion> followRegions, boolean log) {
        for (int style : new int[]{8, 9, 12}) {
            if (multiplier < 0) {
                ranking.offer(style, 0, null);
                continue;
            }
            long length = TahoeBeatRecipeSupport.recipeLength(style);
            // 25G83 scales incoming by multiplier (Doubled/Copy/Halved) before
            // truncating to the recipe length so half-tempo 16-bar styles reach 32 bars.
            var scaledTransform = TahoeRegionTransform.scaled(
                    followBoundaries, multiplier, incoming, follow.events());
            var scaledIncoming = scaledTransform == null ? incoming : scaledTransform.candidate();
            var prepared = TahoeDuration.prepareBeatPairFromStructure(outgoing, scaledIncoming, multiplier,
                    length, lead.events(), follow.events());
            if (prepared == null) {
                ranking.offer(style, 0, null);
                continue;
            }
            // 25G83 Truncated is an independent path; it is never stacked on
            // the Scaled Doubled/Copy/Halved branch.
            var truncated = TahoeRegionTransform.truncated(prepared, multiplier);
            if (truncated == null) {
                ranking.offer(style, 0, null);
                continue;
            }
            var leadCandidate = prepared.outgoing();
            var baseIncoming = truncated.candidate();
            // 25G83 closes the incoming span with the prepared/truncated pair.
            // Candidate generation may return a 16-bar search window; Style 8/9
            // recipes are authored for the 8-bar prepared span, so executing the
            // raw candidate stretches HP/LP over 2x and hands off inside the
            // HP>LP band-stop. Style 12 keeps its independent 16-beat shift.
            var scaled = TahoeBeatRegionAlignment.executed(style, baseIncoming,
                    style == 12
                            ? TahoeDuration.styleTwelveIncoming(baseIncoming, multiplier, follow.events())
                            : null);
            if (scaled == null) {
                ranking.offer(style, 0, null);
                continue;
            }
            var placement = pending.placement();
            double leadSeconds = placement == null || placement.assetDurationUs() == null
                    ? Double.NaN : placement.assetDurationUs() / 1_000_000.0;
            double followSeconds = placement == null || placement.incomingAssetDurationUs() == null
                    ? Double.NaN : placement.incomingAssetDurationUs() / 1_000_000.0;
            // 25G83 0x27ecc23d4 / 0x27ecc29f0: boundary offset checks via TahoeSongTimingBounds.
            if (!TahoeTransitionComplexity.fitsOutgoing(
                        leadSeconds, leadCandidate.start(), leadCandidate.end())
                    || !TahoeTransitionComplexity.fitsIncoming(
                        followSeconds, scaled.start(), scaled.end())) {
                ranking.offer(style, 0, null);
                continue;
            }
            // The execution window must be the same object that was scored.
            var followCandidate = scaled;
            var after = placement == null ? TahoePolicySelector.Admission.UNKNOWN
                    : TahoePolicyRequest.naturalFullComplexity(
                            placement.outgoingUs(), placement.assetDurationUs(),
                            placement.incomingAssetDurationUs(),
                            TahoePolicyRequest.DEFAULT_SAFETY_MARGIN_SECONDS)
                            .candidateBounds(leadCandidate.start(), leadCandidate.end(), followCandidate.end());
            if (!ranking.acceptPlacement(style, after)) continue;
            double leadBpm = leadTempos.at(leadCandidate);
            double baseBpm = followTempos.at(baseIncoming);
            double followBpm = followTempos.at(scaled);
            if (!(leadBpm > 0 && baseBpm > 0 && followBpm > 0)) {
                ranking.offer(style, 0, null);
                continue;
            }
            // 25G83 0x27eccc4f4.c:218-221: Style 12 evaluates both beforeTag (0.16)
            // and afterTag (0.287) on the post-shift scaled incoming BPM.
            int scaledTag = TahoeDuration.pairTempoRelationship(leadBpm, followBpm);
            int beforeTag = style == 12 ? scaledTag
                    : TahoeDuration.pairTempoRelationship(leadBpm, baseBpm);
            int afterTag = style == 12
                    ? TahoeBeatRecipeScoring.styleTwelveAfterTag(leadBpm, followBpm)
                    : scaledTag;
            int scaledVocalEvent = (int) scaled.firstBeat() - 4;
            boolean leadingVocals = scaledVocalEvent >= 0 && vocalCount > 0
                    && TahoeDuration.leadingVocals(vocalMap, vocalCount,
                            follow.events().get(scaledVocalEvent).time());
            double vocalCoverage = TahoeVocalActivity.coverage(pending.vocals(),
                    scaled.start(), scaled.end());
            // 25G83 am_apple_significant_leading_vocals checks only leading
            // vocals before scaled.firstBeat()-4; whole-window coverage is
            // diagnostic only and must not force vocals=true on every pair.
            boolean scaledVocals = leadingVocals;
            double scaledLoudness = loudnessMap == null ? Double.NaN
                    : TahoeDuration.trailingLoudnessRatio(loudnessMap, loudnessCount,
                            pending.vocals() != null, scaled.start(), scaled.end());
            double scaledEndpoint = leadCandidate.end() - scaled.end();
            long matchedCount = TahoeDuration.matchedBarCount(leadCandidate, scaled,
                    multiplier, lead.events(), follow.events());
            double score;
            if (style == 8) {
                score = TahoeBeatRecipeScoring.style8(leadCandidate, scaled, multiplier,
                        follow.events(), scaledTag, scaledVocals, scaledLoudness);
            } else if (style == 9) {
                if (pending.leadMusic() == null || pending.followMusic() == null
                        || leadRegions == null || followRegions == null) {
                    ranking.offer(style, 0, null);
                    continue;
                }
                byte[] leadActivity = TahoeClassificationOverlap.sequence(lead.events(),
                        leadCandidate.firstBeat(), leadCandidate.lastBeat(), multiplier >= 2, leadRegions);
                byte[] followActivity = TahoeClassificationOverlap.sequence(follow.events(),
                        scaled.firstBeat(), scaled.lastBeat(), multiplier == 0, followRegions);
                score = TahoeBeatRecipeScoring.style9(leadCandidate, scaled, scaledTag,
                        pending.leadMusic().eligibleWith(pending.followMusic()), matchedCount,
                        TahoeClassificationOverlap.test(leadActivity, followActivity),
                        scaledVocals, scaledLoudness);
            } else {
                score = TahoeBeatRecipeScoring.style12(leadCandidate, scaled, beforeTag, afterTag,
                        matchedCount, scaledVocals, scaledLoudness);
            }
            ranking.offer(style, score, new TahoeBeatCandidate(leadIndex, followIndex, multiplier,
                    leadCandidate, baseIncoming, scaled));
        }
    }

    private void probeFlexCandidates(PendingCandidatePair pending, FlexTempo lead, FlexTempo follow,
                                     Long leadMs, Long followMs) {
        if (!autoMixActive()) {
            emit("automix-skip reason=switch-off stage=analysis");
            return;
        }
        int leadId = pending.lead();
        int followId = pending.follow();
        var vocals = pending.vocals();
        var loudness = pending.loudness();
        // Late-arriving tempo/loudness must refresh the policy session. The
        // composer entry may have observed this pair before analysis finished;
        // without this the Beat provider stays UNKNOWN forever.
        observePolicyAnalysis(pending.placement(), lead, follow,
                TahoeDuration.loudnessMap(pending.leadLoudness(), leadMs),
                TahoeDuration.loudnessMap(loudness, followMs));
        observePolicyTempos(pending.placement(), lead, follow);
        observePolicyGenres(pending.placement(), pending.leadStoreId(), pending.followStoreId());
        String pair = " leadItem=" + leadId + " followItem=" + followId;
        if (pending.placement() != null) {
            emit("tahoe-debug-song role=lead item=" + leadId + " "
                    + songInfo(pending.placement().leadItem()));
            emit("tahoe-debug-song role=follow item=" + followId + " "
                    + songInfo(pending.placement().followItem()));
        }
        var leadGenre = catalogGenresBySong.get(pending.leadStoreId());
        var followGenre = catalogGenresBySong.get(pending.followStoreId());
        emit("tahoe-debug-input request=" + (pending.placement() == null ? "-" : pending.placement().sequence())
                + pair
                + " leadBpm=" + firstBpm(lead) + " followBpm=" + firstBpm(follow)
                + " leadSegments=" + (lead == null ? -1 : lead.segments().size())
                + " followSegments=" + (follow == null ? -1 : follow.segments().size())
                + " leadTimeSig=" + (lead == null ? null : TahoeFlexEvent.firstTimeSignature(lead.events()))
                + " followTimeSig=" + (follow == null ? null : TahoeFlexEvent.firstTimeSignature(follow.events()))
                + " leadVocals=" + (pending.leadVocals() == null ? -1 : pending.leadVocals().size())
                + " followVocals=" + (vocals == null ? -1 : vocals.size())
                + " leadTonality=" + (pending.leadMusic() == null ? null : pending.leadMusic().tonality())
                + " followTonality=" + (pending.followMusic() == null ? null : pending.followMusic().tonality())
                + " leadMelodicness=" + (pending.leadMusic() == null ? null : pending.leadMusic().melodicness())
                + " followMelodicness=" + (pending.followMusic() == null ? null : pending.followMusic().melodicness())
                + " leadAcousticness=" + musicalScalar(pending.leadMusic(), true)
                + " followAcousticness=" + musicalScalar(pending.followMusic(), true)
                + " leadDanceability=" + musicalScalar(pending.leadMusic(), false)
                + " followDanceability=" + musicalScalar(pending.followMusic(), false)
                + " leadGenre=" + genreDebug(leadGenre)
                + " followGenre=" + genreDebug(followGenre)
                + " leadCatalogMs=" + leadMs + " followCatalogMs=" + followMs);
        String missing = AutoMixAnalyzer.missing(new AutoMixAnalyzer.Inputs(
                lead != null, follow != null, leadMs, followMs));
        if (missing != null) {
            emit("tahoe-candidates-skipped" + pair + " reason=" + missing
                    + " leadFlex=" + (lead != null) + " followFlex=" + (follow != null)
                    + " leadCatalog=" + (leadMs != null) + " followCatalog=" + (followMs != null));
            return;
        }
        if (!candidateProbeRunning.compareAndSet(false, true)) {
            synchronized (this) {
                if (pendingCandidatePair == null && lastCandidatePair == pending) {
                    pendingCandidatePair = pending;
                }
            }
            emit("tahoe-candidates-skipped" + pair + " reason=busy");
            return;
        }
        try {
            observePolicyMusicalInputs(pending.placement(), pending.leadMusic(), pending.followMusic());
            new Thread(() -> {
                try {
                    if (pending.retryLoudness()) {
                        emit("tahoe-loudness-analysis-resumed" + pair
                                + " request=" + (pending.placement() == null ? "-" : pending.placement().sequence()));
                        probeLoudnessRegions(leadId, followId, leadMs, followMs,
                                pending.leadLoudness(), loudness, lead, follow, pending.placement());
                    }
                    boolean useCore27 = settings != null && settings.isCore27();
                    var leadLoudnessMap = TahoeDuration.loudnessMap(pending.leadLoudness(), leadMs);
                    if (useCore27 && FallbackPlaybackFixture.ALL_STYLES) {
                        var loudnessMap27 = TahoeDuration.loudnessMap(loudness, followMs);
                        int vocalCount27 = vocals == null ? 0 : vocals.size();
                        var vocalMap27 = TahoeDuration.candidateBuffer(vocalCount27, 24);
                        if (vocals != null) {
                            for (var interval : vocals) {
                                vocalMap27.putDouble(interval.startSeconds()).putDouble(interval.endSeconds())
                                        .put((byte) interval.strength());
                                vocalMap27.position(vocalMap27.position() + 7);
                            }
                        }
                        var leadRegions27 = pending.leadVocals() == null ? null : pending.leadVocals().stream()
                                .map(v -> new TahoeClassificationOverlap.VocalRegion(v.startSeconds(), v.endSeconds(), v.strength()))
                                .collect(java.util.stream.Collectors.toList());
                        var followRegions27 = vocals == null ? null : vocals.stream()
                                .map(v -> new TahoeClassificationOverlap.VocalRegion(v.startSeconds(), v.endSeconds(), v.strength()))
                                .collect(java.util.stream.Collectors.toList());
                        TahoeSmartClockPlan.PlaybackEndState leadPrevious27 = null;
                        TahoeSmartClockPlan.PlaybackEndState followPrevious27 = null;
                        boolean contextReady27 = true;
                        var placement27 = pending.placement();
                        if (placement27 != null && placement27.leadHolder() != null
                                && placement27.followHolder() != null
                                && placement27.leadHolder() != placement27.followHolder()) {
                            var contexts27 = playbackContexts.snapshot(
                                    placement27.leadHolder(), placement27.followHolder());
                            var leadDecision27 = TahoeBeatContextPolicy.decide(
                                    contexts27.outgoing().known(), contexts27.outgoing().previous());
                            var followDecision27 = TahoeBeatContextPolicy.decide(
                                    contexts27.incoming().known(), contexts27.incoming().previous());
                            contextReady27 = leadDecision27 != TahoeBeatContextPolicy.Decision.DEFER
                                    && followDecision27 != TahoeBeatContextPolicy.Decision.DEFER;
                            if (contextReady27) {
                                leadPrevious27 = leadDecision27 == TahoeBeatContextPolicy.Decision.PRESENT
                                        ? contexts27.outgoing().previous() : null;
                                followPrevious27 = followDecision27 == TahoeBeatContextPolicy.Decision.PRESENT
                                        ? contexts27.incoming().previous() : null;
                            }
                        }
                        TahoePlanner27.Result res27 = null;
                        if (contextReady27) {
                            // C27-13: fail-closed on unresolved genre tree (do not synthesize
                            // mainId=null tree from flat IDs, which breaks mode=2 override).
                            var leadGenreTree = ruleTree(genreTree(leadGenre).tree());
                            var followGenreTree = ruleTree(genreTree(followGenre).tree());
                            int tonalityTag = TahoePlanner27.TONALITY_NONE;
                            if (pending.leadMusic() != null && pending.followMusic() != null) {
                                if (pending.leadMusic().eligibleStyle9_27(pending.followMusic())) {
                                    tonalityTag |= TahoePlanner27.TONALITY_STYLE9_COMPATIBLE;
                                }
                                if (pending.leadMusic().eligibleStyle17_27(pending.followMusic())) {
                                    tonalityTag |= TahoePlanner27.TONALITY_STYLE17_IDENTICAL;
                                }
                            }
                            Double leadBpmObj = firstBpm(lead);
                            Double followBpmObj = firstBpm(follow);
                            double leadBpmVal = leadBpmObj != null && Double.isFinite(leadBpmObj) ? leadBpmObj : 0.0;
                            double followBpmVal = followBpmObj != null && Double.isFinite(followBpmObj) ? followBpmObj : 0.0;
                            double minOutSec = placement27 == null ? 0.0
                                    : Math.max(0.0, placement27.outgoingUs() / 1_000_000.0)
                                            + TahoePolicyRequest.DEFAULT_SAFETY_MARGIN_SECONDS;
                            res27 = TahoePlanner27.planBeatMatched(
                                    minOutSec,
                                    lead.events(), lead.stableRanges(), lead.segments(),
                                    leadMs / 1000.0, leadBpmVal, leadGenreTree, leadRegions27,
                                    follow.events(), follow.stableRanges(), follow.segments(),
                                    followMs / 1000.0, followBpmVal, followGenreTree, followRegions27,
                                    leadLoudnessMap, loudnessMap27, loudnessMap27 == null ? 0 : loudness.length,
                                    vocalMap27, vocalCount27, tonalityTag, leadPrevious27, followPrevious27);
                        }
                        TahoeBeatRanking.Winner<TahoeBeatCandidate> chosenWinner27 = null;
                        TahoeBeatMatchedPlan proposal27 = null;
                        TahoeTransitionPlan.DspRecipe27 dspRecipe27 = null;
                        if (res27 != null) {
                            dspRecipe27 = new TahoeTransitionPlan.DspRecipe27(
                                    res27.outgoingRamps(), res27.incomingRamps());
                            chosenWinner27 = new TahoeBeatRanking.Winner<>(
                                    res27.styleId(), res27.score(), res27.candidate());
                            proposal27 = TahoeDuration.preparedBeatPlan27(res27, leadId, followId);
                            emit("tahoe-core27-selected" + pair
                                    + " family=" + res27.family().name
                                    + " style=" + res27.styleId()
                                    + " score=" + fmt(res27.score())
                                    + " outgoing=" + fmt(res27.candidate().outgoing().start())
                                    + "-" + fmt(res27.candidate().outgoing().end())
                                    + " incoming=" + fmt(res27.candidate().incoming().start())
                                    + "-" + fmt(res27.candidate().incoming().end())
                                    + " outRamps=" + res27.outgoingRamps().size()
                                    + " inRamps=" + res27.incomingRamps().size());
                        } else {
                            emit("tahoe-core27-none" + pair
                                    + " leadGenres=" + parseGenreIdSet(leadGenre)
                                    + " followGenres=" + parseGenreIdSet(followGenre)
                                    + " leadBpm=" + firstBpm(lead)
                                    + " followBpm=" + firstBpm(follow));
                        }
                        if (proposal27 != null && chosenWinner27 != null) {
                            emitExecutedBeatProjection(pair, lead, follow, chosenWinner27, proposal27);
                        }
                        boolean pendingPlan27 = !contextReady27 || (chosenWinner27 != null && proposal27 == null);
                        List<TahoePolicySelector.Candidate<PolicyPayload>> policyCandidates27 = proposal27 == null
                                ? List.of() : List.of(new TahoePolicySelector.Candidate<>(
                                        TahoePolicySelector.Algorithm.BEAT_MATCHED, chosenWinner27.style(),
                                        chosenWinner27.score(), new BeatPolicyPayload(proposal27, dspRecipe27)));
                        if (placement27 != null) {
                            synchronized (latestPlacements) {
                                var session = allStylePolicies.get(placement27.control());
                                if (session != null && session.placement() == placement27) {
                                    session.beatProposalReady = proposal27 != null;
                                    session.beatConcluded = !pendingPlan27;
                                }
                            }
                            publishPolicyCandidates(placement27, TahoePolicySelector.Algorithm.BEAT_MATCHED,
                                    !pendingPlan27, policyCandidates27);
                            synchronized (latestPlacements) {
                                if (isCurrentPlacement(placement27))
                                    beatRecipeResult = new BeatRecipeResult(placement27, pendingPlan27, proposal27);
                                else emit("tahoe-beat-proposal-discarded" + pair + " reason=stale-placement");
                            }
                        }
                        emit("tahoe-beat-selection" + pair + " status="
                                + (pendingPlan27 ? "pending-provider-inputs-or-plan" : "resolved")
                                + " core=27"
                                + " style=" + (chosenWinner27 == null ? -1 : chosenWinner27.style())
                                + " proposalReady=" + (proposal27 != null)
                                + " publication=legacy-style8 previous="
                                + (!contextReady27 ? "deferred-unknown"
                                    : (leadPrevious27 == null && followPrevious27 == null
                                        ? "known-none" : "known-state")));
                        return;
                    }
                    // 25G83 0x27ecc95b0/0x27ecb7cc0: the incoming minimum is
                    // max(active style bar counts), not a literal 16.
                    long minBars = TahoeBeatRecipeSupport.minimumCandidateBars();
                    var outgoing = TahoeDuration.candidates(lead.events(), lead.stableRanges(),
                            true, leadMs / 1000.0, minBars);
                    if (outgoing != null && leadLoudnessMap != null) {
                        int beforeLoudness = outgoing.size();
                        var filtered = new ArrayList<TahoeDuration.Candidate>(outgoing.size());
                        for (int idx = 0; idx < outgoing.size(); idx++) {
                            var candidate = outgoing.get(idx);
                            var gate = TahoeSmartCrossFade.evaluateOutgoingLoudnessGate(
                                    leadLoudnessMap, candidate.start(), candidate.end());
                            if (!gate.pass() || idx >= beforeLoudness - 2) {
                                double halfStart = (candidate.start() + candidate.end()) * 0.5;
                                var tailHalf = TahoeSmartCrossFade.evaluateOutgoingLoudnessGate(
                                        leadLoudnessMap, halfStart, candidate.end());
                                emit("tahoe-beat-outgoing-loudness-gate" + pair
                                        + " index=" + idx + "/" + beforeLoudness
                                        + " start=" + fmt(candidate.start()) + " end=" + fmt(candidate.end())
                                        + " samples=" + gate.samples()
                                        + " fadeRate=" + fmt(gate.fadeRate()) + " avg=" + fmt(gate.average())
                                        + " pass=" + gate.pass()
                                        + " halfStart=" + fmt(halfStart)
                                        + " halfFadeRate=" + fmt(tailHalf.fadeRate())
                                        + " halfAvg=" + fmt(tailHalf.average())
                                        + " halfPass=" + tailHalf.pass());
                            }
                            if (gate.pass()) {
                                filtered.add(candidate);
                            }
                        }
                        if (filtered.size() != beforeLoudness) {
                            emit("tahoe-beat-outgoing-loudness-filter" + pair
                                    + " before=" + beforeLoudness + " after=" + filtered.size());
                        }
                        outgoing = filtered;
                    }
                    var incoming = TahoeDuration.candidates(follow.events(), follow.stableRanges(),
                            false, followMs / 1000.0, minBars);
                    emit("tahoe-candidates" + pair + " timing=nonspatial-assumed minBars=" + minBars
                            + " leadCatalogMs=" + leadMs + " followCatalogMs=" + followMs
                            + " leadCount=" + (outgoing == null ? -1 : outgoing.size())
                            + " followCount=" + (incoming == null ? -1 : incoming.size()));
                    if (outgoing != null && incoming != null) {
                        var leadTempos = TahoeDuration.candidateTempos(
                                lead.stableRanges(), lead.segments());
                        var followTempos = TahoeDuration.candidateTempos(
                                follow.stableRanges(), follow.segments());
                        var leadMeanBpms = TahoeDuration.candidateMeanBpms(outgoing, lead.events());
                        var followMeanBpms = TahoeDuration.candidateMeanBpms(incoming, follow.events());
                        var boundaries = TahoeDuration.BoundaryTable.from(follow.events());
                        var loudnessMap = TahoeDuration.loudnessMap(loudness, followMs);
                        int vocalCount = vocals == null ? 0 : vocals.size();
                        var vocalMap = TahoeDuration.candidateBuffer(vocalCount, 24);
                        if (vocals != null) {
                            for (var interval : vocals) {
                                vocalMap.putDouble(interval.startSeconds()).putDouble(interval.endSeconds())
                                        .put((byte) interval.strength());
                                vocalMap.position(vocalMap.position() + 7);
                            }
                        }
                        var recipeRanking = new TahoeBeatRanking<TahoeBeatCandidate>();
                        var leadRegions = pending.leadVocals() == null ? null : pending.leadVocals().stream()
                                .map(v -> new TahoeClassificationOverlap.VocalRegion(v.startSeconds(), v.endSeconds(), v.strength()))
                                .collect(java.util.stream.Collectors.toList());
                        var followRegions = vocals == null ? null : vocals.stream()
                                .map(v -> new TahoeClassificationOverlap.VocalRegion(v.startSeconds(), v.endSeconds(), v.strength()))
                                .collect(java.util.stream.Collectors.toList());
                        if (FallbackPlaybackFixture.ALL_STYLES) {
                            for (int style : new int[]{3, 6}) {
                                if (TahoeBeatRecipeSupport.generates(style))
                                    throw new IllegalStateException("original recipe dispatch changed");
                                // b9774闁炽儲褰?78c falls through to b9b4c; optional candidate is cleared.
                                recipeRanking.complete(style);
                                emit("tahoe-beat-recipe-empty" + pair + " style=" + style
                                        + " reason=original-generator-no-candidate");
                            }
                        }
                        int logged = 0;
                        int bestLead = -1;
                        int bestFollow = -1;
                        int bestMultiplier = -1;
                        TahoeDuration.Candidate bestScaled = null;
                        double bestScore = 0.0;
                        int ties = 0;
                        for (int i = 0; i < outgoing.size(); i++) {
                            var leadCandidate = outgoing.get(i);
                            double leadBpm = leadTempos.at(leadCandidate);
                            for (int j = 0; j < incoming.size(); j++) {
                                var followCandidate = incoming.get(j);
                                double followBpm = followTempos.at(followCandidate);
                                int tag = leadBpm > 0 && followBpm > 0
                                        ? TahoeDuration.pairTempoRelationship(leadBpm, followBpm) : -1;
                                boolean leadBars = leadCandidate.hasBarRange(lead.events());
                                boolean followBars = followCandidate.hasBarRange(follow.events());
                                int multiplier = leadBars && followBars
                                        && leadMeanBpms[i] > 0 && followMeanBpms[j] > 0
                                        ? TahoeDuration.meanTempoMultiplier(leadMeanBpms[i], followMeanBpms[j]) : -1;
                                var transform = TahoeRegionTransform.scaled(
                                        boundaries, multiplier, followCandidate, follow.events());
                                var scaled = transform == null ? null : transform.candidate();
                                double leadSeconds = leadMs == null ? Double.NaN : leadMs / 1000.0;
                                double followSeconds = followMs == null ? Double.NaN : followMs / 1000.0;
                                if (!FallbackPlaybackFixture.ALL_STYLES && scaled != null
                                        && (!TahoeTransitionComplexity.fitsOutgoing(
                                                leadSeconds, leadCandidate.start(), leadCandidate.end())
                                            || !TahoeTransitionComplexity.fitsIncoming(
                                                followSeconds, scaled.start(), scaled.end()))) {
                                    recipeRanking.offer(8, 0, null);
                                    continue;
                                }
                                double scaledBpm = scaled == null ? 0.0 : followTempos.at(scaled);
                                int scaledTag = leadBpm > 0 && scaledBpm > 0
                                        ? TahoeDuration.pairTempoRelationship(leadBpm, scaledBpm) : -1;
                                double barScore = TahoeDuration.style8BarCount(
                                        scaled, multiplier, follow.events());
                                int vocalEvent = scaled == null ? -1 : (int) scaled.firstBeat() - 4;
                                boolean leadingVocals = vocalEvent >= 0 && vocalCount > 0
                                        && TahoeDuration.leadingVocals(vocalMap, vocalCount,
                                                follow.events().get(vocalEvent).time());
                                double vocalCoverage = scaled == null ? 0.0
                                        : TahoeVocalActivity.coverage(vocals, scaled.start(), scaled.end());
                                boolean significantVocals = leadingVocals;
                                double loudnessRatio = scaled == null || loudnessMap == null ? Double.NaN
                                        : TahoeDuration.trailingLoudnessRatio(loudnessMap, loudness.length,
                                                vocals != null, scaled.start(), scaled.end());
                                // 0x2721b2848 subtracts the incoming upper endpoint from the outgoing one.
                                double endpointDifference = scaled == null ? 0.0 : leadCandidate.end() - scaled.end();
                                double score = scaled == null || scaledTag < 0 ? 0.0
                                        : TahoeDuration.styleEightScore(endpointDifference, scaledTag,
                                                significantVocals, barScore, loudnessRatio);
                                if (FallbackPlaybackFixture.ALL_STYLES) {
                                    rankPreparedBeatRecipes(recipeRanking, pending, lead, follow, leadTempos,
                                            followTempos, leadCandidate, followCandidate, boundaries, multiplier, i, j,
                                            vocalMap, vocalCount, leadLoudnessMap, loudnessMap,
                                            loudness == null ? 0 : loudness.length,
                                            leadRegions, followRegions, logged < 32);
                                } else {
                                    recipeRanking.offer(8, score, scaled == null ? null : new TahoeBeatCandidate(
                                            i, j, multiplier, leadCandidate, scaled, scaled));
                                }
                                if (score > bestScore && Double.isFinite(score)) {
                                    bestLead = i;
                                    bestFollow = j;
                                    bestMultiplier = multiplier;
                                    bestScaled = scaled;
                                    bestScore = score;
                                    ties = 1;
                                } else if (score > 0.0 && score == bestScore) {
                                    ties++;
                                }
                                logged++;
                            }
                        }
                        recipeRanking.complete(8);
                        if (FallbackPlaybackFixture.ALL_STYLES) {
                            recipeRanking.complete(9);
                            recipeRanking.complete(12);
                            for (var recipe : recipeRanking.snapshots()) {
                                emit("tahoe-beat-recipe-ranking" + pair + " style=" + recipe.style()
                                        + " complete=" + recipe.complete() + " missing=" + recipe.missing()
                                        + " evaluated=" + recipe.evaluated()
                                        + " score=" + (recipe.winner() == null ? 0 : recipe.winner().score())
                                        + " winner=" + (recipe.winner() == null ? "none" : recipe.winner().value()));
                            }
                            var selection = recipeRanking.select();
                            TahoeSmartClockPlan.PlaybackEndState leadPrevious = null;
                            TahoeSmartClockPlan.PlaybackEndState followPrevious = null;
                            boolean contextReady = true;
                            var placement = pending.placement();
                            if (placement != null && placement.leadHolder() != null
                                    && placement.followHolder() != null
                                    && placement.leadHolder() != placement.followHolder()) {
                                var contexts = playbackContexts.snapshot(
                                        placement.leadHolder(), placement.followHolder());
                                var leadDecision = TahoeBeatContextPolicy.decide(
                                        contexts.outgoing().known(), contexts.outgoing().previous());
                                var followDecision = TahoeBeatContextPolicy.decide(
                                        contexts.incoming().known(), contexts.incoming().previous());
                                contextReady = leadDecision != TahoeBeatContextPolicy.Decision.DEFER
                                        && followDecision != TahoeBeatContextPolicy.Decision.DEFER;
                                if (contextReady) {
                                    leadPrevious = leadDecision == TahoeBeatContextPolicy.Decision.PRESENT
                                            ? contexts.outgoing().previous() : null;
                                    followPrevious = followDecision == TahoeBeatContextPolicy.Decision.PRESENT
                                            ? contexts.incoming().previous() : null;
                                }
                            }
                            TahoeBeatRanking.Winner<TahoeBeatCandidate> chosenWinner = selection.winner();
                            TahoeBeatMatchedPlan proposal = selection.pending() || !contextReady ? null
                                    : TahoeDuration.preparedBeatPlan(selection.winner(), leadId, followId,
                                            lead.events(), follow.events(), leadPrevious, followPrevious);
                            if (proposal != null && chosenWinner != null) {
                                emitExecutedBeatProjection(pair, lead, follow,
                                        chosenWinner, proposal);
                            }
                            boolean pendingPlan = selection.pending() || !contextReady
                                    || (chosenWinner != null && proposal == null);
                            List<TahoePolicySelector.Candidate<PolicyPayload>> policyCandidates = proposal == null
                                    ? List.of() : List.of(new TahoePolicySelector.Candidate<>(
                                            TahoePolicySelector.Algorithm.BEAT_MATCHED, chosenWinner.style(),
                                            chosenWinner.score(), new BeatPolicyPayload(proposal, null)));
                            synchronized (latestPlacements) {
                                var session = allStylePolicies.get(pending.placement().control());
                                if (session != null && session.placement() == pending.placement()) {
                                    session.beatProposalReady = proposal != null;
                                    session.beatConcluded = !pendingPlan;
                                }
                            }
                            publishPolicyCandidates(pending.placement(), TahoePolicySelector.Algorithm.BEAT_MATCHED,
                                    !pendingPlan, policyCandidates);
                            synchronized (latestPlacements) {
                                if (isCurrentPlacement(pending.placement()))
                                    beatRecipeResult = new BeatRecipeResult(pending.placement(), pendingPlan, proposal);
                                else emit("tahoe-beat-proposal-discarded" + pair + " reason=stale-placement");
                            }
                            emit("tahoe-beat-selection" + pair + " status="
                                    + (pendingPlan ? "pending-provider-inputs-or-plan" : "resolved")
                                    + " core=26"
                                    + " style=" + (chosenWinner == null ? -1 : chosenWinner.style())
                                    + " proposalReady=" + (proposal != null)
                                    + " publication=legacy-style8 previous="
                                    + (!contextReady ? "deferred-unknown"
                                        : (leadPrevious == null && followPrevious == null
                                            ? "known-none" : "known-state")));
                        }
                        emit("tahoe-style8-ranking" + pair + " leadCandidate=" + bestLead
                                + " followCandidate=" + bestFollow + " score=" + bestScore + " ties=" + ties
                                + " pairs=" + (long) outgoing.size() * incoming.size());
                        if (bestScaled != null) {
                            var leadWinner = outgoing.get(bestLead);
                            var followWinner = bestScaled;
                            // The legacy probe used to score the raw lookback
                            // candidate (16 bars) while the policy plan trims the
                            // outgoing start to the recipe length (8 bars for
                            // styles 8/9). That made tahoe-style8-schedule span
                            // exactly twice the executable Beat window. Use the
                            // same prepared pair the executor will run.
                            var preparedPair = TahoeDuration.prepareBeatPairFromStructure(
                                    leadWinner, followWinner, bestMultiplier,
                                    TahoeBeatRecipeSupport.recipeLength(8),
                                    lead.events(), follow.events());
                            if (preparedPair != null) {
                                leadWinner = preparedPair.outgoing();
                                followWinner = preparedPair.incoming();
                            }
                            var ramps = TahoeDuration.styleEightRamps(leadWinner, followWinner, bestMultiplier);
                            emit("tahoe-style8-ramps" + pair + " leadCandidate=" + bestLead
                                    + " followCandidate=" + bestFollow + " multiplier=" + bestMultiplier
                                    + " leadRegion=" + leadWinner.start() + "," + leadWinner.end()
                                    + " followRegion=" + followWinner.start() + "," + followWinner.end()
                                    + " leadIntervals=" + (leadWinner.lastBeat() - leadWinner.firstBeat())
                                    + " followIntervals=" + (followWinner.lastBeat() - followWinner.firstBeat())
                                    + " ramps=" + ramps);
                            var schedule = TahoeDuration.styleEightSchedule(leadWinner, followWinner, bestMultiplier);
                            var effects = TahoeDuration.beatMatchedEffects(8, leadWinner, followWinner);
                            emit("tahoe-style8-effects" + pair + " sourceWindows=" + effects);
                            var midpoints = new ArrayList<Double>(effects.size());
                            for (var effect : effects) {
                                midpoints.add(effect.valueAtSongTime((effect.start() + effect.end()) / 2));
                            }
                            emit("tahoe-style8-effect-midpoints" + pair + " values=" + midpoints);
                            if (schedule.status() == 0 && schedule.outgoing().steps() > 0
                                    && schedule.incoming().steps() > 0) {
                                emitStyleEightBeatProjection(pair, "outgoing", lead.events(), leadWinner,
                                        schedule.outgoing());
                                emitStyleEightBeatProjection(pair, "incoming", follow.events(), followWinner,
                                        schedule.incoming());
                                var gains = TahoeDuration.projectStyleEightGain(effects, schedule);
                                emit("tahoe-style8-gain-projection" + pair + " outgoingSongDeltaWindows=" + gains);
                                var computedTarget = new TahoeBeatMatchedPlan(8, leadId, followId,
                                        Math.round(schedule.outgoing().songStart() * 1_000_000),
                                        Math.round(schedule.incoming().songStart() * 1_000_000),
                                        Math.round(schedule.incoming().songEnd() * 1_000_000),
                                        schedule.outgoing(), schedule.incoming(), gains, effects);
                                synchronized (latestPlacements) {
                                    if (isCurrentPlacement(pending.placement())
                                            && policyBeatPublication != pending.placement()) {
                                        if (FallbackPlaybackFixture.ALL_STYLES)
                                            emit("tahoe-style8-score-only" + pair
                                                    + " reason=legacy-schedule-not-an-executor"
                                                    + " window=" + computedTarget.leadStartUs() / 1_000_000.0
                                                    + "-" + computedTarget.followEndUs() / 1_000_000.0);
                                        else
                                            beatMatchedPlan = computedTarget;
                                    } else if (policyBeatPublication == pending.placement())
                                        emit("tahoe-style8-superseded" + pair + " reason=policy-beat-selected");
                                    else emit("tahoe-candidates-discarded" + pair + " reason=stale-placement");
                                }
                            }
                            emit("tahoe-style8-schedule" + pair + " leadCandidate=" + bestLead
                                    + " followCandidate=" + bestFollow + " previousState=absent "
                                    + schedule);
                        }
                    }
                } catch (RuntimeException | LinkageError failure) {
                    emit("tahoe-candidates-error" + pair + " reason=" + failure.getClass().getSimpleName()
                            + " msg=" + failure.getMessage());
                } finally {
                    candidateProbeRunning.set(false);
                    resumeCandidatePair();
                }
            }, "TahoeCandidateProbe").start();
        } catch (RuntimeException | Error failure) {
            candidateProbeRunning.set(false);
            throw failure;
        }
    }

    private void emitStyleEightBeatProjection(String pair, String lane, List<TahoeFlexEvent> events,
                                               TahoeDuration.Candidate candidate,
                                               TahoeDuration.ScheduleLane schedule) {
        var sourceUs = new ArrayList<Long>();
        var transitionUs = new ArrayList<Long>();
        for (int index = (int) candidate.firstBeat(); index <= candidate.lastBeat(); index++) {
            var event = events.get(index);
            if (event.scale() == 0) continue;
            sourceUs.add(Math.round(event.time() * 1_000_000));
            transitionUs.add(Math.round(schedule.transitionTimeAtSongTime(event.time()) * 1_000_000));
        }
        emit("tahoe-style8-beat-projection" + pair + " lane=" + lane
                + " sourceUs=" + sourceUs + " transitionUs=" + transitionUs);
    }

    /** .254: the executed policy candidate, not only the legacy shadow ranking.
     *  Emits the same absolute beat -> transition mapping the executor will run. */
    private void emitExecutedBeatProjection(String pair, FlexTempo lead, FlexTempo follow,
                                            TahoeBeatRanking.Winner<TahoeBeatCandidate> winner,
                                            TahoeBeatMatchedPlan plan) {
        if (winner == null || plan == null || winner.value() == null) return;
        var candidate = winner.value();
        emitExecutedLane(pair, "outgoing", lead.events(), candidate.outgoing(), plan.outgoing());
        emitExecutedLane(pair, "incoming", follow.events(), candidate.incoming(), plan.incoming());
    }

    private void emitExecutedLane(String pair, String lane, List<TahoeFlexEvent> events,
                                  TahoeDuration.Candidate candidate,
                                  TahoeDuration.ScheduleLane schedule) {
        var sourceUs = new ArrayList<Long>();
        var transitionUs = new ArrayList<Long>();
        for (int index = (int) candidate.firstBeat(); index <= candidate.lastBeat(); index++) {
            var event = events.get(index);
            if (event.scale() == 0) continue;
            sourceUs.add(Math.round(event.time() * 1_000_000));
            transitionUs.add(Math.round(schedule.transitionTimeAtSongTime(event.time()) * 1_000_000));
        }
        emit("tahoe-exec-beat-projection" + pair + " lane=" + lane
                + " sourceUs=" + sourceUs + " transitionUs=" + transitionUs);
    }

    /** Latest native downbeat candidate whose end still falls inside the track.
     *  macOS admits Smart only for this late-to-early candidate; using the last
     *  song section end instead lands on the native tail point. */
    private static double candidateOutgoingStart(FlexTempo tempo, long durationMs, String pair,
                                                 Long currentUs) {
        try {
            var candidates = TahoeDuration.candidates(tempo.events(), tempo.stableRanges(),
                    true, durationMs / 1000.0, TahoeBeatRecipeSupport.minimumCandidateBars());
            if (candidates == null || candidates.isEmpty()) {
                emit("tahoe-smart-candidate-region" + pair + " count=0");
                return Double.NaN;
            }
            double trackSeconds = durationMs / 1000.0;
            double currentSeconds = currentUs == null ? -1.0 : currentUs / 1_000_000.0;
            TahoeDuration.Candidate chosen = null;
            TahoeDuration.Candidate firstForward = null;
            var all = new StringBuilder();
            for (var candidate : candidates) {
                all.append('[').append(candidate.firstBeat()).append(',').append(candidate.start())
                        .append(',').append(candidate.lastBeat()).append(',').append(candidate.end())
                        .append(']');
                if (candidate.end() <= trackSeconds) chosen = candidate;
                if (firstForward == null && candidate.start() >= currentSeconds) firstForward = candidate;
            }
            if (chosen == null) chosen = candidates.get(candidates.size() - 1);
            emit("tahoe-smart-candidate-region" + pair + " count=" + candidates.size()
                    + " trackSeconds=" + trackSeconds + " currentSeconds=" + currentSeconds
                    + " chosenStart=" + chosen.start() + " chosenEnd=" + chosen.end()
                    + " chosenFirstBeat=" + chosen.firstBeat() + " chosenLastBeat=" + chosen.lastBeat()
                    + " firstForwardStart=" + (firstForward == null ? "-" : firstForward.start())
                    + " firstForwardEnd=" + (firstForward == null ? "-" : firstForward.end())
                    + " all=" + all);
            return chosen.start();
        } catch (RuntimeException | LinkageError failure) {
            emit("tahoe-smart-candidate-region" + pair
                    + " unavailable=" + failure.getClass().getSimpleName());
            return Double.NaN;
        }
    }

    /** Beat has no separate un-gated local generator in this port: the recipe
     *  ranking is the only Beat decision. Both L and M therefore record the
     *  same frozen windows, tagged by their source, so the three-track view can
     *  compare them with R at runtime. */
    private void emitBeatTimelines(PlacementRequest placement, TahoeBeatMatchedPlan plan) {
        if (placement == null || plan == null) return;
        long request = placement.sequence();
        timelineRequest = request;
        double leadStart = plan.leadStartUs() / 1_000_000.0;
        double leadEnd = plan.outgoing().songEnd();
        double followStart = plan.followStartUs() / 1_000_000.0;
        double followEnd = plan.followEndUs() / 1_000_000.0;
        String lane1 = "algorithm=BEAT_MATCHED style=" + plan.style()
                + " window=" + fmt(leadStart) + "-" + fmt(leadEnd)
                + " span=" + fmt(leadEnd - leadStart)
                + " rate=" + fmt(plan.outgoing().firstRate()) + "->" + fmt(plan.outgoing().lastRate());
        String lane2 = "enter=" + fmt(followStart) + " end=" + fmt(followEnd)
                + " rate=" + fmt(plan.incoming().firstRate()) + "->" + fmt(plan.incoming().lastRate());
        timeline("L", request, leadStart, 1, lane1 + " source=beat-recipe");
        timeline("L", request, followStart, 2, lane2 + " source=beat-recipe");
        timeline("M", request, leadStart, 1, lane1 + " source=policy-beat");
        timeline("M", request, followStart, 2, lane2 + " source=policy-beat");
    }

    /** Emits the local (no live timing gate) decision and the module's gated
     *  decision as timeline lines, so both can be read against the actual run. */
    private void emitSmartTimelines(PlacementRequest placement, FlexTempo leadTempo, FlexTempo followTempo,
                                    Long leadMs, Long followMs, boolean outgoingTrend, boolean incomingTrend,
                                    double start, double transitionSeconds, int incomingTag,
                                    double nonSilentSeconds, TahoeSmartCrossFade.StylingRegions truncated,
                                    int moduleStyle, double moduleScore) {
        long request = placement.sequence();
        timelineRequest = request;
        double localAnchor = Double.NaN;
        TahoeSmartCrossFade.StylingRegions local = null;
        int localStyle = -1;
        double localScore = 0;
        try {
            if (leadTempo != null && followTempo != null && leadMs != null && followMs != null
                    && Double.isFinite(transitionSeconds) && outgoingTrend && incomingTrend) {
                // currentUs = null: the local decision is the one the song would get
                // without the live playback position gate.
                localAnchor = candidateOutgoingStart(leadTempo, leadMs, " timeline", null);
                if (Double.isFinite(localAnchor)) {
                    var styling = TahoeSmartCrossFade.stylingRegionsAt(localAnchor, leadMs / 1000.0,
                            followMs / 1000.0, followTempo.events(), start, transitionSeconds);
                    local = TahoeSmartCrossFade.truncateStylingRegions(styling, leadMs / 1000.0);
                    if (local != null) {
                        boolean useCore27 = settings != null && settings.isCore27();
                        for (var score : TahoeSmartCrossFade.scoreCandidates(local, incomingTag,
                                nonSilentSeconds, true, useCore27)) {
                            if (Double.isFinite(score.score()) && score.score() > localScore) {
                                localScore = score.score();
                                localStyle = score.style();
                            }
                        }
                    }
                }
            }
        } catch (RuntimeException | LinkageError failure) {
            timeline("L", request, 0, 1, "error=" + failure.getClass().getSimpleName());
        }
        if (local != null) {
            timeline("L", request, local.outgoingStart(), 1, "style=" + localStyle
                    + " window=" + fmt(local.outgoingStart()) + "-" + fmt(local.outgoingEnd())
                    + " span=" + fmt(local.outgoingEnd() - local.outgoingStart())
                    + " rate=1.000->1.000 score=" + fmt(localScore));
            timeline("L", request, local.outgoingStart(), 2,
                    "enter=" + fmt(local.incomingStart()) + " end=" + fmt(local.incomingEnd()));
        } else {
            timeline("L", request, 0, 1, "no-decision anchor=" + fmt(localAnchor));
        }
        if (truncated != null) {
            timeline("M", request, truncated.outgoingStart(), 1, "style=" + moduleStyle
                    + " window=" + fmt(truncated.outgoingStart()) + "-" + fmt(truncated.outgoingEnd())
                    + " span=" + fmt(truncated.outgoingEnd() - truncated.outgoingStart())
                    + " rate=1.000->1.000 score=" + fmt(moduleScore)
                    + " outgoingUs=" + placement.outgoingUs());
            timeline("M", request, truncated.outgoingStart(), 2,
                    "enter=" + fmt(truncated.incomingStart()) + " end=" + fmt(truncated.incomingEnd()));
        } else {
            timeline("M", request, 0, 1, "no-decision reason=generator");
        }
    }

    private void probeLoudnessRegions(int leadId, int followId, Long leadMs, Long followMs,
                                      Float[] leadLoudness, Float[] followLoudness,
                                      FlexTempo leadTempo, FlexTempo followTempo, PlacementRequest placement) {
        String pair = " leadItem=" + leadId + " followItem=" + followId;
        probeFallbackCandidate(placement, leadId, followId);
        if (leadMs == null || followMs == null || leadMs <= 0 || followMs <= 0) {
            emit("tahoe-dead-air" + pair + " status=missing-catalog-duration");
            return;
        }
        var leadMap = TahoeDuration.loudnessMap(leadLoudness, leadMs);
        var followMap = TahoeDuration.loudnessMap(followLoudness, followMs);
        observePolicyAnalysis(placement, leadTempo, followTempo, leadMap, followMap);
        double sectionEnd = Double.NaN;
        double stableSeconds = Double.NaN;
        double outgoingSectionStart = Double.NaN;
        double outgoingSectionEnd = Double.NaN;
        boolean outgoingTrend = false;
        if (leadMap != null && leadTempo != null) {
            var sections = TahoeFlexEvent.songStructure(leadTempo.events()).sections();
            if (!sections.isEmpty()) {
                var bounds = new StringBuilder();
                for (var section : sections)
                    bounds.append(section.start().time()).append('-').append(section.end().time()).append(';');
                emit("tahoe-smart-sections" + pair + " count=" + sections.size()
                        + " bounds=" + bounds);
                for (var section : sections)
                    TahoeSmartCrossFade.acceptsSectionTrend(leadMap, section, true);
                var lastSection = sections.get(sections.size() - 1);
                sectionEnd = lastSection.end().time();
                stableSeconds = TahoeSmartCrossFade.outgoingStableDuration(leadMap, lastSection);
                outgoingTrend = TahoeSmartCrossFade.acceptsSectionTrend(leadMap, lastSection, true);
                double trackSeconds = leadMs / 1000.0;
                double stable = Double.isFinite(stableSeconds) ? Math.max(0.0, stableSeconds) : 0.0;
                // 25G83 0x27ecd747c..0x27ecd74b8: the Smart outgoing region
                // starts after the last section's stable tail, not at the
                // section start. The +5 s end is clamped by truncateStylingRegions.
                outgoingSectionStart = Double.isFinite(sectionEnd)
                        ? sectionEnd + stable : Double.NaN;
                outgoingSectionEnd = Double.isFinite(outgoingSectionStart)
                        ? Math.max(trackSeconds, outgoingSectionStart + 5.0) : Double.NaN;
                emit("tahoe-smart-outgoing" + pair + " sectionStartSeconds=" + outgoingSectionStart
                        + " sectionEndSeconds=" + outgoingSectionEnd
                        + " stableSeconds=" + stableSeconds);
            }
        }
        if (followMap != null && followTempo != null) {
            var sections = TahoeFlexEvent.songStructure(followTempo.events()).sections();
            if (!sections.isEmpty()) {
                var firstSection = sections.get(0);
                double nonSilent = TahoeSmartCrossFade.incomingNonSilentStart(followMap, firstSection);
                // 25G83 0x27ecd8278 -> 0x27ecd9000 -> 0x27ecda2c8: search the
                // last two downbeats before firstSection.start within the
                // outgoing span (d11 - d10), returning NaN when none fits, then
                // take max(rhythmic, nonSilent) when both are present.
                double outgoingSpan = Double.isFinite(outgoingSectionStart)
                        && Double.isFinite(outgoingSectionEnd)
                        ? outgoingSectionEnd - outgoingSectionStart : Double.NaN;
                double rhythmic = Double.isFinite(outgoingSpan) && outgoingSpan > 0.0
                        ? TahoeSmartCrossFade.incomingRhythmicStart(followTempo.events(), outgoingSpan)
                        : Double.NaN;
                double start;
                if (Double.isFinite(nonSilent) && Double.isFinite(rhythmic)) {
                    start = Math.max(nonSilent, rhythmic);
                } else if (Double.isFinite(nonSilent)) {
                    start = nonSilent;
                } else if (Double.isFinite(rhythmic)) {
                    start = rhythmic;
                } else {
                    start = Double.NaN;
                }
                int incomingTag = TahoeSmartCrossFade.sectionTrendTag(followMap, firstSection, false);
                boolean incomingTrend = TahoeSmartCrossFade.isIncomingTrendAccepted(incomingTag);
                emit("tahoe-smart-incoming" + pair + " sectionStartSeconds=" + firstSection.start().time()
                        + " sectionEndSeconds=" + firstSection.end().time()
                        + " nonSilentStartSeconds=" + nonSilent
                        + " rhythmicStartSeconds=" + rhythmic
                        + " incomingStartSeconds=" + start);
                // 25G83 builds the Smart region from the last outgoing section
                // and uses the outgoing span as the transition duration. It
                // clamps that end to the outgoing track, keeps a 2 s minimum,
                // and does not cap at 60 s or shorten to the incoming section.
                double outgoingEnd = Math.min(outgoingSectionEnd, leadMs / 1000.0);
                boolean sectionMissing = !Double.isFinite(outgoingSectionStart)
                        || !Double.isFinite(outgoingEnd) || !(outgoingEnd > outgoingSectionStart);
                if (sectionMissing)
                    emit("tahoe-smart-no-candidate" + pair
                            + " reason=last-outgoing-section-missing"
                            + " sectionStartSeconds=" + outgoingSectionStart
                            + " sectionEndSeconds=" + outgoingSectionEnd);
                double incomingStart = start;
                double transitionSeconds = sectionMissing ? Double.NaN
                        : outgoingEnd - outgoingSectionStart;
                emit("tahoe-smart-transition-length" + pair
                        + " outgoingSectionStart=" + outgoingSectionStart
                        + " outgoingSectionEnd=" + outgoingEnd
                        + " incomingSectionStart=" + firstSection.start().time()
                        + " incomingSectionEnd=" + firstSection.end().time()
                        + " nonSilentStart=" + incomingStart
                        + " transitionSeconds=" + transitionSeconds);
                var styling = !sectionMissing && outgoingTrend && incomingTrend
                        ? TahoeSmartCrossFade.stylingRegionsFromSections(
                                outgoingSectionStart, outgoingEnd, incomingStart, followMs / 1000.0)
                        : null;
                var truncated = TahoeSmartCrossFade.truncateStylingRegions(styling, leadMs / 1000.0);
                Long requestOutgoingUs = placement == null ? null : placement.outgoingUs();
                Long assetDurationUs = placement == null ? null : placement.assetDurationUs();
                // Resumed/preloaded items may not have refreshed their source info
                // before the hook was installed. Fall back to the catalog duration,
                // which is also the module's planning duration.
                var catalogProjection = TahoeSmartCrossFade.outgoingAfterPlacement(
                        truncated, requestOutgoingUs, leadMs / 1000.0,
                        TahoePolicyRequest.DEFAULT_SAFETY_MARGIN_SECONDS);
                var assetProjection = assetDurationUs == null ? catalogProjection
                        : TahoeSmartCrossFade.outgoingAfterPlacement(
                                truncated, requestOutgoingUs, assetDurationUs / 1_000_000.0,
                                TahoePolicyRequest.DEFAULT_SAFETY_MARGIN_SECONDS);
                emit("tahoe-smart-outgoing-after-projection" + pair
                        + " outgoingPeriodUs=" + requestOutgoingUs + " catalogDurationMs=" + leadMs
                        + " catalogPlacement=" + catalogProjection
                        + " observedAssetDurationUs=" + assetDurationUs + " assetPlacement=" + assetProjection);
                double nonSilentSeconds = TahoeSmartCrossFade.outgoingNonSilentDuration(leadMap, sectionEnd);
                boolean useCore27 = settings != null && settings.isCore27();
                // Tahoe only admits Smart for the late-to-early placement.
                var scores = TahoeSmartCrossFade.scoreCandidates(truncated, incomingTag, nonSilentSeconds, true, useCore27);
                if (FallbackPlaybackFixture.ALL_STYLES) {
                    var policyCandidates = new ArrayList<TahoePolicySelector.Candidate<PolicyPayload>>();
                    if (truncated != null) for (var score : scores)
                        policyCandidates.add(new TahoePolicySelector.Candidate<>(TahoePolicySelector.Algorithm.SMART,
                                score.style(), score.score(), new SmartPolicyPayload(leadId, followId, truncated)));
                    boolean providerComplete = leadMap != null && leadTempo != null
                            && assetProjection != TahoeSmartCrossFade.AfterPlacement.UNKNOWN;
                    emit("tahoe-smart-provider" + pair
                            + " leadKnown=" + (leadMap != null && leadTempo != null)
                            + " outgoingTrend=" + outgoingTrend
                            + " incomingTrend=" + incomingTrend
                            + " assetProjection=" + assetProjection
                            + " complete=" + providerComplete
                            + " reason=" + (providerComplete ? "resolved"
                                    : (leadMap == null || leadTempo == null ? "lead-tempo-unknown"
                                    : (truncated == null ? "original-generator-no-candidate"
                                    : "asset-duration-unknown"))));
                    publishPolicyCandidates(placement, TahoePolicySelector.Algorithm.SMART,
                            providerComplete, policyCandidates);
                }
                int positiveScoreStyle = -1;
                double bestSmartScore = 0.0;
                for (var score : scores) {
                    if (Double.isFinite(score.score()) && score.score() > bestSmartScore) {
                        bestSmartScore = score.score();
                        positiveScoreStyle = score.style();
                    }
                }
                emit("tahoe-smart-styling" + pair + " outgoingTrend=" + outgoingTrend
                        + " incomingTrend=" + incomingTrend + " regions=" + styling
                        + " truncated=" + truncated + " outgoingNonSilentSeconds=" + nonSilentSeconds
                        + " incomingTrendTag=" + incomingTag + " scores=" + scores
                        + " positiveScoreStyle=" + positiveScoreStyle);
                if (placement != null) {
                    emitSmartTimelines(placement, leadTempo, followTempo, leadMs, followMs, outgoingTrend,
                            incomingTrend, start, transitionSeconds, incomingTag, nonSilentSeconds,
                            truncated, positiveScoreStyle, bestSmartScore);
                }
                if (positiveScoreStyle >= 0) {
                    emit("tahoe-smart-catalog" + pair + " positiveScoreStyle=" + positiveScoreStyle
                            + " automations=" + TahoeDuration.smartAutomations(positiveScoreStyle, truncated));
                    emit("tahoe-smart-window" + pair + " style=" + positiveScoreStyle
                            + " startUs=" + Math.round(truncated.outgoingStart() * 1_000_000)
                            + " endUs=" + Math.round(truncated.outgoingEnd() * 1_000_000)
                            + " durationUs=" + Math.round(
                                    (truncated.outgoingEnd() - truncated.outgoingStart()) * 1_000_000)
                            + " incomingEndUs=" + Math.round(truncated.incomingEnd() * 1_000_000)
                            + " effects=" + !TahoeDuration.smartAutomations(
                                    positiveScoreStyle, truncated).isEmpty());
                    // Catalog diagnostics project the unshifted regions at unit rate.
                    var timing = TahoeSmartCrossFade.TransitionTiming.fromMappedSpans(
                            truncated.outgoingEnd() - truncated.outgoingStart(),
                            truncated.incomingEnd() - truncated.incomingStart());
                    emit("tahoe-smart-unit-rate-timing" + pair + " timing=" + timing);
                    if (TahoeStyleCatalog.liveSmart(positiveScoreStyle)
                            && assetProjection == TahoeSmartCrossFade.AfterPlacement.ALLOWED) {
                        if (FallbackPlaybackFixture.ALL_STYLES) {
                            // Policy owns style/geometry in this profile. Arming the
                            // legacy Smart slot here let a Smart window race a Beat
                            // publication, leaving the shared output with the wrong
                            // outgoing end (observed: outgoing silent mid-transition).
                            emit("tahoe-smart-candidate-held" + pair
                                    + " reason=policy-owns-selection style=" + positiveScoreStyle);
                        } else synchronized (latestPlacements) {
                            // Validation and publication must be atomic with seek/new occurrence.
                            if (!isCurrentPlacement(placement)) {
                                emit("tahoe-smart-candidate-discarded" + pair + " reason=stale-placement");
                            } else synchronized (smartRequests) {
                                var current = smartRequests.get(placement.control());
                                if (current != null && current.matches(leadId, followId, assetDurationUs)
                                        && current.candidate() == null) {
                                    smartRequests.put(placement.control(),
                                            current.withCandidate(positiveScoreStyle, truncated));
                                }
                            }
                        }
                    }
                }
            } else if (FallbackPlaybackFixture.ALL_STYLES && leadMap != null && leadTempo != null) {
                // C26-10: when follow track has no sections, conclude Smart with empty candidates
                // instead of leaving the policy ledger pending forever.
                emit("tahoe-smart-provider" + pair
                        + " leadKnown=true outgoingTrend=" + outgoingTrend
                        + " incomingTrend=false complete=true reason=follow-sections-empty");
                publishPolicyCandidates(placement, TahoePolicySelector.Algorithm.SMART, true, List.of());
            }
        }
        var regions = TahoeDuration.deadAirRegions(leadMap, leadMs, followMap, followMs);
        if (FallbackPlaybackFixture.ALL_STYLES) {
            // Same natural late-to-early diagnostic context as Smart above;
            // this is raw candidate scoring, not resolved algorithm admission.
            boolean useCore27DeadAir = settings != null && settings.isCore27();
            List<TahoePolicySelector.Candidate<PolicyPayload>> candidates = regions == null ? List.of()
                    : List.of(new TahoePolicySelector.Candidate<>(TahoePolicySelector.Algorithm.DEAD_AIR, 0,
                            TahoeLowerPolicyScore.score(TahoePolicySelector.Algorithm.DEAD_AIR,
                                    regions.leadEnd() - regions.followEnd(), true, useCore27DeadAir),
                            new DeadAirPolicyPayload(leadId, followId, regions)));
            // C26-09: Dead-Air only requires lead loudness; missing follow loudness defaults to 0.0s.
            publishPolicyCandidates(placement, TahoePolicySelector.Algorithm.DEAD_AIR,
                    leadMap != null, candidates);
        }
        String inputs = " leadCatalogMs=" + leadMs + " followCatalogMs=" + followMs
                + " leadSamples=" + (leadMap == null ? 0 : leadLoudness.length)
                + " followSamples=" + (followMap == null ? 0 : followLoudness.length);
        if (regions == null) {
            emit("tahoe-dead-air" + pair + inputs + " status="
                    + (leadMap == null ? "missing-lead-map" : "no-regions"));
            return;
        }
        emit("tahoe-dead-air" + pair + inputs + " status=regions"
                + " leadStartSeconds=" + regions.leadStart() + " leadEndSeconds=" + regions.leadEnd()
                + " followStartSeconds=" + regions.followStart() + " followEndSeconds=" + regions.followEnd()
                + " leadGain=" + regions.leadGain() + " followGain=" + regions.followGain());
    }

    private void installRecipeTimingProbe(ClassLoader loader, Class<?> fade, Class<?> item)
            throws ReflectiveOperationException {
        String nativePackage = TARGET + ".renderer.javanative.";
        Class<?> pointer = Class.forName(nativePackage + "Automation$AutomationNativePtr", false, loader);
        Class<?> specs = Class.forName(nativePackage + "RenderingSpecs$RenderingSpecsNativePtr", false, loader);
        Class<?> analysis = Class.forName(TARGET + ".mediaapi.models.AudioAnalysis", false, loader);
        Class<?> beats = Class.forName(TARGET + ".mediaapi.models.audioanalysis.attributes.Beats", false, loader);
        Method getAnalysis = exact(fade, "getAudioAnalysis", analysis, item);
        getAnalysis.setAccessible(true);
        Method getId = analysis.getMethod("getId");
        Method getBeats = exact(analysis, "getBeats", beats);
        Method getBeatTimes = exact(beats, "getBeatsInMilliseconds", Integer[].class);
        Method getBarTimes = exact(beats, "getBarsInMilliseconds", Integer[].class);
        Method setAutomations = exact(fade, "setAutomations", void.class,
                pointer, pointer, long.class, float.class, specs, item, item);
        Method getStoreId = item.getMethod("getSubscriptionStoreId");
        pairGetAnalysis = getAnalysis; pairGetId = getId; pairGetBeats = getBeats;
        pairGetBeatTimes = getBeatTimes; pairGetBarTimes = getBarTimes;
        pairGetStoreId = getStoreId;
        Class<?> loudnessCurve = Class.forName(TARGET + ".mediaapi.models.audioanalysis.attributes.LoudnessCurve",
                false, loader);
        Method getLoudness = exact(analysis, "getLoudnessCurve", loudnessCurve);
        Method getLoudnessValues = exact(loudnessCurve, "getValue", Float[].class);
        pairGetLoudness = getLoudness; pairGetLoudnessValues = getLoudnessValues;
        Method getAutomation = pointer.getMethod("get");
        Method getCrossFadeState = fade.getMethod("getCrossFadeState");
        Method getCrossFadeDuration = fade.getMethod("getCrossFadeDuration");
        Method timeRange = getAutomation.getReturnType().getMethod("timeRange");
        Method getRange = timeRange.getReturnType().getMethod("get");
        Method begin = getRange.getReturnType().getMethod("begin");
        Method end = getRange.getReturnType().getMethod("end");
        Method valueRange = null, getValueRange = null, valueBegin = null, valueEnd = null, trackKind = null;
        try {
            valueRange = getAutomation.getReturnType().getMethod("valueRange");
            getValueRange = valueRange.getReturnType().getMethod("get");
            valueBegin = getValueRange.getReturnType().getMethod("begin");
            valueEnd = getValueRange.getReturnType().getMethod("end");
            trackKind = getAutomation.getReturnType().getMethod("track");
        } catch (NoSuchMethodException ignored) {
            valueRange = null;
        }
        final Method vRange = valueRange, vGet = getValueRange, vBegin = valueBegin,
                vEnd = valueEnd, vTrack = trackKind;
        hook(setAutomations).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            if (!active) return result;
            try {
                PlacementRequest placement = runningPlacement.get();
                if (placement != null && placement.control() == chain.getThisObject()
                        && placement.leadItem() == chain.getArg(5) && placement.followItem() == chain.getArg(6)) {
                    emit("tahoe-placement-result request=" + placement.sequence()
                            + " outgoingPeriodUs=" + placement.outgoingUs());
                } else {
                    placement = null;
                }
                if (!autoMixActive()) {
                    emit("automix-skip reason=switch-off stage=placement");
                    return result;
                }
                Object lead = getRange.invoke(timeRange.invoke(getAutomation.invoke(chain.getArg(0))));
                Object follow = getRange.invoke(timeRange.invoke(getAutomation.invoke(chain.getArg(1))));
                String values = "";
                if (vRange != null) {
                    try {
                        Object leadValue = vGet.invoke(vRange.invoke(getAutomation.invoke(chain.getArg(0))));
                        Object followValue = vGet.invoke(vRange.invoke(getAutomation.invoke(chain.getArg(1))));
                        values = " leadValueStart=" + vBegin.invoke(leadValue)
                                + " leadValueEnd=" + vEnd.invoke(leadValue)
                                + " followValueStart=" + vBegin.invoke(followValue)
                                + " followValueEnd=" + vEnd.invoke(followValue)
                                + " leadTrack=" + vTrack.invoke(getAutomation.invoke(chain.getArg(0)))
                                + " followTrack=" + vTrack.invoke(getAutomation.invoke(chain.getArg(1)));
                    } catch (ReflectiveOperationException | RuntimeException failure) {
                        values = " valuesUnavailable=" + failure.getClass().getSimpleName();
                    }
                }
                emit("recipe-timing leadItem=" + id(chain.getArg(5)) + " followItem=" + id(chain.getArg(6))
                        + " crossFadeState=" + getCrossFadeState.invoke(chain.getThisObject())
                        + " crossFadeDuration=" + getCrossFadeDuration.invoke(chain.getThisObject())
                        + " leadStartSeconds=" + begin.invoke(lead) + " leadEndSeconds=" + end.invoke(lead)
                        + " followStartSeconds=" + begin.invoke(follow) + " followEndSeconds=" + end.invoke(follow)
                        + " followOffsetSeconds=" + chain.getArg(3) + values);
                if (tahoeDuration != null) {
                    String leadStoreId = (String) getStoreId.invoke(chain.getArg(5));
                    String followStoreId = (String) getStoreId.invoke(chain.getArg(6));
                    var leadTempo = leadStoreId == null ? null : flexTempoBySong.get(leadStoreId);
                    var followTempo = followStoreId == null ? null : flexTempoBySong.get(followStoreId);
                    emit("flex-analysis-pair leadItem=" + id(chain.getArg(5))
                            + " followItem=" + id(chain.getArg(6))
                            + " leadEvents=" + (leadTempo == null ? -1 : leadTempo.events().size())
                            + " followEvents=" + (followTempo == null ? -1 : followTempo.events().size())
                            + " leadSegments=" + (leadTempo == null ? -1 : leadTempo.segments().size())
                            + " followSegments=" + (followTempo == null ? -1 : followTempo.segments().size())
                            + " leadStableRanges=" + (leadTempo == null ? -1 : leadTempo.stableRanges().size())
                            + " followStableRanges=" + (followTempo == null ? -1 : followTempo.stableRanges().size()));
                    int leadId = id(chain.getArg(5));
                    int followId = id(chain.getArg(6));
                    int pairDurationMask = tahoeDuration.pairDurationComplexities(chain.getArg(5), chain.getArg(6));
                    emit("tahoe-smart-duration leadItem=" + leadId + " followItem=" + followId
                            + " pairMask=" + pairDurationMask
                            + " durationAdmission=" + TahoeDuration.smartDurationAdmission(pairDurationMask));
                    float followLocalSeconds = (Float) begin.invoke(follow) - (Float) chain.getArg(3);
                    Object followAnalysis = getAnalysis.invoke(chain.getThisObject(), chain.getArg(6));
                    String analysisId = followAnalysis == null ? null : (String) getId.invoke(followAnalysis);
                    List<TahoeVocalInterval> vocals = vocalsFor(analysisId);
                    Object loudnessCurveValue = followAnalysis == null ? null : getLoudness.invoke(followAnalysis);
                    var loudness = loudnessCurveValue == null ? null
                            : (Float[]) getLoudnessValues.invoke(loudnessCurveValue);
                    Object grid = followAnalysis == null ? null : getBeats.invoke(followAnalysis);
                    Integer[] beatTimes = grid == null ? null : (Integer[]) getBeatTimes.invoke(grid);
                    emitRecipeVocalFactor(followLocalSeconds, vocals, beatTimes);
                    Object leadAnalysis = getAnalysis.invoke(chain.getThisObject(), chain.getArg(5));
                    String leadAnalysisId = leadAnalysis == null ? null : (String) getId.invoke(leadAnalysis);
                    var leadVocals = vocalsFor(leadAnalysisId);
                    TahoeMusicalInput leadMusic = null, followMusic = null;
                    if (FallbackPlaybackFixture.ALL_STYLES) {
                        try {
                            leadMusic = TahoeMusicalInput.read(leadAnalysis);
                            followMusic = TahoeMusicalInput.read(followAnalysis);
                        } catch (ReflectiveOperationException | RuntimeException failure) {
                            emit("tahoe-music-input-error reason=" + failure.getClass().getSimpleName());
                        }
                        emit("tahoe-music-input leadItem=" + leadId + " followItem=" + followId
                                + " leadResolved=" + (leadMusic != null) + " followResolved=" + (followMusic != null)
                                + " leadVocalMap=" + (leadVocals != null) + " followVocalMap=" + (vocals != null)
                                + " leadAcousticness=" + musicalScalar(leadMusic, true)
                                + " leadDanceability=" + musicalScalar(leadMusic, false)
                                + " followAcousticness=" + musicalScalar(followMusic, true)
                                + " followDanceability=" + musicalScalar(followMusic, false)
                                + " beatPreference=" + TahoeMusicalInput.beatPreference(leadMusic, followMusic));
                    }
                    Object leadCurve = leadAnalysis == null ? null : getLoudness.invoke(leadAnalysis);
                    var leadLoudness = leadCurve == null ? null : (Float[]) getLoudnessValues.invoke(leadCurve);
                    Long leadMs = catalogDuration(leadId, leadStoreId);
                    Long followMs = catalogDuration(followId, followStoreId);
                    observePolicyMusicalInputs(placement, leadMusic, followMusic);
                    observePolicyTempos(placement, leadTempo, followTempo);
                    observePolicyGenres(placement, leadStoreId, followStoreId);
                    probeLoudnessRegions(leadId, followId, leadMs, followMs,
                            leadLoudness, loudness, leadTempo, followTempo, placement);
                    submitCandidatePair(new PendingCandidatePair(leadId, followId, leadStoreId,
                            followStoreId, vocals, loudness == null ? null : loudness.clone(),
                            leadLoudness == null ? null : leadLoudness.clone(), leadVocals, leadMusic, followMusic,
                            leadAnalysisId, analysisId, placement,
                            leadMs == null || followMs == null || leadTempo == null || followTempo == null));
                    Object leadGrid = leadAnalysis == null ? null : getBeats.invoke(leadAnalysis);
                    List<Double> leadWindows = barWindowPeriods(leadGrid, getBeatTimes, getBarTimes, 8);
                    for (int barCount : TahoeBeatRecipeSupport.diagnosticBarCounts()) {
                        List<Double> followWindows = barWindowPeriods(grid, getBeatTimes, getBarTimes, barCount);
                        long[] counts = new long[3];
                        for (double leadPeriod : leadWindows) {
                            for (double followPeriod : followWindows) {
                                int relation = TahoeDuration.windowRelationship(leadPeriod, followPeriod, barCount);
                                if (relation >= 0) counts[relation]++;
                            }
                        }
                        emit("style-eight-pairs leadWindows=" + leadWindows.size()
                                + " followWindows=" + followWindows.size() + " followBars=" + barCount
                                + " halfTempo=" + counts[0] + " sameTempo=" + counts[1]
                                + " doubleTempo=" + counts[2]);
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                emit("recipe-timing-error reason=" + failure.getClass().getSimpleName());
            }
            return result;
        });
    }

    /** The app's AudioAnalysis model does not carry the flexml event scores, and
     *  it may serve the pair from its local cache without any network GET. In
     *  that case the mirrored probe never sees the song and the module cannot
     *  plan. Fetch the flexml payload ourselves through the captured HTTP
     *  stack; the response path caches the tempo and resumes the pair. */
    /** When {@code spatialOffsets} arrives asynchronously after a provisional plan
     *  was already frozen, reset the publication gate (if not yet armed) so the
     *  pair re-freezes with exact spatial alignment or complexity downgrade. */
    private void reevaluateSpatialOnMetaArrival(String catalogId) {
        if (catalogId == null) return;
        java.util.List<PlacementRequest> targets = new java.util.ArrayList<>();
        synchronized (latestPlacements) {
            for (PlacementRequest req : latestPlacements.values()) {
                if (req == null) continue;
                String leadId = null, followId = null;
                try { leadId = reflectString(req.leadItem(), "getSubscriptionStoreId"); } catch (ReflectiveOperationException ignored) {}
                try { followId = reflectString(req.followItem(), "getSubscriptionStoreId"); } catch (ReflectiveOperationException ignored) {}
                if (catalogId.equals(leadId) || catalogId.equals(followId)) {
                    Object control = req.control();
                    boolean leadSpatial = isSpatialHolder(control, req.leadHolder());
                    boolean followSpatial = isSpatialHolder(control, req.followHolder());
                    if (!leadSpatial && !followSpatial) continue;
                    boolean armed;
                    synchronized (armedTransitions) {
                        armed = armedTransitions.get(control) == req.followHolder();
                    }
                    if (!armed) {
                        if (activePlanPlacement == req
                                || (activePlanPlacement != null && activePlanPlacement.control() == control)) {
                            activePlanPlacement = null;
                            activePlanAlgorithm = null;
                            frozenPlan = null;
                            beatMatchedPlan = null;
                            sampledBeatMatchedPlan = null;
                            policyBeatPublication = null;
                            policyEmptyPublication = null;
                        }
                        allStylePublications.put(control, new TahoePolicyPublication<>(req));
                        clearNativeWindowInHost(control);
                        synchronized (smartRequests) {
                            var prior = smartRequests.get(control);
                            if (prior != null && prior.candidate() != null) {
                                smartRequests.put(control, prior.withoutCandidate());
                            }
                        }
                        targets.add(req);
                    }
                }
            }
        }
        for (PlacementRequest target : targets) {
            disarmPreArmedOutgoingLane(target.control(), target.leadHolder());
            reconsiderPolicyLateInput(target);
        }
    }

    private void ensureFlexTempo(String storeId, String role, int item) {
        if (storeId == null || !storeId.matches("[0-9]{1,20}")) return;
        // Load persistent local data immediately so offline playback works with zero wait,
        // then still allow one online refresh per session so newer server data replaces local.
        if (flexTempoBySong.get(storeId) == null) {
            loadFlexLocalDataIfPresent(storeId);
        }
        ensureSpatialMetaById(storeId);
        if (flexOnlineRefreshed.contains(storeId)) return;
        var fetch = flexAnalysisFetch;
        if (fetch == null) return;
        if (fetch.apply(storeId))
            emit("tahoe-flex-analysis-requested role=" + role + " item=" + item + " store=" + storeId);
    }

    /** Pair analysis for the unified policy, driven from the composer entry we
     *  own. The identical work inside setAutomations is dead while the app's
     *  transition is suppressed, so it can no longer be the only entry point. */
    private void observeComposerPair(Object control, Object leadItem, Object followItem) {
        if (!active || control == null || leadItem == null || followItem == null
                || tahoeDuration == null || pairGetAnalysis == null) return;
        PlacementRequest placement = latestPlacements.get(control);
        if (placement == null || placement.leadItem() != leadItem || placement.followItem() != followItem)
            return;
        synchronized (observedPairSequence) {
            Long prior = observedPairSequence.get(control);
            if (prior != null && prior == placement.sequence()) return;
            observedPairSequence.put(control, placement.sequence());
        }
        try {
            int leadId = id(leadItem), followId = id(followItem);
            String leadStoreId = (String) pairGetStoreId.invoke(leadItem);
            String followStoreId = (String) pairGetStoreId.invoke(followItem);
            Object leadAnalysis = pairGetAnalysis.invoke(control, leadItem);
            String leadAnalysisId = leadAnalysis == null ? null : (String) pairGetId.invoke(leadAnalysis);
            List<TahoeVocalInterval> leadVocals = vocalsFor(leadAnalysisId);
            Object leadGrid = leadAnalysis == null ? null : pairGetBeats.invoke(leadAnalysis);
            Long leadMs = catalogDuration(leadId, leadStoreId);
            Long followMs = catalogDuration(followId, followStoreId);
            Object followAnalysis = pairGetAnalysis.invoke(control, followItem);
            String analysisId = followAnalysis == null ? null : (String) pairGetId.invoke(followAnalysis);
            List<TahoeVocalInterval> vocals = vocalsFor(analysisId);
            Object grid = followAnalysis == null ? null : pairGetBeats.invoke(followAnalysis);
            FlexTempo leadTempo = tempoFor(leadStoreId);
            FlexTempo followTempo = tempoFor(followStoreId);
            if (leadTempo == null && leadStoreId != null && leadGrid != null) {
                leadTempo = fallbackTempo((Integer[]) pairGetBeatTimes.invoke(leadGrid),
                        (Integer[]) pairGetBarTimes.invoke(leadGrid), leadMs == null ? 0 : leadMs);
                if (leadTempo != null) fallbackTempoBySong.put(leadStoreId, leadTempo);
            }
            if (followTempo == null && followStoreId != null && grid != null) {
                followTempo = fallbackTempo((Integer[]) pairGetBeatTimes.invoke(grid),
                        (Integer[]) pairGetBarTimes.invoke(grid), followMs == null ? 0 : followMs);
                if (followTempo != null) fallbackTempoBySong.put(followStoreId, followTempo);
            }
            emit("flex-analysis-pair leadItem=" + leadId + " followItem=" + followId
                    + " leadEvents=" + (leadTempo == null ? -1 : leadTempo.events().size())
                    + " followEvents=" + (followTempo == null ? -1 : followTempo.events().size())
                    + " leadSegments=" + (leadTempo == null ? -1 : leadTempo.segments().size())
                    + " followSegments=" + (followTempo == null ? -1 : followTempo.segments().size())
                    + " leadStableRanges=" + (leadTempo == null ? -1 : leadTempo.stableRanges().size())
                    + " followStableRanges=" + (followTempo == null ? -1 : followTempo.stableRanges().size())
                    + " leadSource=" + (leadStoreId == null ? "missing"
                        : flexTempoBySong.get(leadStoreId) != null ? "flexml" : "analysis-bars")
                    + " followSource=" + (followStoreId == null ? "missing"
                        : flexTempoBySong.get(followStoreId) != null ? "flexml" : "analysis-bars"));
            int pairDurationMask = tahoeDuration.pairDurationComplexities(leadItem, followItem);
            emit("tahoe-smart-duration leadItem=" + leadId + " followItem=" + followId
                    + " pairMask=" + pairDurationMask
                    + " durationAdmission=" + TahoeDuration.smartDurationAdmission(pairDurationMask));
            Object loudnessCurveValue = followAnalysis == null ? null : pairGetLoudness.invoke(followAnalysis);
            Float[] loudness = loudnessCurveValue == null ? null
                    : (Float[]) pairGetLoudnessValues.invoke(loudnessCurveValue);
            TahoeMusicalInput leadMusic = null, followMusic = null;
            if (FallbackPlaybackFixture.ALL_STYLES) {
                try {
                    leadMusic = TahoeMusicalInput.read(leadAnalysis);
                    followMusic = TahoeMusicalInput.read(followAnalysis);
                } catch (ReflectiveOperationException | RuntimeException failure) {
                    emit("tahoe-music-input-error reason=" + failure.getClass().getSimpleName());
                }
                emit("tahoe-music-input leadItem=" + leadId + " followItem=" + followId
                        + " leadResolved=" + (leadMusic != null) + " followResolved=" + (followMusic != null)
                        + " leadVocalMap=" + (leadVocals != null) + " followVocalMap=" + (vocals != null)
                        + " leadAcousticness=" + musicalScalar(leadMusic, true)
                        + " leadDanceability=" + musicalScalar(leadMusic, false)
                        + " followAcousticness=" + musicalScalar(followMusic, true)
                        + " followDanceability=" + musicalScalar(followMusic, false)
                        + " beatPreference=" + TahoeMusicalInput.beatPreference(leadMusic, followMusic));
            }
            Object leadCurve = leadAnalysis == null ? null : pairGetLoudness.invoke(leadAnalysis);
            Float[] leadLoudness = leadCurve == null ? null
                    : (Float[]) pairGetLoudnessValues.invoke(leadCurve);
            if (leadMs == null && placement != null && placement.assetDurationUs() != null)
                leadMs = placement.assetDurationUs() / 1000;
            if (followMs == null && placement != null && placement.incomingAssetDurationUs() != null)
                followMs = placement.incomingAssetDurationUs() / 1000;
            observePolicyMusicalInputs(placement, leadMusic, followMusic);
            observePolicyTempos(placement, leadTempo, followTempo);
            observePolicyGenres(placement, leadStoreId, followStoreId);
            probeLoudnessRegions(leadId, followId, leadMs, followMs,
                    leadLoudness, loudness, leadTempo, followTempo, placement);
            submitCandidatePair(new PendingCandidatePair(leadId, followId, leadStoreId, followStoreId,
                    vocals, loudness == null ? null : loudness.clone(),
                    leadLoudness == null ? null : leadLoudness.clone(), leadVocals, leadMusic, followMusic,
                    leadAnalysisId, analysisId, placement,
                    leadMs == null || followMs == null || leadTempo == null || followTempo == null));
            ensureFlexTempo(leadStoreId, "lead", leadId);
            ensureFlexTempo(followStoreId, "follow", followId);
            List<Double> leadWindows = barWindowPeriods(leadGrid, pairGetBeatTimes, pairGetBarTimes, 8);
            for (int barCount : List.of(4, 8, 16)) {
                List<Double> followWindows = barWindowPeriods(grid, pairGetBeatTimes, pairGetBarTimes, barCount);
                long[] counts = new long[3];
                for (double leadPeriod : leadWindows) {
                    for (double followPeriod : followWindows) {
                        int relation = TahoeDuration.windowRelationship(leadPeriod, followPeriod, barCount);
                        if (relation >= 0) counts[relation]++;
                    }
                }
                emit("style-eight-pairs leadWindows=" + leadWindows.size()
                        + " followWindows=" + followWindows.size() + " followBars=" + barCount
                        + " halfTempo=" + counts[0] + " sameTempo=" + counts[1]
                        + " doubleTempo=" + counts[2]);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            emit("recipe-timing-error reason=" + failure.getClass().getSimpleName());
        }
    }

    private static List<Double> barWindowPeriods(Object grid, Method getBeatTimes, Method getBarTimes, int barCount)
            throws ReflectiveOperationException {
        if (grid == null) return List.of();
        Integer[] beats = (Integer[]) getBeatTimes.invoke(grid);
        Integer[] bars = (Integer[]) getBarTimes.invoke(grid);
        if (beats == null || bars == null) return List.of();

        java.util.Map<Integer, Integer> ordinals = new java.util.HashMap<>();
        for (int i = 0; i < beats.length; i++) {
            if (beats[i] != null) ordinals.putIfAbsent(beats[i], i);
        }
        List<Double> periods = new ArrayList<>();
        int run = 0;
        int previous = -1;
        for (int i = 0; i < bars.length; i++) {
            Integer bar = bars[i];
            Integer endOrdinal = bar == null ? null : ordinals.get(bar);
            if (endOrdinal == null || bar < 0 || bar <= previous) {
                run = 0;
                continue;
            }
            previous = bar;
            if (++run <= barCount) continue;
            int start = bars[i - barCount];
            int beatCount = endOrdinal - ordinals.get(start);
            if (beatCount > 0) periods.add((bar - start) / (1000.0 * beatCount));
        }
        return periods;
    }

    private void emitRecipeVocalFactor(float followLocalSeconds, List<TahoeVocalInterval> vocals,
                                       Integer[] beatTimes) {
        if (!Float.isFinite(followLocalSeconds) || followLocalSeconds < 0 || vocals == null || beatTimes == null) {
            emit("recipe-vocal-factor-skipped reason=missing-input");
            return;
        }
        long followMs = Math.round((double) followLocalSeconds * 1000);
        int index = -1;
        for (int i = 0; i < beatTimes.length; i++) {
            if (beatTimes[i] != null && beatTimes[i] == followMs) {
                index = i;
                break;
            }
        }
        if (index < 0) {
            emit("recipe-vocal-factor-skipped reason=no-exact-beat followLocalMs=" + followMs);
            return;
        }
        Integer leadBeat = index < 4 ? null : beatTimes[index - 4];
        boolean significant = leadBeat != null && leadBeat >= 0
                && vocals.stream().anyMatch(interval -> TahoeDuration.significantVocalInterval(
                        interval.startSeconds(), interval.endSeconds(), interval.strength(), leadBeat / 1000.0));
        emit("recipe-vocal-factor followLocalMs=" + followMs + " beatIndex=" + index
                + " hasLeadBeat=" + (leadBeat != null && leadBeat >= 0)
                + " factor=" + TahoeDuration.vocalScoreFactor(significant));
    }

    private static int arrayLength(Method getter, Object receiver) throws ReflectiveOperationException {
        Object[] values = receiver == null ? null : (Object[]) getter.invoke(receiver);
        return values == null ? -1 : values.length;
    }

    private Hooker resultEvent(String event) {
        return chain -> {
            if (active && "composer".equals(event)) {
                emit("composer-enter leadItem=" + id(chain.getArg(0))
                        + " followItem=" + id(chain.getArg(1))
                        + " durationProbe=" + durationStatus + " queueProbe=" + queueSourceStatus);
                if (tahoeDuration != null) {
                    try {
                        tahoeDuration.compare(chain.getArg(0), id(chain.getArg(0)), "lead",
                                TransitionDiagnostics::emit);
                        tahoeDuration.compare(chain.getArg(1), id(chain.getArg(1)), "follow",
                                TransitionDiagnostics::emit);
                    } catch (LinkageError failure) {
                        emit("tahoe-duration-error reason=" + failure.getClass().getSimpleName());
                    }
                }
            }
            Object result = chain.proceed();
            if (active) {
                boolean available = result instanceof Boolean ? Boolean.TRUE.equals(result) : result != null;
                emit(event + " available=" + available);
            }
            return result;
        };
    }

    private Hooker argumentEvent(String event) {
        return chain -> {
            Object result = chain.proceed();
            if (active) emit(event + " value=" + chain.getArg(0));
            return result;
        };
    }

    private Object observeSinkPlay(Chain chain) throws Throwable {
        Object trackObj = chain.getThisObject();
        if (trackObj instanceof AudioTrack at) {
            if (exclusiveOutput.isOwnedExclusiveTrack(at) || exclusiveOutput.isInternalHostCall()) {
                return chain.proceed();
            }
            if (exclusiveOutput.isEnabled()) {
                exclusiveOutput.onHostPlay(at);
                if (exclusiveOutput.isIntercepting(at)) {
                    return null;
                }
            }
        }
        long startNs = SystemClock.elapsedRealtimeNanos();
        Object result = chain.proceed();
        long endNs = SystemClock.elapsedRealtimeNanos();
        if (active) {
            Object track = chain.getThisObject();
            TahoeAudioProcessor processor = TRACK_PROCESSORS.get(track);
            if (processor == null && SINK_AUDIO_TRACK_FIELD != null) {
                synchronized (SINK_PROCESSORS) {
                    for (var entry : SINK_PROCESSORS.entrySet()) {
                        Object sink = entry.getKey();
                        TahoeAudioProcessor candidate = entry.getValue();
                        if (sink == null || candidate == null) continue;
                        try {
                            if (SINK_AUDIO_TRACK_FIELD.get(sink) == track) {
                                processor = candidate;
                                TRACK_PROCESSORS.put(track, candidate);
                                break;
                            }
                        } catch (ReflectiveOperationException | RuntimeException ignored) {
                            // Keep looking; another sink may own this track.
                        }
                    }
                }
            }
            if (processor != null) {
                processor.noteSinkPlayBlock(endNs - startNs);
            }
            emit("sink-play object=" + id(track)
                    + " callStartNs=" + startNs + " elapsedNs=" + (endNs - startNs));
        }
        return result;
    }

    /** Observe the existing Android completion gate against a committed native plan.
     * Renderer clocks are in renderer time; convert with the matching holder before
     * comparing song positions. These observations never drive release or volume. */
    private void installClockEndpointProbe(ClassLoader loader, Class<?> fade, Class<?> period,
                                          Class<?> player, Method rendererIndex, Method periodTime)
            throws ReflectiveOperationException {
        Class<?> renderer = Class.forName("com.google.android.exoplayer2.Renderer", false, loader);
        Class<?> clock = Class.forName("com.google.android.exoplayer2.util.MediaClock", false, loader);
        Method rendererClock = renderer.getMethod("getMediaClock");
        Method clockPosition = clock.getMethod("getPositionUs");
        Method phase = fade.getMethod("getCrossFadePhase");
        var renderers = fade.getDeclaredField("renderers");
        var paused = fade.getDeclaredField("paused");
        var outgoingLevel = fade.getDeclaredField("fadeOutLevel");
        var incomingLevel = fade.getDeclaredField("fadeInLevel");
        var audioFade = player.getDeclaredField("audioFadeControl");
        for (var field : List.of(renderers, paused, outgoingLevel, incomingLevel, audioFade)) {
            field.setAccessible(true);
        }
        Hooker sample = chain -> {
            Object control = chain.getThisObject();
            Object result = chain.proceed();
            var observation = clockObservations.get(control);
            if (!active || observation == null || observation.outgoing != chain.getArg(0)
                    || observation.incoming != chain.getArg(1)) return result;
            Object[] array = (Object[]) renderers.get(control);
            long[] songUs = new long[2];
            Object[] holders = {observation.outgoing, observation.incoming};
            for (int lane = 0; lane < 2; lane++) {
                int index = (Integer) rendererIndex.invoke(holders[lane]);
                if (index < 0 || index >= array.length) return result;
                Object mediaClock = rendererClock.invoke(array[index]);
                if (mediaClock == null) return result;
                songUs[lane] = (Long) periodTime.invoke(holders[lane], clockPosition.invoke(mediaClock));
            }
            String currentPhase = String.valueOf(phase.invoke(control));
            long plannedEndUs = Math.round(observation.plan.outgoingEndState().song() * 1_000_000);
            boolean atEnd = songUs[0] >= plannedEndUs;
            if (!currentPhase.equals(observation.previousPhase) || (atEnd && !observation.crossedEnd)) {
                emit("tahoe-clock-endpoint request=" + observation.request
                        + " phase=" + currentPhase + " paused=" + paused.getBoolean(control)
                        + " outgoingSongUs=" + songUs[0] + " incomingSongUs=" + songUs[1]
                        + " plannedOutgoingEndUs=" + plannedEndUs
                        + " plannedIncomingEndUs="
                        + Math.round(observation.plan.incomingEndState().song() * 1_000_000)
                        + " outgoingDeltaUs=" + (songUs[0] - plannedEndUs)
                        + " outgoingLevel=" + outgoingLevel.getFloat(control)
                        + " incomingLevel=" + incomingLevel.getFloat(control)
                        + " crossedEnd=" + atEnd + " mode=shadow");
            }
            observation.previousPhase = currentPhase;
            observation.crossedEnd |= atEnd;
            return result;
        };
        List<HookHandle> installed = new ArrayList<>();
        try {
            installed.add(hook(exact(fade, "doCrossFade", void.class, period, period, long.class))
                    .setExceptionMode(ExceptionMode.PROTECTIVE).intercept(sample));
            installed.add(hook(exact(player, "shouldReleaseFadeOutPeriod", boolean.class, boolean.class))
                    .setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                        Object result = chain.proceed();
                        Object control = audioFade.get(chain.getThisObject());
                        var observation = clockObservations.get(control);
                        boolean forced = Boolean.TRUE.equals(chain.getArg(0));
                        boolean heldBySmartTail = active && !forced && Boolean.TRUE.equals(result)
                                && TahoeAudioProcessor.smartTailReleaseHeld();
                        long nowNs = System.nanoTime();
                        boolean logGate = !heldBySmartTail || (nowNs - lastSmartTailGateLogNs) >= 1_000_000_000L;
                        if (heldBySmartTail && logGate) {
                            lastSmartTailGateLogNs = nowNs;
                        }
                        if (active && Boolean.TRUE.equals(result) && observation != null && logGate) {
                            emit("tahoe-clock-release-gate request=" + observation.request
                                    + " forced=" + chain.getArg(0)
                                    + " phase=" + phase.invoke(control)
                                    + " crossedEnd=" + observation.crossedEnd + " mode=shadow");
                        }
                        if (heldBySmartTail) {
                            if (logGate) {
                                emit("tahoe-smart-tail-release-held request="
                                        + (observation == null ? -1 : observation.request)
                                        + " forced=" + forced);
                            }
                            return Boolean.FALSE;
                        }
                        return result;
                    }));
            installed.add(hook(exact(fade, "reset", void.class))
                    .setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                        clockObservations.remove(chain.getThisObject());
                        return chain.proceed();
                    }));
        } catch (RuntimeException | LinkageError failure) {
            installed.forEach(HookHandle::unhook);
            throw failure;
        }
    }

    private void observeSmartClockStart(Object control, Object outgoing, Object incoming,
                                       Object outgoingItem, Object incomingItem,
                                       SmartCandidate candidate) {
        if (outgoing == null || incoming == null || outgoing == incoming) {
            emit("tahoe-clock-context-skipped reason=missing-or-aliased-identity mode=shadow");
            return;
        }
        boolean alreadyObserved;
        synchronized (observedClockPairs) {
            var old = observedClockPairs.get(control);
            alreadyObserved = old != null && old.outgoing() == outgoing && old.incoming() == incoming;
        }
        if (alreadyObserved) return;
        clockObservations.remove(control);
        if (candidate == null || (!TahoeStyleCatalog.liveSmart(candidate.style()))) {
            emit("tahoe-clock-context-unobserved lead=" + id(outgoingItem) + " follow=" + id(incomingItem)
                    + " leadPeriod=" + id(outgoing) + " followPeriod=" + id(incoming)
                    + " reason=non-smart-or-unapplied-plan mode=shadow");
            return;
        }
        var previous = playbackContexts.snapshot(outgoing, incoming);
        if (!previous.known()) {
            emit("tahoe-clock-plan-skipped request=" + candidate.request()
                    + " reason=unknown-previous-state outgoingKnown=" + previous.outgoing().known()
                    + " incomingKnown=" + previous.incoming().known() + " mode=shadow");
            return;
        }
        try {
            var regions = candidate.regions();
            var plan = TahoeSmartClockPlan.noRate(regions.outgoingStart(), regions.outgoingEnd(),
                    regions.incomingStart(), regions.incomingEnd(),
                    previous.outgoing().previous(), previous.incoming().previous());
            if (plan == null) {
                emit("tahoe-clock-plan-skipped request=" + candidate.request()
                        + " reason=invalid-native-plan mode=shadow");
                return;
            }
            var recipeBinding = TahoeSmartRecipe.bind(plan);
            emit("tahoe-smart-recipe request=" + candidate.request()
                    + " start=" + recipeBinding.start()
                    + " end=" + recipeBinding.end()
                    + " playbackEndState=" + recipeBinding.playbackEndState()
                    + " duration=" + recipeBinding.transitionDuration()
                    + " schedule=unresolved mode=shadow");
            boolean snapshotValid = playbackContexts.matches(outgoing, incoming, previous);
            if (snapshotValid) {
                clockObservations.put(control,
                        new ClockObservation(outgoing, incoming, candidate.request(), plan));
                synchronized (observedClockPairs) {
                    observedClockPairs.put(control, new ClockPair(outgoing, incoming));
                }
            }
            emit("tahoe-clock-plan request=" + candidate.request() + " style=" + candidate.style()
                    + " lead=" + id(outgoingItem) + " follow=" + id(incomingItem)
                    + " leadPeriod=" + id(outgoing) + " followPeriod=" + id(incoming)
                    + clockStateFields("outgoingPrevious", previous.outgoing().previous())
                    + clockStateFields("incomingPrevious", previous.incoming().previous())
                    + " outgoingOriginSong=" + plan.outgoingOrigin().song()
                    + " outgoingOriginStretched=" + plan.outgoingOrigin().stretchedSong()
                    + " incomingOriginSong=" + plan.incomingOrigin().song()
                    + " incomingOriginStretched=" + plan.incomingOrigin().stretchedSong()
                    + " transitionStart=" + plan.transitionStart() + " transitionEnd=" + plan.transitionEnd()
                    + clockStateFields("outgoingEnd", plan.outgoingEndState())
                    + clockStateFields("incomingEnd", plan.incomingEndState())
                    + " snapshotValid=" + snapshotValid + " committed=false mode=shadow");
            // This observes a native Android transition, not execution of this Tahoe plan.
            // Keep diagnostics; observation never publishes end states, so it cannot
            // become next-pair previous and must not poison the context either.
        } catch (RuntimeException | LinkageError failure) {
            emit("tahoe-clock-plan-error request=" + candidate.request()
                    + " reason=" + failure.getClass().getSimpleName() + " mode=shadow");
        }
    }

    /** Diagnostic only: compares the overlapping prefix of consecutive outgoing buffers.
     *  If the sink re-delivers the same audio the difference is ~0; a large difference
     *  means the presentation timestamps advance slower than the sample count and the
     *  buffers are actually contiguous. */
    private static void probeSmartOutgoing(SmartOutgoing outgoing, ByteBuffer submitted,
                                           int frames, long songFrame, int sampleBytes,
                                           long songUs) {
        if (outgoing.probeLeft <= 0 || frames <= 0 || frames > 16384
                || (sampleBytes != 2 && sampleBytes != 4)) return;
        outgoing.probeLeft--;
        int bytes = frames * 2 * sampleBytes;
        ByteBuffer view = submitted.duplicate().order(java.nio.ByteOrder.nativeOrder());
        byte[] raw = new byte[bytes];
        view.get(raw);
        byte[] prev = outgoing.probePrev;
        long prevFrame = outgoing.probePrevFrame;
        int prevFrames = outgoing.probePrevFrames;
        outgoing.probePrev = raw;
        outgoing.probePrevFrame = songFrame;
        outgoing.probePrevFrames = frames;
        if (prev == null) return;
        long delta = songFrame - prevFrame;
        int overlap = (int) Math.min(prevFrames - delta, frames);
        if (delta < 0 || overlap <= 0) {
            emit("tahoe-smart-outgoing-overlap songUs=" + songUs + " deltaFrames=" + delta
                    + " frames=" + frames + " overlap=" + overlap + " match=none");
            return;
        }
        ByteBuffer prevView = ByteBuffer.wrap(prev).order(java.nio.ByteOrder.nativeOrder());
        ByteBuffer nowView = ByteBuffer.wrap(raw).order(java.nio.ByteOrder.nativeOrder());
        double max = 0.0;
        double sum = 0.0;
        int samples = overlap * 2;
        int base = (int) delta * 2;
        for (int i = 0; i < samples; i++) {
            double a;
            double b;
            if (sampleBytes == 4) {
                a = prevView.getFloat((base + i) * 4);
                b = nowView.getFloat(i * 4);
            } else {
                a = prevView.getShort((base + i) * 2) / 32768.0;
                b = nowView.getShort(i * 2) / 32768.0;
            }
            double d = Math.abs(a - b);
            if (d > max) max = d;
            sum += d;
        }
        emit("tahoe-smart-outgoing-overlap songUs=" + songUs + " deltaFrames=" + delta
                + " frames=" + frames + " overlap=" + overlap
                + " maxDiff=" + String.format(java.util.Locale.ROOT, "%.6f", max)
                + " meanDiff=" + String.format(java.util.Locale.ROOT, "%.6f", sum / samples)
                + " match=" + (max < 0.0005));
    }

    private static int pcmSampleBytes(int encoding) {
        return switch (encoding) {
            case AudioFormat.ENCODING_PCM_16BIT -> 2;
            case TahoeAudioProcessor.EXO_PCM_24BIT, AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3;
            case AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4;
            default -> 0;
        };
    }

    private static int formatInt(Object format, String field) {
        if (format == null) return 0;
        try {
            return format.getClass().getField(field).getInt(format);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return 0;
        }
    }

    private static String formatString(Object format, String field) {
        if (format == null) return "null";
        try {
            Object value = format.getClass().getField(field).get(format);
            return value == null ? "null" : String.valueOf(value);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return "err";
        }
    }

    @SuppressWarnings("unchecked")
    private static java.util.List<byte[]> formatInitializationData(Object format) {
        if (format == null) return java.util.List.of();
        try {
            Object value = format.getClass().getField("initializationData").get(format);
            return value instanceof java.util.List<?> list ? (java.util.List<byte[]>) list : java.util.List.of();
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return java.util.List.of();
        }
    }

    private static String formatInitHead(Object format, int max) {
        var data = formatInitializationData(format);
        if (data.isEmpty()) return "none";
        var bytes = data.get(0);
        if (bytes == null) return "null";
        var out = new StringBuilder().append(bytes.length).append(':');
        for (int i = 0; i < bytes.length && i < max; i++)
            out.append(String.format(java.util.Locale.ROOT, "%02x", bytes[i]));
        return out.toString();
    }

    /** Read-only derivation of the incoming PCM sample width from the source
     *  Format. No decoding: ALAC/FLAC carry the depth in their config; AAC
     *  decodes to 16-bit. 0 means unknown and must be resolved at configure. */
    private static int derivedPcmBytes(Object format) {
        int encoding = formatInt(format, "pcmEncoding");
        if (encoding > 0) return pcmSampleBytes(encoding);
        String codecs = formatString(format, "codecs").toLowerCase(java.util.Locale.ROOT);
        String mime = formatString(format, "sampleMimeType").toLowerCase(java.util.Locale.ROOT);
        String kind = codecs + "|" + mime;
        var data = formatInitializationData(format);
        byte[] config = data.isEmpty() ? null : data.get(0);
        if (config != null && kind.contains("alac")) {
            // ALACSpecificConfig: bitDepth is byte 5; some extractors prepend a
            // 12-byte 'alac' atom, so use the trailing 24-byte config.
            int offset = config.length >= 24 ? config.length - 24 : -1;
            if (offset >= 0) {
                int depth = config[offset + 5] & 0xFF;
                return switch (depth) {
                    case 16 -> 2;
                    case 24 -> 3;
                    case 32 -> 4;
                    default -> 0;
                };
            }
        }
        if (config != null && kind.contains("flac")) {
            // STREAMINFO body is 34 bytes; bits-per-sample lives at bit 103.
            int offset = config.length >= 34 ? config.length - 34 : -1;
            if (offset >= 0) {
                int bpsMinus1 = ((config[offset + 12] & 0x01) << 4)
                        | ((config[offset + 13] & 0xF0) >> 4);
                int depth = bpsMinus1 + 1;
                return switch (depth) {
                    case 16 -> 2;
                    case 24 -> 3;
                    case 32 -> 4;
                    default -> 0;
                };
            }
        }
        if (kind.contains("mp4a") || kind.contains("aac") || kind.contains("raw") || kind.contains("pcm"))
            return 2;
        return 0;
    }

    private static int trackEncoding(Object track) {
        return track instanceof AudioTrack audio ? audio.getAudioFormat() : 0;
    }

    private static String clockStateFields(String prefix, TahoeSmartClockPlan.PlaybackEndState state) {
        return " " + prefix + "Song=" + (state == null ? "none" : state.song())
                + " " + prefix + "Stretched=" + (state == null ? "none" : state.stretchedSong());
    }

    private Hooker stateEvent(String event) {
        return chain -> {
            Object result = chain.proceed();
            if (active) emit(event + " object=" + id(chain.getThisObject()));
            return result;
        };
    }

    private Hooker rateLimitedTrueEvent(String event) {
        AtomicInteger next = new AtomicInteger();
        return chain -> {
            Object result = chain.proceed();
            if (active && Boolean.TRUE.equals(result)) {
                int now = (int) (SystemClock.elapsedRealtime() / 1000);
                int previous = next.get();
                if (now >= previous && next.compareAndSet(previous, now + 1)) emit(event);
            }
            return result;
        };
    }

    private Object observeRate(Chain chain) throws Throwable {
        Object result = chain.proceed();
        if (active) {
            AudioTrack track = (AudioTrack) chain.getThisObject();
            PlaybackParams actual = track.getPlaybackParams();
            emit("sink-rate object=" + id(track) + " speed=" + actual.getSpeed() + " pitch=" + actual.getPitch());
        }
        return result;
    }

    private Object observeMediaSessionSetActive(Chain chain) throws Throwable {
        return exclusiveOutput.onHostMediaSessionActive(
                (android.media.session.MediaSession) chain.getThisObject(), chain::proceed);
    }

    private Object observeMediaSessionSetPlaybackState(Chain chain) throws Throwable {
        return exclusiveOutput.onHostMediaSessionPlaybackState(
                (android.media.session.MediaSession) chain.getThisObject(),
                (android.media.session.PlaybackState) chain.getArg(0), chain::proceed);
    }

    private Object observeMediaSessionSetPlaybackToLocal(Chain chain) throws Throwable {
        if (exclusiveOutput.isInternalSessionCall() || chain.getArg(0) == null) return chain.proceed();
        return exclusiveOutput.onHostSetPlaybackToLocal(
                (android.media.session.MediaSession) chain.getThisObject(),
                (android.media.AudioAttributes) chain.getArg(0), chain::proceed);
    }

    private Object observeMediaSessionSetPlaybackToRemote(Chain chain) throws Throwable {
        if (exclusiveOutput.isInternalSessionCall() || chain.getArg(0) == null) return chain.proceed();
        return exclusiveOutput.onHostSetPlaybackToRemote(
                (android.media.session.MediaSession) chain.getThisObject(),
                (android.media.VolumeProvider) chain.getArg(0), chain::proceed);
    }

    private Object observeMediaSessionRelease(Chain chain) throws Throwable {
        return exclusiveOutput.onHostMediaSessionReleased(
                (android.media.session.MediaSession) chain.getThisObject(), chain::proceed);
    }

    private Object observeActivitySetVolumeControlStream(Chain chain) throws Throwable {
        if (!Boolean.TRUE.equals(INTERNAL_VOLUME_STREAM_CALL.get())
                && exclusiveOutput.shouldUseRemoteVolumeBar()) {
            Object arg0 = chain.getArg(0);
            if (arg0 instanceof Integer stream && stream == android.media.AudioManager.STREAM_MUSIC) {
                return chain.proceed(new Object[]{ android.media.AudioManager.USE_DEFAULT_STREAM_TYPE });
            }
        }
        return chain.proceed();
    }

    private Object observeSinkPause(Chain chain) throws Throwable {
        Object obj = chain.getThisObject();
        if (obj instanceof AudioTrack at) {
            if (exclusiveOutput.isOwnedExclusiveTrack(at) || exclusiveOutput.isInternalHostCall()) {
                return chain.proceed();
            }
            exclusiveOutput.onHostPause(at);
            if (exclusiveOutput.isIntercepting(at)) return null;
        }
        Object result = chain.proceed();
        if (active) emit("sink-pause object=" + id(obj));
        return result;
    }

    private Object observeSinkFlush(Chain chain) throws Throwable {
        Object obj = chain.getThisObject();
        if (obj instanceof AudioTrack at) {
            if (exclusiveOutput.isOwnedExclusiveTrack(at)) return chain.proceed();
            exclusiveOutput.onHostFlushOrStop(at);
            if (exclusiveOutput.isIntercepting(at)) return null;
        }
        Object result = chain.proceed();
        if (active) emit("sink-flush object=" + id(obj));
        return result;
    }

    private Object observeSinkStop(Chain chain) throws Throwable {
        Object obj = chain.getThisObject();
        if (obj instanceof AudioTrack at) {
            if (exclusiveOutput.isOwnedExclusiveTrack(at)) return chain.proceed();
            exclusiveOutput.onHostFlushOrStop(at);
            if (exclusiveOutput.isIntercepting(at)) return null;
        }
        Object result = chain.proceed();
        if (active) emit("sink-stop object=" + id(obj));
        return result;
    }

    private Object observeSinkRelease(Chain chain) throws Throwable {
        Object obj = chain.getThisObject();
        if (obj instanceof AudioTrack at) {
            if (exclusiveOutput.isOwnedExclusiveTrack(at)) return chain.proceed();
            exclusiveOutput.onHostRelease(at);
        }
        Object result = chain.proceed();
        if (active) emit("sink-release object=" + id(obj));
        return result;
    }

    private Object observePlayState(Chain chain) throws Throwable {
        Object obj = chain.getThisObject();
        if (obj instanceof AudioTrack at && !exclusiveOutput.isInternalHostCall()
                && exclusiveOutput.isIntercepting(at)) {
            return exclusiveOutput.virtualPlayState(at);
        }
        return chain.proceed();
    }

    private Object observePlaybackHeadPosition(Chain chain) throws Throwable {
        Object obj = chain.getThisObject();
        if (obj instanceof AudioTrack at && !exclusiveOutput.isInternalHostCall()) {
            if (exclusiveOutput.isIntercepting(at)) {
                return exclusiveOutput.virtualPlaybackHeadPosition(at);
            }
            Object result = chain.proceed();
            if (result instanceof Integer raw) {
                return exclusiveOutput.adjustPostExclusiveHeadPosition(at, raw);
            }
            return result;
        }
        return chain.proceed();
    }

    private Object observeTimestamp(Chain chain) throws Throwable {
        Object obj = chain.getThisObject();
        if (obj instanceof AudioTrack at && exclusiveOutput.isIntercepting(at)) {
            return Boolean.FALSE;
        }
        return chain.proceed();
    }

    private Object observeTailVolume(Chain chain) throws Throwable {
        var track = (AudioTrack) chain.getThisObject();
        float volume = (Float) chain.getArg(0);
        if (exclusiveOutput.isOwnedExclusiveTrack(track)) {
            return chain.proceed();
        }
        exclusiveOutput.onHostVolume(track, volume);
        Object result = chain.proceed();
        if (!active) return result;
        if (GAIN_OWNERSHIP_PROBE) logTrackVolume(track, volume);
        if (volume <= 0f) return result;
        Integer period;
        synchronized (outgoingMutedTracks) {
            period = outgoingMutedTracks.remove(track);
        }
        if (period != null) {
            emit("tahoe-outgoing-tail-volume track=" + id(track) + " period=" + period
                    + " volume=" + volume + " result=" + result
                    + " playState=" + track.getPlayState()
                    + " headFrames=" + Integer.toUnsignedLong(track.getPlaybackHeadPosition()));
        }
        return result;
    }

    /** Throttled per-track volume sample (5 Hz) used to locate Apple's fade gain. */
    private void logTrackVolume(AudioTrack track, float volume) {
        if (track == null) return;
        long now = SystemClock.elapsedRealtimeNanos();
        boolean log;
        synchronized (volumeProbeLog) {
            long[] last = volumeProbeLog.get(track);
            if (last == null) {
                last = new long[]{Long.MIN_VALUE / 2};
                volumeProbeLog.put(track, last);
            }
            log = now - last[0] >= 200_000_000L;
            if (log) last[0] = now;
        }
        if (!log) return;
        emit("tahoe-owner-volume track=" + id(track) + " volume=" + volume
                + " hz=" + track.getSampleRate() + " play=" + track.getPlayState()
                + " head=" + Integer.toUnsignedLong(track.getPlaybackHeadPosition()));
    }

    private static long playbackHeadUs(AudioTrack track) {        return Integer.toUnsignedLong(track.getPlaybackHeadPosition()) * 1_000_000 / track.getSampleRate();
    }

    private int systemMixRate() {
        try {
            var audio = (android.media.AudioManager) application
                    .getSystemService(android.content.Context.AUDIO_SERVICE);
            String value = audio.getProperty(android.media.AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE);
            int parsed = Integer.parseInt(value);
            return parsed >= 8_000 && parsed <= 192_000 ? parsed : 0;
        } catch (RuntimeException failure) {
            return 0;
        }
    }

    private static AudioFormatInfo formatInfo(AudioTrack track) {
        if (track == null) return AudioFormatInfo.unknown();
        AudioFormat format = track.getFormat();
        return AudioFormatInfo.of(format.getEncoding(), format.getSampleRate(),
                format.getChannelCount(), track.isOffloadedPlayback());
    }

    private FeatureSwitches featureSwitches() {
        var snapshot = settings;
        boolean am = isAutoMixEffectivelyEnabled(snapshot);
        if (snapshot == null) {
            return new FeatureSwitches(am, false, false,
                    FeatureSwitches.RATE_AUTO, FeatureSwitches.DEFAULT_EXCLUSIVE_RATE, "auto");
        }
        return new FeatureSwitches(am, snapshot.hqResample(), snapshot.exclusive(),
                snapshot.presetRate(), snapshot.resolveExclusiveRate(), snapshot.outputBits());
    }

    /** AutoMix-only gate. Resampling and exclusive output are unaffected. */
    private boolean autoMixActive() {
        String reason = AutoMixGate.reason(featureSwitches());
        boolean active = reason == null;
        if (lastAutoMixGate == null || lastAutoMixGate != active) {
            lastAutoMixGate = active;
            emit("automix-gate active=" + active + (active ? "" : " reason=" + reason + " path=native"));
        }
        return active;
    }

    /** Phase 1 shadow pass: reports what the preflight layer would decide without
     *  changing any playback behaviour. */
    private void shadowFeaturePreflight(AudioTrack lead, AudioTrack follow) {
        var decision = FeaturePreflight.evaluate(featureSwitches(), formatInfo(lead),
                formatInfo(follow), systemMixRate());
        String key = decision.summaryLine() + "|" + decision.ratePlanLine();
        if (key.equals(lastFeatureDecision)) return;
        lastFeatureDecision = key;
        emit(decision.automixLine());
        emit(decision.resampleLine());
        emit(decision.exclusiveLine());
        emit(decision.ratePlanLine());
        emit(decision.summaryLine() + " mode=shadow");
    }

    private void installProcessorInjection(ClassLoader loader) {
        try {
            Class<?> renderer = Class.forName(TARGET + ".playback.renderer.SVAudioRendererV2", false, loader);
            Class<?> processorInterface = Class.forName(
                    "com.google.android.exoplayer2.audio.AudioProcessor", false, loader);
            Class<?> arrayType = java.lang.reflect.Array.newInstance(processorInterface, 0).getClass();
            Method create = exact(renderer, "createAudioProcessors", arrayType);
            hook(create).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                if (!PROCESSOR_INJECTION_ENABLED) return result;
                TahoeAudioProcessor processor = TahoeAudioProcessor.create(loader, processorInterface);
                TahoeAudioProcessor.bindOwner(chain.getThisObject(), processor);
                PENDING_PROCESSOR.set(processor);
                emit("tahoe-processor-created target=0 resample=false serial=" + processor.serial());
                // Keep the app-visible array untouched: a non-empty array makes
                // Apple's native crossfade abort.
                return result;
            });
            installSinkListInjection(loader, processorInterface);
            // The constructor fallback places the processor after Sonic; the
            // setListener patch is the authoritative pre-Sonic insertion point.
            // installSinkConstructorFallback(loader, processorInterface);
            TahoeAudioProcessor.setObserve(true);
            TahoeAudioProcessor.setLogSink(TransitionDiagnostics::emit);
            emit("tahoe-processor-hook-ready");
        } catch (ReflectiveOperationException | RuntimeException failure) {
            emit("tahoe-processor-hook-unavailable reason=" + failure);
        }
    }

    /** The sink caches the chain's processors into final arrays in its
     *  constructor, so the processor must be present in those arrays before the
     *  first configure. They are patched at {@code setListener} time, which runs
     *  right after construction. The renderer's own {@code audioProcessors}
     *  field stays empty, which keeps Apple's native crossfade intact. */
    private void installSinkListInjection(ClassLoader loader, Class<?> processorInterface) {
        try {
            Class<?> sinkClass = loader.loadClass("com.google.android.exoplayer2.audio.DefaultAudioSink");
            Class<?> listenerClass = loader.loadClass("com.google.android.exoplayer2.audio.AudioSink$Listener");
            Class<?> mcRendererClass = null;
            Class<?> mcSinkListenerClass = null;
            java.lang.reflect.Field mcListenerOuterField = null;
            try {
                mcRendererClass = loader.loadClass("com.google.android.exoplayer2.audio.MediaCodecAudioRenderer");
                mcSinkListenerClass = loader.loadClass("com.google.android.exoplayer2.audio.MediaCodecAudioRenderer$AudioSinkListener");
                mcListenerOuterField = mcSinkListenerClass.getDeclaredField("this$0");
                mcListenerOuterField.setAccessible(true);
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
            final Class<?> finalMcRenderer = mcRendererClass;
            final Class<?> finalMcSinkListener = mcSinkListenerClass;
            final java.lang.reflect.Field finalMcOuter = mcListenerOuterField;
            java.lang.reflect.Field toInt = sinkClass.getDeclaredField("toIntPcmAvailableAudioProcessors");
            java.lang.reflect.Field toFloat = sinkClass.getDeclaredField("toFloatPcmAvailableAudioProcessors");
            java.lang.reflect.Field chainField = sinkClass.getDeclaredField("audioProcessorChain");
            toInt.setAccessible(true);
            toFloat.setAccessible(true);
            chainField.setAccessible(true);
            Method setListener = sinkClass.getMethod("setListener", listenerClass);
            hook(setListener).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object renderer = chain.getArg(0);
                if (finalMcSinkListener != null && finalMcOuter != null
                        && finalMcSinkListener.isInstance(renderer)) {
                    renderer = finalMcOuter.get(renderer);
                }
                TahoeAudioProcessor processor = TahoeAudioProcessor.forOwner(renderer);
                if (processor == null && PROCESSOR_INJECTION_ENABLED
                        && finalMcRenderer != null && finalMcRenderer.isInstance(renderer)) {
                    processor = TahoeAudioProcessor.create(loader, processorInterface);
                    if (processor != null) {
                        TahoeAudioProcessor.bindOwner(renderer, processor);
                        emit("tahoe-processor-created target=0 resample=false serial=" + processor.serial()
                                + " kind=media-codec-audio");
                    }
                }
                if (processor == null) return chain.proceed();
                var sink = chain.getThisObject();
                SINK_PROCESSORS.put(sink, processor);
                Object processorChain = chainField.get(sink);
                if (processorChain != null) {
                    CHAIN_PROCESSORS.put(processorChain, processor);
                    CHAIN_SINKS.put(processorChain, sink);
                    installChainSkipHook(processorChain.getClass());
                }
                int addedInt = insertProcessor(toInt, sink, processor.proxy(), processorInterface, true);
                int addedFloat = insertProcessor(toFloat, sink, processor.proxy(), processorInterface, false);
                emit("tahoe-sink-lists-patched serial=" + processor.serial()
                        + " toInt=" + addedInt + " toFloat=" + addedFloat + " sink=" + id(sink)
                        + " clockSkip=" + (processorChain != null));
                return chain.proceed();
            });
            emit("tahoe-sink-list-hook-ready");
        } catch (ReflectiveOperationException | RuntimeException failure) {
            emit("tahoe-sink-list-hook-unavailable reason=" + failure);
        }
    }

    /** The native chain's skipped-frame count only covers silence skipping. Add
     *  this lane's consumed-but-unplayed media frames here so the host clock
     *  follows the audible source position while the stretcher is active. The
     *  hook never touches startMediaTimeUs and returns 0 when no lane is live. */
    private void installChainSkipHook(Class<?> chainClass) {
        if (!CHAIN_HOOKED.add(chainClass)) return;
        try {
            Method skipped = chainClass.getMethod("getSkippedOutputFrameCount");
            hook(skipped).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                long original = result instanceof Long value ? value : 0L;
                Object chainObject = chain.getThisObject();
                TahoeAudioProcessor processor = CHAIN_PROCESSORS.get(chainObject);
                Object sink = CHAIN_SINKS.get(chainObject);
                if (processor == null || sink == null) return original;
                long played = playedOutFrames(sink, processor);
                AudioTrack sinkTrack = null;
                if (SINK_AUDIO_TRACK_FIELD != null) {
                    try {
                        sinkTrack = (AudioTrack) SINK_AUDIO_TRACK_FIELD.get(sink);
                    } catch (IllegalAccessException | RuntimeException ignored) {}
                }
                if (played > 0 || sinkTrack != null) {
                    processor.notePlayoutProgress(sinkTrack, played, SystemClock.elapsedRealtimeNanos());
                }
                long extra = processor.skippedOutputFrames(played);
                if (extra != 0) {
                    long now = SystemClock.elapsedRealtime();
                    lastClockSkipActiveMs = now;
                    if (now - lastSkippedFrameLogMs >= 1000) {
                        lastSkippedFrameLogMs = now;
                        emit("tahoe-clock-skip serial=" + processor.serial()
                                + " chain=" + id(chainObject) + " original=" + original
                                + " extra=" + extra + " played=" + played
                                + " written=" + processor.writtenOutFrames());
                    }
                    return original + extra;
                }
                return result;
            });
            emit("tahoe-clock-skip-hook-ready chain=" + chainClass.getName());
        } catch (ReflectiveOperationException | RuntimeException failure) {
            emit("tahoe-clock-skip-hook-unavailable reason=" + failure);
        }
    }

    private static long playedOutFrames(Object sink, TahoeAudioProcessor processor) {
        if (sink == null || processor == null || SINK_POSITION_TRACKER_FIELD == null
                || TRACK_POSITION_METHOD == null) return 0;
        long written = processor.writtenOutFrames();
        int rate = processor.outputRate();
        if (written <= 0 || rate <= 0) return 0;
        try {
            Object tracker = SINK_POSITION_TRACKER_FIELD.get(sink);
            if (tracker == null) return 0;
            long positionUs = (Long) TRACK_POSITION_METHOD.invoke(tracker, false);
            if (positionUs == Long.MIN_VALUE || positionUs < 0) return 0;
            long frames = Math.round(positionUs * (double) rate / 1_000_000.0);
            return Math.max(0, Math.min(frames, written));
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return 0;
        }
    }

    /** Secondary injection path: put the processor into the constructor's array
     *  argument so the sink caches it directly. Independent of the list patch;
     *  identity dedupe makes it safe to run both. */
    private void installSinkConstructorFallback(ClassLoader loader, Class<?> processorInterface) {
        try {
            Class<?> sinkClass = loader.loadClass("com.google.android.exoplayer2.audio.DefaultAudioSink");
            Class<?> capabilities = loader.loadClass("com.google.android.exoplayer2.audio.AudioCapabilities");
            Class<?> arrayType = java.lang.reflect.Array.newInstance(processorInterface, 0).getClass();
            java.lang.reflect.Constructor<?> constructor = sinkClass.getConstructor(
                    capabilities, arrayType, boolean.class, boolean.class);
            hook(constructor).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                TahoeAudioProcessor processor = PENDING_PROCESSOR.get();
                if (processor != null) PENDING_PROCESSOR.remove();
                Object[] args = chain.getArgs().toArray();
                boolean changed = false;
                if (SPEED_PLAYBACK_PARAMS_ENABLED && args.length > 3
                        && Boolean.FALSE.equals(args[3])) {
                    args[3] = Boolean.TRUE;
                    changed = true;
                }
                if (processor == null) return changed ? chain.proceed(args) : chain.proceed();
                Object processors = chain.getArg(1);
                Object augmented = appendToArray(processors, processor.proxy(), processorInterface);
                args[1] = augmented;
                emit("tahoe-sink-ctor-injected serial=" + processor.serial()
                        + " playbackParams=" + SPEED_PLAYBACK_PARAMS_ENABLED);
                return chain.proceed(args);
            });
            emit("tahoe-sink-ctor-hook-ready");
        } catch (ReflectiveOperationException | RuntimeException failure) {
            emit("tahoe-sink-ctor-hook-unavailable reason=" + failure);
        }
    }

    /** Inserts the proxy at the head of the chain so resampling runs before the
     *  sink's Sonic time-stretch, not after it. Deduplicates by identity. */
    private static Object injectProcessor(Object current, Object value, Class<?> component) {
        int existing = current == null ? 0 : java.lang.reflect.Array.getLength(current);
        for (int i = 0; i < existing; i++) {
            if (java.lang.reflect.Array.get(current, i) == value) return current;
        }
        Object augmented = java.lang.reflect.Array.newInstance(component, existing + 1);
        java.lang.reflect.Array.set(augmented, 0, value);
        for (int i = 0; i < existing; i++) {
            java.lang.reflect.Array.set(augmented, i + 1, java.lang.reflect.Array.get(current, i));
        }
        return augmented;
    }

    private static Object appendToArray(Object current, Object value, Class<?> component) {
        return injectProcessor(current, value, component);
    }

    /** Inserts before the sink's SonicAudioProcessor for the integer chain so the
     *  DSP sees pre-stretch frames; the float chain has no Sonic, so append. */
    private static int insertProcessor(java.lang.reflect.Field field, Object sink, Object proxy,
                                       Class<?> processorInterface, boolean beforeSonic) {
        try {
            Object current = field.get(sink);
            int existing = current == null ? 0 : java.lang.reflect.Array.getLength(current);
            for (int i = 0; i < existing; i++) {
                if (java.lang.reflect.Array.get(current, i) == proxy) return existing;
            }
            int at = existing;
            if (beforeSonic) {
                for (int i = 0; i < existing; i++) {
                    Object value = java.lang.reflect.Array.get(current, i);
                    if (value != null && value.getClass().getName().contains("SonicAudioProcessor")) {
                        at = i;
                        break;
                    }
                }
            }
            Object augmented = java.lang.reflect.Array.newInstance(processorInterface, existing + 1);
            for (int i = 0, j = 0; i <= existing; i++) {
                if (i == at) {
                    java.lang.reflect.Array.set(augmented, i, proxy);
                } else {
                    java.lang.reflect.Array.set(augmented, i, java.lang.reflect.Array.get(current, j++));
                }
            }
            field.set(sink, augmented);
            return existing + 1;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return -1;
        }
    }

    /** Temporary diagnostic: a failed provider lookup is logged by the system
     *  under a versioned authority, proving which module build is running even
     *  if app logs are filtered. */
    private void probeRunningVersion(Application app) {
        try {
            app.getContentResolver().call(android.net.Uri.parse(
                    "content://dev.amautomix.probe." + FallbackPlaybackFixture.MODULE_VERSION
                            .replaceAll("[^A-Za-z0-9.-]", "")), "get", null, null);
        } catch (RuntimeException ignored) {
            // The system log line is the payload.
        }
    }

    /** Non-intrusive AM++ / LyricKt coexistence check. AutoMix keeps
     *  DefaultAudioSink.getCurrentPositionUs() and skippedOutputFrames()
     *  accurate across Beat tempo ramps and HQ resampling so AM++'s LyricKt
     *  local clock supplier stays within its skew tolerance without any UI
     *  hook overlap. */
    private void probeAmPlusPlusCompat(Application app, ClassLoader loader, HostSymbols sym) {
        boolean installed = false;
        String amppVersion = "none";
        try {
            var info = app.getPackageManager().getPackageInfo("dev.amenhancer.module", 0);
            if (info != null) {
                installed = true;
                amppVersion = info.versionName != null ? info.versionName : String.valueOf(info.getLongVersionCode());
            }
        } catch (Throwable ignored) {
            // Package not installed or filtered by package visibility.
        }
        boolean embedded = false;
        try {
            Class.forName("dev.amenhancer.module.hook.HookEntry", false, loader);
            embedded = true;
        } catch (Throwable ignored) {
            // Normal LSPosed setup keeps AM++ in its own module ClassLoader.
        }
        boolean localClockReady = false;
        try {
            String owner = sym.build() == 1635L ? "f6c"
                    : (sym.build() == 1631L ? "b7c"
                    : (sym.build() == 1629L ? "z5c" : "com.apple.android.music.ttml.f"));
            String fieldName = (sym.build() == 1635L || sym.build() == 1631L || sym.build() == 1629L) ? "d" : "e";
            Class.forName(owner, false, loader).getDeclaredField(fieldName);
            localClockReady = true;
        } catch (Throwable ignored) {
            localClockReady = false;
        }
        emit("tahoe-ampp-compat build=" + sym.build()
                + " hostVersion=" + sym.versionName()
                + " amppInstalled=" + installed
                + " amppVersion=" + amppVersion
                + " amppEmbedded=" + embedded
                + " localClockReady=" + localClockReady);
    }

    /** Keeps MediaController.getCurrentPosition() aligned with ExoPlayer's
     *  in-process local clock while AutoMix tempo-stretch clock-skip is active.
     *  During Beat transitions, TahoeAudioProcessor stretches PCM in Sonic
     *  without changing ExoPlayer PlaybackParameters, so MediaSession's cached
     *  PlaybackState interpolates at 1.0x and drifts >500ms from ExoPlayer.
     *  That drift caused AM++ LyricKt's MAX_LOCAL_CLOCK_SKEW_MS (500ms) check
     *  to reject the local clock supplier and lag behind until onResume(). */
    private void installLocalClockBridge(ClassLoader loader, HostSymbols sym) {
        try {
            long build = sym.build();
            String controllerClassName = build == 1635L ? "d1d"
                    : (build == 1631L ? "s1d" : (build == 1629L ? "b0d" : "J4.B"));
            String routeExtrasName = (build == 1635L || build == 1631L || build == 1629L) ? "j0" : "g";
            String clockOwnerName = build == 1635L ? "f6c"
                    : (build == 1631L ? "b7c"
                    : (build == 1629L ? "z5c" : "com.apple.android.music.ttml.f"));
            String clockFieldName = (build == 1635L || build == 1631L || build == 1629L) ? "d" : "e";

            Class<?> controllerClass = Class.forName(controllerClassName, false, loader);
            Method getCurrentPosition = controllerClass.getDeclaredMethod("getCurrentPosition");
            Method routeExtras = controllerClass.getDeclaredMethod(routeExtrasName);
            routeExtras.setAccessible(true);

            Class<?> clockOwner = Class.forName(clockOwnerName, false, loader);
            java.lang.reflect.Field supplierField = clockOwner.getDeclaredField(clockFieldName);
            supplierField.setAccessible(true);
            Method invokeUs = supplierField.getType().getMethod("invoke");
            invokeUs.setAccessible(true);

            hook(getCurrentPosition).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                if (!(result instanceof Long controllerLong)) return result;
                long controllerMs = controllerLong;
                if (controllerMs < 0L) return result;
                long now = SystemClock.elapsedRealtime();
                long skipMs = lastClockSkipActiveMs;
                if (skipMs == 0L || now - skipMs > 5_000L) {
                    lastClockBridgeActiveMs = 0L;
                    clockBridgeBaseOffsetMs = 0L;
                    lastClockBridgeLocalMs = 0L;
                    return result;
                }
                if (Boolean.TRUE.equals(IN_CLOCK_BRIDGE.get())) return result;
                IN_CLOCK_BRIDGE.set(Boolean.TRUE);
                try {
                    Object controller = chain.getThisObject();
                    if (controller == null) return result;
                    Object extrasObj = routeExtras.invoke(controller);
                    if (!(extrasObj instanceof android.os.Bundle extras)) return result;
                    if (extras.containsKey("com.apple.android.music.IS_REMOTE_PLAYBACK")) return result;
                    Object supplier = supplierField.get(null);
                    if (supplier == null) return result;
                    Object rawUs = invokeUs.invoke(supplier);
                    if (!(rawUs instanceof Long localUs) || localUs < 0L) return result;
                    long localMs = localUs / 1_000L;
                    long rawDiff = controllerMs - localMs;
                    if (Math.abs(rawDiff) > 15_000L) {
                        lastClockBridgeActiveMs = 0L;
                        clockBridgeBaseOffsetMs = 0L;
                        return result;
                    }
                    boolean trackChanged = lastClockBridgeActiveMs != 0L
                            && localMs + 5_000L < lastClockBridgeLocalMs;
                    if (lastClockBridgeActiveMs == 0L || now - lastClockBridgeActiveMs > 5_000L
                            || trackChanged) {
                        // Anchor the steady AudioTrack latency offset (controllerMs - localMs)
                        // on activation or track switch so switching into the clock bridge never
                        // jumps the UI countdown backward by ~440 ms at transition start.
                        clockBridgeBaseOffsetMs = Math.max(-1_500L, Math.min(1_500L, rawDiff));
                    }
                    lastClockBridgeActiveMs = now;
                    lastClockBridgeLocalMs = localMs;
                    long bridgedMs = Math.max(0L, localMs + clockBridgeBaseOffsetMs);
                    long diff = Math.abs(bridgedMs - controllerMs);
                    if (diff > 15L && diff <= 15_000L) {
                        if (now - lastClockBridgeLogMs >= 2_000L) {
                            lastClockBridgeLogMs = now;
                            emit("tahoe-ampp-clock-bridge controllerMs=" + controllerMs
                                    + " localMs=" + localMs + " bridgedMs=" + bridgedMs
                                    + " baseOffsetMs=" + clockBridgeBaseOffsetMs
                                    + " diffMs=" + diff);
                        }
                        return bridgedMs;
                    }
                } catch (Throwable ignored) {
                    // Never disturb host MediaController calls on reflection failure.
                } finally {
                    IN_CLOCK_BRIDGE.set(Boolean.FALSE);
                }
                return result;
            });
            emit("tahoe-ampp-clock-bridge-ready build=" + sym.build()
                    + " controller=" + controllerClassName + " clock=" + clockOwnerName + "." + clockFieldName);
        } catch (Throwable failure) {
            emit("tahoe-ampp-clock-bridge-unavailable build=" + sym.build()
                    + " reason=" + failure.getClass().getSimpleName() + ":" + failure.getMessage());
        }
    }

    private volatile String lastExclusiveStatusNote;

    private volatile int lastPublishedRate;
    private boolean routeMonitorInstalled;
    private final WeakHashMap<Object, Object> armedTransitions = new WeakHashMap<>();
    /** Pairs whose module execution actually took ownership. Used only for
     *  diagnostics; the host composer is suppressed for every pair, exactly as
     *  in .235. */
    private final java.util.Set<Long> admittedPairs = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static long pairKey(int lead, int follow) {
        return ((long) lead << 32) ^ (follow & 0xffffffffL);
    }

    private static final ThreadLocal<TahoeAudioProcessor> PENDING_PROCESSOR = new ThreadLocal<>();

    /** Watches output route changes. The next processor configure uses the new
     *  system mix rate; a live track keeps its rate until the next flush instead
     *  of being paused mid-transition. */
    private void installRouteMonitor() {
        if (routeMonitorInstalled || application == null) return;
        try {
            var audio = (android.media.AudioManager) application
                    .getSystemService(android.content.Context.AUDIO_SERVICE);
            if (audio == null) return;
            audio.registerAudioDeviceCallback(new android.media.AudioDeviceCallback() {
                @Override
                public void onAudioDevicesAdded(android.media.AudioDeviceInfo[] added) {
                    onRouteChanged("added", added.length);
                }

                @Override
                public void onAudioDevicesRemoved(android.media.AudioDeviceInfo[] removed) {
                    onRouteChanged("removed", removed.length);
                }
            }, new Handler(Looper.getMainLooper()));
            routeMonitorInstalled = true;
            emit("tahoe-route-monitor-ready rate=" + systemMixRate());
        } catch (RuntimeException failure) {
            emit("tahoe-route-monitor-disabled reason=" + failure.getClass().getSimpleName());
        }
    }

    private void onRouteChanged(String action, int devices) {
        int rate = systemMixRate();
        int previous = lastPublishedRate;
        String dac = ModuleSettings.detectExternalDac(application);
        ModuleSettings.Snapshot current = this.settings;
        if (dac == null) {
            exclusiveOutput.onDacDisconnected();
            if (current != null && current.exclusive()) {
                this.settings = current.withExclusive(false);
                applyHqResamplePolicy(application, this.settings);
                emit("tahoe-exclusive-released reason=dac-removed");
            }
        } else if ("added".equals(action)) {
            exclusiveOutput.onDacConnected();
        }
        broadcastRuntimeStatus(application);
        emit("tahoe-route-change action=" + action + " devices=" + devices
                + " systemRate=" + rate + " previousRate=" + previous
                + " dac=" + (dac != null ? dac : "none")
                + " renegotiate=" + (rate > 0 && rate != previous ? "next-configure" : "unchanged"));
    }

    private ModuleSettings.Snapshot clampExclusiveToDac(
            android.content.Context context, ModuleSettings.Snapshot snapshot) {
        if (snapshot == null || !snapshot.exclusive()) return snapshot;
        if (dolbyAtmosEnabled) return snapshot.withExclusive(false);
        String dac = ModuleSettings.detectExternalDac(context);
        return dac != null ? snapshot : snapshot.withExclusive(false);
    }

    private volatile ModuleSettings.Snapshot pendingExclusiveSnapshot;

    private void handleLiveSettingsUpdate(android.content.Context app,
                                          ModuleSettings.Snapshot incoming, String source) {
        ModuleSettings.Snapshot clamped = clampExclusiveToDac(app, incoming);
        if (clamped == null) return;
        if (clamped.exclusive()) {
            android.hardware.usb.UsbDevice usbDev = ModuleSettings.findUsbAudioDevice(app);
            if (usbDev != null) {
                try {
                    var usbMgr = (android.hardware.usb.UsbManager) app.getSystemService(
                            android.content.Context.USB_SERVICE);
                    if (usbMgr != null && !usbMgr.hasPermission(usbDev)) {
                        pendingExclusiveSnapshot = clamped;
                        ModuleSettings.Snapshot waiting = clamped.withExclusive(false);
                        this.settings = waiting;
                        ModuleSettings.writeLocalMirror(app, waiting);
                        applyHqResamplePolicy(app, waiting);
                        var permIntent = new android.content.Intent(ModuleSettings.ACTION_USB_PERMISSION)
                                .setPackage(app.getPackageName());
                        var pi = android.app.PendingIntent.getBroadcast(
                                app, 0xA01, permIntent,
                                android.app.PendingIntent.FLAG_UPDATE_CURRENT
                                        | android.app.PendingIntent.FLAG_MUTABLE);
                        usbMgr.requestPermission(usbDev, pi);
                        emit("tahoe-exclusive-usb-permission-request dac=" + usbDev.getProductName()
                                + " vid=" + usbDev.getVendorId() + " pid=" + usbDev.getProductId());
                        broadcastRuntimeStatus(app, "请在系统弹窗中授予 Apple Music 访问 USB 设备的权限");
                        return;
                    }
                } catch (Throwable failure) {
                    emit("tahoe-exclusive-usb-permission-error reason=" + failure.getClass().getSimpleName());
                }
            }
        } else {
            pendingExclusiveSnapshot = null;
        }
        this.settings = clamped;
        ModuleSettings.writeLocalMirror(app, clamped);
        applyHqResamplePolicy(app, clamped);
        broadcastRuntimeStatus(app, null);
        emit("tahoe-settings autoMix=" + clamped.autoMix()
                + " mode=" + clamped.autoMixMode()
                + " hqResample=" + clamped.hqResample()
                + " exclusive=" + clamped.exclusive()
                + " engine=" + clamped.resampleEngine()
                + " preset=" + ModuleSettings.rateName(clamped.presetRate())
                + " exclusiveRate=" + clamped.resolveExclusiveRate()
                + " outputBits=" + clamped.outputBits() + " source=" + source);
    }

    private void handleUsbPermissionResult(android.content.Context app, android.content.Intent intent) {
        if (app == null || intent == null) return;
        boolean granted = intent.getBooleanExtra(
                android.hardware.usb.UsbManager.EXTRA_PERMISSION_GRANTED, false);
        ModuleSettings.Snapshot pending = pendingExclusiveSnapshot;
        pendingExclusiveSnapshot = null;
        emit("tahoe-exclusive-usb-permission-result granted=" + granted
                + " hasPending=" + (pending != null));
        if (granted && pending != null) {
            ModuleSettings.Snapshot clamped = clampExclusiveToDac(app, pending);
            this.settings = clamped;
            ModuleSettings.writeLocalMirror(app, clamped);
            applyHqResamplePolicy(app, clamped);
            broadcastRuntimeStatus(app, "已授予 USB 设备权限，独占输出已开启（跟随系统音量键保护）");
        } else {
            ModuleSettings.Snapshot current = this.settings;
            if (current != null && current.exclusive()) {
                this.settings = current.withExclusive(false);
                applyHqResamplePolicy(app, this.settings);
            }
            broadcastRuntimeStatus(app, "未授予 USB 设备访问权限，独占输出已保持关闭");
        }
    }

    private void broadcastRuntimeStatus(android.content.Context context) {
        broadcastRuntimeStatus(context, null);
    }

    private void broadcastRuntimeStatus(android.content.Context context, String note) {
        if (note != null && !note.isEmpty()) {
            lastExclusiveStatusNote = note;
        }
        if (context == null) return;
        try {
            String dac = ModuleSettings.detectExternalDac(context);
            ModuleSettings.Snapshot current = this.settings;
            boolean exActive = current != null && current.exclusive() && dac != null && !dolbyAtmosEnabled;
            boolean usbGranted = false;
            android.hardware.usb.UsbDevice usbDev = ModuleSettings.findUsbAudioDevice(context);
            if (usbDev != null) {
                var usbMgr = (android.hardware.usb.UsbManager) context.getSystemService(
                        android.content.Context.USB_SERVICE);
                if (usbMgr != null) usbGranted = usbMgr.hasPermission(usbDev);
            }
            boolean effectiveAutoMix = isAutoMixEffectivelyEnabled(current);
            boolean effectiveHq = current != null
                    && (current.hqResample() || (exActive && (effectiveAutoMix || nativeCrossFadeEnabled)));
            boolean anyTransitionOn = effectiveAutoMix || nativeCrossFadeEnabled;
            boolean bpDirect = exclusiveOutput.isTrueBitPerfectDirect(effectiveHq, anyTransitionOn);
            var reply = new android.content.Intent(ModuleSettings.ACTION_STATUS_REPLY)
                    .setPackage("dev.amautomix.experimental");
            reply.putExtra(ModuleSettings.EXTRA_EXCLUSIVE_ACTIVE, exActive);
            reply.putExtra(ModuleSettings.EXTRA_ULTRASONIC_KEEPALIVE_ACTIVE,
                    exActive && exclusiveOutput.isUltrasonicKeepAliveActive());
            reply.putExtra(ModuleSettings.EXTRA_BITPERFECT_ACTIVE, exclusiveOutput.isBitPerfectActive());
            reply.putExtra(ModuleSettings.EXTRA_BP_DIRECT, bpDirect);
            reply.putExtra(ModuleSettings.EXTRA_EXCLUSIVE_MODE, exclusiveOutput.activeModeLabel());
            reply.putExtra(ModuleSettings.EXTRA_USB_GRANTED, usbGranted);
            reply.putExtra(ModuleSettings.EXTRA_DAC_CONNECTED, dac != null);
            reply.putExtra(ModuleSettings.EXTRA_DAC_NAME, dac != null ? dac : "");
            reply.putExtra(ModuleSettings.EXTRA_CORE_VERSION, FallbackPlaybackFixture.MODULE_VERSION);
            reply.putExtra(ModuleSettings.EXTRA_NATIVE_CROSSFADE_ON, nativeCrossFadeEnabled);
            reply.putExtra(ModuleSettings.EXTRA_HIRES_LOSSLESS_ON, hiResLosslessEnabled);
            reply.putExtra(ModuleSettings.EXTRA_DOLBY_ATMOS_ON, dolbyAtmosEnabled);
            reply.putExtra(ModuleSettings.EXTRA_VOL_MODE, exclusiveOutput.currentDacVolumeMode());
            reply.putExtra(ModuleSettings.EXTRA_VOL_PERCENT, exclusiveOutput.currentDacVolumePercent());
            reply.putExtra(ModuleSettings.EXTRA_HW_VOL_ACTIVE, exclusiveOutput.isHardwareVolumeActive());
            reply.putExtra(ModuleSettings.EXTRA_HW_VOL_UNSUPPORTED, exclusiveOutput.isHardwareVolumeUnsupported());
            reply.putExtra(ModuleSettings.EXTRA_HW_VOL_DB, exclusiveOutput.hardwareVolumeDb());
            if (note != null && !note.isEmpty()) {
                reply.putExtra(ModuleSettings.EXTRA_EXCLUSIVE_NOTE, note);
            }
            context.sendBroadcast(reply);
        } catch (Throwable ignored) {}
    }

    /** Independent arming entry: runs from the transition attach hook without
     *  relying on the legacy executor. Frames are the lanes' own output frames;
     *  the outgoing anchor is the lead's already-written frame count at
     *  transition time 0, and the incoming lane starts at zero. */
    private void armProcessorTransition(Object control, Object outgoing, Object incoming,
                                        java.lang.reflect.Field renderersField, Method rendererIndex,
                                        java.lang.reflect.Field audioSinkField,
                                        java.lang.reflect.Field trackField, Method writtenFrames,
                                        Method periodItem) {
        if (outgoing == null || incoming == null) return;
        synchronized (armedTransitions) {
            if (armedTransitions.get(control) == incoming) return;
        }
        TahoeTransitionPlan plan = frozenPlan;
        String planSource = "frozen";
        Object leadItemObj;
        Object followItemObj;
        int leadItemId;
        int followItemId;
        try {
            leadItemObj = periodItem.invoke(control, outgoing);
            followItemObj = periodItem.invoke(control, incoming);
            leadItemId = id(leadItemObj);
            followItemId = id(followItemObj);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            emit("tahoe-lane-arm-skip reason=item-id-unavailable");
            return;
        }
        boolean frozenPairMatches = plan != null
                && plan.lead() == leadItemId && plan.follow() == followItemId;
        boolean matchedByStoreId = false;
        if (plan == null || !frozenPairMatches
                || (plan.algorithm() != TahoePolicySelector.Algorithm.BEAT_MATCHED
                && plan.algorithm() != TahoePolicySelector.Algorithm.SMART)) {
            // A prepareInternal can clear frozenPlan while the native window
            // already carries the 25G83 plan, or Apple Music may wrap the same
            // queued song in a new PlayerMediaItem instance (same storeId).
            NativeWindow window;
            synchronized (NATIVE_WINDOWS) { window = NATIVE_WINDOWS.get(control); }
            if (window != null && windowMatches(window, control, outgoing, incoming, periodItem)) {
                plan = window.plan();
                planSource = "native-window";
                matchedByStoreId = true;
            }
        }
        if (plan == null || (plan.algorithm() != TahoePolicySelector.Algorithm.BEAT_MATCHED
                && plan.algorithm() != TahoePolicySelector.Algorithm.SMART)) {
            emit("tahoe-lane-arm-skip reason=no-plan");
            return;
        }
        if (!matchedByStoreId && (plan.lead() != leadItemId || plan.follow() != followItemId)) {
            emit("tahoe-lane-arm-skip reason=plan-pair-mismatch planLead=" + plan.lead()
                    + " planFollow=" + plan.follow() + " lead=" + leadItemId
                    + " follow=" + followItemId);
            // Queue was edited/reordered to a genuinely different song: clear the
            // stale native window and pre-armed outgoing DSP so the old plan's
            // early fade/filter does not corrupt the new song transition.
            clearNativeWindowInHost(control);
            disarmPreArmedOutgoingLane(control, outgoing);
            return;
        }
        if (plan.algorithm() == TahoePolicySelector.Algorithm.BEAT_MATCHED
                && "frozen".equals(planSource)) {
            TahoeBeatMatchedPlan target = beatMatchedPlan;
            if (target == null || !executionPlanAllowed(target)) {
                emit("tahoe-lane-arm-skip reason=unfrozen-plan");
                return;
            }
        }
        if (!"frozen".equals(planSource)) {
            emit("tahoe-lane-arm-plan-source source=" + planSource
                    + " algorithm=" + plan.algorithm() + " style=" + plan.style()
                    + " lead=" + leadItemId + " follow=" + followItemId);
        }
        try {
            Object[] renderers = (Object[]) renderersField.get(control);
            if (renderers == null) {
                emit("tahoe-lane-arm-skip reason=no-renderers");
                return;
            }
            int leadIndex = (Integer) rendererIndex.invoke(outgoing);
            int followIndex = (Integer) rendererIndex.invoke(incoming);
            if (leadIndex < 0 || leadIndex >= renderers.length
                    || followIndex < 0 || followIndex >= renderers.length) {
                emit("tahoe-lane-arm-skip reason=renderer-index");
                return;
            }
            Object leadRenderer = renderers[leadIndex];
            Object followRenderer = renderers[followIndex];
            Object leadSink = audioSinkOf(leadRenderer);
            if (leadSink == null) {
                emit("tahoe-lane-arm-skip reason=no-lead-sink");
                return;
            }
            AudioTrack leadTrack = (AudioTrack) trackField.get(leadSink);
            if (leadTrack != null && leadTrack.isOffloadedPlayback()) {
                emit("tahoe-lane-arm-skip reason=offload");
                return;
            }
            long anchor = ((Number) writtenFrames.invoke(leadSink)).longValue();
            TahoeAudioProcessor lead = TahoeAudioProcessor.forOwner(leadRenderer);
            TahoeAudioProcessor follow = TahoeAudioProcessor.forOwner(followRenderer);
            if (lead == null && follow == null) {
                emit("tahoe-lane-arm-skip reason=no-processor");
                return;
            }
            ModuleSettings.Snapshot snap = settings;
            if (snap != null && snap.exclusive() && !snap.hqResample()) {
                int leadRate = lead != null && lead.inputRate() > 0
                        ? lead.inputRate()
                        : (leadTrack != null ? leadTrack.getSampleRate() : 0);
                int followRate = follow != null && follow.inputRate() > 0
                        ? follow.inputRate() : 0;
                if (AutoMixGate.shouldSkipExecutionForExclusiveRateMismatch(
                        snap.exclusive(), snap.hqResample(), leadRate, followRate)) {
                    emit("tahoe-transition-skipped stage=lane-arm"
                            + " reason=exclusive-rate-mismatch-no-hq leadRate=" + leadRate
                            + " followRate=" + followRate);
                    return;
                }
            }
            synchronized (ACTIVE_LANE_PROCESSORS) {
                ACTIVE_LANE_PROCESSORS.put(control, new Object[]{lead, follow});
            }
            try {
                if (lead != null) {
                    Object sink = audioSinkOf(leadRenderer);
                    if (sink != null) SINK_PROCESSORS.put(sink, lead);
                    AudioTrack track = sink == null ? null : (AudioTrack) trackField.get(sink);
                    if (track != null) TRACK_PROCESSORS.put(track, lead);
                }
                if (follow != null) {
                    Object sink = audioSinkOf(followRenderer);
                    if (sink != null) SINK_PROCESSORS.put(sink, follow);
                    AudioTrack track = sink == null ? null : (AudioTrack) trackField.get(sink);
                    if (track != null) TRACK_PROCESSORS.put(track, follow);
                }
            } catch (ReflectiveOperationException | RuntimeException failure) {
                emit("tahoe-start-alignment-bind-skip reason="
                        + failure.getClass().getSimpleName());
            }
            NativeWindow activeWindow;
            synchronized (NATIVE_WINDOWS) { activeWindow = NATIVE_WINDOWS.get(control); }
            if (activeWindow != null) {
                synchronized (WINDOW_PROCESSORS) {
                    WINDOW_PROCESSORS.put(activeWindow, new Object[]{lead, follow});
                }
                LaneCounter counter = WINDOW_LANE_COUNTERS.computeIfAbsent(
                        activeWindow, ignored -> new LaneCounter());
                counter.set(0, lead);
                counter.set(1, follow);
            }
            long leadOffset = offset(outgoing);
            long followOffset = offset(incoming);
            if (lead != null) {
                LaneArm preArmed = armedLanes.get(lead);
                if (preArmed != null && preArmed.lane() == 0
                        && preArmed.holder() == outgoing && preArmed.rendererOffsetUs() == leadOffset
                        && (plan.dspRecipe27() == null || preArmed.plan() == plan)
                        && sameFrozenWindow(preArmed.plan(), plan)
                        && lead.outputRate() > 0) {
                    emit("tahoe-lane-arm-keep lane=outgoing serial=" + lead.serial()
                            + " offsetUs=" + leadOffset + " reason=pre-armed");
                } else if (lead.outputRate() > 0) {
                    armLane(lead, plan, 0, leadOffset, outgoing, activeWindow, "immediate");
                } else {
                    pendingLaneArms.put(lead,
                            new PendingLaneArm(plan, 0, outgoing, activeWindow));
                    emit("tahoe-lane-arm-deferred lane=outgoing serial=" + lead.serial()
                            + " reason=not-configured offsetUs=" + leadOffset);
                }
            }
            if (follow != null) {
                boolean exActive = exclusiveOutput.isBitPerfectActive()
                        && follow.channels() <= 2
                        && (lead == null || lead.channels() <= 2)
                        && !isSpatialHolder(control, incoming)
                        && !isSpatialHolder(control, outgoing);
                follow.setExclusiveManagedAlignment(exActive);
                follow.setExclusivePrerollSink(exActive
                        ? exclusiveOutput::updateArmedFollowPrerollFrames
                        : null);
                if (leadTrack != null && leadTrack.getSampleRate() > 0) {
                    int leadTrackRate = leadTrack.getSampleRate();
                    double leadNowSong = lead != null ? lead.observedEndSongSec(leadOffset) : Double.NaN;
                    double pendingSec = 0.0;
                    if (Double.isFinite(leadNowSong) && lead != null && lead.outputRate() > 0 && anchor > 0) {
                        double diff = (lead.writtenOutFrames() / (double) lead.outputRate())
                                - (anchor / (double) leadTrackRate);
                        if (diff > 0.0 && diff < 0.5) {
                            pendingSec = diff;
                        }
                    }
                    double leadPitchLatSec = lead != null ? lead.pitchLatencySec() : 0.0;
                    double leadAnchorSong = Double.isFinite(leadNowSong)
                            ? (leadNowSong - pendingSec - leadPitchLatSec) : Double.NaN;
                    double estLeadOffsetSec = Double.NaN;
                    if (Double.isFinite(leadAnchorSong)) {
                        double outStart = plan.regions().outgoingStart();
                        if (leadAnchorSong > outStart && !plan.outgoingRates().isEmpty()) {
                            estLeadOffsetSec = -TahoeBeatRatePlan.of(plan.outgoingRates())
                                    .durationFor(outStart, leadAnchorSong);
                        } else {
                            estLeadOffsetSec = outStart - leadAnchorSong;
                        }
                    }
                    long estLeadOffsetFrames = Double.isFinite(estLeadOffsetSec)
                            ? Math.round(estLeadOffsetSec * leadTrackRate)
                            : 0L;
                    long estLeadStartFrame = anchor + estLeadOffsetFrames;
                    long leadStartFrame = estLeadStartFrame;
                    long leadOffsetFrames = estLeadOffsetFrames;
                    String anchorSource = "estimated";
                    if (lead != null && lead.leadStartOutFrame() >= 0 && lead.outputRate() > 0) {
                        long exactStart = Math.round(lead.leadStartOutFrame()
                                * (double) leadTrackRate / lead.outputRate());
                        if (Math.abs(exactStart - estLeadStartFrame) < leadTrackRate) {
                            leadStartFrame = exactStart;
                            leadOffsetFrames = exactStart - anchor;
                            anchorSource = "exact";
                        }
                    }
                    long planOffsetFrames = plan.offset() > 1e-3
                            ? Math.round(plan.offset() * leadTrackRate) : 0L;
                    leadStartFrame += planOffsetFrames;
                    leadOffsetFrames = leadStartFrame - anchor;
                    if (plan.algorithm() == TahoePolicySelector.Algorithm.BEAT_MATCHED) {
                        follow.setLeadTrackAnchor(leadTrack, leadStartFrame, leadTrackRate);
                    }
                    if (exActive) {
                        exclusiveOutput.onTransitionArmed(leadTrack, leadOffsetFrames, 0);
                    }
                    emit("tahoe-lead-anchor anchor=" + anchor
                            + " leadNowSong=" + String.format(java.util.Locale.US, "%.3f", leadNowSong)
                            + " pendingMs=" + Math.round(pendingSec * 1000.0)
                            + " pitchLatMs=" + Math.round(leadPitchLatSec * 1000.0)
                            + " planOutStart=" + String.format(java.util.Locale.US, "%.3f", plan.regions().outgoingStart())
                            + " leadStartFrame=" + leadStartFrame
                            + " source=" + anchorSource
                            + " rate=" + leadTrackRate
                            + " exclusive=" + exActive);
                }
                if (follow.outputRate() > 0) {
                    armLane(follow, plan, 1, followOffset, incoming, activeWindow, "immediate");
                } else {
                    pendingLaneArms.put(follow,
                            new PendingLaneArm(plan, 1, incoming, activeWindow));
                    emit("tahoe-lane-arm-deferred lane=incoming serial=" + follow.serial()
                            + " reason=not-configured offsetUs=" + followOffset);
                }
            }
            synchronized (armedTransitions) { armedTransitions.put(control, incoming); }
        } catch (ReflectiveOperationException | RuntimeException failure) {
            emit("tahoe-lane-arm-skip reason=" + failure.getClass().getSimpleName());
        }
    }

    private void clearTransitionArms() {
        pendingEntranceSeek = null;
        appliedEntranceSeek = null;
        incomingPrerolls.clear();
        pendingLaneArms.clear();
        armedLanes.clear();
    }

    /** True when the plan is the one the native window bridge already holds.
     *  prepareInternal clears frozenPlan, so the window is a valid second
     *  source for the same transition. */
    private static boolean planFromNativeWindow(TahoeTransitionPlan plan) {
        if (plan == null) return false;
        synchronized (NATIVE_WINDOWS) {
            for (NativeWindow window : NATIVE_WINDOWS.values()) {
                if (window != null && window.plan() == plan) return true;
            }
        }
        return false;
    }

    /** Period offset that MediaPeriodHolder.toPeriodTime subtracts. Surfaced
     *  as a hard failure instead of silently assuming zero. */
    private static long offset(Object holder) {
        if (holder == null) return 0L;
        if (NATIVE_RENDERER_OFFSET == null)
            throw new IllegalStateException("rendererOffset unavailable");
        try {
            return (Long) NATIVE_RENDERER_OFFSET.invoke(holder);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("rendererOffset failed", failure);
        }
    }

    /** Seeks the incoming one stretcher window earlier so the first audible
     *  block is already warm. The renderer offset is intentionally unchanged:
     *  song 5.67s still maps to the same renderer time, the lane just starts
     *  one window before it. The pre-roll block is before the timeline anchor
     *  and before the native fade-in, so its output is silent. */
    private boolean preRollIncoming(Object holder, int rate, double songStart,
                                    long rendererOffsetUs, String source) {
        if (holder == null || NATIVE_PERIOD_SOURCE == null || NATIVE_MEDIA_SEEK == null
                || NATIVE_PERIOD_INFO == null || NATIVE_START_POSITION == null
                || NATIVE_UPDATE_INFO_START == null) return false;
        int preRoll = TahoePreRoll.frames(rate);
        long preRollUs = TahoePreRoll.preRollUs(rate);
        long songStartUs = Math.round(songStart * 1_000_000.0);
        if (songStartUs < preRollUs) {
            emit("tahoe-entrance-preroll-skip reason=too-early songStartUs=" + songStartUs
                    + " preRollUs=" + preRollUs + " source=" + source);
            return false;
        }
        long seekUs = TahoePreRoll.targetStartUs(songStartUs, rate);
        try {
            Object media = NATIVE_PERIOD_SOURCE.get(holder);
            if (media == null) return false;
            Object info = NATIVE_PERIOD_INFO.get(holder);
            long oldStartUs = NATIVE_START_POSITION.getLong(info);
            IncomingPreroll previous = incomingPrerolls.get(holder);
            boolean retune = previous != null && previous.songStartUs() == songStartUs
                    && previous.startUs() == oldStartUs && previous.rendererOffsetUs() == rendererOffsetUs;
            if (!retune && !TahoePreRoll.isEntranceAligned(oldStartUs, songStartUs)) {
                emit("tahoe-entrance-preroll-skip reason=entrance-unaligned oldStartUs=" + oldStartUs
                        + " songStartUs=" + songStartUs + " source=" + source);
                return false;
            }
            if (oldStartUs == seekUs) {
                emit("tahoe-entrance-preroll-skip reason=already oldStartUs=" + oldStartUs
                        + " preRollUs=" + preRollUs + " source=" + source);
                return true;
            }
            // Reconfigure can retune a preroll previously applied to this holder.
            Object updatedInfo = NATIVE_UPDATE_INFO_START.invoke(info, seekUs);
            long actualUs = (Long) NATIVE_MEDIA_SEEK.invoke(media, seekUs);
            if (actualUs != seekUs) {
                long restoredUs = (Long) NATIVE_MEDIA_SEEK.invoke(media, oldStartUs);
                if (restoredUs != oldStartUs) incomingPrerolls.remove(holder);
                emit("tahoe-entrance-preroll-rejected appliedUs=" + actualUs
                        + " restoredUs=" + restoredUs + " source=" + source);
                return false;
            }
            try {
                NATIVE_PERIOD_INFO.set(holder, updatedInfo);
            } catch (ReflectiveOperationException | RuntimeException failure) {
                NATIVE_MEDIA_SEEK.invoke(media, oldStartUs);
                throw failure;
            }
            incomingPrerolls.put(holder, new IncomingPreroll(songStartUs, seekUs, rendererOffsetUs));
            emit("tahoe-entrance-preroll " + (retune ? "retuned" : "applied")
                    + " oldStartUs=" + oldStartUs
                    + " appliedUs=" + seekUs + " prerollUs=" + preRollUs
                    + " songStartUs=" + songStartUs + " frames=" + preRoll + " source=" + source);
            return true;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            emit("tahoe-entrance-preroll-error reason=" + failure.getClass().getSimpleName()
                    + " source=" + source);
            return false;
        }
    }

    /** Pre-arms the outgoing lane (lane 0) as soon as a BEAT_MATCHED or SMART
     *  plan is published, matching Apple SonicKit scheduling outgoing AU ramps
     *  ahead of playback so the decoder hits exact planOutStart without the
     *  ~1.25 s AudioTrack buffer overrun. */
    private void preArmOutgoingLane(PlacementRequest placement, TahoeTransitionPlan plan) {
        if (placement == null || plan == null) return;
        if (plan.algorithm() != TahoePolicySelector.Algorithm.BEAT_MATCHED
                && plan.algorithm() != TahoePolicySelector.Algorithm.SMART) return;
        ModuleSettings.Snapshot snap = settings;
        if (!isAutoMixEffectivelyEnabled(snap)) return;
        Object control = placement.control();
        Object outgoing = placement.leadHolder();
        java.lang.reflect.Field rField = cachedRenderersField;
        Method rIdx = cachedRendererIndex;
        java.lang.reflect.Field sinkField = cachedAudioSinkField;
        java.lang.reflect.Field trkField = cachedTrackField;
        if (control == null || outgoing == null || rField == null || rIdx == null
                || sinkField == null || trkField == null) return;
        try {
            Object[] renderers = (Object[]) rField.get(control);
            if (renderers == null) return;
            int leadIndex = (Integer) rIdx.invoke(outgoing);
            if (leadIndex < 0 || leadIndex >= renderers.length) return;
            Object leadRenderer = renderers[leadIndex];
            Object leadSink = audioSinkOf(leadRenderer);
            if (leadSink == null) return;
            AudioTrack leadTrack = (AudioTrack) trkField.get(leadSink);
            if (leadTrack != null && leadTrack.isOffloadedPlayback()) return;
            TahoeAudioProcessor lead = TahoeAudioProcessor.forOwner(leadRenderer);
            if (lead == null || lead.outputRate() <= 0) return;
            long leadOffset = offset(outgoing);
            LaneArm existing = armedLanes.get(lead);
            if (existing != null && existing.lane() == 0
                    && existing.holder() == outgoing && existing.rendererOffsetUs() == leadOffset
                    && (plan.dspRecipe27() == null || existing.plan() == plan)
                    && sameFrozenWindow(existing.plan(), plan)) {
                return;
            }
            NativeWindow activeWindow;
            synchronized (NATIVE_WINDOWS) { activeWindow = NATIVE_WINDOWS.get(control); }
            armLane(lead, plan, 0, leadOffset, outgoing, activeWindow, "pre-arm");
        } catch (Throwable ignored) {
            // Best-effort pre-arm; normal armTransitionLanes remains the fallback.
        }
    }

    private void disarmPreArmedOutgoingLane(Object control, Object outgoing) {
        if (control == null || outgoing == null) return;
        java.lang.reflect.Field rField = cachedRenderersField;
        Method rIdx = cachedRendererIndex;
        if (rField == null || rIdx == null) return;
        try {
            Object[] renderers = (Object[]) rField.get(control);
            if (renderers == null) return;
            int leadIndex = (Integer) rIdx.invoke(outgoing);
            if (leadIndex < 0 || leadIndex >= renderers.length) return;
            TahoeAudioProcessor lead = TahoeAudioProcessor.forOwner(renderers[leadIndex]);
            if (lead == null) return;
            LaneArm existing = armedLanes.get(lead);
            if (existing != null && existing.lane() == 0 && existing.holder() == outgoing) {
                armedLanes.remove(lead, existing);
                pendingLaneArms.remove(lead);
                lead.clearEffectsForArm(0);
                lead.clearTimeline();
            }
        } catch (Throwable ignored) {}
    }

    /** Arms a configured processor during transition attach or a later configure callback. */
    private void armLane(TahoeAudioProcessor processor, TahoeTransitionPlan plan, int lane,
                         long rendererOffsetUs, Object holder, NativeWindow window, String source) {
        if (processor == null || plan == null) return;
        int rate = processor.outputRate();
        if (rate <= 0) return;
        pendingLaneArms.remove(processor);
        armedLanes.remove(processor);
        double songStart = lane == 0 ? plan.regions().outgoingStart() : plan.regions().incomingStart();
        long anchor = Math.max(0, Math.round(songStart * rate));
        TahoeLaneTimeline timeline = TahoeLanePlanBuilder.buildDsp(plan, lane, anchor, rate, songStart);
        if (!"reconfigure".equals(source)) processor.resetTransitionFrames();
        boolean preRolled = lane == 1 && !plan.incomingRates().isEmpty()
                && preRollIncoming(holder, rate, songStart, rendererOffsetUs, source);
        processor.setRendererOffset(rendererOffsetUs);
        processor.clearEffectsForArm(lane);
        processor.clearTimeline();
        processor.setLane(lane);
        processor.setPreRollApplied(preRolled);
        processor.setRatePlan(TahoeBeatRatePlan.of(
                lane == 0 ? plan.outgoingRates() : plan.incomingRates()));
        if (lane == 0) {
            processor.setLeadPlannedSongStartSec(songStart);
        }
        if (lane == 1 && !plan.incomingRates().isEmpty()) {
            EntranceSeek entrance = appliedEntranceSeek;
            long originNs = entrance != null && entrance.holder() == holder ? entrance.originNs() : 0;
            processor.setTransitionOriginNs(originNs, songStart);
        }
        if (preRolled) {
            // Arm the pre-roll initial rate explicitly: the first block after
            // armLane+flush may run before the song/rate-plan lookup, and must
            // still start the stretcher to consume window-hop in the pre-roll.
            processor.setPlaybackRate(plan.incomingRates().get(0).startRate());
        }
        processor.setSongAnchor(songStart, processor.framesIn());
        if (window != null) {
            LaneCounter counter = WINDOW_LANE_COUNTERS.computeIfAbsent(
                    window, ignored -> new LaneCounter());
            counter.set(lane, processor);
        }
        if (lane == 0 && plan.algorithm() == TahoePolicySelector.Algorithm.SMART
                && (plan.style() == 33 || plan.style() == 44)) {
            double outgoingStart = plan.regions().outgoingStart();
            double outgoingEnd = plan.regions().outgoingEnd();
            // 25G83 send_gain ramps 0 -> 0.75 over the first 2 s. Probe after
            // that ramp so deltaRms measures the reverb return, not the input
            // HP/LP filter (the old blocks=1 probe saw send_gain=0).
            double probeSong = outgoingStart + Math.min(2.5,
                    Math.max(0.0, (outgoingEnd - outgoingStart) * 0.5));
            long probeFrame = Math.round(probeSong * rate);
            try {
                processor.setSmartEffect(new TahoeSmartPcm(plan.style(), rate, processor.channels(),
                                outgoingStart, outgoingEnd,
                                plan.regions().incomingStart(), plan.regions().incomingEnd()),
                        probeFrame);
                emit("tahoe-lane-smart-reverb lane=outgoing style=" + plan.style()
                        + " hz=" + rate + " source=" + source + " probeFrame=" + probeFrame);
            } catch (RuntimeException failure) {
                emit("tahoe-lane-smart-reverb-skip reason=" + failure.getClass().getSimpleName());
            }
        }
        if (plan.dspRecipe27() != null) {
            processor.armDsp27(plan, lane);
        } else if (timeline != null) {
            processor.armTimeline(timeline);
        }
        armedLanes.put(processor, new LaneArm(plan, lane, rendererOffsetUs, holder, window));
        emit("tahoe-lane-arm lane=" + (lane == 0 ? "outgoing" : "incoming")
                + " serial=" + processor.serial()
                + " anchor=" + anchor
                + " end=" + (timeline == null ? anchor : timeline.endFrame())
                + " hz=" + rate
                + " ramps=" + (lane == 0 ? plan.outgoingRates().size() : plan.incomingRates().size())
                + " offsetUs=" + rendererOffsetUs
                + " source=" + source);
    }

    private void onProcessorConfigured(TahoeAudioProcessor processor, int rate, boolean formatChanged) {
        if (processor == null || rate <= 0) return;
        PendingLaneArm pending;
        synchronized (pendingLaneArms) {
            pending = pendingLaneArms.remove(processor);
        }
        LaneArm armed;
        synchronized (armedLanes) {
            armed = armedLanes.get(processor);
        }
        TahoeTransitionPlan plan;
        int lane;
        Object holder;
        NativeWindow window;
        String source;
        if (pending != null) {
            plan = pending.plan();
            lane = pending.lane();
            holder = pending.holder();
            window = pending.window();
            source = "deferred-configure";
        } else if (armed != null) {
            if (!formatChanged) return;
            plan = armed.plan();
            lane = armed.lane();
            holder = armed.holder();
            window = armed.window();
            source = "reconfigure";
        } else {
            return;
        }
        if (frozenPlan != plan && !planFromNativeWindow(plan)) {
            if (pending == null) armedLanes.remove(processor, armed);
            emit("tahoe-lane-arm-skip reason=stale-plan lane="
                    + (lane == 0 ? "outgoing" : "incoming"));
            return;
        }
        try {
            armLane(processor, plan, lane, offset(holder), holder, window, source);
        } catch (RuntimeException failure) {
            emit("tahoe-lane-arm-skip reason=" + failure.getClass().getSimpleName()
                    + " lane=" + (lane == 0 ? "outgoing" : "incoming"));
        }
    }

    private void observeOutputPhase(GainClockTrace trace, AudioTrack lead, AudioTrack follow,
                                    long incomingOriginUs, long leadClockUs, long followClockUs, String startupDetails) {
        if (lead == null || follow == null || lead.getSampleRate() <= 0 || follow.getSampleRate() <= 0) return;
        boolean mixedFormat = lead.getSampleRate() != follow.getSampleRate()
                || lead.getAudioFormat() != follow.getAudioFormat();
        if (mixedFormat != mixedFormatTransition) {
            mixedFormatTransition = mixedFormat;
            emit("tahoe-format-mixed active=" + mixedFormat
                    + " leadHz=" + lead.getSampleRate() + " followHz=" + follow.getSampleRate()
                    + " leadEncoding=" + TahoeAudioQuality.encodingName(lead.getAudioFormat())
                    + " followEncoding=" + TahoeAudioQuality.encodingName(follow.getAudioFormat())
                    + " filters=" + (mixedFormat ? "per-lane" : "active"));
        }
        boolean mixedRate = lead.getSampleRate() != follow.getSampleRate();
        if (mixedRate != mixedRateTransition) {
            mixedRateTransition = mixedRate;
            emit("tahoe-rate-format-mixed active=" + mixedRate
                    + " leadHz=" + lead.getSampleRate() + " followHz=" + follow.getSampleRate());
        }
        shadowFeaturePreflight(lead, follow);
        var leadRoute = lead.getRoutedDevice();
        var followRoute = follow.getRoutedDevice();
        long leadHeadUs = playbackHeadUs(lead) - trace.playoutOriginUs;
        long followHeadUs = playbackHeadUs(follow) + incomingOriginUs;
        var timestamp = trace.outputTimestamp;
        boolean leadTimestamp = lead.getTimestamp(timestamp);
        long leadFrame = leadTimestamp ? timestamp.framePosition : -1;
        long leadTimeNs = leadTimestamp ? timestamp.nanoTime : -1;
        boolean followTimestamp = follow.getTimestamp(timestamp);
        long followFrame = followTimestamp ? timestamp.framePosition : -1;
        long followTimeNs = followTimestamp ? timestamp.nanoTime : -1;
        long sampledTimeNs = System.nanoTime();
        boolean comparable = leadTimestamp && followTimestamp && leadFrame > 0 && followFrame > 0
                && leadTimeNs > 0 && followTimeNs > 0
                && leadTimeNs <= sampledTimeNs && followTimeNs <= sampledTimeNs
                && sampledTimeNs - leadTimeNs <= 250_000_000
                && sampledTimeNs - followTimeNs <= 250_000_000
                && !lead.isOffloadedPlayback() && !follow.isOffloadedPlayback()
                && leadRoute != null && followRoute != null && leadRoute.getId() == followRoute.getId()
                && lead.getPlayState() == AudioTrack.PLAYSTATE_PLAYING
                && follow.getPlayState() == AudioTrack.PLAYSTATE_PLAYING;
        String timestampPhase = "";
        if (comparable) {
            long leadTransitionUs = leadFrame * 1_000_000 / lead.getSampleRate()
                    + (sampledTimeNs - leadTimeNs) / 1_000 - trace.playoutOriginUs;
            long followTransitionUs = followFrame * 1_000_000 / follow.getSampleRate()
                    + (sampledTimeNs - followTimeNs) / 1_000 + incomingOriginUs;
            timestampPhase = " leadEstimatedTransitionUs=" + leadTransitionUs
                    + " followEstimatedTransitionUs=" + followTransitionUs
                    + " estimatedRelativeUs=" + (followTransitionUs - leadTransitionUs);
        }
        boolean startup = !startupDetails.isEmpty();
        long headRelativeUs = followHeadUs - leadHeadUs;
        String details = startup ? startupDetails
                : " leadTrackerOffsetUs=" + (leadClockUs - leadHeadUs)
                        + " followTrackerOffsetUs=" + (followClockUs - followHeadUs);
        emit((startup ? "tahoe-output-startup-phase" : "tahoe-output-phase")
                + " leadTrack=" + id(lead) + " followTrack=" + id(follow)
                + " leadRoute=" + (leadRoute == null ? -1 : leadRoute.getType())
                + " followRoute=" + (followRoute == null ? -1 : followRoute.getType())
                + " sameRoute=" + (leadRoute != null && followRoute != null && leadRoute.getId() == followRoute.getId())
                + " leadHz=" + lead.getSampleRate() + " followHz=" + follow.getSampleRate()
                + " leadHeadTransitionUs=" + leadHeadUs + " followHeadTransitionUs=" + followHeadUs
                + " headRelativeUs=" + headRelativeUs
                + " leadTimestampFrame=" + leadFrame + " leadTimestampNs=" + leadTimeNs
                + " followTimestampFrame=" + followFrame + " followTimestampNs=" + followTimeNs
                + " sampledTimeNs=" + sampledTimeNs + " leadOriginUs=" + trace.playoutOriginUs
                + " followOriginUs=" + incomingOriginUs + details + timestampPhase);
        if (startup && !trace.startupCalibrated && Math.abs(headRelativeUs) < 300_000) {
            long adjustment = -headRelativeUs;
            long next = Math.max(0, Math.min(500_000, followStartupUs + adjustment));
            followStartupUs = next;
            trace.startupCalibrated = true;
            persistFollowStartup(next);
            emit("tahoe-entrance-calibrate relativeUs=" + headRelativeUs
                    + " adjustmentUs=" + adjustment + " adaptedUs=" + next);
        }
    }

    private Object observeWrite(Chain chain) throws Throwable {
        AudioTrack track = (AudioTrack) chain.getThisObject();
        if (exclusiveOutput.isOwnedExclusiveTrack(track)) {
            return chain.proceed();
        }
        if (exclusiveOutput.isEnabled() && chain.getArg(0) instanceof java.nio.ByteBuffer buf) {
            int sizeInBytes = (Integer) chain.getArg(1);
            int writeMode = (Integer) chain.getArg(2);
            int handled = exclusiveOutput.interceptWriteByteBuffer(track, buf, sizeInBytes, writeMode);
            if (handled >= 0) {
                return handled;
            }
        }
        exclusiveOutput.resumeHostTrackIfNeeded(track);
        Object result = chain.proceed();
        if (!active || !(result instanceof Integer count) || count <= 0) return result;
        Class<?> bufferType = ((Method) chain.getExecutable()).getParameterTypes()[0];
        int bytesPerUnit = bufferType == float[].class ? 4 : bufferType == short[].class ? 2 : 1;
        long bytes;
        boolean first;
        long now = SystemClock.elapsedRealtime();
        synchronized (sinks) {
            SinkStats stats = sinks.computeIfAbsent(track, ignored -> new SinkStats());
            stats.units += (long) count * bytesPerUnit;
            if (stats.lastMs != 0 && now - stats.lastMs < 750) return result;
            first = stats.lastMs == 0;
            stats.lastMs = now;
            bytes = stats.units;
            stats.units = 0;
        }
        AudioFormat format = track.getFormat();
        boolean pcm = format.getFrameSizeInBytes() > 0 && switch (format.getEncoding()) {
            case AudioFormat.ENCODING_PCM_8BIT, AudioFormat.ENCODING_PCM_16BIT,
                    AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_24BIT_PACKED,
                    AudioFormat.ENCODING_PCM_32BIT -> true;
            default -> false;
        };
        var route = track.getRoutedDevice();
        emit("sink-write object=" + id(track) + " hz=" + format.getSampleRate()
                + " channels=" + format.getChannelCount() + " encoding=" + format.getEncoding()
                + " offload=" + track.isOffloadedPlayback() + " bytes=" + bytes
                + " frames=" + (pcm ? bytes / format.getFrameSizeInBytes() : -1)
                + " routeType=" + (route == null ? -1 : route.getType())
                + " underruns=" + track.getUnderrunCount()
                + " headFrames=" + Integer.toUnsignedLong(track.getPlaybackHeadPosition())
                + (first && pcm ? " bufferFrames=" + track.getBufferSizeInFrames()
                        + " startThresholdFrames=" + (Build.VERSION.SDK_INT >= 31
                                ? track.getStartThresholdInFrames() : -1) : ""));
        if (first && pcm) {
            int encoding = format.getEncoding();
            int hz = format.getSampleRate();
            int channels = format.getChannelCount();
            boolean offloaded = track.isOffloadedPlayback();
            String bypass = TahoeAudioQuality.bypassReason(encoding, hz, channels, offloaded);
            emit("tahoe-audio-quality object=" + id(track)
                    + " encoding=" + TahoeAudioQuality.encodingName(encoding)
                    + " hz=" + hz + " channels=" + channels
                    + " quality=" + TahoeAudioQuality.qualityName(encoding, hz)
                    + " offload=" + offloaded
                    + " dsp=" + (bypass == null ? "supported" : "bypass")
                    + (bypass == null ? "" : " reason=" + bypass));
        }
        return result;
    }

    private int id(Object object) {
        if (object == null) return 0;
        synchronized (ids) {
            return ids.computeIfAbsent(object, ignored -> nextId.getAndIncrement());
        }
    }

    private static int renderer(Object period, Method index) throws ReflectiveOperationException {
        return period == null ? -1 : (Integer) index.invoke(period);
    }

    static Method exact(Class<?> owner, String name, Class<?> returns, Class<?>... parameters)
            throws NoSuchMethodException {
        Method method = owner.getDeclaredMethod(name, parameters);
        if (method.getReturnType() != returns) throw new NoSuchMethodException(name);
        return method;
    }

    static void emit(String message) {
        String line = "tNs=" + SystemClock.elapsedRealtimeNanos() + " " + message;
        Log.i(TAG, line);
        var instance = INSTANCE;
        if (instance != null) {
            try {
                instance.log(Log.INFO, TAG, line);
            } catch (RuntimeException ignored) {
                // Framework log is best effort.
            }
        }
        if (LOG_FILE_READY) {
            if (TahoeLogPolicy.allow(line)) LOG_LINES.offer(line);
            String summary = TahoeLogPolicy.summary();
            if (summary != null) LOG_LINES.offer("tNs=" + SystemClock.elapsedRealtimeNanos()
                    + " " + summary);
        }
    }

    private static volatile java.io.Writer LOG_FILE;
    private static volatile boolean LOG_FILE_READY;
    private static final long LOG_FILE_LIMIT_BYTES = 8L * 1024 * 1024;
    private static final java.util.concurrent.BlockingQueue<String> LOG_LINES =
            new java.util.concurrent.ArrayBlockingQueue<>(8192);

    /** App-private external file, readable over adb, so device runs can be
     *  inspected even when the ROM filters app log tags. Writes happen on a
     *  daemon thread: the audio thread must never block on storage I/O. */
    private static synchronized void openDiagnosticLog(Application app) {
        if (LOG_FILE_READY) return;
        try {
            var dir = app.getExternalFilesDir(null);
            if (dir == null) return;
            var file = new java.io.File(dir, "amautomix.log");
            var writer = new java.io.BufferedWriter(new java.io.FileWriter(file, false), 16 * 1024);
            LOG_FILE = writer;
            var startupFile = new java.io.File(dir, "follow_startup_us");
            followStartupFile = startupFile;
            flexLocalDataDir = new java.io.File(dir, "flex_local_data");
            boolean persistedStartup = false;
            try {
                if (startupFile.exists()) {
                    try (var reader = new java.io.BufferedReader(new java.io.FileReader(startupFile))) {
                        String text = reader.readLine();
                        if (text != null) {
                            long value = Long.parseLong(text.trim());
                            if (value >= 0 && value <= 500_000) {
                                followStartupUs = value;
                                persistedStartup = true;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // Keep the fixture default when the file is unreadable.
            }
            Thread thread = new Thread(() -> {
                long written = 0;
                try {
                    while (true) {
                        String line = LOG_LINES.take();
                        writer.write(line);
                        writer.write('\n');
                        written += line.length() + 1L;
                        if (LOG_LINES.isEmpty()) writer.flush();
                        if (written >= LOG_FILE_LIMIT_BYTES) {
                            writer.write("tNs=" + SystemClock.elapsedRealtimeNanos()
                                    + " tahoe-log-capped bytes=" + written + "\n");
                            writer.flush();
                            LOG_FILE_READY = false;
                            return;
                        }
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } catch (java.io.IOException ignored) {
                    // Diagnostics only.
                }
            }, "tahoe-log");
            thread.setDaemon(true);
            thread.start();
            LOG_FILE_READY = true;
            emit("tahoe-follow-startup source=" + (persistedStartup ? "persisted" : "default")
                    + " us=" + followStartupUs);
        } catch (Exception | LinkageError ignored) {
            LOG_FILE = null;
            LOG_FILE_READY = false;
        }
    }

    /** Persists the calibrated follow startup on a daemon thread; the audio
     *  thread must never touch storage. */
    private static void persistFollowStartup(long us) {
        var file = followStartupFile;
        if (file == null) return;
        Thread thread = new Thread(() -> {
            try (var out = new java.io.FileOutputStream(file, false)) {
                out.write(Long.toString(us).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            } catch (Exception ignored) {
                // Best effort only.
            }
        }, "tahoe-follow-startup");
        thread.setDaemon(true);
        thread.start();
    }

    private static void handleRootlessLogExport(Application app, String token) {
        Thread worker = new Thread(() -> {
            var reply = new android.content.Intent(ModuleSettings.ACTION_EXPORT_LOG_REPLY)
                    .setPackage("dev.amautomix.experimental")
                    .putExtra(ModuleSettings.EXTRA_LOG_TOKEN, token);
            try {
                java.io.Writer w = LOG_FILE;
                if (w != null) {
                    try { w.flush(); } catch (Throwable ignored) {}
                }
                var dir = app.getExternalFilesDir(null);
                var src = dir != null ? new java.io.File(dir, "amautomix.log") : null;
                if (src == null || !src.isFile() || src.length() == 0L) {
                    reply.putExtra(ModuleSettings.EXTRA_LOG_OK, false);
                    reply.putExtra(ModuleSettings.EXTRA_LOG_ERROR, "未找到诊断日志文件");
                    app.sendBroadcast(reply);
                    return;
                }
                // Primary path: write directly to MediaStore.Downloads from inside the host process
                // (requires zero Root, zero storage permission on Android 10+, and bypasses Android 11+
                // cross-package ContentProvider visibility restrictions).
                Throwable mediaStoreErr = null;
                try {
                    String stamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                            .format(new java.util.Date());
                    String fileName = "And-Mix_" + stamp + ".txt";
                    var values = new android.content.ContentValues();
                    values.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, fileName);
                    values.put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain");
                    values.put(android.provider.MediaStore.Downloads.RELATIVE_PATH,
                            android.os.Environment.DIRECTORY_DOWNLOADS);
                    var dlUri = app.getContentResolver().insert(
                            android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (dlUri == null) {
                        throw new java.io.IOException("MediaStore insert returned null");
                    }
                    long copied = 0L;
                    try (var in = new java.io.FileInputStream(src);
                         var out = app.getContentResolver().openOutputStream(dlUri)) {
                        if (out == null) {
                            throw new java.io.IOException("MediaStore openOutputStream returned null");
                        }
                        byte[] buf = new byte[16 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            copied += n;
                        }
                        out.flush();
                    }
                    reply.putExtra(ModuleSettings.EXTRA_LOG_OK, true);
                    reply.putExtra(ModuleSettings.EXTRA_LOG_FILE, fileName);
                    reply.putExtra(ModuleSettings.EXTRA_LOG_BYTES, copied);
                    app.sendBroadcast(reply);
                    return;
                } catch (Throwable err) {
                    mediaStoreErr = err;
                }

                // Fallback path: stream into module's SettingsProvider via granted URI permission.
                try {
                    var uri = android.net.Uri.parse("content://" + SettingsProvider.AUTHORITY + "/log_export/" + token);
                    long copied = 0L;
                    try (var in = new java.io.FileInputStream(src);
                         var out = app.getContentResolver().openOutputStream(uri, "wt")) {
                        if (out == null) {
                            throw new java.io.IOException("openOutputStream returned null");
                        }
                        byte[] buf = new byte[16 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            copied += n;
                        }
                        out.flush();
                    }
                    reply.putExtra(ModuleSettings.EXTRA_LOG_OK, true);
                    reply.putExtra(ModuleSettings.EXTRA_LOG_BYTES, copied);
                } catch (Throwable providerErr) {
                    Throwable cause = mediaStoreErr != null ? mediaStoreErr : providerErr;
                    reply.putExtra(ModuleSettings.EXTRA_LOG_OK, false);
                    reply.putExtra(ModuleSettings.EXTRA_LOG_ERROR,
                            cause.getClass().getSimpleName() + ": " + cause.getMessage());
                }
            } catch (Throwable failure) {
                reply.putExtra(ModuleSettings.EXTRA_LOG_OK, false);
                reply.putExtra(ModuleSettings.EXTRA_LOG_ERROR,
                        failure.getClass().getSimpleName() + ": " + failure.getMessage());
            }
            try { app.sendBroadcast(reply); } catch (Throwable ignored) {}
        }, "am-log-export-push");
        worker.setDaemon(true);
        worker.start();
    }

    private static byte[] hex(String text) {
        byte[] bytes = new byte[text.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(text.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }
}


