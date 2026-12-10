/* User-space UAC2/UAC1 isochronous USB audio streaming engine via Linux usbdevfs.
 *
 * Runs a dedicated high-priority pthread submitting and reaping asynchronous
 * USBDEVFS_URB_TYPE_ISO URBs directly to the USB DAC file descriptor obtained
 * from Android's UsbDeviceConnection.getFileDescriptor() after claimInterface(..., true)
 * detaches the kernel snd-usb-audio driver.
 *
 * On Windows host builds (_WIN32), compiles to clean no-op JNI stubs so
 * am_hq_resample.dll continues to build for host unit tests. */

#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#ifdef _WIN32

JNIEXPORT jlong JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeStart(
    JNIEnv *env, jclass cls,
    jint fd, jint outEp, jint fbEp, jint maxPacketSize, jint interval,
    jint isHighSpeed, jint sampleRate, jint channels, jint subslotBytes) {
    (void)env; (void)cls; (void)fd; (void)outEp; (void)fbEp;
    (void)maxPacketSize; (void)interval; (void)isHighSpeed;
    (void)sampleRate; (void)channels; (void)subslotBytes;
    return 0;
}

JNIEXPORT jint JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeFreeBytes(
    JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls; (void)handle;
    return 0;
}

JNIEXPORT jint JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeWrite(
    JNIEnv *env, jclass cls, jlong handle, jobject buf, jint offset, jint bytes, jint blocking) {
    (void)env; (void)cls; (void)handle; (void)buf; (void)offset; (void)bytes; (void)blocking;
    return -1;
}

JNIEXPORT void JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeFlush(
    JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls; (void)handle;
}

JNIEXPORT jlong JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeGetPlayedFrames(
    JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls; (void)handle;
    return 0;
}

JNIEXPORT jint JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeGetLastError(
    JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls; (void)handle;
    return 0;
}

JNIEXPORT void JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeStop(
    JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls; (void)handle;
}

JNIEXPORT void JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeSetDigitalGain(
    JNIEnv *env, jclass cls, jlong handle, jfloat gain, jint snap) {
    (void)env; (void)cls; (void)handle; (void)gain; (void)snap;
}

JNIEXPORT jint JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeReconnectDriver(
    JNIEnv *env, jclass cls, jint fd, jint ifno) {
    (void)env; (void)cls; (void)fd; (void)ifno;
    return 0;
}

#else /* Linux / Android ARM64 */

#include <errno.h>
#include <pthread.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <unistd.h>

/* Linux UAPI usbdevice_fs.h ABI definitions for 64-bit ARM64 (aarch64). */
#define USBDEVFS_URB_TYPE_ISO 0
#define USBDEVFS_URB_ISO_ASAP 0x02

struct usbdevfs_iso_packet_desc {
    unsigned int length;
    unsigned int actual_length;
    unsigned int status;
};

struct usbdevfs_urb {
    unsigned char type;
    unsigned char endpoint;
    int status;
    unsigned int flags;
    void *buffer;
    int buffer_length;
    int actual_length;
    int start_frame;
    union {
        int number_of_packets;
        unsigned int stream_id;
    };
    int error_count;
    unsigned int signr;
    void *usercontext;
    struct usbdevfs_iso_packet_desc iso_frame_desc[1];
};

/* Compute exact Linux asm-generic ioctl numbers using sizeof(header without flex array). */
#define UAC_URB_HDR_SIZE ((unsigned long)offsetof(struct usbdevfs_urb, iso_frame_desc))
#define UAC_IOC(dir, type, nr, size) \
    (((unsigned long)(dir) << 30) | ((unsigned long)(size) << 16) | \
     ((unsigned long)(type) << 8) | ((unsigned long)(nr)))

#define USBDEVFS_SUBMITURB  UAC_IOC(2, 'U', 10, UAC_URB_HDR_SIZE)
#define USBDEVFS_DISCARDURB UAC_IOC(0, 'U', 11, 0)
#define USBDEVFS_REAPURB    UAC_IOC(1, 'U', 12, sizeof(void *))

