#ifndef AM_APPLE_SCHEDULE_H
#define AM_APPLE_SCHEDULE_H

typedef struct {
    double start;
    double end;
} AmAppleTimeRange;

typedef struct {
    AmAppleTimeRange song;
    AmAppleTimeRange stretched_song;
    AmAppleTimeRange transition;
} AmAppleTimeStretchingStep;

/* Apple returns zero when the stretched interval has no positive duration. */
double am_apple_playback_rate(const AmAppleTimeStretchingStep *step);
void am_apple_copy_time_range(const AmAppleTimeStretchingStep *step,
                             AmAppleTimeStretchingStep *range);

typedef struct {
    const AmAppleTimeStretchingStep *steps;
    unsigned long count;
} AmAppleScheduleLane;

typedef struct {
    AmAppleTimeStretchingStep range;
    double rate;
} AmAppleLaneSelection;

typedef struct {
    AmAppleLaneSelection outgoing;
    AmAppleLaneSelection incoming;
} AmAppleDualSelection;

enum {
    AM_APPLE_OUTGOING = 1,
    AM_APPLE_INCOMING = 2,
};

/* Validate arrays once before playback. Callers own their storage. */
int am_apple_validate_lane(AmAppleScheduleLane lane);

/* Look up materialized steps on the shared transition clock. The result mask
 * indicates which lanes have an active step. Inactive outputs are untouched. */
unsigned int am_apple_select_dual(AmAppleScheduleLane outgoing, AmAppleScheduleLane incoming,
                                  double transition_time, AmAppleDualSelection *selection);

double am_apple_default_step_duration(void);
double am_apple_min_step_duration(void);
double am_apple_max_step_duration(void);

/* Tahoe's fallback when loudness samples have no explicit frequency.
 * Pass the duration in seconds used for the analysis. Returns 1 if the Swift
 * routine produced a value, or 0 with output untouched. */
int am_apple_infer_loudness_frequency(unsigned long sample_count, double duration_seconds,
                                     double *frequency);

/* Convert the matching catalog song's durationInMillis as Tahoe does before
 * constructing MusicKitAnalysis. The caller handles missing or invalid durations. */
double am_apple_catalog_duration_seconds(long long catalog_duration_ms);

enum {
    AM_APPLE_COMPLEXITY_FALLBACK = 1u << 0,
    AM_APPLE_COMPLEXITY_CROSSFADE = 1u << 1,
    AM_APPLE_COMPLEXITY_EFFECTS = 1u << 2,
    AM_APPLE_COMPLEXITY_STRETCH_AND_EFFECTS = 1u << 3,
};

/* Apply Tahoe's duration filter alone. Intersect with other planner constraints
 * before choosing a transition. Expected and actual refer to the same audio variant. */
unsigned int am_apple_duration_complexities(double expected, double actual, int has_actual);

/* Choose the duration operand for the dedicated Fallback Cross-Fade candidate. */
double am_apple_fallback_duration(double expected, double actual, int has_actual);

/* Numerical region pair for Tahoe's dedicated fallback candidate.
 * Pass the selected durations for both tracks. On success, out contains
 * outgoing start/end and incoming start/end in seconds. Other candidate
 * constraints and automation are applied separately. */
int am_apple_fallback_regions(double outgoing, double incoming, double out[4]);

enum {
    AM_APPLE_TEMPO_HALF = 0,
    AM_APPLE_TEMPO_SAME = 1,
    AM_APPLE_TEMPO_DOUBLE = 2,
    AM_APPLE_TEMPO_STRETCHED = 128,
    AM_APPLE_TEMPO_INCOMPATIBLE = 252,
};

/* Tahoe tempo relationship. Each input is BPM, or seconds per beat if its
 * period flag is set. Results use the low byte of the Apple enum. */
unsigned int am_apple_tempo_relationship(double lead, int lead_is_period,
                                        double follow, int follow_is_period,
                                        int expanded, double (*natural_log)(double));
