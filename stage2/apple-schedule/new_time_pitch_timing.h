#ifndef AM_NEW_TIME_PITCH_TIMING_H
#define AM_NEW_TIME_PITCH_TIMING_H

typedef struct {
    double nominal_input;
    double working_input;
    double output;
    int debt;
} AmNewTimePitchTiming;

/* Initialize to zero. Window and overlap must be valid NewTimePitch
 * geometry. Rate must be finite and positive. */
void am_new_time_pitch_update_hops(AmNewTimePitchTiming *timing,
                                   unsigned int window, float overlap, double rate);

/* Call when the spectral analysis elects to use the output hop for input. */
void am_new_time_pitch_use_output_hop(AmNewTimePitchTiming *timing);

/* Call when the original transient path enters its compensation tail. */
void am_new_time_pitch_repay_hop_debt(AmNewTimePitchTiming *timing);

#endif