struct usbdevfs_ioctl_req {
    int ifno;
    int ioctl_code;
    void *data;
};
#define USBDEVFS_CONNECT    UAC_IOC(0, 'U', 23, 0)
#define USBDEVFS_IOCTL_CMD  UAC_IOC(3, 'U', 18, sizeof(struct usbdevfs_ioctl_req))

#define NUM_OUT_URBS 8
#define NUM_FB_URBS  2

typedef struct {
    struct usbdevfs_urb *urb;
    uint8_t *buf;
    int buf_cap;
    int is_feedback;
    int in_flight;
    int audio_frames; /* real PCM frames (excluding silence pad) carried by this URB */
} urb_slot_t;

typedef struct {
    int fd;
    int out_ep;
    int fb_ep;
    int max_packet_size;
    int interval;
    int is_high_speed;
    int sample_rate;
    int channels;
    int subslot_bytes;
    int frame_bytes;
    int packets_per_sec;
    int packets_per_urb;

    /* 16.16 fixed-point frames-per-packet cadence & Bresenham accumulator */
    uint64_t nom_fpp16;
    uint64_t cur_fpp16;
    uint64_t frac_acc;

    /* PCM ring buffer */
    uint8_t *ring;
    int ring_cap;
    int ring_read;
    int ring_write;
    int ring_used;

    /* Threading & synchronization */
    pthread_t thread;
    int thread_started;
    pthread_mutex_t mu;
    pthread_cond_t cond_space;

    volatile int stop;
    volatile int fatal_error;
    int64_t played_frames;

    /* Low-latency URB-boundary digital volume (applied right before USB submit).
     * Bypassed with zero modification when target_gain == 1.0f && current_gain == 1.0f. */
    volatile float target_gain;
    float current_gain;
    volatile int snap_gain_pending;

    urb_slot_t out_urbs[NUM_OUT_URBS];
    urb_slot_t fb_urbs[NUM_FB_URBS];
} uac_stream_t;

static struct usbdevfs_urb *alloc_iso_urb(int num_packets) {
    size_t sz = UAC_URB_HDR_SIZE + (size_t)num_packets * sizeof(struct usbdevfs_iso_packet_desc);
    struct usbdevfs_urb *u = (struct usbdevfs_urb *)calloc(1, sz);
    return u;
}

static int ring_pop(uac_stream_t *s, uint8_t *dst, int bytes) {
    int avail = s->ring_used;
    int take = bytes < avail ? bytes : avail;
    if (take <= 0) return 0;
    int first = s->ring_cap - s->ring_read;
    if (first > take) first = take;
    memcpy(dst, s->ring + s->ring_read, (size_t)first);
    int rem = take - first;
    if (rem > 0) {
        memcpy(dst + first, s->ring, (size_t)rem);
    }
    s->ring_read = (s->ring_read + take) % s->ring_cap;
    s->ring_used -= take;
    return take;
}

