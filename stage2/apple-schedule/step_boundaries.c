#include "apple_schedule.h"

int am_apple_map_synchronized_point(const AmAppleClockOrigin origins[2],
                                    const AmAppleRateRamp *const ramps[2],
                                    const AmAppleClockMath *math, double transition_time,
                                    AmAppleSynchronizedPoint *point) {
    if (!origins || !ramps || !point || !__builtin_isfinite(transition_time))
        return AM_APPLE_TIMELINE_INVALID;
    AmApplePlaybackPoint lanes[2];
    for (unsigned int lane = 0; lane < 2; ++lane) {
        const AmApplePlaybackPoint origin = origins[lane].origin;
        const AmAppleRateRamp *ramp = ramps[lane];
        if (!__builtin_isfinite(origin.song) || !__builtin_isfinite(origin.stretched_song) ||
            !__builtin_isfinite(origin.transition)) return AM_APPLE_TIMELINE_INVALID;
        if (ramp && transition_time >= origin.transition) {
            if (!math || !math->log || !math->exp ||
                !__builtin_isfinite(ramp->start_rate) || ramp->start_rate <= 0 ||
                !__builtin_isfinite(ramp->end_rate) || ramp->end_rate <= 0 ||
                !__builtin_isfinite(ramp->song_window.start) ||
                !__builtin_isfinite(ramp->song_window.end) ||
                ramp->song_window.end < ramp->song_window.start)
                return AM_APPLE_TIMELINE_INVALID;
            am_apple_map_point(&origins[lane], ramp, math, transition_time, &lanes[lane]);
        } else {
            /* Preserve Apple's arithmetic order, including cancellation. */
            double stretched = origin.stretched_song + (transition_time - origin.transition);
            double song = origin.song + (stretched - origin.stretched_song);
            lanes[lane] = (AmApplePlaybackPoint){song, stretched, transition_time};
        }
    }
    *point = (AmAppleSynchronizedPoint){lanes[0].song, lanes[0].stretched_song,
        lanes[1].song, lanes[1].stretched_song, lanes[0].transition};
    return AM_APPLE_TIMELINE_OK;
}

int am_apple_measure_stretched_span(AmAppleTimeRange range, const AmAppleClockOrigin *origin,
                                    const AmAppleRateRamp *ramp, const AmAppleClockMath *math,
                                    double *span) {
    if (!span || !origin || !__builtin_isfinite(range.start) || !__builtin_isfinite(range.end) ||
        range.end < range.start || !__builtin_isfinite(origin->origin.song) ||
        !__builtin_isfinite(origin->origin.stretched_song) ||
        (ramp && (!math || !math->log || !math->exp ||
                  !__builtin_isfinite(ramp->start_rate) || ramp->start_rate <= 0 ||
                  !__builtin_isfinite(ramp->end_rate) || ramp->end_rate <= 0 ||
                  !__builtin_isfinite(ramp->song_window.start) ||
                  !__builtin_isfinite(ramp->song_window.end) ||
                  ramp->song_window.end < ramp->song_window.start))) return AM_APPLE_TIMELINE_INVALID;

    const double endpoints[] = {range.start, range.end};
    double stretched[2];
    for (unsigned int i = 0; i < 2; ++i) {
        if (ramp && endpoints[i] >= origin->origin.song) {
            AmApplePlaybackPoint point;
            am_apple_map_song_point(origin, ramp, math, endpoints[i], &point);
            stretched[i] = point.stretched_song;
        } else {
            stretched[i] = origin->origin.stretched_song + (endpoints[i] - origin->origin.song);
        }
    }
    const double duration = stretched[1] - stretched[0];
    if (!__builtin_isfinite(duration) || duration < 0) return AM_APPLE_TIMELINE_INVALID;
    *span = duration;
    return AM_APPLE_TIMELINE_OK;
}

