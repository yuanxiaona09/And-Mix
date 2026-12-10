#include "smart_reverb_return.h"
#include "pcm16.h"
#include "pcm24.h"

#pragma clang fp contract(off)

static void filter_channel(int frames, const float *input, float *output,
                           const double coefficients[2][5], double history[2][2][4],
                           int channel) {
    for (int section = 0; section < 2; ++section) {
        double *lane = history[section][channel];
        am_apple_style8_filter_process(frames, input, 1, output, 1,
                                       coefficients[section], lane, lane + 2);
        input = output;
    }
}

void tahoe_smart_reverb_send(const AmAppleAutomationRamp *ramp, double song_time,
                             double sample_rate, int frames,
                             const float *input[2], float *send[2]) {
    /* AUDelay 0x239dc–0x23a3c uses sqrt(wet) and sqrt(1 - wet).
     * At the graph's fixed 0% wet, the delayed sample contributes zero. */
    for (int i = 0; i < frames; ++i) {
        const double time = song_time + (double)i / sample_rate;
        const float gain = (float)am_apple_automation_ramp_value(ramp, 0, time);
        send[0][i] = input[0][i] * gain;
        send[1][i] = input[1][i] * gain;
    }
}

size_t tahoe_smart_reverb_return_layout(struct tahoe_smart_reverb_return *state,
                                         double sample_rate, const AmAppleSmartReverbSample *sample,
                                         const AmAppleFilterMath *math) {
    state->sample_rate = sample_rate;
    am_apple_style8_filter_coefficients(AM_APPLE_HIGHPASS, 10.0f, 0.0f, sample_rate,
                                        math, state->coefficients[0]);
    am_apple_style8_filter_coefficients(AM_APPLE_LOWPASS, 22000.0f, 0.0f, sample_rate,
                                        math, state->coefficients[1]);
    return tahoe_reverb_stereo_layout(state->lengths, sample_rate, sample->reverb.minimum_delay,
                                      sample->reverb.maximum_delay, (uint32_t)sample->reverb.seed);
}

size_t tahoe_smart_reverb_return_layout_dynamic(
        struct tahoe_smart_reverb_return *state, double sample_rate,
        const AmAppleSmartAutomation *automations, int automation_count,
        double initial_song_time, const AmAppleFilterMath *math) {
    if (!state || !automations || automation_count < 1 ||
        automation_count > AM_APPLE_SMART_MAX_AUTOMATIONS ||
        !__builtin_isfinite(initial_song_time)) return 0;
    state->automation_count = automation_count;
    for (int i = 0; i < automation_count; ++i) state->automations[i] = automations[i];
    /* Style 33/44 parameters are zero-length (start == end) steps at the
     * outgoing region start. Sampling exactly at start returns the ramp's
     * first value (0.001 s decay, 0% wet); one microsecond later is the value
     * the audible first sample actually uses. */
    if (!am_apple_smart_reverb_sample(state->automations, state->automation_count,
                                      initial_song_time + 1e-6, &state->sample)) return 0;
    state->generation = 0;
    return tahoe_smart_reverb_return_layout(state, sample_rate, &state->sample, math);
}

int64_t tahoe_smart_reverb_tail_frames(const struct tahoe_smart_reverb_return *state,
                                       double sample_rate) {
    if (!state || sample_rate <= 0 || !__builtin_isfinite(sample_rate)) return 0;
    double decay = state->sample.reverb.low_decay;
    if (state->sample.reverb.high_decay > decay) decay = state->sample.reverb.high_decay;
    // The decay automations ramp from a short value at the window start to the
    // full 5-6 s value at the end. Size the drain from the largest endpoint so
    // the tail is not cut when the initial sample is still short.
    for (int i = 0; i < state->automation_count; ++i) {
        const AmAppleSmartAutomation *automation = &state->automations[i];
        if (automation->parameter != AM_APPLE_SMART_LOW_DECAY &&
            automation->parameter != AM_APPLE_SMART_HIGH_DECAY) continue;
        if (automation->ramp.start_value > decay) decay = automation->ramp.start_value;
        if (automation->ramp.end_value > decay) decay = automation->ramp.end_value;
    }
    if (!(decay > 0) || !__builtin_isfinite(decay)) return 0;
    // Keep the complete T60 plus a short safety margin; never exceed 8 s.
    double seconds = decay + 0.5;
    if (seconds > 8.0) seconds = 8.0;
    return (int64_t)__builtin_ceil(seconds * sample_rate);
}