static void apply_urb_gain(uac_stream_t *s, uint8_t *buf, int total_bytes) {
    float desired = s->target_gain;
    if (!(desired >= 0.0f)) desired = 0.0f;
    if (desired > 1.0f) desired = 1.0f;
    if (s->snap_gain_pending) {
        s->current_gain = desired;
        s->snap_gain_pending = 0;
    }
    if (desired >= 0.999999f && s->current_gain >= 0.999999f) {
        s->current_gain = 1.0f;
        return; /* True zero-modification bit-perfect bypass */
    }
    int frames = total_bytes / s->frame_bytes;
    if (frames <= 0) return;
    int ramp_frames = s->sample_rate > 0 ? (s->sample_rate / 100) : 480;
    if (ramp_frames < 16) ramp_frames = 16;
    float max_step = 1.0f / (float)ramp_frames;
    float g = s->current_gain;
    int ch = s->channels;
    int subslot = s->subslot_bytes;
    uint8_t *p = buf;

    for (int f = 0; f < frames; f++) {
        float diff = desired - g;
        if (diff > max_step) g += max_step;
        else if (diff < -max_step) g -= max_step;
        else g = desired;

        if (subslot == 2) {
            for (int c = 0; c < ch; c++) {
                int16_t v = (int16_t)((uint16_t)p[0] | ((uint16_t)p[1] << 8));
                float scaled = (float)v * g;
                int32_t out = (int32_t)(scaled >= 0.0f ? (scaled + 0.5f) : (scaled - 0.5f));
                if (out > 32767) out = 32767;
                else if (out < -32768) out = -32768;
                p[0] = (uint8_t)(out & 0xFF);
                p[1] = (uint8_t)((out >> 8) & 0xFF);
                p += 2;
            }
        } else if (subslot == 3) {
            for (int c = 0; c < ch; c++) {
                int32_t v = (int32_t)((uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16));
                if (v & 0x800000) v |= ~0xFFFFFF;
                double scaled = (double)v * (double)g;
                int32_t out = (int32_t)(scaled >= 0.0 ? (scaled + 0.5) : (scaled - 0.5));
                if (out > 8388607) out = 8388607;
                else if (out < -8388608) out = -8388608;
                p[0] = (uint8_t)(out & 0xFF);
                p[1] = (uint8_t)((out >> 8) & 0xFF);
                p[2] = (uint8_t)((out >> 16) & 0xFF);
                p += 3;
            }
        } else if (subslot == 4) {
            for (int c = 0; c < ch; c++) {
                int32_t v = (int32_t)((uint32_t)p[0]
                        | ((uint32_t)p[1] << 8)
                        | ((uint32_t)p[2] << 16)
                        | ((uint32_t)p[3] << 24));
                double scaled = (double)v * (double)g;
                int64_t out = (int64_t)(scaled >= 0.0 ? (scaled + 0.5) : (scaled - 0.5));
                if (out > 2147483647LL) out = 2147483647LL;
                else if (out < -2147483648LL) out = -2147483648LL;
                uint32_t u32 = (uint32_t)(int32_t)out;
                p[0] = (uint8_t)(u32 & 0xFF);
                p[1] = (uint8_t)((u32 >> 8) & 0xFF);
                p[2] = (uint8_t)((u32 >> 16) & 0xFF);
                p[3] = (uint8_t)((u32 >> 24) & 0xFF);
                p += 4;
            }
        } else {
            p += s->frame_bytes;
        }
    }
    s->current_gain = g;
}

static void fill_out_urb(uac_stream_t *s, urb_slot_t *slot) {
    struct usbdevfs_urb *u = slot->urb;
    int n_pkts = s->packets_per_urb;
    int max_frames_pkt = s->max_packet_size / s->frame_bytes;
    if (max_frames_pkt < 1) max_frames_pkt = 1;

    int total_bytes = 0;
    int total_audio_bytes = 0;

    pthread_mutex_lock(&s->mu);
    for (int i = 0; i < n_pkts; i++) {
        s->frac_acc += s->cur_fpp16;
        int frames = (int)(s->frac_acc >> 16);
        s->frac_acc &= 0xFFFFu;
        if (frames < 1) frames = 1;
        if (frames > max_frames_pkt) frames = max_frames_pkt;

        int pkt_bytes = frames * s->frame_bytes;
        if (total_bytes + pkt_bytes > slot->buf_cap) {
            pkt_bytes = ((slot->buf_cap - total_bytes) / s->frame_bytes) * s->frame_bytes;
        }

        int got = ring_pop(s, slot->buf + total_bytes, pkt_bytes);
        if (got < pkt_bytes) {
            memset(slot->buf + total_bytes + got, 0, (size_t)(pkt_bytes - got));
        }
        total_audio_bytes += got;

        u->iso_frame_desc[i].length = (unsigned int)pkt_bytes;
        u->iso_frame_desc[i].actual_length = 0;
        u->iso_frame_desc[i].status = 0;
        total_bytes += pkt_bytes;
    }
    pthread_cond_signal(&s->cond_space);
    pthread_mutex_unlock(&s->mu);

    apply_urb_gain(s, slot->buf, total_bytes);

    u->type = USBDEVFS_URB_TYPE_ISO;
    u->endpoint = (unsigned char)s->out_ep;
    u->flags = USBDEVFS_URB_ISO_ASAP;
    u->buffer = slot->buf;
    u->buffer_length = total_bytes;
    u->actual_length = 0;
    u->status = 0;
    u->error_count = 0;
    u->number_of_packets = n_pkts;
    u->usercontext = slot;
    slot->audio_frames = total_audio_bytes / s->frame_bytes;
}

