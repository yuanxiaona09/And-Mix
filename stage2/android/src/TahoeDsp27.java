package dev.amautomix.diagnostics;

import java.util.Arrays;
import java.util.List;

/**
 * macOS 27.2.1 (26B131) lane DSP graph implementing {@code DSPGraph.dspg}:
 * <pre>
 *   Input -> Gain1 (player_gain)
 *         -> AURemixFX (FilterA -> FilterB -> Repeater -> Gater -> Flanger -> Delay -> Reverb)
 *         -> AUFilter -> AUHipass1 -> AULowpass1
 *         -> Gain3 (fx_mixer_dry)
 *         -> Gain2 (send_mixer_gain) -> AUDelay -> AUReverb
 *             -> AUHipass2 -> AULowpass2 -> Gain4 (fx_mixer_wet)
 *         -> Mixer (dry + wet) -> RECEIVE_MIXER (out_gain)
 * </pre>
 * Completely isolated from the frozen macOS 26 (25G83) {@link TahoeLaneDsp} path.
 */
final class TahoeDsp27 {
    private static final int SUBBLOCK_FRAMES = 64;
    private static final double TWO_PI = Math.PI * 2.0;

    private static final double[] REPEATER_BEATS = {8.0, 4.0, 2.0, 1.0, 0.5, 0.25, 0.125, 0.0625};
    // 26B131 LFO bank (0x2ad6566a8). Four multi-bar periods, then whole-note divisions.
    private static final double[] LFO_BEATS = {
            64.0, 32.0, 16.0, 8.0, 4.0, 2.0, 4.0 / 3.0, 1.0,
            2.0 / 3.0, 0.5, 1.0 / 3.0, 0.25, 1.0 / 6.0, 0.125, 1.0 / 12.0, 0.0625
    };
    private static final double[] TAPE_DELAY_DIVISORS = new double[24];
    private static final double MIN_REMIX_BPM = 30.0;
    static {
        for (int octave = 0; octave < 8; octave++) {
            int scale = 1 << octave;
            TAPE_DELAY_DIVISORS[3 * octave] = scale;
            TAPE_DELAY_DIVISORS[3 * octave + 1] = (4.0 / 3.0) * scale;
            TAPE_DELAY_DIVISORS[3 * octave + 2] = 1.5 * scale;
        }
    }

    private final int sampleRate;
    private final List<TahoeStyleCatalog27.ResolvedRamp> ramps;
    private final boolean hasRemixFx;
    private final boolean hasAuxDelay;
    private final boolean hasAuxReverb;
    private final boolean hasPeakEq;
    private final boolean hasHp;
    private final boolean hasLp;
    private final boolean hasPlayerGain;
    private final boolean hasDryMixer;
    private final boolean hasWetBranch;
    private final boolean hasOutGain;
    private final List<TahoeStyleCatalog27.ResolvedRamp> lfoSyncRamps;
    private final double lfoSyncStartSec;
    private boolean lfoSyncPositive;

    private final Biquad peakEq = new Biquad();
    private final Biquad hp1 = new Biquad();
    private final Biquad lp1 = new Biquad();
    private final Biquad hp2 = new Biquad();
    private final Biquad lp2 = new Biquad();
    private double lastLpHz = 0.0;
    private double lastHpHz = 0.0;

    // AUX_DELAY stereo feedback delay with 1-pole LP damping
    private final float[] auxDelayL;
    private final float[] auxDelayR;
    private int auxDelayWrite = 0;
    private float auxDelayLpL = 0f;
    private float auxDelayLpR = 0f;
    private float auxDelayTimeSmoothed = -1f;

    // AUX_REVERB (16-line Hadamard FDN stereo AUReverb2, ported from reverb_stereo.c)
    private final AppleReverb2 auxReverb;

    // AURemixFX sub-modules
    private final Biquad rxFilterA = new Biquad();
    private final Biquad rxFilterB = new Biquad();
    private float rxFaMixSmoothed = 0f;
    private float rxFbMixSmoothed = 0f;
    private double rxFaCutoffSmoothed = -1.0;
    private double rxFbCutoffSmoothed = -1.0;
    private float rxRevMixSmoothed = 0f;
    private final List<TahoeStyleCatalog27.ResolvedRamp> repeaterControls;
    private float[] repBufL;
    private float[] repBufR;
    private boolean repCapturing = false;
    private int repCapturePos = 0;
    private double repCapturePhase = 0.0;
    private double repCaptureBpm = 120.0;
    private double repCurrentBpm = 120.0;
    private double repCapturedScale = 1.0;
    private boolean repActive = false;
    private int repLastRate = -1;
    private int repLoopLen = 1;
    private double repLoopPhase = 0.0;
    private float repDrySmoothed = 1.0f;
    private float repWetSmoothed = 0.0f;
    // 26B131 CLiveRemixer::OnProcess (0x2ad620144): Q0 (PRE) vs Q2 (POST) slot latch.
    private boolean repPostQ1 = false;
    private boolean rxRevWasOn = false;
    private boolean rxRevPostQ1 = true;

    private double gaterPhase = 0.0;
    private int initialNoiseSeed = 0x13579BDF;
    private int noiseSeed = 0x13579BDF;

    void setNoiseSeed(int seed) {
        this.initialNoiseSeed = seed;
        this.noiseSeed = seed;
    }
    private float noiseLpL = 0f;
    private float noiseLpR = 0f;

    private final float[] flangerBufL;
    private final float[] flangerBufR;
    private int flangerWrite = 0;
    private double flangerPhase = 0.0;

    private final float[] rxDelayBufL;
    private final float[] rxDelayBufR;
    private int rxDelayWrite = 0;
    private float rxDelayLpL = 0f;
    private float rxDelayLpR = 0f;

    private final AppleReverb2 rxReverb;
    // C27-25 (26B131 SonicAudioUnits CBiquadChain::CalcCoeffs 0x2ad6340dc.c:242-246
    // & CLiveRemixerFX_FreezeReverb 0x2ad624b18.c:221-223): SetType(..., 10) = 1st-order 250 Hz HPF.
    private final Biquad rxReverbEq = new Biquad();

    TahoeDsp27(int sampleRate, List<TahoeStyleCatalog27.ResolvedRamp> ramps) {
        this(sampleRate, ramps, true);
    }

