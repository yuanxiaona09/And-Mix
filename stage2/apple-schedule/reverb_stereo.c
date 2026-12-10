#include "reverb_stereo.h"

#pragma clang fp contract(off)

extern double pow(double base, double exponent);

static uint32_t next_prime(uint32_t frames) {
    if (frames <= 2) return 2;
    for (uint32_t candidate = frames | 1u;; candidate += 2) {
        uint32_t divisor = 3;
        while (divisor <= candidate / divisor && candidate % divisor != 0) divisor += 2;
        if (divisor > candidate / divisor) return candidate;
    }
}

/* Tahoe libsystem_c srandom/random, default 31-word state with separation 3.
 * Keep the state local so preparing a transition cannot affect the app's RNG.
 */
void tahoe_reverb_stereo_draws(uint32_t seed, uint32_t draws[14]) {
    uint32_t state[31] = {seed};
    for (size_t i = 1; i < 31; ++i) {
        int32_t previous = (int32_t)state[i - 1];
        if (previous == 0) previous = 123459876;
        int32_t value = (int32_t)((int64_t)previous * 16807 % 2147483647);
        if (value < 0) value += 2147483647;
        state[i] = (uint32_t)value;
    }
    for (size_t i = 0; i < 310 + 14; ++i) {
        size_t front = (i + 3) % 31;
        state[front] += state[i % 31];
        if (i >= 310) draws[i - 310] = state[front] >> 1;
    }
}

/* CoreAudio 0x103e7c. The draws are the 14 successive Darwin random() values. */
void tahoe_reverb_stereo_lengths(uint32_t frames[16], double rate, float minimum,
                                 float maximum, const uint32_t draws[14]) {
    double spacing = pow((double)(maximum / minimum), 1.0 / 15.0);
    frames[0] = next_prime((uint32_t)__builtin_fma(rate, (double)minimum, 0.5));
    frames[15] = next_prime((uint32_t)__builtin_fma(rate, (double)maximum, 0.5));
    double seconds = minimum;
    for (size_t i = 1; i < 15; ++i) {
        seconds *= spacing;
        double jitter = ((double)draws[i - 1] / 2147483647.0 - 0.5) * 0.8;
        float adjusted = (float)(seconds * pow(spacing, jitter));
        frames[i] = next_prime((uint32_t)__builtin_fma(rate, (double)adjusted, 0.5));
    }
    for (size_t i = 1; i < 16; ++i) {
        if (frames[i] == frames[i - 1]) frames[i] = next_prime(frames[i] + 1);
    }
}

/* CoreAudio 0x103e08. Each ring must already have mask + 1 allocated samples. */
void tahoe_reverb_stereo_reset(struct tahoe_reverb_stereo *state, const uint32_t frames[16]) {
    for (size_t i = 0; i < 16; ++i) {
        struct tahoe_reverb_delay *delay = &state->delay[i];
        for (size_t j = 0; j <= delay->mask; ++j) delay->samples[j] = 0.0f;
        delay->read_frame = -frames[i] & delay->mask;
        delay->write_frame = 0;
        delay->history = 0.0f;
    }
    state->previous_left = 0.0f;
    state->previous_right = 0.0f;
}

/* CoreAudio 0x104a0c–0x104a24. Frames are the prime lengths produced above. */
static uint32_t ring_capacity(uint32_t frames) {
    return 1u << (32 - __builtin_clz(frames - 1));
}

size_t tahoe_reverb_stereo_storage_frames(const uint32_t frames[16]) {
    size_t total = 0;
    for (size_t i = 0; i < 16; ++i) total += ring_capacity(frames[i]);
    return total;
}

/* Prepare outside the render thread. The caller owns the contiguous storage. */
int tahoe_reverb_stereo_prepare(struct tahoe_reverb_stereo *state,
                               const uint32_t frames[16], double rate,
                               float *storage, size_t storage_frames,
                               double delay_seconds[16]) {
    if (storage_frames < tahoe_reverb_stereo_storage_frames(frames)) return 0;
    for (size_t i = 0; i < 16; ++i) {
        uint32_t capacity = ring_capacity(frames[i]);
        state->delay[i].samples = storage;
        state->delay[i].mask = capacity - 1;
        delay_seconds[i] = (double)frames[i] / rate; /* 0x104ac4–0x104ad0 */
        storage += capacity;
    }
    tahoe_reverb_stereo_reset(state, frames);
    return 1;
}

/* CoreAudio 0x103fdc–0x104108. Delay lengths are in seconds. */
void tahoe_reverb_stereo_decay(struct tahoe_reverb_stereo *state,
                              const double delay_seconds[16], float low_decay,
                              float high_decay, float output_gain) {
    float shorter = high_decay > low_decay ? low_decay : high_decay;
    double ratio = (double)(low_decay / shorter);
    double damping = 1.0 - ratio * ratio;
    float total = 0.0f;
    for (size_t i = 0; i < 16; ++i) {
        double exponent = (delay_seconds[i] * -3.0) / (double)low_decay;
        double decay = __builtin_fmax(pow(10.0, exponent), 0.0001);
        double history_gain = damping * (exponent * 0.575646273248512);
        if (history_gain > 0.99) history_gain = 0.99;
        double ring_gain = decay * (1.0 - history_gain);
        state->delay[i].history_gain = (float)history_gain;
        state->delay[i].ring_gain = (float)(ring_gain * 0.25);
        total += state->delay[i].ring_gain;
    }
    state->wet_gain = (1.0f / total) * output_gain;
    double shorter_ratio = (double)(shorter / low_decay);
    float projection = (float)((1.0 - shorter_ratio) / (shorter_ratio + 1.0));
    state->current_gain = (float)(1.0 / (1.0 - (double)projection));
    state->previous_gain = -(projection * state->current_gain);
}