static void prepare_fb_urb(uac_stream_t *s, urb_slot_t *slot) {
    struct usbdevfs_urb *u = slot->urb;
    u->type = USBDEVFS_URB_TYPE_ISO;
    u->endpoint = (unsigned char)s->fb_ep;
    u->flags = USBDEVFS_URB_ISO_ASAP;
    u->buffer = slot->buf;
    u->buffer_length = 4;
    u->actual_length = 0;
    u->status = 0;
    u->error_count = 0;
    u->number_of_packets = 1;
    u->usercontext = slot;
    u->iso_frame_desc[0].length = 4;
    u->iso_frame_desc[0].actual_length = 0;
    u->iso_frame_desc[0].status = 0;
}

static void handle_feedback(uac_stream_t *s, urb_slot_t *slot) {
    struct usbdevfs_urb *u = slot->urb;
    if (u->status != 0 || u->iso_frame_desc[0].status != 0) return;
    unsigned int len = u->iso_frame_desc[0].actual_length;
    uint64_t fb16 = 0;
    if (len == 4) {
        /* UAC2 16.16 feedback: frames per microframe (125 us).
         * Some USB bridge chips (e.g. Savitech/CT7601) report frames per 1 ms
         * (8x microframe); detect and normalize automatically. */
        uint32_t raw = (uint32_t)slot->buf[0]
                | ((uint32_t)slot->buf[1] << 8)
                | ((uint32_t)slot->buf[2] << 16)
                | ((uint32_t)slot->buf[3] << 24);
        int shift = s->interval > 1 ? (s->interval - 1) : 0;
        if (shift > 4) shift = 4;
        fb16 = (uint64_t)raw << shift;
        uint64_t lo = (s->nom_fpp16 * 96) / 100;
        uint64_t hi = (s->nom_fpp16 * 104) / 100;
        if ((fb16 < lo || fb16 > hi) && ((fb16 >> 3) >= lo && (fb16 >> 3) <= hi)) {
            fb16 >>= 3;
        }
    } else if (len == 3) {
        /* UAC1 10.14 feedback: frames per ms (convert to 16.16 via << 2). */
        uint32_t raw = (uint32_t)slot->buf[0]
                | ((uint32_t)slot->buf[1] << 8)
                | ((uint32_t)slot->buf[2] << 16);
        fb16 = (uint64_t)raw << 2;
    } else {
        return;
    }

    /* Sanity-clamp feedback to within +-4% of nominal rate. */
    uint64_t lo = (s->nom_fpp16 * 96) / 100;
    uint64_t hi = (s->nom_fpp16 * 104) / 100;
    if (fb16 >= lo && fb16 <= hi) {
        s->cur_fpp16 = (s->cur_fpp16 * 7 + fb16) / 8;
    }
}

static int submit_urb(uac_stream_t *s, urb_slot_t *slot) {
    int rc = ioctl(s->fd, USBDEVFS_SUBMITURB, slot->urb);
    if (rc == 0) {
        slot->in_flight = 1;
        return 0;
    }
    return errno ? errno : EIO;
}

