#pragma once

#include <stdint.h>

/* ExoPlayer C.ENCODING_PCM_24BIT is packed little-endian signed 24-bit. */
static inline float am_decode_pcm24(const unsigned char *p) {
    int32_t value = (int32_t)((uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16));
    if (value & 0x800000) value -= 0x1000000;
    return (float)value * (1.0f / 8388608.0f);
}

static inline void am_encode_pcm24(unsigned char *p, float input) {
    float sample = input * 8388608.0f;
    if (sample != sample) sample = 0.0f;
    if (sample >= 8388607.0f) sample = 8388607.0f;
    if (sample <= -8388608.0f) sample = -8388608.0f;
    int32_t value = (int32_t)(sample + (sample >= 0.0f ? 0.5f : -0.5f));
    p[0] = (unsigned char)(value & 0xff);
    p[1] = (unsigned char)((value >> 8) & 0xff);
    p[2] = (unsigned char)((value >> 16) & 0xff);
}
