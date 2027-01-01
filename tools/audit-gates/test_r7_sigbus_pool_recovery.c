/* R7 functional unit test: registered-range SIGBUS recovery for wl_shm pools.
 *
 * Compiles the UNMODIFIED production TU (entropic-wl-presentd.c) on the host
 * (main() renamed away) and verifies the ftruncate-after-verify defense end
 * to end:
 *
 *   1. A client pool is mapped over a 2 MiB memfd and REGISTERED (exactly
 *      what create_pool does after R7).
 *   2. The "client" ftruncate()s its own fd down to 4 KiB — the attack that
 *      killed the whole compositor pre-R7 (the mapping still spans 2 MiB;
 *      the file no longer backs it).
 *   3. A guarded read (the same sigsetjmp shape as the three production
 *      consumer sites) walks the mapping: it MUST recover instead of dying,
 *      r7_recover MUST close the offending client, and the registry entry
 *      MUST be released by wl_close_client's munmap path.
 *   4. Negative control (forked child): the same truncated-memfd read with
 *      NO registration MUST still die loudly of SIGBUS (the handler restores
 *      SIG_DFL for faults outside registered ranges — real bugs must not be
 *      masked).
 */
#define main wl_presentd_production_main
#include "entropic-wl-presentd.c"
#undef main

#include <assert.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <unistd.h>

static int fail(const char *msg) {
    fprintf(stderr, "R7-GATE-FAIL: %s\n", msg);
    return 1;
}

static int make_memfd(size_t sz) {
    /* Same syscall idiom the TU itself uses (musl-safe). */
    int fd = (int)syscall(__NR_memfd_create, "r7test", MFD_CLOEXEC);
    if (fd < 0) return -1;
    if (ftruncate(fd, (off_t)sz) != 0) { close(fd); return -1; }
    return fd;
}

static bool range_live(const void *base) {
    const size_t n = sizeof(g_r7_ranges) / sizeof(g_r7_ranges[0]);
    for (size_t i = 0; i < n; i++) {
        if (g_r7_ranges[i].live && (const void *)g_r7_ranges[i].base == base) return true;
    }
    return false;
}

int main(void) {
    r7_install();

    /* --- client + pool setup (mirrors create_pool's post-map state) --- */
    static Comp g;
    memset(&g, 0, sizeof(g));
    g.ptr_ci = -1; g.kbd_ci = -1; g.active_win_ci = -1; g.active_win_si = -1;
    g.sel_ci = -1; g.drag_ci = -1; g.mt_drag_ci = -1; g.hwc_fd = -1;
    int sp[2];
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sp) != 0) return fail("socketpair");
    WlClient *c = &g.clients[0];
    c->active = true;
    c->fd = sp[0];

    const size_t k_pool_sz = 2u * 1024u * 1024u;
    int mfd = make_memfd(k_pool_sz);
    if (mfd < 0) return fail("memfd_create");
    uint8_t *pool_base = (uint8_t *)mmap(NULL, k_pool_sz, PROT_READ, MAP_SHARED, mfd, 0);
    if (pool_base == MAP_FAILED) return fail("pool mmap");
    /* (pages within the pre-truncate size read as zero on tmpfs; reads past
     * the POST-truncate i_size are what fault — no dirtying needed or
     * possible on this read-only mapping) */

    c->pools[0].in_use = true;
    c->pools[0].base = pool_base;
    c->pools[0].size = k_pool_sz;
    c->pools[0].fd = mfd;
    r7_range_add(pool_base, k_pool_sz, 0); /* R7 registration */
    if (!range_live(pool_base)) return fail("registration missing");

    /* --- the attack: client-side ftruncate after verify+map --- */
    if (ftruncate(mfd, 4096) != 0) return fail("ftruncate");

    /* --- guarded read: MUST recover, close the client, release the range --- */
    volatile uint8_t sink = 0;
    bool recovered = false;
    if (sigsetjmp(g_r7_jmp[g_r7_depth], 1) == 0) {
        g_r7_depth++;
        for (size_t off = 4096; off < k_pool_sz; off += 64) sink ^= pool_base[off];
        g_r7_depth--;
        return fail("read walked a truncated mapping without faulting — test is vacuous");
    } else {
        g_r7_depth--;
        r7_recover((Comp *)&g, 0);
        recovered = true;
    }
    (void)sink;

    if (!recovered) return fail("guard did not recover");
    if (g_r7_depth != 0) return fail("guard depth not unwound");
    if (g_r7_hit_ci != -1) return fail("hit-ci latch not cleared");
    if (c->active) return fail("offending client still active after recovery");
    if (c->pools[0].base != NULL || c->pools[0].in_use) return fail("pool not torn down by wl_close_client");
    if (range_live(pool_base)) return fail("registry entry not released");

    /* --- negative control: an UNREGISTERED truncated mapping must still
     *     die loudly of SIGBUS (real bugs are never masked) --- */
    pid_t pid = fork();
    if (pid == 0) {
        int fd2 = make_memfd(k_pool_sz);
        if (fd2 < 0) _exit(42);
        uint8_t *raw = (uint8_t *)mmap(NULL, k_pool_sz, PROT_READ, MAP_SHARED, fd2, 0);
        if (raw == MAP_FAILED) _exit(43);
        if (ftruncate(fd2, 4096) != 0) _exit(44);
        /* same guard shape, but NO r7_range_add: the handler must find no
         * registered range, restore SIG_DFL, and let the fault kill us */
        volatile uint8_t k = 0;
        if (sigsetjmp(g_r7_jmp[g_r7_depth], 1) == 0) {
            g_r7_depth++;
            for (size_t off = 4096; off < k_pool_sz; off += 64) k ^= raw[off];
            g_r7_depth--;
            _exit(45); /* no fault: vacuous */
        } else {
            g_r7_depth--;
            _exit(46); /* recovered from an UNREGISTERED fault: handler over-recovered */
        }
        (void)k;
        _exit(47);
    }
    int st = 0;
    if (waitpid(pid, &st, 0) < 0) return fail("waitpid");
    if (!WIFSIGNALED(st) || WTERMSIG(st) != SIGBUS) {
        fprintf(stderr, "R7-GATE-FAIL: negative control did not die of SIGBUS (status=0x%x)\n", st);
        return 1;
    }

    /* --- registry isolation: entries for OTHER clients survive a recovery --- */
    uint8_t *keep_base = (uint8_t *)mmap(NULL, 4096, PROT_READ | PROT_WRITE,
                                         MAP_SHARED | MAP_ANONYMOUS, -1, 0);
    if (keep_base == MAP_FAILED) return fail("anon mmap");
    r7_range_add(keep_base, 4096, 1);
    r7_recover((Comp *)&g, 1); /* no hit latch set: recover with no fault */
    if (!range_live(keep_base)) return fail("recovery with no hit cleared an unrelated entry");
    r7_range_del(keep_base, 4096);

    printf("R7 OK: truncated-pool SIGBUS recovered (client closed, registry released); unregistered faults still die loudly\n");
    return 0;
}
