/* D9 functional unit test: wl_flush_tx SCM_RIGHTS fd-offset accounting.
 *
 * Compiles the UNMODIFIED production TU (entropic-wl-presentd.c) on the host
 * (its main() is renamed away) and interposes sendmsg()/send() via
 * -Wl,--wrap. Scenario per the audit fix:
 *
 *  - 64 bytes queued with 2 SCM_RIGHTS fds pinned at tx offsets 0 and 32.
 *  - Partial writes of 10 / 22 / 32 bytes across three POLLOUT wakes.
 *  - Verifies: fd #1 rides the first byte of the first sendmsg; after the
 *    partial write the SECOND fd's remaining offset is exactly 32-10=22
 *    (the size_t-underflow regression asserted here: without shifting
 *    tx_fd_off together with tx_fd it wraps to ~SIZE_MAX); fd #2 then rides
 *    the first byte after exactly 32 consumed bytes; the byte stream is
 *    exact and in order; each delivered fd is closed exactly once.
 */
#define main wl_presentd_production_main
#include "entropic-wl-presentd.c"
#undef main

#include <assert.h>
#include <fcntl.h>
#include <stdio.h>
#include <unistd.h>

static uint8_t g_wire[8192];
static size_t  g_wire_len = 0;
static size_t  g_quota = 0;

struct send_record {
    int    has_fd;
    int    fd;
    size_t wire_start;
    size_t n;
};
static struct send_record g_rec[32];
static int                g_rec_n = 0;

static size_t copy_iov(const struct msghdr *msg, size_t n) {
    size_t want = 0;
    for (size_t i = 0; i < msg->msg_iovlen; i++) want += (size_t)msg->msg_iov[i].iov_len;
    size_t take = (n < want) ? n : want;
    size_t done = 0;
    for (size_t i = 0; i < msg->msg_iovlen && done < take; i++) {
        const uint8_t *base = (const uint8_t *)msg->msg_iov[i].iov_base;
        size_t len = (size_t)msg->msg_iov[i].iov_len;
        size_t cp = (take - done < len) ? (take - done) : len;
        memcpy(g_wire + g_wire_len + done, base, cp);
        done += cp;
    }
    return take;
}

ssize_t __wrap_sendmsg(int fd, const struct msghdr *msg, int flags) {
    (void)fd; (void)flags;
    int sent_fd = -1;
    /* glibc's CMSG_NXTHDR takes a non-const msghdr; we only read. */
    for (struct cmsghdr *cm = CMSG_FIRSTHDR(msg); cm;
         cm = CMSG_NXTHDR((struct msghdr *)(void *)msg, cm)) {
        if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
            assert(cm->cmsg_len == CMSG_LEN(sizeof(int)));
            assert(sent_fd == -1); /* exactly one fd per sendmsg */
            memcpy(&sent_fd, CMSG_DATA(cm), sizeof(int));
        }
    }
    if (g_quota == 0) {
        errno = EAGAIN;
        return -1;
    }
    size_t want = 0;
    for (size_t i = 0; i < msg->msg_iovlen; i++) want += (size_t)msg->msg_iov[i].iov_len;
    size_t n = (want < g_quota) ? want : g_quota;
    size_t start = g_wire_len;
    size_t taken = copy_iov(msg, n);
    assert(taken == n);
    g_wire_len += n;
    g_quota -= n;
    g_rec[g_rec_n].has_fd = (sent_fd >= 0);
    g_rec[g_rec_n].fd = sent_fd;
    g_rec[g_rec_n].wire_start = start;
    g_rec[g_rec_n].n = n;
    g_rec_n++;
    return (ssize_t)n;
}

