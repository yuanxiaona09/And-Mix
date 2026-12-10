#ifndef AM_NEW_TIME_PITCH_PHASE_LOCK_H
#define AM_NEW_TIME_PITCH_PHASE_LOCK_H

typedef struct {
    const float *magnitude;
    float *residual;
    unsigned int *destination;
    unsigned int *peaks;
    unsigned int *starts;
    unsigned int *ends;
    unsigned int strongest_bin;
} AmNewTimePitchBands;

/* All buffers have bin_count elements. bin_count is at least 2;
 * magnitudes and the positive pitch factor are finite. */
unsigned int am_new_time_pitch_lock_phase(AmNewTimePitchBands *bands,
                                         unsigned int bin_count, float pitch);

#endif