    TahoeDsp27(int sampleRate, List<TahoeStyleCatalog27.ResolvedRamp> ramps, boolean allowRemixBufferFx) {
        this.sampleRate = Math.max(8000, sampleRate);
        this.ramps = ramps != null ? ramps : List.of();
        this.hasRemixFx = hasInstruction("REMIX_FX");
        this.hasAuxDelay = hasInstruction("AUX_DELAY");
        this.hasAuxReverb = hasInstruction("AUX_REVERB");
        this.hasPeakEq = hasParam("Fcg1");
        this.hasHp = hasInstruction("HI_PASS");
        this.hasLp = hasInstruction("LOW_PASS");
        this.hasPlayerGain = hasParam("player_gain");
        this.hasDryMixer = hasParam("fx_mixer_dry");
        this.hasWetBranch = hasAuxDelay || hasAuxReverb || hasParam("fx_mixer_wet");
        this.hasOutGain = hasParam("out_gain");
        this.lfoSyncRamps = this.ramps.stream()
                .filter(ramp -> "remixfx_lfo_phase_sync".equals(ramp.parameterId()))
                .collect(java.util.stream.Collectors.toList());
        this.lfoSyncStartSec = lfoSyncRamps.stream()
                .mapToDouble(TahoeStyleCatalog27.ResolvedRamp::startSec)
                .min().orElse(Double.POSITIVE_INFINITY);
        this.repeaterControls = this.ramps.stream()
                .filter(ramp -> "remixfx_repeater_on".equals(ramp.parameterId())
                        || "remixfx_repeater_rate".equals(ramp.parameterId()))
                .collect(java.util.stream.Collectors.toList());

        int maxDelaySamples = Math.max(2048, (int) Math.ceil(this.sampleRate * 2.5));
        if (hasAuxDelay) {
            this.auxDelayL = new float[maxDelaySamples];
            this.auxDelayR = new float[maxDelaySamples];
        } else {
            this.auxDelayL = null;
            this.auxDelayR = null;
        }
        this.auxReverb = hasAuxReverb ? new AppleReverb2(this.sampleRate) : null;

        if (hasRemixFx) {
            double minBpm = computeMinRemixBpm(this.ramps);
            double minEffectiveBpm = Math.max(MIN_REMIX_BPM, minBpm * 0.75);
            if (allowRemixBufferFx && !repeaterControls.isEmpty()) {
                double maxRepBeats = computeMaxRepeaterBeats(repeaterControls);
                int maxRepeaterSamples = Math.max(maxDelaySamples,
                        (int) Math.ceil(this.sampleRate * (60.0 / minEffectiveBpm) * maxRepBeats) + 16);
                this.repBufL = new float[maxRepeaterSamples];
                this.repBufR = new float[maxRepeaterSamples];
            }
            int flangerCap = Math.max(256, (int) Math.ceil(this.sampleRate * 0.03));
            this.flangerBufL = new float[flangerCap];
            this.flangerBufR = new float[flangerCap];
            int tapeDelayCapacity = (int) Math.ceil(this.sampleRate * (240.0 / minEffectiveBpm)) + 4;
            this.rxDelayBufL = (allowRemixBufferFx && hasParam("remixfx_delay_on")) ? new float[tapeDelayCapacity] : null;
            this.rxDelayBufR = rxDelayBufL != null ? new float[tapeDelayCapacity] : null;
            this.rxReverb = allowRemixBufferFx ? new AppleReverb2(this.sampleRate) : null;
            this.rxReverbEq.configureFirstOrderHighPass(250.0, this.sampleRate);
        } else {
            this.repBufL = null;
            this.repBufR = null;
            this.flangerBufL = null;
            this.flangerBufR = null;
            this.rxDelayBufL = null;
            this.rxDelayBufR = null;
            this.rxReverb = null;
        }
    }

    void reset() {
        peakEq.reset();
        hp1.reset();
        lp1.reset();
        hp2.reset();
        lp2.reset();
        lastHpHz = 0.0;
        lastLpHz = 0.0;
        rxFilterA.reset();
        rxFilterB.reset();
        rxFaMixSmoothed = 0f;
        rxFbMixSmoothed = 0f;
        rxFaCutoffSmoothed = -1.0;
        rxFbCutoffSmoothed = -1.0;
        rxRevMixSmoothed = 0f;
        if (auxDelayL != null) {
            Arrays.fill(auxDelayL, 0f);
            Arrays.fill(auxDelayR, 0f);
            auxDelayWrite = 0;
            auxDelayLpL = 0f;
            auxDelayLpR = 0f;
            auxDelayTimeSmoothed = -1f;
        }
        if (auxReverb != null) auxReverb.reset();
        if (repBufL != null) {
            Arrays.fill(repBufL, 0f);
            Arrays.fill(repBufR, 0f);
        }
        repCapturing = false;
        repCapturePos = 0;
        repCapturePhase = 0.0;
        repCaptureBpm = 120.0;
        repCurrentBpm = 120.0;
        repCapturedScale = 1.0;
        repActive = false;
        repLastRate = -1;
        repLoopLen = 1;
        repLoopPhase = 0.0;
        repDrySmoothed = 1.0f;
        repWetSmoothed = 0.0f;
        repPostQ1 = false;
        rxRevWasOn = false;
        rxRevPostQ1 = true;
        gaterPhase = 0.0;
        flangerPhase = 0.0;
        lfoSyncPositive = false;
        noiseSeed = initialNoiseSeed;
        noiseLpL = 0f;
        noiseLpR = 0f;
        if (flangerBufL != null) {
            Arrays.fill(flangerBufL, 0f);
            Arrays.fill(flangerBufR, 0f);
            flangerWrite = 0;
        }
        if (rxDelayBufL != null) {
            Arrays.fill(rxDelayBufL, 0f);
            Arrays.fill(rxDelayBufR, 0f);
            rxDelayWrite = 0;
            rxDelayLpL = 0f;
            rxDelayLpR = 0f;
        }
        if (rxReverb != null) rxReverb.reset();
        rxReverbEq.reset();
    }

    /**
     * Processes interleaved stereo float samples {@code pcm[offset .. offset + frames * 2)}
     * starting at {@code startSongSec}.
     */
    void processStereo(float[] pcm, int offset, int frames, double startSongSec, double rateScale) {
        if (pcm == null || frames <= 0) return;
        double safeRate = (Double.isFinite(rateScale) && rateScale > 0.1 && rateScale < 4.0) ? rateScale : 1.0;
        int pos = 0;
        double songPerFrame = safeRate / sampleRate;
        while (pos < frames) {
            int chunk = Math.min(SUBBLOCK_FRAMES, frames - pos);
            double songSec = startSongSec + pos * songPerFrame;
            processSubBlock(pcm, offset + pos * 2, chunk, songSec, songPerFrame, safeRate);
            pos += chunk;
        }
    }