/* Select the closest multiplier for two valid candidate mean BPM values. */
unsigned int am_apple_nearest_tempo_multiplier(double lead_bpm, double follow_bpm,
                                               double (*natural_log)(double));

typedef struct {
    double first_beat_seconds;
    double last_beat_seconds;
    long long beat_intervals;
} AmAppleBeatSpan;

typedef struct {
    long long ordinal;
    double seconds;
} AmAppleBeatPoint;

typedef struct {
    AmAppleBeatPoint beat;
    long long bar_index;
} AmAppleDownbeat;

/* Select outgoing endpoints from downbeats and incoming endpoints from
 * section boundaries. Input order is preserved. */
int am_apple_outgoing_end_downbeats(const long long *first_phrase_bar,
                                    const AmAppleDownbeat *downbeats, unsigned long count,
                                    double earliest, AmAppleDownbeat *output,
                                    unsigned long capacity, unsigned long *written);
int am_apple_incoming_end_downbeats(const AmAppleDownbeat *sections, unsigned long count,
                                    double latest, long long minimum_bars, AmAppleDownbeat *output,
                                    unsigned long capacity, unsigned long *written);

/* Build the nominal range ending at a selected downbeat, before stable-range
 * adjustment. The output contains the start and end downbeats in that order. */
int am_apple_candidate_nominal_range(const AmAppleDownbeat *end, long long lookback_bars,
                                     const AmAppleDownbeat *downbeats, unsigned long count,
                                     AmAppleDownbeat output[2]);

typedef struct {
    AmAppleDownbeat first;
    long long last_bar_index;
} AmAppleStableBeatRange;

/* Keep the suffix of the nominal range covered by the first matching stable
 * range, then apply Tahoe's duration and beat-period gates. */
int am_apple_candidate_stable_suffix(const AmAppleDownbeat nominal[2],
                                     const AmAppleStableBeatRange *ranges, unsigned long range_count,
                                     const AmAppleBeatPoint *beats, unsigned long beat_count,
                                     AmAppleDownbeat output[2]);

typedef struct {
    AmAppleDownbeat bounds[2];
} AmAppleCandidateRange;

/* Build surviving candidates in endpoint order. Discard output on failure. */
int am_apple_build_candidate_ranges(const AmAppleDownbeat *ends, unsigned long end_count,
                                    long long lookback_bars,
                                    const AmAppleDownbeat *downbeats, unsigned long downbeat_count,
                                    const AmAppleStableBeatRange *stable_ranges, unsigned long stable_count,
                                    const AmAppleBeatPoint *beats, unsigned long beat_count,
                                    AmAppleCandidateRange *output, unsigned long capacity,
                                    unsigned long *written);

/* Test consecutive beat periods within the inclusive Tahoe candidate bounds.
 * Points are in analysis order. */
int am_apple_candidate_intervals_stable(AmAppleTimeRange region, long long first_ordinal,
                                        long long last_ordinal, const AmAppleBeatPoint *beats,
                                        unsigned long count);

/* Mean BPM for the already-resolved candidate beat spans. Returns zero and
 * leaves the output untouched for empty or invalid input. */
int am_apple_candidate_mean_bpm(const AmAppleBeatSpan *spans, unsigned long count,
                               double *output);

/* Find the incoming boundary at the exact ordinal derived by Tahoe after
 * resolving a candidate region. For HALF, available limits the doubled span
 * and boundaries contain downbeat ordinals. For DOUBLE, boundaries contain
 * beat ordinals and the span is halved using integer division.
 * On success the first matching array index is written to index. */
int am_apple_scaled_incoming_boundary(unsigned int relationship, long long end_ordinal,
                                      long long span, long long available,
                                      const long long *boundaries, unsigned long count,
                                      unsigned long *index);

