#include "apple_schedule.h"
#include <limits.h>

_Static_assert(sizeof(AmAppleMediaTime) == 24, "CoreMedia time layout");
_Static_assert(sizeof(AmAppleMediaMapping) == 96, "CoreMedia mapping layout");

enum { TIMESCALE = 1000000000, TIME_VALID = 1, TIME_ROUNDED = 2 };

static int make_time(double seconds, AmAppleMediaTime *time) {
    double ticks = seconds * TIMESCALE;
    if (!(ticks > -0x1p63 && ticks < 0x1p63)) {
        return 0;
    }
    long long value = (long long)ticks;
    unsigned int flags = TIME_VALID;
    if ((double)value / TIMESCALE != seconds) {
        flags |= TIME_ROUNDED;
    }
    *time = (AmAppleMediaTime){value, TIMESCALE, flags, 0};
    return 1;
}

static int make_range(AmAppleTimeRange seconds, AmAppleMediaRange *range) {
    AmAppleMediaTime start, end;
    if (!make_time(seconds.start, &start) || !make_time(seconds.end, &end)) {
        return 0;
    }
    if (end.value < start.value) {
        *range = (AmAppleMediaRange){0};
        return 1;
    }
    if (start.value < 0 && end.value > LLONG_MAX + start.value) {
        return 0;
    }
    *range = (AmAppleMediaRange){start, {end.value - start.value, TIMESCALE, start.flags | end.flags, 0}};
    return 1;
}

int am_apple_step_to_media_mapping(const AmAppleTimeStretchingStep *step, AmAppleMediaMapping *mapping) {
    AmAppleMediaMapping result;
    if (!step || !mapping || !make_range(step->song, &result.source) ||
        !make_range(step->stretched_song, &result.target)) {
        return AM_APPLE_TIMELINE_INVALID;
    }
    *mapping = result;
    return AM_APPLE_TIMELINE_OK;
}