/* Re-sample the 25G83 automation table for this block. Generation advances only
 * for parameters that rebuild the delay/decay stage; send/return/wet gain are
 * evaluated every block without discarding the tail. */
static int update_dynamic_sample(struct tahoe_smart_reverb_return *state, double song_time,
                                 float *storage, size_t storage_frames) {
    if (state->automation_count <= 0) return 1;
    AmAppleSmartReverbSample next;
    if (!am_apple_smart_reverb_sample(state->automations, state->automation_count,
                                      song_time + 1e-6, &next)) return 0;
    const AmAppleSmartReverbDefaults *old = &state->sample.reverb;
    const AmAppleSmartReverbDefaults *updated = &next.reverb;
    int structural = old->low_decay != updated->low_decay
            || old->high_decay != updated->high_decay;
    int lengths_changed = old->minimum_delay != updated->minimum_delay
            || old->maximum_delay != updated->maximum_delay;
    state->sample = next;
    if (lengths_changed) {
        uint32_t candidate[16];
        size_t needed = tahoe_reverb_stereo_layout(
                candidate, state->sample_rate, updated->minimum_delay,
                updated->maximum_delay, (uint32_t)updated->seed);
        if (needed <= storage_frames) {
            for (int i = 0; i < 16; ++i) state->lengths[i] = candidate[i];
            // The ring capacities changed: let the next process rebuild them.
            state->reverb.initialized = 0;
        }
        structural = 1;
    }
    if (structural) ++state->generation;
    (void)storage;
    return 1;
}

static void return_process_sample(struct tahoe_smart_reverb_return *state,
                                  const AmAppleSmartReverbSample *sample,
                                  float *storage, size_t storage_frames, int frames,
                                  const float *send[2], const float *dry[2], float *output[2],
                                  uint32_t generation) {
    const float wet_fraction = sample->reverb.wet_percent * 0.01f;
    for (int channel = 0; channel < 2; ++channel) {
        // AUReverb2 has already mixed send*(1-wet) + wet*wet. Recover the
        // wet-only return before Gain4 so the separate dry path is not added
        // twice when the dry/wet parameter is below 100%.
        if (wet_fraction > 1e-6f) {
            for (int i = 0; i < frames; ++i) {
                output[channel][i] = (output[channel][i]
                        - send[channel][i] * (1.0f - wet_fraction)) / wet_fraction;
            }
        } else {
            for (int i = 0; i < frames; ++i) output[channel][i] = 0.0f;
        }
        filter_channel(frames, output[channel], output[channel], state->coefficients,
                       state->return_history, channel);
        for (int i = 0; i < frames; ++i) {
            output[channel][i] = dry[channel][i] + output[channel][i] * sample->return_gain;
        }
    }
}

int tahoe_smart_reverb_return_process(struct tahoe_smart_reverb_return *state,
                                      const AmAppleSmartReverbSample *sample,
                                      float *storage, size_t storage_frames, int frames,
                                      const float *send[2], const float *dry[2], float *output[2]) {
    if (frames < 0) return 0;
    if (!tahoe_reverb_stereo_process(&state->reverb, frames, send[0], send[1], output[0], output[1],
                                    0, 0, state->lengths, state->sample_rate, storage, storage_frames,
                                    sample->reverb.low_decay, sample->reverb.high_decay,
                                    sample->reverb.wet_percent, sample->reverb.gain_db)) return 0;
    return_process_sample(state, sample, storage, storage_frames, frames, send, dry, output, 0);
    return 1;
}

