#include "apple_schedule.h"
#include "new_time_pitch_timing.h"
#include "new_time_pitch_fft.h"
#include "new_time_pitch_output.h"
#include "new_time_pitch_render.h"
#include "new_time_pitch_stream.h"
#include "smart_reverb_return.h"

_Static_assert(sizeof(AmAppleTimeStretchingStep) == 48, "Apple step size");
_Static_assert(__builtin_offsetof(AmAppleTimeStretchingStep, stretched_song) == 16,
               "Apple stretchedSongTime layout");
_Static_assert(__builtin_offsetof(AmAppleTimeStretchingStep, transition) == 32,
               "Apple transitionTime layout");

double log(double value);
double sin(double value);
double cos(double value);
double pow(double base, double exponent);
double exp(double value);
double sqrt(double value);
long am_smoke_write(const char *buffer, unsigned long length);
long am_smoke_cpu_clock(long time[2]);

static double power10(double exponent) {
    return pow(10.0, exponent);
}

static int smart_reverb_return_smoke(const AmAppleSmartReverbSample *sample,
                                     const AmAppleAutomationRamp *ramp) {
    enum { FRAMES = 4096, CAPACITY = 16 * 8192 };
    static struct tahoe_smart_reverb_return state;
    static float storage[CAPACITY], impulse[FRAMES], dry_left[FRAMES], dry_right[FRAMES];
    static float left[FRAMES], right[FRAMES];
    static float send_left[FRAMES], send_right[FRAMES];
    const AmAppleFilterMath math = {power10, cos, sin};
    const size_t needed = tahoe_smart_reverb_return_layout(&state, 8000.0, sample, &math);
    if (needed == 0 || needed > CAPACITY) return 0;
    impulse[0] = 0.5f;
    dry_left[0] = 0.25f;
    dry_right[0] = -0.25f;
    const float *input[] = {impulse, impulse};
    float *send_buffer[] = {send_left, send_right};
    tahoe_smart_reverb_send(ramp, 18.5, 8000.0, FRAMES, input, send_buffer);
    if (send_left[0] != 0.1875f || send_right[0] != 0.1875f) return 0;
    const float *send[] = {send_left, send_right};
    const float *dry[] = {dry_left, dry_right};
    float *output[] = {left, right};
    if (!tahoe_smart_reverb_return_process(&state, sample, storage, needed, FRAMES,
                                          send, dry, output)) return 0;
    if (left[0] != dry_left[0] || right[0] != dry_right[0]) return 0;
    float left_peak = 0.0f, right_peak = 0.0f;
    for (int i = 1; i < FRAMES; ++i) {
        if (!__builtin_isfinite(left[i]) || !__builtin_isfinite(right[i])) return 0;
        left_peak = __builtin_fmaxf(left_peak, __builtin_fabsf(left[i]));
        right_peak = __builtin_fmaxf(right_peak, __builtin_fabsf(right[i]));
    }
    if (!(left_peak > 0.0001f && right_peak > 0.0001f)) return 0;

    static struct tahoe_smart_reverb_return graph;
    if (tahoe_smart_reverb_return_layout(&graph, 8000.0, sample, &math) != needed) return 0;
    float *filtered[] = {dry_left, dry_right};
    if (!tahoe_smart_reverb_process(&graph, sample, ramp, 18.5, storage, needed,
                                    FRAMES, input, filtered, output)) return 0;
    if (!(dry_left[0] > 0.0f && dry_left[0] < impulse[0]) ||
        dry_left[0] != dry_right[0] || left[0] != dry_left[0] ||
        right[0] != dry_right[0]) return 0;
    int heard_return = 0;
    for (int i = 1; i < FRAMES; ++i) {
        if (left[i] != dry_left[i] && right[i] != dry_right[i]) heard_return = 1;
    }
    if (!heard_return) return 0;

    static struct tahoe_smart_reverb_return windowed;
    if (tahoe_smart_reverb_return_layout(&windowed, 8000.0, sample, &math) != needed) return 0;
    enum { PCM_FRAMES = 270, EFFECT_FRAMES = 257 };
    const int64_t effect_start = 140000;
    float pcm[2 * PCM_FRAMES];
    for (int i = 0; i < 2 * PCM_FRAMES; ++i) pcm[i] = 0.25f;
    if (!tahoe_smart_reverb_pcm(&windowed, sample, ramp, storage, needed, pcm,
                                PCM_FRAMES, sizeof(float), effect_start - 5, effect_start,
                                effect_start + EFFECT_FRAMES)) return 0;
    if (windowed.reverb.stereo.delay[0].write_frame != EFFECT_FRAMES ||
        pcm[10] == 0.25f || pcm[11] != pcm[10]) return 0;
    for (int i = 0; i < PCM_FRAMES; ++i) {
        if (i >= 5 && i < 5 + EFFECT_FRAMES) continue;
        if (pcm[2 * i] != 0.25f || pcm[2 * i + 1] != 0.25f) return 0;
    }
    return 1;
}

static void write_render_timing(const char *label, unsigned long length, unsigned long elapsed_ns) {
    char digits[24];
    unsigned long start = sizeof(digits);
    digits[--start] = '\n';
    do {
        digits[--start] = '0' + elapsed_ns % 10;
        elapsed_ns /= 10;
    } while (elapsed_ns != 0);
    am_smoke_write(label, length);
    am_smoke_write(digits + start, sizeof(digits) - start);
}

