// Jarvis owns the audio route. The NeuTTS callback only produces 24 kHz mono PCM.
#include <jni.h>
#include <limits.h>
#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <stdio.h>
#include "neutts.h"

#define JNI(name) Java_com_parallelarc_jarvis_jarvis_NeuNative_##name

// Process-wide model. Kotlin serializes all calls, including loads and cancellation.
static neutts_model *model;

JNIEXPORT jboolean JNICALL JNI(open)(JNIEnv *env, jobject self, jstring root) {
    if (model) return JNI_TRUE;
    const char *dir = (*env)->GetStringUTFChars(env, root, NULL);
    if (!dir) return JNI_FALSE;
    char backbone[PATH_MAX], decoder[PATH_MAX], data[PATH_MAX];
    snprintf(backbone, sizeof backbone, "%s/neutts-backbone-q8_0.gguf", dir);
    snprintf(decoder, sizeof decoder, "%s/neutts-decoder-q8_0.gguf", dir);
    snprintf(data, sizeof data, "%s/neutts-data", dir);
    (*env)->ReleaseStringUTFChars(env, root, dir);
    neutts_options options = neutts_options_default();
    options.data_dir = data;
    options.telemetry = 0;
    return neutts_model_open(backbone, decoder, &options, &model) == NEUTTS_OK;
}

typedef struct {
    JNIEnv *env;
    jobject sink;
    jmethodID accept;
    size_t frames;
    int stopped;
} Output;

static int send_pcm(const float *samples, size_t count, void *user) {
    Output *out = user;
    JNIEnv *env = out->env;
    if (!count) return 1;
    out->stopped = 1;
    if (count > 30 * NEUTTS_SAMPLE_RATE) return 0;
    jbyteArray bytes = (*env)->NewByteArray(env, (jsize)(count * 2));
    if (!bytes) return 0;
    jbyte *pcm = (*env)->GetByteArrayElements(env, bytes, NULL);
    if (!pcm) { (*env)->DeleteLocalRef(env, bytes); return 0; }
    for (size_t i = 0; i < count; ++i) {
        float x = samples[i];
        if (!isfinite(x)) {
            (*env)->ReleaseByteArrayElements(env, bytes, pcm, JNI_ABORT);
            (*env)->DeleteLocalRef(env, bytes);
            return 0;
        }
        int16_t value = (int16_t)lrintf(fminf(1.f, fmaxf(-1.f, x)) * 32767.f);
        pcm[i * 2] = (jbyte)value;
        pcm[i * 2 + 1] = (jbyte)(value >> 8);
    }
    (*env)->ReleaseByteArrayElements(env, bytes, pcm, 0);
    jboolean ok = (*env)->CallBooleanMethod(env, out->sink, out->accept, bytes);
    (*env)->DeleteLocalRef(env, bytes);
    if ((*env)->ExceptionCheck(env) || !ok) return 0;
    out->frames += count;
    out->stopped = 0;
    return 1;
}

// Use standard UTF-8 for the text, including characters outside the BMP.
JNIEXPORT jboolean JNICALL JNI(render)(JNIEnv *env, jobject self, jstring path, jstring transcript,
                                        jbyteArray input, jobject sink) {
    if (!model) return JNI_FALSE;
    jclass cls = (*env)->GetObjectClass(env, sink);
    if (!cls) return JNI_FALSE;
    jmethodID accept = (*env)->GetMethodID(env, cls, "accept", "([B)Z");
    if (!accept) return JNI_FALSE;
    const char *filename = (*env)->GetStringUTFChars(env, path, NULL);
    if (!filename) return JNI_FALSE;
    const char *prompt = (*env)->GetStringUTFChars(env, transcript, NULL);
    neutts_voice *voice = NULL;
    if (prompt) {
        neutts_voice_open(model, filename, prompt, "zh", &voice);
        (*env)->ReleaseStringUTFChars(env, transcript, prompt);
    }
    (*env)->ReleaseStringUTFChars(env, path, filename);
    if (!voice) return JNI_FALSE;
    jsize n = (*env)->GetArrayLength(env, input);
    char *text = calloc((size_t)n + 1, 1);
    if (!text) { neutts_voice_close(voice); return JNI_FALSE; }
    (*env)->GetByteArrayRegion(env, input, 0, n, (jbyte *)text);
    Output out = {env, sink, accept, 0, 0};
    neutts_audio *audio = NULL;
    neutts_status status = neutts_synthesize_stream(model, voice, text, "zh", 42, send_pcm, &out, &audio);
    int ok = status == NEUTTS_OK && audio && !neutts_audio_cut_short(audio) && !out.stopped && out.frames;
    if (audio) neutts_audio_free(audio);
    neutts_voice_close(voice);
    free(text);
    return ok;
}
