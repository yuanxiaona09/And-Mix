#include "apple_schedule.h"

/* Tahoe 25G83 0x27ecf437c boundary loop.
 *
 * The original routine walks each preferred anchor and only inserts a grid
 * point while two whole steps still fit before that anchor:
 *
 *   while (2 * step <= anchor - current) { current += step; append(current); }
 *   if (last anchor) append(last);
 *   else if (anchor - current >= step) append(anchor);
 *
 * Thus 0.0 -> 0.5 becomes 0.0, 0.2, 0.5 (not 0.0, 0.2, 0.4, 0.5).
 * 0.0 -> 0.4 becomes 0.0, 0.2, 0.4.  A non-final anchor closer than one step
 * is folded away; the final preferred anchor is always preserved.
 */
int am_apple_generate_boundaries(const double *anchors, unsigned long anchor_count,
                                 double preferred_step, double *output,
                                 unsigned long capacity, unsigned long *output_count) {
    if (!output_count) return AM_APPLE_TIMELINE_INVALID;
    *output_count = 0;
    if (!__builtin_isfinite(preferred_step) || preferred_step <= 0 ||
        !__builtin_isfinite(preferred_step + preferred_step) ||
        (anchor_count && !anchors) || (capacity && !output)) return AM_APPLE_TIMELINE_INVALID;
    for (unsigned long i = 0; i < anchor_count; ++i) {
        if (!__builtin_isfinite(anchors[i]) || (i && anchors[i] <= anchors[i - 1])) {
            return AM_APPLE_TIMELINE_INVALID;
        }
    }
    if (anchor_count == 0) return AM_APPLE_TIMELINE_OK;

    double previous = anchors[0];
    const double end = anchors[anchor_count - 1];
    const double span = end - previous;
    if (!__builtin_isfinite(span)) return AM_APPLE_TIMELINE_INVALID;
    if (span < preferred_step) return AM_APPLE_TIMELINE_OK;
    if (!capacity) return AM_APPLE_TIMELINE_CAPACITY;

    unsigned long count = 0;
    output[count++] = previous;
    const double two_steps = preferred_step + preferred_step;
    for (unsigned long i = 0; i < anchor_count; ++i) {
        const double anchor = anchors[i];
        double remaining = anchor - previous;
        while (two_steps <= remaining) {
            if (count == capacity) return AM_APPLE_TIMELINE_CAPACITY;
            previous += preferred_step;
            output[count++] = previous;
            remaining = anchor - previous;
        }
        if (i + 1 == anchor_count) {
            if (previous != anchor) {
                if (count == capacity) return AM_APPLE_TIMELINE_CAPACITY;
                previous = anchor;
                output[count++] = previous;
            }
        } else if (remaining >= preferred_step) {
            if (count == capacity) return AM_APPLE_TIMELINE_CAPACITY;
            previous = anchor;
            output[count++] = previous;
        }
    }
    *output_count = count;
    return AM_APPLE_TIMELINE_OK;
}

int am_apple_prepare_lane_anchors(const double preferred[4], double anchors[4],
                                  unsigned long *anchor_count) {
    if (!anchor_count) return AM_APPLE_TIMELINE_INVALID;
    *anchor_count = 0;
    if (!preferred || !anchors) return AM_APPLE_TIMELINE_INVALID;

    double sorted[4];
    unsigned long count = 0;
    for (unsigned long i = 0; i < 4; ++i) {
        const double time = preferred[i];
        if (!__builtin_isfinite(time)) return AM_APPLE_TIMELINE_INVALID;
        unsigned long index = 0;
        while (index < count && sorted[index] < time) ++index;
        if (index < count && sorted[index] == time) continue;
        for (unsigned long j = count; j > index; --j) sorted[j] = sorted[j - 1];
        sorted[index] = time;
        ++count;
    }
    for (unsigned long i = 0; i < count; ++i) anchors[i] = sorted[i];
    *anchor_count = count;
    return AM_APPLE_TIMELINE_OK;
}
