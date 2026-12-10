#pragma once

#include "apple_schedule.h"
#include "reverb_stereo.h"

struct tahoe_smart_reverb_return {
    struct tahoe_reverb_block reverb;
    uint32_t lengths[16];
    double sample_rate;
    double coefficients[2][5];
    double input_history[2][2][4];
    double return_history[2][2][4];
    /* Dynamic 25G83 parameter generation: every render block re-samples these
     * automations on the song clock. */
    AmAppleSmartAutomation automations[AM_APPLE_SMART_MAX_AUTOMATIONS];
    int automation_count;
    AmAppleSmartReverbSample sample;
    uint32_t generation;
};

/* Call on zero-initialized state before rendering. Returns required storage in frames. */
size_t tahoe_smart_reverb_return_layout(struct tahoe_smart_reverb_return *state,
                                         double sample_rate, const AmAppleSmartReverbSample *sample,
                                         const AmAppleFilterMath *math);

/* Layout with the resolved automation table retained for per-block re-sampling.
 * The sample is initialized at the first automation's region start. */
size_t tahoe_smart_reverb_return_layout_dynamic(
        struct tahoe_smart_reverb_return *state, double sample_rate,
        const AmAppleSmartAutomation *automations, int automation_count,
        double initial_song_time, const AmAppleFilterMath *math);

/* 5-6 s AUReverb2 tail plus a short safety margin, in output frames. */
int64_t tahoe_smart_reverb_tail_frames(const struct tahoe_smart_reverb_return *state,
                                       double sample_rate);

/* Render the AUReverb -> HP2 -> LP2 -> Gain4 -> Mixer portion of DSPGraph.dspg.
 * This state covers the active effect window, where reverb parameters are constant.
 * The send inputs come from AUDelay. Outputs are scratch distinct from dry inputs. */
int tahoe_smart_reverb_return_process(struct tahoe_smart_reverb_return *state,
                                      const AmAppleSmartReverbSample *sample,
                                      float *storage, size_t storage_frames, int frames,
                                      const float *send[2], const float *dry[2], float *output[2]);

/* Apply Gain2 and the dry AUDelay path used by styles 33 and 44. */
void tahoe_smart_reverb_send(const AmAppleAutomationRamp *ramp, double song_time,
                             double sample_rate, int frames,
                             const float *input[2], float *send[2]);

/* Styles 33/44 use unity Gain1 and nominal unity AUFilter.
 * Dry and output are separate planar scratch buffers. */
int tahoe_smart_reverb_process(struct tahoe_smart_reverb_return *state,
                               const AmAppleSmartReverbSample *sample,
                               const AmAppleAutomationRamp *send_ramp, double song_time,
                               float *storage, size_t storage_frames, int frames,
                               const float *input[2], float *dry[2], float *output[2]);

/* Render only PCM frames inside the caller's half-open effect window. */
int tahoe_smart_reverb_pcm(struct tahoe_smart_reverb_return *state,
                           const AmAppleSmartReverbSample *sample,
                           const AmAppleAutomationRamp *send_ramp,
                           float *storage, size_t storage_frames,
                           void *stereo, int frames, int sample_bytes, int64_t song_frame,
                           int64_t effect_start_frame, int64_t effect_end_frame);

/* Dynamic 25G83 render. The active window keeps the dry effect mix; from
 * effect_end_frame to tail_end_frame the send/dry excitation is zero and the
 * outgoing buffer is replaced by the natural reverb tail. Reverb parameters are
 * re-sampled every 128-frame block and the generation advances on decay/length
 * changes, matching FUN_000fd4e8's per-block parameter check. */
int tahoe_smart_reverb_pcm_dynamic(struct tahoe_smart_reverb_return *state,
                                   const AmAppleAutomationRamp *send_ramp,
                                   float *storage, size_t storage_frames,
                                   void *stereo, int frames, int sample_bytes,
                                   int64_t song_frame, int64_t effect_start_frame,
                                   int64_t effect_end_frame, int64_t tail_end_frame);
