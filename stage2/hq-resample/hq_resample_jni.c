#include <jni.h>
#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "kaiser_resampler.h"
#include "soxr.h"

/* Engine IDs shared with TahoeResampler.java */
#define AM_ENGINE_SOXR        0
#define AM_ENGINE_KAISER_SINC 1

/* PCM encoding IDs shared with TahoeResampler.java */
#define AM_ENC_PCM_16BIT 2
#define AM_ENC_PCM_FLOAT 4
#define AM_ENC_PCM_24BIT 21
#define AM_ENC_PCM_32BIT 22

typedef struct {
    int engine;
    int in_rate;
    int out_rate;
    int channels;
    int quality;
    soxr_t soxr;
    am_kaiser_resampler_t *kaiser;
    /* Scratch buffers for byte-buffer JNI path */
    float *in_scratch;
    int in_scratch_cap;
    float *out_scratch;
    int out_scratch_cap;
    /* PRNG state for TPDF dithering when quantizing down to 16/24-bit */
    uint32_t dither_state;
} am_resampler_ctx_t;

static inline float next_tpdf(uint32_t *state) {
    uint32_t s = *state;
    s = s * 1664525u + 1013904223u;
    float r1 = (float)((int32_t)(s >> 8)) * (1.0f / 8388608.0f);
    s = s * 1664525u + 1013904223u;
    float r2 = (float)((int32_t)(s >> 8)) * (1.0f / 8388608.0f);
    *state = s;
    return 0.5f * (r1 - r2); /* [-1, 1] triangular distribution */
}

static inline float clamp_unit(float x) {
    if (x > 1.0f) return 1.0f;
    if (x < -1.0f) return -1.0f;
    return x;
}

static int ensure_float_buf(float **buf, int *cap, int needed) {
    if (needed <= *cap) return 1;
    int next = (*cap > 0) ? *cap : 4096;
    while (next < needed) next *= 2;
    float *grown = (float *)realloc(*buf, (size_t)next * sizeof(float));
    if (!grown) return 0;
    *buf = grown;
    *cap = next;
    return 1;
}

static void decode_pcm_to_float(const uint8_t *src, int encoding, int samples, float *dst) {
    if (encoding == AM_ENC_PCM_16BIT) {
        const int16_t *p = (const int16_t *)src;
        for (int i = 0; i < samples; ++i) {
            dst[i] = (float)p[i] * (1.0f / 32768.0f);
        }
    } else if (encoding == AM_ENC_PCM_24BIT) {
        for (int i = 0; i < samples; ++i) {
            int32_t v = ((int32_t)src[i * 3])
                      | ((int32_t)src[i * 3 + 1] << 8)
                      | ((int32_t)(int8_t)src[i * 3 + 2] << 16);
            dst[i] = (float)v * (1.0f / 8388608.0f);
        }
    } else if (encoding == AM_ENC_PCM_32BIT) {
        const int32_t *p = (const int32_t *)src;
        for (int i = 0; i < samples; ++i) {
            dst[i] = (float)((double)p[i] * (1.0 / 2147483648.0));
        }
    } else if (encoding == AM_ENC_PCM_FLOAT) {
        memcpy(dst, src, (size_t)samples * sizeof(float));
    }
}

