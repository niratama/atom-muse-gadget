/* sanoTTS-jp JNI shim for Atom Gadget (record 54, spike).
 *
 * Replaces the ESP32-only pieces of the Arduino library
 * (saan_model.c / saan_model_rodata.c / saan_dict.c, which
 * mmap flash partitions) with plain file mmap: Kotlin
 * extracts the int8 weights + kanji dictionary from assets
 * to filesDir and passes the paths here. The C99 core,
 * G2P and vendored Open JTalk are compiled unmodified
 * (app/sanotts/, fetched by app/fetch-sanotts.sh).
 *
 * Threading (record 83 #1): the core keeps state in
 * statics (arena, ids, stream, g_err), so every entry
 * point here serializes on g_lock. Kotlin also runs
 * utterances on a single-thread executor with generation
 * tokens; this mutex is the defensive second line, so a
 * stray concurrent call waits instead of corrupting the
 * statics. The sink callback runs under g_lock and must
 * not re-enter these entry points (it only writes PCM).
 *
 * Text arrives as standard UTF-8 bytes (record 83 #3),
 * not a jstring: GetStringUTFChars yields JNI Modified
 * UTF-8, whose CESU-8 surrogate pairs for emoji /
 * extension kanji the core rejects as invalid UTF-8.
 * Every JNI allocation/lookup is NULL- and exception-
 * checked before the next JNI call (CheckJNI aborts on
 * a pending exception).
 */
#include <jni.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include "core/saanotts.h"
#include "core/saanotts_stream.h"
#include "core/g2p.h"
#include "core/saan_pcm.h"
#include "core/jdict.h"
#include "core/saan_kanji.h"

/* Open JTalk heap: the Arduino build force-includes
 * oj_heap_psram.h into the vendored sources, renaming
 * calloc/malloc/strdup/free to saan_oj_* (PSRAM placement
 * on ESP32). On Android plain malloc is fine. */
void *saan_oj_calloc(size_t n, size_t s) { return calloc(n, s); }
void *saan_oj_malloc(size_t n) { return malloc(n); }
char *saan_oj_strdup(const char *s) { return strdup(s); }
void saan_oj_free(void *p) { free(p); }

#define ARENA_BYTES (136 * 1024)
#define MAX_IDS 350
#define MAX_INPUT_BYTES 512
#define IDS_CAP (2 * MAX_INPUT_BYTES + 3)
#define LENGTH_SCALE 1.2187f /* SAAN_S_V, upstream default */

static __attribute__((aligned(16))) uint8_t g_arena[ARENA_BYTES];
static int32_t g_ids[IDS_CAP];
static int16_t g_i16[SAAN_CHUNK * SAAN_HOP];

static saan_weights g_w;
static jdict_t g_dict;
static int g_ready = 0;
static int g_kanji_ready = 0;
static char g_err[256] = "";
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;

/* Clear a pending JNI exception, if any; returns 1 when
 * there was one. Call after any JNI function that can
 * fail before making another JNI call. */
static int jni_clear_exception(JNIEnv *env) {
    if (!(*env)->ExceptionCheck(env)) return 0;
    (*env)->ExceptionClear(env);
    return 1;
}

static void *map_file(const char *path, size_t *len) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return NULL;
    struct stat st;
    if (fstat(fd, &st) != 0 || st.st_size <= 0) { close(fd); return NULL; }
    void *m = mmap(NULL, (size_t)st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (m == MAP_FAILED) return NULL;
    *len = (size_t)st.st_size;
    return m;
}

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

/* Returns 0 on failure, 1 = kana only, 2 = kanji ready.
 * On success the mappings stay for the process lifetime
 * (g_w / g_dict point into them); every failure or
 * degrade path munmaps what it will not use (record 83
 * #13-3), so a retry starts clean instead of leaking
 * the 13.7MB dictionary mapping per attempt. */
