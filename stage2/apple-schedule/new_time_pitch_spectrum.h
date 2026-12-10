#ifndef AM_NEW_TIME_PITCH_SPECTRUM_H
#define AM_NEW_TIME_PITCH_SPECTRUM_H

typedef struct {
    const float *real;
    const float *imag;
    float *measured_phase;
    const float *previous_synthesis_phase;
    float *magnitude;
    float *residual;
} AmNewTimePitchSpectrum;

/* The split real FFT holds bin_count values per array. Both hops are
 * positive, and the bins contain finite float32 values. */
void am_new_time_pitch_analyze(AmNewTimePitchSpectrum *spectrum, unsigned int bin_count,
                               float reciprocal_window, double input_hop, double output_hop,
                               float pitch);

typedef struct {
    const float *real;
    const float *imag;
    const float *measured_phase;
    float *previous_synthesis_phase;
    const float *residual;
    const unsigned int *destination;
    float *rotation_real;
    float *rotation_imag;
    float *inverse_real;
    float *inverse_imag;
} AmNewTimePitchSynthesis;

/* Scratch and destination arrays have bin_count elements and do not
 * alias the source. Map entries are valid bin indices. Fast mode
 * requires a multiple of four bins. Secondary channels reuse the
 * primary channel's rotation arrays and destination map. */
void am_new_time_pitch_synthesize(AmNewTimePitchSynthesis *spectrum, unsigned int bin_count,
                                  float reciprocal_window, double output_hop,
                                  int fast, int update_rotation);

#endif
