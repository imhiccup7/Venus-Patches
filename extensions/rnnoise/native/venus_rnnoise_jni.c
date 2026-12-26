#include <jni.h>
#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "rnnoise.h"

#define FRAME_SIZE 480
#define MAX_CHANNELS 2
#define VAD_GRACE_FRAMES 20
#define GATE_FLOOR 0.03f

typedef struct {
    DenoiseState *st;
    float prev_in;
    float gate_gain;
    int vad_grace;
} ChannelState;

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static ChannelState g_ch[MAX_CHANNELS];
static int g_sample_rate = 0;
static int g_channels = 0;

static inline int16_t f32_to_i16(float v) {
    if (!isfinite(v)) return 0;
    if (v > 32767.0f) return 32767;
    if (v < -32768.0f) return -32768;
    return (int16_t)(v >= 0.0f ? v + 0.5f : v - 0.5f);
}

static void reset_locked(void) {
    for (int i = 0; i < MAX_CHANNELS; i++) {
        if (g_ch[i].st != NULL) {
            rnnoise_destroy(g_ch[i].st);
            g_ch[i].st = NULL;
        }
        g_ch[i].prev_in = 0.0f;
        g_ch[i].gate_gain = 1.0f;
        g_ch[i].vad_grace = 0;
    }
    g_sample_rate = 0;
    g_channels = 0;
}

static int ensure_state_locked(int sample_rate, int channels) {
    if (channels < 1 || channels > MAX_CHANNELS) return 0;
    if (sample_rate != 48000 && sample_rate != 16000 && sample_rate != 32000) return 0;
    if (g_sample_rate == sample_rate && g_channels == channels) {
        int ok = 1;
        for (int i = 0; i < channels; i++) {
            if (g_ch[i].st == NULL) ok = 0;
        }
        if (ok) return 1;
    }
    reset_locked();
    for (int i = 0; i < channels; i++) {
        g_ch[i].st = rnnoise_create(NULL);
        if (g_ch[i].st == NULL) {
            reset_locked();
            return 0;
        }
        g_ch[i].prev_in = 0.0f;
        g_ch[i].gate_gain = 1.0f;
        g_ch[i].vad_grace = 0;
    }
    g_sample_rate = sample_rate;
    g_channels = channels;
    return 1;
}

static void apply_mix_and_gate(ChannelState *cs, float *out, const float *in, int len,
                               float vad_prob, int mix_pct, int vad_pct) {
    float wet = (float)mix_pct * 0.01f;
    float dry = 1.0f - wet;

    float prev_gain = cs->gate_gain;
    float next_gain = 1.0f;
    if (vad_pct > 0) {
        float threshold = (float)vad_pct * 0.01f;
        if (vad_prob >= threshold) {
            cs->vad_grace = VAD_GRACE_FRAMES;
            next_gain = 1.0f;
        } else if (cs->vad_grace > 0) {
            cs->vad_grace--;
            next_gain = 1.0f;
        } else {
            next_gain = prev_gain * 0.6f + GATE_FLOOR * 0.4f;
            if (next_gain < GATE_FLOOR) next_gain = GATE_FLOOR;
        }
    } else {
        cs->vad_grace = 0;
        next_gain = 1.0f;
    }
    cs->gate_gain = next_gain;

    float inv_len = len > 0 ? 1.0f / (float)len : 0.0f;
    for (int i = 0; i < len; i++) {
        float mixed = out[i] * wet + in[i] * dry;
        float g = prev_gain + (next_gain - prev_gain) * ((float)(i + 1) * inv_len);
        out[i] = mixed * g;
    }
}

static void process_frame_48k(ChannelState *cs, float *in48, float *out48, int mix_pct, int vad_pct) {
    float vad = rnnoise_process_frame(cs->st, out48, in48);
    apply_mix_and_gate(cs, out48, in48, FRAME_SIZE, vad, mix_pct, vad_pct);
}

