#include "apple_schedule.h"
#include "pcm16.h"
#include "pcm24.h"
#include <limits.h>
#include <stddef.h>

static const struct {
    double first;
    double last;
    unsigned char tag;
} gain_defaults[] = {
#include "fallback_style.generated.h"
};

static const struct {
    AmAppleRelativeTime start, end;
    double first, last;
    unsigned char tag;
} gapless_gain[] = {
#include "gapless_gain.generated.h"
};

#include "beat_effects.generated.h"

static const AmAppleEffectDefinition style8_effects[] = {
#include "style8_effects.generated.h"
};

const AmAppleEffectDefinition *am_apple_style8_effects(unsigned long *count) {
    *count = sizeof(style8_effects) / sizeof(*style8_effects);
    return style8_effects;
}

typedef struct {
    unsigned int style, lane;
    AmAppleSmartParameter parameter;
    unsigned char curve_tag;
    AmAppleRelativeTime effect_start, effect_end, ramp_start, ramp_end;
    double first, last;
} SmartAutomationDefault;

static const SmartAutomationDefault smart_automations[] = {
#include "smart_automations.generated.h"
};

const AmAppleSmartReverbDefaults *am_apple_smart_reverb_defaults(void) {
    static const AmAppleSmartReverbDefaults defaults = {
#include "smart_reverb.generated.h"
    };
    return &defaults;
}

int am_apple_smart_automations(unsigned int style, const AmAppleTimeRange regions[2],
                              AmAppleSmartAutomation out[AM_APPLE_SMART_MAX_AUTOMATIONS]) {
    if (!regions || !out || (style != 3 && style != 33 && style != 4 && style != 44)) return -1;
    for (unsigned int lane = 0; lane < 2; ++lane) {
        if (!__builtin_isfinite(regions[lane].start) || !__builtin_isfinite(regions[lane].end) ||
            regions[lane].end < regions[lane].start) return -1;
    }
    int count = 0;
    for (unsigned long i = 0; i < sizeof(smart_automations) / sizeof(*smart_automations); ++i) {
        const SmartAutomationDefault *effect = smart_automations + i;
        if (effect->style != style) continue;
        if (count == AM_APPLE_SMART_MAX_AUTOMATIONS) return -1;
        AmAppleTimeRange region = regions[effect->lane];
        AmAppleRateRamp placement, ramp;
        if (!am_apple_resolve_rate_ramp(region, region.end - region.start, effect->effect_start,
                effect->effect_end, 1.0, 1.0, &placement)) return -1;
        region = placement.song_window;
        if (!am_apple_resolve_rate_ramp(region, region.end - region.start, effect->ramp_start,
                effect->ramp_end, 1.0, 1.0, &ramp)) return -1;
        out[count++] = (AmAppleSmartAutomation){
            effect->lane, effect->parameter,
            {effect->first, effect->last, ramp.song_window.start, ramp.song_window.end, effect->curve_tag},
        };
    }
    return count;
}

int am_apple_smart_gain_pcm(const AmAppleAutomationRamp *ramp, const AmAppleAutomationMath *math,
                            void *pcm, int frames, int channels, int sample_bytes,
                            long long song_frame, int sample_rate) {
    if (!ramp || !math || !pcm || frames < 0 || channels <= 0 || sample_rate <= 0 ||
        song_frame < 0 || song_frame > LLONG_MAX - frames ||
        (sample_bytes != 2 && sample_bytes != 3 && sample_bytes != 4) ||
        !(ramp->start_time < ramp->end_time) || ramp->start_value != 0.0 ||
        ramp->end_value != 1.0 || ramp->curve_tag != 64 ||
        (size_t)frames > (size_t)-1 / sample_bytes / channels) return 0;
    for (int frame = 0; frame < frames; ++frame) {
        double time = (double)(song_frame + frame) / sample_rate;
        if (time >= ramp->end_time) break;
        float gain = (float)am_apple_automation_ramp_value(ramp, math, time);
        size_t first = (size_t)frame * channels;
        if (sample_bytes == 2) {
            short *samples = pcm;
            for (int channel = 0; channel < channels; ++channel) {
                size_t index = first + channel;
                samples[index] = am_encode_pcm16(samples[index] * (1.0f / 32768.0f) * gain);
            }
        } else if (sample_bytes == 3) {
            unsigned char *samples = pcm;
            for (int channel = 0; channel < channels; ++channel) {
                size_t index = (first + channel) * 3;
                am_encode_pcm24(samples + index, am_decode_pcm24(samples + index) * gain);
            }
        } else {
            float *samples = pcm;
            for (int channel = 0; channel < channels; ++channel) samples[first + channel] *= gain;
        }
    }
    return 1;
}

