#include "dpi_log.h"

#include <ctype.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <time.h>
#include <errno.h>

#ifdef _WIN32
    #include <winsock2.h>
    #include <ws2tcpip.h>
#else
    #include <arpa/inet.h>
    #include <netinet/in.h>
    #include <sys/socket.h>
    #include <unistd.h>
    #include <pthread.h>
#endif

#include "conev.h"

#define DPI_LOG_PATH_MAX 1024
#define DPI_LOG_MAX_BYTES (1024u * 1024u)
#define DPI_STALL_LEVELS 3

static char g_log_path[DPI_LOG_PATH_MAX];
static FILE *g_log = NULL;
static int g_next_conn_id = 0;

#ifndef _WIN32
static pthread_mutex_t g_log_mutex = PTHREAD_MUTEX_INITIALIZER;
#define DPI_LOG_LOCK() pthread_mutex_lock(&g_log_mutex)
#define DPI_LOG_UNLOCK() pthread_mutex_unlock(&g_log_mutex)
#else
#define DPI_LOG_LOCK() ((void)0)
#define DPI_LOG_UNLOCK() ((void)0)
#endif

static const uint64_t g_stall_ms[DPI_STALL_LEVELS] = { 5000, 15000, 45000 };
static const uint64_t g_flow_thresholds[] = {
    16u * 1024u, 64u * 1024u, 256u * 1024u,
    1024u * 1024u, 4u * 1024u * 1024u, 16u * 1024u * 1024u,
    64u * 1024u * 1024u, 256u * 1024u * 1024u
};
#define DPI_FLOW_THRESHOLDS (sizeof(g_flow_thresholds) / sizeof(g_flow_thresholds[0]))

static const char *conn_last_side(const struct dpi_conn *c)
{
    if (!c->last_tx_ms && !c->last_rx_ms) {
        return "none";
    }
    if (c->last_rx_ms >= c->last_tx_ms) {
        return "rx";
    }
    return "tx";
}

static uint64_t conn_last_activity(const struct dpi_conn *c)
{
    uint64_t last = c->last_tx_ms > c->last_rx_ms ? c->last_tx_ms : c->last_rx_ms;
    return last ? last : c->start_ms;
}

static void fmt_bytes(char *buf, size_t sz, uint64_t bytes)
{
    if (bytes < 1024ULL) {
        snprintf(buf, sz, "%lluB", (unsigned long long)bytes);
    } else if (bytes < 1024ULL * 1024ULL) {
        snprintf(buf, sz, "%.1fKB", (double)bytes / 1024.0);
    } else if (bytes < 1024ULL * 1024ULL * 1024ULL) {
        snprintf(buf, sz, "%.2fMB", (double)bytes / (1024.0 * 1024.0));
    } else {
        snprintf(buf, sz, "%.2fGB", (double)bytes / (1024.0 * 1024.0 * 1024.0));
    }
}

static void fmt_rate(char *buf, size_t sz, uint64_t bytes, uint64_t ms)
{
    if (!ms) {
        ms = 1;
    }
    double kbps = ((double)bytes / 1024.0) / ((double)ms / 1000.0);
    snprintf(buf, sz, "%.1fKB/s", kbps);
}

static void fmt_dst(const struct dpi_conn *c, char *buf, size_t sz)
{
    if (!buf || !sz) {
        return;
    }
    buf[0] = '\0';
    if (!c || !c->have_dst) {
        snprintf(buf, sz, "-");
        return;
    }
    char ip[INET6_ADDRSTRLEN];
    ip[0] = '\0';
    unsigned port = 0;
    if (c->dst.sa.sa_family == AF_INET) {
        if (!inet_ntop(AF_INET, &c->dst.in.sin_addr, ip, sizeof(ip))) {
            snprintf(ip, sizeof(ip), "?");
        }
        port = ntohs(c->dst.in.sin_port);
        snprintf(buf, sz, "%s:%u", ip, port);
    } else if (c->dst.sa.sa_family == AF_INET6) {
        if (!inet_ntop(AF_INET6, &c->dst.in6.sin6_addr, ip, sizeof(ip))) {
            snprintf(ip, sizeof(ip), "?");
        }
        port = ntohs(c->dst.in6.sin6_port);
        snprintf(buf, sz, "[%s]:%u", ip, port);
    } else {
        snprintf(buf, sz, "-");
    }
}

static const char *conn_host(const struct dpi_conn *c)
{
    if (!c || c->host_len <= 0 || !c->host[0]) {
        return "-";
    }
    return c->host;
}

