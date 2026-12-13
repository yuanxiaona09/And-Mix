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
    private final List<TahoeStyleCatalog27.ResolvedRamp> repeaterControls;
    private float[] repBufL;
    private float[] repBufR;
    private boolean repCapturing = false;
    private int repCapturePos = 0;
    private boolean repActive = false;
    private int repLastRate = -1;
    private int repLoopLen = 1;
    private int repLoopPos = 0;
    private float repDrySmoothed = 1.0f;
    private float repWetSmoothed = 0.0f;

    private double gaterPhase = 0.0;
    private int noiseSeed = 0x13579BDF;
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

    private final SimpleFdnReverb rxReverb;

    TahoeDsp27(int sampleRate, List<TahoeStyleCatalog27.ResolvedRamp> ramps) {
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
            if (!repeaterControls.isEmpty()) {
                this.repBufL = new float[maxDelaySamples];
                this.repBufR = new float[maxDelaySamples];
            }
            int flangerCap = Math.max(256, (int) Math.ceil(this.sampleRate * 0.03));
            this.flangerBufL = new float[flangerCap];
            this.flangerBufR = new float[flangerCap];
            int tapeDelayCapacity = (int) Math.ceil(this.sampleRate * 240.0 / MIN_REMIX_BPM) + 1;
            this.rxDelayBufL = hasParam("remixfx_delay_on") ? new float[tapeDelayCapacity] : null;
            this.rxDelayBufR = rxDelayBufL != null ? new float[tapeDelayCapacity] : null;
            this.rxReverb = new SimpleFdnReverb(this.sampleRate);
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
            repCapturing = false;
            repCapturePos = 0;
            repActive = false;
            repLastRate = -1;
            repLoopLen = 1;
            repLoopPos = 0;
            repDrySmoothed = 1.0f;
            repWetSmoothed = 0.0f;
        }
        gaterPhase = 0.0;
        flangerPhase = 0.0;
        lfoSyncPositive = false;
        noiseSeed = 0x13579BDF;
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
            processSubBlock(pcm, offset + pos * 2, chunk, songSec, songPerFrame);
            pos += chunk;
        }
    }

    private void processSubBlock(float[] pcm, int base, int frames, double firstSongSec, double songPerFrame) {
        double songSec = firstSongSec + frames * 0.5 * songPerFrame;
        float playerGain = hasPlayerGain ? (float) eval("player_gain", songSec, 1.0) : 1.0f;
        float outGain = hasOutGain ? (float) eval("out_gain", songSec, 1.0) : 1.0f;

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
            rxBpm = clamp(eval("remixfx_beats_per_minute", songSec, 120.0), MIN_REMIX_BPM, 260.0);
            rxFaOn = eval("remixfx_filter_a_on", songSec, 0.0) >= 0.5;
            if (rxFaOn) {
                rxFaOn = configureRemixFilter(
                        rxFilterA,
                        eval("remixfx_filter_a_cutoff", songSec, 20000.0),
                        eval("remixfx_filter_a_resonance", songSec, 0.0),
                        eval("remixfx_filter_a_type", songSec, 0.0));
            }
            rxFbOn = eval("remixfx_filter_b_on", songSec, 0.0) >= 0.5;
            if (rxFbOn) {
                rxFbOn = configureRemixFilter(
                        rxFilterB,
                        eval("remixfx_filter_b_cutoff", songSec, 20000.0),
                        eval("remixfx_filter_b_resonance", songSec, 0.0),
                        eval("remixfx_filter_b_type", songSec, 0.0));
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
            double n = noiseLevel * rxGateNoiseCut;
            gateNoiseGain = n <= 0.0 ? 0f : (float) Math.pow(10.0, 3.0 * (n - 1.0));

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

        // Configure wet/dry send-return parameters
        float sendGain = hasWetBranch ? (float) eval("send_mixer_gain", songSec, 1.0) : 1.0f;
        float dryGain = hasDryMixer ? (float) eval("fx_mixer_dry", songSec, 1.0) : 1.0f;
        float wetGain = hasWetBranch ? (float) eval("fx_mixer_wet", songSec, 0.0) : 0.0f;
        if (hasWetBranch) {
            hp2.configure(true, eval("fx_hp_cutoff_frequency", songSec, 10.0),
                    resonanceQ(eval("fx_hp_resonance", songSec, 0.0)), sampleRate);
            lp2.configure(false, eval("fx_lp_cutoff_frequency", songSec, 22000.0),
                    resonanceQ(eval("fx_lp_resonance", songSec, 0.0)), sampleRate);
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
            double hfDecay = clamp(eval("fx_reverb_high_frequency_decay_time", songSec, 0.5), 0.1, 20.0);
            double lfDecay = clamp(eval("fx_reverb_low_frequency_decay_time", songSec, 1.0), 0.1, 20.0);
            float auxRevWetPct = (float) clamp(eval("fx_reverb_dry_wet", songSec, 0.0), 0.0, 100.0);
            float auxRevGainDb = (float) clamp(eval("fx_reverb_gain", songSec, 0.0), -24.0, 24.0);
            auxReverb.setParams((float) lfDecay, (float) hfDecay, auxRevWetPct, auxRevGainDb);
        }

        double gaterInc = TWO_PI / (lfoPeriodBeats(rxGateRate) * beatFrames);
        double flangerInc = TWO_PI / (lfoPeriodBeats(rxFlangeRate) * beatFrames);
        int rxDelaySamples = (int) Math.round(tapeDelayBeats(rxDelayRate) * beatFrames);
        if (rxRevOn && rxReverb != null) {
            rxReverb.setDecay(rxRevTime);
        }

        boolean hasRepeater = !repeaterControls.isEmpty();

        float rxDelayLpAlpha = (float) (1.0 - Math.exp(-TWO_PI * Math.min(8000.0, sampleRate * 0.45) / sampleRate));
        float repSmoothAlpha = (float) (1.0 - Math.exp(-1.0 / Math.max(1.0, sampleRate * 0.002)));
        for (int i = 0; i < frames; i++) {
            float l = pcm[base + i * 2] * playerGain;
            float r = pcm[base + i * 2 + 1] * playerGain;

            // 1. AURemixFX
            if (hasRemixFx) {
                double frameSongSec = firstSongSec + i * songPerFrame;
                boolean positive = frameSongSec >= lfoSyncStartSec
                        && TahoeStyleCatalog27.evaluateParameter(lfoSyncRamps,
                                "remixfx_lfo_phase_sync", frameSongSec, 0.0) > 0.0;
                if (positive && !lfoSyncPositive) {
                    gaterPhase = flangerPhase = 0.0;
                }
                lfoSyncPositive = positive;
                // Repeater capture + loop playback (26B131 CLiveRemixer Queue 0 Pre-FX, before Filter A/B)
                if (hasRepeater) {
                    updateRepeater(frameSongSec, beatFrames);
                    float targetDry = repActive ? rxRepDry : 1.0f;
                    float targetWet = repActive ? rxRepWet : 0.0f;
                    repDrySmoothed += repSmoothAlpha * (targetDry - repDrySmoothed + 1e-10f);
                    repWetSmoothed += repSmoothAlpha * (targetWet - repWetSmoothed + 1e-10f);
                    if (Math.abs(targetDry - repDrySmoothed) < 1e-5f) repDrySmoothed = targetDry;
                    if (Math.abs(targetWet - repWetSmoothed) < 1e-5f) repWetSmoothed = targetWet;
                    if (repCapturing) {
                        repBufL[repCapturePos] = l;
                        repBufR[repCapturePos] = r;
                        if (++repCapturePos >= repLoopLen) {
                            repCapturing = false;
                            repLoopPos = 0;
                        }
                    } else if (repActive) {
                        float rl = repBufL[repLoopPos];
                        float rr = repBufR[repLoopPos];
                        // 2ms raised-cosine splice near loop wrap.
                        int xfadeSamples = Math.min(repLoopLen / 4, (int) (sampleRate * 0.002));
                        int remain = repLoopLen - repLoopPos;
                        if (remain < xfadeSamples) {
                            float w = (float) (0.5 - 0.5 * Math.cos(Math.PI * remain / xfadeSamples));
                            int startIdx = xfadeSamples - remain;
                            rl = rl * w + repBufL[startIdx] * (1.0f - w);
                            rr = rr * w + repBufR[startIdx] * (1.0f - w);
                        }
                        repLoopPos++;
                        if (repLoopPos >= repLoopLen) repLoopPos = 0;
                        l = l * repDrySmoothed + rl * repWetSmoothed;
                        r = r * repDrySmoothed + rr * repWetSmoothed;
                    }
                }
                if (rxFaOn) {
                    l = rxFilterA.processL(l);
                    r = rxFilterA.processR(r);
                }
                if (rxFbOn) {
                    l = rxFilterB.processL(l);
                    r = rxFilterB.processR(r);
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
                // Remix Reverb
                if (rxRevOn && rxReverb != null) {
                    rxReverb.processSample(l * rxRevSend, r * rxRevSend);
                    l = l * rxRevDry + rxReverb.outL * rxRevWet;
                    r = r * rxRevDry + rxReverb.outR * rxRevWet;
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
            }
            if (lpActive) {
                l = lp1.processL(l);
                r = lp1.processR(r);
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
                    wetL = wetL * (1.0f - auxDelayMix) + auxDelayLpL * auxDelayMix;
                    wetR = wetR * (1.0f - auxDelayMix) + auxDelayLpR * auxDelayMix;
                }

                if (hasAuxReverb && auxReverb != null) {
                    auxReverb.processSample(wetL, wetR);
                    wetL = auxReverb.outL;
                    wetR = auxReverb.outR;
                }

                wetL = lp2.processL(hp2.processL(wetL));
                wetR = lp2.processR(hp2.processR(wetR));
                l = l * dryGain + wetL * wetGain;
                r = r * dryGain + wetR * wetGain;
            } else {
                l *= dryGain;
                r *= dryGain;
            }

            // 4. Receive Mixer out_gain
            pcm[base + i * 2] = l * outGain;
            pcm[base + i * 2 + 1] = r * outGain;
        }
    }

    private void updateRepeater(double songSec, double beatFrames) {
        double enabled = TahoeStyleCatalog27.evaluateParameter(repeaterControls, "remixfx_repeater_on", songSec, 0.0);
        if (!(enabled > 0.0)) {
            repActive = false;
            repCapturing = false;
            return;
        }

        double rate = TahoeStyleCatalog27.evaluateParameter(repeaterControls, "remixfx_repeater_rate", songSec, 1.0);
        int clampedRate = (int) clamp(rate, 0, REPEATER_BEATS.length - 1);
        if (repActive && clampedRate == repLastRate) return;

        repLoopLen = (int) Math.max(1, Math.round(REPEATER_BEATS[clampedRate] * beatFrames));
        if (repLoopLen > repBufL.length) {
            repBufL = Arrays.copyOf(repBufL, repLoopLen);
            repBufR = Arrays.copyOf(repBufR, repLoopLen);
        }
        if (!repActive) {
            repCapturePos = 0;
            repLoopPos = 0;
        } else {
            repLoopPos %= repLoopLen;
            if (repCapturing && repCapturePos >= repLoopLen) repLoopPos = 0;
        }
        // A longer loop can finish capturing past the existing phrase prefix.
        repCapturing = repCapturePos < repLoopLen;
        repActive = true;
        repLastRate = clampedRate;
    }

    private double eval(String paramId, double songSec, double fallback) {
        return TahoeStyleCatalog27.evaluateParameter(ramps, paramId, songSec, fallback);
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

        private static double filterAngle(double cutoffHz, int sr) {
            return Math.min(TWO_PI * Math.max(10.0, cutoffHz) / sr, MAX_ANGLE);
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

    /** Compact 4-line Hadamard FDN stereo reverb with damping for 27 styles. */
    private static final class SimpleFdnReverb {
        private static final int[] BASE_DELAYS_44K = {1499, 1931, 2417, 2971};
        private final float[][] lines = new float[4][];
        private final int[] idx = new int[4];
        private final float[] damp = new float[4];
        private final int sampleRate;
        private float feedback = 0.80f;
        float outL = 0f;
        float outR = 0f;

        SimpleFdnReverb(int sr) {
            this.sampleRate = sr;
            double scale = sr / 44100.0;
            for (int c = 0; c < 4; c++) {
                int len = Math.max(64, (int) Math.round(BASE_DELAYS_44K[c] * scale));
                lines[c] = new float[len];
            }
        }

        void reset() {
            for (int c = 0; c < 4; c++) {
                Arrays.fill(lines[c], 0f);
                idx[c] = 0;
                damp[c] = 0f;
            }
            outL = outR = 0f;
        }

        void setDecay(float rt60Seconds) {
            float avgSec = 2200.0f / 44100.0f;
            float rt = Math.max(0.2f, Math.min(20.0f, rt60Seconds));
            feedback = (float) Math.min(0.96, Math.pow(10.0, -3.0 * avgSec / rt));
        }

        void processSample(float inL, float inR) {
            float d0 = lines[0][idx[0]];
            float d1 = lines[1][idx[1]];
            float d2 = lines[2][idx[2]];
            float d3 = lines[3][idx[3]];

            // 1-pole HF damping
            damp[0] = d0 * 0.72f + damp[0] * 0.28f;
            damp[1] = d1 * 0.72f + damp[1] * 0.28f;
            damp[2] = d2 * 0.72f + damp[2] * 0.28f;
            damp[3] = d3 * 0.72f + damp[3] * 0.28f;

            // Orthogonal 4x4 Hadamard matrix * 0.5
            float h0 = 0.5f * (damp[0] + damp[1] + damp[2] + damp[3]);
            float h1 = 0.5f * (damp[0] - damp[1] + damp[2] - damp[3]);
            float h2 = 0.5f * (damp[0] + damp[1] - damp[2] - damp[3]);
            float h3 = 0.5f * (damp[0] - damp[1] - damp[2] + damp[3]);

            lines[0][idx[0]] = clampAudio(inL * 0.5f + h0 * feedback);
            lines[1][idx[1]] = clampAudio(inR * 0.5f + h1 * feedback);
            lines[2][idx[2]] = clampAudio(inL * 0.5f + h2 * feedback);
            lines[3][idx[3]] = clampAudio(inR * 0.5f + h3 * feedback);

            for (int c = 0; c < 4; c++) {
                idx[c]++;
                if (idx[c] >= lines[c].length) idx[c] = 0;
            }

            outL = (damp[0] + damp[2]) * 0.5f;
            outR = (damp[1] + damp[3]) * 0.5f;
        }
    }

    /** 16-line Hadamard FDN stereo reverb (1:1 port of reverb_stereo.c / AUReverb2). */
    private static final class AppleReverb2 {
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
        float outL = 0f;
        float outR = 0f;

        AppleReverb2(int sr) {
            int[] draws = new int[14];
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
            float minimum = 0.008f;
            float maximum = 0.05f;
            double spacing = Math.pow(maximum / minimum, 1.0 / 15.0);
            lengths[0] = nextPrime((int) (sr * (double) minimum + 0.5));
            lengths[15] = nextPrime((int) (sr * (double) maximum + 0.5));
            double seconds = minimum;
            for (int i = 1; i < 15; i++) {
                seconds *= spacing;
                double jitter = ((double) draws[i - 1] / 2147483647.0 - 0.5) * 0.8;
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
