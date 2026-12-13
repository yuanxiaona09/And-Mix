package dev.amautomix.diagnostics;

import java.util.Arrays;
import java.util.List;

/**
 * macOS 27.2.1 (26B131) lane DSP graph implementing {@code DSPGraph.dspg}:
 * <pre>
 *   Input -> Gain1 (player_gain)
 *         -> AURemixFX (FilterA -> FilterB -> Repeater -> Gater -> Flanger -> Delay -> Reverb)
 *         -> AUHipass1 -> AULowpass1 (with lp_reso)
 *         -> Dry (* fx_mixer_dry) + Wet (* send_mixer_gain -> AUDelay -> AUReverb -> * fx_mixer_wet)
 *         -> Mixer -> out_gain
 * </pre>
 * Completely isolated from the frozen macOS 26 (25G83) {@link TahoeLaneDsp} path.
 */
final class TahoeDsp27 {
    private static final int SUBBLOCK_FRAMES = 64;
    private static final double TWO_PI = Math.PI * 2.0;

    // Logic / AURemixFX beat subdivision table (beats per cycle)
    // 0=1 bar (4 beats), 1=1/2 (2 beats), 2=1/4 (1 beat), 3=1/8 (0.5),
    // 4=1/16 (0.25), 5=1/32 (0.125), 6=1/64 (0.0625), 7=1/32 (0.125)
    private static final double[] REPEATER_BEATS = {8.0, 4.0, 2.0, 1.0, 0.5, 0.25, 0.125, 0.0625};
    private static final double[] GATER_BEATS = {4.0, 2.0, 1.0, 0.5, 0.333333, 0.25, 0.166667, 0.125, 0.0625};
    private static final double[] FLANGER_BEATS = {16.0, 8.0, 4.0, 2.0, 1.0, 0.5, 0.25, 0.125};
    private static final double[] DELAY_BEATS = {4.0, 2.0, 1.0, 0.75, 0.5, 0.375, 0.25, 0.125};

    private final int sampleRate;
    private final List<TahoeStyleCatalog27.ResolvedRamp> ramps;
    private final boolean hasRemixFx;
    private final boolean hasAuxDelay;
    private final boolean hasAuxReverb;
    private final boolean hasHp;
    private final boolean hasLp;
    private final boolean hasPlayerGain;
    private final boolean hasSendMixer;
    private final boolean hasDryMixer;
    private final boolean hasWetMixer;
    private final boolean hasOutGain;
    private final TahoeStyleCatalog27.ResolvedRamp lfoSync;

    // Main lane filters (AUHipass1, AULowpass1)
    private final Biquad hp1 = new Biquad();
    private final Biquad lp1 = new Biquad();
    private double lastLpHz = 0.0;
    private double lastHpHz = 0.0;

    // AUX_DELAY stereo feedback delay with 1-pole LP damping
    private final float[] auxDelayL;
    private final float[] auxDelayR;
    private int auxDelayWrite = 0;
    private float auxDelayLpL = 0f;
    private float auxDelayLpR = 0f;
    private float auxDelayTimeSmoothed = -1f;

    // AUX_REVERB (4-line Hadamard FDN stereo reverb)
    private final SimpleFdnReverb auxReverb;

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

    private double gaterPhase = 0.0;
    private float gaterEnv = 1.0f;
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

    private final SimpleFdnReverb rxReverb;

