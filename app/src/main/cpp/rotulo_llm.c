// Puente JNI entre Rótulo y llama.cpp: un modelo de lenguaje pequeño (Qwen 2.5) que traduce los subtítulos
// con el contexto del diálogo. Las llamadas llegan desde un único hilo de Kotlin.
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <stdbool.h>
#include <stdio.h>
#include "llama.h"

// prev/n_prev: texto (en tokens) que ya está procesado en la memoria del modelo. Las instrucciones son iguales en cada
// bloque de subtítulos, así que se reutilizan en vez de volver a leerlas.
typedef struct { struct llama_model *model; struct llama_context *ctx; int n_ctx; llama_token *prev; int n_prev; } rl_t;

static volatile bool g_llm_abort = false;
static bool llm_abort_cb(void *ud) { (void) ud; return g_llm_abort; }
static int g_backend = 0;

static void batch_set(struct llama_batch_ext *b, const llama_token *t, int n, llama_pos p0) {
    llama_batch_ext_clear(b);
    for (int i = 0; i < n; i++) {
        int32_t idx = llama_batch_ext_add_token(b, 0, t[i]);
        llama_pos pos = p0 + i;
        llama_batch_ext_set_pos(b, idx, &pos);
    }
    llama_batch_ext_set_output_logits(b, n - 1, true);
}

JNIEXPORT jlong JNICALL
Java_co_rotulo_app_LlmNative_nInit(JNIEnv *env, jclass cls, jstring path, jint n_ctx, jint threads) {
    (void) cls;
    if (!g_backend) { llama_backend_init(); g_backend = 1; }
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    struct llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    struct llama_model *m = llama_model_load_from_file(p, mp);
    (*env)->ReleaseStringUTFChars(env, path, p);
    if (!m) return 0;
    struct llama_context_params cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) n_ctx; cp.n_batch = (uint32_t) n_ctx; cp.n_ubatch = 512;
    cp.n_threads = threads; cp.n_threads_batch = threads;
    cp.abort_callback = llm_abort_cb; cp.abort_callback_data = NULL;
    struct llama_context *c = llama_init_from_model(m, cp);
    if (!c) { llama_model_free(m); return 0; }
    rl_t *r = (rl_t *) calloc(1, sizeof(rl_t));
    r->model = m; r->ctx = c; r->n_ctx = n_ctx;
    return (jlong) (intptr_t) r;
}

JNIEXPORT void JNICALL
Java_co_rotulo_app_LlmNative_nFree(JNIEnv *env, jclass cls, jlong h) {
    (void) env; (void) cls;
    rl_t *r = (rl_t *) (intptr_t) h;
    if (!r) return;
    free(r->prev);
    if (r->ctx) llama_free(r->ctx);
    if (r->model) llama_model_free(r->model);
    free(r);
}

// Busca en el vocabulario del modelo la marca de control que contiene `name` (p. ej. «hy_User»); -1 si no está.
// Se busca en vez de escribirla a mano porque lleva caracteres raros y un error ahí arruinaría la traducción sin avisar.
static llama_token find_ctrl(const struct llama_vocab *v, const char *name) {
    int n = llama_vocab_n_tokens(v);
    for (int i = n - 1; i >= 0; i--) {
        const char *t = llama_vocab_get_text(v, i);
        if (t && t[0] == '<' && strlen(t) < 40 && strstr(t, name)) return i;
    }
    return -1;
}

JNIEXPORT void JNICALL
Java_co_rotulo_app_LlmNative_nCancel(JNIEnv *env, jclass cls) { (void) env; (void) cls; g_llm_abort = true; }

