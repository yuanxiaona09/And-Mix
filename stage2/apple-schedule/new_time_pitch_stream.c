#include "new_time_pitch_stream.h"

#pragma STDC FP_CONTRACT OFF

int am_new_time_pitch_stream_init(AmNewTimePitchStream *stream, unsigned int window,
                                  unsigned int channels) {
    if (!stream || (channels != 1 && channels != 2) || window > AM_PITCH_MAX_WINDOW) return 0;
    float *side = channels == 2 ? stream->output[1] : 0;
    if (!am_new_time_pitch_render_init(&stream->render, window, stream->output[0], side, window * 2)) return 0;
    stream->queued = 0;
    stream->consumed = 0;
    stream->input_capacity = window * 2;
    stream->channels = channels;
    stream->ending = 0;
    return 1;
}

unsigned int am_new_time_pitch_stream_queue(AmNewTimePitchStream *stream, const short *pcm,
                                            unsigned int frames) {
    if (stream->ending) return 0;
    unsigned int occupied = (unsigned int)(stream->queued - stream->consumed);
    unsigned int free = stream->input_capacity - occupied;
    unsigned int accepted = frames < free ? frames : free;
    unsigned int mask = stream->input_capacity - 1;
    for (unsigned int frame = 0; frame < accepted; ++frame) {
        unsigned int index = (unsigned int)(stream->queued + frame) & mask;
        if (stream->channels == 2) {
            int left = pcm[2 * frame], right = pcm[2 * frame + 1];
            const float gain = 0x1.6a09e6p-16f;
            stream->input[0][index] = (left + right) * gain;
            stream->input[1][index] = (left - right) * gain;
        } else {
            stream->input[0][index] = pcm[frame] * 0x1p-15f;
        }
    }
    stream->queued += accepted;
    return accepted;
}

unsigned int am_new_time_pitch_stream_queue_float(AmNewTimePitchStream *stream, const float *pcm,
                                                  unsigned int frames) {
    if (stream->ending) return 0;
    unsigned int occupied = (unsigned int)(stream->queued - stream->consumed);
    unsigned int free = stream->input_capacity - occupied;
    unsigned int accepted = frames < free ? frames : free;
    unsigned int mask = stream->input_capacity - 1;
    for (unsigned int frame = 0; frame < accepted; ++frame) {
        unsigned int index = (unsigned int)(stream->queued + frame) & mask;
        if (stream->channels == 2) {
            float left = pcm[2 * frame], right = pcm[2 * frame + 1];
            const float gain = 0x1.6a09e6p-1f;
            stream->input[0][index] = (left + right) * gain;
            stream->input[1][index] = (left - right) * gain;
        } else {
            stream->input[0][index] = pcm[frame];
        }
    }
    stream->queued += accepted;
    return accepted;
}

unsigned int am_new_time_pitch_stream_process(AmNewTimePitchStream *stream, double rate) {
    unsigned int length = stream->render.window_length;
    unsigned int available = (unsigned int)(stream->queued - stream->consumed);
    if (available == 0 || (available < length && !stream->ending) ||
        !am_new_time_pitch_output_can_stage(&stream->render.output, length)) return 0;
    unsigned int mask = stream->input_capacity - 1;
    for (unsigned int ch = 0; ch < stream->channels; ++ch) {
        for (unsigned int frame = 0; frame < length; ++frame) {
            stream->window_input[ch][frame] = frame < available
                ? stream->input[ch][(unsigned int)(stream->consumed + frame) & mask] : 0.0f;
        }
    }
    unsigned int advance = am_new_time_pitch_render_hop(&stream->render, stream->window_input[0],
                                                        stream->window_input[1], rate);
    unsigned int consumed = advance < available ? advance : available;
    if (consumed < advance) {
        unsigned int hop = (unsigned int)stream->render.timing.output;
        unsigned int frames = (consumed * hop + advance - 1) / advance;
        stream->render.output.published -= hop - frames;
    }
    stream->consumed += consumed;
    return consumed;
}

void am_new_time_pitch_stream_finish(AmNewTimePitchStream *stream) {
    stream->ending = 1;
}

static short pcm16(float sample) {
    float scaled = sample * 32768.0f;
    if (scaled < -32768.0f) return -32768;
    if (scaled > 32767.0f) return 32767;
    return (short)__builtin_roundf(scaled);
}

unsigned int am_new_time_pitch_stream_drain(AmNewTimePitchStream *stream, short *pcm,
                                            unsigned int frames) {
    unsigned int offset = 0;
    while (offset < frames) {
        unsigned int count = frames - offset;
        if (count > AM_PITCH_STREAM_BLOCK) count = AM_PITCH_STREAM_BLOCK;
        unsigned int drained = am_new_time_pitch_render_drain(&stream->render, stream->drain[0],
                                                               stream->drain[1], count);
        for (unsigned int frame = 0; frame < drained; ++frame) {
            unsigned int index = (offset + frame) * stream->channels;
            pcm[index] = pcm16(stream->drain[0][frame]);
            if (stream->channels == 2) pcm[index + 1] = pcm16(stream->drain[1][frame]);
        }
        offset += drained;
        if (drained < count) break;
    }
    return offset;
}

unsigned int am_new_time_pitch_stream_drain_float(AmNewTimePitchStream *stream, float *pcm,
                                                  unsigned int frames) {
    unsigned int offset = 0;
    while (offset < frames) {
        unsigned int count = frames - offset;
        if (count > AM_PITCH_STREAM_BLOCK) count = AM_PITCH_STREAM_BLOCK;
        unsigned int drained = am_new_time_pitch_render_drain(&stream->render, stream->drain[0],
                                                               stream->drain[1], count);
        for (unsigned int frame = 0; frame < drained; ++frame) {
            unsigned int index = (offset + frame) * stream->channels;
            pcm[index] = stream->drain[0][frame];
            if (stream->channels == 2) pcm[index + 1] = stream->drain[1][frame];
        }
        offset += drained;
        if (drained < count) break;
    }
    return offset;
}