typedef struct {
    double scaled_ratio;
    int has_ratio;
    int matching_eight_bars;
    /* 25G83 Style 8 uses the scaled incoming bar count divided by 8.0.
     * Native candidate generation stores the raw adjusted count here. */
    double bar_count;
    int has_bar_count;
    /* Java passes the already normalized Style 8 bar score (bars/8.0) here.
     * When set it takes precedence over the raw bar_count. */
    double bar_score;
    int has_bar_score;
} AmAppleBarCompatibility;

/* Compute the bar-count dimensions of Tahoe candidate scoring from resolved
 * counts and the unflagged region multiplier. Negative counts mean missing. */
AmAppleBarCompatibility am_apple_candidate_bars(long long outgoing, long long incoming,
                                               unsigned int relationship);

/* Combine the candidate's base weight, ordered scoring factors and measured
 * overlap. As in Tahoe, a nonpositive product gets no overlap bonus. */
double am_apple_candidate_score(double overlap, double base_weight, const double *factors,
                                unsigned long count);
double am_apple_style8_score(double overlap, unsigned int speed_tag, int significant_vocals,
                             AmAppleBarCompatibility bars, double trailing_loudness_ratio,
                             int has_loudness_ratio);

double am_apple_style9_score(double overlap, unsigned int speed_tag, int eligibility,
                             long long matched_bars, int crossing, int significant_vocals,
                             double loudness_ratio, int has_loudness_ratio);
double am_apple_style12_score(double overlap, unsigned int before_speed_tag,
                              unsigned int after_speed_tag, long long matched_bars,
                              int significant_vocals, double loudness_ratio, int has_loudness_ratio);

typedef struct {
    double loudness;
    double time;
} AmAppleLoudnessSample;

int am_apple_build_loudness_map(const float *values, unsigned long count, double duration,
                                AmAppleLoudnessSample *samples, unsigned long capacity);

typedef struct {
    AmAppleTimeRange outgoing;
    AmAppleTimeRange incoming;
} AmAppleDeadAirRegions;

int am_apple_dead_air_regions(const AmAppleLoudnessSample *outgoing, unsigned long outgoing_count,
                              double outgoing_duration, const AmAppleLoudnessSample *incoming,
                              unsigned long incoming_count, double incoming_duration,
                              AmAppleDeadAirRegions *regions);

int am_apple_trailing_loudness_ratio(const AmAppleLoudnessSample *samples, unsigned long count,
                                    int has_vocal_map, AmAppleTimeRange incoming,
                                    double trailing_duration, double *ratio);

typedef struct {
    AmAppleTimeRange range;
    unsigned char strength;
} AmAppleVocalInterval;

int am_apple_significant_leading_vocals(const AmAppleVocalInterval *intervals,
                                       unsigned long count, double lead_end);

typedef struct {
    long long number;
    double start;
} AmAppleIndexedBeat;

typedef struct {
    double value;
    int is_period;
} AmAppleCandidateTempo;

typedef struct {
    long long first_beat;
    long long end_beat_exclusive;
    AmAppleCandidateTempo tempo;
} AmAppleTempoSegment;

/* Finalize the BPM of a resolved Tahoe speed segment. */
int am_apple_segment_bpm(double elapsed, long long beat_intervals, double *bpm);

typedef struct {
    long long first_beat;
    long long end_beat;
    AmAppleTimeRange time;
} AmAppleTempoSpan;

/* Build speed segments from already-resolved rhythmic spans. Returns zero
 * for invalid input or insufficient capacity. Only written entries count. */
int am_apple_build_tempo_segments(const AmAppleTempoSpan *spans, unsigned long count,
                                  AmAppleTempoSegment *segments, unsigned long capacity,
                                  unsigned long *written);

typedef struct {
    const AmAppleTempoSegment *segments;
    unsigned long count;
    long long first_beat;
} AmAppleCandidateTempoMap;

const AmAppleCandidateTempo *am_apple_tempo_at_candidate_start(AmAppleCandidateTempoMap map);