// Genera la respuesta a un prompt ya armado (formato ChatML de Qwen, o byte 1 + texto para Hy-MT2). Devuelve UTF-8; prefijo "ERR:" si falla.
JNIEXPORT jbyteArray JNICALL
Java_co_rotulo_app_LlmNative_nGenerate(JNIEnv *env, jclass cls, jlong h, jbyteArray jprompt, jint max_tokens, jfloat temp) {
    (void) cls;
    rl_t *r = (rl_t *) (intptr_t) h;
    g_llm_abort = false;
    const char *err = NULL; char errbuf[96];
    size_t cap = 4096, len = 0; char *out = (char *) malloc(cap); out[0] = 0;

    jsize plen = (*env)->GetArrayLength(env, jprompt);
    char *prompt = (char *) malloc((size_t) plen + 1);
    (*env)->GetByteArrayRegion(env, jprompt, 0, plen, (jbyte *) prompt);
    prompt[plen] = 0;

    const struct llama_vocab *vocab = llama_model_get_vocab(r->model);
    // Un pedido que empieza con el byte 1 es para el traductor Hy-MT2: aquí se arma su formato de conversación
    bool hy = plen > 0 && prompt[0] == 1;
    const char *ptxt = hy ? prompt + 1 : prompt; int ptl = hy ? plen - 1 : plen;
    llama_token head[2]; int n_head = 0; llama_token tail = -1;
    if (hy) {
        llama_token u = find_ctrl(vocab, "hy_User"), bos = llama_vocab_bos(vocab);
        tail = find_ctrl(vocab, "hy_Assistant");
        if (bos >= 0) head[n_head++] = bos;
        if (u >= 0) head[n_head++] = u;
        if (u < 0 || tail < 0) {                    // otras marcas: se usa la plantilla que trae el propio modelo
            hy = false; n_head = -1;
            const char *tm = llama_model_chat_template(r->model, NULL);
            struct llama_chat_message msg = { "user", prompt + 1 };
            int fcap = plen * 2 + 512; char *f = (char *) malloc((size_t) fcap + 1);
            int fl = tm ? llama_chat_apply_template(tm, &msg, 1, true, f, fcap) : -1;
            if (fl > 0 && fl <= fcap && strstr(tm, "hy_")) { f[fl] = 0; free(prompt); prompt = f; plen = fl; ptxt = prompt; ptl = fl; n_head = 0; }
            else free(f);
        }
    }
    int n_prompt = n_head < 0 ? 0 : -llama_tokenize(vocab, ptxt, ptl, NULL, 0, !hy, !hy);
    llama_token *toks = NULL;
    struct llama_sampler *smpl = NULL;
    struct llama_batch_ext *batch = NULL;
    if (n_prompt <= 0) { err = n_head < 0 ? "el modelo no es el traductor esperado" : "tokenizar"; goto done; }
    const int n_body = n_prompt; if (hy) n_prompt += n_head + 1;
    if (n_prompt + max_tokens > r->n_ctx) { snprintf(errbuf, sizeof errbuf, "texto muy largo (%d tokens)", n_prompt); err = errbuf; goto done; }
    toks = (llama_token *) malloc(sizeof(llama_token) * (size_t) n_prompt);
    if (hy) { memcpy(toks, head, sizeof(llama_token) * (size_t) n_head); toks[n_prompt - 1] = tail; }
    llama_tokenize(vocab, ptxt, ptl, toks + (hy ? n_head : 0), n_body, !hy, !hy);

    int n_keep = 0;
    while (n_keep < r->n_prev && n_keep < n_prompt - 1 && r->prev[n_keep] == toks[n_keep]) n_keep++;
    r->n_prev = 0;                                   // si algo falla a mitad de camino, la próxima vez se empieza de cero
    if (n_keep < 16 || !llama_memory_seq_rm(llama_get_memory(r->ctx), 0, n_keep, -1)) {
        llama_memory_clear(llama_get_memory(r->ctx), true); n_keep = 0;
    }
    smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    // Primero top-k (las penalizaciones sobre todo el vocabulario de Qwen, 152 mil palabras, serían lentas)
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, 1.08f, 0.0f, 0.0f));
    if (temp <= 0.0f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.9f, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temp));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(1234));
    }
    batch = llama_batch_ext_init(r->ctx);
    batch_set(batch, toks + n_keep, n_prompt - n_keep, n_keep);
    int n_pos = n_keep, n_cur = n_prompt - n_keep;
    for (int i = 0; i < max_tokens; i++) {
        int rc = llama_process(r->ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
        if (rc != 0) { snprintf(errbuf, sizeof errbuf, "decode %d%s", rc, g_llm_abort ? " (cancelado)" : ""); err = errbuf; goto done; }
        if (i == 0) { free(r->prev); r->prev = toks; r->n_prev = n_prompt; toks = NULL; }
        n_pos += n_cur;
        llama_token t = llama_sampler_sample(smpl, r->ctx, -1);
        if (llama_vocab_is_eog(vocab, t) || llama_vocab_is_control(vocab, t)) break;
        const char *tt = llama_vocab_get_text(vocab, t);
        if (tt && tt[0] == '<' && strstr(tt, "hy_")) break;      // fin del turno en Hy-MT2
        char piece[256];
        int n = llama_token_to_piece(vocab, t, piece, sizeof piece, 0, false);
        if (n > 0) {
            if (len + (size_t) n + 1 > cap) { cap = (len + (size_t) n + 1) * 2; out = (char *) realloc(out, cap); }
            memcpy(out + len, piece, (size_t) n); len += (size_t) n; out[len] = 0;
        }
        batch_set(batch, &t, 1, n_pos);
        n_cur = 1;
    }
done:;
    jbyteArray res;
    if (err) {
        char e[160]; snprintf(e, sizeof e, "ERR:%s", err);
        res = (*env)->NewByteArray(env, (jsize) strlen(e));
        (*env)->SetByteArrayRegion(env, res, 0, (jsize) strlen(e), (const jbyte *) e);
    } else {
        res = (*env)->NewByteArray(env, (jsize) len);
        (*env)->SetByteArrayRegion(env, res, 0, (jsize) len, (const jbyte *) out);
    }
    if (batch) llama_batch_ext_free(batch);
    if (smpl) llama_sampler_free(smpl);
    free(toks); free(prompt); free(out);
    return res;
}