static void *iso_thread_main(void *arg) {
    uac_stream_t *s = (uac_stream_t *)arg;
    int active_urbs = 0;

    /* Elevate ISO USB pump thread to highest nice priority (-19) so app-switching,
     * background cgroup throttling, and ART GC pauses never starve URB submission. */
    setpriority(PRIO_PROCESS, 0, -19);

    /* Prime OUT ISO URBs */
    for (int i = 0; i < NUM_OUT_URBS && !s->stop; i++) {
        fill_out_urb(s, &s->out_urbs[i]);
        int err = submit_urb(s, &s->out_urbs[i]);
        if (err != 0) {
            s->fatal_error = err;
            s->stop = 1;
            break;
        }
        active_urbs++;
    }

    /* Prime optional async feedback IN URBs */
    if (s->fb_ep != 0 && !s->stop) {
        for (int i = 0; i < NUM_FB_URBS; i++) {
            prepare_fb_urb(s, &s->fb_urbs[i]);
            if (submit_urb(s, &s->fb_urbs[i]) == 0) {
                active_urbs++;
            }
        }
    }

    while (!s->stop && active_urbs > 0) {
        struct usbdevfs_urb *reaped = NULL;
        int rc = ioctl(s->fd, USBDEVFS_REAPURB, &reaped);
        if (rc < 0) {
            int err = errno;
            if (err == EINTR) continue;
            if (!s->stop) {
                s->fatal_error = err ? err : EIO;
                s->stop = 1;
            }
            break;
        }
        if (!reaped) continue;
        urb_slot_t *slot = (urb_slot_t *)reaped->usercontext;
        if (!slot) continue;
        slot->in_flight = 0;
        active_urbs--;

        if (s->stop) continue;

        if (slot->is_feedback) {
            handle_feedback(s, slot);
            prepare_fb_urb(s, slot);
            if (submit_urb(s, slot) == 0) {
                active_urbs++;
            }
        } else {
            if (slot->audio_frames > 0) {
                pthread_mutex_lock(&s->mu);
                s->played_frames += slot->audio_frames;
                pthread_mutex_unlock(&s->mu);
            }
            fill_out_urb(s, slot);
            int err = submit_urb(s, slot);
            if (err != 0) {
                s->fatal_error = err;
                s->stop = 1;
                break;
            }
            active_urbs++;
        }
    }

    /* Discard and reap any remaining in-flight URBs before exiting. */
    for (int i = 0; i < NUM_OUT_URBS; i++) {
        if (s->out_urbs[i].in_flight) {
            ioctl(s->fd, USBDEVFS_DISCARDURB, s->out_urbs[i].urb);
        }
    }
    for (int i = 0; i < NUM_FB_URBS; i++) {
        if (s->fb_urbs[i].in_flight) {
            ioctl(s->fd, USBDEVFS_DISCARDURB, s->fb_urbs[i].urb);
        }
    }
    while (active_urbs > 0) {
        struct usbdevfs_urb *reaped = NULL;
        int rc = ioctl(s->fd, USBDEVFS_REAPURB, &reaped);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (reaped && reaped->usercontext) {
            ((urb_slot_t *)reaped->usercontext)->in_flight = 0;
        }
        active_urbs--;
    }

    pthread_mutex_lock(&s->mu);
    pthread_cond_broadcast(&s->cond_space);
    pthread_mutex_unlock(&s->mu);
    return NULL;
}