void dpi_log_set_path(const char *path)
{
    if (!path || !*path) {
        g_log_path[0] = '\0';
        return;
    }
    snprintf(g_log_path, sizeof(g_log_path), "%s", path);
}

void dpi_log_open(void)
{
    DPI_LOG_LOCK();
    if (g_log) {
        DPI_LOG_UNLOCK();
        return;
    }
    if (!g_log_path[0]) {
        DPI_LOG_UNLOCK();
        return;
    }

    struct stat st;
    if (stat(g_log_path, &st) == 0 && st.st_size > (off_t)DPI_LOG_MAX_BYTES) {
        char prev[DPI_LOG_PATH_MAX + 8];
        snprintf(prev, sizeof(prev), "%s.1", g_log_path);
        remove(prev);
        rename(g_log_path, prev);
    }

    g_log = fopen(g_log_path, "a");
    if (g_log) {
        struct timeval tv;
        struct tm tm;
        gettimeofday(&tv, NULL);
        #ifdef _WIN32
        struct tm *tmp = localtime(&tv.tv_sec);
        if (tmp) {
            tm = *tmp;
        } else {
            memset(&tm, 0, sizeof(tm));
        }
        #else
        if (!localtime_r(&tv.tv_sec, &tm)) {
            memset(&tm, 0, sizeof(tm));
        }
        #endif
        fprintf(g_log,
            "=== DPI traffic log | engine %s | %04d-%02d-%02d %02d:%02d:%02d ===\n",
            CIADPI_VERSION,
            tm.tm_year + 1900, tm.tm_mon + 1, tm.tm_mday,
            tm.tm_hour, tm.tm_min, tm.tm_sec);
        fflush(g_log);
    }
    DPI_LOG_UNLOCK();
}

void dpi_log_close(void)
{
    DPI_LOG_LOCK();
    if (g_log) {
        fflush(g_log);
        fclose(g_log);
        g_log = NULL;
    }
    DPI_LOG_UNLOCK();
}

void dpi_log_write(const char *fmt, ...)
{
    DPI_LOG_LOCK();
    if (!g_log) {
        DPI_LOG_UNLOCK();
        return;
    }
    struct timeval tv;
    struct tm tm;
    gettimeofday(&tv, NULL);
    #ifdef _WIN32
    struct tm *tmp = localtime(&tv.tv_sec);
    if (tmp) {
        tm = *tmp;
    } else {
        memset(&tm, 0, sizeof(tm));
    }
    #else
    if (!localtime_r(&tv.tv_sec, &tm)) {
        memset(&tm, 0, sizeof(tm));
    }
    #endif
    fprintf(g_log, "[%02d:%02d:%02d.%03d] ",
        tm.tm_hour, tm.tm_min, tm.tm_sec, (int)(tv.tv_usec / 1000));

    va_list ap;
    va_start(ap, fmt);
    vfprintf(g_log, fmt, ap);
    va_end(ap);
    fputc('\n', g_log);
    fflush(g_log);
    DPI_LOG_UNLOCK();
}

struct dpi_conn *dpi_conn_new(int kind, const union sockaddr_u *dst)
{
    struct dpi_conn *c = calloc(1, sizeof(*c));
    if (!c) {
        return NULL;
    }
    c->kind = kind;
    c->refs = 1;
    c->id = ++g_next_conn_id;
    c->start_ms = conev_now_ms();
    if (dst) {
        c->dst = *dst;
        c->have_dst = true;
    }
    return c;
}

struct dpi_conn *dpi_conn_ref(struct dpi_conn *c)
{
    if (c) {
        c->refs++;
    }
    return c;
}

