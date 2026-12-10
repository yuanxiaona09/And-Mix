#include "new_time_pitch_render.h"
#include "new_time_pitch_phase_lock.h"
#include "new_time_pitch_spectrum.h"

#pragma STDC FP_CONTRACT OFF

double cos(double radians);
float atan2f(float y, float x);

int am_new_time_pitch_render_init(AmNewTimePitchRender *render, unsigned int window_length,
                                  float *mid_ring, float *side_ring, unsigned int ring_capacity) {
    if (!render || !mid_ring || window_length < 256 || ring_capacity < window_length ||
        (ring_capacity & (ring_capacity - 1))) return 0;
    if (!am_new_time_pitch_fft_init(&render->fft, window_length, render->roots, render->fft_work)) return 0;
    render->window_length = window_length;
    render->stereo = side_ring != 0;
    render->spectral_last = 0;
    render->timing = (AmNewTimePitchTiming){0};
    render->output = (AmNewTimePitchOutput){mid_ring, side_ring, ring_capacity, 0, 0};
    for (unsigned int frame = 0; frame < ring_capacity; ++frame) {
        mid_ring[frame] = 0.0f;
        if (side_ring) side_ring[frame] = 0.0f;
    }
    for (unsigned int frame = 0; frame < window_length; ++frame) {
        render->window[frame] = (float)(0.5 - 0.5 * cos(6.2831854820251465 * frame / window_length));
        render->previous_pcm[frame] = 0.0f;
    }
    return 1;
}

static void transform_input(AmNewTimePitchRender *render, const float *pcm) {
    for (unsigned int frame = 0; frame < render->window_length; ++frame) {
        render->pcm[frame] = pcm[frame] * render->window[frame];
    }
    am_new_time_pitch_fft_forward(&render->fft, render->pcm, render->real, render->imag);
}

static void stage_channel(AmNewTimePitchRender *render, float *ring) {
    am_new_time_pitch_output_stage(ring, render->output.capacity, render->output.published,
                                   render->window, render->pcm, render->window_length);
}

static void render_spectral(AmNewTimePitchRender *render, const float *mid, const float *side) {
    unsigned int bins = render->window_length / 2;
    float reciprocal = 1.0f / render->window_length;
    if (!render->spectral_last) {
        transform_input(render, render->previous_pcm);
        for (unsigned int bin = 0; bin < bins; ++bin) {
            float phase = atan2f(render->imag[bin], render->real[bin]) * 0.15915493667125702f;
            render->measured[bin] = phase;
            render->predicted[bin] = phase;
        }
    }
    transform_input(render, mid);
    AmNewTimePitchSpectrum analysis = {
        render->real, render->imag, render->measured, render->predicted, render->magnitude, render->residual,
    };
    am_new_time_pitch_analyze(&analysis, bins, reciprocal,
                              render->timing.working_input, render->timing.output, 1.0f);
    AmNewTimePitchBands bands = {
        render->magnitude, render->residual, render->destination,
        render->peaks, render->starts, render->ends, 0,
    };
    am_new_time_pitch_lock_phase(&bands, bins, 1.0f);

    AmNewTimePitchSynthesis synthesis = {
        render->real, render->imag, render->measured, render->predicted, render->residual,
        render->destination, render->rotation_real, render->rotation_imag,
        render->inverse_real, render->inverse_imag,
    };
    am_new_time_pitch_synthesize(&synthesis, bins, reciprocal, render->timing.output, 1, 1);
    am_new_time_pitch_fft_inverse(&render->fft, render->inverse_real, render->inverse_imag, render->pcm);
    stage_channel(render, render->output.mid);
    if (render->stereo) {
        transform_input(render, side);
        am_new_time_pitch_synthesize(&synthesis, bins, reciprocal, render->timing.output, 1, 0);
        am_new_time_pitch_fft_inverse(&render->fft, render->inverse_real, render->inverse_imag, render->pcm);
        stage_channel(render, render->output.side);
    }
}

unsigned int am_new_time_pitch_render_hop(AmNewTimePitchRender *render, const float *mid,
                                         const float *side, double rate) {
    if (!(rate > 0.0 && rate <= 4.0) || !mid || (render->stereo && !side) ||
        !am_new_time_pitch_output_can_stage(&render->output, render->window_length)) return 0;
    AmNewTimePitchTiming timing = render->timing;
    am_new_time_pitch_update_hops(&timing, render->window_length, 8.0f, rate);
    if (timing.working_input < 1.0) return 0;
    render->timing = timing;
    if (timing.nominal_input == timing.output) {
        for (unsigned int frame = 0; frame < render->window_length; ++frame) {
            float prepared = (mid[frame] * render->window[frame]) * (1.0f / 3.0f);
            render->previous_pcm[frame] = prepared;
            render->pcm[frame] = prepared;
        }
        stage_channel(render, render->output.mid);
        if (render->stereo) {
            for (unsigned int frame = 0; frame < render->window_length; ++frame) {
                render->pcm[frame] = (side[frame] * render->window[frame]) * (1.0f / 3.0f);
            }
            stage_channel(render, render->output.side);
        }
        render->spectral_last = 0;
    } else {
        render_spectral(render, mid, side);
        render->spectral_last = 1;
    }
    am_new_time_pitch_output_publish(&render->output, (unsigned int)timing.output);
    return (unsigned int)timing.working_input;
}

unsigned int am_new_time_pitch_render_drain(AmNewTimePitchRender *render, float *left,
                                           float *right, unsigned int frames) {
    return am_new_time_pitch_output_drain(&render->output, left, right, frames);
}

unsigned long long am_new_time_pitch_render_storage_size(void) {
    return sizeof(AmNewTimePitchRender);
}
