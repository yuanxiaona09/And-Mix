#include "new_time_pitch_fft.h"

#pragma STDC FP_CONTRACT OFF

double cos(double radians);
double sin(double radians);

int am_new_time_pitch_fft_init(AmNewTimePitchFft *fft, unsigned int length,
                               AmNewTimePitchComplex *roots, AmNewTimePitchComplex *work) {
    if (!fft || !roots || !work || length < 2 || length > 8192 || (length & (length - 1))) return 0;
    fft->length = length;
    fft->roots = roots;
    fft->work = work;
    double step = -6.28318530717958647693 / length;
    for (unsigned int bin = 0; bin < length / 2; ++bin) {
        double angle = step * bin;
        roots[bin] = (AmNewTimePitchComplex){cos(angle), sin(angle)};
    }
    return 1;
}

static void transform(AmNewTimePitchFft *fft, int inverse) {
    unsigned int length = fft->length;
    AmNewTimePitchComplex *work = fft->work;
    for (unsigned int index = 1, reversed = 0; index < length; ++index) {
        unsigned int bit = length >> 1;
        while (reversed & bit) {
            reversed ^= bit;
            bit >>= 1;
        }
        reversed ^= bit;
        if (index < reversed) {
            AmNewTimePitchComplex saved = work[index];
            work[index] = work[reversed];
            work[reversed] = saved;
        }
    }

    for (unsigned int width = 2; width <= length; width *= 2) {
        unsigned int half = width / 2;
        unsigned int stride = length / width;
        for (unsigned int start = 0; start < length; start += width) {
            for (unsigned int bin = 0; bin < half; ++bin) {
                AmNewTimePitchComplex *even = &work[start + bin];
                AmNewTimePitchComplex *odd = even + half;
                AmNewTimePitchComplex root = fft->roots[bin * stride];
                if (inverse) root.imag = -root.imag;
                double re = root.real * odd->real - root.imag * odd->imag;
                double im = root.real * odd->imag + root.imag * odd->real;
                *odd = (AmNewTimePitchComplex){even->real - re, even->imag - im};
                *even = (AmNewTimePitchComplex){even->real + re, even->imag + im};
            }
        }
    }
}

void am_new_time_pitch_fft_forward(AmNewTimePitchFft *fft, const float *pcm,
                                  float *real, float *imag) {
    unsigned int half = fft->length / 2;
    for (unsigned int frame = 0; frame < fft->length; ++frame) {
        fft->work[frame] = (AmNewTimePitchComplex){pcm[frame], 0.0};
    }
    transform(fft, 0);
    for (unsigned int bin = 0; bin < half; ++bin) {
        real[bin] = (float)(2.0 * fft->work[bin].real);
        imag[bin] = (float)(2.0 * fft->work[bin].imag);
    }
    imag[0] = (float)(2.0 * fft->work[half].real);
}

void am_new_time_pitch_fft_inverse(AmNewTimePitchFft *fft, const float *real,
                                  const float *imag, float *pcm) {
    unsigned int length = fft->length;
    unsigned int half = length / 2;
    fft->work[0] = (AmNewTimePitchComplex){real[0], 0.0};
    fft->work[half] = (AmNewTimePitchComplex){imag[0], 0.0};
    for (unsigned int bin = 1; bin < half; ++bin) {
        fft->work[bin] = (AmNewTimePitchComplex){real[bin], imag[bin]};
        fft->work[length - bin] = (AmNewTimePitchComplex){real[bin], -imag[bin]};
    }
    transform(fft, 1);
    for (unsigned int frame = 0; frame < length; ++frame) {
        pcm[frame] = (float)fft->work[frame].real;
    }
}