JNIEXPORT jint JNICALL
Java_jp_poi_atomgadget_SanottsNative_nativeInit(
        JNIEnv *env, jobject thiz, jstring model_path, jstring dict_path) {
    (void)thiz;
    pthread_mutex_lock(&g_lock);
    jint ret = 0;
    void *model = NULL;
    void *dict = NULL;
    size_t mn = 0, dn = 0;
    if (g_ready) {
        ret = g_kanji_ready ? 2 : 1;
        goto done;
    }
    g_kanji_ready = 0;
    if (!model_path || !dict_path) {
        snprintf(g_err, sizeof(g_err), "null path");
        goto done;
    }
    const char *mp = (*env)->GetStringUTFChars(env, model_path, NULL);
    if (!mp) {
        jni_clear_exception(env);
        snprintf(g_err, sizeof(g_err), "model path unavailable");
        goto done;
    }
    model = map_file(mp, &mn);
    (*env)->ReleaseStringUTFChars(env, model_path, mp);
    const char *dp = (*env)->GetStringUTFChars(env, dict_path, NULL);
    if (!dp) {
        jni_clear_exception(env);
        snprintf(g_err, sizeof(g_err), "dict path unavailable");
        goto done;
    }
    dict = map_file(dp, &dn);
    (*env)->ReleaseStringUTFChars(env, dict_path, dp);
    if (!model) {
        snprintf(g_err, sizeof(g_err), "model mmap failed");
        goto done;
    }
    saan_status s = saan_weights_open(&g_w, model, mn);
    if (s != SAAN_OK) {
        snprintf(g_err, sizeof(g_err), "weights_open: %s", saan_strerror(s));
        goto done;
    }
    /* Dictionary failure degrades to kana-only (upstream D-063). */
    g_kanji_ready = dict && jdict_open(&g_dict, dict, dn) == 0 &&
                    saan_kanji_init() != 0;
    if (!g_kanji_ready && dict) {
        /* g_dict may point into dict after a partial open,
         * but g_kanji_ready = 0 means it is never read. */
        munmap(dict, dn);
        dict = NULL;
    }
    /* Success: model (and dict when kanji-ready) are kept. */
    model = NULL;
    dict = NULL;
    g_ready = 1;
    ret = g_kanji_ready ? 2 : 1;
done:
    if (model) munmap(model, mn);
    if (dict) munmap(dict, dn);
    pthread_mutex_unlock(&g_lock);
    return ret;
}

static int to_ids(const char *text, size_t nbytes, int32_t *n_ids) {
    *n_ids = 0;
    if (nbytes == 0 || nbytes > MAX_INPUT_BYTES) {
        snprintf(g_err, sizeof(g_err), "input bytes %zu out of range", nbytes);
        return 0;
    }
    saan_g2p_status why = SAAN_G2P_OK;
    int32_t err_byte = -1;
    saan_g2p_route route = saan_g2p_classify(text, nbytes, &why, &err_byte);
    if (route == SAAN_G2P_ROUTE_KANA) {
        saan_g2p_info gi;
        saan_g2p_status gs = saan_g2p(text, nbytes, g_ids, IDS_CAP, n_ids, &gi);
        if (gs != SAAN_G2P_OK) {
            snprintf(g_err, sizeof(g_err), "g2p: %s", saan_g2p_strerror(gs));
            return 0;
        }
        return 1;
    }
    if (route == SAAN_G2P_ROUTE_DICT) {
        if (!g_kanji_ready) {
            snprintf(g_err, sizeof(g_err), "dictionary not open");
            return 0;
        }
        int n_tok = 0;
        saan_kanji_status ks = saan_kanji_to_ids(
            &g_dict, text, nbytes, g_arena, ARENA_BYTES,
            g_ids, IDS_CAP, n_ids, &n_tok);
        if (ks != SAAN_KANJI_OK) {
            snprintf(g_err, sizeof(g_err), "kanji status %d", (int)ks);
            return 0;
        }
        return 1;
    }
    snprintf(g_err, sizeof(g_err), "rejected input (why=%d at %d)",
             (int)why, (int)err_byte);
    return 0;
}

/* Synthesize one segment (<=350 ids / <=44 morphemes; Kotlin
 * splits sentences). [text] is standard UTF-8 bytes. PCM
 * chunks go to sink.onPcm(ShortArray) which returns false
 * to stop. Returns LongArray: [status(1 ok, 0 fail,
 * -1 stopped), synthMs, samples, firstChunkMs], or NULL
 * only when even that array could not be allocated.
 * synthMs excludes callback (playback) time. */
