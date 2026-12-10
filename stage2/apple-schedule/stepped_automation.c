#include "apple_schedule.h"

int am_apple_pack_automation_ramps(const AmAppleAutomationPoint *points, unsigned long point_count,
                                  AmAppleAutomationRamp *ramps, unsigned long capacity,
                                  unsigned long *ramp_count) {
    *ramp_count = 0;
    unsigned long count = 0;
    for (unsigned long i = 1; i < point_count; ++i) {
        const AmAppleAutomationPoint *previous = &points[i - 1];
        const AmAppleAutomationPoint *next = &points[i];
        if (previous->curve_tag > 251) {
            break;
        }
        if (!__builtin_isfinite(previous->song_time) || !__builtin_isfinite(next->song_time) ||
            next->song_time < previous->song_time) {
            return AM_APPLE_TIMELINE_INVALID;
        }
        if (count == capacity) {
            return AM_APPLE_TIMELINE_CAPACITY;
        }
        ramps[count++] = (AmAppleAutomationRamp){
            previous->value, next->value, previous->song_time, next->song_time, previous->curve_tag,
        };
    }
    *ramp_count = count;
    return AM_APPLE_TIMELINE_OK;
}

void am_apple_sample_automation(const AmApplePlaybackPoint *boundaries, unsigned long boundary_count,
                               const AmAppleAutomationPoint *points, unsigned long point_count,
                               const AmAppleAutomationRamp *ramps, unsigned long ramp_count,
                               double initial_value,
                               const AmAppleAutomationMath *math, AmAppleAutomationSample *output) {
    for (unsigned long i = 0; i < boundary_count; ++i) {
        double time = boundaries[i].song;
        double value = initial_value;
        if (point_count != 0) {
            value = points[0].value;
            if (time >= points[0].song_time) {
                value = points[point_count - 1].value;
                /* Tahoe walks the materialized continuous ramps backwards and
                 * includes both boundaries, preferring the later ramp at a join. */
                for (unsigned long j = ramp_count; j != 0; --j) {
                    const AmAppleAutomationRamp *ramp = &ramps[j - 1];
                    if (time >= ramp->start_time && time <= ramp->end_time) {
                        value = am_apple_automation_ramp_value(ramp, math, time);
                        break;
                    }
                }
            }
        }
        output[i] = (AmAppleAutomationSample){value, boundaries[i]};
    }
}