    private void processSubBlock(float[] pcm, int base, int frames, double firstSongSec,
                                 double songPerFrame, double rateScale) {
        double endSongSec = firstSongSec + frames * songPerFrame;
        double songSec = firstSongSec + frames * 0.5 * songPerFrame;
        float invFrames = 1.0f / Math.max(1, frames);
        float playerGain = hasPlayerGain ? (float) eval("player_gain", firstSongSec, 1.0) : 1.0f;
        float playerGainStep = hasPlayerGain
                ? ((float) eval("player_gain", endSongSec, 1.0) - playerGain) * invFrames : 0.0f;
        float outGain = hasOutGain ? (float) eval("out_gain", firstSongSec, 1.0) : 1.0f;
        float outGainStep = hasOutGain
                ? ((float) eval("out_gain", endSongSec, 1.0) - outGain) * invFrames : 0.0f;

        if (hasPeakEq) {
            peakEq.configurePeak(eval("Fcf1", songSec, 2500.0), eval("Fcg1", songSec, 0.0),
                    eval("Fbw1", songSec, 2.0), sampleRate);
        }

        // Configure main lane filters (matching CoreAudio AULowpass1/AUHipass1:
        // Q = 10^(resoDb * 0.05) = 1.0 at 0 dB, active whenever within (10 Hz, sr * 0.4995)).
        boolean hpActive = false;
        double appliedHp = 0.0;
        if (hasHp) {
            double fc = eval("hp_cutoff_freq", songSec, 10.0);
            if (Double.isFinite(fc) && fc > 10.0 && fc < sampleRate * 0.4995) {
                hp1.configure(true, fc, resonanceQ(eval("hp_reso", songSec, 0.0)), sampleRate);
                hpActive = true;
                appliedHp = fc;
            }
        }
        boolean lpActive = false;
        double appliedLp = 0.0;
        if (hasLp) {
            double fc = eval("lp_cutoff_freq", songSec, 22000.0);
            if (Double.isFinite(fc) && fc > 0.0 && fc < sampleRate * 0.4995) {
                lp1.configure(false, fc, resonanceQ(eval("lp_reso", songSec, 0.0)), sampleRate);
                lpActive = true;
                appliedLp = fc;
            }
        }
        lastHpHz = appliedHp;
        lastLpHz = appliedLp;

        // Configure RemixFX parameters for this sub-block
        double rxBpm = 120.0;
        boolean rxFaOn = false, rxFbOn = false;
        boolean rxGateOn = false, rxFlangeOn = false, rxDelayOn = false, rxRevOn = false;
        float rxRepDry = 0f, rxRepWet = 1f;
        int rxGateRate = 1, rxFlangeRate = 1, rxDelayRate = 10;
        double gateLower = 0.0, gateUpper = 0.0;
        float rxGateDepth = 1f, gateNoiseGain = 0f, rxGateNoiseCut = 0.5f;
        float rxFlangeMix = 1f, rxFlangeFb = 0f, rxFlangeDepth = 0f, rxFlangeCenter = 0f;
        float rxDelayFb = 0f, rxDelayLevel = 0f;
        float rxRevTime = 1.0f, rxRevSend = 0f, rxRevDry = 1.0f, rxRevWet = 1.0f;

        if (hasRemixFx) {
            double subSec = frames / (double) sampleRate;
            double cutoffAlpha = 1.0 - Math.exp(-subSec / 0.050);
            rxBpm = clamp(eval("remixfx_beats_per_minute", songSec, 120.0) * rateScale, MIN_REMIX_BPM, 260.0);
            rxFaOn = eval("remixfx_filter_a_on", songSec, 0.0) >= 0.5;
            if (rxFaOn) {
                double targetFc = eval("remixfx_filter_a_cutoff", songSec, 1000.0);
                rxFaCutoffSmoothed = rxFaCutoffSmoothed < 0.0 ? targetFc
                        : rxFaCutoffSmoothed + (targetFc - rxFaCutoffSmoothed) * cutoffAlpha;
                rxFaOn = configureRemixFilter(
                        rxFilterA,
                        rxFaCutoffSmoothed,
                        eval("remixfx_filter_a_resonance", songSec, 0.0),
                        eval("remixfx_filter_a_type", songSec, 0.0));
            } else {
                rxFaCutoffSmoothed = -1.0;
            }
            rxFbOn = eval("remixfx_filter_b_on", songSec, 0.0) >= 0.5;
            if (rxFbOn) {
                double targetFc = eval("remixfx_filter_b_cutoff", songSec, 1000.0);
                rxFbCutoffSmoothed = rxFbCutoffSmoothed < 0.0 ? targetFc
                        : rxFbCutoffSmoothed + (targetFc - rxFbCutoffSmoothed) * cutoffAlpha;
                rxFbOn = configureRemixFilter(
                        rxFilterB,
                        rxFbCutoffSmoothed,
                        eval("remixfx_filter_b_resonance", songSec, 0.0),
                        eval("remixfx_filter_b_type", songSec, 0.0));
            } else {
                rxFbCutoffSmoothed = -1.0;
            }
            double rxRepMix = clamp(eval("remixfx_repeater_mix", songSec, 1.0), 0.0, 1.0);
            double mixAngle = rxRepMix * (Math.PI / 2.0);
            rxRepDry = rxRepMix == 1.0 ? 0f : (float) Math.cos(mixAngle);
            rxRepWet = (float) Math.sin(mixAngle);

            rxGateOn = eval("remixfx_gater_on", songSec, 0.0) >= 0.5;
            rxGateRate = (int) clamp(eval("remixfx_gater_rate", songSec, 1.0), 0, LFO_BEATS.length - 1);
            double pw = clamp(eval("remixfx_gater_pw", songSec, 0.5), 0.0, 1.0);
            gateLower = 0.8 - 1.8 * pw;
            gateUpper = 1.0 - 1.8 * pw;
            rxGateDepth = (float) clamp(eval("remixfx_gater_depth", songSec, 1.0), 0.0, 1.0);
            double noiseLevel = clamp(eval("remixfx_gater_noise_level", songSec, 0.5), 0.0, 1.0);
            rxGateNoiseCut = (float) clamp(eval("remixfx_gater_noise_cutoff", songSec, 0.5), 0.0, 1.0);
            // C27-18: gater noise gain depends on noiseLevel alone (cutoff only controls LP filter).
            gateNoiseGain = noiseLevel <= 0.0 ? 0f : (float) Math.pow(10.0, 3.0 * (noiseLevel - 1.0));

            rxFlangeOn = eval("remixfx_flanger_on", songSec, 0.0) >= 0.5;
            rxFlangeRate = (int) clamp(eval("remixfx_flanger_rate", songSec, 1.0), 0, LFO_BEATS.length - 1);
            rxFlangeMix = (float) clamp(eval("remixfx_flanger_mix", songSec, 1.0), 0.0, 1.0);
            rxFlangeFb = (float) clamp(eval("remixfx_flanger_feedback", songSec, 0.0), -0.85, 0.85);
            rxFlangeDepth = (float) clamp(eval("remixfx_flanger_depth", songSec, 0.0), 0.0, 1.0);
            rxFlangeCenter = (float) clamp(eval("remixfx_flanger_center", songSec, 0.0), 0.0, 1.0);

            rxDelayOn = eval("remixfx_delay_on", songSec, 0.0) >= 0.5;
            rxDelayRate = (int) clamp(eval("remixfx_delay_rate", songSec, 10.0), 0, TAPE_DELAY_DIVISORS.length - 1);
            rxDelayFb = (float) clamp(eval("remixfx_delay_feedback", songSec, 0.0), 0.0, 0.90);
            rxDelayLevel = (float) clamp(eval("remixfx_delay_level", songSec, 0.0), 0.0, 1.0);

            rxRevOn = eval("remixfx_reverb_on", songSec, 0.0) >= 0.5;
            rxRevTime = (float) clamp(eval("remixfx_reverb_time", songSec, 1.0), 0.2, 20.0);
            rxRevSend = (float) clamp(eval("remixfx_reverb_send", songSec, 0.0), 0.0, 1.0);
            rxRevDry = (float) clamp(eval("remixfx_reverb_dry", songSec, 1.0), 0.0, 1.0);
            rxRevWet = (float) clamp(eval("remixfx_reverb_wet", songSec, 1.0), 0.0, 1.0);
        }
        double beatFrames = 60.0 * sampleRate / rxBpm;

        // Configure wet/dry send-return parameters (linearly ramped per-sample across the subblock)
        float sendGain = hasWetBranch ? (float) eval("send_mixer_gain", firstSongSec, 1.0) : 1.0f;
        float sendGainStep = hasWetBranch
                ? ((float) eval("send_mixer_gain", endSongSec, 1.0) - sendGain) * invFrames : 0.0f;
        float dryGain = hasDryMixer ? (float) eval("fx_mixer_dry", firstSongSec, 1.0) : 1.0f;
        float dryGainStep = hasDryMixer
                ? ((float) eval("fx_mixer_dry", endSongSec, 1.0) - dryGain) * invFrames : 0.0f;
        float wetGain = hasWetBranch ? (float) eval("fx_mixer_wet", firstSongSec, 0.0) : 0.0f;
        float wetGainStep = hasWetBranch
                ? ((float) eval("fx_mixer_wet", endSongSec, 0.0) - wetGain) * invFrames : 0.0f;
        boolean hp2Active = false;
        boolean lp2Active = false;
        if (hasWetBranch) {
            double hp2Fc = eval("fx_hp_cutoff_frequency", songSec, 10.0);
            if (Double.isFinite(hp2Fc) && hp2Fc > 10.0 && hp2Fc < sampleRate * 0.4995) {
                hp2.configure(true, hp2Fc, resonanceQ(eval("fx_hp_resonance", songSec, 0.0)), sampleRate);
                hp2Active = true;
            }
            double lp2Fc = eval("fx_lp_cutoff_frequency", songSec, 22000.0);
            if (Double.isFinite(lp2Fc) && lp2Fc > 0.0 && lp2Fc < sampleRate * 0.4995) {
                lp2.configure(false, lp2Fc, resonanceQ(eval("fx_lp_resonance", songSec, 0.0)), sampleRate);
                lp2Active = true;
            }
        }

        float auxDelayTargetSec = 0.5f;
        float auxDelayFb = 0.35f;
        float auxDelayLpAlpha = 0.3f;
        float auxDelayMix = 1.0f;
        if (hasAuxDelay) {
            auxDelayTargetSec = (float) clamp(eval("fx_delay_delay_time", songSec, 1.0), 0.01, 2.2);
            auxDelayFb = (float) clamp(eval("fx_delay_feedback", songSec, 50.0) / 100.0, 0.0, 0.92);
            double lpHz = clamp(eval("fx_delay_lp_cutoff_frequency", songSec, 2500.0), 100.0, sampleRate * 0.45);
            auxDelayLpAlpha = (float) (1.0 - Math.exp(-TWO_PI * lpHz / sampleRate));
            auxDelayMix = (float) clamp(eval("fx_delay_dry_wet", songSec, 0.0) / 100.0, 0.0, 1.0);
            if (auxDelayTimeSmoothed < 0f) auxDelayTimeSmoothed = auxDelayTargetSec;
        }
        if (hasAuxReverb && auxReverb != null) {
            float minDelay = (float) clamp(eval("fx_reverb_min_delay_time", songSec, 0.008), 0.0001, 1.0);
            float maxDelay = (float) clamp(eval("fx_reverb_max_delay_time", songSec, 0.05), minDelay + 0.001, 1.0);
            boolean randomize = eval("fx_reverb_randomize_reflections", songSec, 1.0) >= 0.5;
            auxReverb.configureDelayLines(minDelay, maxDelay, randomize);
            double hfDecay = clamp(eval("fx_reverb_high_frequency_decay_time", songSec, 0.5), 0.1, 20.0);
            double lfDecay = clamp(eval("fx_reverb_low_frequency_decay_time", songSec, 1.0), 0.1, 20.0);
            float auxRevWetPct = (float) clamp(eval("fx_reverb_dry_wet", songSec, 0.0), 0.0, 100.0);
            float auxRevGainDb = (float) clamp(eval("fx_reverb_gain", songSec, 0.0), -24.0, 24.0);
            auxReverb.setParams((float) lfDecay, (float) hfDecay, auxRevWetPct, auxRevGainDb);
        }

        double gaterInc = TWO_PI / (lfoPeriodBeats(rxGateRate) * beatFrames);
        double flangerInc = TWO_PI / (lfoPeriodBeats(rxFlangeRate) * beatFrames);
        int rxDelaySamples = rxDelayBufL != null
                ? Math.max(1, Math.min(rxDelayBufL.length - 1, (int) Math.round(tapeDelayBeats(rxDelayRate) * beatFrames)))
                : 1;
        if (rxRevOn && rxReverb != null) {
            rxReverb.setParams(rxRevTime, rxRevTime * 0.7f, 100.0f, 0.0f);
        }

        boolean hasRepeater = !repeaterControls.isEmpty();
        boolean q1Active = rxFaOn || rxFbOn || rxGateOn
                || (rxFlangeOn && rxFlangeMix > 0.001f && flangerBufL != null)
                || (rxDelayOn && rxDelayLevel > 0.001f && rxDelayBufL != null);
        if (rxRevOn && !rxRevWasOn) {
            rxRevPostQ1 = q1Active;
        }
        rxRevWasOn = rxRevOn;

        float rxDelayLpAlpha = (float) (1.0 - Math.exp(-TWO_PI * Math.min(8000.0, sampleRate * 0.45) / sampleRate));
        // C27-11 / C27-15: ~8.7ms repeater smoother and 10ms Filter A/B & FreezeReverb activation crossfade.
        float repSmoothAlpha = (float) (1.0 - Math.exp(-1.0 / Math.max(1.0, sampleRate * 0.0087)));
        float fxFadeAlpha = (float) (1.0 - Math.exp(-1.0 / Math.max(1.0, sampleRate * 0.010)));
        for (int i = 0; i < frames; i++) {
            float l = pcm[base + i * 2] * playerGain;
            float r = pcm[base + i * 2 + 1] * playerGain;

            // 1. AURemixFX (26B131 CLiveRemixer::OnProcess: Q0 PRE -> Q1 Active FX -> Q2 POST)
            if (hasRemixFx) {
                double frameSongSec = firstSongSec + i * songPerFrame;
                boolean positive = frameSongSec >= lfoSyncStartSec
                        && TahoeStyleCatalog27.evaluateParameter(lfoSyncRamps,
                                "remixfx_lfo_phase_sync", frameSongSec, 0.0) > 0.0;
                if (positive && !lfoSyncPositive) {
                    gaterPhase = flangerPhase = 0.0;
                }
                lfoSyncPositive = positive;
                if (hasRepeater) {
                    boolean wasRepActive = repActive;
                    updateRepeater(frameSongSec, rxBpm);
                    if (repActive && !wasRepActive) {
                        repPostQ1 = q1Active;
                    }
                }
                // Q0 (PRE): Repeater / FreezeReverb when activated with Q1 empty
                if (hasRepeater && !repPostQ1) {
                    float[] repOut = processRepeaterSample(l, r, rxRepDry, rxRepWet, repSmoothAlpha);
                    l = repOut[0];
                    r = repOut[1];
                }
                if (rxRevOn && !rxRevPostQ1 && rxReverb != null) {
                    rxRevMixSmoothed += (1.0f - rxRevMixSmoothed) * fxFadeAlpha;
                    rxReverb.processSample(l * rxRevSend, r * rxRevSend);
                    float revL = rxReverbEq.processL(rxReverb.outL);
                    float revR = rxReverbEq.processR(rxReverb.outR);
                    float wetMix = rxRevWet * rxRevMixSmoothed;
                    l = l * rxRevDry + revL * wetMix;
                    r = r * rxRevDry + revR * wetMix;
                } else if (!rxRevOn && rxRevMixSmoothed > 0f) {
                    rxRevMixSmoothed = Math.max(0f, rxRevMixSmoothed - fxFadeAlpha);
                }
                // Q1 (Active FX)
                rxFaMixSmoothed += ((rxFaOn ? 1.0f : 0.0f) - rxFaMixSmoothed) * fxFadeAlpha;
                if (rxFaMixSmoothed > 1e-5f) {
                    float fl = rxFilterA.processL(l);
                    float fr = rxFilterA.processR(r);
                    l = l + (fl - l) * rxFaMixSmoothed;
                    r = r + (fr - r) * rxFaMixSmoothed;
                } else {
                    rxFaMixSmoothed = 0f;
                }
                rxFbMixSmoothed += ((rxFbOn ? 1.0f : 0.0f) - rxFbMixSmoothed) * fxFadeAlpha;
                if (rxFbMixSmoothed > 1e-5f) {
                    float fl = rxFilterB.processL(l);
                    float fr = rxFilterB.processR(r);
                    l = l + (fl - l) * rxFbMixSmoothed;
                    r = r + (fr - r) * rxFbMixSmoothed;
                } else {
                    rxFbMixSmoothed = 0f;
                }
                // Gater
                if (rxGateOn) {
                    double waveform = Math.sin(gaterPhase);
                    float open = (float) clamp((waveform - gateLower) / (gateUpper - gateLower), 0.0, 1.0);
                    float gain = 1.0f - rxGateDepth * (1.0f - open);
                    l *= gain;
                    r *= gain;
                    if (gateNoiseGain > 0f) {
                        float nl = nextNoise();
                        float nr = nextNoise();
                        noiseLpL += (nl - noiseLpL) * rxGateNoiseCut;
                        noiseLpR += (nr - noiseLpR) * rxGateNoiseCut;
                        l += noiseLpL * gateNoiseGain * gain;
                        r += noiseLpR * gateNoiseGain * gain;
                    }
                }
                // Flanger
                if (rxFlangeOn && rxFlangeMix > 0.001f && flangerBufL != null) {
                    float lfo = (float) (0.5 + 0.5 * Math.sin(flangerPhase));
                    float baseMs = 0.6f + rxFlangeCenter * 4.5f;
                    float delaySamples = (baseMs + (lfo - 0.5f) * rxFlangeDepth * 3.5f) * 0.001f * sampleRate;
                    delaySamples = (float) clamp(delaySamples, 1.0, flangerBufL.length - 3);
                    float fl = readFrac(flangerBufL, flangerWrite, delaySamples);
                    float fr = readFrac(flangerBufR, flangerWrite, delaySamples);
                    flangerBufL[flangerWrite] = clampAudio(l + fl * rxFlangeFb);
                    flangerBufR[flangerWrite] = clampAudio(r + fr * rxFlangeFb);
                    flangerWrite++;
                    if (flangerWrite >= flangerBufL.length) flangerWrite = 0;
                    l = l * (1.0f - rxFlangeMix) + fl * rxFlangeMix;
                    r = r * (1.0f - rxFlangeMix) + fr * rxFlangeMix;
                }
                gaterPhase += gaterInc;
                if (gaterPhase >= TWO_PI) gaterPhase -= TWO_PI;
                flangerPhase += flangerInc;
                if (flangerPhase >= TWO_PI) flangerPhase -= TWO_PI;
                // Remix Delay (26B131 TapeDelay 0x2ad62c3b8: 8 kHz 1-pole LP damping, sqrt(2) wet scaling)
                if (rxDelayOn && rxDelayLevel > 0.001f && rxDelayBufL != null) {
                    int rIdx = (rxDelayWrite - rxDelaySamples + rxDelayBufL.length) % rxDelayBufL.length;
                    float dl = rxDelayBufL[rIdx];
                    float dr = rxDelayBufR[rIdx];
                    rxDelayLpL += (dl - rxDelayLpL) * rxDelayLpAlpha;
                    rxDelayLpR += (dr - rxDelayLpR) * rxDelayLpAlpha;
                    rxDelayBufL[rxDelayWrite] = clampAudio(l + rxDelayLpL * rxDelayFb);
                    rxDelayBufR[rxDelayWrite] = clampAudio(r + rxDelayLpR * rxDelayFb);
                    rxDelayWrite++;
                    if (rxDelayWrite >= rxDelayBufL.length) rxDelayWrite = 0;
                    float delayGain = rxDelayLevel * 1.4142135f;
                    l = clampAudio(l + dl * delayGain);
                    r = clampAudio(r + dr * delayGain);
                }
                // Q2 (POST): Repeater / FreezeReverb when activated with Q1 non-empty
                if (hasRepeater && repPostQ1) {
                    float[] repOut = processRepeaterSample(l, r, rxRepDry, rxRepWet, repSmoothAlpha);
                    l = repOut[0];
                    r = repOut[1];
                }
                if (rxRevOn && rxRevPostQ1 && rxReverb != null) {
                    rxRevMixSmoothed += (1.0f - rxRevMixSmoothed) * fxFadeAlpha;
                    rxReverb.processSample(l * rxRevSend, r * rxRevSend);
                    float revL = rxReverbEq.processL(rxReverb.outL);
                    float revR = rxReverbEq.processR(rxReverb.outR);
                    float wetMix = rxRevWet * rxRevMixSmoothed;
                    l = l * rxRevDry + revL * wetMix;
                    r = r * rxRevDry + revR * wetMix;
                }
            }

            // 2. Main lane filters
            if (hasPeakEq) {
                l = peakEq.processL(l);
                r = peakEq.processR(r);
            }
            if (hpActive) {
                l = hp1.processL(l);
                r = hp1.processR(r);
            } else if (hasHp) {
                hp1.trackBypass(l, r);
            }
            if (lpActive) {
                l = lp1.processL(l);
                r = lp1.processR(r);
            } else if (hasLp) {
                lp1.trackBypass(l, r);
            }

            // 3. Split the main lane into Gain3 and the send-return branch.
            if (hasWetBranch) {
                float wetL = l * sendGain;
                float wetR = r * sendGain;

                if (hasAuxDelay && auxDelayL != null) {
                    auxDelayTimeSmoothed += (auxDelayTargetSec - auxDelayTimeSmoothed) * 0.002f;
                    float dSamples = (float) clamp(auxDelayTimeSmoothed * sampleRate, 1.0, auxDelayL.length - 3);
                    float dl = readFrac(auxDelayL, auxDelayWrite, dSamples);
                    float dr = readFrac(auxDelayR, auxDelayWrite, dSamples);
                    auxDelayLpL += (dl - auxDelayLpL) * auxDelayLpAlpha;
                    auxDelayLpR += (dr - auxDelayLpR) * auxDelayLpAlpha;
                    auxDelayL[auxDelayWrite] = clampAudio(wetL + auxDelayLpL * auxDelayFb);
                    auxDelayR[auxDelayWrite] = clampAudio(wetR + auxDelayLpR * auxDelayFb);
                    auxDelayWrite++;
                    if (auxDelayWrite >= auxDelayL.length) auxDelayWrite = 0;
                    // D7-06: LP damping applies in the feedback path; wet mix reads the raw delay tap.
                    wetL = wetL * (1.0f - auxDelayMix) + dl * auxDelayMix;
                    wetR = wetR * (1.0f - auxDelayMix) + dr * auxDelayMix;
                }

                if (hasAuxReverb && auxReverb != null) {
                    auxReverb.processSample(wetL, wetR);
                    wetL = auxReverb.outL;
                    wetR = auxReverb.outR;
                }

                if (hp2Active) {
                    wetL = hp2.processL(wetL);
                    wetR = hp2.processR(wetR);
                }
                if (lp2Active) {
                    wetL = lp2.processL(wetL);
                    wetR = lp2.processR(wetR);
                }
                l = l * dryGain + wetL * wetGain;
                r = r * dryGain + wetR * wetGain;
            } else {
                l *= dryGain;
                r *= dryGain;
            }

            // 4. Receive Mixer out_gain
            pcm[base + i * 2] = l * outGain;
            pcm[base + i * 2 + 1] = r * outGain;
            playerGain += playerGainStep;
            sendGain += sendGainStep;
            dryGain += dryGainStep;
            wetGain += wetGainStep;
            outGain += outGainStep;
        }
    }

