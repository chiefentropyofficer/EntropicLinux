/* Functional gate for V6: the v4l2 poll interposer must derive its scratch
 * capacity from the SAME camflag snapshot the fill loop uses. A camera fd
 * whose slot is cleared between the pre-count pass and the classification
 * snapshot (a concurrent close()/dup2() from another thread) must never make
 * the fill loop write past the scratch buffer (2+ flips: heap OOB write) and
 * must never misattribute revents (1 flip: the camera eventfd clobbered a
 * caller fd's slot).
 *
 * Harness: the REAL shim source is #included so the test shares its internal
 * state (g_vfds, g_lock). malloc/free are wrapped at link time
 * (-Wl,--wrap=malloc,--wrap=free) with a canary allocator; the camflag
 * allocation (exactly nfds bytes) is the deterministic injection point where
 * the mid-call class flip is simulated — the same window the old two-pass
 * code sized its scratch array from a count that predated the snapshot.
 *
 * Scenario 1 (single flip): pins both the memory safety and the revents
 *   attribution. The flipped fd must be multiplexed as the plain kernel fd
 *   it has become, and every readable fd must keep its POLLIN — the old code
 *   clobbered the last scratch slot with the camera eventfd here.
 * Scenario 2 (double flip): the old code wrote one struct pollfd past the
 *   heap scratch in this shape; the fixed code classifies both fds as plain
 *   kernel fds in one snapshot and passes the caller's array through
 *   verbatim.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <unistd.h>

#include "entropic-v4l2-shim.c" /* the real TU under test */

#define NFDS 300
#define CANARY_BYTES 64
#define CANARY_BYTE 0xAA

/* Provided by the linker's --wrap=malloc/--wrap=free redirection. */
extern void *__real_malloc(size_t);
extern void __real_free(void *);

struct alloc_rec {
    unsigned char *p;
    size_t sz;
    int live;
};
static struct alloc_rec g_allocs[512];
static int g_alloc_cnt = 0;
static int g_corrupt = 0;

static volatile int g_flip_mode = 0; /* 0 = none, 1 = flip one fd, 2 = flip two */
static int g_flip_fd1 = -1;
static int g_flip_fd2 = -1;
static int g_flip_fired = 0;
static size_t g_trigger_sz = 0;

/* Mirrors exactly what the close() interposer does to a vfd slot, minus the
 * real_close(fd) — the fd itself stays open so the post-flip classification
 * has a live kernel descriptor to multiplex, as it would after a slot
 * clear/dup2 race. */
static void clear_vfd_slot(int fd) {
    pthread_mutex_lock(&g_lock);
    VirtualVideoFd *v = &g_vfds[fd];
    if (v->in_use) {
        if (v->ctrl_fd >= 0 && real_close) real_close(v->ctrl_fd);
        if (v->ring_map && real_munmap) real_munmap(v->ring_map, v->ring_size);
        if (v->ring_fd >= 0 && real_close) real_close(v->ring_fd);
        memset(v, 0, sizeof(*v));
        int cur = atomic_load_explicit(&g_vfd_active, memory_order_relaxed);
        while (cur > 0) {
            if (atomic_compare_exchange_weak_explicit(&g_vfd_active, &cur, cur - 1,
                                                      memory_order_relaxed, memory_order_relaxed)) break;
        }
    }
    pthread_mutex_unlock(&g_lock);
}

void *__wrap_malloc(size_t sz) {
    if (!g_flip_fired && g_trigger_sz != 0 && sz == g_trigger_sz && g_flip_mode > 0) {
        g_flip_fired = 1;
        if (g_flip_fd1 >= 0) clear_vfd_slot(g_flip_fd1);
        if (g_flip_mode >= 2 && g_flip_fd2 >= 0) clear_vfd_slot(g_flip_fd2);
    }
    unsigned char *p = (unsigned char *)__real_malloc(sz + CANARY_BYTES);
    if (!p) return NULL;
    memset(p + sz, CANARY_BYTE, CANARY_BYTES);
    if (g_alloc_cnt < (int)(sizeof(g_allocs) / sizeof(g_allocs[0]))) {
        g_allocs[g_alloc_cnt].p = p;
        g_allocs[g_alloc_cnt].sz = sz;
        g_allocs[g_alloc_cnt].live = 1;
        g_alloc_cnt++;
    }
    return p;
}

static int canary_intact(const struct alloc_rec *r) {
    for (int k = 0; k < CANARY_BYTES; k++) {
        if (r->p[r->sz + k] != CANARY_BYTE) return 0;
    }
    return 1;
}

void __wrap_free(void *p) {
    if (!p) return;
    for (int i = 0; i < g_alloc_cnt; i++) {
        if (g_allocs[i].live && g_allocs[i].p == (unsigned char *)p) {
            g_allocs[i].live = 0;
            if (!canary_intact(&g_allocs[i])) g_corrupt = 1;
            break;
        }
    }
    __real_free(p);
}