int tahoe_smart_reverb_process(struct tahoe_smart_reverb_return *state,
                               const AmAppleSmartReverbSample *sample,
                               const AmAppleAutomationRamp *send_ramp, double song_time,
                               float *storage, size_t storage_frames, int frames,
                               const float *input[2], float *dry[2], float *output[2]) {
    if (frames < 0 || storage_frames < tahoe_reverb_stereo_storage_frames(state->lengths)) return 0;
    /* CoreAudio 0x59040–0x59244 creates two 0 dB shelves and three
     * 0 dB peak sections for this graph. Their transfer functions are unity. */
    for (int channel = 0; channel < 2; ++channel) {
        filter_channel(frames, input[channel], dry[channel], state->coefficients,
                       state->input_history, channel);
    }
    const float *filtered[] = {dry[0], dry[1]};
    tahoe_smart_reverb_send(send_ramp, song_time, state->sample_rate, frames, filtered, output);
    const float *send[] = {output[0], output[1]};
    return tahoe_smart_reverb_return_process(state, sample, storage, storage_frames, frames,
                                            send, filtered, output);
}

/* Dynamic active block. The caller updates the sample first. */
static int smart_reverb_process_dynamic(struct tahoe_smart_reverb_return *state,
                                        const AmAppleAutomationRamp *send_ramp,
                                        double song_time, float *storage, size_t storage_frames,
                                        int frames, const float *input[2], float *dry[2],
                                        float *output[2]) {
    for (int channel = 0; channel < 2; ++channel) {
        filter_channel(frames, input[channel], dry[channel], state->coefficients,
                       state->input_history, channel);
    }
    const float *filtered[] = {dry[0], dry[1]};
    tahoe_smart_reverb_send(send_ramp, song_time, state->sample_rate, frames, filtered, output);
    const float *send[] = {output[0], output[1]};
    if (!tahoe_reverb_stereo_process(&state->reverb, frames, send[0], send[1],
                                     output[0], output[1], 0, state->generation,
                                     state->lengths, state->sample_rate, storage, storage_frames,
                                     state->sample.reverb.low_decay,
                                     state->sample.reverb.high_decay,
                                     state->sample.reverb.wet_percent,
                                     state->sample.reverb.gain_db)) return 0;
    const float wet_fraction = state->sample.reverb.wet_percent * 0.01f;
    for (int channel = 0; channel < 2; ++channel) {
        if (wet_fraction > 1e-6f) {
            for (int i = 0; i < frames; ++i) {
                output[channel][i] = (output[channel][i]
                        - send[channel][i] * (1.0f - wet_fraction)) / wet_fraction;
            }
        } else {
            for (int i = 0; i < frames; ++i) output[channel][i] = 0.0f;
        }
        filter_channel(frames, output[channel], output[channel], state->coefficients,
                       state->return_history, channel);
        for (int i = 0; i < frames; ++i) {
            output[channel][i] = dry[channel][i]
                    + output[channel][i] * state->sample.return_gain;
        }
    }
    return 1;
}

/* Tail block: no dry excitation, no send. Only the delay-line wet return is
 * emitted, so the outgoing PCM after effect_end_frame is the natural tail. */
static int smart_reverb_process_tail(struct tahoe_smart_reverb_return *state,
                                     float *storage, size_t storage_frames, int frames,
                                     float *output[2]) {
    enum { BLOCK_FRAMES = 128 };
    float zeros[2][BLOCK_FRAMES];
    float dry[2][BLOCK_FRAMES];
    for (int channel = 0; channel < 2; ++channel)
        for (int i = 0; i < frames; ++i) { zeros[channel][i] = 0.0f; dry[channel][i] = 0.0f; }
    const float *send[] = {zeros[0], zeros[1]};
    const float *silent[] = {dry[0], dry[1]};
    if (!tahoe_reverb_stereo_process(&state->reverb, frames, zeros[0], zeros[1],
                                     output[0], output[1], 0, state->generation,
                                     state->lengths, state->sample_rate, storage, storage_frames,
                                     state->sample.reverb.low_decay,
                                     state->sample.reverb.high_decay,
                                     state->sample.reverb.wet_percent,
                                     state->sample.reverb.gain_db)) return 0;
    return_process_sample(state, &state->sample, storage, storage_frames, frames,
                          send, silent, output, state->generation);
    return 1;
}