void dpi_conn_unref(struct dpi_conn *c)
{
    if (!c) {
        return;
    }
    if (--c->refs > 0) {
        return;
    }

    if (g_log) {
        uint64_t now = conev_now_ms();
        uint64_t dur = now >= c->start_ms ? now - c->start_ms : 0;
        uint64_t idle = now >= conn_last_activity(c) ? now - conn_last_activity(c) : 0;
        char dst[96];
        char up[32];
        char down[32];
        char rate[32];
        char first[32];
        fmt_dst(c, dst, sizeof(dst));
        fmt_bytes(up, sizeof(up), c->tx_bytes);
        fmt_bytes(down, sizeof(down), c->rx_bytes);
        fmt_rate(rate, sizeof(rate), c->rx_bytes, dur);
        if (c->first_rx_ms) {
            uint64_t lat = c->first_rx_ms >= c->start_ms ? c->first_rx_ms - c->start_ms : 0;
            snprintf(first, sizeof(first), "%llums", (unsigned long long)lat);
        } else {
            snprintf(first, sizeof(first), "-");
        }
        const char *reason = c->reason[0] ? c->reason : "closed";

        if (c->kind == DPI_CONN_TCP) {
            if (g_log) {
                dpi_log_write(
                    "TCP CLOSE #%d host=%s dst=%s group=%d cache=%d race=%d retries=%d "
                    "up=%s down=%s dur=%llums first_rx=%s avg=%s idle=%llums last=%s reason=%s",
                    c->id, conn_host(c), dst, c->group_id,
                    c->via_cache ? 1 : 0, c->race_used ? 1 : 0, c->retries,
                    up, down, (unsigned long long)dur, first, rate,
                    (unsigned long long)idle, conn_last_side(c), reason);
            }
        } else if (c->opened || c->tx_bytes || c->rx_bytes) {
            dpi_log_write(
                "UDP CLOSE #%d dst=%s group=%d up=%s down=%s pkts_up=%llu pkts_down=%llu "
                "quic_vn=%llu quic_drop=%llu dur=%llums idle=%llums last=%s reason=%s",
                c->id, dst, c->group_id, up, down,
                (unsigned long long)c->udp_tx_pkts,
                (unsigned long long)c->udp_rx_pkts,
                (unsigned long long)c->quic_rejected,
                (unsigned long long)c->quic_dropped,
                (unsigned long long)dur, (unsigned long long)idle,
                conn_last_side(c), reason);
        }
    }
    free(c);
}

void dpi_conn_set_group(struct dpi_conn *c, int group_id, bool via_cache)
{
    if (!c) {
        return;
    }
    if (group_id > 0) {
        c->group_id = group_id;
    }
    if (via_cache) {
        c->via_cache = true;
    }
}

void dpi_conn_set_host(struct dpi_conn *c, const char *host, int len)
{
    if (!c || !host || len <= 0 || c->host_len > 0) {
        return;
    }
    if (len > (int)sizeof(c->host) - 1) {
        len = (int)sizeof(c->host) - 1;
    }
    int out = 0;
    for (int i = 0; i < len && out < (int)sizeof(c->host) - 1; i++) {
        unsigned char ch = (unsigned char)host[i];
        if (ch <= 0x20 || ch >= 0x7f) {
            continue;
        }
        if (ch >= 'A' && ch <= 'Z') {
            ch = (unsigned char)(ch + ('a' - 'A'));
        }
        c->host[out++] = (char)ch;
    }
    c->host[out] = '\0';
    c->host_len = out;
}

void dpi_conn_note_reason(struct dpi_conn *c, const char *reason)
{
    if (!c || !reason || !*reason) {
        return;
    }
    snprintf(c->reason, sizeof(c->reason), "%s", reason);
}

void dpi_conn_clear_reason(struct dpi_conn *c)
{
    if (c) {
        c->reason[0] = '\0';
    }
}

void dpi_conn_mark_connected(struct dpi_conn *c)
{
    if (!c) {
        return;
    }
    uint64_t now = conev_now_ms();
    if (!c->connected_ms) {
        c->connected_ms = now;
    }
}

void dpi_conn_log_open(struct dpi_conn *c)
{
    if (!c || c->opened || !g_log) {
        return;
    }
    c->opened = true;
    char dst[96];
    fmt_dst(c, dst, sizeof(dst));
    if (c->kind == DPI_CONN_TCP) {
        if (c->connected_ms && c->connected_ms >= c->start_ms) {
            dpi_log_write(
                "TCP OPEN #%d host=%s dst=%s group=%d cache=%d tcp=%llums",
                c->id, conn_host(c), dst, c->group_id, c->via_cache ? 1 : 0,
                (unsigned long long)(c->connected_ms - c->start_ms));
        } else {
            dpi_log_write(
                "TCP OPEN #%d host=%s dst=%s group=%d cache=%d",
                c->id, conn_host(c), dst, c->group_id, c->via_cache ? 1 : 0);
        }
    } else {
        dpi_log_write(
            "UDP OPEN #%d dst=%s group=%d",
            c->id, dst, c->group_id);
    }
}

