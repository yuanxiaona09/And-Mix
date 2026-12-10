#ifndef AM_NEW_TIME_PITCH_RENDER_H
#define AM_NEW_TIME_PITCH_RENDER_H

#include "new_time_pitch_fft.h"
#include "new_time_pitch_output.h"
#include "new_time_pitch_timing.h"

enum { AM_PITCH_MAX_WINDOW = 8192, AM_PITCH_MAX_BINS = AM_PITCH_MAX_WINDOW / 2 };

typedef struct {
    AmNewTimePitchFft fft;
    AmNewTimePitchTiming timing;
    AmNewTimePitchOutput output;
    unsigned int window_length;
    int stereo;
    int spectral_last;
    float window[AM_PITCH_MAX_WINDOW];
    float pcm[AM_PITCH_MAX_WINDOW];
    float previous_pcm[AM_PITCH_MAX_WINDOW];
    float measured[AM_PITCH_MAX_BINS];
    float predicted[AM_PITCH_MAX_BINS];
    float magnitude[AM_PITCH_MAX_BINS];
    float residual[AM_PITCH_MAX_BINS];
    unsigned int destination[AM_PITCH_MAX_BINS];
    unsigned int peaks[AM_PITCH_MAX_BINS];
    unsigned int starts[AM_PITCH_MAX_BINS];
    unsigned int ends[AM_PITCH_MAX_BINS];
    float real[AM_PITCH_MAX_BINS], imag[AM_PITCH_MAX_BINS];
    float rotation_real[AM_PITCH_MAX_BINS], rotation_imag[AM_PITCH_MAX_BINS];
    float inverse_real[AM_PITCH_MAX_BINS], inverse_imag[AM_PITCH_MAX_BINS];
    AmNewTimePitchComplex roots[AM_PITCH_MAX_BINS];
    AmNewTimePitchComplex fft_work[AM_PITCH_MAX_WINDOW];
} AmNewTimePitchRender;

/* Initialize caller-owned storage off the audio thread. Window length
 * is the result of the original geometry selection. The ring capacity
 * must be a power of two and at least one window. */
int am_new_time_pitch_render_init(AmNewTimePitchRender *render, unsigned int window_length,
                                  float *mid_ring, float *side_ring, unsigned int ring_capacity);

/* Input contains one full planar window at the current cursor. Stereo
 * uses normalized M/S. Returns the input advance in frames, or zero if
 * rate or storage preflight fails. Callers own input and output pacing. */
unsigned int am_new_time_pitch_render_hop(AmNewTimePitchRender *render, const float *mid,
                                         const float *side, double rate);

unsigned int am_new_time_pitch_render_drain(AmNewTimePitchRender *render, float *left,
                                           float *right, unsigned int frames);
unsigned long long am_new_time_pitch_render_storage_size(void);

#endif