static void process_channel_block(ChannelState *cs, int16_t *pcm, int stride, int frames,
                                  int sample_rate, int mix_pct, int vad_pct) {
    float in48[FRAME_SIZE];
    float out48[FRAME_SIZE];

    if (sample_rate == 48000) {
        int off = 0;
        while (off + FRAME_SIZE <= frames) {
            for (int i = 0; i < FRAME_SIZE; i++) {
                in48[i] = (float)pcm[(off + i) * stride];
            }
            process_frame_48k(cs, in48, out48, mix_pct, vad_pct);
            for (int i = 0; i < FRAME_SIZE; i++) {
                pcm[(off + i) * stride] = f32_to_i16(out48[i]);
            }
            off += FRAME_SIZE;
        }
        return;
    }

    if (sample_rate == 16000) {
        const int chunk = 160;
        int off = 0;
        while (off + chunk <= frames) {
            float prev = cs->prev_in;
            for (int i = 0; i < chunk; i++) {
                float cur = (float)pcm[(off + i) * stride];
                in48[i * 3 + 0] = prev + (cur - prev) * (1.0f / 3.0f);
                in48[i * 3 + 1] = prev + (cur - prev) * (2.0f / 3.0f);
                in48[i * 3 + 2] = cur;
                prev = cur;
            }
            cs->prev_in = prev;
            process_frame_48k(cs, in48, out48, mix_pct, vad_pct);
            for (int i = 0; i < chunk; i++) {
                float s = (out48[i * 3 + 0] + out48[i * 3 + 1] + out48[i * 3 + 2]) * (1.0f / 3.0f);
                pcm[(off + i) * stride] = f32_to_i16(s);
            }
            off += chunk;
        }
        return;
    }

    if (sample_rate == 32000) {
        const int chunk = 320;
        int off = 0;
        while (off + chunk <= frames) {
            float prev = cs->prev_in;
            /* 2 input samples -> 3 output samples at 48 kHz (160 pairs -> 480 samples). */
            for (int p = 0; p < 160; p++) {
                float a = (float)pcm[(off + p * 2) * stride];
                float b = (float)pcm[(off + p * 2 + 1) * stride];
                in48[p * 3 + 0] = prev + (a - prev) * (2.0f / 3.0f);
                in48[p * 3 + 1] = a + (b - a) * (1.0f / 3.0f);
                in48[p * 3 + 2] = b;
                prev = b;
            }
            cs->prev_in = prev;
            process_frame_48k(cs, in48, out48, mix_pct, vad_pct);
            for (int p = 0; p < 160; p++) {
                float y0 = (out48[p * 3 + 0] + out48[p * 3 + 1]) * 0.5f;
                float y1 = (out48[p * 3 + 1] + out48[p * 3 + 2]) * 0.5f;
                pcm[(off + p * 2) * stride] = f32_to_i16(y0);
                pcm[(off + p * 2 + 1) * stride] = f32_to_i16(y1);
            }
            off += chunk;
        }
        return;
    }
}

void venus_rnnoise_process_pcm(int16_t *pcm, int bytes_read, int sample_rate,
                               int channels, int mix_pct, int vad_pct) {
    if (pcm == NULL || bytes_read <= 0) return;
    if (mix_pct < 0) mix_pct = 0;
    if (mix_pct > 100) mix_pct = 100;
    if (vad_pct < 0) vad_pct = 0;
    if (vad_pct > 100) vad_pct = 100;
    if (mix_pct == 0 && vad_pct == 0) return;

    int total_samples = bytes_read / (int)sizeof(int16_t);
    if (channels < 1 || channels > MAX_CHANNELS) return;
    int frames = total_samples / channels;
    if (frames <= 0) return;

    pthread_mutex_lock(&g_lock);
    if (ensure_state_locked(sample_rate, channels)) {
        for (int ch = 0; ch < channels; ch++) {
            process_channel_block(&g_ch[ch], pcm + ch, channels, frames,
                                  sample_rate, mix_pct, vad_pct);
        }
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_app_venus_rnnoise_Rnnoise_nativeProcess(JNIEnv *env, jclass clazz,
                                             jobject direct_buf, jint bytes_read,
                                             jint sample_rate, jint channels,
                                             jint mix_pct, jint vad_pct) {
    (void)clazz;
    if (direct_buf == NULL || bytes_read <= 0) return;
    jlong cap = (*env)->GetDirectBufferCapacity(env, direct_buf);
    if (cap <= 0 || bytes_read > cap) return;
    int16_t *pcm = (int16_t *)(*env)->GetDirectBufferAddress(env, direct_buf);
    if (pcm == NULL) return;
    venus_rnnoise_process_pcm(pcm, (int)bytes_read, (int)sample_rate,
                              (int)channels, (int)mix_pct, (int)vad_pct);
}

JNIEXPORT void JNICALL
Java_app_venus_rnnoise_Rnnoise_nativeReset(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    pthread_mutex_lock(&g_lock);
    reset_locked();
    pthread_mutex_unlock(&g_lock);
}
