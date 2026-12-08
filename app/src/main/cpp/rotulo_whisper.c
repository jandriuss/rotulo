// Puente JNI entre Rótulo (Kotlin) y whisper.cpp.
// Todas las llamadas se hacen desde un único hilo de Kotlin, así que no hay concurrencia sobre el contexto.
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <stdbool.h>
#include <stdio.h>
#include "whisper.h"


static volatile bool g_abort = false;
static bool abort_cb(void *ud) { (void) ud; return g_abort; }

// Convierte audio PCM 16 bits mono 16 kHz a float [-1, 1]
static float *to_float(JNIEnv *env, jshortArray pcm, int *n_out) {
    jsize n = (*env)->GetArrayLength(env, pcm);
    jshort *s = (*env)->GetShortArrayElements(env, pcm, NULL);
    float *f = (float *) malloc(sizeof(float) * (n > 0 ? n : 1));
    for (jsize i = 0; i < n; i++) f[i] = (float) s[i] / 32768.0f;
    (*env)->ReleaseShortArrayElements(env, pcm, s, JNI_ABORT);
    *n_out = (int) n;
    return f;
}

// Texto JSON con comillas, barras y caracteres de control escapados
static void json_str(char **buf, size_t *len, size_t *cap, const char *s) {
    size_t need = *len + strlen(s) * 6 + 3;
    if (need > *cap) { *cap = need * 2; *buf = realloc(*buf, *cap); }
    char *o = *buf + *len;
    *o++ = '"';
    for (const unsigned char *p = (const unsigned char *) s; *p; p++) {
        unsigned char c = *p;
        if (c == '"' || c == '\\') { *o++ = '\\'; *o++ = (char) c; }
        else if (c == '\n') { *o++ = '\\'; *o++ = 'n'; }
        else if (c == '\r') { *o++ = '\\'; *o++ = 'r'; }
        else if (c == '\t') { *o++ = '\\'; *o++ = 't'; }
        else if (c < 0x20) { o += sprintf(o, "\\u%04x", c); }
        else *o++ = (char) c;
    }
    *o++ = '"';
    *len = (size_t) (o - *buf);
}
static void json_raw(char **buf, size_t *len, size_t *cap, const char *s) {
    size_t n = strlen(s);
    if (*len + n + 1 > *cap) { *cap = (*len + n + 1) * 2; *buf = realloc(*buf, *cap); }
    memcpy(*buf + *len, s, n); *len += n; (*buf)[*len] = 0;
}

JNIEXPORT jlong JNICALL
Java_co_rotulo_app_WhisperNative_nInit(JNIEnv *env, jclass cls, jstring path) {
    (void) cls;
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    struct whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = false;
    struct whisper_context *ctx = whisper_init_from_file_with_params(p, cp);
    (*env)->ReleaseStringUTFChars(env, path, p);
    return (jlong) (intptr_t) ctx;
}

JNIEXPORT void JNICALL
Java_co_rotulo_app_WhisperNative_nFree(JNIEnv *env, jclass cls, jlong ctx) {
    (void) env; (void) cls;
    if (ctx) whisper_free((struct whisper_context *) (intptr_t) ctx);
}

JNIEXPORT void JNICALL
Java_co_rotulo_app_WhisperNative_nCancel(JNIEnv *env, jclass cls) {
    (void) env; (void) cls;
    g_abort = true;
}

JNIEXPORT jstring JNICALL
Java_co_rotulo_app_WhisperNative_nSystemInfo(JNIEnv *env, jclass cls) {
    (void) cls;
    return (*env)->NewStringUTF(env, whisper_print_system_info());
}

JNIEXPORT jstring JNICALL
Java_co_rotulo_app_WhisperNative_nLangStr(JNIEnv *env, jclass cls, jint id) {
    (void) cls;
    const char *s = whisper_lang_str(id);
    return (*env)->NewStringUTF(env, s ? s : "");
}

// Probabilidad de cada idioma (índice = id de idioma de whisper)
JNIEXPORT jfloatArray JNICALL
Java_co_rotulo_app_WhisperNative_nDetect(JNIEnv *env, jclass cls, jlong ctxp, jshortArray pcm, jint threads) {
    (void) cls;
    struct whisper_context *ctx = (struct whisper_context *) (intptr_t) ctxp;
    int n = 0; float *f = to_float(env, pcm, &n);
    int nl = whisper_lang_max_id() + 1;
    float *probs = (float *) calloc((size_t) nl, sizeof(float));
    jfloatArray out = NULL;
    if (whisper_pcm_to_mel(ctx, f, n, threads) == 0 && whisper_lang_auto_detect(ctx, 0, threads, probs) >= 0) {
        out = (*env)->NewFloatArray(env, nl);
        (*env)->SetFloatArrayRegion(env, out, 0, nl, probs);
    }
    free(probs); free(f);
    return out;
}

