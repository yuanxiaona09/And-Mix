#include "apple_schedule.h"
#include <limits.h>

#pragma clang fp contract(off)

double am_apple_candidate_score(double overlap, double base_weight, const double *factors,
                                unsigned long count) {
    double score = base_weight;
    for (unsigned long i = 0; i < count; ++i) {
        score *= factors[i];
    }
    return score > 0.0 ? overlap * 0.001 + score : score;
}

double am_apple_style8_score(double overlap, unsigned int speed_tag, int significant_vocals,
                             AmAppleBarCompatibility bars, double trailing_loudness_ratio,
                             int has_loudness_ratio) {
    /* 25G83 0x27ecccb6c: the third factor is 0x27ecd0b6c's incoming bar
     * count divided by 8.0. The Java entry point supplies the normalized
     * score in bar_score; native candidate generation supplies the raw
     * adjusted count in bar_count. Keep the ratio as a legacy fallback for
     * old fixtures that do not carry a bar count. */
    const double bar_factor = (bars.has_bar_score & 1)
            ? bars.bar_score
            : (bars.has_bar_count & 1)
            ? bars.bar_count / 8.0
            : ((bars.has_ratio & 1) ? bars.scaled_ratio : 0.0);
    const double factors[] = {
        (speed_tag & 0xff) <= 251 ? 1.0 : 0.0,
        (significant_vocals & 1) ? 0.75 : 1.0,
        bar_factor,
        (has_loudness_ratio & 1) ? trailing_loudness_ratio : 1.0,
    };
    return am_apple_candidate_score(overlap, 10.0, factors, 4);
}

/* 25A354 0x2721b9898: six factors, kept in original multiplication order.
 * matched_bars is the resolved optional returned by bafd0; negative means missing.
 * eligibility and crossing are helper results, not invented metadata defaults. */
double am_apple_style9_score(double overlap, unsigned int speed_tag, int eligibility,
                             long long matched_bars, int crossing, int significant_vocals,
                             double loudness_ratio, int has_loudness_ratio) {
    const double factors[] = {
        (speed_tag & 0xff) <= 251 ? 1.0 : 0.0,
        (eligibility & 1) ? 1.0 : 0.0,
        matched_bars > 7 ? 1.0 : 0.0,
        (crossing & 1) ? 0.0 : 1.0,
        (significant_vocals & 1) ? 0.75 : 1.0,
        (has_loudness_ratio & 1) ? loudness_ratio : 1.0,
    };
    return am_apple_candidate_score(overlap, 15.0, factors, 6);
}

/* 25A354 0x2721b9b90: 25G83 predicate is before < 0xFC && 0xFB < after,
 * i.e. the pre-transform tempo is compatible and the post-transform tempo
 * is incompatible. The caller must supply the actual transformed candidate. */
double am_apple_style12_score(double overlap, unsigned int before_speed_tag,
                              unsigned int after_speed_tag, long long matched_bars,
                              int significant_vocals, double loudness_ratio, int has_loudness_ratio) {
    // 25G83 0x27ecccd08..0x27ecccd40: w20=tag(0.16) >= 0xFC && w8=tag(0.287) <= 0xFB.
    const double factors[] = {
        (before_speed_tag & 0xff) > 251 && (after_speed_tag & 0xff) < 252 ? 1.0 : 0.0,
        matched_bars > 7 ? 1.0 : 0.0,
        (significant_vocals & 1) ? 0.75 : 1.0,
        (has_loudness_ratio & 1) ? loudness_ratio : 1.0,
    };
    return am_apple_candidate_score(overlap, 10.0, factors, 4);
}

int am_apple_build_loudness_map(const float *values, unsigned long count, double duration,
                                AmAppleLoudnessSample *samples, unsigned long capacity) {
    double frequency;
    if (!values || !samples || count > capacity ||
        !am_apple_infer_loudness_frequency(count, duration, &frequency) ||
        !(frequency > 0.0)) return 0;
    const double period = 1.0 / frequency;
    for (unsigned long i = 0; i < count; ++i) {
        samples[i] = (AmAppleLoudnessSample){(double)values[i], period * (double)i};
    }
    return 1;
}

