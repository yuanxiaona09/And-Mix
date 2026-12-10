#ifndef AM_NEW_TIME_PITCH_OUTPUT_H
#define AM_NEW_TIME_PITCH_OUTPUT_H

typedef struct {
    float *mid;
    float *side;
    unsigned int capacity;
    unsigned long long published;
    unsigned long long read;
} AmNewTimePitchOutput;

/* Rings must be zeroed before the first hop. Capacity is a power of two.
 * A stereo hop stages both channels before publishing. The caller
 * serializes staging, publication and drains. */
int am_new_time_pitch_output_can_stage(const AmNewTimePitchOutput *output, unsigned int length);
void am_new_time_pitch_output_stage(float *ring, unsigned int capacity,
                                    unsigned long long cursor, const float *window,
                                    const float *pcm, unsigned int length);
void am_new_time_pitch_output_publish(AmNewTimePitchOutput *output, unsigned int frames);
unsigned int am_new_time_pitch_output_drain(AmNewTimePitchOutput *output, float *left, float *right,
                                           unsigned int requested);

#endif