    private final float[] repScratch = new float[2];

    private double computeCapturedScale() {
        double denom = Math.max(repCapturePhase, (double) repLoopLen);
        if (denom <= 0.0) return 1.0;
        double scale = repCapturePos / denom;
        return Math.abs(scale - 1.0) <= 1e-12 ? 1.0 : scale;
    }

    private static float readLinear(float[] buf, double pos, int validLen) {
        if (validLen <= 0) return 0f;
        if (validLen == 1) return buf[0];
        double clamped = Math.max(0.0, Math.min(pos, (double) validLen));
        int i0 = Math.min((int) clamped, validLen - 1);
        float frac = (float) Math.max(0.0, Math.min(1.0, clamped - i0));
        if (frac == 0f) return buf[i0];
        int i1 = (i0 + 1 < validLen) ? i0 + 1 : 0;
        return buf[i0] + (buf[i1] - buf[i0]) * frac;
    }

    private float[] processRepeaterSample(float l, float r, float rxRepDry, float rxRepWet, float repSmoothAlpha) {
        float targetDry = repActive ? rxRepDry : 1.0f;
        float targetWet = repActive ? rxRepWet : 0.0f;
        repDrySmoothed += repSmoothAlpha * (targetDry - repDrySmoothed + 1e-10f);
        repWetSmoothed += repSmoothAlpha * (targetWet - repWetSmoothed + 1e-10f);
        if (Math.abs(targetDry - repDrySmoothed) < 1e-5f) repDrySmoothed = targetDry;
        if (Math.abs(targetWet - repWetSmoothed) < 1e-5f) repWetSmoothed = targetWet;
        if (repCapturing) {
            if (repCapturePos < repBufL.length) {
                repBufL[repCapturePos] = l;
                repBufR[repCapturePos] = r;
                repCapturePos++;
            }
            double step = repCurrentBpm == repCaptureBpm ? 1.0 : repCurrentBpm / repCaptureBpm;
            repCapturePhase += step;
            if (repCapturePhase >= repLoopLen || repCapturePos >= repBufL.length) {
                repCapturedScale = computeCapturedScale();
                repCapturing = false;
                if (repCapturePhase >= repLoopLen) {
                    repLoopPhase = (repCurrentBpm == repCaptureBpm && repCapturePhase == repLoopLen)
                            ? 0.0
                            : (repCapturePhase - repLoopLen) % repLoopLen;
                } else {
                    repLoopPhase = 0.0;
                }
            }
        } else if (repActive) {
            // 2ms raised-cosine splice against the corresponding head sample of the loop.
            int xfadeSamples = Math.min(repLoopLen / 4, (int) (sampleRate * 0.002));
            boolean exactInt = repCapturedScale == 1.0 && repCurrentBpm == repCaptureBpm
                    && repLoopPhase == (int) repLoopPhase;
            float rl;
            float rr;
            if (exactInt) {
                int loopPos = ((int) repLoopPhase) % repLoopLen;
                rl = repBufL[loopPos];
                rr = repBufR[loopPos];
                int remain = repLoopLen - loopPos;
                if (remain < xfadeSamples && xfadeSamples > 0) {
                    int headIdx = Math.min(repLoopLen - 1, xfadeSamples - remain);
                    float w = (float) (0.5 - 0.5 * Math.cos(Math.PI * remain / xfadeSamples));
                    rl = rl * w + repBufL[headIdx] * (1.0f - w);
                    rr = rr * w + repBufR[headIdx] * (1.0f - w);
                }
                loopPos++;
                if (loopPos >= repLoopLen) loopPos = 0;
                repLoopPhase = loopPos;
            } else {
                int validLen = Math.min(repCapturePos, repBufL.length);
                double readPos = repLoopPhase * repCapturedScale;
                rl = readLinear(repBufL, readPos, validLen);
                rr = readLinear(repBufR, readPos, validLen);
                double remain = repLoopLen - repLoopPhase;
                if (xfadeSamples > 0 && remain < xfadeSamples) {
                    double headPhase = xfadeSamples - remain;
                    float w = (float) (0.5 - 0.5 * Math.cos(Math.PI * remain / xfadeSamples));
                    double headPos = headPhase * repCapturedScale;
                    rl = rl * w + readLinear(repBufL, headPos, validLen) * (1.0f - w);
                    rr = rr * w + readLinear(repBufR, headPos, validLen) * (1.0f - w);
                }
                double step = repCurrentBpm == repCaptureBpm ? 1.0 : repCurrentBpm / repCaptureBpm;
                repLoopPhase += step;
                if (repLoopPhase >= repLoopLen) {
                    repLoopPhase %= repLoopLen;
                }
            }
            l = l * repDrySmoothed + rl * repWetSmoothed;
            r = r * repDrySmoothed + rr * repWetSmoothed;
        }
        repScratch[0] = l;
        repScratch[1] = r;
        return repScratch;
    }

