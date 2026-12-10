#include "new_time_pitch_spectrum.h"

#pragma STDC FP_CONTRACT OFF

static float measure_phase(float real, float imag) {
    float abs_real = __builtin_fabsf(real);
    float abs_imag = __builtin_fabsf(imag);
    int real_dominates = abs_real > abs_imag;
    float larger = real_dominates ? abs_real : abs_imag;
    if (larger == 0.0f) return 0.0f;

    float ratio = (real_dominates ? abs_imag : abs_real) / larger;
    float phase = __builtin_fmaf(-0x1.643244p-5f, ratio * ratio, ratio * 0x1.590c92p-3f);
    if (!real_dominates) phase = 0.25f - phase;
    phase += real > 0.0f ? 0.0f : -0.5f;
    return real * imag > 0.0f ? phase : -phase;
}

void am_new_time_pitch_analyze(AmNewTimePitchSpectrum *spectrum, unsigned int bin_count,
                               float reciprocal_window, double input_hop, double output_hop,
                               float pitch) {
    float input_increment = reciprocal_window * (float)input_hop;
    float output_increment = reciprocal_window * (pitch * (float)output_hop);
    float inverse_input_increment = 1.0f / input_increment;
    for (unsigned int bin = 0; bin < bin_count; ++bin) {
        float real = spectrum->real[bin];
        float imag = spectrum->imag[bin];
        spectrum->magnitude[bin] = (float)__builtin_sqrt((double)real * real + (double)imag * imag);
        float phase = measure_phase(real, imag);
        float delta = phase - spectrum->measured_phase[bin] - (float)bin * input_increment;
        delta -= __builtin_floorf(delta + 0.5f);
        float increment = __builtin_fmaf(delta * inverse_input_increment, output_increment,
                                         (float)bin * output_increment);
        spectrum->residual[bin] = (spectrum->previous_synthesis_phase[bin] + increment) - phase;
        spectrum->measured_phase[bin] = phase;
    }
}

static float wrap_turns(float turns) {
    return turns - __builtin_floorf(turns + 0.5f);
}

static float approximate_sine(float phase) {
    float base = __builtin_fmaf(8.0f, phase, (-16.0f * phase) * __builtin_fabsf(phase));
    float correction = __builtin_fmaf(__builtin_fabsf(base), base, -base);
    return __builtin_fmaf(0x1.ccccccp-3f, correction, base);
}

void am_new_time_pitch_synthesize(AmNewTimePitchSynthesis *spectrum, unsigned int bin_count,
                                  float reciprocal_window, double output_hop,
                                  int fast, int update_rotation) {
    double reciprocal = reciprocal_window;
    float gain = (float)(output_hop * 1.3333 * reciprocal * reciprocal);
    if (update_rotation) {
        for (unsigned int bin = 0; bin < bin_count; ++bin) {
            float residual = spectrum->residual[bin];
            float phase = wrap_turns(residual);
            spectrum->previous_synthesis_phase[bin] =
                wrap_turns(spectrum->measured_phase[bin] + residual);
            spectrum->rotation_real[bin] = gain * approximate_sine(wrap_turns(phase + 0.25f));
            spectrum->rotation_imag[bin] = gain * approximate_sine(phase);
        }
    }

    for (unsigned int bin = 0; bin < bin_count; ++bin) {
        spectrum->inverse_real[bin] = 0.0f;
        spectrum->inverse_imag[bin] = 0.0f;
    }
    unsigned int block = fast ? 4 : 1;
    for (unsigned int start = fast ? 0 : 1; start < bin_count; start += block) {
        float real[4], imag[4];
        for (unsigned int lane = 0; lane < block; ++lane) {
            unsigned int bin = start + lane;
            unsigned int index = spectrum->destination[bin];
            double xr = spectrum->real[bin];
            double xi = spectrum->imag[bin];
            double yr = spectrum->rotation_real[bin];
            double yi = spectrum->rotation_imag[bin];
            float rotated_real = bin == 0 ? spectrum->real[0] * gain : (float)(xr * yr - xi * yi);
            float rotated_imag = bin == 0 ? spectrum->imag[0] * gain : (float)(xr * yi + xi * yr);
            real[lane] = spectrum->inverse_real[index] + rotated_real;
            imag[lane] = spectrum->inverse_imag[index] + rotated_imag;
        }
        for (unsigned int lane = 0; lane < block; ++lane) {
            unsigned int index = spectrum->destination[start + lane];
            spectrum->inverse_real[index] = real[lane];
            spectrum->inverse_imag[index] = imag[lane];
        }
    }
    spectrum->inverse_real[0] = spectrum->real[0] * gain;
    spectrum->inverse_imag[0] = spectrum->imag[0] * gain;
}
