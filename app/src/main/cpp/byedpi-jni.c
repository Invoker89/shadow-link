#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>

#include "byedpi/autottl.h"
#include "byedpi/error.h"
#include "byedpi/dpi_log.h"
#include "byedpi/params.h"
#include "main.h"

extern int server_fd;
static pthread_mutex_t proxy_mutex = PTHREAD_MUTEX_INITIALIZER;
static int proxy_started;
static int proxy_running;
static char proxy_startup_note[512];

int __wrap_daemon(__attribute__((unused)) int nochdir, __attribute__((unused)) int noclose) {
    LOG(LOG_S, "daemon mode is not supported in the native worker");
    errno = EPERM;
    return -1;
}

JNIEXPORT void JNICALL
Java_io_github_romanvht_byedpi_core_ByeDpiProxy_jniSetLogPath(JNIEnv *env, __attribute__((unused)) jobject thiz, jstring path) {
    if (!path) {
        dpi_log_set_path(NULL);
        return;
    }
    const char *path_str = (*env)->GetStringUTFChars(env, path, NULL);
    if (path_str) {
        dpi_log_set_path(path_str);
        (*env)->ReleaseStringUTFChars(env, path, path_str);
    } else {
        dpi_log_set_path(NULL);
    }
}

JNIEXPORT void JNICALL
Java_io_github_romanvht_byedpi_core_ByeDpiProxy_jniSetStartupNote(JNIEnv *env, __attribute__((unused)) jobject thiz, jstring note) {
    if (!note) {
        proxy_startup_note[0] = '\0';
        return;
    }
    const char *note_str = (*env)->GetStringUTFChars(env, note, NULL);
    if (note_str) {
        size_t i = 0;
        for (; note_str[i] && i + 1u < sizeof(proxy_startup_note); i++) {
            char c = note_str[i];
            proxy_startup_note[i] = (c == '\n' || c == '\r' || c == '\t') ? ' ' : c;
        }
        proxy_startup_note[i] = '\0';
        (*env)->ReleaseStringUTFChars(env, note, note_str);
    } else {
        proxy_startup_note[0] = '\0';
    }
}

JNIEXPORT jint JNICALL
Java_io_github_romanvht_byedpi_core_ByeDpiProxy_jniStartProxy(JNIEnv *env, __attribute__((unused)) jobject thiz, jobjectArray args) {
    pthread_mutex_lock(&proxy_mutex);
    if (proxy_started) {
        pthread_mutex_unlock(&proxy_mutex);
        LOG(LOG_S, "proxy process already used");
        return -1;
    }
    proxy_started = 1;
    pthread_mutex_unlock(&proxy_mutex);

    int argc = (*env)->GetArrayLength(env, args);
    char **argv = calloc(argc + 1, sizeof(char *));
    int result = -1;
    if (!argv) {
        return result;
    }

    for (int i = 0; i < argc; i++) {
        jstring arg = (jstring) (*env)->GetObjectArrayElement(env, args, i);
        if (!arg) {
            goto cleanup;
        }

        const char *arg_str = (*env)->GetStringUTFChars(env, arg, NULL);
        if (arg_str) {
            argv[i] = strdup(arg_str);
            (*env)->ReleaseStringUTFChars(env, arg, arg_str);
        }
        (*env)->DeleteLocalRef(env, arg);
        if (!argv[i]) {
            goto cleanup;
        }
    }

    LOG(LOG_S, "starting proxy with %d args", argc);
    pthread_mutex_lock(&proxy_mutex);
    server_fd = -1;
    proxy_running = 1;
    pthread_mutex_unlock(&proxy_mutex);

    dpi_log_open();
    dpi_log_write("START engine=%s args=%d", CIADPI_VERSION, argc);
    if (proxy_startup_note[0]) {
        dpi_log_write("NET %s", proxy_startup_note);
        proxy_startup_note[0] = '\0';
    }
    result = main(argc, argv);
    dpi_log_write("STOP engine return=%d", result);
    dpi_log_close();

    pthread_mutex_lock(&proxy_mutex);
    proxy_running = 0;
    pthread_mutex_unlock(&proxy_mutex);
    LOG(LOG_S, "proxy return code %d", result);

cleanup:
    for (int i = 0; i < argc; i++) free(argv[i]);
    free(argv);
    return result;
}