    private void updateRepeater(double songSec, double rxBpm) {
        if (repBufL == null) {
            repActive = false;
            repCapturing = false;
            return;
        }
        double enabled = TahoeStyleCatalog27.evaluateParameter(repeaterControls, "remixfx_repeater_on", songSec, 0.0);
        if (!(enabled > 0.0)) {
            repActive = false;
            repCapturing = false;
            return;
        }

        double bpm = Double.isFinite(rxBpm) ? clamp(rxBpm, MIN_REMIX_BPM, 260.0) : MIN_REMIX_BPM;
        repCurrentBpm = bpm;

        double rate = TahoeStyleCatalog27.evaluateParameter(repeaterControls, "remixfx_repeater_rate", songSec, 1.0);
        int clampedRate = (int) clamp(rate, 0, REPEATER_BEATS.length - 1);
        if (repActive && clampedRate == repLastRate) return;

        if (!repActive) {
            repCaptureBpm = bpm;
        }
        double captureBeatFrames = 60.0 * sampleRate / repCaptureBpm;
        int newLoop = (int) Math.max(1, Math.round(REPEATER_BEATS[clampedRate] * captureBeatFrames));
        if (newLoop > repBufL.length) {
            repBufL = Arrays.copyOf(repBufL, newLoop);
            repBufR = Arrays.copyOf(repBufR, newLoop);
        }
        repLoopLen = Math.min(newLoop, repBufL.length);
        boolean wasCapturing = repCapturing;
        if (!repActive) {
            repCapturePos = 0;
            repCapturePhase = 0.0;
            repCapturedScale = 1.0;
            repLoopPhase = 0.0;
        } else {
            repLoopPhase %= repLoopLen;
            if (wasCapturing && repCapturePhase >= repLoopLen) repLoopPhase = 0.0;
        }
        // A longer loop can finish capturing past the existing phrase prefix.
        repCapturing = repCapturePhase < repLoopLen && repCapturePos < repBufL.length;
        if (wasCapturing && !repCapturing) {
            repCapturedScale = computeCapturedScale();
        }
        repActive = true;
        repLastRate = clampedRate;
    }