double am_apple_style8_beat_score(double overlap, AmAppleCandidateTempoMap outgoing_tempo,
                                  AmAppleCandidateTempoMap incoming_tempo,
                                  double (*natural_log)(double),
                                  AmAppleBarCompatibility bars, AmAppleTimeRange incoming,
                                  const AmAppleLoudnessSample *samples, unsigned long count,
                                  const AmAppleVocalInterval *vocals, unsigned long vocal_count,
                                  const AmAppleIndexedBeat *beats, unsigned long beat_count);

typedef struct {
    double overlap;
    AmAppleCandidateTempoMap outgoing_tempo;
    AmAppleCandidateTempoMap incoming_tempo;
    AmAppleBarCompatibility bars;
    AmAppleTimeRange incoming;
} AmAppleStyle8Candidate;

/* Rank positions already resolved by the caller. Keep the first maximum in
 * input order and expose ties until Tahoe's ordering is verified. */
int am_apple_rank_style8(const AmAppleStyle8Candidate *candidates, unsigned long candidate_count,
                         double (*natural_log)(double),
                         const AmAppleLoudnessSample *samples, unsigned long sample_count,
                         const AmAppleVocalInterval *vocals, unsigned long vocal_count,
                         const AmAppleIndexedBeat *beats, unsigned long beat_count,
                         unsigned long *highest_index, double *highest_score, unsigned long *ties);

typedef struct {
    double start_value;
    double end_value;
    double start_time;
    double end_time;
    unsigned char curve_tag;
} AmAppleAutomationRamp;

/* Materialize the default style 1 output-gain ramps for the dedicated fallback
 * region pair. Durations are taken after the fallback duration policy. */
int am_apple_fallback_gain_ramps(double outgoing, double incoming, AmAppleAutomationRamp out[2]);
int am_apple_gapless_gain_ramps(AmAppleDeadAirRegions regions, AmAppleAutomationRamp out[2]);



typedef struct {
    double (*log2)(double);
    double (*sqrt)(double);
    double (*pow)(double, double);
    double (*exp2)(double);
} AmAppleAutomationMath;

/* The tag comes from an Apple continuous automation ramp. Pass identical time
 * units for both bounds and time. All four math callbacks must be supplied. */
double am_apple_automation_ramp_value(const AmAppleAutomationRamp *ramp,
                                    const AmAppleAutomationMath *math, double time);

typedef struct {
    double value;
    double song_time;
    unsigned char curve_tag;
} AmAppleAutomationPoint;

typedef struct {
    double song;
    double stretched_song;
    double transition;
} AmApplePlaybackPoint;

typedef struct {
    double value;
    AmApplePlaybackPoint time;
} AmAppleAutomationSample;

/* Sample finite mapped boundaries with their original automation point sequence
 * and corresponding materialized ramps. Output has boundary_count entries and
 * must not overlap the inputs. */
void am_apple_sample_automation(const AmApplePlaybackPoint *boundaries, unsigned long boundary_count,
                               const AmAppleAutomationPoint *points, unsigned long point_count,
                               const AmAppleAutomationRamp *ramps, unsigned long ramp_count,
                               double initial_value,
                               const AmAppleAutomationMath *math, AmAppleAutomationSample *output);

enum {
    AM_APPLE_TIMELINE_OK = 0,
    AM_APPLE_TIMELINE_INVALID = 1,
    AM_APPLE_TIMELINE_CAPACITY = 2,
};

/* Materialize adjacent Apple points using the outgoing point's curve tag.
 * A tag above 251 terminates the sequence. Times must be finite and ordered.
 * On error, discard the output and treat ramp_count as zero. */
int am_apple_pack_automation_ramps(const AmAppleAutomationPoint *points, unsigned long point_count,
                                  AmAppleAutomationRamp *ramps, unsigned long capacity,
                                  unsigned long *ramp_count);

typedef struct {
    long long value;
    int timescale;
    unsigned int flags;
    long long epoch;
} AmAppleMediaTime;

typedef struct {
    AmAppleMediaTime start;
    AmAppleMediaTime duration;
} AmAppleMediaRange;