ssize_t __wrap_send(int fd, const void *buf, size_t len, int flags) {
    (void)fd; (void)flags;
    if (g_quota == 0) {
        errno = EAGAIN;
        return -1;
    }
    size_t n = (len < g_quota) ? len : g_quota;
    size_t start = g_wire_len;
    memcpy(g_wire + g_wire_len, buf, n);
    g_wire_len += n;
    g_quota -= n;
    g_rec[g_rec_n].has_fd = 0;
    g_rec[g_rec_n].fd = -1;
    g_rec[g_rec_n].wire_start = start;
    g_rec[g_rec_n].n = n;
    g_rec_n++;
    return (ssize_t)n;
}

int main(void) {
    static Comp g;
    static const uint8_t src[64] = {
        0,  1,  2,  3,  4,  5,  6,  7,  8,  9,  10, 11, 12, 13, 14, 15,
        16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31,
        32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47,
        48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63,
    };

    WlClient *c = &g.clients[0];
    c->active = true;
    c->fd = 7; /* arbitrary: wrappers ignore it */

    memcpy(c->tx, src, sizeof src);
    c->tx_len = sizeof src;

    int fd_a = open("/dev/null", O_RDONLY);
    int fd_b = open("/dev/null", O_RDONLY);
    assert(fd_a >= 0 && fd_b >= 0);

    /* 2 fds queued: fd_a rides tx byte 0, fd_b rides tx byte 32 */
    c->tx_fd[0] = fd_a;
    c->tx_fd_off[0] = 0;
    c->tx_fd[1] = fd_b;
    c->tx_fd_off[1] = 32;
    c->tx_fd_n = 2;

    /* --- wake 1: partial 10-byte sendmsg carrying fd_a --- */
    g_quota = 10;
    wl_flush_tx(&g, 0);
    assert(g_rec_n == 1);
    assert(g_rec[0].has_fd && g_rec[0].fd == fd_a && g_rec[0].n == 10);
    assert(g_rec[0].wire_start == 0);
    assert(c->tx_fd_n == 1);
    assert(c->tx_fd[0] == fd_b);
    /* THE regression assertion: fd_b's remaining offset must be exactly
     * 32 - 10 = 22 — NOT (size_t)0 - 10 = ~SIZE_MAX underflow, and NOT a
     * stale 0 that would attach fd_b to the wrong byte. */
    assert(c->tx_fd_off[0] == 22);
    assert(c->tx_len == 54);
    assert(memcmp(c->tx, src + 10, 54) == 0);
    /* fd_a was closed exactly once by the delivery path */
    errno = 0;
    assert(close(fd_a) == -1 && errno == EBADF);

    /* --- wake 2: 22 plain bytes (no fd) to reach fd_b's attach point --- */
    g_quota = 22;
    wl_flush_tx(&g, 0);
    assert(g_rec_n == 2);
    assert(!g_rec[1].has_fd && g_rec[1].n == 22);
    assert(g_rec[1].wire_start == 10);
    assert(c->tx_fd_n == 1);
    assert(c->tx_fd_off[0] == 0); /* fd_b now rides the very next byte */

    /* --- wake 3: sendmsg carrying fd_b + the final 32 bytes --- */
    g_quota = 100;
    wl_flush_tx(&g, 0);
    assert(g_rec_n == 3);
    assert(g_rec[2].has_fd && g_rec[2].fd == fd_b);
    assert(g_rec[2].n == 32);
    /* fd_b attached at exactly wire position 32 (10 + 22 bytes consumed) */
    assert(g_rec[2].wire_start == 32);
    assert(c->tx_fd_n == 0);
    assert(c->tx_len == 0);
    assert(c->active); /* no spurious client close */
    errno = 0;
    assert(close(fd_b) == -1 && errno == EBADF);

    /* --- wire integrity: all 64 bytes, in order, nothing dropped --- */
    assert(g_wire_len == 64);
    assert(memcmp(g_wire, src, 64) == 0);

    printf("D9 OK: 2 SCM_RIGHTS fds at offsets 0/32 under 10+22+32 partial writes; "
           "offset shift exact (22), no size_t underflow, fd #2 rides byte 32, "
           "byte-exact stream, single-close ownership\n");
    return 0;
}