int am_apple_dead_air_regions(const AmAppleLoudnessSample *outgoing, unsigned long outgoing_count,
                              double outgoing_duration, const AmAppleLoudnessSample *incoming,
                              unsigned long incoming_count, double incoming_duration,
                              AmAppleDeadAirRegions *regions) {
    // The original rejects the outgoing map when its last sample differs by 2 s or more.
    if (!outgoing || !outgoing_count || !regions ||
        !(__builtin_fabs(outgoing_duration - outgoing[outgoing_count - 1].time) < 2.0)) return 0;

    const double tail_start = outgoing_duration > 10.0 ? outgoing_duration - 10.0 : 0.0;
    const AmAppleLoudnessSample *outgoing_start = 0;
    // The original scans a reversed copy and uses its last sample if all are quiet.
    for (unsigned long index = outgoing_count; index > 0; --index) {
        const AmAppleLoudnessSample *sample = &outgoing[index - 1];
        if (!(sample->time >= tail_start && sample->time <= outgoing_duration)) continue;
        outgoing_start = sample;
        if (sample->loudness > -30.0) break;
    }
    if (!outgoing_start) return 0;

    const double head_end = incoming_duration < 10.0 ? incoming_duration : 10.0;
    double incoming_start = 0.0;
    for (unsigned long index = 0; incoming && index < incoming_count; ++index) {
        const AmAppleLoudnessSample *sample = &incoming[index];
        if (sample->time <= head_end && sample->loudness >= -50.0) {
            incoming_start = sample->time;
            break;
        }
    }

    const double outgoing_remaining = outgoing_duration - outgoing_start->time;
    const double incoming_remaining = incoming_duration - incoming_start;
    const double length = incoming_remaining < outgoing_remaining ? incoming_remaining : outgoing_remaining;
    if (!(length >= 0.0)) return 0;
    *regions = (AmAppleDeadAirRegions){
        {outgoing_start->time, outgoing_start->time + length},
        {incoming_start, incoming_start + length},
    };
    return 1;
}

static double mean_loudness(const AmAppleLoudnessSample *samples, unsigned long count,
                            AmAppleTimeRange range) {
    double total = 0.0;
    unsigned long selected = 0;
    for (unsigned long i = 0; i < count; ++i) {
        if (samples[i].time < range.start || range.end < samples[i].time) continue;
        total += samples[i].loudness;
        ++selected;
    }
    return selected ? total / (double)selected : 0.0;
}

int am_apple_trailing_loudness_ratio(const AmAppleLoudnessSample *samples, unsigned long count,
                                    int has_vocal_map, AmAppleTimeRange incoming,
                                    double trailing_duration, double *ratio) {
    if (!has_vocal_map || !samples || !ratio) return 0;
    const double region = mean_loudness(samples, count, incoming);
    if (!(region < 0.0)) return 0;
    const AmAppleTimeRange trailing = {incoming.end, incoming.end + trailing_duration};
    if (trailing.end < trailing.start) return 0;
    const double tail = mean_loudness(samples, count, trailing);
    if (!(tail < 0.0)) return 0;
    *ratio = region / tail;
    return 1;
}

int am_apple_significant_leading_vocals(const AmAppleVocalInterval *intervals,
                                       unsigned long count, double lead_end) {
    if (!intervals || lead_end < 0.0) return 0;
    unsigned int strongest = 0;
    for (unsigned long i = 0; i < count; ++i) {
        if (lead_end < intervals[i].range.start || intervals[i].range.end < 0.0) continue;
        if (intervals[i].strength > strongest) strongest = intervals[i].strength;
    }
    return strongest >= 3 && strongest != 5;
}

extern double am_apple_quantize_segment_bpm(long long beat_intervals, double elapsed);

