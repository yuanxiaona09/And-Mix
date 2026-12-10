#pragma once

#include <stddef.h>
#include <stdint.h>

struct tahoe_reverb_delay {
    float *samples;
    float history_gain;
    float ring_gain;
    float history;
    uint32_t mask;
    uint32_t read_frame;
    uint32_t write_frame;
};

struct tahoe_reverb_stereo {
    float wet_fraction;
    float wet_gain;
    float current_gain;
    float previous_gain;
    float previous_left;
    float previous_right;
    struct tahoe_reverb_delay delay[16];
};

struct tahoe_reverb_block {
    struct tahoe_reverb_stereo stereo;
    uint32_t generation;
    int initialized;
    float normalized_wet_gain;
};

size_t tahoe_reverb_stereo_layout(uint32_t frames[16], double rate, float minimum,
                                 float maximum, uint32_t seed);
size_t tahoe_reverb_stereo_storage_frames(const uint32_t frames[16]);
int tahoe_reverb_stereo_process(struct tahoe_reverb_block *block, size_t frames,
                                 const float *left, const float *right,
                                 float *left_out, float *right_out,
                                 int bypass, uint32_t generation,
                                 const uint32_t lengths[16], double rate,
                                 float *storage, size_t storage_frames,
                                 float low_decay, float high_decay,
                                 float wet_percent, float gain_db);