JNIEXPORT jlongArray JNICALL
Java_jp_poi_atomgadget_SanottsNative_nativeSynth(
        JNIEnv *env, jobject thiz, jbyteArray text, jobject sink) {
    (void)thiz;
    pthread_mutex_lock(&g_lock);
    jlong out[4] = {0, 0, 0, -1};
    jlongArray result = (*env)->NewLongArray(env, 4);
    if (!result) {
        jni_clear_exception(env);
        snprintf(g_err, sizeof(g_err), "result array allocation failed");
        pthread_mutex_unlock(&g_lock);
        return NULL;
    }
    int64_t t0 = now_ms();
    jbyte *utf = NULL;
    jclass sink_cls = NULL;
    if (!g_ready) {
        snprintf(g_err, sizeof(g_err), "not initialized");
        goto done;
    }
    if (!text || !sink) {
        snprintf(g_err, sizeof(g_err), "null text or sink");
        goto done;
    }
    jsize nbytes = (*env)->GetArrayLength(env, text);
    if (jni_clear_exception(env) || nbytes < 0) {
        snprintf(g_err, sizeof(g_err), "text length unavailable");
        goto done;
    }
    utf = (*env)->GetByteArrayElements(env, text, NULL);
    if (!utf) {
        jni_clear_exception(env);
        snprintf(g_err, sizeof(g_err), "text bytes unavailable");
        goto done;
    }
    int32_t n_ids = 0;
    int ok = to_ids((const char *)utf, (size_t)nbytes, &n_ids);
    (*env)->ReleaseByteArrayElements(env, text, utf, JNI_ABORT);
    utf = NULL;
    if (!ok) {
        out[1] = now_ms() - t0;
        goto done;
    }
    if (n_ids > MAX_IDS) {
        snprintf(g_err, sizeof(g_err), "too long: %d ids", n_ids);
        out[1] = now_ms() - t0;
        goto done;
    }

    sink_cls = (*env)->GetObjectClass(env, sink);
    if (!sink_cls) {
        jni_clear_exception(env);
        snprintf(g_err, sizeof(g_err), "sink class unavailable");
        goto done;
    }
    jmethodID on_pcm = (*env)->GetMethodID(env, sink_cls, "onPcm", "([S)Z");
    if (!on_pcm) jni_clear_exception(env);
    (*env)->DeleteLocalRef(env, sink_cls);
    sink_cls = NULL;
    if (!on_pcm) {
        snprintf(g_err, sizeof(g_err), "sink.onPcm not found");
        goto done;
    }

    saan_pcm_reset();
    saan_arena arena;
    saan_arena_init(&arena, g_arena, ARENA_BYTES);
    static saan_stream stream;
    if (saan_stream_init(&stream, &g_w, &arena, g_ids, n_ids,
                         LENGTH_SCALE) != SAAN_OK ||
        arena.used != saan_stream_arena_used(n_ids)) {
        snprintf(g_err, sizeof(g_err), "stream_init failed");
        out[1] = now_ms() - t0;
        goto done;
    }

    int64_t synth_ms = now_ms() - t0;
    int64_t samples = 0;
    int status = 1;
    for (;;) {
        int64_t p0 = now_ms();
        int32_t n = 0;
        const float *chunk = NULL;
        saan_status ps = saan_stream_pull_ptr(&stream, &chunk, &n);
        synth_ms += now_ms() - p0;
        if (ps != SAAN_OK) {
            snprintf(g_err, sizeof(g_err), "pull: %s", saan_strerror(ps));
            status = 0;
            break;
        }
        if (n <= 0) break;
        if (out[3] < 0) out[3] = synth_ms;
        size_t ns = (size_t)n * SAAN_HOP;
        for (size_t i = 0; i < ns; i++) g_i16[i] = saan_f32_to_i16(chunk[i]);
        samples += (int64_t)ns;
        jshortArray arr = (*env)->NewShortArray(env, (jsize)ns);
        if (!arr) {
            jni_clear_exception(env);
            snprintf(g_err, sizeof(g_err), "pcm array allocation failed");
            status = 0;
            break;
        }
        (*env)->SetShortArrayRegion(env, arr, 0, (jsize)ns, g_i16);
        if (jni_clear_exception(env)) {
            (*env)->DeleteLocalRef(env, arr);
            snprintf(g_err, sizeof(g_err), "pcm array write failed");
            status = 0;
            break;
        }
        jboolean cont = (*env)->CallBooleanMethod(env, sink, on_pcm, arr);
        int threw = jni_clear_exception(env);
        (*env)->DeleteLocalRef(env, arr);
        if (threw) {
            snprintf(g_err, sizeof(g_err), "sink.onPcm threw");
            status = 0;
            break;
        }
        if (!cont) { status = -1; break; }
    }
    out[0] = status;
    out[1] = synth_ms;
    out[2] = samples;
done:
    if (utf) (*env)->ReleaseByteArrayElements(env, text, utf, JNI_ABORT);
    if (sink_cls) (*env)->DeleteLocalRef(env, sink_cls);
    (*env)->SetLongArrayRegion(env, result, 0, 4, out);
    if (jni_clear_exception(env)) {
        /* Region is in bounds by construction; if the VM
         * still refused, report failure as NULL rather
         * than hand back an unwritten array. */
        (*env)->DeleteLocalRef(env, result);
        result = NULL;
    }
    pthread_mutex_unlock(&g_lock);
    return result;
}

JNIEXPORT jstring JNICALL
Java_jp_poi_atomgadget_SanottsNative_nativeLastError(
        JNIEnv *env, jobject thiz) {
    (void)thiz;
    pthread_mutex_lock(&g_lock);
    /* g_err is standard UTF-8, but only ever holds ASCII
     * plus BMP Japanese from saan_strerror, which is
     * identical in Modified UTF-8. */
    jstring s = (*env)->NewStringUTF(env, g_err);
    if (!s) jni_clear_exception(env);
    pthread_mutex_unlock(&g_lock);
    return s;
}