int am_apple_unstructured_playback_range(const AmAppleTimeRange regions[2],
                                         const AmAppleClockOrigin origins[2],
                                         const AmAppleRateRamp *const ramps[2],
                                         const AmAppleClockMath *math,
                                         AmAppleTimeRange *range) {
    if (!regions || !origins || !ramps || !range) return AM_APPLE_TIMELINE_INVALID;
    double spans[2];
    for (unsigned int lane = 0; lane < 2; ++lane) {
        int status = am_apple_measure_stretched_span(regions[lane], &origins[lane],
                                                    ramps[lane], math, &spans[lane]);
        if (status != AM_APPLE_TIMELINE_OK) return status;
    }
    *range = (AmAppleTimeRange){0.0, spans[0] >= spans[1] ? spans[0] : spans[1]};
    return AM_APPLE_TIMELINE_OK;
}

int am_apple_prepare_clock_origin(double song, double transition,
                                  const AmApplePlaybackEndState *previous,
                                  AmAppleClockOrigin *origin) {
    if (!origin || !__builtin_isfinite(song) || !__builtin_isfinite(transition)) {
        return AM_APPLE_TIMELINE_INVALID;
    }
    double stretched_song = song;
    if (previous) {
        stretched_song = song + (previous->stretched_song - previous->song);
        if (!__builtin_isfinite(stretched_song)) return AM_APPLE_TIMELINE_INVALID;
    }
    *origin = (AmAppleClockOrigin){{song, stretched_song, transition}, {0}};
    return AM_APPLE_TIMELINE_OK;
}

int am_apple_prepare_unstructured_clock(const AmAppleTimeRange regions[2],
                                        const AmApplePlaybackEndState *const previous[2],
                                        AmAppleUnstructuredClock *clock) {
    if (!regions || !previous || !clock) return AM_APPLE_TIMELINE_INVALID;
    AmAppleUnstructuredClock result;
    AmAppleClockOrigin local[2];
    const AmAppleRateRamp *const no_ramps[2] = {0, 0};
    for (unsigned int lane = 0; lane < 2; ++lane) {
        int status = am_apple_prepare_clock_origin(regions[lane].start, 0.0, 0, &local[lane]);
        if (status != AM_APPLE_TIMELINE_OK) return status;
        status = am_apple_prepare_clock_origin(regions[lane].start, 0.0,
                                               previous[lane], &result.origins[lane]);
        if (status != AM_APPLE_TIMELINE_OK) return status;
    }
    int status = am_apple_unstructured_playback_range(regions, local, no_ramps, 0, &result.playback);
    if (status != AM_APPLE_TIMELINE_OK) return status;
    *clock = result;
    return AM_APPLE_TIMELINE_OK;
}

int am_apple_pack_steps(const AmApplePlaybackPoint *points, unsigned long point_count,
                        AmAppleTimeStretchingStep *steps, unsigned long capacity,
                        unsigned long *output_count) {
    if (!output_count) return AM_APPLE_TIMELINE_INVALID;
    *output_count = 0;
    if ((point_count && !points) || (capacity && !steps)) return AM_APPLE_TIMELINE_INVALID;
    if (point_count < 2) return AM_APPLE_TIMELINE_OK;
    if (point_count - 1 > capacity) return AM_APPLE_TIMELINE_CAPACITY;

    for (unsigned long i = 1; i < point_count; ++i) {
        const AmApplePlaybackPoint first = points[i - 1];
        const AmApplePlaybackPoint last = points[i];
        steps[i - 1] = (AmAppleTimeStretchingStep){
            {first.song, last.song},
            {first.stretched_song, last.stretched_song},
            {first.transition, last.transition},
        };
    }
    if (!am_apple_validate_lane((AmAppleScheduleLane){steps, point_count - 1})) {
        return AM_APPLE_TIMELINE_INVALID;
    }
    *output_count = point_count - 1;
    return AM_APPLE_TIMELINE_OK;
}