    private double eval(String paramId, double songSec, double fallback) {
        return TahoeStyleCatalog27.evaluateParameter(ramps, paramId, songSec, fallback);
    }

    private static double computeMinRemixBpm(List<TahoeStyleCatalog27.ResolvedRamp> ramps) {
        double minBpm = Double.POSITIVE_INFINITY;
        for (var r : ramps) {
            if ("remixfx_beats_per_minute".equals(r.parameterId()) || "bpm".equals(r.parameterId())) {
                if (Double.isFinite(r.startValue()) && r.startValue() > 0.0) {
                    minBpm = Math.min(minBpm, r.startValue());
                }
                if (Double.isFinite(r.endValue()) && r.endValue() > 0.0) {
                    minBpm = Math.min(minBpm, r.endValue());
                }
            }
        }
        if (!Double.isFinite(minBpm)) minBpm = 60.0;
        return Math.max(MIN_REMIX_BPM, Math.min(300.0, minBpm));
    }

    private static double computeMaxRepeaterBeats(List<TahoeStyleCatalog27.ResolvedRamp> controls) {
        double maxBeats = 1.0;
        for (var r : controls) {
            if ("remixfx_repeater_rate".equals(r.parameterId())) {
                int lo = Math.max(0, Math.min(REPEATER_BEATS.length - 1,
                        (int) Math.floor(Math.min(r.startValue(), r.endValue()))));
                maxBeats = Math.max(maxBeats, REPEATER_BEATS[lo]);
            }
        }
        return maxBeats;
    }

    private boolean hasInstruction(String name) {
        for (var r : ramps) {
            if (name.equals(r.instructionName())) return true;
        }
        return false;
    }

    private boolean hasParam(String paramId) {
        for (var r : ramps) {
            if (paramId.equals(r.parameterId())) return true;
        }
        return false;
    }

    private float nextNoise() {
        int x = noiseSeed;
        x ^= (x << 13);
        x ^= (x >>> 17);
        x ^= (x << 5);
        noiseSeed = x;
        return (x >> 8) * (1.0f / 8388608.0f);
    }

    private static float readFrac(float[] buf, int writePos, float delaySamples) {
        int len = buf.length;
        float pos = writePos - delaySamples;
        while (pos < 0f) pos += len;
        int i0 = ((int) pos) % len;
        int i1 = (i0 + 1) % len;
        float frac = pos - (int) pos;
        return buf[i0] + (buf[i1] - buf[i0]) * frac;
    }