static void encode_float_to_pcm(const float *src, int samples, int encoding,
                                uint8_t *dst, uint32_t *dither_state, int apply_dither) {
    if (encoding == AM_ENC_PCM_16BIT) {
        int16_t *p = (int16_t *)dst;
        for (int i = 0; i < samples; ++i) {
            float scaled = clamp_unit(src[i]) * 32767.0f;
            if (apply_dither) scaled += next_tpdf(dither_state);
            long v = lrint((double)scaled);
            if (v > 32767) v = 32767;
            if (v < -32768) v = -32768;
            p[i] = (int16_t)v;
        }
    } else if (encoding == AM_ENC_PCM_24BIT) {
        for (int i = 0; i < samples; ++i) {
            double scaled = (double)clamp_unit(src[i]) * 8388607.0;
            if (apply_dither) scaled += (double)next_tpdf(dither_state);
            long v = lrint(scaled);
            if (v > 8388607) v = 8388607;
            if (v < -8388608) v = -8388608;
            dst[i * 3] = (uint8_t)(v & 0xFF);
            dst[i * 3 + 1] = (uint8_t)((v >> 8) & 0xFF);
            dst[i * 3 + 2] = (uint8_t)((v >> 16) & 0xFF);
        }
    } else if (encoding == AM_ENC_PCM_32BIT) {
        int32_t *p = (int32_t *)dst;
        for (int i = 0; i < samples; ++i) {
            double scaled = (double)clamp_unit(src[i]) * 2147483647.0;
            if (scaled > 2147483647.0) scaled = 2147483647.0;
            if (scaled < -2147483648.0) scaled = -2147483648.0;
            p[i] = (int32_t)scaled;
        }
    } else if (encoding == AM_ENC_PCM_FLOAT) {
        memcpy(dst, src, (size_t)samples * sizeof(float));
    }
}

static int process_float_internal(am_resampler_ctx_t *ctx,
                                  const float *in, int in_frames,
                                  float *out, int max_out_frames) {
    if (!ctx || !out || max_out_frames <= 0) return 0;
    if (ctx->engine == AM_ENGINE_SOXR && ctx->soxr) {
        size_t idone = 0;
        size_t odone = 0;
        soxr_error_t err = soxr_process(ctx->soxr,
                                        in, (size_t)(in_frames > 0 ? in_frames : 0), &idone,
                                        out, (size_t)max_out_frames, &odone);
        if (err) return -1;
        return (int)odone;
    }
    if (ctx->engine == AM_ENGINE_KAISER_SINC && ctx->kaiser) {
        int consumed = 0;
        return am_kaiser_process(ctx->kaiser, in, in_frames, &consumed, out, max_out_frames);
    }
    return -1;
}

JNIEXPORT jlong JNICALL
Java_dev_amautomix_diagnostics_TahoeResampler_nativeCreate(
        JNIEnv *env, jclass clazz,
        jint engine, jint inRate, jint outRate, jint channels, jint quality) {
    (void)env;
    (void)clazz;
    if (inRate <= 0 || outRate <= 0 || channels < 1 || channels > 2) return 0;
    am_resampler_ctx_t *ctx = (am_resampler_ctx_t *)calloc(1, sizeof(*ctx));
    if (!ctx) return 0;
    ctx->engine = engine;
    ctx->in_rate = inRate;
    ctx->out_rate = outRate;
    ctx->channels = channels;
    ctx->quality = quality;
    ctx->dither_state = 0x13579BDFu;

    if (engine == AM_ENGINE_SOXR) {
        soxr_io_spec_t io_spec = soxr_io_spec(SOXR_FLOAT32_I, SOXR_FLOAT32_I);
        unsigned long recipe = (quality >= 1) ? SOXR_VHQ : SOXR_HQ;
        soxr_quality_spec_t q_spec = soxr_quality_spec(recipe, 0);
        soxr_runtime_spec_t rt_spec = soxr_runtime_spec(1);
        soxr_error_t err = NULL;
        ctx->soxr = soxr_create((double)inRate, (double)outRate, (unsigned)channels,
                                &err, &io_spec, &q_spec, &rt_spec);
        if (err || !ctx->soxr) {
            free(ctx);
            return 0;
        }
    } else if (engine == AM_ENGINE_KAISER_SINC) {
        ctx->kaiser = am_kaiser_create(inRate, outRate, channels, quality);
        if (!ctx->kaiser) {
            free(ctx);
            return 0;
        }
    } else {
        free(ctx);
        return 0;
    }
    return (jlong)(uintptr_t)ctx;
}