int am_apple_evaluate_boundaries(const AmAppleClockOrigin *origin, const AmAppleRateRamp *ramp,
                                  const AmAppleClockMath *math, const double *boundaries,
                                  unsigned long count, AmApplePlaybackPoint *points) {
    if (!origin || !ramp || !math || !math->log || !math->exp ||
        (count && (!boundaries || !points))) return AM_APPLE_TIMELINE_INVALID;
    if (!__builtin_isfinite(origin->origin.song) ||
        !__builtin_isfinite(origin->origin.stretched_song) ||
        !__builtin_isfinite(origin->origin.transition) ||
        !__builtin_isfinite(ramp->start_rate) || ramp->start_rate <= 0 ||
        !__builtin_isfinite(ramp->end_rate) || ramp->end_rate <= 0 ||
        !__builtin_isfinite(ramp->song_window.start) ||
        !__builtin_isfinite(ramp->song_window.end) ||
        ramp->song_window.end < ramp->song_window.start) return AM_APPLE_TIMELINE_INVALID;

    for (unsigned long i = 0; i < count; ++i) {
        const double time = boundaries[i];
        if (!__builtin_isfinite(time) || (i && time <= boundaries[i - 1])) {
            return AM_APPLE_TIMELINE_INVALID;
        }
        if (time < origin->origin.transition) {
            // The original step generator handles pre-origin times outside the ramp mapper.
            const double stretched = origin->origin.stretched_song + (time - origin->origin.transition);
            const double song = origin->origin.song + (stretched - origin->origin.stretched_song);
            points[i] = (AmApplePlaybackPoint){song, stretched, time};
        } else {
            am_apple_map_point(origin, ramp, math, time, &points[i]);
        }
        if (!__builtin_isfinite(points[i].song) || !__builtin_isfinite(points[i].stretched_song)) {
            return AM_APPLE_TIMELINE_INVALID;
        }
    }
    return AM_APPLE_TIMELINE_OK;
}

static int build_lane(const AmAppleBeatMatchedLane *lane, double start_rate, double end_rate,
                      unsigned int style_id, unsigned int lane_index, double preferred_step,
                      const AmAppleClockMath *math,
                      double *boundaries, AmApplePlaybackPoint *points, unsigned long scratch_capacity,
                      const AmAppleStepBuffer *result, unsigned long *result_count) {
    AmAppleRateRamp ramp;
    if (!am_apple_resolve_style_rate_ramp(style_id, lane_index, lane->region,
                                         start_rate, end_rate, &ramp)) {
        return AM_APPLE_TIMELINE_INVALID;
    }
    unsigned long count;
    int status = am_apple_generate_boundaries(lane->anchors, lane->anchor_count, preferred_step,
                                              boundaries, scratch_capacity, &count);
    if (status != AM_APPLE_TIMELINE_OK) return status;
    status = am_apple_evaluate_boundaries(&lane->origin, &ramp, math, boundaries, count, points);
    if (status != AM_APPLE_TIMELINE_OK) return status;
    return am_apple_pack_steps(points, count, result->steps, result->capacity, result_count);
}

int am_apple_build_beat_matched_steps(const AmAppleBeatMatchedLane lanes[2],
                                     unsigned int relationship, unsigned int style_id, double preferred_step,
                                     const AmAppleClockMath *math, double *boundaries,
                                     AmApplePlaybackPoint *points, unsigned long scratch_capacity,
                                     AmAppleStepBuffer result[2]) {
    if (!result) return AM_APPLE_TIMELINE_INVALID;
    result[0].count = result[1].count = 0;
    if (!lanes) return AM_APPLE_TIMELINE_INVALID;
    AmAppleTransitionRates rates;
    if (!am_apple_beat_matched_rates(lanes[0].region, lanes[1].region,
                                     lanes[0].beat_intervals, lanes[1].beat_intervals,
                                     relationship, &rates)) {
        return AM_APPLE_TIMELINE_INVALID;
    }
    unsigned long outgoing_count, incoming_count;
    int status = build_lane(&lanes[0], rates.outgoing_start, rates.outgoing_end,
                            style_id, 0, preferred_step, math, boundaries, points, scratch_capacity,
                            &result[0], &outgoing_count);
    if (status != AM_APPLE_TIMELINE_OK) return status;
    status = build_lane(&lanes[1], rates.incoming_start, rates.incoming_end,
                        style_id, 1, preferred_step, math, boundaries, points, scratch_capacity,
                        &result[1], &incoming_count);
    if (status != AM_APPLE_TIMELINE_OK) return status;
    result[0].count = outgoing_count;
    result[1].count = incoming_count;
    return AM_APPLE_TIMELINE_OK;
}