void dpi_conn_log_retry(struct dpi_conn *c, int from_group, int to_group, const char *reason)
{
    if (!c || !g_log) {
        return;
    }
    c->retries++;
    c->group_id = to_group;
    char dst[96];
    char up[32];
    char down[32];
    fmt_dst(c, dst, sizeof(dst));
    fmt_bytes(up, sizeof(up), c->tx_bytes);
    fmt_bytes(down, sizeof(down), c->rx_bytes);
    uint64_t now = conev_now_ms();
    uint64_t dur = now >= c->start_ms ? now - c->start_ms : 0;
    dpi_log_write(
        "TCP RETRY #%d host=%s dst=%s group=%d->%d up=%s down=%s dur=%llums retry=%d reason=%s",
        c->id, conn_host(c), dst, from_group, to_group, up, down,
        (unsigned long long)dur, c->retries, reason ? reason : "trigger");
}

void dpi_conn_log_race_start(struct dpi_conn *c, int group_id)
{
    if (!c || !g_log) {
        return;
    }
    dpi_log_write(
        "TCP RACE-START #%d host=%s group=%d try=%d up=%lluB",
        c->id, conn_host(c), c->group_id, group_id,
        (unsigned long long)c->tx_bytes);
}

void dpi_conn_log_race_win(struct dpi_conn *c, int from_group, int to_group)
{
    if (!c) {
        return;
    }
    c->race_used = true;
    c->races++;
    c->group_id = to_group;
    if (!g_log) {
        return;
    }
    uint64_t now = conev_now_ms();
    uint64_t dur = now >= c->start_ms ? now - c->start_ms : 0;
    dpi_log_write(
        "TCP RACE-WIN #%d host=%s group=%d->%d up=%lluB down=%lluB dur=%llums",
        c->id, conn_host(c), from_group, to_group,
        (unsigned long long)c->tx_bytes, (unsigned long long)c->rx_bytes,
        (unsigned long long)dur);
}

void dpi_conn_log_udp_open(struct dpi_conn *c, const union sockaddr_u *dst)
{
    if (!c) {
        return;
    }
    if (dst) {
        c->dst = *dst;
        c->have_dst = true;
    }
    dpi_conn_log_open(c);
}

void dpi_conn_log_udp_reject(struct dpi_conn *c, int group_id, bool initial, uint64_t n)
{
    if (!c) {
        return;
    }
    if (group_id > 0) {
        c->group_id = group_id;
    }
    uint64_t count;
    if (initial) {
        count = ++c->quic_rejected;
    } else {
        count = ++c->quic_dropped;
    }
    if (!g_log) {
        return;
    }
    if (count <= 3 || (count % 25) == 0) {
        char dst[96];
        fmt_dst(c, dst, sizeof(dst));
        dpi_log_write(
            "UDP %s #%d dst=%s group=%d packet=%lluB count=%llu",
            initial ? "QUIC-VN" : "DROP",
            c->id, dst, c->group_id, (unsigned long long)n,
            (unsigned long long)count);
    }
}

void dpi_conn_note_tcp_tx(struct dpi_conn *c, uint64_t bytes)
{
    if (!c) {
        return;
    }
    uint64_t now = conev_now_ms();
    if (!c->first_tx_ms) {
        c->first_tx_ms = now;
    }
    c->last_tx_ms = now;
    c->tx_bytes += bytes;
    c->stalls = 0;
}

void dpi_conn_note_tcp_rx(struct dpi_conn *c, uint64_t bytes)
{
    if (!c) {
        return;
    }
    uint64_t now = conev_now_ms();
    uint64_t before = c->rx_bytes;
    c->last_rx_ms = now;
    c->rx_bytes += bytes;
    c->stalls = 0;
    if (!c->first_rx_ms) {
        c->first_rx_ms = now;
        uint64_t ttfb = c->first_tx_ms && now >= c->first_tx_ms ? now - c->first_tx_ms : 0;
        uint64_t total = now >= c->start_ms ? now - c->start_ms : 0;
        if (g_log) {
            char first_bytes[32];
            fmt_bytes(first_bytes, sizeof(first_bytes), c->rx_bytes);
            dpi_log_write(
                "TCP FIRST #%d host=%s group=%d ttfb=%llums total=%llums down=%s",
                c->id, conn_host(c), c->group_id,
                (unsigned long long)ttfb, (unsigned long long)total, first_bytes);
        }
    }
    if (!g_log) {
        return;
    }
    for (size_t i = 0; i < DPI_FLOW_THRESHOLDS; i++) {
        uint64_t th = g_flow_thresholds[i];
        if (before < th && c->rx_bytes >= th && !(c->milestones & (1u << i))) {
            c->milestones |= (1u << i);
            char down[32];
            char rate[32];
            fmt_bytes(down, sizeof(down), c->rx_bytes);
            uint64_t base = c->first_rx_ms ? c->first_rx_ms : c->start_ms;
            uint64_t elapsed = now >= base ? now - base : 0;
            fmt_rate(rate, sizeof(rate), c->rx_bytes, elapsed);
            dpi_log_write(
                "TCP FLOW #%d host=%s group=%d down=%s elapsed=%llums rate=%s",
                c->id, conn_host(c), c->group_id, down,
                (unsigned long long)(now >= c->start_ms ? now - c->start_ms : 0), rate);
        }
    }
}