static void decode_block(void *stereo, int64_t start, int64_t song_frame, int count,
                         int sample_bytes, float input[2][128]) {
    unsigned char *data = (unsigned char *)stereo
            + 2 * sample_bytes * (int64_t)(start - song_frame);
    if (sample_bytes == 2) {
        const short *pcm = (const short *)data;
        for (int i = 0; i < count; ++i) {
            input[0][i] = pcm[2 * i] * (1.0f / 32768.0f);
            input[1][i] = pcm[2 * i + 1] * (1.0f / 32768.0f);
        }
    } else if (sample_bytes == 3) {
        const unsigned char *pcm = data;
        for (int i = 0; i < count; ++i) {
            input[0][i] = am_decode_pcm24(pcm + 6 * i);
            input[1][i] = am_decode_pcm24(pcm + 6 * i + 3);
        }
    } else {
        const float *pcm = (const float *)data;
        for (int i = 0; i < count; ++i) {
            input[0][i] = pcm[2 * i];
            input[1][i] = pcm[2 * i + 1];
        }
    }
}

static void encode_block(void *stereo, int64_t start, int64_t song_frame, int count,
                         int sample_bytes, float output[2][128]) {
    unsigned char *data = (unsigned char *)stereo
            + 2 * sample_bytes * (int64_t)(start - song_frame);
    if (sample_bytes == 2) {
        short *pcm = (short *)data;
        for (int i = 0; i < count; ++i) {
            pcm[2 * i] = am_encode_pcm16(output[0][i]);
            pcm[2 * i + 1] = am_encode_pcm16(output[1][i]);
        }
    } else if (sample_bytes == 3) {
        unsigned char *pcm = data;
        for (int i = 0; i < count; ++i) {
            am_encode_pcm24(pcm + 6 * i, output[0][i]);
            am_encode_pcm24(pcm + 6 * i + 3, output[1][i]);
        }
    } else {
        float *pcm = (float *)data;
        for (int i = 0; i < count; ++i) {
            float left = output[0][i];
            float right = output[1][i];
            pcm[2 * i] = left == left ? left : 0.0f;
            pcm[2 * i + 1] = right == right ? right : 0.0f;
        }
    }
}

int tahoe_smart_reverb_pcm_dynamic(struct tahoe_smart_reverb_return *state,
                                   const AmAppleAutomationRamp *send_ramp,
                                   float *storage, size_t storage_frames,
                                   void *stereo, int frames, int sample_bytes,
                                   int64_t song_frame, int64_t effect_start_frame,
                                   int64_t effect_end_frame, int64_t tail_end_frame) {
    if (!state || !storage || !stereo ||
        (sample_bytes != 2 && sample_bytes != 3 && sample_bytes != 4) ||
        frames < 0 || song_frame < 0 || song_frame > INT64_MAX - frames ||
        effect_start_frame < 0 || effect_end_frame < effect_start_frame ||
        tail_end_frame < effect_end_frame) return 0;
    int64_t start = song_frame > effect_start_frame ? song_frame : effect_start_frame;
    int64_t end = song_frame + frames;
    if (end > tail_end_frame) end = tail_end_frame;
    if (start >= end) return 1;
    if (storage_frames < tahoe_reverb_stereo_storage_frames(state->lengths)) return 0;

    enum { BLOCK_FRAMES = 128 };
    float input[2][BLOCK_FRAMES], dry[2][BLOCK_FRAMES], output[2][BLOCK_FRAMES];
    const float *source[] = {input[0], input[1]};
    float *filtered[] = {dry[0], dry[1]};
    float *mixed[] = {output[0], output[1]};
    while (start < end) {
        int count;
        int tail;
        if (start < effect_end_frame) {
            int64_t active = effect_end_frame - start;
            count = active < BLOCK_FRAMES ? (int)active : BLOCK_FRAMES;
            if (start + count > end) count = (int)(end - start);
            tail = 0;
        } else {
            count = end - start < BLOCK_FRAMES ? (int)(end - start) : BLOCK_FRAMES;
            tail = 1;
        }
        if (!update_dynamic_sample(state, (double)start / state->sample_rate,
                                   storage, storage_frames)) return 0;
        if (tail) {
            if (!smart_reverb_process_tail(state, storage, storage_frames, count, mixed)) return 0;
        } else {
            decode_block(stereo, start, song_frame, count, sample_bytes, input);
            if (!smart_reverb_process_dynamic(state, send_ramp,
                                              (double)start / state->sample_rate,
                                              storage, storage_frames, count,
                                              source, filtered, mixed)) return 0;
        }
        encode_block(stereo, start, song_frame, count, sample_bytes, output);
        start += count;
    }
    return 1;
}