JNIEXPORT jlong JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeStart(
    JNIEnv *env, jclass cls,
    jint fd, jint outEp, jint fbEp, jint maxPacketSize, jint interval,
    jint isHighSpeed, jint sampleRate, jint channels, jint subslotBytes) {
    (void)env; (void)cls;

    if (fd < 0 || outEp <= 0 || maxPacketSize <= 0 || sampleRate <= 0
            || channels < 1 || channels > 2 || subslotBytes < 2 || subslotBytes > 4) {
        return 0;
    }

    uac_stream_t *s = (uac_stream_t *)calloc(1, sizeof(uac_stream_t));
    if (!s) return 0;

    s->fd = fd;
    s->out_ep = outEp;
    s->fb_ep = fbEp;
    s->max_packet_size = maxPacketSize;
    s->interval = interval < 1 ? 1 : interval;
    s->is_high_speed = isHighSpeed ? 1 : 0;
    s->sample_rate = sampleRate;
    s->channels = channels;
    s->subslot_bytes = subslotBytes;
    s->frame_bytes = channels * subslotBytes;

    int base_pps = s->is_high_speed ? 8000 : 1000;
    int shift = s->interval - 1;
    if (shift > 4) shift = 4;
    s->packets_per_sec = base_pps >> shift;
    if (s->packets_per_sec < 125) s->packets_per_sec = 125;

    /* 64 microframes (8 ms) per URB on High-Speed USB 2.0 -> 16 URBs = 128 ms of
     * kernel-pinned DMA buffer (immune to app-switching / background cgroup jitter). */
    s->packets_per_urb = (s->packets_per_sec >= 4000) ? 64 : 16;
    s->nom_fpp16 = ((uint64_t)(uint32_t)sampleRate << 16) / (uint64_t)(uint32_t)s->packets_per_sec;
    s->cur_fpp16 = s->nom_fpp16;
    s->frac_acc = 0;
    s->target_gain = 1.0f;
    s->current_gain = 1.0f;
    s->snap_gain_pending = 0;

    /* ~500 ms PCM ring buffer, aligned to frame_bytes, to absorb background app-switch stalls. */
    int target_frames = (sampleRate * 500) / 1000;
    if (target_frames < 8192) target_frames = 8192;
    s->ring_cap = target_frames * s->frame_bytes;
    s->ring = (uint8_t *)calloc(1, (size_t)s->ring_cap);
    if (!s->ring) {
        free(s);
        return 0;
    }

    int urb_buf_cap = s->packets_per_urb * s->max_packet_size;
    for (int i = 0; i < NUM_OUT_URBS; i++) {
        s->out_urbs[i].urb = alloc_iso_urb(s->packets_per_urb);
        s->out_urbs[i].buf = (uint8_t *)calloc(1, (size_t)urb_buf_cap);
        s->out_urbs[i].buf_cap = urb_buf_cap;
        s->out_urbs[i].is_feedback = 0;
        if (!s->out_urbs[i].urb || !s->out_urbs[i].buf) goto fail;
    }

    if (s->fb_ep != 0) {
        for (int i = 0; i < NUM_FB_URBS; i++) {
            s->fb_urbs[i].urb = alloc_iso_urb(1);
            s->fb_urbs[i].buf = (uint8_t *)calloc(1, 8);
            s->fb_urbs[i].buf_cap = 8;
            s->fb_urbs[i].is_feedback = 1;
            if (!s->fb_urbs[i].urb || !s->fb_urbs[i].buf) goto fail;
        }
    }

    pthread_mutex_init(&s->mu, NULL);
    pthread_cond_init(&s->cond_space, NULL);

    if (pthread_create(&s->thread, NULL, iso_thread_main, s) != 0) {
        pthread_cond_destroy(&s->cond_space);
        pthread_mutex_destroy(&s->mu);
        goto fail;
    }
    s->thread_started = 1;
    return (jlong)(uintptr_t)s;

fail:
    for (int i = 0; i < NUM_OUT_URBS; i++) {
        free(s->out_urbs[i].urb);
        free(s->out_urbs[i].buf);
    }
    for (int i = 0; i < NUM_FB_URBS; i++) {
        free(s->fb_urbs[i].urb);
        free(s->fb_urbs[i].buf);
    }
    free(s->ring);
    free(s);
    return 0;
}

JNIEXPORT jint JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeFreeBytes(
    JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    uac_stream_t *s = (uac_stream_t *)(uintptr_t)handle;
    if (!s) return -1;
    pthread_mutex_lock(&s->mu);
    int failed = s->fatal_error || s->stop;
    int free_space = ((s->ring_cap - s->ring_used) / s->frame_bytes) * s->frame_bytes;
    pthread_mutex_unlock(&s->mu);
    if (failed) return -1;
    return free_space > 0 ? free_space : 0;
}

JNIEXPORT jint JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeWrite(
    JNIEnv *env, jclass cls, jlong handle, jobject buf, jint offset, jint bytes, jint blocking) {
    (void)cls;
    uac_stream_t *s = (uac_stream_t *)(uintptr_t)handle;
    if (!s || !buf || offset < 0 || bytes <= 0) return -1;

    uint8_t *src = (uint8_t *)(*env)->GetDirectBufferAddress(env, buf);
    jlong cap = (*env)->GetDirectBufferCapacity(env, buf);
    if (!src || (jlong)offset + (jlong)bytes > cap) return -1;

    int total_written = 0;
    pthread_mutex_lock(&s->mu);
    while (total_written < bytes && !s->stop) {
        int free_space = ((s->ring_cap - s->ring_used) / s->frame_bytes) * s->frame_bytes;
        if (free_space < s->frame_bytes) {
            if (!blocking) {
                break;
            }
            pthread_cond_wait(&s->cond_space, &s->mu);
            continue;
        }
        int rem = bytes - total_written;
        int chunk = rem < free_space ? rem : free_space;
        chunk = (chunk / s->frame_bytes) * s->frame_bytes;
        if (chunk <= 0) break;
        int first = s->ring_cap - s->ring_write;
        if (first > chunk) first = chunk;
        memcpy(s->ring + s->ring_write, src + offset + total_written, (size_t)first);
        int second = chunk - first;
        if (second > 0) {
            memcpy(s->ring, src + offset + total_written + first, (size_t)second);
        }
        s->ring_write = (s->ring_write + chunk) % s->ring_cap;
        s->ring_used += chunk;
        total_written += chunk;
        if (!blocking) {
            break;
        }
    }
    int failed = s->fatal_error;
    pthread_mutex_unlock(&s->mu);

    if (failed != 0 && total_written == 0) return -1;
    return total_written;
}

