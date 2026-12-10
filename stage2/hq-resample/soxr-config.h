#ifndef SOXR_CONFIG_H
#define SOXR_CONFIG_H

#define HAVE_SINGLE_PRECISION 1
#define HAVE_DOUBLE_PRECISION 1
#define HAVE_AVFFT            0
#define HAVE_SIMD             0
#define HAVE_FENV_H           0
#define HAVE_LRINT            1
#define WORDS_BIGENDIAN       0

#define WITH_CR32             1
#define WITH_CR64             1
#define WITH_CR32S            0
#define WITH_CR64S            0
#define WITH_VR32             0
#define WITH_OPENMP           0
#define WITH_LSR_BINDINGS     0
#define WITH_PFFFT            0

#include <limits.h>
#include <stdint.h>
#include <stdbool.h>

#endif