JNIEXPORT jint JNICALL
Java_dev_amautomix_diagnostics_TahoeResampler_nativeProcessFloat(
        JNIEnv *env, jclass clazz,
        jlong handle, jfloatArray inArr, jint inFrames, jfloatArray outArr, jint maxOutFrames) {
    (void)clazz;
    am_resampler_ctx_t *ctx = (am_resampler_ctx_t *)(uintptr_t)handle;
    if (!ctx || !outArr || maxOutFrames <= 0) return -1;
    jfloat *in_ptr = NULL;
    if (inArr && inFrames > 0) {
        in_ptr = (*env)->GetFloatArrayElements(env, inArr, NULL);
        if (!in_ptr) return -1;
    }
    jfloat *out_ptr = (*env)->GetFloatArrayElements(env, outArr, NULL);
    if (!out_ptr) {
        if (in_ptr) (*env)->ReleaseFloatArrayElements(env, inArr, in_ptr, JNI_ABORT);
        return -1;
    }
    int produced = process_float_internal(ctx, in_ptr, inFrames, out_ptr, maxOutFrames);
    if (in_ptr) (*env)->ReleaseFloatArrayElements(env, inArr, in_ptr, JNI_ABORT);
    (*env)->ReleaseFloatArrayElements(env, outArr, out_ptr, 0);
    return produced;
}

JNIEXPORT jint JNICALL
Java_dev_amautomix_diagnostics_TahoeResampler_nativeProcessBytes(
        JNIEnv *env, jclass clazz,
        jlong handle,
        jobject inBuf, jint inOffset, jint inFrames, jint inEncoding,
        jobject outBuf, jint outOffset, jint maxOutFrames, jint outEncoding) {
    (void)clazz;
    am_resampler_ctx_t *ctx = (am_resampler_ctx_t *)(uintptr_t)handle;
    if (!ctx || !outBuf || maxOutFrames <= 0) return -1;

    uint8_t *out_bytes = (uint8_t *)(*env)->GetDirectBufferAddress(env, outBuf);
    if (!out_bytes) return -1;
    const uint8_t *in_bytes = NULL;
    if (inBuf && inFrames > 0) {
        in_bytes = (const uint8_t *)(*env)->GetDirectBufferAddress(env, inBuf);
        if (!in_bytes) return -1;
    }

    int in_samples = (inFrames > 0) ? inFrames * ctx->channels : 0;
    int max_out_samples = maxOutFrames * ctx->channels;
    if (in_samples > 0 && !ensure_float_buf(&ctx->in_scratch, &ctx->in_scratch_cap, in_samples)) {
        return -1;
    }
    if (!ensure_float_buf(&ctx->out_scratch, &ctx->out_scratch_cap, max_out_samples)) {
        return -1;
    }

    const float *in_float = NULL;
    if (in_samples > 0) {
        decode_pcm_to_float(in_bytes + inOffset, inEncoding, in_samples, ctx->in_scratch);
        in_float = ctx->in_scratch;
    }

    int produced = process_float_internal(ctx, in_float, inFrames, ctx->out_scratch, maxOutFrames);
    if (produced > 0) {
        int apply_dither = (outEncoding == AM_ENC_PCM_16BIT || outEncoding == AM_ENC_PCM_24BIT);
        encode_float_to_pcm(ctx->out_scratch, produced * ctx->channels, outEncoding,
                            out_bytes + outOffset, &ctx->dither_state, apply_dither);
    }
    return produced;
}

JNIEXPORT void JNICALL
Java_dev_amautomix_diagnostics_TahoeResampler_nativeFlush(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    am_resampler_ctx_t *ctx = (am_resampler_ctx_t *)(uintptr_t)handle;
    if (!ctx) return;
    if (ctx->soxr) {
        soxr_clear(ctx->soxr);
    }
    if (ctx->kaiser) {
        am_kaiser_flush(ctx->kaiser);
    }
}

JNIEXPORT void JNICALL
Java_dev_amautomix_diagnostics_TahoeResampler_nativeDestroy(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    am_resampler_ctx_t *ctx = (am_resampler_ctx_t *)(uintptr_t)handle;
    if (!ctx) return;
    if (ctx->soxr) soxr_delete(ctx->soxr);
    if (ctx->kaiser) am_kaiser_destroy(ctx->kaiser);
    free(ctx->in_scratch);
    free(ctx->out_scratch);
    free(ctx);
}