typedef struct {
    AmAppleMediaRange source;
    AmAppleMediaRange target;
} AmAppleMediaMapping;

/* Apply the Tahoe CoreMedia conversion for finite ranges at the planner's fixed
 * timescale. Leave output untouched if shrinking the scale would be necessary.
 * A range reversed after quantization is represented as an invalid zero range. */
int am_apple_step_to_media_mapping(const AmAppleTimeStretchingStep *step, AmAppleMediaMapping *mapping);

/* Port of the Tahoe boundary loop for finite, strictly increasing anchors.
 * On failure, output_count is zero and the output buffer must be discarded. */
/* Sort and deduplicate one lane's four preferred transition boundaries. */
int am_apple_prepare_lane_anchors(const double preferred[4], double anchors[4],
                                  unsigned long *anchor_count);

int am_apple_generate_boundaries(const double *anchors, unsigned long anchor_count,
                                 double preferred_step, double *output,
                                 unsigned long capacity, unsigned long *output_count);

/* Pack successive points already evaluated by the Apple playback-time model. */
int am_apple_pack_steps(const AmApplePlaybackPoint *points, unsigned long point_count,
                        AmAppleTimeStretchingStep *steps, unsigned long capacity,
                        unsigned long *output_count);

/* Pinned Tahoe memory layout. Leave reserved fields zero. Rates must be finite
 * and positive. The ramp window uses original-song time. */
typedef struct {
    AmApplePlaybackPoint origin;
    unsigned char reserved[40];
} AmAppleClockOrigin;

typedef struct {
    double outgoing_song;
    double outgoing_stretched_song;
    double incoming_song;
    double incoming_stretched_song;
    double transition;
} AmAppleSynchronizedPoint;

typedef struct {
    double song;
    double stretched_song;
} AmApplePlaybackEndState;

/* A null previous state represents a lane without a preceding transition. */
int am_apple_prepare_clock_origin(double song, double transition,
                                  const AmApplePlaybackEndState *previous,
                                  AmAppleClockOrigin *origin);

typedef struct {
    double start_rate;
    double end_rate;
    AmAppleTimeRange song_window;
    unsigned char reserved[8];
} AmAppleRateRamp;

typedef struct {
    double outgoing_start;
    double outgoing_end;
    double incoming_start;
    double incoming_end;
} AmAppleTransitionRates;

/* Resolve the beat-matched strategy's four rate values from the chosen song
 * regions, beat interval counts, and unflagged tempo multiplier tag. */
int am_apple_beat_matched_rates(AmAppleTimeRange outgoing_region, AmAppleTimeRange incoming_region,
                              long long outgoing_intervals, long long incoming_intervals,
                              unsigned int relationship, AmAppleTransitionRates *out);

typedef struct {
    double relative;
    double offset_seconds;
} AmAppleRelativeTime;

typedef enum { AM_APPLE_GAIN, AM_APPLE_LOWPASS, AM_APPLE_HIGHPASS } AmAppleEffectKind;
typedef struct {
    double (*exp10)(double);
    double (*cos)(double);
    double (*sin)(double);
} AmAppleFilterMath;
/* Tahoe section coefficients in the order a1, a2, b0, b1, b2. */
void am_apple_style8_filter_coefficients(AmAppleEffectKind kind, float cutoff, float resonance,
                                         double sample_rate, const AmAppleFilterMath *math, double out[5]);
/* The input/output strides count float samples. History belongs to one channel. */
void am_apple_style8_filter_process(int frames, const float *input, int input_stride,
                                   float *output, int output_stride, const double coefficients[5],
                                   double input_history[2], double output_history[2]);
/* In-place interleaved PCM. Each section/channel uses four consecutive doubles of history. */
int am_apple_style8_filter_pcm(void *pcm, int frames, int channels, int sample_bytes,
                               const double coefficients[][5], int sections, double *history);
