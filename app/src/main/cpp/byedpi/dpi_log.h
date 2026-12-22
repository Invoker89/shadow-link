#ifndef DPI_LOG_H
#define DPI_LOG_H

#include <stdbool.h>
#include <stdint.h>

#include "params.h"

struct poolhd;

#define DPI_CONN_TCP 1
#define DPI_CONN_UDP 2

struct dpi_conn {
    int kind;
    int refs;
    int id;
    int group_id;
    int retries;
    int races;
    bool opened;
    bool via_cache;
    bool race_used;
    bool have_dst;
    union sockaddr_u dst;
    char host[256];
    int host_len;
    uint64_t start_ms;
    uint64_t connected_ms;
    uint64_t first_tx_ms;
    uint64_t first_rx_ms;
    uint64_t last_tx_ms;
    uint64_t last_rx_ms;
    uint64_t tx_bytes;
    uint64_t rx_bytes;
    uint64_t udp_tx_pkts;
    uint64_t udp_rx_pkts;
    uint64_t quic_rejected;
    uint64_t quic_dropped;
    unsigned int milestones;
    unsigned int stalls;
    char reason[96];
};

void dpi_log_set_path(const char *path);
void dpi_log_open(void);
void dpi_log_close(void);
void dpi_log_write(const char *fmt, ...);

struct dpi_conn *dpi_conn_new(int kind, const union sockaddr_u *dst);
struct dpi_conn *dpi_conn_ref(struct dpi_conn *c);
void dpi_conn_unref(struct dpi_conn *c);
void dpi_conn_set_group(struct dpi_conn *c, int group_id, bool via_cache);
void dpi_conn_set_host(struct dpi_conn *c, const char *host, int len);
void dpi_conn_note_reason(struct dpi_conn *c, const char *reason);
void dpi_conn_clear_reason(struct dpi_conn *c);
void dpi_conn_mark_connected(struct dpi_conn *c);
void dpi_conn_note_tcp_tx(struct dpi_conn *c, uint64_t bytes);
void dpi_conn_note_tcp_rx(struct dpi_conn *c, uint64_t bytes);
void dpi_conn_log_open(struct dpi_conn *c);
void dpi_conn_log_retry(struct dpi_conn *c, int from_group, int to_group, const char *reason);
void dpi_conn_log_race_start(struct dpi_conn *c, int group_id);
void dpi_conn_log_race_win(struct dpi_conn *c, int from_group, int to_group);
void dpi_conn_log_udp_open(struct dpi_conn *c, const union sockaddr_u *dst);
void dpi_conn_log_udp_reject(struct dpi_conn *c, int group_id, bool initial, uint64_t n);
void dpi_conn_note_udp_tx(struct dpi_conn *c, uint64_t bytes);
void dpi_conn_note_udp_rx(struct dpi_conn *c, uint64_t bytes);
void dpi_conn_pool_mark_stop(struct poolhd *pool);
void dpi_conn_watchdog(struct poolhd *pool);

#endif