int am_apple_segment_bpm(double elapsed, long long beat_intervals, double *bpm) {
    if (!bpm || !(elapsed > 0.0) || !__builtin_isfinite(elapsed) || beat_intervals <= 0) return 0;
    const double rounded = am_apple_quantize_segment_bpm(beat_intervals, elapsed);
    if (!(rounded > 0.0) || !__builtin_isfinite(rounded)) return 0;
    *bpm = rounded;
    return 1;
}

int am_apple_build_tempo_segments(const AmAppleTempoSpan *spans, unsigned long count,
                                  AmAppleTempoSegment *segments, unsigned long capacity,
                                  unsigned long *written) {
    *written = 0;
    unsigned long first = 0;
    unsigned long produced = 0;
    double duration_sum = 0.0;
    for (unsigned long i = 0; i < count; ++i) {
        const AmAppleTempoSpan *span = &spans[i];
        const double duration = span->time.end - span->time.start;
        if (span->first_beat < 0 || span->end_beat <= span->first_beat ||
            !(duration > 0.0) || !__builtin_isfinite(duration)) return 0;
        const unsigned long run_count = i - first;
        if (run_count != 0) {
            const long long intervals = spans[first].end_beat - spans[first].first_beat;
            const double mean_duration = duration_sum / (double)run_count;
            if (__builtin_fabs(duration - mean_duration) > 0.040000001 ||
                span->end_beat - span->first_beat != intervals) {
                if (run_count >= 5) {
                    double bpm;
                    if (produced == capacity || !am_apple_segment_bpm(mean_duration, intervals, &bpm)) return 0;
                    segments[produced++] = (AmAppleTempoSegment){
                        spans[first].first_beat, spans[i - 1].end_beat, {bpm, 0},
                    };
                }
                first = i;
                duration_sum = 0.0;
            }
        }
        duration_sum += duration;
    }
    const unsigned long run_count = count - first;
    if (run_count >= 5) {
        double bpm;
        const long long intervals = spans[first].end_beat - spans[first].first_beat;
        if (produced == capacity ||
            !am_apple_segment_bpm(duration_sum / (double)run_count, intervals, &bpm)) return 0;
        segments[produced++] = (AmAppleTempoSegment){
            spans[first].first_beat, spans[count - 1].end_beat, {bpm, 0},
        };
    }
    *written = produced;
    return 1;
}

const AmAppleCandidateTempo *am_apple_tempo_at_candidate_start(AmAppleCandidateTempoMap map) {
    if (!map.segments) return 0;
    for (unsigned long i = 0; i < map.count; ++i) {
        const AmAppleTempoSegment *segment = &map.segments[i];
        if (segment->first_beat <= map.first_beat && map.first_beat < segment->end_beat_exclusive) {
            return &segment->tempo;
        }
    }
    return 0;
}

double am_apple_style8_beat_score(double overlap, AmAppleCandidateTempoMap outgoing_tempo,
                                  AmAppleCandidateTempoMap incoming_tempo,
                                  double (*natural_log)(double),
                                  AmAppleBarCompatibility bars, AmAppleTimeRange incoming,
                                  const AmAppleLoudnessSample *samples, unsigned long count,
                                  const AmAppleVocalInterval *vocals, unsigned long vocal_count,
                                  const AmAppleIndexedBeat *beats, unsigned long beat_count) {
    const AmAppleCandidateTempo *outgoing = am_apple_tempo_at_candidate_start(outgoing_tempo);
    const AmAppleCandidateTempo *incoming_speed = am_apple_tempo_at_candidate_start(incoming_tempo);
    if (!outgoing || !incoming_speed) return 0.0;
    const unsigned int speed_tag = am_apple_tempo_relationship(
        outgoing->value, outgoing->is_period, incoming_speed->value, incoming_speed->is_period,
        0, natural_log);
    if (speed_tag == AM_APPLE_TEMPO_INCOMPATIBLE) return 0.0;
    double ratio = 0.0;
    const double incoming_duration = incoming.end - incoming.start;
    const int has_ratio = am_apple_trailing_loudness_ratio(
        samples, count, vocals != 0, incoming, incoming_duration, &ratio);
    int significant_vocals = 0;
    const long long first_beat = incoming_tempo.first_beat;
    if (vocals && beats && first_beat >= LLONG_MIN + 4) {
        const long long lead_beat = first_beat - 4;
        for (unsigned long i = 0; i < beat_count; ++i) {
            if (beats[i].number != lead_beat) continue;
            significant_vocals = am_apple_significant_leading_vocals(vocals, vocal_count, beats[i].start);
            break;
        }
    }
    return am_apple_style8_score(overlap, speed_tag, significant_vocals, bars, ratio, has_ratio);
}