    static double lfoPeriodBeats(int index) {
        return LFO_BEATS[index];
    }

    static double tapeDelayBeats(int index) {
        return 4.0 / TAPE_DELAY_DIVISORS[index];
    }

    /** 26B131 AURemixFX Filter A/B (0x2ad623e70–0x2ad623f44): type 0=LP, 1=HP, 2=combined DJ LP/HP. */
    private boolean configureRemixFilter(Biquad filter, double fc, double resonance, double rawType) {
        int type = (int) clamp(rawType, 0.0, 2.0);
        double res = clamp(resonance, 0.0, 0.95);
        double norm = fc < 20.0 ? 0.0 : Math.log10(Math.min(fc, 20000.0) / 20.0) / 3.0;
        boolean isHp;
        double effFc;
        if (type == 2) {
            if (norm < 0.5) {
                isHp = false;
                effFc = 20.0 * Math.pow(10.0, 3.0 * (2.0 * norm));
            } else {
                isHp = true;
                effFc = 20.0 * Math.pow(10.0, 3.0 * (2.0 * norm - 1.0));
            }
        } else {
            isHp = (type == 1);
            effFc = fc;
        }
        if ((!isHp && effFc < 19500.0) || (isHp && effFc > 22.0)) {
            filter.configure(isHp, effFc, 0.70710678 / (1.0 - 0.82 * res), sampleRate);
            return true;
        }
        return false;
    }

    private static double resonanceQ(double resonanceDb) {
        return Math.pow(10.0, clamp(resonanceDb, -20.0, 24.0) * 0.05);
    }

    private static float clampAudio(float v) {
        if (!Float.isFinite(v)) return 0f;
        return Math.max(-4.0f, Math.min(4.0f, v));
    }

    private static double clamp(double v, double lo, double hi) {
        if (!Double.isFinite(v)) return lo;
        return Math.max(lo, Math.min(hi, v));
    }

    double lastLpHz() { return lastLpHz; }
    double lastHpHz() { return lastHpHz; }

    /**
     * 26B131 {@code AURemixExtensionDSPKernel} ({@code 0x2ad651888}) &
     * {@code CStereoToMultiChannelBasicFX} ({@code 0x2ad625dd0}) multichannel wrapper:
     * <ul>
     *   <li>{@code channels == 2}: zero-copy delegation to a single {@link TahoeDsp27}.</li>
     *   <li>{@code channels == 12 (7.1.4)} or other multichannel: pairs symmetric stereo
     *       channels + mono unpaired channels (Center, LFE) with synchronized parameter/beat clocks.</li>
     * </ul>
     */
    static final class MultiChannel {
        private final int channels;
        private final int[][] groups;
        private final TahoeDsp27[] instances;
        private float[] scratch;

        MultiChannel(int sampleRate, int channels, List<TahoeStyleCatalog27.ResolvedRamp> ramps) {
            this.channels = channels;
            this.groups = TahoeSpatialTiming.channelGroups(channels);
            this.instances = new TahoeDsp27[groups.length];
            for (int g = 0; g < groups.length; g++) {
                this.instances[g] = new TahoeDsp27(sampleRate, ramps, g == 0);
                if (g > 0) {
                    this.instances[g].setNoiseSeed(0x13579BDF ^ (g * 0x9E3779B9));
                }
            }
        }

        void reset() {
            for (var inst : instances) inst.reset();
        }

        void processInterleaved(float[] pcm, int offset, int frames, double startSongSec, double rateScale) {
            if (pcm == null || frames <= 0) return;
            if (channels == 2) {
                instances[0].processStereo(pcm, offset, frames, startSongSec, rateScale);
                return;
            }
            int needed = frames * 2;
            if (scratch == null || scratch.length < needed) {
                scratch = new float[needed];
            }
            for (int g = 0; g < groups.length; g++) {
                int chA = groups[g][0];
                int chB = groups[g][1];
                if (chB >= 0) {
                    for (int f = 0; f < frames; f++) {
                        scratch[f * 2] = pcm[offset + f * channels + chA];
                        scratch[f * 2 + 1] = pcm[offset + f * channels + chB];
                    }
                    instances[g].processStereo(scratch, 0, frames, startSongSec, rateScale);
                    for (int f = 0; f < frames; f++) {
                        pcm[offset + f * channels + chA] = scratch[f * 2];
                        pcm[offset + f * channels + chB] = scratch[f * 2 + 1];
                    }
                } else {
                    for (int f = 0; f < frames; f++) {
                        float s = pcm[offset + f * channels + chA];
                        scratch[f * 2] = s;
                        scratch[f * 2 + 1] = s;
                    }
                    instances[g].processStereo(scratch, 0, frames, startSongSec, rateScale);
                    for (int f = 0; f < frames; f++) {
                        pcm[offset + f * channels + chA] = scratch[f * 2];
                    }
                }
            }
        }

        double lastLpHz() { return instances[0].lastLpHz(); }
        double lastHpHz() { return instances[0].lastHpHz(); }
    }

    /** Direct Form I biquad matching Apple CoreAudio AULowpass1/AUHipass1 (0x195DC)
     *  for click-free time-varying cutoff sweeps. */
    private static final class Biquad {
        private static final double MAX_ANGLE = 3.1101767270538954;
        private double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
        private double x1L = 0, x2L = 0, y1L = 0, y2L = 0;
        private double x1R = 0, x2R = 0, y1R = 0, y2R = 0;

        void reset() {
            x1L = x2L = y1L = y2L = 0;
            x1R = x2R = y1R = y2R = 0;
        }

        void configure(boolean highPass, double cutoffHz, double q, int sr) {
            double omega = filterAngle(cutoffHz, sr);
            double safeQ = Math.max(0.25, Math.min(16.0, q));
            double cosW0 = Math.cos(omega);
            double alpha = Math.sin(omega) / (2.0 * safeQ);
            double invA0 = 1.0 / (1.0 + alpha);
            double num = (highPass ? (1.0 + cosW0) : (1.0 - cosW0)) * 0.5;
            b0 = num * invA0;
            b1 = (highPass ? -2.0 : 2.0) * num * invA0;
            b2 = num * invA0;
            a1 = (-2.0 * cosW0) * invA0;
            a2 = (1.0 - alpha) * invA0;
        }

        void configureFirstOrderHighPass(double cutoffHz, int sr) {
            double omega = filterAngle(cutoffHz, sr);
            double k = Math.tan(omega * 0.5);
            double inv = 1.0 / (1.0 + k);
            b0 = inv;
            b1 = -inv;
            b2 = 0.0;
            a1 = (k - 1.0) * inv;
            a2 = 0.0;
        }

        void configurePeak(double cutoffHz, double gainDb, double bandwidthOctaves, int sr) {
            double omega = filterAngle(cutoffHz, sr);
            double sin = Math.sin(omega);
            double amplitude = Math.pow(10.0, gainDb / 40.0);
            double alpha = sin * Math.sinh(0.5 * Math.log(2.0) * bandwidthOctaves * omega / sin);
            double invA0 = 1.0 / (1.0 + alpha / amplitude);
            b0 = (1.0 + alpha * amplitude) * invA0;
            b1 = a1 = -2.0 * Math.cos(omega) * invA0;
            b2 = (1.0 - alpha * amplitude) * invA0;
            a2 = (1.0 - alpha / amplitude) * invA0;
        }

        void configurePeakQ(double cutoffHz, double gainDb, double q, int sr) {
            double omega = filterAngle(cutoffHz, sr);
            double amplitude = Math.pow(10.0, gainDb / 40.0);
            double alpha = Math.sin(omega) / (2.0 * Math.max(0.25, Math.min(16.0, q)));
            double invA0 = 1.0 / (1.0 + alpha / amplitude);
            b0 = (1.0 + alpha * amplitude) * invA0;
            b1 = a1 = -2.0 * Math.cos(omega) * invA0;
            b2 = (1.0 - alpha * amplitude) * invA0;
            a2 = (1.0 - alpha / amplitude) * invA0;
        }

