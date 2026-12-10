#ifndef AM_NEW_TIME_PITCH_FFT_H
#define AM_NEW_TIME_PITCH_FFT_H

typedef struct {
    double real;
    double imag;
} AmNewTimePitchComplex;

typedef struct {
    unsigned int length;
    AmNewTimePitchComplex *roots;
    AmNewTimePitchComplex *work;
} AmNewTimePitchFft;

/* Length must be a power of two from 2 through 8192. Caller supplies
 * length/2 roots and length scratch elements. Initialize off the audio thread. */
int am_new_time_pitch_fft_init(AmNewTimePitchFft *fft, unsigned int length,
                               AmNewTimePitchComplex *roots, AmNewTimePitchComplex *work);

/* Real FFT convention: forward output is twice the unscaled DFT.
 * DC is real[0], Nyquist is imag[0]. Inverse output is unnormalized. */
void am_new_time_pitch_fft_forward(AmNewTimePitchFft *fft, const float *pcm,
                                  float *real, float *imag);
void am_new_time_pitch_fft_inverse(AmNewTimePitchFft *fft, const float *real,
                                  const float *imag, float *pcm);

#endif