int am_apple_rank_style8(const AmAppleStyle8Candidate *candidates, unsigned long candidate_count,
                         double (*natural_log)(double),
                         const AmAppleLoudnessSample *samples, unsigned long sample_count,
                         const AmAppleVocalInterval *vocals, unsigned long vocal_count,
                         const AmAppleIndexedBeat *beats, unsigned long beat_count,
                         unsigned long *highest_index, double *highest_score, unsigned long *ties) {
    *highest_index = candidate_count;
    *highest_score = 0.0;
    *ties = 0;
    for (unsigned long i = 0; i < candidate_count; ++i) {
        const AmAppleStyle8Candidate *candidate = &candidates[i];
        const double score = am_apple_style8_beat_score(
            candidate->overlap, candidate->outgoing_tempo, candidate->incoming_tempo, natural_log,
            candidate->bars, candidate->incoming, samples, sample_count,
            vocals, vocal_count, beats, beat_count);
        if (!(score > 0.0) || !__builtin_isfinite(score)) continue;
        if (score > *highest_score) {
            *highest_index = i;
            *highest_score = score;
            *ties = 1;
        } else if (score == *highest_score) {
            ++*ties;
        }
    }
    return *ties != 0;
}

AmAppleBarCompatibility am_apple_candidate_bars(long long outgoing, long long incoming,
                                               unsigned int relationship) {
    AmAppleBarCompatibility result = {0};
    if (outgoing < 0 || incoming < 0 || relationship > AM_APPLE_TEMPO_DOUBLE) return result;
    if (relationship == AM_APPLE_TEMPO_HALF) {
        incoming /= 2;
    } else if (relationship == AM_APPLE_TEMPO_DOUBLE) {
        if (incoming > LLONG_MAX / 2) return result;
        incoming *= 2;
    }
    const long long matching = outgoing < incoming ? outgoing : incoming;
    result.matching_eight_bars = matching >= 8;
    if (outgoing > 0 && incoming > 0) {
        result.scaled_ratio = (double)incoming / (double)outgoing;
        result.has_ratio = 1;
    }
    /* 0x27ecd0b6c returns the adjusted count even when the pair is not an
     * exact eight-bar match. Style 8 scores that count divided by 8.0. */
    if (outgoing >= 0 && incoming >= 0) {
        result.bar_count = (double)incoming;
        result.has_bar_count = 1;
    }
    return result;
}

int am_apple_beat_matched_rates(AmAppleTimeRange outgoing_region, AmAppleTimeRange incoming_region,
                              long long outgoing_intervals, long long incoming_intervals,
                              unsigned int relationship, AmAppleTransitionRates *out) {
    const double multipliers[] = {0.5, 1.0, 2.0};
    double outgoing_span = outgoing_region.end - outgoing_region.start;
    double incoming_span = incoming_region.end - incoming_region.start;
    if (!out || relationship > AM_APPLE_TEMPO_DOUBLE ||
        outgoing_intervals <= 0 || incoming_intervals <= 0 ||
        !(outgoing_span > 0) || !__builtin_isfinite(outgoing_span) ||
        !(incoming_span > 0) || !__builtin_isfinite(incoming_span)) return 0;
    double ratio = multipliers[relationship] * (double)incoming_intervals / (double)outgoing_intervals;
    double adjusted_span = incoming_span / ratio;
    double outgoing_end = outgoing_span / adjusted_span;
    double incoming_initial = adjusted_span / outgoing_span;
    double ramp_start = incoming_region.start - adjusted_span;
    if (!__builtin_isfinite(outgoing_end) || !(outgoing_end > 0) ||
        !__builtin_isfinite(incoming_initial) || !(incoming_initial > 0) ||
        !__builtin_isfinite(ramp_start)) return 0;
    const AmAppleAutomationRamp ramp = {
        incoming_initial, 1.0, ramp_start, incoming_region.end, 128,
    };
    double incoming_start = am_apple_automation_ramp_value(&ramp, 0, incoming_region.start);
    *out = (AmAppleTransitionRates){1.0, outgoing_end, incoming_start, 1.0};
    return 1;
}