int tahoe_smart_reverb_pcm(struct tahoe_smart_reverb_return *state,
                           const AmAppleSmartReverbSample *sample,
                           const AmAppleAutomationRamp *send_ramp,
                           float *storage, size_t storage_frames,
                           void *stereo, int frames, int sample_bytes, int64_t song_frame,
                           int64_t effect_start_frame, int64_t effect_end_frame) {
    if ((sample_bytes != 2 && sample_bytes != 3 && sample_bytes != 4) ||
        frames < 0 || song_frame < 0 || song_frame > INT64_MAX - frames ||
        effect_start_frame < 0 || effect_end_frame < effect_start_frame) return 0;
    int64_t start = song_frame > effect_start_frame ? song_frame : effect_start_frame;
    int64_t end = song_frame + frames;
    if (end > effect_end_frame) end = effect_end_frame;
    if (start >= end) return 1;

    enum { BLOCK_FRAMES = 128 };
    float input[2][BLOCK_FRAMES], dry[2][BLOCK_FRAMES], output[2][BLOCK_FRAMES];
    const float *source[] = {input[0], input[1]};
    float *filtered[] = {dry[0], dry[1]};
    float *mixed[] = {output[0], output[1]};
    unsigned char *data = (unsigned char *)stereo + 2 * sample_bytes * (start - song_frame);
    while (start < end) {
        int count = end - start < BLOCK_FRAMES ? (int)(end - start) : BLOCK_FRAMES;
        if (sample_bytes == 2) {
            const short *pcm = (const short *)data;
            for (int i = 0; i < count; ++i) {
                input[0][i] = pcm[2 * i] * (1.0f / 32768.0f);
                input[1][i] = pcm[2 * i + 1] * (1.0f / 32768.0f);
            }
        } else if (sample_bytes == 3) {
            const unsigned char *pcm = (const unsigned char *)data;
            for (int i = 0; i < count; ++i) {
                input[0][i] = am_decode_pcm24(pcm + 6 * i);
                input[1][i] = am_decode_pcm24(pcm + 6 * i + 3);
            }
        } else {
            const float *pcm = (const float *)data;
            for (int i = 0; i < count; ++i) {
                input[0][i] = pcm[2 * i];
                input[1][i] = pcm[2 * i + 1];
            }
        }
        if (!tahoe_smart_reverb_process(state, sample, send_ramp, (double)start / state->sample_rate,
                                        storage, storage_frames, count, source, filtered, mixed)) return 0;
        if (sample_bytes == 2) {
            short *pcm = (short *)data;
            for (int i = 0; i < count; ++i) {
                pcm[2 * i] = am_encode_pcm16(output[0][i]);
                pcm[2 * i + 1] = am_encode_pcm16(output[1][i]);
            }
        } else if (sample_bytes == 3) {
            unsigned char *pcm = (unsigned char *)data;
            for (int i = 0; i < count; ++i) {
                am_encode_pcm24(pcm + 6 * i, output[0][i]);
                am_encode_pcm24(pcm + 6 * i + 3, output[1][i]);
            }
        } else {
            float *pcm = (float *)data;
            for (int i = 0; i < count; ++i) {
                float left = output[0][i];
                float right = output[1][i];
                pcm[2 * i] = left == left ? left : 0.0f;
                pcm[2 * i + 1] = right == right ? right : 0.0f;
            }
        }
        data += 2 * sample_bytes * count;
        start += count;
    }
    return 1;
}
