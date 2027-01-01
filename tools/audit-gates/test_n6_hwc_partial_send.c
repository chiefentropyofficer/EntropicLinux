/* N6 functional unit test: partial-write-safe 24-byte InputMsg transmit path.
 *
 * Compiles the UNMODIFIED production TU (app/src/main/cpp/entropic_hwc.c) on the
 * host with stub Android/Vulkan headers, interposes send() via -Wl,--wrap=send,
 * and verifies the framing contract across split writes:
 *
 *  1. A 10-byte partial write parks the 14-byte tail (send_part_off == 14).
 *  2. EAGAIN between flush attempts keeps the tail parked (flush returns 0).
 *  3. Completing the tail RESETS send_part_off to 0 and flush returns 1 — the
 *     regression case: without the reset the loop re-enters send() with length
 *     0, which returns 0 forever and permanently wedges input + IN_FRAME_ACK
 *     credits in a POLLOUT spin (the wrapper aborts on any zero-length send).
 *  4. A second full 24-byte InputMsg lands byte-exact after the first.
 *  5. A message queued while a tail is parked never jumps the queue: the worker
 *     drain order (parked tail first, then ring) keeps the wire stream ordered.
 */
#include "entropic_hwc.c"

#include <assert.h>
#include <stdio.h>

static uint8_t g_wire[512];
static size_t  g_wire_len = 0;
static size_t  g_quota = 0;      /* bytes the fake socket accepts per send() */
static int     g_zero_len_sends = 0;

/* -Wl,--wrap=send routes every send() in the production TU here. */
ssize_t __wrap_send(int fd, const void *buf, size_t len, int flags) {
    (void)fd; (void)flags;
    if (len == 0) {
        g_zero_len_sends++;
        fprintf(stderr, "N6-REGRESSION: send() invoked with length 0 (deadlock wedge)\n");
        abort();
    }
    if (g_quota == 0) {
        errno = EAGAIN;
        return -1;
    }
    size_t n = (len < g_quota) ? len : g_quota;
    memcpy(g_wire + g_wire_len, buf, n);
    g_wire_len += n;
    g_quota -= n;
    return (ssize_t)n;
}

static void push_ring(EntropicHwcCtx *ctx, const InputMsg *m) {
    uint32_t next_tail = (ctx->in_tail + 1u) % INPUT_RING_CAP;
    if (next_tail == ctx->in_head) {
        ctx->in_head = (ctx->in_head + 1u) % INPUT_RING_CAP;
    }
    ctx->in_ring[ctx->in_tail] = *m;
    ctx->in_tail = next_tail;
}

/* The worker drain loop, exactly as the production thread runs it. */
static int drain_worker(EntropicHwcCtx *ctx) {
    int sent = 0;
    while (ctx->sock_fd >= 0 && (ctx->send_part_off > 0 || ctx->in_head != ctx->in_tail)) {
        if (ctx->send_part_off > 0) {
            if (hwc_flush_part_locked(ctx) == -1) return -1;
            if (ctx->send_part_off > 0) break; /* still parked: wait for POLLOUT */
        }
        if (ctx->in_head == ctx->in_tail) break;
        InputMsg m = ctx->in_ring[ctx->in_head];
        if (hwc_send_msg_locked(ctx, &m) != 1) break;
        ctx->in_head = (ctx->in_head + 1u) % INPUT_RING_CAP;
        sent++;
    }
    return sent;
}

int main(void) {
    static EntropicHwcCtx ctx; /* zero-initialized; the tx path needs nothing else */
    ctx.sock_fd = 42;          /* arbitrary: the wrapper ignores the fd */

    InputMsg m1 = { .type = 0x11111111, .a = 1, .b = 2, .c = 3, .d = 4, .e = 5 };
    InputMsg m2 = { .type = 0x22222222, .a = 6, .b = 7, .c = 8, .d = 9, .e = 10 };
    InputMsg expect[2];

    /* --- 1. split write: 10 bytes land, 14-byte tail parks at offset 10 --- */
    g_quota = 10;
    assert(hwc_send_msg_locked(&ctx, &m1) == 1);   /* parked tail counts as sent */
    assert(ctx.send_part_off == 10);               /* resume offset = bytes sent */
    assert(g_wire_len == 10);
    assert(memcmp(g_wire, &m1, 10) == 0);

    /* --- 2. EAGAIN while flushing: tail stays parked, flush reports busy --- */
    g_quota = 0;
    assert(hwc_flush_part_locked(&ctx) == 0);
    assert(ctx.send_part_off == 10);

    /* --- 3. complete the tail: park slot MUST reset (the deadlock fix) --- */
    g_quota = 14;
    assert(hwc_flush_part_locked(&ctx) == 1);
    assert(ctx.send_part_off == 0);
    assert(g_wire_len == 24);
    assert(memcmp(g_wire, &m1, 24) == 0);

    /* --- 4. second message: one full 24-byte write, byte-exact stream --- */
    g_quota = 24;
    assert(hwc_send_msg_locked(&ctx, &m2) == 1);
    assert(ctx.send_part_off == 0);
    assert(g_wire_len == 48);
    expect[0] = m1;
    expect[1] = m2;
    assert(memcmp(g_wire, expect, 48) == 0);

    /* --- 5. queued message never jumps a parked tail (worker drain order) --- */
    memset(g_wire, 0, sizeof g_wire);
    g_wire_len = 0;
    g_quota = 10;
    assert(hwc_send_msg_locked(&ctx, &m1) == 1);   /* 10 sent, tail parked at 10 */
    assert(ctx.send_part_off == 10);
    size_t len_after_park = g_wire_len;
    push_ring(&ctx, &m2);                          /* m2 queued while m1 parked */
    g_quota = 0;                                   /* socket full: EAGAIN */
    assert(hwc_send_msg_locked(&ctx, &m2) == 0);   /* busy: tail first, m2 stays queued */
    assert(g_wire_len == len_after_park);          /* no m2 byte jumped the tail */
    g_quota = 100;
    assert(drain_worker(&ctx) >= 1);               /* tail flushed, then m2 */
    assert(ctx.send_part_off == 0);
    assert(ctx.in_head == ctx.in_tail);
    assert(g_wire_len == 48);
    assert(memcmp(g_wire, expect, 48) == 0);       /* m1 fully before m2 */

    /* --- 6. fatal-error path clears the park slot (connection reset) --- */
    g_quota = 10;
    assert(hwc_send_msg_locked(&ctx, &m1) == 1);   /* park a fresh tail */
    assert(ctx.send_part_off == 10);
    ctx.sock_fd = -1;                              /* connection dropped */
    assert(hwc_flush_part_locked(&ctx) == -1);
    assert(ctx.send_part_off == 0);

    assert(g_zero_len_sends == 0);
    printf("N6 OK: split 10+14-byte park/flush, EAGAIN park, park-slot reset, "
           "second full InputMsg byte-exact, queued-message ordering, fatal reset\n");
    return 0;
}
