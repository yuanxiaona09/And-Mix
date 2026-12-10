#ifndef AM_KAISER_RESAMPLER_H
#define AM_KAISER_RESAMPLER_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct am_kaiser_resampler am_kaiser_resampler_t;

/* Creates a Kaiser-windowed polyphase sinc resampler.
 * quality: 0 = HQ (32 taps, beta=8.5, ~85 dB stopband),
 *          1 = VHQ (64 taps, beta=10.5, ~105 dB stopband).
 */
am_kaiser_resampler_t *am_kaiser_create(int in_rate, int out_rate, int channels, int quality);

/* Processes interleaved float32 PCM frames.
 * Returns number of output frames written to out (<= max_out_frames),
 * and sets *in_consumed to number of input frames consumed.
 */
int am_kaiser_process(am_kaiser_resampler_t *r,
                      const float *in, int in_frames, int *in_consumed,
                      float *out, int max_out_frames);

void am_kaiser_flush(am_kaiser_resampler_t *r);
void am_kaiser_destroy(am_kaiser_resampler_t *r);

#ifdef __cplusplus
}
#endif

#endif