int am_apple_schedule_smoke(void) {
    const AmAppleTimeStretchingStep step = {{7.0, 8.125}, {31.0, 32.0}, {40.0, 40.5}};
    const AmAppleTimeStretchingStep slower = {{7.0, 7.75}, {31.0, 32.0}, {40.0, 40.5}};
    const AmAppleTimeStretchingStep zero = {{7.0, 8.0}, {31.0, 31.0}, {40.0, 40.5}};
    const AmAppleTimeStretchingStep reverse = {{7.0, 8.0}, {32.0, 31.0}, {40.0, 40.5}};
    if (am_apple_playback_rate(&step) != 1.125) return 1;
    if (am_apple_playback_rate(&slower) != 0.75) return 2;
    if (am_apple_playback_rate(&zero) != 0.0) return 3;
    if (am_apple_playback_rate(&reverse) != 0.0) return 4;
    if (am_apple_default_step_duration() != 0.2) return 5;
    if (am_apple_min_step_duration() != 0.0001) return 6;
    if (am_apple_max_step_duration() != 1.0) return 7;

    AmAppleTimeStretchingStep copy;
    am_apple_copy_time_range(&step, &copy);
    if (copy.song.start != 7.0 || copy.song.end != 8.125 ||
        copy.stretched_song.start != 31.0 || copy.stretched_song.end != 32.0 ||
        copy.transition.start != 40.0 || copy.transition.end != 40.5) return 8;

    const AmAppleTimeStretchingStep tail = {{8.125, 9.125}, {32., 33.}, {40.5, 41.0}};
    const AmAppleTimeStretchingStep out_steps[] = {step, tail};
    const AmAppleScheduleLane outgoing = {out_steps, 2};
    const AmAppleScheduleLane incoming = {&slower, 1};
    const AmAppleScheduleLane empty = {0, 0};
    const AmAppleTimeStretchingStep overlap[] = {step, slower};
    if (!am_apple_validate_lane(outgoing) || !am_apple_validate_lane(incoming) ||
        !am_apple_validate_lane(empty)) return 9;
    if (am_apple_validate_lane((AmAppleScheduleLane){overlap, 2}) ||
        am_apple_validate_lane((AmAppleScheduleLane){&zero, 1}) ||
        am_apple_validate_lane((AmAppleScheduleLane){0, 1})) return 10;

    AmAppleDualSelection selection;
    if (am_apple_select_dual(outgoing, incoming, 40.0, &selection) != 3 ||
        selection.outgoing.rate != 1.125 || selection.incoming.rate != 0.75) return 11;
    if (am_apple_select_dual(outgoing, incoming, 40.5, &selection) != AM_APPLE_OUTGOING ||
        selection.outgoing.range.song.start != 8.125 || selection.outgoing.rate != 1.0) return 12;
    if (am_apple_select_dual(outgoing, incoming, 39.99, &selection) ||
        am_apple_select_dual(outgoing, incoming, 41.0, &selection) ||
        am_apple_select_dual(outgoing, incoming, __builtin_nan(""), &selection)) return 13;
    if (am_apple_select_dual(empty, incoming, 40.25, &selection) != AM_APPLE_INCOMING) return 14;
    const double anchors[] = {0.0, 0.125, 0.5, 0.625, 1.0};
    double boundaries[5];
    unsigned long count;
    if (am_apple_generate_boundaries(anchors, 5, 0.25, boundaries, 5, &count) ||
        count != 5 || boundaries[0] != 0.0 || boundaries[1] != 0.25 ||
        boundaries[2] != 0.5 || boundaries[3] != 0.75 || boundaries[4] != 1.0) return 15;
    if (am_apple_generate_boundaries(anchors, 2, 0.25, boundaries, 5, &count) ||
        count != 0) return 16;
    if (am_apple_generate_boundaries(anchors, 5, 0.25, boundaries, 4, &count) !=
        AM_APPLE_TIMELINE_CAPACITY || count != 0) return 17;
    const double duplicate[] = {0.0, 0.5, 0.5};
    if (am_apple_generate_boundaries(duplicate, 3, 0.25, boundaries, 5, &count) !=
        AM_APPLE_TIMELINE_INVALID || count != 0) return 18;
    double preferred[] = {1.0, -0.0, 0.5, 0.0};
    if (am_apple_prepare_lane_anchors(preferred, preferred, &count) || count != 3 ||
        !__builtin_signbit(preferred[0]) || preferred[1] != 0.5 ||
        preferred[2] != 1.0) return 101;
    preferred[3] = __builtin_nan("");
    if (am_apple_prepare_lane_anchors(preferred, boundaries, &count) !=
        AM_APPLE_TIMELINE_INVALID || count != 0) return 102;

    const AmApplePlaybackPoint points[] = {
        {7.0, 31.0, 40.0}, {8.125, 32.0, 40.5}, {9.125, 33.0, 41.0},
    };
    AmAppleTimeStretchingStep packed[2];
    if (am_apple_pack_steps(points, 3, packed, 2, &count) || count != 2) return 19;
    if (am_apple_select_dual((AmAppleScheduleLane){packed, count}, incoming, 40.25,
        &selection) != 3 || selection.outgoing.rate != 1.125 ||
        selection.incoming.rate != 0.75 || selection.outgoing.range.stretched_song.end != 32.0) return 20;
    const AmAppleClockOrigin clock_origin = {{10.0, 2.0, 5.0}, {0}};
    const AmAppleRateRamp span_ramp = {2.0, 2.0, {10.0, 14.0}, {0}};
    const AmAppleClockMath span_math = {log, exp};
    double measured_span;
    if (am_apple_measure_stretched_span((AmAppleTimeRange){9.0, 14.0}, &clock_origin,
        &span_ramp, &span_math, &measured_span) || measured_span != 3.0 ||
        am_apple_measure_stretched_span((AmAppleTimeRange){9.0, 14.0}, &clock_origin,
        0, 0, &measured_span) || measured_span != 5.0) return 105;
    const AmAppleRateRamp ramp = {1.0, 2.0, {11.0, 13.0}, {0}};
    const AmAppleClockMath math = {log, exp};
    AmApplePlaybackPoint point;
    am_apple_map_point(&clock_origin, &ramp, &math, 7.0, &point);
    if (!(point.song > 12.2974 && point.song < 12.2975) ||
        point.stretched_song != 4.0 || point.transition != 7.0) return 21;
    const double clock_anchors[] = {4.0, 8.0};
    double clock_edges[5];
    if (am_apple_generate_boundaries(clock_anchors, 2, 1.0, clock_edges, 5, &count)
        || count != 5) return 27;
    AmApplePlaybackPoint clock_points[5];
    if (am_apple_evaluate_boundaries(&clock_origin, &ramp, &math,
        clock_edges, 5, clock_points)) return 22;
    if (clock_points[0].song != 9.0 || clock_points[0].stretched_song != 1.0 ||
        clock_points[2].song != 11.0 || clock_points[2].transition != 6.0) return 23;
    const AmAppleRateRamp unit_ramp = {1.0, 1.0, {11.0, 13.0}, {0}};
    AmApplePlaybackPoint other_points[5];
    if (am_apple_evaluate_boundaries(&clock_origin, &unit_ramp, &math,
        clock_edges, 5, other_points)) return 24;
    AmAppleTimeStretchingStep first_lane[4];
    AmAppleTimeStretchingStep second_lane[4];
    unsigned long first_count;
    unsigned long second_count;
    if (am_apple_pack_steps(clock_points, 5, first_lane, 4, &first_count) ||
        am_apple_pack_steps(other_points, 5, second_lane, 4, &second_count)) return 25;
    if (am_apple_select_dual((AmAppleScheduleLane){first_lane, first_count},
        (AmAppleScheduleLane){second_lane, second_count}, 6.5, &selection) != 3 ||
        !(selection.outgoing.rate > 1.2974 && selection.outgoing.rate < 1.2975) ||
        selection.incoming.rate != 1.0) return 26;
    const AmApplePlaybackPoint sample_times[] = {
        {-1.0, 0.0, 1.0}, {0.5, 2.0, 3.0}, {1.0, 4.0, 5.0}, {3.0, 6.0, 7.0},
    };
    const AmAppleAutomationPoint gain_points[] = {
        {1.0, 0.0, 128}, {0.25, 1.0, 128}, {0.75, 1.0, 128}, {0.0, 2.0, 255},
        {0.0, 3.0, 255},
    };
    AmAppleAutomationRamp ramps[3];
    if (am_apple_pack_automation_ramps(gain_points, 5, ramps, 2, &count) !=
        AM_APPLE_TIMELINE_CAPACITY || count != 0) return 31;
    if (am_apple_pack_automation_ramps(gain_points, 5, ramps, 3, &count) || count != 3 ||
        ramps[1].start_time != 1.0 || ramps[1].end_time != 1.0 ||
        ramps[1].start_value != 0.25 || ramps[1].end_value != 0.75 ||
        ramps[1].curve_tag != 128) return 30;
    AmAppleAutomationSample samples[4];
    am_apple_sample_automation(sample_times, 4, gain_points, 5, ramps, 3, 0.25, 0, samples);
    if (samples[0].value != 1.0 || samples[1].value != 0.625 ||
        samples[2].value != 0.75 || samples[3].value != 0.0 ||
        samples[1].time.song != 0.5 || samples[1].time.stretched_song != 2.0 ||
        samples[1].time.transition != 3.0) return 28;
    am_apple_sample_automation(sample_times, 4, 0, 0, 0, 0, 0.25, 0, samples);
    if (samples[0].value != 0.25 || samples[3].value != 0.25) return 29;
    am_apple_sample_automation(sample_times, 4, gain_points, 1, 0, 0, 0.25, 0, samples);
    if (samples[0].value != 1.0 || samples[3].value != 1.0) return 32;
    AmAppleAutomationRamp fallback[2];
    if (am_apple_fallback_gain_ramps(171.0, 262.0, fallback) != 1 ||
        fallback[0].start_time != 169.0 || fallback[0].end_time != 171.0 ||
        fallback[1].start_time != 0.0 || fallback[1].end_time != 2.0 ||
        fallback[0].curve_tag != 0 || fallback[1].curve_tag != 64) return 33;
    const AmAppleAutomationMath fade_math = {0, sqrt, 0, 0};
    double mid = sqrt(0.5);
    if (am_apple_automation_ramp_value(&fallback[0], &fade_math, 170.0) != mid ||
        am_apple_automation_ramp_value(&fallback[1], &fade_math, 1.0) != mid) return 34;
    if (am_apple_fallback_gain_ramps(1.0, 262.0, fallback) != 0 ||
        fallback[0].start_time != 169.0) return 35;
    if (am_apple_tempo_relationship(120, 0, 240, 0, 0, log) != AM_APPLE_TEMPO_HALF ||
        am_apple_tempo_relationship(120, 0, 1.0, 1, 0, log) != AM_APPLE_TEMPO_DOUBLE ||
        am_apple_tempo_relationship(0.5, 1, 120, 0, 0, log) != AM_APPLE_TEMPO_SAME) return 36;
    if (am_apple_tempo_relationship(120, 0, 145, 0, 0, log) != AM_APPLE_TEMPO_INCOMPATIBLE ||
        am_apple_tempo_relationship(120, 0, 145, 0, 1, log) !=
        (AM_APPLE_TEMPO_SAME | AM_APPLE_TEMPO_STRETCHED)) return 37;
    const AmAppleBeatSpan beat_spans[] = {{64.0, 66.0, 4}, {80.0, 84.0, 3}};
    double bpm;
    if (!am_apple_candidate_mean_bpm(beat_spans, 2, &bpm) || bpm != 82.5) return 38;
    if (am_apple_candidate_mean_bpm(beat_spans, 0, &bpm) || bpm != 82.5) return 39;
    AmAppleRateRamp placed;
    AmAppleTimeRange region = {32.0, 40.0};
    if (!am_apple_resolve_rate_ramp(region, 8.0, (AmAppleRelativeTime){0.25, 1.0},
        (AmAppleRelativeTime){1.0, 2.0}, 1.25, 1.0, &placed) ||
        placed.song_window.start != 35.0 || placed.song_window.end != 40.0 ||
        placed.start_rate != 1.25 || placed.end_rate != 1.0) return 40;
    if (!am_apple_resolve_rate_ramp(region, 8.0, (AmAppleRelativeTime){1.0, 0.0},
        (AmAppleRelativeTime){0.0, 0.0}, 1.25, 1.0, &placed) ||
        placed.song_window.start != 36.0 || placed.song_window.end != 36.0) return 41;
    AmAppleTransitionRates rates;
    if (!am_apple_beat_matched_rates((AmAppleTimeRange){15.0, 19.0},
        (AmAppleTimeRange){1.0, 3.0}, 4, 4, AM_APPLE_TEMPO_SAME, &rates) ||
        rates.outgoing_start != 1.0 || rates.outgoing_end != 2.0 ||
        rates.incoming_start != 0.75 || rates.incoming_end != 1.0) return 42;
    const double shared_anchors[] = {0.0, 2.0};
    const AmAppleBeatMatchedLane beat_lanes[] = {
        {{15.0, 19.0}, 4,
         {{15.0, 0.0, 0.0}, {0}}, shared_anchors, 2},
        {{1.0, 3.0}, 4,
         {{1.0, 0.0, 0.0}, {0}}, shared_anchors, 2},
    };
    double beat_boundaries[8];
    AmApplePlaybackPoint beat_points[8];
    AmAppleTimeStretchingStep beat_steps[2][8];
    AmAppleStepBuffer beat_output[] = {{beat_steps[0], 8, 0}, {beat_steps[1], 8, 0}};
    if (am_apple_build_beat_matched_steps(beat_lanes, AM_APPLE_TEMPO_SAME, 7, 0.5,
        &math, beat_boundaries, beat_points, 8, beat_output) ||
        beat_output[0].count != 4 || beat_output[1].count != 4) return 43;
    if (am_apple_select_dual((AmAppleScheduleLane){beat_steps[0], 4},
        (AmAppleScheduleLane){beat_steps[1], 4}, 0.75, &selection) != 3 ||
        selection.outgoing.rate <= 1.0 || selection.incoming.rate >= 1.0 ||
        selection.outgoing.range.transition.start != selection.incoming.range.transition.start) return 44;
    beat_output[1].capacity = 1;
    if (am_apple_build_beat_matched_steps(beat_lanes, AM_APPLE_TEMPO_SAME, 7, 0.5,
        &math, beat_boundaries, beat_points, 8, beat_output) != AM_APPLE_TIMELINE_CAPACITY ||
        beat_output[0].count != 0 || beat_output[1].count != 0) return 45;
    const AmApplePlaybackEndState prior = {12.0, 11.5};
    const AmAppleStyle8LaneTiming style8_timing[] = {
        {{15.0, 19.0}, 4, 15.0, 0.0, &prior},
        {{1.0, 3.0}, 4, 1.0, 0.5, 0},
    };
    AmAppleStyle8Boundaries style8_boundaries;
    if (am_apple_resolve_style8_boundaries(2.0, 1.5, &style8_boundaries) ||
        style8_boundaries.outgoing_only != 0.0 || style8_boundaries.common[0] != 2.0 ||
        style8_boundaries.common[1] != 1.25 || style8_boundaries.common[2] != 0.5 ||
        style8_boundaries.incoming_only != 2.0) return 104;
    beat_output[1].capacity = 8;
    if (am_apple_build_style8_steps(style8_timing, &style8_boundaries, AM_APPLE_TEMPO_SAME,
        0.5, &math, beat_boundaries, beat_points, 8, beat_output) ||
        beat_output[0].count != 3 || beat_output[1].count != 2 ||
        beat_steps[0][0].song.start != 15.0 ||
        beat_steps[0][0].stretched_song.start != 14.5 ||
        beat_steps[1][0].transition.start != 0.5 ||
        beat_steps[1][0].stretched_song.start != 1.0) return 103;
    const AmAppleTimeRange captured_regions[] = {{181.55, 205.86}, {16.34, 37.67}};
    const long long captured_intervals[] = {64, 64};
    const double captured_out_rate = 1.1397093295827474;
    const double captured_in_rate = 0.9387083504730563;
    const double expected_out_span = (205.86 - 181.55) * log(captured_out_rate) /
                                     (captured_out_rate - 1.0);
    const double expected_in_span = (37.67 - 16.34) * log(1.0 / captured_in_rate) /
                                    (1.0 - captured_in_rate);
    if (am_apple_resolve_style8_candidate_boundaries(captured_regions, captured_intervals,
        AM_APPLE_TEMPO_SAME, &math, &style8_boundaries) ||
        __builtin_fabs(style8_boundaries.common[0] - expected_out_span) > 1e-10 ||
        __builtin_fabs(style8_boundaries.common[2] - (expected_out_span - expected_in_span)) >
        1e-10) return 106;
    if (!am_apple_resolve_style_rate_ramp(10, 0, region, 1.25, 1.0, &placed) ||
        placed.song_window.start != 38.0 || placed.song_window.end != 40.0) return 46;
    if (!am_apple_resolve_style_rate_ramp(11, 1, region, 1.25, 1.0, &placed) ||
        placed.song_window.start != 36.0 || placed.song_window.end != 40.0 ||
        am_apple_resolve_style_rate_ramp(1, 0, region, 1.25, 1.0, &placed)) return 47;
    AmAppleBarCompatibility bars = am_apple_candidate_bars(8, 17, AM_APPLE_TEMPO_HALF);
    if (!bars.has_ratio || bars.scaled_ratio != 1.0 || !bars.matching_eight_bars) return 48;
    bars = am_apple_candidate_bars(7, 7, AM_APPLE_TEMPO_SAME);
    if (!bars.has_ratio || bars.scaled_ratio != 1.0 || bars.matching_eight_bars) return 49;
    bars = am_apple_candidate_bars(8, 5, AM_APPLE_TEMPO_DOUBLE);
    if (!bars.has_ratio || bars.scaled_ratio != 1.25 || !bars.matching_eight_bars) return 50;
    bars = am_apple_candidate_bars(8, 1, AM_APPLE_TEMPO_HALF);
    if (bars.has_ratio || bars.matching_eight_bars) return 51;
    const double score_factors[] = {1.0, 0.75, 0.0};
    if (am_apple_candidate_score(5.0, 10.0, score_factors, 2) != 7.505 ||
        am_apple_candidate_score(5.0, 10.0, score_factors, 3) != 0.0 ||
        am_apple_candidate_score(2.0, 1.0, 0, 0) != 1.002) return 52;
    bars = am_apple_candidate_bars(8, 10, AM_APPLE_TEMPO_SAME);
    if (!bars.has_bar_count || bars.bar_count != 10.0 ||
        am_apple_style8_score(0.0, 251, 1, bars, 0.5, 1) != 4.6875 ||
        am_apple_style8_score(0.0, 251, 1, bars, 0.5, 0) != 9.375 ||
        am_apple_style8_score(5.0, 252, 1, bars, 0.5, 1) != 0.0) return 53;
    const AmAppleLoudnessSample loudness[] = {
        {-96.0, 0.0}, {-14.0, 1.0}, {-10.0, 2.0}, {-6.0, 3.0}, {-96.0, 4.0}
    };
    double ratio = -1.0;
    if (!am_apple_trailing_loudness_ratio(loudness, 5, 1, (AmAppleTimeRange){1, 2}, 1, &ratio) ||
        ratio != 1.5) return 54;
    if (am_apple_trailing_loudness_ratio(loudness, 5, 0, (AmAppleTimeRange){1, 2}, 1, &ratio) ||
        am_apple_trailing_loudness_ratio(loudness, 5, 1, (AmAppleTimeRange){1, 2}, -1, &ratio) ||
        am_apple_trailing_loudness_ratio(loudness, 5, 1, (AmAppleTimeRange){5, 6}, 1, &ratio) ||
        ratio != 1.5) return 55;
    const AmAppleVocalInterval vocals[] = {{{0, 0.5}, 2}, {{0.5, 1}, 3}, {{2, 3}, 5}};
    const AmAppleIndexedBeat indexed_beats[] = {{3, 0.25}, {5, 0.5}, {9, 1.0}};
    const AmAppleTempoSegment outgoing_segments[] = {{0, 8, {145, 0}}, {8, 16, {120, 0}}};
    const AmAppleTempoSegment incoming_segments[] = {{8, 16, {0.5, 1}}};
    const AmAppleCandidateTempoMap outgoing_tempo = {outgoing_segments, 2, 8};
    const AmAppleCandidateTempoMap incoming_tempo = {incoming_segments, 1, 9};
    if (am_apple_style8_beat_score(0, outgoing_tempo, incoming_tempo, log,
                                 bars, (AmAppleTimeRange){1, 2}, loudness, 5,
                                 vocals, 3, indexed_beats, 3) != 1.7578125 ||
        am_apple_style8_beat_score(0, outgoing_tempo, incoming_tempo, log,
                                 bars, (AmAppleTimeRange){1, 2}, loudness, 5,
                                 0, 0, indexed_beats, 3) != 1.5625) return 56;
    if (am_apple_significant_leading_vocals(vocals, 3, 0.25) ||
        !am_apple_significant_leading_vocals(vocals, 3, 0.5) ||
        am_apple_significant_leading_vocals(vocals, 3, 2) ||
        am_apple_significant_leading_vocals(vocals, 0, 2)) return 57;
    if (am_apple_style8_beat_score(0, outgoing_tempo, (AmAppleCandidateTempoMap){incoming_segments, 1, 8}, log,
                                 bars, (AmAppleTimeRange){1, 2}, loudness, 5,
                                 vocals, 3, indexed_beats, 3) != 2.34375) return 58;
    const AmAppleCandidateTempoMap distant_tempo = {outgoing_segments, 2, 7};
    const AmAppleCandidateTempoMap missing_tempo = {incoming_segments, 1, 16};
    if (am_apple_style8_beat_score(5, distant_tempo, incoming_tempo, log,
                                 bars, (AmAppleTimeRange){1, 2}, loudness, 5,
                                 vocals, 3, indexed_beats, 3) != 0.0 ||
        am_apple_style8_beat_score(5, outgoing_tempo, missing_tempo, log,
                                 bars, (AmAppleTimeRange){1, 2}, loudness, 5,
                                 vocals, 3, indexed_beats, 3) != 0.0) return 59;
    const float curve[] = {-96, -14, -10, -6, -96};
    AmAppleLoudnessSample curve_map[5];
    if (!am_apple_build_loudness_map(curve, 5, 2.6, curve_map, 5) ||
        curve_map[0].time != 0 || curve_map[1].time != 0.5 || curve_map[4].time != 2.0 ||
        curve_map[3].loudness != -6.0 ||
        am_apple_build_loudness_map(curve, 5, 2.6, curve_map, 4) ||
        am_apple_build_loudness_map(curve, 5, 0, curve_map, 5)) return 60;
    if (am_apple_style8_beat_score(0, outgoing_tempo, incoming_tempo, log,
                                 bars, (AmAppleTimeRange){0.5, 1}, curve_map, 5,
                                 vocals, 3, indexed_beats, 3) != 1.7578125) return 61;
    const AmAppleStyle8Candidate ranking[] = {
        {5, distant_tempo, incoming_tempo, bars, {1, 2}},
        {0, outgoing_tempo, incoming_tempo, bars, {1, 2}},
        {0, outgoing_tempo, {incoming_segments, 1, 8}, bars, {1, 2}},
        {0, outgoing_tempo, {incoming_segments, 1, 8}, bars, {1, 2}},
    };
    unsigned long highest_index, ties;
    double highest_score;
    if (!am_apple_rank_style8(ranking, 3, log, loudness, 5, vocals, 3, indexed_beats, 3,
                             &highest_index, &highest_score, &ties) ||
        highest_index != 2 || highest_score != 18.75 || ties != 1) return 62;
    if (!am_apple_rank_style8(ranking, 4, log, loudness, 5, vocals, 3, indexed_beats, 3,
                             &highest_index, &highest_score, &ties) ||
        highest_index != 2 || highest_score != 18.75 || ties != 2) return 63;
    if (am_apple_rank_style8(ranking, 1, log, loudness, 5, vocals, 3, indexed_beats, 3,
                            &highest_index, &highest_score, &ties) ||
        highest_index != 1 || highest_score != 0 || ties != 0) return 64;
    double segment_bpm = 0;
    if (!am_apple_segment_bpm(8.0, 16, &segment_bpm) || segment_bpm != 120.0 ||
        !am_apple_segment_bpm(7.97, 16, &segment_bpm) || segment_bpm != 120.5) return 65;
    if (!am_apple_segment_bpm(240.0, 481, &segment_bpm) || segment_bpm != 120.0 ||
        !am_apple_segment_bpm(240.0, 483, &segment_bpm) || segment_bpm != 121.0 ||
        am_apple_segment_bpm(0, 16, &segment_bpm) ||
        am_apple_segment_bpm(8.0, 0, &segment_bpm) || segment_bpm != 121.0) return 66;
    static const AmAppleTempoSpan tempo_spans[] = {
        {0, 4, {0, 2}}, {4, 8, {2, 4}}, {8, 12, {4, 6}},
        {12, 16, {6, 8}}, {16, 20, {8, 10}},
        {20, 24, {10, 13}}, {24, 28, {13, 16}}, {28, 32, {16, 19}},
        {32, 36, {19, 22}}, {36, 40, {22, 25}},
        {40, 43, {25, 28}},
    };
    AmAppleTempoSegment segments[2];
    unsigned long segment_count;
    if (!am_apple_build_tempo_segments(tempo_spans, 10, segments, 2, &segment_count) ||
        segment_count != 2 || segments[0].first_beat != 0 || segments[0].end_beat_exclusive != 20 ||
        segments[0].tempo.value != 120 || segments[1].first_beat != 20 ||
        segments[1].end_beat_exclusive != 40 || segments[1].tempo.value != 80) return 67;
    if (!am_apple_build_tempo_segments(tempo_spans, 11, segments, 2, &segment_count) ||
        segment_count != 2 || segments[1].end_beat_exclusive != 40 ||
        !am_apple_build_tempo_segments(tempo_spans, 4, segments, 2, &segment_count) ||
        segment_count != 0 ||
        am_apple_build_tempo_segments(tempo_spans, 10, segments, 1, &segment_count) ||
        segment_count != 0) return 68;
    const AmAppleDownbeat downbeats[] = {{{0, 0}, 0}, {{4, 2}, 1}, {{8, 4}, 2}, {{12, 6}, 3}};
    const AmAppleDownbeat ends[] = {downbeats[3], downbeats[0], downbeats[2]};
    const AmAppleStableBeatRange stable[] = {{downbeats[1], 3}};
    AmAppleBeatPoint beats[13];
    for (unsigned long i = 0; i < 13; ++i) {
        beats[i] = (AmAppleBeatPoint){(long long)i, (double)i * 0.5};
    }
    AmAppleCandidateRange candidates[2];
    if (!am_apple_build_candidate_ranges(ends, 3, 3, downbeats, 4, stable, 1, beats, 13,
                                          candidates, 2, &count) || count != 2 ||
        candidates[0].bounds[0].beat.ordinal != 4 || candidates[0].bounds[1].beat.ordinal != 12 ||
        candidates[1].bounds[1].beat.ordinal != 8 ||
        am_apple_build_candidate_ranges(ends, 3, 3, downbeats, 4, stable, 1, beats, 13,
                                         candidates, 1, &count) || count != 0) return 69;
    beats[11].seconds += 0.1;
    if (!am_apple_build_candidate_ranges(ends, 3, 3, downbeats, 4, stable, 1, beats, 13,
                                          candidates, 2, &count) || count != 1 ||
        candidates[0].bounds[1].bar_index != 2) return 70;
    AmNewTimePitchTiming timing = {0};
    am_new_time_pitch_update_hops(&timing, 4096, 4.0f, 0.875);
    if (timing.nominal_input != 896 || timing.working_input != 896 || timing.output != 1024) return 71;
    am_new_time_pitch_use_output_hop(&timing);
    if (timing.working_input != 1024 || timing.debt != 128) return 72;
    am_new_time_pitch_repay_hop_debt(&timing);
    if (timing.working_input != 768 || timing.debt != 0) return 73;
    am_new_time_pitch_update_hops(&timing, 4096, 4.0f, 1.125);
    if (timing.nominal_input != 1152 || timing.working_input != 1024 || timing.output != 1024) return 74;
    am_new_time_pitch_use_output_hop(&timing);
    if (timing.working_input != 1024 || timing.debt != -128) return 75;
    timing.debt = -1000;
    am_new_time_pitch_repay_hop_debt(&timing);
    if (timing.working_input != 1440 || timing.debt != -712) return 76;
    AmNewTimePitchFft fft;
    AmNewTimePitchComplex roots[4], work[8];
    const float signal[8] = {0, 1, 0, 0, 0, 0, 0, 0};
    float real[4], imaginary[4], restored[8];
    if (am_new_time_pitch_fft_init(&fft, 6, roots, work) ||
        !am_new_time_pitch_fft_init(&fft, 8, roots, work)) return 77;
    am_new_time_pitch_fft_forward(&fft, signal, real, imaginary);
    if (real[0] != 2.0f || imaginary[0] != -2.0f || imaginary[2] != -2.0f) return 78;
    am_new_time_pitch_fft_inverse(&fft, real, imaginary, restored);
    for (unsigned int i = 0; i < 8; ++i) {
        if (__builtin_fabsf(restored[i] - signal[i] * 16.0f) > 1e-6f) return 79;
    }
    float mid_ring[8] = {0}, side_ring[8] = {0};
    float left[4] = {0}, right[4] = {0};
    const float weights[4] = {0.25f, 0.5f, 0.75f, 1.0f};
    const float midpoint[4] = {4, 6, 8, 10};
    const float side[4] = {0, 2, 4, 6};
    AmNewTimePitchOutput output = {mid_ring, side_ring, 8, 0x100000006ULL, 0x100000006ULL};
    if (!am_new_time_pitch_output_can_stage(&output, 4)) return 80;
    am_new_time_pitch_output_stage(mid_ring, 8, output.published, weights, midpoint, 4);
    am_new_time_pitch_output_stage(side_ring, 8, output.published, weights, side, 4);
    if (am_new_time_pitch_output_drain(&output, left, right, 4) != 0 || mid_ring[0] != 6) return 81;
    am_new_time_pitch_output_publish(&output, 3);
    if (am_new_time_pitch_output_can_stage(&output, 6)) return 82;
    if (am_new_time_pitch_output_drain(&output, left, right, 2) != 2 ||
        am_new_time_pitch_output_drain(&output, left + 2, right + 2, 2) != 1) return 83;
    const float scale = 0x1.6a09e6p-1f;
    if (left[0] != scale || right[0] != scale || left[1] != 4 * scale ||
        right[1] != 2 * scale || left[2] != 9 * scale || right[2] != 3 * scale) return 84;
    if (mid_ring[6] != 0 || mid_ring[7] != 0 || mid_ring[0] != 0 || mid_ring[1] != 10 ||
        side_ring[0] != 0 || side_ring[1] != 6 || output.read != 0x100000009ULL) return 85;
    static AmNewTimePitchRender render;
    static float m_ring[8192], s_ring[8192], m_input[4096], s_input[4096];
    static float stereo_left[1024], stereo_right[1024];
    if (!am_new_time_pitch_render_init(&render, 4096, m_ring, s_ring, 8192)) return 86;
    unsigned int consumed = 0;
    unsigned long spectral_total = 0, spectral_max = 0;
    for (unsigned int hop = 0; hop < 18; ++hop) {
        double rate = hop < 8 ? 1.0 : hop < 11 ? 1.125 : hop < 14 ? 0.875 : 1.0;
        for (unsigned int i = 0; i < 4096; ++i) {
            double position = 6.283185307179586 * (consumed + i) / 4096;
            m_input[i] = (float)(0.18 * sin(37 * position));
            s_input[i] = (float)(0.06 * sin(53 * position));
        }
        long before[2], after[2];
        if (am_smoke_cpu_clock(before) != 0) return 93;
        unsigned int advance = am_new_time_pitch_render_hop(&render, m_input, s_input, rate);
        if (am_smoke_cpu_clock(after) != 0) return 94;
        if (rate != 1.0) {
            unsigned long elapsed = (after[0] - before[0]) * 1000000000L + after[1] - before[1];
            spectral_total += elapsed;
            if (elapsed > spectral_max) spectral_max = elapsed;
        }
        if (advance != (unsigned int)(512 * rate)) return 87;
        if (am_new_time_pitch_output_drain(&render.output, stereo_left, stereo_right, 512) != 512) return 88;
        float peak = 0.0f, difference = 0.0f;
        for (unsigned int i = 0; i < 512; ++i) {
            float value = stereo_left[i], other = stereo_right[i];
            if (!(value > -0.4f && value < 0.4f && other > -0.4f && other < 0.4f)) return 89;
            if (__builtin_fabsf(value) > peak) peak = __builtin_fabsf(value);
            if (__builtin_fabsf(value - other) > difference) difference = __builtin_fabsf(value - other);
            if (hop == 7 && (__builtin_fabsf(value - scale * (m_input[i] + s_input[i])) > 2e-7f ||
                             __builtin_fabsf(other - scale * (m_input[i] - s_input[i])) > 2e-7f)) return 90;
        }
        if (hop >= 7 && (peak < 0.07f || difference < 0.03f)) return 91;
        consumed += advance;
    }
    if (render.output.read != 9216 || render.output.published != 9216 || consumed != 9216) return 92;
    static const char avg_label[] = "N4096 stereo spectral hop CPU mean ns: ";
    static const char max_label[] = "N4096 stereo spectral hop CPU peak ns: ";
    write_render_timing(avg_label, sizeof(avg_label) - 1, spectral_total / 6);
    write_render_timing(max_label, sizeof(max_label) - 1, spectral_max);
    static AmNewTimePitchStream stream;
    static short source[6144], baseline[3072];
    for (unsigned int frame = 0; frame < 3072; ++frame) {
        source[2 * frame] = (short)(10000.0 * sin(6.283185307179586 * 17 * frame / 512));
        source[2 * frame + 1] = (short)(5000.0 * sin(6.283185307179586 * 29 * frame / 512));
    }
    if (!am_new_time_pitch_stream_init(&stream, 512, 2) ||
        am_new_time_pitch_stream_queue(&stream, source, 1200) != 1024 ||
        am_new_time_pitch_stream_queue(&stream, source, 1) != 0) return 95;
    for (unsigned int split = 0; split < 2; ++split) {
        if (!am_new_time_pitch_stream_init(&stream, 512, 2) ||
            am_new_time_pitch_stream_process(&stream, 1.0) != 0) return 96;
        unsigned int queued = 0;
        for (unsigned int hop = 0; hop < 15; ++hop) {
            double rate = hop < 8 ? 1.0 : hop < 12 ? 1.125 : 0.875;
            while (queued < stream.consumed + 512) {
                unsigned int frames = (unsigned int)(stream.consumed + 512 - queued);
                if (split && frames > 37) frames = 37;
                if (am_new_time_pitch_stream_queue(&stream, source + 2 * queued, frames) != frames) return 97;
                queued += frames;
            }
            if (am_new_time_pitch_stream_process(&stream, rate) != (unsigned int)(64 * rate)) return 98;
            short block[128];
            unsigned int first = split ? 29 : 64;
            if (am_new_time_pitch_stream_drain(&stream, block, first) != first ||
                am_new_time_pitch_stream_drain(&stream, block + 2 * first, 64 - first) != 64 - first ||
                am_new_time_pitch_stream_drain(&stream, block, 1) != 0) return 99;
            for (unsigned int i = 0; i < 128; ++i) {
                if (split && baseline[hop * 128 + i] != block[i]) return 100;
                baseline[hop * 128 + i] = block[i];
                if (hop == 7 && __builtin_abs(block[i] - source[hop * 128 + i]) > 1) return 101;
            }
        }
        if (stream.render.output.read != 960 || stream.consumed != 968) return 102;
    }
    const AmAppleLoudnessSample dead_air_tail[] = {
        {-10.0, 9.0}, {-20.0, 10.0}, {-25.0, 17.0}, {-30.0, 18.0}, {-60.0, 19.0},
    };
    const AmAppleLoudnessSample dead_air_head[] = {
        {-70.0, 0.0}, {-51.0, 1.0}, {-50.0, 2.0}, {-25.0, 3.0},
    };
    AmAppleDeadAirRegions dead_air;
    if (!am_apple_dead_air_regions(dead_air_tail, 5, 20.0, dead_air_head, 4, 4.0, &dead_air) ||
        dead_air.outgoing.start != 17.0 || dead_air.outgoing.end != 19.0 ||
        dead_air.incoming.start != 2.0 || dead_air.incoming.end != 4.0) return 103;
    if (am_apple_dead_air_regions(dead_air_tail, 5, 21.0, dead_air_head, 4, 4.0, &dead_air) ||
        !am_apple_dead_air_regions(dead_air_tail + 3, 2, 20.0, 0, 0, 20.0, &dead_air) ||
        dead_air.outgoing.start != 18.0 || dead_air.outgoing.end != 20.0 ||
        dead_air.incoming.start != 0.0 || dead_air.incoming.end != 2.0) return 104;
    AmAppleAutomationRamp gapless[2];
    if (!am_apple_gapless_gain_ramps(dead_air, gapless) ||
        gapless[0].start_time != 19.7 || gapless[0].end_time != 20.0 ||
        gapless[0].start_value != 1.0 || gapless[0].end_value != 0.0 || gapless[0].curve_tag != 0 ||
        gapless[1].start_time != 0.0 || gapless[1].end_time != 0.3 ||
        gapless[1].start_value != 1.0 || gapless[1].end_value != 1.0 || gapless[1].curve_tag != 64) return 105;
    const AmAppleDeadAirRegions short_region = {{1.0, 1.125}, {2.0, 2.125}};
    if (!am_apple_gapless_gain_ramps(short_region, gapless) ||
        gapless[0].start_time != 1.0 || gapless[0].end_time != 1.125 ||
        gapless[1].start_time != 2.0 || gapless[1].end_time != 2.125) return 106;
    const AmAppleTimeRange smart_regions[] = {{17.5, 22.5}, {0.5, 5.5}};
    AmAppleSmartAutomation smart[AM_APPLE_SMART_MAX_AUTOMATIONS];
    if (am_apple_smart_automations(3, smart_regions, smart) != 0 ||
        am_apple_smart_automations(4, smart_regions, smart) != 1 ||
        smart[0].lane != 1 || smart[0].parameter != AM_APPLE_SMART_OUT_GAIN ||
        smart[0].ramp.start_time != 0.5 || smart[0].ramp.end_time != 2.5 ||
        smart[0].ramp.start_value != 0.0 || smart[0].ramp.end_value != 1.0 ||
        smart[0].ramp.curve_tag != 64) return 107;
    if (am_apple_smart_automations(33, smart_regions, smart) != 6) return 108;
    const double smart_values[][2] = {
        {0.001, 6.0}, {0.001, 5.0}, {0.008, 0.9}, {0.0, 100.0}, {0.0, 0.75}, {0.0, 1.0},
    };
    for (unsigned int i = 0; i < 6; ++i) {
        if (smart[i].lane != 0 || smart[i].parameter != AM_APPLE_SMART_HIGH_DECAY + i ||
            smart[i].ramp.start_time != 17.5 || smart[i].ramp.end_time != (i == 4 ? 19.5 : 17.5) ||
            smart[i].ramp.start_value != smart_values[i][0] ||
            smart[i].ramp.end_value != smart_values[i][1] || smart[i].ramp.curve_tag != 128) return 109;
    }
    if (am_apple_smart_automations(44, smart_regions, smart) != 7 ||
        smart[6].lane != 1 || smart[6].parameter != AM_APPLE_SMART_OUT_GAIN ||
        smart[6].ramp.start_time != 0.5 || smart[6].ramp.end_time != 2.5 ||
        am_apple_smart_automations(8, smart_regions, smart) != -1) return 110;
    const AmAppleSmartReverbDefaults *reverb = am_apple_smart_reverb_defaults();
    if (reverb->wet_percent != 0.0f || reverb->gain_db != 1.0f ||
        reverb->minimum_delay != 0.008f || reverb->maximum_delay != 0.05f ||
        reverb->low_decay != 1.0f || reverb->high_decay != 0.5f || reverb->seed != 1.0f) return 111;
    AmAppleSmartReverbSample sample;
    if (!am_apple_smart_reverb_sample(smart, 7, 17.499, &sample) ||
        sample.reverb.minimum_delay != 0.008f || sample.reverb.wet_percent != 0.0f ||
        sample.return_gain != 0.0f) return 112;
    if (!am_apple_smart_reverb_sample(smart, 7, 17.5, &sample) ||
        sample.reverb.minimum_delay != 0.9f || sample.reverb.maximum_delay != 0.05f ||
        sample.reverb.wet_percent != 100.0f || sample.reverb.high_decay != 6.0f ||
        sample.reverb.low_decay != 5.0f || sample.return_gain != 1.0f ||
        sample.send_gain != 0.0f) return 113;
    if (!am_apple_smart_reverb_sample(smart, 7, 18.5, &sample) ||
        sample.send_gain != 0.375f ||
        !am_apple_smart_reverb_sample(smart, 7, 19.5, &sample) ||
        sample.send_gain != 0.75f) return 114;
    if (!smart_reverb_return_smoke(&sample, &smart[4].ramp)) return 115;
    float gain_float[] = {0.5f, -0.5f, 0.5f, -0.5f, 0.5f, -0.5f};
    short gain_pcm16[] = {16384, -16384, 16384, -16384, 16384, -16384};
    const AmAppleAutomationRamp *gain = &smart[6].ramp;
    const float half_gain = (float)am_apple_automation_ramp_value(gain, &fade_math, 1.5);
    if (!am_apple_smart_gain_pcm(gain, &fade_math, gain_float, 3, 2, 4, 1, 2) ||
        !am_apple_smart_gain_pcm(gain, &fade_math, gain_pcm16, 3, 2, 2, 1, 2) ||
        gain_float[0] != 0.0f || gain_float[1] != 0.0f ||
        gain_float[4] != half_gain * 0.5f || gain_float[5] != -gain_float[4] ||
        gain_pcm16[0] != 0 || gain_pcm16[1] != 0 ||
        gain_pcm16[4] != (short)(half_gain * 16384.0f + 0.5f) ||
        gain_pcm16[5] != -gain_pcm16[4]) return 116;
    static const char message[] = "PASS: ARM64 scheduling, Smart automation and reverb send/return PCM, dead-air regions, tempo and NewTimePitch PCM16 streaming\n";
    am_smoke_write(message, sizeof(message) - 1);
    return 0;
}
