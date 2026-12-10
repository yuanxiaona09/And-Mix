#include "apple_schedule.h"

static int valid_range(AmAppleTimeRange range) {
    return __builtin_isfinite(range.start) && __builtin_isfinite(range.end)
           && range.end > range.start;
}

int am_apple_validate_lane(AmAppleScheduleLane lane) {
    if (lane.count && !lane.steps) return 0;
    for (unsigned long i = 0; i < lane.count; ++i) {
        AmAppleTimeStretchingStep range;
        am_apple_copy_time_range(&lane.steps[i], &range);
        if (!valid_range(range.song) || !valid_range(range.stretched_song)
            || !valid_range(range.transition)) return 0;
        if (i && range.transition.start < lane.steps[i - 1].transition.end) return 0;
        double rate = am_apple_playback_rate(&lane.steps[i]);
        if (!__builtin_isfinite(rate) || rate <= 0) return 0;
    }
    return 1;
}

static int select_lane(AmAppleScheduleLane lane, double time, AmAppleLaneSelection *selection) {
    unsigned long first = 0;
    unsigned long last = lane.count;
    while (first < last) {
        unsigned long midpoint = first + (last - first) / 2;
        if (lane.steps[midpoint].transition.end <= time) {
            first = midpoint + 1;
        } else {
            last = midpoint;
        }
    }
    if (first == lane.count || time < lane.steps[first].transition.start) return 0;

    am_apple_copy_time_range(&lane.steps[first], &selection->range);
    selection->rate = am_apple_playback_rate(&lane.steps[first]);
    return 1;
}

unsigned int am_apple_select_dual(AmAppleScheduleLane outgoing, AmAppleScheduleLane incoming,
                                  double transition_time, AmAppleDualSelection *selection) {
    if (!selection || !__builtin_isfinite(transition_time)) return 0;
    unsigned int mask = 0;
    if (select_lane(outgoing, transition_time, &selection->outgoing)) mask |= AM_APPLE_OUTGOING;
    if (select_lane(incoming, transition_time, &selection->incoming)) mask |= AM_APPLE_INCOMING;
    return mask;
}
