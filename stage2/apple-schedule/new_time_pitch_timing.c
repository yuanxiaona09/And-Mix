#include "new_time_pitch_timing.h"

void am_new_time_pitch_update_hops(AmNewTimePitchTiming *timing,
                                  unsigned int window, float overlap, double rate) {
    double output = __builtin_floor((double)window / (double)overlap + 0.5);
    double nominal_input = __builtin_floor(__builtin_fma(output, rate, 0.5));
    timing->working_input += nominal_input - timing->nominal_input;
    timing->nominal_input = nominal_input;
    timing->output = output;
}

void am_new_time_pitch_use_output_hop(AmNewTimePitchTiming *timing) {
    timing->working_input = timing->output;
    timing->debt = (int)(timing->output + (double)timing->debt - timing->nominal_input);
}

void am_new_time_pitch_repay_hop_debt(AmNewTimePitchTiming *timing) {
    int cap = (int)(timing->nominal_input * 0.25);
    int repayment = timing->debt;
    if (repayment < -cap) repayment = -cap;
    if (repayment > cap) repayment = cap;
    timing->working_input = timing->nominal_input - (double)repayment;
    timing->debt -= repayment;
}