JNIEXPORT jint JNICALL
Java_io_github_romanvht_byedpi_core_ByeDpiProxy_jniStopProxy(__attribute__((unused)) JNIEnv *env, __attribute__((unused)) jobject thiz) {
    LOG(LOG_S, "send shutdown to proxy");
    pthread_mutex_lock(&proxy_mutex);
    int result = proxy_running && server_fd >= 0 ? shutdown(server_fd, SHUT_RDWR) : -1;
    pthread_mutex_unlock(&proxy_mutex);
    return result;
}

struct json_buf {
    char *data;
    size_t len;
    size_t cap;
    int err;
};

static int jb_reserve(struct json_buf *jb, size_t extra) {
    if (jb->err) {
        return -1;
    }
    if (jb->len + extra + 1u <= jb->cap) {
        return 0;
    }
    size_t new_cap = jb->cap ? jb->cap * 2u : 512u;
    while (new_cap < jb->len + extra + 1u) {
        if (new_cap > (size_t)1024u * 1024u) {
            jb->err = 1;
            return -1;
        }
        new_cap *= 2u;
    }
    char *p = realloc(jb->data, new_cap);
    if (!p) {
        jb->err = 1;
        return -1;
    }
    jb->data = p;
    jb->cap = new_cap;
    return 0;
}

static void jb_append_raw(struct json_buf *jb, const char *s, size_t n) {
    if (jb_reserve(jb, n) < 0) {
        return;
    }
    memcpy(jb->data + jb->len, s, n);
    jb->len += n;
    jb->data[jb->len] = '\0';
}

static void jb_appendf(struct json_buf *jb, const char *fmt, ...) {
    if (jb->err) {
        return;
    }
    va_list ap, ap2;
    va_start(ap, fmt);
    va_copy(ap2, ap);
    int needed = vsnprintf(NULL, 0, fmt, ap);
    va_end(ap);
    if (needed < 0) {
        va_end(ap2);
        jb->err = 1;
        return;
    }
    if (jb_reserve(jb, (size_t)needed) < 0) {
        va_end(ap2);
        return;
    }
    vsnprintf(jb->data + jb->len, jb->cap - jb->len, fmt, ap2);
    va_end(ap2);
    jb->len += (size_t)needed;
}

static void jb_append_json_str(struct json_buf *jb, const char *s) {
    jb_append_raw(jb, "\"", 1u);
    if (s) {
        for (const unsigned char *p = (const unsigned char *)s; *p; p++) {
            unsigned char c = *p;
            switch (c) {
                case '"':  jb_append_raw(jb, "\\\"", 2u); break;
                case '\\': jb_append_raw(jb, "\\\\", 2u); break;
                case '\b': jb_append_raw(jb, "\\b", 2u);  break;
                case '\f': jb_append_raw(jb, "\\f", 2u);  break;
                case '\n': jb_append_raw(jb, "\\n", 2u);  break;
                case '\r': jb_append_raw(jb, "\\r", 2u);  break;
                case '\t': jb_append_raw(jb, "\\t", 2u);  break;
                default:
                    if (c < 0x20u) {
                        jb_appendf(jb, "\\u%04x", (unsigned int)c);
                    } else {
                        char ch = (char)c;
                        jb_append_raw(jb, &ch, 1u);
                    }
                    break;
            }
        }
    }
    jb_append_raw(jb, "\"", 1u);
}

