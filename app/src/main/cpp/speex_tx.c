#include <jni.h>
#include <stdint.h>
#include <speex/speex_preprocess.h>

enum { FRAME_SAMPLES = 960, FRAME_BYTES = FRAME_SAMPLES * 2 };

JNIEXPORT jlong JNICALL
Java_no_oktodrive_app_SpeexTx_open(JNIEnv *env, jobject self, jint suppression_db) {
    SpeexPreprocessState *state = speex_preprocess_state_init(FRAME_SAMPLES, 48000);
    if (!state) return 0;
    int denoise = 1;
    int agc = 0;
    int suppression = suppression_db;
    if (speex_preprocess_ctl(state, SPEEX_PREPROCESS_SET_DENOISE, &denoise) ||
        speex_preprocess_ctl(state, SPEEX_PREPROCESS_SET_AGC, &agc) ||
        speex_preprocess_ctl(state, SPEEX_PREPROCESS_SET_NOISE_SUPPRESS, &suppression)) {
        speex_preprocess_state_destroy(state);
        return 0;
    }
    return (jlong)(intptr_t)state;
}

JNIEXPORT void JNICALL
Java_no_oktodrive_app_SpeexTx_filter(JNIEnv *env, jobject self, jlong handle, jbyteArray pcm) {
    if (!handle || (*env)->GetArrayLength(env, pcm) != FRAME_BYTES) return;
    jbyte bytes[FRAME_BYTES];
    spx_int16_t samples[FRAME_SAMPLES];
    (*env)->GetByteArrayRegion(env, pcm, 0, FRAME_BYTES, bytes);
    if ((*env)->ExceptionCheck(env)) return;
    for (int i = 0; i < FRAME_SAMPLES; ++i) {
        uint16_t bits = (uint8_t)bytes[2*i] | ((uint16_t)(uint8_t)bytes[2*i+1] << 8);
        samples[i] = (spx_int16_t)(bits < 32768u ? (int)bits : (int)bits - 65536);
    }
    speex_preprocess_run((SpeexPreprocessState *)(intptr_t)handle, samples);
    for (int i = 0; i < FRAME_SAMPLES; ++i) {
        uint16_t bits = (uint16_t)samples[i];
        bytes[2*i] = (jbyte)(bits & 255u);
        bytes[2*i+1] = (jbyte)(bits >> 8);
    }
    (*env)->SetByteArrayRegion(env, pcm, 0, FRAME_BYTES, bytes);
}

JNIEXPORT void JNICALL
Java_no_oktodrive_app_SpeexTx_destroy(JNIEnv *env, jobject self, jlong handle) {
    if (handle) speex_preprocess_state_destroy((SpeexPreprocessState *)(intptr_t)handle);
}
