#include "kaiser_resampler.h"

#include <math.h>
#include <stdlib.h>
#include <string.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

#define KAISER_PHASES 1024

struct am_kaiser_resampler {
    int in_rate;
    int out_rate;
    int channels;
    int taps;        /* even number of filter taps per phase */
    int half_taps;
    double step;     /* input frames per output frame = in_rate / out_rate */
    double phase;    /* fractional position in ring buffer relative to history start */
    float *table;    /* (KAISER_PHASES + 1) * taps */
    float *history;  /* ring/slide buffer: (hist_cap) * channels */
    int hist_cap;
    int hist_len;
};

static double bessel_i0(double x) {
    double sum = 1.0;
    double term = 1.0;
    double half = 0.5 * x;
    for (int k = 1; k < 32; ++k) {
        double ratio = half / (double)k;
        term *= ratio * ratio;
        sum += term;
        if (term < 1e-16 * sum) break;
    }
    return sum;
}

static void build_kaiser_table(am_kaiser_resampler_t *r, double beta) {
    double cutoff = 1.0;
    if (r->out_rate < r->in_rate) {
        cutoff = (double)r->out_rate / (double)r->in_rate;
    }
    /* Slight roll-off margin so stopband sits cleanly below Nyquist. */
    cutoff *= 0.95;
    double inv_i0 = 1.0 / bessel_i0(beta);
    int taps = r->taps;
    int half = r->half_taps;

    for (int p = 0; p <= KAISER_PHASES; ++p) {
        double frac = (double)p / (double)KAISER_PHASES;
        float *row = r->table + (size_t)p * (size_t)taps;
        double sum = 0.0;
        for (int i = 0; i < taps; ++i) {
            double x = (double)(i - half + 1) - frac;
            double norm = x / (double)half;
            double win = 0.0;
            if (fabs(norm) <= 1.0) {
                double arg = beta * sqrt(1.0 - norm * norm);
                win = bessel_i0(arg) * inv_i0;
            }
            double sx = cutoff * x;
            double sinc = (fabs(sx) < 1e-12) ? 1.0 : sin(M_PI * sx) / (M_PI * sx);
            double w = cutoff * sinc * win;
            row[i] = (float)w;
            sum += w;
        }
        if (fabs(sum) > 1e-12) {
            double inv = 1.0 / sum;
            for (int i = 0; i < taps; ++i) {
                row[i] = (float)((double)row[i] * inv);
            }
        }
    }
}

am_kaiser_resampler_t *am_kaiser_create(int in_rate, int out_rate, int channels, int quality) {
    if (in_rate <= 0 || out_rate <= 0 || channels < 1 || channels > 2) return NULL;
    am_kaiser_resampler_t *r = (am_kaiser_resampler_t *)calloc(1, sizeof(*r));
    if (!r) return NULL;

    r->in_rate = in_rate;
    r->out_rate = out_rate;
    r->channels = channels;
    r->taps = (quality >= 1) ? 64 : 32;
    r->half_taps = r->taps / 2;
    r->step = (double)in_rate / (double)out_rate;
    r->phase = (double)(r->half_taps - 1);

    size_t table_count = (size_t)(KAISER_PHASES + 1) * (size_t)r->taps;
    r->table = (float *)malloc(table_count * sizeof(float));
    r->hist_cap = r->taps + 4096;
    r->history = (float *)calloc((size_t)r->hist_cap * (size_t)channels, sizeof(float));
    if (!r->table || !r->history) {
        am_kaiser_destroy(r);
        return NULL;
    }

    build_kaiser_table(r, (quality >= 1) ? 10.5 : 8.5);
    /* Pre-fill left wing with zeros so startup is zero-phase aligned. */
    r->hist_len = r->half_taps - 1;
    return r;
}

static int ensure_history_capacity(am_kaiser_resampler_t *r, int needed) {
    if (needed <= r->hist_cap) return 1;
    int next_cap = r->hist_cap;
    while (next_cap < needed) next_cap *= 2;
    float *grown = (float *)realloc(r->history, (size_t)next_cap * (size_t)r->channels * sizeof(float));
    if (!grown) return 0;
    r->history = grown;
    r->hist_cap = next_cap;
    return 1;
}

int am_kaiser_process(am_kaiser_resampler_t *r,
                      const float *in, int in_frames, int *in_consumed,
                      float *out, int max_out_frames) {
    if (!r || !out || max_out_frames <= 0) {
        if (in_consumed) *in_consumed = 0;
        return 0;
    }
    int ch = r->channels;
    if (in && in_frames > 0) {
        if (!ensure_history_capacity(r, r->hist_len + in_frames)) {
            if (in_consumed) *in_consumed = 0;
            return 0;
        }
        memcpy(r->history + (size_t)r->hist_len * (size_t)ch,
               in, (size_t)in_frames * (size_t)ch * sizeof(float));
        r->hist_len += in_frames;
        if (in_consumed) *in_consumed = in_frames;
    } else {
        if (in_consumed) *in_consumed = 0;
    }

    int taps = r->taps;
    int half = r->half_taps;
    int produced = 0;

    while (produced < max_out_frames) {
        int center = (int)floor(r->phase);
        int start = center - (half - 1);
        int end = start + taps;
        if (end > r->hist_len) break;

        double frac = r->phase - (double)center;
        double scaled = frac * (double)KAISER_PHASES;
        int p0 = (int)floor(scaled);
        if (p0 < 0) p0 = 0;
        if (p0 >= KAISER_PHASES) p0 = KAISER_PHASES - 1;
        float alpha = (float)(scaled - (double)p0);
        const float *row0 = r->table + (size_t)p0 * (size_t)taps;
        const float *row1 = row0 + taps;

        if (ch == 2) {
            double acc0 = 0.0;
            double acc1 = 0.0;
            const float *src = r->history + (size_t)start * 2;
            for (int i = 0; i < taps; ++i) {
                double w = (double)(row0[i] + alpha * (row1[i] - row0[i]));
                acc0 += w * (double)src[i * 2];
                acc1 += w * (double)src[i * 2 + 1];
            }
            out[produced * 2] = (float)acc0;
            out[produced * 2 + 1] = (float)acc1;
        } else {
            double acc = 0.0;
            const float *src = r->history + (size_t)start;
            for (int i = 0; i < taps; ++i) {
                double w = (double)(row0[i] + alpha * (row1[i] - row0[i]));
                acc += w * (double)src[i];
            }
            out[produced] = (float)acc;
        }
        produced++;
        r->phase += r->step;
    }

    /* Slide history window forward to discard consumed frames. */
    int discard = (int)floor(r->phase) - (half - 1);
    if (discard > 0) {
        if (discard > r->hist_len) discard = r->hist_len;
        int remain = r->hist_len - discard;
        if (remain > 0) {
            memmove(r->history,
                    r->history + (size_t)discard * (size_t)ch,
                    (size_t)remain * (size_t)ch * sizeof(float));
        }
        r->hist_len = remain;
        r->phase -= (double)discard;
    }

    return produced;
}

void am_kaiser_flush(am_kaiser_resampler_t *r) {
    if (!r) return;
    r->hist_len = r->half_taps - 1;
    r->phase = (double)(r->half_taps - 1);
    memset(r->history, 0, (size_t)r->hist_len * (size_t)r->channels * sizeof(float));
}

void am_kaiser_destroy(am_kaiser_resampler_t *r) {
    if (!r) return;
    free(r->table);
    free(r->history);
    free(r);
}