JNIEXPORT jstring JNICALL
Java_io_github_romanvht_byedpi_core_ByeDpiProxy_jniGetStats(JNIEnv *env, __attribute__((unused)) jobject thiz) {
    static const char stopped_json[] =
        "{\"running\":false,\"version\":\"" CIADPI_VERSION "\","
        "\"totalTcp\":0,\"totalUdp\":0,\"ipCacheCount\":0,"
        "\"hostCacheCount\":0,\"hostCacheHits\":0,"
        "\"autoTtlCount\":0,\"autoTtlHits\":0,\"groups\":[]}";

    pthread_mutex_lock(&proxy_mutex);
    int running = proxy_running;
    pthread_mutex_unlock(&proxy_mutex);

    if (!running) {
        return (*env)->NewStringUTF(env, stopped_json);
    }

    struct json_buf jb = { 0 };

    params_lock();
    if (!params.ready) {
        params_unlock();
        static const char starting_json[] =
            "{\"running\":true,\"version\":\"" CIADPI_VERSION "\","
            "\"totalTcp\":0,\"totalUdp\":0,\"ipCacheCount\":0,"
            "\"hostCacheCount\":0,\"hostCacheHits\":0,"
            "\"autoTtlCount\":0,\"autoTtlHits\":0,\"groups\":[]}";
        return (*env)->NewStringUTF(env, starting_json);
    }

    unsigned long long total_tcp = (unsigned long long)__atomic_load_n(&params.stats.total_tcp, __ATOMIC_RELAXED);
    unsigned long long total_udp = (unsigned long long)__atomic_load_n(&params.stats.total_udp, __ATOMIC_RELAXED);
    unsigned long long ip_cache_cnt = params.mempool
        ? (unsigned long long)__atomic_load_n(&params.mempool->count, __ATOMIC_RELAXED) : 0ULL;
    unsigned long long host_cache_cnt = (unsigned long long)host_cache_count();
    unsigned long long host_cache_hits = (unsigned long long)__atomic_load_n(&params.stats.host_cache_hits, __ATOMIC_RELAXED);
    unsigned long long auto_ttl_cnt = (unsigned long long)autottl_cache_count();
    unsigned long long auto_ttl_hits = (unsigned long long)__atomic_load_n(&params.stats.auto_ttl_hits, __ATOMIC_RELAXED);

    jb_appendf(&jb,
        "{\"running\":true,\"version\":\"" CIADPI_VERSION "\","
        "\"totalTcp\":%llu,\"totalUdp\":%llu,"
        "\"ipCacheCount\":%llu,\"hostCacheCount\":%llu,"
        "\"hostCacheHits\":%llu,\"autoTtlCount\":%llu,"
        "\"autoTtlHits\":%llu,\"groups\":[",
        total_tcp, total_udp, ip_cache_cnt, host_cache_cnt,
        host_cache_hits, auto_ttl_cnt, auto_ttl_hits);

    int first = 1;
    int guard = 0;
    for (struct desync_params *dp = params.dp; dp && guard < 128; dp = dp->next, guard++) {
        if (!first) {
            jb_append_raw(&jb, ",", 1u);
        }
        first = 0;
        int dp_calls = __atomic_load_n(&dp->calls, __ATOMIC_RELAXED);
        int dp_fails = __atomic_load_n(&dp->fail_count, __ATOMIC_RELAXED);
        int dp_pri = __atomic_load_n(&dp->pri, __ATOMIC_RELAXED);
        jb_appendf(&jb, "{\"id\":%d,\"calls\":%d,\"fails\":%d,\"pri\":%d,\"comment\":",
            dp->id, dp_calls, dp_fails, dp_pri);
        jb_append_json_str(&jb, dp->str ? dp->str : "");
        jb_append_raw(&jb, "}", 1u);
    }
    jb_append_raw(&jb, "]}", 2u);
    params_unlock();

    jstring result;
    if (jb.err || !jb.data) {
        result = (*env)->NewStringUTF(env, stopped_json);
    } else {
        result = (*env)->NewStringUTF(env, jb.data);
    }
    free(jb.data);
    return result;
}