typedef enum { AM_APPLE_LINEAR, AM_APPLE_EASE_OUT_2, AM_APPLE_EASE_IN_4, AM_APPLE_EASE_OUT_HALF, AM_APPLE_EASE_IN_HALF } AmAppleEffectCurve;
typedef struct {
    unsigned int lane;
    AmAppleEffectKind kind;
    AmAppleEffectCurve curve;
    AmAppleRelativeTime start;
    AmAppleRelativeTime end;
    double first;
    double last;
} AmAppleEffectDefinition;

const AmAppleEffectDefinition *am_apple_style8_effects(unsigned long *count);
const AmAppleEffectDefinition *am_apple_beat_effects(unsigned int style, unsigned long *count);

typedef enum {
    AM_APPLE_SMART_OUT_GAIN,
    AM_APPLE_SMART_HIGH_DECAY,
    AM_APPLE_SMART_LOW_DECAY,
    AM_APPLE_SMART_MIN_DELAY,
    AM_APPLE_SMART_DRY_WET,
    AM_APPLE_SMART_SEND_GAIN,
    AM_APPLE_SMART_WET_GAIN,
} AmAppleSmartParameter;

typedef struct {
    unsigned int lane;
    AmAppleSmartParameter parameter;
    AmAppleAutomationRamp ramp;
} AmAppleSmartAutomation;

enum { AM_APPLE_SMART_MAX_AUTOMATIONS = 7 };

typedef struct {
    float wet_percent, gain_db, minimum_delay, maximum_delay;
    float low_decay, high_decay, seed;
} AmAppleSmartReverbDefaults;

const AmAppleSmartReverbDefaults *am_apple_smart_reverb_defaults(void);

/* Resolve catalog defaults in the already selected song regions.
 * Returns the number of automations, or -1 for invalid inputs. */
int am_apple_smart_automations(unsigned int style, const AmAppleTimeRange regions[2],
                              AmAppleSmartAutomation out[AM_APPLE_SMART_MAX_AUTOMATIONS]);

int am_apple_smart_gain_pcm(const AmAppleAutomationRamp *ramp, const AmAppleAutomationMath *math,
                            void *pcm, int frames, int channels, int sample_bytes,
                            long long song_frame, int sample_rate);

typedef struct {
    AmAppleSmartReverbDefaults reverb;
    float send_gain, return_gain;
} AmAppleSmartReverbSample;

/* Sample the resolved outgoing linear reverb automations on the song clock. */
int am_apple_smart_reverb_sample(const AmAppleSmartAutomation *automations, int count,
                                 double song_time, AmAppleSmartReverbSample *out);

/* Resolve the rate automation's recipe endpoints within the selected song
 * region. Reversed endpoints collapse to their midpoint, per Tahoe. */
int am_apple_resolve_rate_ramp(AmAppleTimeRange region, double placement_span,
                              AmAppleRelativeTime first, AmAppleRelativeTime last,
                              double first_rate, double last_rate, AmAppleRateRamp *out);

/* Resolve the selected Tahoe style's rate placement on lane 0 or 1.
 * Returns zero for unsupported styles. */
int am_apple_resolve_style_rate_ramp(unsigned int style_id, unsigned int lane,
                                    AmAppleTimeRange region, double start_rate, double end_rate,
                                    AmAppleRateRamp *out);

typedef struct {
    double (*log)(double);
    double (*exp)(double);
} AmAppleClockMath;

void am_apple_map_point(const AmAppleClockOrigin *origin, const AmAppleRateRamp *ramp,
                        const AmAppleClockMath *math, double transition_time,
                        AmApplePlaybackPoint *point);

/* Query the same rate model by original-song time. */
void am_apple_map_song_point(const AmAppleClockOrigin *origin, const AmAppleRateRamp *ramp,
                             const AmAppleClockMath *math, double song_time,
                             AmApplePlaybackPoint *point);

/* Tahoe synchronized playback query; null lane ramps select the linear clock.
 * Origins and optional ramps must already describe the actual schedule. */