    TahoeDsp27(int sampleRate, List<TahoeStyleCatalog27.ResolvedRamp> ramps) {
        this.sampleRate = Math.max(8000, sampleRate);
        this.ramps = ramps != null ? ramps : List.of();
        this.hasRemixFx = hasInstruction("REMIX_FX");
        this.hasAuxDelay = hasInstruction("AUX_DELAY");
        this.hasAuxReverb = hasInstruction("AUX_REVERB");
        this.hasHp = hasInstruction("HI_PASS");
        this.hasLp = hasInstruction("LOW_PASS");
        this.hasPlayerGain = hasParam("player_gain");
        this.hasSendMixer = hasParam("send_mixer_gain") || hasParam("fx_mixer_wet");
        this.hasDryMixer = hasParam("fx_mixer_dry");
        this.hasWetMixer = hasParam("fx_mixer_wet");
        this.hasOutGain = hasParam("out_gain");
        // 26B131 Styles 17–20 issue a positive phase-sync write at lane start.
        this.lfoSync = this.ramps.stream()
                .filter(ramp -> "remixfx_lfo_phase_sync".equals(ramp.parameterId()))
                .findFirst().orElse(null);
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
        this.auxReverb = hasAuxReverb ? new SimpleFdnReverb(this.sampleRate) : null;

        if (hasRemixFx) {
            if (!repeaterControls.isEmpty()) {
                this.repBufL = new float[maxDelaySamples];
                this.repBufR = new float[maxDelaySamples];
            }
            int flangerCap = Math.max(256, (int) Math.ceil(this.sampleRate * 0.03));
            this.flangerBufL = new float[flangerCap];
            this.flangerBufR = new float[flangerCap];
            this.rxDelayBufL = new float[maxDelaySamples];
            this.rxDelayBufR = new float[maxDelaySamples];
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
        hp1.reset();
        lp1.reset();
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
        }
        gaterPhase = 0.0;
        gaterEnv = 1.0f;
        noiseSeed = 0x13579BDF;
        noiseLpL = 0f;
        noiseLpR = 0f;
        if (flangerBufL != null) {
            Arrays.fill(flangerBufL, 0f);
            Arrays.fill(flangerBufR, 0f);
            flangerWrite = 0;
            flangerPhase = 0.0;
        }
        if (rxDelayBufL != null) {
            Arrays.fill(rxDelayBufL, 0f);
            Arrays.fill(rxDelayBufR, 0f);
            rxDelayWrite = 0;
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
            if (lfoSync != null && songSec < lfoSync.startSec()) {
                // Split at the frame carrying the write so preroll cannot
                // trigger AURemixFX parameter 31 before the transition.
                double framesToSync = Math.ceil((lfoSync.startSec() - songSec) / songPerFrame);
                if (framesToSync < chunk) chunk = Math.max(1, (int) framesToSync);
            }
            processSubBlock(pcm, offset + pos * 2, chunk, songSec, songPerFrame);
            pos += chunk;
        }
    }