static double resolve_rate_time(AmAppleTimeRange region, double span, AmAppleRelativeTime point) {
    double absolute = region.start + (span * point.relative + point.offset_seconds);
    if (absolute < region.start) return region.start;
    return region.end < absolute ? region.end : absolute;
}

int am_apple_resolve_rate_ramp(AmAppleTimeRange region, double placement_span,
                              AmAppleRelativeTime first, AmAppleRelativeTime last,
                              double first_rate, double last_rate, AmAppleRateRamp *out) {
    if (!out || !__builtin_isfinite(region.start) || !__builtin_isfinite(region.end) ||
        region.end < region.start || !__builtin_isfinite(placement_span) || placement_span < 0 ||
        !__builtin_isfinite(first.relative) || !__builtin_isfinite(first.offset_seconds) ||
        !__builtin_isfinite(last.relative) || !__builtin_isfinite(last.offset_seconds) ||
        !__builtin_isfinite(first_rate) || !__builtin_isfinite(last_rate) ||
        first_rate <= 0 || last_rate <= 0) return 0;
    double begin = resolve_rate_time(region, placement_span, first);
    double end = resolve_rate_time(region, placement_span, last);
    if (!__builtin_isfinite(begin) || !__builtin_isfinite(end)) return 0;
    if (end < begin) {
        begin += (end - begin) * 0.5;
        end = begin;
    }
    *out = (AmAppleRateRamp){first_rate, last_rate, {begin, end}, {128}};
    return 1;
}

int am_apple_outgoing_end_downbeats(const long long *first_phrase_bar,
                                    const AmAppleDownbeat *downbeats, unsigned long count,
                                    double earliest, AmAppleDownbeat *output,
                                    unsigned long capacity, unsigned long *written) {
    *written = 0;
    if (!first_phrase_bar) return 1;
    long long phrase_bar = *first_phrase_bar;
    unsigned long match = 0;
    // Tahoe 0x2721a1a24 requires an exact matching downbeat in this grid.
    while (match < count && downbeats[match].bar_index != phrase_bar) ++match;
    if (match == count) return 1;
    unsigned long selected = 0;
    for (unsigned long i = 0; i < count; ++i) {
        const AmAppleDownbeat *beat = &downbeats[i];
        // Tahoe 0x2721b71c4 and 0x2721b726c: later bars on the four-bar grid.
        if (beat->bar_index <= phrase_bar ||
            (beat->bar_index & 3) != (phrase_bar & 3) ||
            beat->beat.seconds < earliest) continue;
        if (selected == capacity) return 0;
        output[selected++] = *beat;
    }
    *written = selected;
    return 1;
}

int am_apple_incoming_end_downbeats(const AmAppleDownbeat *sections, unsigned long count,
                                    double latest, long long minimum_bars, AmAppleDownbeat *output,
                                    unsigned long capacity, unsigned long *written) {
    *written = 0;
    unsigned long selected = 0;
    int first = 1;
    for (unsigned long i = 0; i < count; ++i) {
        const AmAppleDownbeat *section = &sections[i];
        if (latest < section->beat.seconds) continue;
        // Tahoe 0x2721b5220 checks only the first surviving section.
        int discard = first && section->bar_index < minimum_bars;
        first = 0;
        if (discard) continue;
        if (selected == capacity) return 0;
        output[selected++] = *section;
    }
    *written = selected;
    return 1;
}