/* CoreAudio 0x103a40–0x103ab8. Parameter 1 is in dB, parameter 0 in percent. */
void tahoe_reverb_stereo_mix(struct tahoe_reverb_stereo *state, float wet_percent,
                            float gain_db, float normalized_wet_gain) {
    float gain_exponent = gain_db * 0.05f;
    state->wet_gain = (float)pow(10.0, gain_exponent) * normalized_wet_gain;
    state->wet_fraction = wet_percent * 0.01f;
}

size_t tahoe_reverb_stereo_layout(uint32_t frames[16], double rate, float minimum,
                                 float maximum, uint32_t seed) {
    uint32_t draws[14];
    tahoe_reverb_stereo_draws(seed, draws);
    tahoe_reverb_stereo_lengths(frames, rate, minimum, maximum, draws);
    return tahoe_reverb_stereo_storage_frames(frames);
}

int tahoe_reverb_stereo_initialize(struct tahoe_reverb_stereo *state,
                                   const uint32_t frames[16], double rate,
                                   float *storage, size_t storage_frames,
                                   float low_decay, float high_decay,
                                   float wet_percent, float gain_db) {
    double seconds[16];
    if (!tahoe_reverb_stereo_prepare(state, frames, rate, storage, storage_frames,
                                     seconds)) return 0;
    tahoe_reverb_stereo_decay(state, seconds, low_decay, high_decay, 1.0f);
    tahoe_reverb_stereo_mix(state, wet_percent, gain_db, state->wet_gain);
    return 1;
}

/* CoreAudio 25A354 arm64e, 0x104150–0x104398. State is initialized by the caller. */
void tahoe_reverb_stereo_render(struct tahoe_reverb_stereo *state, size_t frames,
                               const float *left, const float *right,
                               float *left_out, float *right_out) {
    for (size_t frame = 0; frame < frames; ++frame) {
        float lanes[16];
        for (size_t i = 0; i < 16; ++i) {
            struct tahoe_reverb_delay *delay = &state->delay[i];
            float read = delay->samples[delay->read_frame++ & delay->mask];
            lanes[i] = read * delay->ring_gain + delay->history_gain * delay->history;
            delay->history = lanes[i];
        }
        for (size_t span = 1; span < 16; span *= 2) {
            for (size_t group = 0; group < 16; group += 2 * span) {
                for (size_t i = group; i < group + span; ++i) {
                    float a = lanes[i];
                    float b = lanes[i + span];
                    lanes[i] = a + b;
                    lanes[i + span] = a - b;
                }
            }
        }
        float wet_left = (lanes[1] * state->current_gain
                          + state->previous_gain * state->previous_left) * state->wet_gain;
        float wet_right = (lanes[2] * state->current_gain
                           + state->previous_gain * state->previous_right) * state->wet_gain;
        state->previous_left = lanes[1];
        state->previous_right = lanes[2];
        float dry_left = left[frame];
        float dry_right = right[frame];
        left_out[frame] = dry_left + (wet_left - dry_left) * state->wet_fraction;
        right_out[frame] = dry_right + (wet_right - dry_right) * state->wet_fraction;
        float excitation = (dry_left + dry_right) * 0.5f;
        for (size_t i = 0; i < 16; ++i) {
            struct tahoe_reverb_delay *delay = &state->delay[i];
            delay->samples[delay->write_frame++ & delay->mask] = excitation + lanes[i];
        }
    }
}

/* The caller prepares the layout and storage for a new generation off-thread.
 * Match the planar stereo branch at 0x103700: bypass copies audio without
 * consuming a pending parameter generation or advancing any delay cursor.
 */
int tahoe_reverb_stereo_process(struct tahoe_reverb_block *block, size_t frames,
                                 const float *left, const float *right,
                                 float *left_out, float *right_out,
                                 int bypass, uint32_t generation,
                                 const uint32_t lengths[16], double rate,
                                 float *storage, size_t storage_frames,
                                 float low_decay, float high_decay,
                                 float wet_percent, float gain_db) {
    if (bypass) {
        for (size_t i = 0; i < frames; ++i) {
            float dry_left = left[i];
            float dry_right = right[i];
            left_out[i] = dry_left;
            right_out[i] = dry_right;
        }
        return 1;
    }
    if (!block->initialized) {
        double seconds[16];
        if (!tahoe_reverb_stereo_prepare(&block->stereo, lengths, rate, storage,
                                         storage_frames, seconds)) return 0;
        tahoe_reverb_stereo_decay(&block->stereo, seconds, low_decay, high_decay, 1.0f);
        block->normalized_wet_gain = block->stereo.wet_gain;
        block->generation = generation;
        block->initialized = 1;
    } else if (block->generation != generation) {
        /* FUN_000fd4e8 re-runs the decay/length stage on a parameter
         * generation change without discarding the delay-line history. Only the
         * decay coefficient set is recomputed here; a caller that changed the
         * prime lengths has already re-prepared the rings. */
        double seconds[16];
        for (size_t i = 0; i < 16; ++i) seconds[i] = (double)lengths[i] / rate;
        tahoe_reverb_stereo_decay(&block->stereo, seconds, low_decay, high_decay, 1.0f);
        block->normalized_wet_gain = block->stereo.wet_gain;
        block->generation = generation;
    }
    tahoe_reverb_stereo_mix(&block->stereo, wet_percent, gain_db,
                           block->normalized_wet_gain);
    tahoe_reverb_stereo_render(&block->stereo, frames, left, right, left_out, right_out);
    return 1;
}