void dpi_conn_note_udp_tx(struct dpi_conn *c, uint64_t bytes)
{
    if (!c) {
        return;
    }
    uint64_t now = conev_now_ms();
    if (!c->first_tx_ms) {
        c->first_tx_ms = now;
    }
    c->last_tx_ms = now;
    c->tx_bytes += bytes;
    c->udp_tx_pkts++;
}

void dpi_conn_note_udp_rx(struct dpi_conn *c, uint64_t bytes)
{
    if (!c) {
        return;
    }
    uint64_t now = conev_now_ms();
    if (!c->first_rx_ms) {
        c->first_rx_ms = now;
    }
    c->last_rx_ms = now;
    c->rx_bytes += bytes;
    c->udp_rx_pkts++;
}

void dpi_conn_pool_mark_stop(struct poolhd *pool)
{
    if (!pool) {
        return;
    }
    for (int i = 0; i < pool->count; i++) {
        struct eval *val = pool->links[i];
        if (val && val->conn && !val->conn->reason[0]) {
            dpi_conn_note_reason(val->conn, "engine-stop");
        }
    }
}

void dpi_conn_watchdog(struct poolhd *pool)
{
    if (!pool || !g_log) {
        return;
    }
    uint64_t now = conev_now_ms();
    struct eval *kill[64];
    int kill_n = 0;
    for (int i = 0; i < pool->count; i++) {
        struct eval *val = pool->links[i];
        if (!val) {
            continue;
        }
        struct dpi_conn *c = val->conn;
        if (!c || c->kind != DPI_CONN_TCP) {
            continue;
        }
        uint64_t last = conn_last_activity(c);
        uint64_t idle = now >= last ? now - last : 0;
        for (int s = 0; s < DPI_STALL_LEVELS; s++) {
            if (idle >= g_stall_ms[s] && !(c->stalls & (1u << s))) {
                c->stalls |= (1u << s);
                char dst[96];
                char up[32];
                char down[32];
                fmt_dst(c, dst, sizeof(dst));
                fmt_bytes(up, sizeof(up), c->tx_bytes);
                fmt_bytes(down, sizeof(down), c->rx_bytes);
                uint64_t dur = now >= c->start_ms ? now - c->start_ms : 0;
                int pending = c->last_tx_ms > c->last_rx_ms ? 1 : 0;
                dpi_log_write(
                    "TCP STALL #%d host=%s dst=%s group=%d idle=%llums pending=%d "
                    "up=%s down=%s dur=%llums last=%s",
                    c->id, conn_host(c), dst, c->group_id,
                    (unsigned long long)idle, pending, up, down,
                    (unsigned long long)dur, conn_last_side(c));
            }
        }
        /* YouTube/GGC: закрываем только «не поднявшиеся» соединения:
           - <64КБ и молчат 5с — не прошли TLS/повисли на плохом IP.
           Соединения, уже отдавшие >=64КБ, по таймауту НЕ закрываем:
           плеер YouTube может заранее заполнить буфер и на время перестать
           читать сокет. Убийство такого потока через 30с (stall-mid-timeout)
           обрывало воспроизведение посередине — в логе 20:16–21:22 так
           закрывались потоки на 3.3, 4.1, 5.9, 8.2 и 10.7 МБ, после чего
           плеер долго переподключался через мёртвые GGC-хосты. Такие сокеты
           закрывает сам клиент/сервер или штатный таймаут приложения. */
        if (c->rx_bytes > 0 && c->rx_bytes < 64u * 1024u && c->host_len > 0
                && strstr(c->host, "googlevideo")
                && val->flag != FLAG_CONN && val->fd >= 0 && val->pair
                && kill_n < (int)(sizeof(kill) / sizeof(kill[0]))) {
            if (idle >= 5000u) {
                kill[kill_n++] = val;
            }
        }
    }
    for (int k = 0; k < kill_n; k++) {
        struct eval *val = kill[k];
        if (val && val->fd >= 0) {
            const char *reason = val->conn && val->conn->rx_bytes >= 64u * 1024u
                ? "stall-mid-timeout" : "stall-timeout";
            dpi_conn_note_reason(val->conn, reason);
            del_event(pool, val);
        }
    }
}