int am_apple_smart_reverb_sample(const AmAppleSmartAutomation *automations, int count,
                                 double song_time, AmAppleSmartReverbSample *out) {
    if (!automations || !out || count < 0 || count > AM_APPLE_SMART_MAX_AUTOMATIONS ||
        !__builtin_isfinite(song_time)) return 0;
    AmAppleSmartReverbSample sample = {*am_apple_smart_reverb_defaults(), 1.0f, 0.0f};
    float *const destinations[] = {
        &sample.reverb.high_decay, &sample.reverb.low_decay, &sample.reverb.minimum_delay,
        &sample.reverb.wet_percent, &sample.send_gain, &sample.return_gain,
    };
    unsigned int seen = 0;
    for (int i = 0; i < count; ++i) {
        const AmAppleSmartAutomation *automation = &automations[i];
        if (automation->lane != 0 || automation->parameter < AM_APPLE_SMART_HIGH_DECAY ||
            automation->parameter > AM_APPLE_SMART_WET_GAIN) continue;
        if (automation->ramp.curve_tag != 128) return 0;
        const unsigned int slot = automation->parameter - AM_APPLE_SMART_HIGH_DECAY;
        *destinations[slot] = (float)am_apple_automation_ramp_value(&automation->ramp, 0, song_time);
        seen |= 1u << slot;
    }
    if (seen != 0x3f) return 0;
    *out = sample;
    return 1;
}

static const struct {
    unsigned int style_id;
    struct {
        AmAppleRelativeTime effect_start, effect_end, rate_start, rate_end;
    } lanes[2];
} rate_styles[] = {
#include "rate_styles.generated.h"
};

int am_apple_resolve_style_rate_ramp(unsigned int style_id, unsigned int lane,
                                    AmAppleTimeRange region, double start_rate, double end_rate,
                                    AmAppleRateRamp *out) {
    if (lane >= 2) return 0;
    for (unsigned long i = 0; i < sizeof(rate_styles) / sizeof(*rate_styles); ++i) {
        if (rate_styles[i].style_id != style_id) continue;
        AmAppleRateRamp placement;
        if (!am_apple_resolve_rate_ramp(region, region.end - region.start,
                rate_styles[i].lanes[lane].effect_start, rate_styles[i].lanes[lane].effect_end,
                1.0, 1.0, &placement)) return 0;
        return am_apple_resolve_rate_ramp(placement.song_window,
                placement.song_window.end - placement.song_window.start,
                rate_styles[i].lanes[lane].rate_start, rate_styles[i].lanes[lane].rate_end,
                start_rate, end_rate, out);
    }
    return 0;
}

int am_apple_fallback_gain_ramps(double outgoing, double incoming, AmAppleAutomationRamp out[2]) {
    double times[4];
    int result = am_apple_fallback_regions(outgoing, incoming, times);
    if (result == 1) {
        for (unsigned int track = 0; track < 2; ++track) {
            out[track] = (AmAppleAutomationRamp){
                gain_defaults[track].first, gain_defaults[track].last,
                times[2 * track], times[2 * track + 1], gain_defaults[track].tag,
            };
        }
    }
    return result;
}

int am_apple_gapless_gain_ramps(AmAppleDeadAirRegions regions, AmAppleAutomationRamp out[2]) {
    if (!out) return 0;
    const AmAppleTimeRange lanes[] = {regions.outgoing, regions.incoming};
    AmAppleAutomationRamp ramps[2];
    for (unsigned int lane = 0; lane < 2; ++lane) {
        AmAppleRateRamp placement;
        if (!am_apple_resolve_rate_ramp(lanes[lane], lanes[lane].end - lanes[lane].start,
                gapless_gain[lane].start, gapless_gain[lane].end, 1.0, 1.0, &placement)) return 0;
        ramps[lane] = (AmAppleAutomationRamp){
            gapless_gain[lane].first, gapless_gain[lane].last,
            placement.song_window.start, placement.song_window.end, gapless_gain[lane].tag,
        };
    }
    out[0] = ramps[0];
    out[1] = ramps[1];
    return 1;
}