static int fail(const char *msg) {
    fprintf(stderr, "V6-GATE-FAIL: %s\n", msg);
    return 1;
}

int main(void) {
    int pfd[2];
    if (pipe(pfd) != 0) return fail("pipe");
    char b = 'x';
    if (write(pfd[1], &b, 1) != 1) return fail("write");
    int readable = pfd[0]; /* readable for the whole test */

    /* Camera A: a real, never-readable fd (write end) registered as a vfd
     * for the entire test. Camera B: a readable fd whose vfd slot flips
     * mid-call. */
    int cam_a = dup(pfd[1]);
    int cam_b = dup(readable);
    if (cam_a < 0 || cam_b < 0) return fail("dup");
    pthread_mutex_lock(&g_lock);
    init_vfd(cam_a, O_RDONLY | O_NONBLOCK);
    init_vfd(cam_b, O_RDONLY | O_NONBLOCK);
    pthread_mutex_unlock(&g_lock);
    if (!is_vfd(cam_a) || !is_vfd(cam_b)) return fail("vfd registration");

    struct pollfd fds[NFDS];
    int ret;

    /* ---------- Scenario 1: one mid-call flip ---------- */
    for (int i = 0; i < NFDS; i++) {
        fds[i].fd = readable;
        fds[i].events = POLLIN;
        fds[i].revents = 0;
    }
    fds[0].fd = cam_a; /* stays a camera */
    fds[1].fd = cam_b; /* camera at pre-count, plain fd at snapshot */
    g_flip_mode = 1;
    g_flip_fd1 = cam_b;
    g_flip_fd2 = -1;
    g_flip_fired = 0;
    g_trigger_sz = (size_t)NFDS; /* the camflag allocation */

    ret = poll(fds, NFDS, 50);
    if (!g_flip_fired) return fail("flip never fired — allocation shape changed; test is vacuous");
    if (g_corrupt) return fail("scenario 1: heap canary smashed (OOB write)");
    if (ret != NFDS - 1) {
        fprintf(stderr, "V6-GATE-FAIL: scenario 1: poll returned %d, expected %d\n", ret, NFDS - 1);
        return 1;
    }
    if (fds[0].revents != 0) return fail("scenario 1: camera fd should report no readiness");
    if (fds[1].revents != POLLIN)
        return fail("scenario 1: flipped fd lost its POLLIN (misattributed revents)");
    for (int i = 2; i < NFDS; i++) {
        if (fds[i].revents != POLLIN) {
            fprintf(stderr, "V6-GATE-FAIL: scenario 1: fds[%d].revents=0x%x, expected POLLIN\n",
                    i, (unsigned)fds[i].revents);
            return 1;
        }
    }
    if (!is_vfd(cam_a)) return fail("scenario 1: camera A lost its registration");

    /* ---------- Scenario 2: two mid-call flips ---------- */
    /* Re-register B (its slot was cleared in scenario 1); both cameras now
     * flip between the pre-count and the snapshot. */
    pthread_mutex_lock(&g_lock);
    init_vfd(cam_b, O_RDONLY | O_NONBLOCK);
    pthread_mutex_unlock(&g_lock);
    if (!is_vfd(cam_a) || !is_vfd(cam_b)) return fail("re-registration");
    for (int i = 0; i < NFDS; i++) {
        fds[i].fd = readable;
        fds[i].events = POLLIN;
        fds[i].revents = 0;
    }
    fds[0].fd = cam_a;
    fds[1].fd = cam_b;
    g_flip_mode = 2;
    g_flip_fd1 = cam_a;
    g_flip_fd2 = cam_b;
    g_flip_fired = 0;
    g_trigger_sz = (size_t)NFDS;

    ret = poll(fds, NFDS, 50);
    if (!g_flip_fired) return fail("flip never fired (scenario 2) — test is vacuous");
    if (g_corrupt) return fail("scenario 2: heap canary smashed (the 2-flip OOB write)");
    if (ret != NFDS - 1) {
        fprintf(stderr, "V6-GATE-FAIL: scenario 2: poll returned %d, expected %d\n", ret, NFDS - 1);
        return 1;
    }
    /* cam_a (a write end) must read as not-ready; cam_b is readable. */
    if (fds[0].revents != 0) return fail("scenario 2: write-end fd should not be readable");
    if (fds[1].revents != POLLIN) return fail("scenario 2: flipped fd lost its POLLIN");

    /* Final canary sweep over everything still live. */
    for (int i = 0; i < g_alloc_cnt; i++) {
        if (g_allocs[i].live && !canary_intact(&g_allocs[i])) {
            g_corrupt = 1;
        }
    }
    if (g_corrupt) return fail("live allocation canary smashed");

    printf("V6 OK: scratch sizing derives from the camflag snapshot; 1-flip and 2-flip mid-call class changes are memory-safe and correctly attributed\n");
    return 0;
}
