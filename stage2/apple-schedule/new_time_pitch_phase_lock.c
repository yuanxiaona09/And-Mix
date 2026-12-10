#include "new_time_pitch_phase_lock.h"

unsigned int am_new_time_pitch_lock_phase(AmNewTimePitchBands *bands,
                                         unsigned int bin_count, float pitch) {
    const float *magnitude = bands->magnitude;
    unsigned int strongest = 0;
    for (unsigned int bin = 1; bin < bin_count; ++bin) {
        if (magnitude[bin] > magnitude[strongest]) strongest = bin;
    }
    bands->strongest_bin = strongest;

    float threshold = (float)((double)magnitude[strongest] * 0.004);
    float minimum = 1e10f;
    unsigned int boundary = 0;
    unsigned int count = 0;
    for (unsigned int bin = 2; bin < bin_count - 2;) {
        float value = magnitude[bin];
        if (value < minimum) {
            minimum = value;
            boundary = bin;
        } else if (value > threshold &&
                   value >= magnitude[bin - 1] && value >= magnitude[bin + 1] &&
                   value > magnitude[bin - 2] && value > magnitude[bin + 2]) {
            bands->peaks[count] = bin;
            bands->starts[count] = boundary;
            if (count != 0) bands->ends[count - 1] = boundary - 1;
            boundary = bin + 2;
            minimum = magnitude[boundary];
            ++count;
            bin += 3;
            continue;
        }
        ++bin;
    }
    if (count == 0) {
        bands->peaks[0] = 1;
        count = 1;
    }
    bands->starts[0] = 0;
    bands->ends[count - 1] = bin_count - 1;

    for (unsigned int band = 0; band < count; ++band) {
        unsigned int peak = bands->peaks[band];
        unsigned int offset = (unsigned int)__builtin_fmaf(pitch, (float)peak, 0.5f) - peak;
        float locked_phase = bands->residual[peak];
        for (unsigned int bin = bands->starts[band]; bin <= bands->ends[band]; ++bin) {
            unsigned int shifted = bin + offset;
            bands->destination[bin] = shifted < bin_count ? shifted : 0;
            bands->residual[bin] = locked_phase;
        }
    }
    return count;
}
