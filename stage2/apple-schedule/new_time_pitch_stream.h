#ifndef AM_NEW_TIME_PITCH_STREAM_H
#define AM_NEW_TIME_PITCH_STREAM_H

#include "new_time_pitch_render.h"

enum { AM_PITCH_STREAM_BLOCK = 256 };

typedef struct {
    AmNewTimePitchRender render;
    unsigned long long queued;
    unsigned long long consumed;
    unsigned int input_capacity;
    unsigned int channels;
    int ending;
    float input[2][AM_PITCH_MAX_WINDOW * 2];
    float output[2][AM_PITCH_MAX_WINDOW * 2];
    float window_input[2][AM_PITCH_MAX_WINDOW];
    float drain[2][AM_PITCH_STREAM_BLOCK];
} AmNewTimePitchStream;

/* Mono or stereo native-order PCM16. All operations are called on a
 * single playback thread after initialization. */
int am_new_time_pitch_stream_init(AmNewTimePitchStream *stream, unsigned int window,
                                  unsigned int channels);
unsigned int am_new_time_pitch_stream_queue(AmNewTimePitchStream *stream, const short *pcm,
                                            unsigned int frames);

/* Float32 I/O reusing the same render state. Samples are unit-scale [-1, 1];
 * the short entry point converts at the boundary. */
unsigned int am_new_time_pitch_stream_queue_float(AmNewTimePitchStream *stream, const float *pcm,
                                                  unsigned int frames);
/* Renders up to one window at the given rate, returning the input
 * advance or zero on insufficient input or output space. */
unsigned int am_new_time_pitch_stream_process(AmNewTimePitchStream *stream, double rate);
/* Seal the input. Subsequent processing zero-extends short windows but
 * publishes only the output corresponding to real input frames. */
void am_new_time_pitch_stream_finish(AmNewTimePitchStream *stream);
unsigned int am_new_time_pitch_stream_drain(AmNewTimePitchStream *stream, short *pcm,
                                            unsigned int frames);

unsigned int am_new_time_pitch_stream_drain_float(AmNewTimePitchStream *stream, float *pcm,
                                                  unsigned int frames);

#endif
