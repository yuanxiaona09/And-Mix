#include "apple_schedule.h"
#include "new_time_pitch_stream.h"
#include "smart_reverb_return.h"
#include <jni.h>
extern double log(double value);
extern double exp(double value);
extern double log2(double value);
extern double sqrt(double value);
extern double pow(double base, double exponent);
extern double exp2(double value);
extern double cos(double value);
extern double sin(double value);

_Static_assert(sizeof(AmAppleTempoSpan) == 32 && sizeof(AmAppleTempoSegment) == 32,
               "Tempo buffers must match the Java layouts");

_Static_assert(sizeof(AmAppleBeatPoint) == 16 && sizeof(AmAppleDownbeat) == 24 &&
               sizeof(AmAppleStableBeatRange) == 32 && sizeof(AmAppleCandidateRange) == 48,
               "Candidate buffers must match the Java layouts");
_Static_assert(sizeof(AmAppleVocalInterval) == 24 && sizeof(AmAppleLoudnessSample) == 16,
               "Scoring buffers must match the Java layouts");

static void *candidate_buffer(JNIEnv *env, jobject buffer, jint count, jlong element_size) {
    if (!buffer || count < 0 ||
        (*env)->GetDirectBufferCapacity(env, buffer) < (jlong)count * element_size) return 0;
    return (*env)->GetDirectBufferAddress(env, buffer);
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_buildCandidates(
        JNIEnv *env, jclass clazz, jint outgoing, jlong first_phrase, double time_limit,
        jlong lookback, jobject downbeats, jint downbeat_count, jobject sections, jint section_count,
        jobject stable, jint stable_count, jobject beats, jint beat_count, jobject scratch, jobject output) {
    (void)clazz;
    const AmAppleDownbeat *grid = candidate_buffer(env, downbeats, downbeat_count, sizeof(*grid));
    const AmAppleDownbeat *boundaries = candidate_buffer(env, sections, section_count, sizeof(*boundaries));
    const AmAppleStableBeatRange *ranges = candidate_buffer(env, stable, stable_count, sizeof(*ranges));
    const AmAppleBeatPoint *points = candidate_buffer(env, beats, beat_count, sizeof(*points));
    const jint capacity = outgoing ? downbeat_count : section_count;
    AmAppleDownbeat *ends = candidate_buffer(env, scratch, capacity, sizeof(*ends));
    AmAppleCandidateRange *candidates = candidate_buffer(env, output, capacity, sizeof(*candidates));
    if (!grid || !boundaries || !ranges || !points || !ends || !candidates || lookback < 0) return -1;
    unsigned long end_count;
    const long long phrase = first_phrase;
    const int selected = outgoing
        ? am_apple_outgoing_end_downbeats(phrase < 0 ? 0 : &phrase, grid, downbeat_count,
                                          time_limit, ends, capacity, &end_count)
        : am_apple_incoming_end_downbeats(boundaries, section_count, time_limit, lookback,
                                          ends, capacity, &end_count);
    unsigned long written;
    if (!selected || !am_apple_build_candidate_ranges(ends, end_count, lookback, grid, downbeat_count,
            ranges, stable_count, points, beat_count, candidates, capacity, &written)) return -1;
    return (jint)written;
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_buildTempoSegments(
        JNIEnv *env, jclass clazz, jobject input, jint count, jobject output) {
    (void)clazz;
    if (!input || !output || count < 0) return -1;
    const jlong input_bytes = (*env)->GetDirectBufferCapacity(env, input);
    const jlong output_bytes = (*env)->GetDirectBufferCapacity(env, output);
    if (input_bytes < (jlong)count * (jlong)sizeof(AmAppleTempoSpan) || output_bytes < 0) return -1;
    const AmAppleTempoSpan *spans = (*env)->GetDirectBufferAddress(env, input);
    AmAppleTempoSegment *segments = (*env)->GetDirectBufferAddress(env, output);
    unsigned long written;
    if (!spans || !segments || !am_apple_build_tempo_segments(
            spans, (unsigned long)count, segments, (unsigned long)output_bytes / sizeof(*segments), &written)) {
        return -1;
    }
    return (jint)written;
}

JNIEXPORT jdouble JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_candidateBpm(
        JNIEnv *env, jclass clazz, jobject input, jint count, jlong anchor) {
    (void)clazz;
    const AmAppleTempoSegment *segments = candidate_buffer(env, input, count, sizeof(*segments));
    if (!segments || anchor < 0) return 0.0;
    const AmAppleCandidateTempo *tempo = am_apple_tempo_at_candidate_start(
        (AmAppleCandidateTempoMap){segments, (unsigned long)count, anchor});
    return tempo ? tempo->value : 0.0;
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_pairTempoRelationship(
        JNIEnv *env, jclass clazz, jdouble outgoing, jdouble incoming) {
    (void)env;
    (void)clazz;
    return (jint)am_apple_tempo_relationship(outgoing, 0, incoming, 0, 0, log);
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_tempoCompatibilityRelationship(
        JNIEnv *env, jclass clazz, jdouble outgoing, jdouble incoming, jint expanded) {
    (void)env;
    (void)clazz;
    return (jint)am_apple_tempo_relationship(outgoing, 0, incoming, 0, expanded & 1, log);
}

JNIEXPORT jdouble JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_candidateMeanBpm(
        JNIEnv *env, jclass clazz, jobject input, jint count) {
    (void)clazz;
    const AmAppleBeatSpan *spans = candidate_buffer(env, input, count, sizeof(*spans));
    double bpm;
    return spans && am_apple_candidate_mean_bpm(spans, (unsigned long)count, &bpm) ? bpm : 0.0;
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_meanTempoMultiplier(
        JNIEnv *env, jclass clazz, jdouble outgoing, jdouble incoming) {
    (void)env;
    (void)clazz;
    return (jint)am_apple_nearest_tempo_multiplier(outgoing, incoming, log);
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_scaledBoundary(
        JNIEnv *env, jclass clazz, jint tag, jlong end, jlong span, jobject input, jint count) {
    (void)clazz;
    const long long *ordinals = candidate_buffer(env, input, count, sizeof(*ordinals));
    unsigned long index;
    return ordinals && am_apple_scaled_incoming_boundary(tag, end, span, end, ordinals,
            (unsigned long)count, &index) ? (jint)index : -1;
}

JNIEXPORT jdouble JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_scaledBarRatio(
        JNIEnv *env, jclass clazz, jlong outgoing, jlong incoming, jint multiplier) {
    (void)env;
    (void)clazz;
    const AmAppleBarCompatibility bars = am_apple_candidate_bars(outgoing, incoming, multiplier);
    return bars.has_ratio ? bars.scaled_ratio : 0.0;
}

JNIEXPORT jboolean JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_leadingVocals(
        JNIEnv *env, jclass clazz, jobject input, jint count, jdouble end) {
    (void)clazz;
    const AmAppleVocalInterval *intervals = candidate_buffer(env, input, count, sizeof(*intervals));
    return am_apple_significant_leading_vocals(intervals, (unsigned long)(count < 0 ? 0 : count), end)
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_buildLoudnessMap(
        JNIEnv *env, jclass clazz, jobject input, jint count, jlong duration_ms, jobject output) {
    (void)clazz;
    const float *values = candidate_buffer(env, input, count, sizeof(*values));
    AmAppleLoudnessSample *samples = candidate_buffer(env, output, count, sizeof(*samples));
    return values && samples && am_apple_build_loudness_map(values, (unsigned long)count,
        am_apple_catalog_duration_seconds(duration_ms), samples, (unsigned long)count);
}

JNIEXPORT jdouble JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_trailingLoudnessRatio(
        JNIEnv *env, jclass clazz, jobject input, jint count, jboolean has_vocals,
        jdouble start, jdouble end) {
    (void)clazz;
    const AmAppleLoudnessSample *samples = candidate_buffer(env, input, count, sizeof(*samples));
    double ratio;
    return samples && am_apple_trailing_loudness_ratio(samples, (unsigned long)count,
        has_vocals, (AmAppleTimeRange){start, end}, end - start, &ratio) ? ratio : __builtin_nan("");
}

JNIEXPORT jboolean JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_resolveDeadAirRegions(
        JNIEnv *env, jclass clazz, jobject lead, jint lead_count, jlong lead_ms,
        jobject follow, jint follow_count, jlong follow_ms, jobject output) {
    (void)clazz;
    const AmAppleLoudnessSample *lead_map = candidate_buffer(env, lead, lead_count, sizeof(*lead_map));
    const AmAppleLoudnessSample *follow_map = follow_count == 0 ? 0 :
        candidate_buffer(env, follow, follow_count, sizeof(*follow_map));
    double *values = candidate_buffer(env, output, 14, sizeof(*values));
    if (!values || !lead_map || (follow_count != 0 && !follow_map) || lead_ms <= 0 || follow_ms <= 0) return JNI_FALSE;
    AmAppleDeadAirRegions regions;
    AmAppleAutomationRamp gain[2];
    if (!am_apple_dead_air_regions(lead_map, (unsigned long)lead_count,
        am_apple_catalog_duration_seconds(lead_ms), follow_map, (unsigned long)follow_count,
        am_apple_catalog_duration_seconds(follow_ms), &regions) ||
        !am_apple_gapless_gain_ramps(regions, gain)) return JNI_FALSE;
    values[0] = regions.outgoing.start;
    values[1] = regions.outgoing.end;
    values[2] = regions.incoming.start;
    values[3] = regions.incoming.end;
    for (int lane = 0; lane < 2; ++lane) {
        double *ramp = values + 4 + 5 * lane;
        ramp[0] = gain[lane].start_time;
        ramp[1] = gain[lane].end_time;
        ramp[2] = gain[lane].start_value;
        ramp[3] = gain[lane].end_value;
        ramp[4] = gain[lane].curve_tag;
    }
    return JNI_TRUE;
}

JNIEXPORT jdouble JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_styleEightScore(
        JNIEnv *env, jclass clazz, jdouble endpoint_difference, jint tag,
        jboolean vocals, jdouble bars, jdouble loudness) {
    (void)env;
    (void)clazz;
    const AmAppleBarCompatibility bar_factor = {
            .bar_score = bars, .has_bar_score = 1,
    };
    const int has_loudness = __builtin_isfinite(loudness);
    return am_apple_style8_score(endpoint_difference, (unsigned int)tag, vocals,
                                 bar_factor, loudness, has_loudness);
}

JNIEXPORT jdouble JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_styleNineScore(
        JNIEnv *env, jclass cls, jdouble difference, jint speed, jboolean eligibility,
        jlong bars, jboolean crossing, jboolean vocals, jdouble loudness) {
    (void)env; (void)cls;
    return am_apple_style9_score(difference, (unsigned int)speed, eligibility, bars,
                                 crossing, vocals, loudness, __builtin_isfinite(loudness));
}
JNIEXPORT jdouble JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_styleTwelveScore(
        JNIEnv *env, jclass cls, jdouble difference, jint before, jint after,
        jlong bars, jboolean vocals, jdouble loudness) {
    (void)env; (void)cls;
    return am_apple_style12_score(difference, (unsigned int)before, (unsigned int)after,
                                  bars, vocals, loudness, __builtin_isfinite(loudness));
}

JNIEXPORT jboolean JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_resolveStyleEightRamps(
        JNIEnv *env, jclass clazz, jdouble lead_start, jdouble lead_end, jlong lead_intervals,
        jdouble follow_start, jdouble follow_end, jlong follow_intervals, jint multiplier,
        jobject output) {
    (void)clazz;
    double *values = candidate_buffer(env, output, 8, sizeof(*values));
    AmAppleTimeRange lead = {lead_start, lead_end}, follow = {follow_start, follow_end};
    AmAppleTransitionRates rates;
    AmAppleRateRamp ramps[2];
    if (!values || !am_apple_beat_matched_rates(lead, follow, lead_intervals, follow_intervals,
            multiplier, &rates) ||
        !am_apple_resolve_style_rate_ramp(8, 0, lead, rates.outgoing_start, rates.outgoing_end, &ramps[0]) ||
        !am_apple_resolve_style_rate_ramp(8, 1, follow, rates.incoming_start, rates.incoming_end, &ramps[1])) {
        return JNI_FALSE;
    }
    for (int lane = 0; lane < 2; ++lane) {
        values[lane * 4] = ramps[lane].song_window.start;
        values[lane * 4 + 1] = ramps[lane].song_window.end;
        values[lane * 4 + 2] = ramps[lane].start_rate;
        values[lane * 4 + 3] = ramps[lane].end_rate;
    }
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_probeStyleEightEffects(
        JNIEnv *env, jclass cls, jdouble lead_start, jdouble lead_end,
        jdouble follow_start, jdouble follow_end, jobject output) {
    (void) cls;
    double *rows = (*env)->GetDirectBufferAddress(env, output);
    unsigned long count;
    const AmAppleEffectDefinition *effects = am_apple_style8_effects(&count);
    if (!rows || (*env)->GetDirectBufferCapacity(env, output) < (jlong)(count * 7 * sizeof(double))) {
        return 0;
    }
    const AmAppleTimeRange regions[] = {{lead_start, lead_end}, {follow_start, follow_end}};
    for (unsigned long i = 0; i < count; ++i) {
        const AmAppleEffectDefinition effect = effects[i];
        const AmAppleTimeRange region = regions[effect.lane];
        AmAppleRateRamp placement;
        if (!am_apple_resolve_rate_ramp(region, region.end - region.start, effect.start, effect.end,
                                      1.0, 1.0, &placement)) return 0;
        double *row = rows + i * 7;
        row[0] = effect.lane;
        row[1] = effect.kind;
        row[2] = effect.curve;
        row[3] = placement.song_window.start;
        row[4] = placement.song_window.end;
        row[5] = effect.first;
        row[6] = effect.last;
    }
    return (jint)count;
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_probeBeatMatchedEffects(
        JNIEnv *env, jclass cls, jint style, jdouble lead_start, jdouble lead_end,
        jdouble follow_start, jdouble follow_end, jobject output) {
    (void) cls;
    double *rows = (*env)->GetDirectBufferAddress(env, output);
    unsigned long count;
    const AmAppleEffectDefinition *effects = am_apple_beat_effects((unsigned int)style, &count);
    if (count == (unsigned long)-1) return -1;
    if (!rows || (*env)->GetDirectBufferCapacity(env, output) < (jlong)(count * 7 * sizeof(double))) {
        return 0;
    }
    const AmAppleTimeRange regions[] = {{lead_start, lead_end}, {follow_start, follow_end}};
    for (unsigned long i = 0; i < count; ++i) {
        const AmAppleEffectDefinition effect = effects[i];
        const AmAppleTimeRange region = regions[effect.lane];
        AmAppleRateRamp placement;
        if (!am_apple_resolve_rate_ramp(region, region.end - region.start, effect.start, effect.end,
                                      1.0, 1.0, &placement)) return 0;
        double *row = rows + i * 7;
        row[0] = effect.lane;
        row[1] = effect.kind;
        row[2] = effect.curve;
        row[3] = placement.song_window.start;
        row[4] = placement.song_window.end;
        row[5] = effect.first;
        row[6] = effect.last;
    }
    return (jint)count;
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_probeSmartAutomations(
        JNIEnv *env, jclass cls, jint style, jdouble lead_start, jdouble lead_end,
        jdouble follow_start, jdouble follow_end, jobject output) {
    (void)cls;
    const AmAppleTimeRange regions[] = {{lead_start, lead_end}, {follow_start, follow_end}};
    AmAppleSmartAutomation automations[AM_APPLE_SMART_MAX_AUTOMATIONS];
    int count = am_apple_smart_automations(style, regions, automations);
    if (count <= 0) return count;
    double *rows = candidate_buffer(env, output, count, 7 * sizeof(double));
    if (!rows) return -1;
    for (int i = 0; i < count; ++i) {
        const AmAppleSmartAutomation *automation = automations + i;
        double *row = rows + 7 * i;
        row[0] = automation->lane;
        row[1] = automation->parameter;
        row[2] = automation->ramp.curve_tag;
        row[3] = automation->ramp.start_time;
        row[4] = automation->ramp.end_time;
        row[5] = automation->ramp.start_value;
        row[6] = automation->ramp.end_value;
    }
    return count;
}

JNIEXPORT jdouble JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_sampleStyleEightEffect(
        JNIEnv *env, jclass cls, jint curve, jdouble first, jdouble last, jdouble start, jdouble end,
        jdouble time) {
    (void)env;
    (void)cls;
    /* Tahoe 25A354 AutomationCurve serialization at 0x2721f74fc. */
    const unsigned char tags[] = {[AM_APPLE_LINEAR] = 128, [AM_APPLE_EASE_OUT_2] = 65,
                                  [AM_APPLE_EASE_IN_4] = 2, [AM_APPLE_EASE_OUT_HALF] = 64,
                                  [AM_APPLE_EASE_IN_HALF] = 0};
    if (curve < AM_APPLE_LINEAR || curve > AM_APPLE_EASE_IN_HALF || !(start < end)) {
        return __builtin_nan("");
    }
    const AmAppleAutomationRamp ramp = {first, last, start, end, tags[curve]};
    const AmAppleAutomationMath math = {log2, sqrt, pow, exp2};
    return am_apple_automation_ramp_value(&ramp, &math, time);
}

static double filter_exp10(double value) { return pow(10.0, value); }

JNIEXPORT jboolean JNICALL Java_dev_amautomix_diagnostics_TahoeSmartPcm_renderIncomingGain(
        JNIEnv *env, jclass cls, jobject pcm, jint offset, jint frames, jint channels, jint sample_bytes,
        jlong song_frame, jint sample_rate, jdouble start, jdouble end, jdouble first, jdouble last,
        jint curve_tag) {
    (void)cls;
    if (!pcm || offset < 0 || frames < 0 || channels <= 0 || curve_tag != 64 ||
        (sample_bytes != 2 && sample_bytes != 3 && sample_bytes != 4) || offset % sample_bytes) return JNI_FALSE;
    jlong capacity = (*env)->GetDirectBufferCapacity(env, pcm);
    if (capacity < offset || frames > (capacity - offset) / sample_bytes / channels) return JNI_FALSE;
    unsigned char *data = (*env)->GetDirectBufferAddress(env, pcm);
    if (!data) return JNI_FALSE;
    const AmAppleAutomationRamp ramp = {first, last, start, end, (unsigned char)curve_tag};
    const AmAppleAutomationMath math = {log2, sqrt, pow, exp2};
    return am_apple_smart_gain_pcm(&ramp, &math, data + offset, frames, channels, sample_bytes,
                                  song_frame, sample_rate) ? JNI_TRUE : JNI_FALSE;
}

typedef struct {
    struct tahoe_smart_reverb_return graph;
    AmAppleAutomationRamp send;
} SmartPcmState;

static int smart_send_ramp(const AmAppleSmartAutomation *automations, int count,
                           AmAppleAutomationRamp *out) {
    for (int i = 0; i < count; ++i) {
        if (automations[i].lane == 0 && automations[i].parameter == AM_APPLE_SMART_SEND_GAIN) {
            *out = automations[i].ramp;
            return 1;
        }
    }
    return 0;
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoeSmartPcm_stateBytes(
        JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    return sizeof(SmartPcmState);
}

JNIEXPORT void JNICALL Java_dev_amautomix_diagnostics_TahoeSmartPcm_resetState(
        JNIEnv *env, jclass cls, jobject state_buffer) {
    (void)cls;
    SmartPcmState *state = candidate_buffer(env, state_buffer, 1, sizeof(*state));
    if (!state || (uintptr_t)state % _Alignof(SmartPcmState)) return;
    state->graph.reverb.initialized = 0;
    for (int section = 0; section < 2; ++section) {
        for (int channel = 0; channel < 2; ++channel) {
            for (int tap = 0; tap < 4; ++tap) {
                state->graph.input_history[section][channel][tap] = 0.0;
                state->graph.return_history[section][channel][tap] = 0.0;
            }
        }
    }
}

JNIEXPORT jdoubleArray JNICALL Java_dev_amautomix_diagnostics_TahoeSmartPcm_synchronizedPlaybackTimes(
        JNIEnv *env, jclass cls, jdoubleArray origin_values, jdoubleArray outgoing_ramp,
        jdoubleArray incoming_ramp, jdouble transition_time) {
    (void)cls;
    if (!origin_values || (*env)->GetArrayLength(env, origin_values) != 6) return 0;
    jdouble values[6];
    (*env)->GetDoubleArrayRegion(env, origin_values, 0, 6, values);
    if ((*env)->ExceptionCheck(env)) return 0;
    const AmAppleClockOrigin origins[] = {
        {{values[0], values[1], values[2]}, {0}},
        {{values[3], values[4], values[5]}, {0}}
    };
    jdoubleArray inputs[] = {outgoing_ramp, incoming_ramp};
    AmAppleRateRamp storage[2] = {0};
    const AmAppleRateRamp *ramps[2] = {0};
    for (unsigned int lane = 0; lane < 2; ++lane) {
        if (!inputs[lane]) continue;
        if ((*env)->GetArrayLength(env, inputs[lane]) != 4) return 0;
        jdouble ramp[4];
        (*env)->GetDoubleArrayRegion(env, inputs[lane], 0, 4, ramp);
        if ((*env)->ExceptionCheck(env)) return 0;
        storage[lane] = (AmAppleRateRamp){ramp[0], ramp[1], {ramp[2], ramp[3]}, {0}};
        ramps[lane] = &storage[lane];
    }
    const AmAppleClockMath math = {log, exp};
    AmAppleSynchronizedPoint point;
    if (am_apple_map_synchronized_point(origins, ramps, &math, transition_time, &point)
            != AM_APPLE_TIMELINE_OK) return 0;
    jdouble output[] = {point.outgoing_song, point.outgoing_stretched_song,
        point.incoming_song, point.incoming_stretched_song, point.transition};
    jdoubleArray result = (*env)->NewDoubleArray(env, 5);
    if (result) (*env)->SetDoubleArrayRegion(env, result, 0, 5, output);
    return result;
}

JNIEXPORT jdoubleArray JNICALL Java_dev_amautomix_diagnostics_TahoeSmartPcm_unstructuredClock(
        JNIEnv *env, jclass cls, jdoubleArray region_values,
        jdoubleArray outgoing_previous, jdoubleArray incoming_previous) {
    (void)cls;
    if (!region_values || (*env)->GetArrayLength(env, region_values) != 4) return 0;
    jdouble values[4];
    (*env)->GetDoubleArrayRegion(env, region_values, 0, 4, values);
    if ((*env)->ExceptionCheck(env)) return 0;
    const AmAppleTimeRange regions[] = {{values[0], values[1]}, {values[2], values[3]}};
    jdoubleArray inputs[] = {outgoing_previous, incoming_previous};
    AmApplePlaybackEndState storage[2];
    const AmApplePlaybackEndState *previous[2] = {0, 0};
    for (unsigned int lane = 0; lane < 2; ++lane) {
        if (!inputs[lane]) continue;
        if ((*env)->GetArrayLength(env, inputs[lane]) != 2) return 0;
        jdouble state[2];
        (*env)->GetDoubleArrayRegion(env, inputs[lane], 0, 2, state);
        if ((*env)->ExceptionCheck(env)) return 0;
        storage[lane] = (AmApplePlaybackEndState){state[0], state[1]};
        previous[lane] = &storage[lane];
    }
    AmAppleUnstructuredClock clock;
    if (am_apple_prepare_unstructured_clock(regions, previous, &clock)
            != AM_APPLE_TIMELINE_OK) return 0;
    jdouble output[] = {clock.origins[0].origin.song, clock.origins[0].origin.stretched_song,
        clock.origins[0].origin.transition, clock.origins[1].origin.song,
        clock.origins[1].origin.stretched_song, clock.origins[1].origin.transition,
        clock.playback.start, clock.playback.end};
    jdoubleArray result = (*env)->NewDoubleArray(env, 8);
    if (result) (*env)->SetDoubleArrayRegion(env, result, 0, 8, output);
    return result;
}

/* Rate-aware clock: identical origin/playback-range construction to
 * am_apple_prepare_unstructured_clock, but each lane carries its resolved
 * AmAppleRateRamp. Returns NULL when the recipe is invalid. */
JNIEXPORT jdoubleArray JNICALL Java_dev_amautomix_diagnostics_TahoeSmartPcm_ratedClock(
        JNIEnv *env, jclass cls, jdoubleArray region_values, jdoubleArray outgoing_ramp,
        jdoubleArray incoming_ramp, jdoubleArray outgoing_previous, jdoubleArray incoming_previous) {
    (void)cls;
    if (!region_values || (*env)->GetArrayLength(env, region_values) != 4) return 0;
    jdouble values[4];
    (*env)->GetDoubleArrayRegion(env, region_values, 0, 4, values);
    if ((*env)->ExceptionCheck(env)) return 0;
    const AmAppleTimeRange regions[] = {{values[0], values[1]}, {values[2], values[3]}};
    jdoubleArray ramp_inputs[] = {outgoing_ramp, incoming_ramp};
    AmAppleRateRamp ramp_storage[2] = {0};
    const AmAppleRateRamp *ramps[2] = {0};
    for (unsigned int lane = 0; lane < 2; ++lane) {
        if (!ramp_inputs[lane]) continue;
        if ((*env)->GetArrayLength(env, ramp_inputs[lane]) != 4) return 0;
        jdouble ramp[4];
        (*env)->GetDoubleArrayRegion(env, ramp_inputs[lane], 0, 4, ramp);
        if ((*env)->ExceptionCheck(env)) return 0;
        ramp_storage[lane] = (AmAppleRateRamp){ramp[0], ramp[1], {ramp[2], ramp[3]}, {0}};
        ramps[lane] = &ramp_storage[lane];
    }
    jdoubleArray previous_inputs[] = {outgoing_previous, incoming_previous};
    AmApplePlaybackEndState previous_storage[2];
    const AmApplePlaybackEndState *previous[2] = {0, 0};
    for (unsigned int lane = 0; lane < 2; ++lane) {
        if (!previous_inputs[lane]) continue;
        if ((*env)->GetArrayLength(env, previous_inputs[lane]) != 2) return 0;
        jdouble state[2];
        (*env)->GetDoubleArrayRegion(env, previous_inputs[lane], 0, 2, state);
        if ((*env)->ExceptionCheck(env)) return 0;
        previous_storage[lane] = (AmApplePlaybackEndState){state[0], state[1]};
        previous[lane] = &previous_storage[lane];
    }
    AmAppleClockOrigin origins[2], local[2];
    for (unsigned int lane = 0; lane < 2; ++lane) {
        if (am_apple_prepare_clock_origin(regions[lane].start, 0.0, previous[lane], &origins[lane])
                != AM_APPLE_TIMELINE_OK) return 0;
        if (am_apple_prepare_clock_origin(regions[lane].start, 0.0, 0, &local[lane])
                != AM_APPLE_TIMELINE_OK) return 0;
    }
    const AmAppleClockMath math = {log, exp};
    AmAppleTimeRange playback;
    if (am_apple_unstructured_playback_range(regions, local, ramps, &math, &playback)
            != AM_APPLE_TIMELINE_OK) return 0;
    jdouble output[] = {origins[0].origin.song, origins[0].origin.stretched_song,
        origins[0].origin.transition, origins[1].origin.song, origins[1].origin.stretched_song,
        origins[1].origin.transition, playback.start, playback.end};
    jdoubleArray result = (*env)->NewDoubleArray(env, 8);
    if (result) (*env)->SetDoubleArrayRegion(env, result, 0, 8, output);
    return result;
}

JNIEXPORT jdouble JNICALL Java_dev_amautomix_diagnostics_TahoeSmartPcm_unstructuredPlaybackSeconds(
        JNIEnv *env, jclass cls, jdouble outgoing_start, jdouble outgoing_end,
        jdouble incoming_start, jdouble incoming_end) {
    (void)env;
    (void)cls;
    const AmAppleTimeRange regions[] = {{outgoing_start, outgoing_end}, {incoming_start, incoming_end}};
    const AmAppleClockOrigin origins[] = {
        {{outgoing_start, outgoing_start, 0}, {0}},
        {{incoming_start, incoming_start, 0}, {0}}
    };
    const AmAppleRateRamp *ramps[] = {0, 0};
    AmAppleTimeRange range;
    if (am_apple_unstructured_playback_range(regions, origins, ramps, 0, &range)
            != AM_APPLE_TIMELINE_OK) return -1;
    return range.end;
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoeSmartPcm_prepare(
        JNIEnv *env, jclass cls, jobject state_buffer, jint style, jint sample_rate,
        jdouble outgoing_start, jdouble outgoing_end, jdouble incoming_start, jdouble incoming_end) {
    (void)cls;
    SmartPcmState *state = candidate_buffer(env, state_buffer, 1, sizeof(*state));
    if (!state || (uintptr_t)state % _Alignof(SmartPcmState) || sample_rate < 8000 ||
        sample_rate > 192000 || (style != 33 && style != 44)) return 0;
    const AmAppleTimeRange regions[] = {{outgoing_start, outgoing_end}, {incoming_start, incoming_end}};
    AmAppleSmartAutomation automations[AM_APPLE_SMART_MAX_AUTOMATIONS];
    const int count = am_apple_smart_automations(style, regions, automations);
    if (count < 1 || !smart_send_ramp(automations, count, &state->send)) return 0;
    const AmAppleFilterMath math = {filter_exp10, cos, sin};
    const size_t frames = tahoe_smart_reverb_return_layout_dynamic(
            &state->graph, sample_rate, automations, count, outgoing_start, &math);
    if (!frames) return 0;
    return (jint)(sizeof(float) * frames);
}

JNIEXPORT jlong JNICALL Java_dev_amautomix_diagnostics_TahoeSmartPcm_tailFrames(
        JNIEnv *env, jclass cls, jobject state_buffer, jint sample_rate) {
    (void)cls;
    SmartPcmState *state = candidate_buffer(env, state_buffer, 1, sizeof(*state));
    if (!state || (uintptr_t)state % _Alignof(SmartPcmState) || sample_rate < 8000 ||
        sample_rate > 192000) return 0;
    return (jlong)tahoe_smart_reverb_tail_frames(&state->graph, sample_rate);
}

JNIEXPORT jboolean JNICALL Java_dev_amautomix_diagnostics_TahoeSmartPcm_render(
        JNIEnv *env, jclass cls, jobject state_buffer, jobject storage_buffer,
        jobject pcm, jint offset, jint frames, jint sample_bytes,
        jlong song_frame, jlong start_frame, jlong end_frame, jlong tail_end_frame) {
    (void)cls;
    SmartPcmState *state = candidate_buffer(env, state_buffer, 1, sizeof(*state));
    if (!state || (uintptr_t)state % _Alignof(SmartPcmState) || state->graph.sample_rate <= 0 ||
        !storage_buffer || !pcm || (sample_bytes != 2 && sample_bytes != 3 && sample_bytes != 4) ||
        offset < 0 || offset % sample_bytes || frames < 0) return JNI_FALSE;
    float *storage = (*env)->GetDirectBufferAddress(env, storage_buffer);
    unsigned char *data = (*env)->GetDirectBufferAddress(env, pcm);
    const jlong bytes = (*env)->GetDirectBufferCapacity(env, storage_buffer);
    if (!storage || (uintptr_t)storage % _Alignof(float) || bytes < 0 ||
        !data || (uintptr_t)data % sample_bytes ||
        (*env)->GetDirectBufferCapacity(env, pcm) <
            (jlong)offset + (jlong)frames * 2 * sample_bytes) return JNI_FALSE;
    return tahoe_smart_reverb_pcm_dynamic(&state->graph, &state->send,
                                          storage, (size_t)bytes / sizeof(float),
                                          data + offset, frames, sample_bytes,
                                          song_frame, start_frame, end_frame, tail_end_frame)
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_filterStyleEightPcm(
        JNIEnv *env, jclass cls, jobject pcm, jint offset, jint frames, jint channels,
        jint sample_bytes, jint sample_rate, jfloat high_cutoff, jfloat low_cutoff,
        jobject history) {
    (void)cls;
    if (frames < 1 || channels < 1 || channels > 8 || sample_rate <= 0
            || (sample_bytes != 2 && sample_bytes != 4) || offset < 0 || offset % sample_bytes) return JNI_FALSE;
    const int sections = 2;
    unsigned char *data = (*env)->GetDirectBufferAddress(env, pcm);
    double *state = candidate_buffer(env, history, sections * channels, 4 * sizeof(double));
    const jlong required = (jlong)offset + (jlong)frames * channels * sample_bytes;
    if (!data || !state || (*env)->GetDirectBufferCapacity(env, pcm) < required) return JNI_FALSE;
    const AmAppleFilterMath math = {filter_exp10, cos, sin};
    double coefficients[2][5];
    am_apple_style8_filter_coefficients(AM_APPLE_HIGHPASS, high_cutoff, 0.0f,
                                        sample_rate, &math, coefficients[0]);
    am_apple_style8_filter_coefficients(AM_APPLE_LOWPASS, low_cutoff, 0.0f,
                                        sample_rate, &math, coefficients[1]);
    return am_apple_style8_filter_pcm(data + offset, frames, channels, sample_bytes,
                                     coefficients, sections, state) ? JNI_TRUE : JNI_FALSE;
}

/* General scheduling bridge: recipe-specific anchor/origin construction belongs
 * to planning. Do not synthesize style-8 boundaries for other style IDs. */
JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_probeBeatMatchedSchedule(
        JNIEnv *env, jclass clazz, jint style, jint relationship,
        jdoubleArray outgoing, jlong outgoing_intervals, jdoubleArray outgoing_anchors,
        jdoubleArray incoming, jlong incoming_intervals, jdoubleArray incoming_anchors,
        jobject output, jobject workspace) {
    (void)clazz;
    enum { CAPACITY = 1024, MAX_ANCHORS = 256 };
    typedef struct {
        double boundaries[CAPACITY];
        AmApplePlaybackPoint points[CAPACITY];
        AmAppleTimeStretchingStep steps[2][CAPACITY];
    } ScheduleScratch;
    _Static_assert(sizeof(ScheduleScratch) == CAPACITY * 128 &&
                   __builtin_offsetof(ScheduleScratch, steps) == CAPACITY * 32 &&
                   sizeof(AmAppleTimeStretchingStep) == 48,
                   "General schedule layout must match Java reader");
    jint *counts = candidate_buffer(env, output, 2, sizeof(*counts));
    if (!counts) return AM_APPLE_TIMELINE_INVALID;
    counts[0] = counts[1] = 0;
    if (style < 0 || relationship < 0) return AM_APPLE_TIMELINE_INVALID;
    ScheduleScratch *scratch = candidate_buffer(env, workspace, 1, sizeof(*scratch));
    if (!scratch) return AM_APPLE_TIMELINE_CAPACITY;
    jdoubleArray values[] = {outgoing, incoming};
    jdoubleArray anchor_inputs[] = {outgoing_anchors, incoming_anchors};
    const long long intervals[] = {outgoing_intervals, incoming_intervals};
    double anchors[2][MAX_ANCHORS];
    AmAppleBeatMatchedLane lanes[2] = {0};
    for (unsigned lane = 0; lane < 2; ++lane) {
        if (!values[lane] || (*env)->GetArrayLength(env, values[lane]) != 7 ||
            !anchor_inputs[lane]) return AM_APPLE_TIMELINE_INVALID;
        jsize count = (*env)->GetArrayLength(env, anchor_inputs[lane]);
        if (count < 0 || count > MAX_ANCHORS) return AM_APPLE_TIMELINE_CAPACITY;
        double v[7];
        (*env)->GetDoubleArrayRegion(env, values[lane], 0, 7, v);
        if ((*env)->ExceptionCheck(env)) return AM_APPLE_TIMELINE_INVALID;
        for (unsigned j = 0; j < 7; ++j)
            if (!__builtin_isfinite(v[j])) return AM_APPLE_TIMELINE_INVALID;
        if (v[6] != 0 && v[6] != 1) return AM_APPLE_TIMELINE_INVALID;
        (*env)->GetDoubleArrayRegion(env, anchor_inputs[lane], 0, count, anchors[lane]);
        if ((*env)->ExceptionCheck(env)) return AM_APPLE_TIMELINE_INVALID;
        for (jsize j = 0; j < count; ++j)
            if (!__builtin_isfinite(anchors[lane][j]) ||
                (j && anchors[lane][j] <= anchors[lane][j-1])) return AM_APPLE_TIMELINE_INVALID;
        lanes[lane].region = (AmAppleTimeRange){v[0], v[1]};
        lanes[lane].beat_intervals = intervals[lane];
        lanes[lane].anchors = anchors[lane];
        lanes[lane].anchor_count = (unsigned long)count;
        const AmApplePlaybackEndState previous = {v[4], v[5]};
        int status = am_apple_prepare_clock_origin(v[2], v[3], v[6] ? &previous : 0,
                                                   &lanes[lane].origin);
        if (status != AM_APPLE_TIMELINE_OK) return status;
    }
    AmAppleStepBuffer result[] = {
        {scratch->steps[0], CAPACITY, 0}, {scratch->steps[1], CAPACITY, 0}};
    const AmAppleClockMath math = {log, exp};
    int status = am_apple_build_beat_matched_steps(lanes, (unsigned)relationship, (unsigned)style,
            am_apple_default_step_duration(), &math, scratch->boundaries, scratch->points,
            CAPACITY, result);
    if (status == AM_APPLE_TIMELINE_OK) {
        counts[0] = (jint)result[0].count;
        counts[1] = (jint)result[1].count;
    }
    return status;
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoeDuration_probeStyleEightSchedule(
        JNIEnv *env, jclass clazz, jdouble lead_start, jdouble lead_end, jlong lead_intervals,
        jdouble follow_start, jdouble follow_end, jlong follow_intervals, jint multiplier,
        jdoubleArray lead_previous, jdoubleArray follow_previous,
        jobject output, jobject workspace) {
    (void)clazz;
    jint *counts = candidate_buffer(env, output, 2, sizeof(*counts));
    if (!counts) return AM_APPLE_TIMELINE_INVALID;
    const AmAppleTimeRange regions[] = {{lead_start, lead_end}, {follow_start, follow_end}};
    const long long intervals[] = {lead_intervals, follow_intervals};
    const AmAppleClockMath math = {log, exp};
    AmAppleStyle8Boundaries preferred;
    int status = am_apple_resolve_style8_candidate_boundaries(regions, intervals, multiplier,
                                                              &math, &preferred);
    if (status != AM_APPLE_TIMELINE_OK) return status;

    /* A null array means a lane without a preceding transition; the pointer is
     * only set when the caller supplied both components. */
    AmApplePlaybackEndState previous_storage[2];
    const AmApplePlaybackEndState *previous[2] = {0, 0};
    jdoubleArray previous_inputs[] = {lead_previous, follow_previous};
    for (unsigned int lane = 0; lane < 2; ++lane) {
        if (!previous_inputs[lane]) continue;
        if ((*env)->GetArrayLength(env, previous_inputs[lane]) != 2)
            return AM_APPLE_TIMELINE_INVALID;
        jdouble state[2];
        (*env)->GetDoubleArrayRegion(env, previous_inputs[lane], 0, 2, state);
        if ((*env)->ExceptionCheck(env)) return AM_APPLE_TIMELINE_INVALID;
        previous_storage[lane] = (AmApplePlaybackEndState){state[0], state[1]};
        previous[lane] = &previous_storage[lane];
    }

    const AmAppleStyle8LaneTiming timing[] = {
        {regions[0], lead_intervals, lead_start, preferred.outgoing_only, previous[0]},
        {regions[1], follow_intervals, follow_start, preferred.common[2], previous[1]},
    };
    enum { CAPACITY = 1024 };
    typedef struct {
        double boundaries[CAPACITY];
        AmApplePlaybackPoint points[CAPACITY];
        AmAppleTimeStretchingStep steps[2][CAPACITY];
    } ScheduleScratch;
    _Static_assert(sizeof(ScheduleScratch) == CAPACITY * 128 &&
                   __builtin_offsetof(ScheduleScratch, steps) == CAPACITY * 32 &&
                   sizeof(AmAppleTimeStretchingStep) == 48,
                   "Schedule scratch must match the Java step reader");
    ScheduleScratch *scratch = candidate_buffer(env, workspace, 1, sizeof(*scratch));
    if (!scratch) return AM_APPLE_TIMELINE_CAPACITY;
    AmAppleStepBuffer lanes[] = {
        {scratch->steps[0], CAPACITY, 0}, {scratch->steps[1], CAPACITY, 0},
    };
    status = am_apple_build_style8_steps(timing, &preferred, multiplier, am_apple_default_step_duration(),
                                         &math, scratch->boundaries, scratch->points, CAPACITY, lanes);
    if (status == AM_APPLE_TIMELINE_OK) {
        counts[0] = (jint)lanes[0].count;
        counts[1] = (jint)lanes[1].count;
    }
    return status;
}


__attribute__((visibility("default")))
double Java_dev_amautomix_diagnostics_TahoeDuration_loudnessFrequency(
        void *env, void *clazz, int sample_count, long long duration_ms) {
    (void)env;
    (void)clazz;
    double frequency;
    if (sample_count <= 0 || !am_apple_infer_loudness_frequency(
            (unsigned long)sample_count, am_apple_catalog_duration_seconds(duration_ms), &frequency)) {
        return 0.0;
    }
    return frequency;
}

/* JNI primitive arguments only. The environment and declaring class are unused. */
__attribute__((visibility("default")))
int Java_dev_amautomix_diagnostics_TahoeDuration_complexities(
        void *env, void *clazz, long long metadata_ms, long long upstream_us) {
    (void)env;
    (void)clazz;
    return (int)am_apple_duration_complexities(
            am_apple_catalog_duration_seconds(metadata_ms), (double)upstream_us / 1000000.0,
            upstream_us >= 0);
}

__attribute__((visibility("default")))
double Java_dev_amautomix_diagnostics_TahoeDuration_fallbackSeconds(
        void *env, void *clazz, long long metadata_ms, long long upstream_us) {
    (void)env;
    (void)clazz;
    return am_apple_fallback_duration(
            am_apple_catalog_duration_seconds(metadata_ms), (double)upstream_us / 1000000.0,
            upstream_us >= 0);
}

__attribute__((visibility("default")))
float Java_dev_amautomix_diagnostics_TahoeDuration_fallbackGain(
        void *env, void *clazz, double outgoing, double incoming, int track, double time) {
    (void)env;
    (void)clazz;
    AmAppleAutomationRamp ramps[2];
    if (track < 0 || track > 1 || am_apple_fallback_gain_ramps(outgoing, incoming, ramps) != 1) {
        return __builtin_nanf("");
    }
    const AmAppleAutomationMath math = {0, sqrt, 0, 0};
    return (float)am_apple_automation_ramp_value(&ramps[track], &math, time);
}

__attribute__((visibility("default")))
unsigned char Java_dev_amautomix_diagnostics_TahoeDuration_significantVocalInterval(
        void *env, void *clazz, double start, double end, int strength, double lead_end) {
    (void)env;
    (void)clazz;
    if (strength < 0 || strength > 4) return 0;
    const AmAppleVocalInterval interval = {{start, end}, (unsigned char)strength};
    return (unsigned char)am_apple_significant_leading_vocals(&interval, 1, lead_end);
}

__attribute__((visibility("default")))
double Java_dev_amautomix_diagnostics_TahoeDuration_vocalScoreFactor(
        void *env, void *clazz, unsigned char significant) {
    (void)env;
    (void)clazz;
    const AmAppleBarCompatibility neutral_bars = {1.0, 1, 0};
    const double base = am_apple_style8_score(0.0, AM_APPLE_TEMPO_SAME, 0, neutral_bars, 1.0, 0);
    const double adjusted = am_apple_style8_score(0.0, AM_APPLE_TEMPO_SAME, significant,
                                                  neutral_bars, 1.0, 0);
    return adjusted / base;
}

extern double log(double value);

__attribute__((visibility("default")))
int Java_dev_amautomix_diagnostics_TahoeDuration_windowRelationship(
        void *env, void *clazz, double lead_period, double follow_period, int follow_bars) {
    (void)env;
    (void)clazz;
    unsigned int relation = am_apple_tempo_relationship(lead_period, 1, follow_period, 1, 0, log);
    AmAppleBarCompatibility bars = am_apple_candidate_bars(8, follow_bars, relation);
    return bars.matching_eight_bars ? (int)relation : -1;
}

static AmNewTimePitchStream *pcm_stream(JNIEnv *env, jobject state) {
    void *address = candidate_buffer(env, state, 1, sizeof(AmNewTimePitchStream));
    if ((unsigned long long)address % _Alignof(AmNewTimePitchStream) != 0) return 0;
    return address;
}

static short *stream_pcm(JNIEnv *env, jobject pcm, jint offset, jint frames, unsigned int channels) {
    if (!pcm || offset < 0 || frames < 0 || (offset % sizeof(short)) != 0 ||
        (channels != 1 && channels != 2)) return 0;
    jlong end = (jlong)offset + (jlong)frames * channels * sizeof(short);
    if ((*env)->GetDirectBufferCapacity(env, pcm) < end) return 0;
    char *address = (*env)->GetDirectBufferAddress(env, pcm);
    if (!address || (unsigned long long)address % _Alignof(short) != 0) return 0;
    return (short *)(address + offset);
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoePcmStream_nativeStorageSize(
        JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return sizeof(AmNewTimePitchStream);
}

JNIEXPORT jboolean JNICALL Java_dev_amautomix_diagnostics_TahoePcmStream_nativeInit(
        JNIEnv *env, jclass clazz, jobject state, jint window, jint channels) {
    (void)clazz;
    return am_new_time_pitch_stream_init(pcm_stream(env, state), window, channels);
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoePcmStream_nativeQueue(
        JNIEnv *env, jclass clazz, jobject state, jobject pcm, jint offset, jint frames) {
    (void)clazz;
    AmNewTimePitchStream *stream = pcm_stream(env, state);
    if (!stream) return -1;
    const short *input = stream_pcm(env, pcm, offset, frames, stream->channels);
    return input ? (jint)am_new_time_pitch_stream_queue(stream, input, frames) : -1;
}

static float *stream_pcm_float(JNIEnv *env, jobject pcm, jint offset, jint frames, unsigned int channels) {
    if (!pcm || offset < 0 || frames < 0 || (offset % (jint)sizeof(float)) != 0 ||
        (channels != 1 && channels != 2)) return 0;
    jlong end = (jlong)offset + (jlong)frames * channels * sizeof(float);
    if ((*env)->GetDirectBufferCapacity(env, pcm) < end) return 0;
    char *address = (*env)->GetDirectBufferAddress(env, pcm);
    if (!address || (unsigned long long)address % _Alignof(float) != 0) return 0;
    return (float *)(address + offset);
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoePcmStream_nativeQueueFloat(
        JNIEnv *env, jclass clazz, jobject state, jobject pcm, jint offset, jint frames) {
    (void)clazz;
    AmNewTimePitchStream *stream = pcm_stream(env, state);
    if (!stream) return -1;
    const float *input = stream_pcm_float(env, pcm, offset, frames, stream->channels);
    return input ? (jint)am_new_time_pitch_stream_queue_float(stream, input, frames) : -1;
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoePcmStream_nativeDrainFloat(
        JNIEnv *env, jclass clazz, jobject state, jobject pcm, jint offset, jint frames) {
    (void)clazz;
    AmNewTimePitchStream *stream = pcm_stream(env, state);
    if (!stream) return -1;
    float *output = stream_pcm_float(env, pcm, offset, frames, stream->channels);
    return output ? (jint)am_new_time_pitch_stream_drain_float(stream, output, frames) : -1;
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoePcmStream_nativeProcess(
        JNIEnv *env, jclass clazz, jobject state, jdouble rate) {
    (void)clazz;
    AmNewTimePitchStream *stream = pcm_stream(env, state);
    return stream ? (jint)am_new_time_pitch_stream_process(stream, rate) : -1;
}

JNIEXPORT void JNICALL Java_dev_amautomix_diagnostics_TahoePcmStream_nativeFinish(
        JNIEnv *env, jclass clazz, jobject state) {
    (void)clazz;
    AmNewTimePitchStream *stream = pcm_stream(env, state);
    if (stream) am_new_time_pitch_stream_finish(stream);
}

JNIEXPORT jint JNICALL Java_dev_amautomix_diagnostics_TahoePcmStream_nativeDrain(
        JNIEnv *env, jclass clazz, jobject state, jobject pcm, jint offset, jint frames) {
    (void)clazz;
    AmNewTimePitchStream *stream = pcm_stream(env, state);
    if (!stream) return -1;
    short *output = stream_pcm(env, pcm, offset, frames, stream->channels);
    return output ? (jint)am_new_time_pitch_stream_drain(stream, output, frames) : -1;
}
