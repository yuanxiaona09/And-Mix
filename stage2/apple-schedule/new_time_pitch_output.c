#include "new_time_pitch_output.h"

#pragma STDC FP_CONTRACT OFF

int am_new_time_pitch_output_can_stage(const AmNewTimePitchOutput *output, unsigned int length) {
    unsigned long long pending = output->published - output->read;
    return length <= output->capacity && pending <= output->capacity - length;
}

void am_new_time_pitch_output_stage(float *ring, unsigned int capacity,
                                    unsigned long long cursor, const float *window,
                                    const float *pcm, unsigned int length) {
    unsigned int mask = capacity - 1;
    for (unsigned int frame = 0; frame < length; ++frame) {
        unsigned int index = (unsigned int)(cursor + frame) & mask;
        ring[index] = __builtin_fmaf(window[frame], pcm[frame], ring[index]);
    }
}

void am_new_time_pitch_output_publish(AmNewTimePitchOutput *output, unsigned int frames) {
    output->published += frames;
}

unsigned int am_new_time_pitch_output_drain(AmNewTimePitchOutput *output, float *left, float *right,
                                           unsigned int requested) {
    unsigned long long pending = output->published - output->read;
    unsigned int count = pending < requested ? (unsigned int)pending : requested;
    unsigned int mask = output->capacity - 1;
    const float stereo_gain = 0x1.6a09e6p-1f;
    for (unsigned int frame = 0; frame < count; ++frame) {
        unsigned int index = (unsigned int)(output->read + frame) & mask;
        float mid = output->mid[index];
        output->mid[index] = 0.0f;
        if (output->side) {
            float side = output->side[index];
            output->side[index] = 0.0f;
            left[frame] = (mid + side) * stereo_gain;
            right[frame] = (mid - side) * stereo_gain;
        } else {
            left[frame] = mid;
        }
    }
    output->read += count;
    return count;
}