JNIEXPORT void JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeFlush(
    JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    uac_stream_t *s = (uac_stream_t *)(uintptr_t)handle;
    if (!s) return;
    pthread_mutex_lock(&s->mu);
    s->ring_read = 0;
    s->ring_write = 0;
    s->ring_used = 0;
    pthread_cond_broadcast(&s->cond_space);
    pthread_mutex_unlock(&s->mu);
}

JNIEXPORT jlong JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeGetPlayedFrames(
    JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    uac_stream_t *s = (uac_stream_t *)(uintptr_t)handle;
    if (!s) return 0;
    pthread_mutex_lock(&s->mu);
    int64_t frames = s->played_frames;
    pthread_mutex_unlock(&s->mu);
    return (jlong)frames;
}

JNIEXPORT jint JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeGetLastError(
    JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    uac_stream_t *s = (uac_stream_t *)(uintptr_t)handle;
    if (!s) return 0;
    return (jint)s->fatal_error;
}

JNIEXPORT void JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeStop(
    JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    uac_stream_t *s = (uac_stream_t *)(uintptr_t)handle;
    if (!s) return;

    pthread_mutex_lock(&s->mu);
    s->stop = 1;
    pthread_cond_broadcast(&s->cond_space);
    pthread_mutex_unlock(&s->mu);

    /* Discard in-flight URBs to immediately unblock USBDEVFS_REAPURB in iso_thread. */
    for (int i = 0; i < NUM_OUT_URBS; i++) {
        if (s->out_urbs[i].in_flight) {
            ioctl(s->fd, USBDEVFS_DISCARDURB, s->out_urbs[i].urb);
        }
    }
    for (int i = 0; i < NUM_FB_URBS; i++) {
        if (s->fb_urbs[i].in_flight) {
            ioctl(s->fd, USBDEVFS_DISCARDURB, s->fb_urbs[i].urb);
        }
    }

    if (s->thread_started) {
        pthread_join(s->thread, NULL);
    }

    pthread_cond_destroy(&s->cond_space);
    pthread_mutex_destroy(&s->mu);

    for (int i = 0; i < NUM_OUT_URBS; i++) {
        free(s->out_urbs[i].urb);
        free(s->out_urbs[i].buf);
    }
    for (int i = 0; i < NUM_FB_URBS; i++) {
        free(s->fb_urbs[i].urb);
        free(s->fb_urbs[i].buf);
    }
    free(s->ring);
    free(s);
}

JNIEXPORT void JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeSetDigitalGain(
    JNIEnv *env, jclass cls, jlong handle, jfloat gain, jint snap) {
    (void)env; (void)cls;
    uac_stream_t *s = (uac_stream_t *)(uintptr_t)handle;
    if (!s) return;
    float g = gain;
    if (!(g >= 0.0f)) g = 0.0f;
    if (g > 1.0f) g = 1.0f;
    s->target_gain = g;
    if (snap) {
        s->snap_gain_pending = 1;
    }
}

JNIEXPORT jint JNICALL
Java_dev_amautomix_diagnostics_TahoeUacOutput_nativeReconnectDriver(
    JNIEnv *env, jclass cls, jint fd, jint ifno) {
    (void)env; (void)cls;
    if (fd < 0 || ifno < 0) return -1;
    struct usbdevfs_ioctl_req req;
    req.ifno = ifno;
    req.ioctl_code = (int)USBDEVFS_CONNECT;
    req.data = NULL;
    return ioctl(fd, USBDEVFS_IOCTL_CMD, &req);
}

#endif /* _WIN32 */