int am_apple_candidate_nominal_range(const AmAppleDownbeat *end, long long lookback_bars,
                                     const AmAppleDownbeat *downbeats, unsigned long count,
                                     AmAppleDownbeat output[2]) {
    if (end->bar_index < 0 || lookback_bars < 0) return 0;
    long long threshold = end->bar_index - lookback_bars;
    AmAppleDownbeat start = *end;
    // Tahoe 25A354, 0x2721a1890 and 0x2721a18e0–0x2721a190c.
    for (unsigned long i = 0; i < count; ++i) {
        if (downbeats[i].bar_index >= threshold) {
            start = downbeats[i];
            break;
        }
    }
    output[0] = start;
    output[1] = *end;
    return 1;
}

int am_apple_candidate_intervals_stable(AmAppleTimeRange region, long long first_ordinal,
                                        long long last_ordinal, const AmAppleBeatPoint *beats,
                                        unsigned long count) {
    if (first_ordinal < 0 || last_ordinal <= first_ordinal || !(region.end > region.start)) {
        return 0;
    }
    double mean = (region.end - region.start) / (double)(last_ordinal - first_ordinal);
    const AmAppleBeatPoint *previous = 0;
    // Tahoe 25A354, 0x2721b7864 loads this tolerance from 0x27221e418.
    for (unsigned long i = 0; i < count; ++i) {
        const AmAppleBeatPoint *beat = &beats[i];
        if (beat->ordinal < first_ordinal || beat->ordinal > last_ordinal) continue;
        if (previous && __builtin_fabs((beat->seconds - previous->seconds) - mean) > 0.031) {
            return 0;
        }
        previous = beat;
    }
    return 1;
}

int am_apple_candidate_stable_suffix(const AmAppleDownbeat nominal[2],
                                     const AmAppleStableBeatRange *ranges, unsigned long range_count,
                                     const AmAppleBeatPoint *beats, unsigned long beat_count,
                                     AmAppleDownbeat output[2]) {
    AmAppleDownbeat end = nominal[1];
    for (unsigned long i = 0; i < range_count; ++i) {
        const AmAppleStableBeatRange *range = &ranges[i];
        // Tahoe chooses the first stable range containing the nominal endpoint.
        if (end.bar_index < range->first.bar_index || end.bar_index > range->last_bar_index) continue;
        AmAppleDownbeat start = nominal[0];
        if (range->first.bar_index >= start.bar_index && range->first.bar_index <= end.bar_index) {
            start = range->first;
        }
        AmAppleTimeRange time = {start.beat.seconds, end.beat.seconds};
        if (!am_apple_candidate_intervals_stable(time, start.beat.ordinal, end.beat.ordinal,
                                                 beats, beat_count)) {
            return 0;
        }
        output[0] = start;
        output[1] = end;
        return 1;
    }
    return 0;
}

int am_apple_build_candidate_ranges(const AmAppleDownbeat *ends, unsigned long end_count,
                                    long long lookback_bars,
                                    const AmAppleDownbeat *downbeats, unsigned long downbeat_count,
                                    const AmAppleStableBeatRange *stable_ranges, unsigned long stable_count,
                                    const AmAppleBeatPoint *beats, unsigned long beat_count,
                                    AmAppleCandidateRange *output, unsigned long capacity,
                                    unsigned long *written) {
    *written = 0;
    if (lookback_bars < 0) return 0;
    unsigned long selected = 0;
    for (unsigned long i = 0; i < end_count; ++i) {
        AmAppleDownbeat nominal[2];
        AmAppleCandidateRange candidate;
        if (!am_apple_candidate_nominal_range(&ends[i], lookback_bars, downbeats, downbeat_count,
                                              nominal)) return 0;
        if (!am_apple_candidate_stable_suffix(nominal, stable_ranges, stable_count, beats, beat_count,
                                              candidate.bounds)) continue;
        if (selected == capacity) return 0;
        output[selected++] = candidate;
    }
    *written = selected;
    return 1;
}