// Transcribe (o traduce al inglés) un tramo de audio. Devuelve JSON:
// {"ok":true,"lang":"ja","segs":[{"t0":0.0,"t1":2.5,"text":"..."}]}  (tiempos en segundos dentro del tramo)
// Se devuelve como bytes UTF-8: whisper puede cortar un carácter japonés entre segmentos y NewStringUTF fallaría.
JNIEXPORT jbyteArray JNICALL
Java_co_rotulo_app_WhisperNative_nTranscribe(JNIEnv *env, jclass cls, jlong ctxp, jshortArray pcm, jstring jlang,
                                             jboolean translate, jstring jprompt, jint threads, jint beam) {
    (void) cls;
    struct whisper_context *ctx = (struct whisper_context *) (intptr_t) ctxp;
    int n = 0; float *f = to_float(env, pcm, &n);
    const char *lang = (*env)->GetStringUTFChars(env, jlang, NULL);
    const char *prompt = jprompt ? (*env)->GetStringUTFChars(env, jprompt, NULL) : NULL;

    struct whisper_full_params p = whisper_full_default_params(beam > 1 ? WHISPER_SAMPLING_BEAM_SEARCH : WHISPER_SAMPLING_GREEDY);
    p.n_threads = threads;
    p.translate = translate;
    p.language = (lang && *lang) ? lang : "auto";
    p.detect_language = false;
    p.no_context = true;            // el contexto previo se pasa explícitamente como initial_prompt
    p.initial_prompt = (prompt && *prompt) ? prompt : NULL;
    p.print_progress = false; p.print_realtime = false; p.print_timestamps = false; p.print_special = false;
    p.suppress_nst = true;          // no escribir «música», notas, etc.
    p.single_segment = false;
    if (beam > 1) p.beam_search.beam_size = beam;
    // Cuando el audio es difícil (música, gemidos, ruido) whisper repite la decodificación hasta 5 veces con
    // 5 muestras cada vez: en el registro esas partes tardaban 22-51 s en vez de 6-8 s. Se limita a 2 reintentos
    // con 2 muestras; en esas partes casi nunca hay diálogo útil.
    p.temperature_inc = 0.4f;
    p.greedy.best_of = 2;
    g_abort = false;
    p.abort_callback = abort_cb;
    p.abort_callback_user_data = NULL;

    int rc = whisper_full(ctx, p, f, n);
    size_t cap = 4096, len = 0; char *buf = malloc(cap); buf[0] = 0;
    if (rc != 0) {
        char tmp[96]; snprintf(tmp, sizeof tmp, "{\"ok\":false,\"error\":\"whisper_full %d%s\"}", rc, g_abort ? " (cancelado)" : "");
        json_raw(&buf, &len, &cap, tmp);
    } else {
        char tmp[96];
        json_raw(&buf, &len, &cap, "{\"ok\":true,\"lang\":");
        json_str(&buf, &len, &cap, whisper_lang_str(whisper_full_lang_id(ctx)) ? whisper_lang_str(whisper_full_lang_id(ctx)) : "");
        json_raw(&buf, &len, &cap, ",\"segs\":[");
        int ns = whisper_full_n_segments(ctx);
        for (int i = 0; i < ns; i++) {
            snprintf(tmp, sizeof tmp, "%s{\"t0\":%.2f,\"t1\":%.2f,\"text\":", i ? "," : "",
                     whisper_full_get_segment_t0(ctx, i) / 100.0, whisper_full_get_segment_t1(ctx, i) / 100.0);
            json_raw(&buf, &len, &cap, tmp);
            json_str(&buf, &len, &cap, whisper_full_get_segment_text(ctx, i));
            json_raw(&buf, &len, &cap, "}");
        }
        json_raw(&buf, &len, &cap, "]}");
    }
    buf[len] = 0;
    jbyteArray out = (*env)->NewByteArray(env, (jsize) len);
    (*env)->SetByteArrayRegion(env, out, 0, (jsize) len, (const jbyte *) buf);
    free(buf); free(f);
    (*env)->ReleaseStringUTFChars(env, jlang, lang);
    if (prompt) (*env)->ReleaseStringUTFChars(env, jprompt, prompt);
    return out;
}
