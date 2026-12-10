#pragma once

static inline short am_encode_pcm16(float input) {
    float sample = input * 32768.0f;
    if (sample >= 32767.0f) return 32767;
    if (sample <= -32768.0f) return -32768;
    if (sample != sample) return 0;
    return (short)(sample + (sample >= 0.0f ? 0.5f : -0.5f));
}