int am_apple_candidate_mean_bpm(const AmAppleBeatSpan *spans, unsigned long count,
                               double *output) {
    if (count == 0) return 0;
    double sum = 0.0;
    for (unsigned long i = 0; i < count; ++i) {
        const AmAppleBeatSpan *span = &spans[i];
        double elapsed = span->last_beat_seconds - span->first_beat_seconds;
        if (!(elapsed > 0.0) || !__builtin_isfinite(elapsed) || span->beat_intervals <= 0) {
            return 0;
        }
        double period = elapsed / (double)span->beat_intervals;
        sum += 60.0 / period;
    }
    if (!__builtin_isfinite(sum)) return 0;
    *output = sum / (double)count;
    return 1;
}

int am_apple_scaled_incoming_boundary(unsigned int relationship, long long end_ordinal,
                                      long long span, long long available,
                                      const long long *boundaries, unsigned long count,
                                      unsigned long *index) {
    if (end_ordinal < 0 || span < 0) return 0;
    long long scaled;
    switch (relationship) {
    case AM_APPLE_TEMPO_HALF:
        if (available < 0 || span > LLONG_MAX / 2) return 0;
        scaled = span * 2;
        if (available < scaled) scaled = available;
        break;
    case AM_APPLE_TEMPO_DOUBLE:
        scaled = span / 2;
        break;
    default:
        return 0;
    }
    long long target = end_ordinal - scaled;
    for (unsigned long i = 0; i < count; ++i) {
        if (boundaries[i] == target) {
            *index = i;
            return 1;
        }
    }
    return 0;
}

static unsigned int tempo_relationship(double lead, int lead_is_period,
                                       double follow, int follow_is_period,
                                       int expanded, int nearest_only, double (*natural_log)(double)) {
    const double multipliers[] = {0.5, 1.0, 2.0};
    if (!(lead > 0.0) || !(follow > 0.0) || !__builtin_isfinite(lead) ||
        !__builtin_isfinite(follow) || !natural_log) {
        return AM_APPLE_TEMPO_INCOMPATIBLE;
    }
    double lead_bpm = lead_is_period ? 60.0 / lead : lead;
    double lead_log = natural_log(lead_bpm);
    unsigned int best = 0;
    double best_distance = __builtin_huge_val();
    double matched = follow;
    for (unsigned int tag = 0; tag < 3; ++tag) {
        double ratio = multipliers[tag];
        double candidate = tag == 1 ? follow
            : follow_is_period ? follow / ratio : follow * ratio;
        double bpm = follow_is_period ? 60.0 / candidate : candidate;
        double distance = __builtin_fabs(natural_log(bpm) - lead_log);
        if (tag == 0 || distance < best_distance) {
            best = tag;
            best_distance = distance;
            matched = candidate;
        }
    }
    if (nearest_only) return best;
    // The equality path converts only the period operand when units differ.
    double comparable_lead = lead_is_period && !follow_is_period ? lead_bpm : lead;
    double comparable_follow = follow_is_period && !lead_is_period ? 60.0 / matched : matched;
    if (comparable_lead == comparable_follow) {
        return best;
    }
    return best_distance <= (expanded ? 0.287 : 0.16)
        ? best | AM_APPLE_TEMPO_STRETCHED : AM_APPLE_TEMPO_INCOMPATIBLE;
}

unsigned int am_apple_tempo_relationship(double lead, int lead_is_period,
                                        double follow, int follow_is_period,
                                        int expanded, double (*natural_log)(double)) {
    return tempo_relationship(lead, lead_is_period, follow, follow_is_period, expanded, 0, natural_log);
}

unsigned int am_apple_nearest_tempo_multiplier(double lead_bpm, double follow_bpm,
                                               double (*natural_log)(double)) {
    return tempo_relationship(lead_bpm, 0, follow_bpm, 0, 0, 1, natural_log);
}
