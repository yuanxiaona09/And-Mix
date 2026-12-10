#include "apple_schedule.h"
#include "pcm16.h"

void am_apple_style8_filter_coefficients(AmAppleEffectKind kind, float cutoff, float resonance,
                                         double sample_rate, const AmAppleFilterMath *math, double out[5]) {
    const double pi = 3.141592653589793;
    const double normalized = (2.0 * (cutoff <= 10.0f ? 10.0 : cutoff)) / (float)sample_rate;
    const double angle = (normalized > 0.99 ? 0.99 : normalized) * pi;
    const double quality = math->exp10((double)resonance * 0.05);
    if (!(angle > 0.0) || !(quality > 0.0)) {
        out[0] = out[1] = out[3] = out[4] = 0.0;
        out[2] = 1.0;
        return;
    }
    const double omega = angle > 3.1101767270538954 ? 3.1101767270538954 : angle;
    const double cosine = math->cos(omega);
    const double alpha = math->sin(omega) / (quality + quality);
    const double numerator = (kind == AM_APPLE_HIGHPASS ? cosine + 1.0 : 1.0 - cosine) * 0.5;
    const double middle = numerator * (kind == AM_APPLE_HIGHPASS ? -2.0 : 2.0);
    const double denominator = 1.0 / (alpha + 1.0);
    out[0] = (cosine * -2.0) * denominator;
    out[1] = denominator * (1.0 - alpha);
    out[2] = denominator * numerator;
    out[3] = denominator * middle;
    out[4] = denominator * numerator;
}

int am_apple_style8_filter_pcm(void *pcm, int frames, int channels, int sample_bytes,
                               const double coefficients[][5], int sections, double *history) {
    enum { BLOCK_FRAMES = 128, MAX_CHANNELS = 8 };
    if (!pcm || !coefficients || !history || frames < 0 || channels < 1 || channels > MAX_CHANNELS
            || (sample_bytes != 2 && sample_bytes != 4) || sections < 1 || sections > 2) return 0;
    short *pcm16 = pcm;
    float *pcm_float = pcm;
    float scratch[BLOCK_FRAMES * MAX_CHANNELS];
    while (frames > 0) {
        int count = frames < BLOCK_FRAMES ? frames : BLOCK_FRAMES;
        int samples = count * channels;
        float *block = pcm_float;
        if (sample_bytes == 2) {
            block = scratch;
            for (int i = 0; i < samples; ++i) block[i] = pcm16[i] * (1.0f / 32768.0f);
        }
        for (int section = 0; section < sections; ++section) {
            for (int channel = 0; channel < channels; ++channel) {
                double *state = history + (section * channels + channel) * 4;
                am_apple_style8_filter_process(count, block + channel, channels, block + channel,
                                              channels, coefficients[section], state, state + 2);
            }
        }
        if (sample_bytes == 2) {
            for (int i = 0; i < samples; ++i) pcm16[i] = am_encode_pcm16(block[i]);
            pcm16 += samples;
        } else {
            pcm_float += samples;
        }
        frames -= count;
    }
    return 1;
}