    private void processSubBlock(float[] pcm, int base, int frames, double firstSongSec, double songPerFrame) {
        double songSec = firstSongSec + frames * 0.5 * songPerFrame;
        float playerGain = hasPlayerGain ? (float) eval("player_gain", songSec, 1.0) : 1.0f;
        float outGain = hasOutGain ? (float) eval("out_gain", songSec, 1.0) : 1.0f;

        // Configure main lane filters (matching CoreAudio AULowpass1/AUHipass1:
        // Q = 10^(resoDb * 0.05) = 1.0 at 0 dB, active whenever within (10 Hz, sr * 0.4995)).
        boolean hpActive = false;
        double appliedHp = 0.0;
        if (hasHp) {
            double fc = eval("hp_cutoff_freq", songSec, 10.0);
            if (Double.isFinite(fc) && fc > 10.0 && fc < sampleRate * 0.4995) {
                hp1.configure(true, fc, 1.0, sampleRate);
                hpActive = true;
                appliedHp = fc;
            }
        }
        boolean lpActive = false;
        double appliedLp = 0.0;
        if (hasLp) {
            double fc = eval("lp_cutoff_freq", songSec, 20000.0);
            double resoDb = eval("lp_reso", songSec, 0.0);
            if (Double.isFinite(fc) && fc > 0.0 && fc < sampleRate * 0.4995) {
                double q = Math.pow(10.0, clamp(resoDb, -20.0, 24.0) * 0.05);
                lp1.configure(false, fc, q, sampleRate);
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
        float rxRepMix = 1.0f;
        int rxGateRate = 7;
        float rxGatePw = 0.5f, rxGateDepth = 0f, rxGateNoise = 0f, rxGateNoiseCut = 0.5f;
        int rxFlangeRate = 2;
        float rxFlangeMix = 0f, rxFlangeFb = 0f, rxFlangeDepth = 0.3f, rxFlangeCenter = 0.5f;
        int rxDelayRate = 2;
        float rxDelayFb = 0.35f, rxDelayLevel = 0f;
        float rxRevTime = 4.0f, rxRevSend = 0f, rxRevDry = 1.0f, rxRevWet = 0.8f;

        if (hasRemixFx) {
            rxBpm = clamp(eval("remixfx_beats_per_minute", songSec, 120.0), 30.0, 260.0);
            rxFaOn = eval("remixfx_filter_a_on", songSec, 0.0) >= 0.5;
            if (rxFaOn) {
                double fc = eval("remixfx_filter_a_cutoff", songSec, 20000.0);
                double res = clamp(eval("remixfx_filter_a_resonance", songSec, 0.0), 0.0, 0.95);
                boolean isHp = eval("remixfx_filter_a_type", songSec, 0.0) >= 0.5;
                if ((!isHp && fc < 19500.0) || (isHp && fc > 22.0)) {
                    rxFilterA.configure(isHp, fc, 0.70710678 / (1.0 - 0.82 * res), sampleRate);
                } else {
                    rxFaOn = false;
                }
            }
            rxFbOn = eval("remixfx_filter_b_on", songSec, 0.0) >= 0.5;
            if (rxFbOn) {
                double fc = eval("remixfx_filter_b_cutoff", songSec, 20000.0);
                double res = clamp(eval("remixfx_filter_b_resonance", songSec, 0.0), 0.0, 0.95);
                boolean isHp = eval("remixfx_filter_b_type", songSec, 0.0) >= 0.5;
                if ((!isHp && fc < 19500.0) || (isHp && fc > 22.0)) {
                    rxFilterB.configure(isHp, fc, 0.70710678 / (1.0 - 0.82 * res), sampleRate);
                } else {
                    rxFbOn = false;
                }
            }
            rxRepMix = (float) clamp(eval("remixfx_repeater_mix", songSec, 1.0), 0.0, 1.0);

            rxGateOn = eval("remixfx_gater_on", songSec, 0.0) >= 0.5;
            rxGateRate = (int) Math.round(eval("remixfx_gater_rate", songSec, 7.0));
            rxGatePw = (float) clamp(eval("remixfx_gater_pw", songSec, 0.5), 0.05, 0.95);
            rxGateDepth = (float) clamp(eval("remixfx_gater_depth", songSec, 0.0), 0.0, 1.0);
            rxGateNoise = (float) clamp(eval("remixfx_gater_noise_level", songSec, 0.0), 0.0, 1.0);
            rxGateNoiseCut = (float) clamp(eval("remixfx_gater_noise_cutoff", songSec, 0.5), 0.02, 1.0);

            rxFlangeOn = eval("remixfx_flanger_on", songSec, 0.0) >= 0.5;
            rxFlangeRate = (int) Math.round(eval("remixfx_flanger_rate", songSec, 2.0));
            rxFlangeMix = (float) clamp(eval("remixfx_flanger_mix", songSec, 0.0), 0.0, 1.0);
            rxFlangeFb = (float) clamp(eval("remixfx_flanger_feedback", songSec, 0.5), -0.85, 0.85);
            rxFlangeDepth = (float) clamp(eval("remixfx_flanger_depth", songSec, 0.3), 0.0, 1.0);
            rxFlangeCenter = (float) clamp(eval("remixfx_flanger_center", songSec, 0.5), 0.0, 1.0);

            rxDelayOn = eval("remixfx_delay_on", songSec, 0.0) >= 0.5;
            rxDelayRate = (int) Math.round(eval("remixfx_delay_rate", songSec, 2.0));
            rxDelayFb = (float) clamp(eval("remixfx_delay_feedback", songSec, 0.35), 0.0, 0.90);
            rxDelayLevel = (float) clamp(eval("remixfx_delay_level", songSec, 0.0), 0.0, 1.0);

            rxRevOn = eval("remixfx_reverb_on", songSec, 0.0) >= 0.5;
            rxRevTime = (float) clamp(eval("remixfx_reverb_time", songSec, 4.0), 0.2, 20.0);
            rxRevSend = (float) clamp(eval("remixfx_reverb_send", songSec, 0.0), 0.0, 1.0);
            rxRevDry = (float) clamp(eval("remixfx_reverb_dry", songSec, 1.0), 0.0, 1.0);
            rxRevWet = (float) clamp(eval("remixfx_reverb_wet", songSec, 0.8), 0.0, 1.0);
        }
        // AURemixFX 0x2ad6527d0 clears the phase origin on a positive write.
        // Derive phase from that song-clock origin so it advances through
        // bypassed modules and when a renderer first enters mid-transition.
        boolean synced = lfoSync != null && firstSongSec >= lfoSync.startSec()
                && lfoSync.sample(firstSongSec) > 0.0;
        double beatSec = 60.0 / rxBpm;
        double remixBeatFrames = synced ? beatSec / songPerFrame : beatSec * sampleRate;

        // Configure wet/dry send-return parameters
        boolean useWetBranch = hasAuxDelay || hasAuxReverb;
        float sendGain = hasSendMixer ? (float) clamp(eval("send_mixer_gain", songSec, 1.0), 0.0, 2.0) : 1.0f;
        float dryGain = hasDryMixer ? (float) clamp(eval("fx_mixer_dry", songSec, 1.0), 0.0, 2.0) : 1.0f;
        float wetGain = hasWetMixer ? (float) clamp(eval("fx_mixer_wet", songSec, useWetBranch ? 1.0 : 0.0), 0.0, 2.0) : (useWetBranch ? 1.0f : 0.0f);

        float auxDelayTargetSec = 0.5f;
        float auxDelayFb = 0.35f;
        float auxDelayLpAlpha = 0.3f;
        float auxDelayMix = 1.0f;
        if (hasAuxDelay) {
            auxDelayTargetSec = (float) clamp(eval("fx_delay_delay_time", songSec, 0.5), 0.01, 2.2);
            auxDelayFb = (float) clamp(eval("fx_delay_feedback", songSec, 35.0) / 100.0, 0.0, 0.92);
            double lpHz = clamp(eval("fx_delay_lp_cutoff_frequency", songSec, 3500.0), 100.0, sampleRate * 0.45);
            auxDelayLpAlpha = (float) (1.0 - Math.exp(-TWO_PI * lpHz / sampleRate));
            auxDelayMix = (float) clamp(eval("fx_delay_dry_wet", songSec, 100.0) / 100.0, 0.0, 1.0);
            if (auxDelayTimeSmoothed < 0f) auxDelayTimeSmoothed = auxDelayTargetSec;
        }
        float auxRevMix = 1.0f;
        if (hasAuxReverb && auxReverb != null) {
            double hfDecay = clamp(eval("fx_reverb_high_frequency_decay_time", songSec, 4.0), 0.1, 20.0);
            double lfDecay = clamp(eval("fx_reverb_low_frequency_decay_time", songSec, 4.0), 0.1, 20.0);
            auxRevMix = (float) clamp(eval("fx_reverb_dry_wet", songSec, 100.0) / 100.0, 0.0, 1.0);
            auxReverb.setDecay((float) (0.5 * (hfDecay + lfDecay)));
        }

        double gaterInc = 0.0;
        if (rxGateOn) {
            int idx = Math.max(0, Math.min(GATER_BEATS.length - 1, rxGateRate));
            double periodSamples = Math.max(32.0, GATER_BEATS[idx] * remixBeatFrames);
            gaterInc = 1.0 / periodSamples;
            if (synced) gaterPhase = phaseAt(firstSongSec, lfoSync.startSec(), GATER_BEATS[idx] * beatSec);
        }
        double flangerInc = 0.0;
        if (rxFlangeOn) {
            int idx = Math.max(0, Math.min(FLANGER_BEATS.length - 1, rxFlangeRate));
            double periodSamples = Math.max(64.0, FLANGER_BEATS[idx] * remixBeatFrames);
            flangerInc = TWO_PI / periodSamples;
            if (synced) flangerPhase = TWO_PI * phaseAt(firstSongSec, lfoSync.startSec(), FLANGER_BEATS[idx] * beatSec);
        }
        int rxDelaySamples = 1;
        if (rxDelayOn && rxDelayBufL != null) {
            int idx = Math.max(0, Math.min(DELAY_BEATS.length - 1, rxDelayRate));
            rxDelaySamples = Math.max(16, Math.min(rxDelayBufL.length - 4,
                    (int) Math.round(DELAY_BEATS[idx] * remixBeatFrames)));
        }
        if (rxRevOn && rxReverb != null) {
            rxReverb.setDecay(rxRevTime);
        }

        float gateSmooth = 1.0f / Math.max(1.0f, sampleRate * 0.002f);
        boolean hasRepeater = !repeaterControls.isEmpty();

        for (int i = 0; i < frames; i++) {
            float l = pcm[base + i * 2] * playerGain;
            float r = pcm[base + i * 2 + 1] * playerGain;

            // 1. AURemixFX
            if (hasRemixFx) {
                if (rxFaOn) {
                    l = rxFilterA.processL(l);
                    r = rxFilterA.processR(r);
                }
                if (rxFbOn) {
                    l = rxFilterB.processL(l);
                    r = rxFilterB.processR(r);
                }
                // Repeater capture + loop playback
                if (hasRepeater) {
                    updateRepeater(firstSongSec + i * songPerFrame, remixBeatFrames);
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
                        l = l * (1.0f - rxRepMix) + rl * rxRepMix;
                        r = r * (1.0f - rxRepMix) + rr * rxRepMix;
                    }
                }
                // Gater
                if (rxGateOn && rxGateDepth > 0.001f) {
                    float target = (gaterPhase < rxGatePw) ? 1.0f : (1.0f - rxGateDepth);
                    gaterEnv += (target - gaterEnv) * gateSmooth;
                    gaterPhase += gaterInc;
                    if (gaterPhase >= 1.0) gaterPhase -= 1.0;
                    l *= gaterEnv;
                    r *= gaterEnv;
                    if (rxGateNoise > 0.001f) {
                        float nl = nextNoise();
                        float nr = nextNoise();
                        noiseLpL += (nl - noiseLpL) * rxGateNoiseCut;
                        noiseLpR += (nr - noiseLpR) * rxGateNoiseCut;
                        l += noiseLpL * rxGateNoise * gaterEnv * 0.2f;
                        r += noiseLpR * rxGateNoise * gaterEnv * 0.2f;
                    }
                }
                // Flanger
                if (rxFlangeOn && rxFlangeMix > 0.001f && flangerBufL != null) {
                    float lfo = (float) (0.5 + 0.5 * Math.sin(flangerPhase));
                    flangerPhase += flangerInc;
                    if (flangerPhase >= TWO_PI) flangerPhase -= TWO_PI;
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
                // Remix Delay
                if (rxDelayOn && rxDelayLevel > 0.001f && rxDelayBufL != null) {
                    int rIdx = (rxDelayWrite - rxDelaySamples + rxDelayBufL.length) % rxDelayBufL.length;
                    float dl = rxDelayBufL[rIdx];
                    float dr = rxDelayBufR[rIdx];
                    rxDelayBufL[rxDelayWrite] = clampAudio(l + dl * rxDelayFb);
                    rxDelayBufR[rxDelayWrite] = clampAudio(r + dr * rxDelayFb);
                    rxDelayWrite++;
                    if (rxDelayWrite >= rxDelayBufL.length) rxDelayWrite = 0;
                    l += dl * rxDelayLevel;
                    r += dr * rxDelayLevel;
                }
                // Remix Reverb
                if (rxRevOn && rxReverb != null && (rxRevSend > 0.001f || rxReverb.hasEnergy())) {
                    rxReverb.processSample(l * rxRevSend, r * rxRevSend);
                    l = l * rxRevDry + rxReverb.outL * rxRevWet;
                    r = r * rxRevDry + rxReverb.outR * rxRevWet;
                }
            }

            // 2. Main lane filters: AUHipass1 -> AULowpass1
            if (hpActive) {
                l = hp1.processL(l);
                r = hp1.processR(r);
            }
            if (lpActive) {
                l = lp1.processL(l);
                r = lp1.processR(r);
            }

            // 3. Dry / Wet Send-Return branch: AUDelay -> AUReverb
            if (useWetBranch) {
                float dryL = l * dryGain;
                float dryR = r * dryGain;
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
                    wetL = wetL * (1.0f - auxRevMix) + auxReverb.outL * auxRevMix;
                    wetR = wetR * (1.0f - auxRevMix) + auxReverb.outR * auxRevMix;
                }

                l = dryL + wetL * wetGain;
                r = dryR + wetR * wetGain;
            }

            // 4. Receive Mixer out_gain
            pcm[base + i * 2] = l * outGain;
            pcm[base + i * 2 + 1] = r * outGain;
        }
    }

    private void updateRepeater(double songSec, double remixBeatFrames) {
        if (TahoeStyleCatalog27.evaluateParameter(repeaterControls, "remixfx_repeater_on", songSec, 0.0) < 0.5) {
            repActive = false;
            repCapturing = false;
            return;
        }

        double rate = TahoeStyleCatalog27.evaluateParameter(repeaterControls, "remixfx_repeater_rate", songSec, 2.0);
        int clampedRate = (int) Math.round(clamp(rate, 0, REPEATER_BEATS.length - 1));
        if (repActive && clampedRate == repLastRate) return;

        repLoopLen = (int) Math.max(1, Math.round(REPEATER_BEATS[clampedRate] * remixBeatFrames));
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

    private static double phaseAt(double songSec, double originSec, double periodSec) {
        double cycles = (songSec - originSec) / periodSec;
        return cycles - Math.floor(cycles);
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
            double normalized = (2.0 * Math.max(cutoffHz, 10.0)) / sr;
            double omega = Math.min(Math.min(normalized, 0.99) * Math.PI, MAX_ANGLE);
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
        private float energy = 0f;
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
            energy = 0f;
            outL = outR = 0f;
        }

        void setDecay(float rt60Seconds) {
            float avgSec = 2200.0f / 44100.0f;
            float rt = Math.max(0.2f, Math.min(20.0f, rt60Seconds));
            feedback = (float) Math.min(0.96, Math.pow(10.0, -3.0 * avgSec / rt));
        }

        boolean hasEnergy() {
            return energy > 1e-6f;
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
            energy = energy * 0.999f + (Math.abs(outL) + Math.abs(outR)) * 0.001f;
        }
    }
}