        private static double filterAngle(double cutoffHz, int sr) {
            return Math.min(TWO_PI * Math.max(10.0, cutoffHz) / sr, MAX_ANGLE);
        }

        void trackBypass(float l, float r) {
            x2L = x1L;
            x1L = l;
            y2L = y1L;
            y1L = l;
            x2R = x1R;
            x1R = r;
            y2R = y1R;
            y1R = r;
        }

        float processL(float x) {
            double y = b0 * x + b1 * x1L + b2 * x2L - a1 * y1L - a2 * y2L;
            x2L = x1L;
            x1L = x;
            y2L = y1L;
            y1L = y;
            return (float) y;
        }

        float processR(float x) {
            double y = b0 * x + b1 * x1R + b2 * x2R - a1 * y1R - a2 * y2R;
            x2R = x1R;
            x1R = x;
            y2R = y1R;
            y1R = y;
            return (float) y;
        }
    }

    /** 16-line Hadamard FDN stereo reverb (1:1 port of reverb_stereo.c / AUReverb2). */
    private static final class AppleReverb2 {
        private final int sr;
        private final float[][] samples = new float[16][];
        private final int[] mask = new int[16];
        private final int[] readFrame = new int[16];
        private final int[] writeFrame = new int[16];
        private final int[] lengths = new int[16];
        private final float[] history = new float[16];
        private final float[] historyGain = new float[16];
        private final float[] ringGain = new float[16];
        private final double[] delaySeconds = new double[16];
        private final float[] lanes = new float[16];
        private float normalizedWetGain = 1.0f;
        private float wetGain = 1.0f;
        private float wetFraction = 0.0f;
        private float currentGain = 1.0f;
        private float previousGain = 0.0f;
        private float previousLeft = 0.0f;
        private float previousRight = 0.0f;
        private float lastLowDecay = Float.NaN;
        private float lastHighDecay = Float.NaN;
        private float lastMinDelay = Float.NaN;
        private float lastMaxDelay = Float.NaN;
        private boolean lastRandomize = true;
        float outL = 0f;
        float outR = 0f;

        AppleReverb2(int sr) {
            this.sr = sr;
            configureDelayLines(0.008f, 0.05f, true);
        }

        void configureDelayLines(float minimum, float maximum, boolean randomize) {
            if (minimum == lastMinDelay && maximum == lastMaxDelay && randomize == lastRandomize) return;
            lastMinDelay = minimum;
            lastMaxDelay = maximum;
            lastRandomize = randomize;
            lastLowDecay = Float.NaN;
            lastHighDecay = Float.NaN;
            int[] draws = new int[14];
            if (randomize) {
                int[] state = new int[31];
                state[0] = 1;
                for (int i = 1; i < 31; i++) {
                    int prev = state[i - 1];
                    if (prev == 0) prev = 123459876;
                    int val = (int) ((long) prev * 16807L % 2147483647L);
                    if (val < 0) val += 2147483647;
                    state[i] = val;
                }
                for (int i = 0; i < 310 + 14; i++) {
                    int front = (i + 3) % 31;
                    state[front] += state[i % 31];
                    if (i >= 310) draws[i - 310] = state[front] >>> 1;
                }
            }
            double spacing = Math.pow(maximum / minimum, 1.0 / 15.0);
            lengths[0] = nextPrime((int) (sr * (double) minimum + 0.5));
            lengths[15] = nextPrime((int) (sr * (double) maximum + 0.5));
            double seconds = minimum;
            for (int i = 1; i < 15; i++) {
                seconds *= spacing;
                double jitter = randomize ? ((double) draws[i - 1] / 2147483647.0 - 0.5) * 0.8 : 0.0;
                float adjusted = (float) (seconds * Math.pow(spacing, jitter));
                lengths[i] = nextPrime((int) (sr * (double) adjusted + 0.5));
            }
            for (int i = 1; i < 16; i++) {
                if (lengths[i] == lengths[i - 1]) lengths[i] = nextPrime(lengths[i] + 1);
            }
            for (int i = 0; i < 16; i++) {
                int cap = Integer.highestOneBit(lengths[i] - 1) << 1;
                if (cap < 2) cap = 2;
                samples[i] = new float[cap];
                mask[i] = cap - 1;
                delaySeconds[i] = (double) lengths[i] / sr;
            }
            reset();
        }

        void reset() {
            for (int i = 0; i < 16; i++) {
                Arrays.fill(samples[i], 0f);
                readFrame[i] = (-lengths[i]) & mask[i];
                writeFrame[i] = 0;
                history[i] = 0f;
            }
            previousLeft = 0f;
            previousRight = 0f;
            outL = 0f;
            outR = 0f;
        }

        void setParams(float lowDecay, float highDecay, float wetPercent, float gainDb) {
            if (lowDecay != lastLowDecay || highDecay != lastHighDecay) {
                lastLowDecay = lowDecay;
                lastHighDecay = highDecay;
                float shorter = Math.min(highDecay, lowDecay);
                double ratio = (double) (lowDecay / shorter);
                double damping = 1.0 - ratio * ratio;
                float total = 0f;
                for (int i = 0; i < 16; i++) {
                    double exponent = (delaySeconds[i] * -3.0) / (double) lowDecay;
                    double decay = Math.max(Math.pow(10.0, exponent), 0.0001);
                    double hg = Math.min(0.99, damping * (exponent * 0.575646273248512));
                    double rg = decay * (1.0 - hg);
                    historyGain[i] = (float) hg;
                    ringGain[i] = (float) (rg * 0.25);
                    total += ringGain[i];
                }
                normalizedWetGain = 1.0f / total;
                double shorterRatio = (double) (shorter / lowDecay);
                float projection = (float) ((1.0 - shorterRatio) / (shorterRatio + 1.0));
                currentGain = (float) (1.0 / (1.0 - (double) projection));
                previousGain = -(projection * currentGain);
            }
            wetGain = (float) Math.pow(10.0, gainDb * 0.05f) * normalizedWetGain;
            wetFraction = wetPercent * 0.01f;
        }

        void processSample(float dryL, float dryR) {
            for (int i = 0; i < 16; i++) {
                float read = samples[i][readFrame[i]++ & mask[i]];
                lanes[i] = read * ringGain[i] + historyGain[i] * history[i];
                history[i] = lanes[i];
            }
            for (int span = 1; span < 16; span <<= 1) {
                for (int group = 0; group < 16; group += span << 1) {
                    for (int i = group; i < group + span; i++) {
                        float a = lanes[i];
                        float b = lanes[i + span];
                        lanes[i] = a + b;
                        lanes[i + span] = a - b;
                    }
                }
            }
            float wetL = (lanes[1] * currentGain + previousGain * previousLeft) * wetGain;
            float wetR = (lanes[2] * currentGain + previousGain * previousRight) * wetGain;
            previousLeft = lanes[1];
            previousRight = lanes[2];
            outL = dryL + (wetL - dryL) * wetFraction;
            outR = dryR + (wetR - dryR) * wetFraction;
            float excitation = (dryL + dryR) * 0.5f;
            for (int i = 0; i < 16; i++) {
                samples[i][writeFrame[i]++ & mask[i]] = clampAudio(excitation + lanes[i]);
            }
        }

        private static int nextPrime(int frames) {
            if (frames <= 2) return 2;
            for (int c = frames | 1;; c += 2) {
                int d = 3;
                while (d <= c / d && c % d != 0) d += 2;
                if (d > c / d) return c;
            }
        }
    }
}