int am_apple_resolve_style8_boundaries(double outgoing_span, double incoming_span,
                                       AmAppleStyle8Boundaries *preferred) {
    if (!preferred || !__builtin_isfinite(outgoing_span) || outgoing_span < 0 ||
        !__builtin_isfinite(incoming_span) || incoming_span < 0) {
        return AM_APPLE_TIMELINE_INVALID;
    }
    double incoming_start = outgoing_span - incoming_span;
    if (incoming_start <= 0) incoming_start = 0;
    const double midpoint = incoming_start + (outgoing_span - incoming_start) * 0.5;
    *preferred = (AmAppleStyle8Boundaries){
        0, {outgoing_span, midpoint, incoming_start}, outgoing_span,
    };
    return AM_APPLE_TIMELINE_OK;
}

int am_apple_resolve_style8_candidate_boundaries(const AmAppleTimeRange regions[2],
                                                 const long long beat_intervals[2],
                                                 unsigned int relationship,
                                                 const AmAppleClockMath *math,
                                                 AmAppleStyle8Boundaries *preferred) {
    AmAppleTransitionRates rates;
    if (!regions || !beat_intervals || !preferred ||
        !am_apple_beat_matched_rates(regions[0], regions[1], beat_intervals[0],
                                    beat_intervals[1], relationship, &rates)) {
        return AM_APPLE_TIMELINE_INVALID;
    }
    const double starts[] = {rates.outgoing_start, rates.incoming_start};
    const double ends[] = {rates.outgoing_end, rates.incoming_end};
    double spans[2];
    for (unsigned int i = 0; i < 2; ++i) {
        AmAppleRateRamp ramp;
        if (!am_apple_resolve_style_rate_ramp(8, i, regions[i], starts[i], ends[i], &ramp)) {
            return AM_APPLE_TIMELINE_INVALID;
        }
        /* The strategy measures on a temporary clock whose two song origins
         * both equal the start of this candidate region. */
        const double start = regions[i].start;
        const AmAppleClockOrigin origin = {{start, start, 0}, {0}};
        int status = am_apple_measure_stretched_span(regions[i], &origin, &ramp, math, &spans[i]);
        if (status != AM_APPLE_TIMELINE_OK) return status;
    }
    return am_apple_resolve_style8_boundaries(spans[0], spans[1], preferred);
}

int am_apple_build_style8_steps(const AmAppleStyle8LaneTiming timing[2],
                                const AmAppleStyle8Boundaries *preferred,
                                unsigned int relationship, double preferred_step,
                                const AmAppleClockMath *math, double *boundaries,
                                AmApplePlaybackPoint *points, unsigned long scratch_capacity,
                                AmAppleStepBuffer result[2]) {
    if (!result) return AM_APPLE_TIMELINE_INVALID;
    result[0].count = result[1].count = 0;
    if (!timing || !preferred) return AM_APPLE_TIMELINE_INVALID;

    const double raw[2][4] = {
        {preferred->outgoing_only, preferred->common[0], preferred->common[1], preferred->common[2]},
        {preferred->common[0], preferred->common[1], preferred->common[2], preferred->incoming_only},
    };
    double anchors[2][4];
    AmAppleBeatMatchedLane lanes[2] = {0};
    for (unsigned int i = 0; i < 2; ++i) {
        lanes[i].region = timing[i].region;
        lanes[i].beat_intervals = timing[i].beat_intervals;
        lanes[i].anchors = anchors[i];
        int status = am_apple_prepare_clock_origin(timing[i].song_origin, timing[i].transition_origin,
                                                    timing[i].previous, &lanes[i].origin);
        if (status != AM_APPLE_TIMELINE_OK) return status;
        status = am_apple_prepare_lane_anchors(raw[i], anchors[i], &lanes[i].anchor_count);
        if (status != AM_APPLE_TIMELINE_OK) return status;
    }
    return am_apple_build_beat_matched_steps(lanes, relationship, 8, preferred_step, math,
                                            boundaries, points, scratch_capacity, result);
}