int am_apple_map_synchronized_point(const AmAppleClockOrigin origins[2],
                                    const AmAppleRateRamp *const ramps[2],
                                    const AmAppleClockMath *math, double transition_time,
                                    AmAppleSynchronizedPoint *point);

/* A null ramp uses the unit-rate portion of the lane's clock. */
int am_apple_measure_stretched_span(AmAppleTimeRange range, const AmAppleClockOrigin *origin,
                                    const AmAppleRateRamp *ramp, const AmAppleClockMath *math,
                                    double *span);

/* Tahoe's unstructured timing strategy uses [0, max(mapped lane spans)].
 * This is a transition-clock range, not either lane's original-song end. */
int am_apple_unstructured_playback_range(const AmAppleTimeRange regions[2],
                                         const AmAppleClockOrigin origins[2],
                                         const AmAppleRateRamp *const ramps[2],
                                         const AmAppleClockMath *math,
                                         AmAppleTimeRange *range);

typedef struct {
    AmAppleClockOrigin origins[2];
    AmAppleTimeRange playback;
} AmAppleUnstructuredClock;

/* Timing-only construction for a resolved unstructured plan with no rate
 * automations on either lane. The caller must establish that precondition.
 * Previous states affect clock origins, not the region-local duration query. */
int am_apple_prepare_unstructured_clock(const AmAppleTimeRange regions[2],
                                        const AmApplePlaybackEndState *const previous[2],
                                        AmAppleUnstructuredClock *clock);

/* Evaluate sorted boundaries before packing them into one render lane. */
int am_apple_evaluate_boundaries(const AmAppleClockOrigin *origin, const AmAppleRateRamp *ramp,
                                  const AmAppleClockMath *math, const double *boundaries,
                                  unsigned long count, AmApplePlaybackPoint *points);

typedef struct {
    AmAppleTimeRange region;
    long long beat_intervals;
    AmAppleClockOrigin origin;
    const double *anchors;
    unsigned long anchor_count;
} AmAppleBeatMatchedLane;

typedef struct {
    AmAppleTimeStretchingStep *steps;
    unsigned long capacity;
    unsigned long count;
} AmAppleStepBuffer;

/* Build both rate lanes for a resolved Tahoe beat-matched candidate. Lanes are
 * ordered outgoing, incoming. Writable buffers must be disjoint from one
 * another and from the inputs. On error both output counts are zero. */
int am_apple_build_beat_matched_steps(const AmAppleBeatMatchedLane lanes[2],
                                     unsigned int relationship, unsigned int style_id, double preferred_step,
                                     const AmAppleClockMath *math, double *boundaries,
                                     AmApplePlaybackPoint *points, unsigned long scratch_capacity,
                                     AmAppleStepBuffer result[2]);

typedef struct {
    AmAppleTimeRange region;
    long long beat_intervals;
    double song_origin;
    double transition_origin;
    const AmApplePlaybackEndState *previous;
} AmAppleStyle8LaneTiming;

/* Timing values are the resolved Tahoe strategy outputs, in transition seconds. */
typedef struct {
    double outgoing_only;
    double common[3];
    double incoming_only;
} AmAppleStyle8Boundaries;

/* The input spans are measured on the stretched song clocks. */
int am_apple_resolve_style8_boundaries(double outgoing_span, double incoming_span,
                                       AmAppleStyle8Boundaries *preferred);

int am_apple_resolve_style8_candidate_boundaries(const AmAppleTimeRange regions[2],
                                                 const long long beat_intervals[2],
                                                 unsigned int relationship,
                                                 const AmAppleClockMath *math,
                                                 AmAppleStyle8Boundaries *preferred);

int am_apple_build_style8_steps(const AmAppleStyle8LaneTiming timing[2],
                                const AmAppleStyle8Boundaries *preferred,
                                unsigned int relationship, double preferred_step,
                                const AmAppleClockMath *math, double *boundaries,
                                AmApplePlaybackPoint *points, unsigned long scratch_capacity,
                                AmAppleStepBuffer result[2]);

#endif
