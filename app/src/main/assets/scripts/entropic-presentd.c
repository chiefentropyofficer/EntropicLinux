#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <X11/Xlib.h>
#include <X11/Xatom.h>
#include <X11/XWDFile.h>
#include <X11/extensions/Xdamage.h>
#include <X11/extensions/Xfixes.h>
#include <X11/extensions/XTest.h>

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001u
#endif

/*
 * Entropic Direct-Scanout & DMA-BUF Presenter v2 (entropic-presentd).
 *
 *   1. Hands (xwd_fd, ctrl_fd) straight to Android :display over SCM_RIGHTS
 *      with pure-RAM memfd_create control arena (fallback: /dev/shm).
 *   2. Extracts exact disjoint delta damage rectangles via XFixesFetchRegion
 *      (coalesced to <= 8 hardware tiles) instead of full-screen bounding unions.
 *   3. Sleeps indefinitely at 0% CPU/GPU when idle; paces active rendering
 *      dynamically to Android's native SurfaceControl VSync release credits
 *      (60 / 90 / 120 / 144 Hz).
 *   4. Relays optional direct KGSL/Vulkan DMA-BUF fds from /tmp/entropic/entropic-dmabuf.sock
 *      straight to :display for zero-CPU-copy Host Vulkan -> AHardwareBuffer scanout.
 *   5. Hosts a zero-daemon two-way X11 CLIPBOARD/PRIMARY <-> Android clipboard bridge.
 */

#define CTRL_MAGIC          0x454E5432u /* "ENT2" */
#define CTRL_VERSION        2u
#define CURSOR_MAX_DIM      64u
#define CURSOR_OFFSET       128u
#define CTRL_TOTAL_BYTES    20480u

#define FMT_BGRX8888        1u
#define FMT_RGBX8888        2u

#define MODE_SHM_DIRECT     1u
#define MODE_DMABUF_GPU     2u

#define PKT_HELLO_FDS       10u
#define PKT_FRAME_COMMIT    11u
#define PKT_DMABUF_COMMIT   12u
#define PKT_CURSOR_SHAPE    13u

#define MAX_DAMAGE_TILES    8u
#define MAX_IN_FLIGHT       2u
#define ACK_WATCHDOG_NS     36000000ull /* 36 ms safety release if host surface backgrounded */

#define IN_MOUSE_MOVE       1u
#define IN_MOUSE_BUTTON     2u
#define IN_KEY_EVENT        3u
#define IN_FULL_REFRESH     4u
#define IN_HIDE_CURSOR      5u
#define IN_SET_REFRESH_HZ   6u
#define IN_FRAME_ACK        7u
#define IN_CLIPBOARD_SYNC   8u

#define CLIP_IN_PATH        "/tmp/entropic/clipboard.in"
/* R14 (audit F-11/KB-3): UTF-8 text typed by the Android IME that has no evdev
 * mapping (CJK, emoji, accented Latin). The host writes the unmapped run here and
 * sends IN_TYPE_TEXT; presentd types it via XKB direct-Unicode keysyms. */
#define TYPE_TEXT_IN_PATH   "/tmp/entropic/typetext.in"
/* R15 (audit F-48): private take-name for consume-by-rename — see
 * type_text_from_android(). */
#define TYPE_TEXT_TAKE_PATH "/tmp/entropic/typetext.take"
#define TYPE_TEXT_MAX       4096u
#define IN_TYPE_TEXT        9u
#define CLIP_OUT_PATH       "/tmp/entropic/clipboard.out"
#define CLIP_MAX_BYTES      (256u * 1024u)

#define DMABUF_CLIENT_MAGIC 0x45444D41u /* "EDMA" */
#define DMABUF_SOCK_DEFAULT "/tmp/entropic/entropic-dmabuf.sock"
#define STATE_HDR_PATH      "/tmp/entropic/entropic-display.hdr"

typedef struct __attribute__((packed)) {
    uint32_t magic;
    uint32_t version;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t format;
    uint32_t pixel_offset;
    uint32_t map_bytes;
    uint32_t host_refresh_hz;
    uint32_t transport_mode;
    uint64_t frame_seq;
    uint64_t ack_seq;
    uint32_t cursor_seq;
    uint32_t cursor_w;
    uint32_t cursor_h;
    uint32_t cursor_xhot;
    uint32_t cursor_yhot;
    int32_t  cursor_x;
    int32_t  cursor_y;
    uint32_t cursor_visible;
    uint32_t flags;
    uint32_t dmabuf_fourcc;
    uint64_t dmabuf_modifier;
    uint32_t reserved[6];
} CtrlHeader; /* 128 bytes */

typedef struct __attribute__((packed)) {
    uint16_t x1;
    uint16_t y1;
    uint16_t x2;
    uint16_t y2;
} TileRect; /* 8 bytes */

typedef struct __attribute__((packed)) {
    uint32_t type;
    uint32_t rect_count;
    uint64_t seq;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t format;
    TileRect rects[MAX_DAMAGE_TILES];
} PresentPacket; /* 96 bytes */

typedef struct __attribute__((packed)) {
    uint32_t type;
    int32_t  a;
    int32_t  b;
    int32_t  c;
    int32_t  d;
    int32_t  e;
} InputMsg; /* 24 bytes */

typedef struct __attribute__((packed)) {
    uint32_t magic;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t fourcc;
    uint32_t fd_count;
    uint64_t modifier;
} DmabufClientMsg; /* 32 bytes */

typedef struct {
    uint32_t count;
    TileRect tiles[MAX_DAMAGE_TILES];
} TileAccumulator;

static volatile sig_atomic_t g_running = 1;
/* R14 (audit CD-5): set by x_io_error_handler — once the X connection is dead no
 * further X calls are issued: every X call site after the flag flips re-checks it
 * and teardown skips the X destroy calls (process exit reclaims the fd anyway). */
static volatile sig_atomic_t g_x_io_dead = 0;
static uint64_t g_boot_ns = 0ull;

static void on_signal(int sig) {
    (void)sig;
    g_running = 0;
}

static uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static void tlog(const char *fmt, ...) {
    uint64_t ms = (g_boot_ns > 0ull) ? ((now_ns() - g_boot_ns) / 1000000ull) : 0ull;
    fprintf(stderr, "[presentd-v2 +%llums] ", (unsigned long long)ms);
    va_list ap;
    va_start(ap, fmt);
    vfprintf(stderr, fmt, ap);
    va_end(ap);
    fputc('\n', stderr);
    fflush(stderr);
}

static uint64_t tile_area(TileRect r) {
    if (r.x2 <= r.x1 || r.y2 <= r.y1) return 0ull;
    return (uint64_t)(r.x2 - r.x1) * (uint64_t)(r.y2 - r.y1);
}

static TileRect tile_union(TileRect a, TileRect b) {
    TileRect u;
    u.x1 = (a.x1 < b.x1) ? a.x1 : b.x1;
    u.y1 = (a.y1 < b.y1) ? a.y1 : b.y1;
    u.x2 = (a.x2 > b.x2) ? a.x2 : b.x2;
    u.y2 = (a.y2 > b.y2) ? a.y2 : b.y2;
    return u;
}

static int tiles_overlap_or_touch(TileRect a, TileRect b) {
    return !(a.x2 + 8u < b.x1 || b.x2 + 8u < a.x1 || a.y2 + 8u < b.y1 || b.y2 + 8u < a.y1);
}

static void tiles_reset(TileAccumulator *acc) {
    acc->count = 0u;
}

static void tiles_add(TileAccumulator *acc, int32_t x, int32_t y, int32_t w, int32_t h, uint32_t max_w, uint32_t max_h) {
    if (w <= 0 || h <= 0) return;
    int32_t x1 = (x < 0) ? 0 : x;
    int32_t y1 = (y < 0) ? 0 : y;
    int32_t x2 = x + w;
    int32_t y2 = y + h;
    if (x1 >= (int32_t)max_w || y1 >= (int32_t)max_h) return;
    if (x2 > (int32_t)max_w) x2 = (int32_t)max_w;
    if (y2 > (int32_t)max_h) y2 = (int32_t)max_h;
    if (x2 <= x1 || y2 <= y1) return;

    TileRect nr = { (uint16_t)x1, (uint16_t)y1, (uint16_t)x2, (uint16_t)y2 };

    for (uint32_t i = 0; i < acc->count; i++) {
        if (tiles_overlap_or_touch(acc->tiles[i], nr)) {
            acc->tiles[i] = tile_union(acc->tiles[i], nr);
            return;
        }
    }

    if (acc->count < MAX_DAMAGE_TILES) {
        acc->tiles[acc->count++] = nr;
        return;
    }

    uint32_t best_i = 0u;
    uint64_t best_waste = UINT64_MAX;
    TileRect best_merged = tile_union(acc->tiles[0], nr);

    for (uint32_t i = 0; i < acc->count; i++) {
        TileRect u = tile_union(acc->tiles[i], nr);
        uint64_t waste = tile_area(u) - tile_area(acc->tiles[i]);
        if (waste < best_waste) {
            best_waste = waste;
            best_i = i;
            best_merged = u;
        }
    }
    acc->tiles[best_i] = best_merged;
}

static void tiles_mark_full(TileAccumulator *acc, uint32_t w, uint32_t h) {
    acc->count = 1u;
    acc->tiles[0].x1 = 0u;
    acc->tiles[0].y1 = 0u;
    acc->tiles[0].x2 = (uint16_t)w;
    acc->tiles[0].y2 = (uint16_t)h;
}

static int make_server_socket(const char *path) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(path) >= sizeof(addr.sun_path)) {
        close(fd);
        errno = ENAMETOOLONG;
        return -1;
    }
    strncpy(addr.sun_path, path, sizeof(addr.sun_path) - 1);
    unlink(path);
    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        int saved = errno;
        close(fd);
        errno = saved;
        return -1;
    }
    chmod(path, 0666);
    if (listen(fd, 4) < 0) {
        int saved = errno;
        close(fd);
        errno = saved;
        return -1;
    }
    return fd;
}

static int send_packet_with_fds(int client_fd, const PresentPacket *pkt, const int *fds, int fd_count) {
    if (client_fd < 0) return -1;
    struct iovec iov;
    iov.iov_base = (void *)pkt;
    iov.iov_len  = sizeof(*pkt);

    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov    = &iov;
    msg.msg_iovlen = 1;

    char cbuf[CMSG_SPACE(sizeof(int) * 2)];
    if (fds != NULL && fd_count > 0 && fd_count <= 2) {
        memset(cbuf, 0, sizeof(cbuf));
        msg.msg_control    = cbuf;
        msg.msg_controllen = CMSG_SPACE(sizeof(int) * (size_t)fd_count);
        struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
        cmsg->cmsg_level = SOL_SOCKET;
        cmsg->cmsg_type  = SCM_RIGHTS;
        cmsg->cmsg_len   = CMSG_LEN(sizeof(int) * (size_t)fd_count);
        memcpy(CMSG_DATA(cmsg), fds, sizeof(int) * (size_t)fd_count);
    }

    /* R10-1: AF_UNIX SOCK_STREAM sendmsg can return a SHORT count when the host's
     * receive backlog is nearly full. The old code returned -1 on a short send and
     * the caller inspected errno — unspecified after a successful (short) sendmsg,
     * so a stale EAGAIN left the client open with a half-written packet and the
     * host's exact-96-byte framing desynced permanently. Retriable errors are now
     * waited on; after a short send the remaining bytes are flushed with plain
     * send() — the SCM_RIGHTS fds already transferred with the first fragment and
     * must never be re-sent (a duplicate set would leak descriptors on the host). */
    ssize_t n;
    for (;;) {
        n = sendmsg(client_fd, &msg, MSG_NOSIGNAL);
        if (n >= 0) break;
        if (errno == EINTR) continue;
        if (errno == EAGAIN || errno == EWOULDBLOCK) {
            struct pollfd pfd = { .fd = client_fd, .events = POLLOUT };
            /* R15 (audit F-42): poll() itself leaves errno untouched on timeout, so a
             * 250ms backlog timeout returned -1 with whatever errno held before —
             * typically the EAGAIN that got us here. Callers gate reconnect/close on
             * "errno != EAGAIN", so a timed-out flush was misread as a benign hiccup
             * and a half-written 96-byte frame desynced the host permanently. Report
             * ETIMEDOUT so every caller takes the fatal path. */
            if (poll(&pfd, 1, 250) <= 0) { errno = ETIMEDOUT; return -1; }
            continue;
        }
        return -1;
    }
    if (n < (ssize_t)sizeof(*pkt)) {
        const char *rest = (const char *)pkt + n;
        size_t left = sizeof(*pkt) - (size_t)n;
        while (left > 0) {
            ssize_t m = send(client_fd, rest, left, MSG_NOSIGNAL);
            if (m < 0) {
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) {
                    struct pollfd pfd = { .fd = client_fd, .events = POLLOUT };
                    /* R15 (audit F-42): same as the sendmsg loop above — a timeout in
                     * the tail flush must surface as ETIMEDOUT, never stale EAGAIN. */
                    if (poll(&pfd, 1, 250) <= 0) { errno = ETIMEDOUT; return -1; }
                    continue;
                }
                return -1;
            }
            rest += m;
            left -= (size_t)m;
        }
    }
    return 0;
}

/* R10-8: the dmabuf relay socket is SOCK_STREAM — a 32-byte DmabufClientMsg can
 * arrive fragmented (or an EAGAIN poll wake fires with nothing readable). The old
 * any-but-exact-full-read failure closed the client and permanently demoted the
 * transport to SHM on a benign fragmentation. The D16 partial-read ring pattern
 * (applied to the display socket long ago) now covers this socket too: bytes and
 * any SCM_RIGHTS fds received with a first fragment are stashed (single relay
 * client at a time), and the next poll tops the stash up. Return 1 = incomplete
 * (caller retries later), 0 = packet complete, -1 = fatal. fds are closed exactly
 * once on every path (D17 preserved). */
static struct {
    DmabufClientMsg msg;
    size_t have;
    int fds[2];
    int fd_cnt;
} dmx_stash = { {0}, 0, { -1, -1 }, 0 };

static void dmx_stash_reset(void) {
    for (int i = 0; i < dmx_stash.fd_cnt; i++) {
        if (dmx_stash.fds[i] >= 0) close(dmx_stash.fds[i]);
    }
    dmx_stash.fd_cnt = 0;
    dmx_stash.have = 0;
}

static int recv_dmabuf_packet(int fd, DmabufClientMsg *out_hdr, int out_fds[2], int *out_fd_count) {
    struct iovec iov;
    iov.iov_base = &dmx_stash.msg + dmx_stash.have;
    iov.iov_len  = sizeof(dmx_stash.msg) - dmx_stash.have;

    char cbuf[CMSG_SPACE(sizeof(int) * 8)];
    memset(cbuf, 0, sizeof(cbuf));

    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov        = &iov;
    msg.msg_iovlen     = 1;
    msg.msg_control    = cbuf;
    msg.msg_controllen = sizeof(cbuf);

    ssize_t n = recvmsg(fd, &msg, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);

    /* D17: collect EVERY delivered fd first so no malformed-packet path can leak one
     * (the 0666-mode socket lets any local process spam partial/oversized frames). */
    int got[8];
    int got_n = 0;
    for (struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg); cmsg != NULL; cmsg = CMSG_NXTHDR(&msg, cmsg)) {
        if (cmsg->cmsg_level == SOL_SOCKET && cmsg->cmsg_type == SCM_RIGHTS) {
            size_t payload = cmsg->cmsg_len - CMSG_LEN(0);
            int cnt = (int)(payload / sizeof(int));
            const int *fds = (const int *)CMSG_DATA(cmsg);
            for (int i = 0; i < cnt && got_n < 8; i++) got[got_n++] = fds[i];
        }
    }

    if (n < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) {
            return dmx_stash.have > 0 ? 1 : 1; /* nothing readable: keep the stash, try later */
        }
        dmx_stash_reset();
        return -1;
    }
    if (n == 0) { /* orderly EOF from the relay client */ dmx_stash_reset(); return -1; }

    if ((size_t)n < iov.iov_len) {
        /* fragment: accumulate data and any fds that rode along, wait for the tail */
        size_t kept_fds = 0;
        for (int i = 0; i < got_n; i++) {
            if (dmx_stash.fd_cnt + kept_fds < 2) dmx_stash.fds[dmx_stash.fd_cnt + kept_fds++] = got[i];
            else close(got[i]); /* >2 fds total is fatal but close them all (D17) */
        }
        dmx_stash.fd_cnt += (int)kept_fds;
        dmx_stash.have += (size_t)n;
        return 1;
    }
    /* full read on this call: fill the tail of the stash (or the whole message) */
    if (dmx_stash.fd_cnt + got_n > 2) {
        /* too many fds across fragments: close everything, drop the client */
        for (int i = 0; i < dmx_stash.fd_cnt; i++) if (dmx_stash.fds[i] >= 0) close(dmx_stash.fds[i]);
        for (int i = 0; i < got_n; i++) close(got[i]);
        dmx_stash_reset();
        return -1;
    }
    for (int i = 0; i < got_n; i++) dmx_stash.fds[dmx_stash.fd_cnt + i] = got[i];
    dmx_stash.fd_cnt += got_n;
    dmx_stash.have = sizeof(dmx_stash.msg);

    *out_hdr = dmx_stash.msg;
    for (int i = 0; i < dmx_stash.fd_cnt; i++) out_fds[i] = dmx_stash.fds[i];
    *out_fd_count = dmx_stash.fd_cnt;
    /* ownership transferred to the caller — clear WITHOUT closing */
    dmx_stash.fd_cnt = 0;
    dmx_stash.have = 0;
    return 0;
}

static int create_ctrl_arena(size_t bytes, const char **out_kind) {
#ifdef SYS_memfd_create
    int mfd = (int)syscall(SYS_memfd_create, "entropic_ctrl", MFD_CLOEXEC);
    if (mfd >= 0) {
        if (ftruncate(mfd, (off_t)bytes) == 0) {
            *out_kind = "memfd";
            return mfd;
        }
        close(mfd);
    }
#endif
    const char *candidates[] = {
        "/dev/shm/.entropic_ctrl_arena",
        "/tmp/entropic/.entropic_ctrl_arena"
    };
    for (size_t i = 0; i < 2; i++) {
        unlink(candidates[i]);
        int fd = open(candidates[i], O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0666);
        if (fd >= 0) {
            if (ftruncate(fd, (off_t)bytes) == 0) {
                *out_kind = candidates[i];
                return fd;
            }
            close(fd);
            unlink(candidates[i]);
        }
    }
    *out_kind = "none";
    return -1;
}

static void publish_state_snapshot(const CtrlHeader *hdr) {
    int fd = open(STATE_HDR_PATH, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0666);
    if (fd >= 0) {
        ssize_t w = write(fd, hdr, sizeof(*hdr));
        (void)w;
        close(fd);
    }
}

static void update_cursor(Display *dpy, CtrlHeader *hdr, uint8_t *ctrl_base) {
    XFixesCursorImage *ci = XFixesGetCursorImage(dpy);
    if (!ci) return;
    uint32_t cw = ci->width > CURSOR_MAX_DIM ? CURSOR_MAX_DIM : (uint32_t)ci->width;
    uint32_t ch = ci->height > CURSOR_MAX_DIM ? CURSOR_MAX_DIM : (uint32_t)ci->height;
    uint8_t *dst = ctrl_base + CURSOR_OFFSET;
    for (uint32_t y = 0; y < ch; y++) {
        const unsigned long *row = ci->pixels + (size_t)y * (size_t)ci->width;
        uint8_t *out = dst + (size_t)y * (size_t)cw * 4u;
        for (uint32_t x = 0; x < cw; x++) {
            uint32_t px = (uint32_t)row[x];
            out[x * 4u + 0u] = (uint8_t)((px >> 16) & 0xFFu); /* R */
            out[x * 4u + 1u] = (uint8_t)((px >> 8) & 0xFFu);  /* G */
            out[x * 4u + 2u] = (uint8_t)(px & 0xFFu);         /* B */
            out[x * 4u + 3u] = (uint8_t)((px >> 24) & 0xFFu); /* A */
        }
    }
    hdr->cursor_w = cw;
    hdr->cursor_h = ch;
    hdr->cursor_xhot = (uint32_t)ci->xhot;
    hdr->cursor_yhot = (uint32_t)ci->yhot;
    hdr->cursor_x = (int32_t)ci->x;
    hdr->cursor_y = (int32_t)ci->y;
    hdr->cursor_visible = (cw > 0u && ch > 0u) ? 1u : 0u;
    __atomic_store_n(&hdr->cursor_seq, hdr->cursor_seq + 1u, __ATOMIC_RELEASE);
    XFree(ci);
}

typedef struct {
    Window   win;
    Atom     atom_clipboard;
    Atom     atom_primary;
    Atom     atom_utf8;
    Atom     atom_targets;
    Atom     atom_prop;
    int      pending_utf8;
    char    *buf;
    size_t   len;
} ClipboardState;

static void clip_write_out_file(const void *data, size_t len) {
    if (!data || len == 0) return;
    char tmp_path[128];
    snprintf(tmp_path, sizeof(tmp_path), "%s.tmp", CLIP_OUT_PATH);
    int fd = open(tmp_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0666);
    if (fd >= 0) {
        size_t to_write = (len > CLIP_MAX_BYTES) ? CLIP_MAX_BYTES : len;
        size_t off = 0;
        while (off < to_write) {
            ssize_t w = write(fd, (const uint8_t *)data + off, to_write - off);
            if (w <= 0) break;
            off += (size_t)w;
        }
        close(fd);
        chmod(tmp_path, 0666);
        rename(tmp_path, CLIP_OUT_PATH);
    }
}

static void clip_init(Display *dpy, Window root, int has_fixes, ClipboardState *cs) {
    memset(cs, 0, sizeof(*cs));
    cs->win = XCreateSimpleWindow(dpy, root, -10, -10, 1, 1, 0, 0, 0);
    cs->atom_clipboard = XInternAtom(dpy, "CLIPBOARD", False);
    cs->atom_primary   = XA_PRIMARY;
    cs->atom_utf8      = XInternAtom(dpy, "UTF8_STRING", False);
    cs->atom_targets   = XInternAtom(dpy, "TARGETS", False);
    cs->atom_prop      = XInternAtom(dpy, "ENTROPIC_CLIP_DATA", False);
    if (has_fixes && cs->win != None && cs->atom_clipboard != None) {
        XFixesSelectSelectionInput(dpy, cs->win, cs->atom_clipboard, XFixesSetSelectionOwnerNotifyMask);
    }
}

/* ==================== R14 (audit F-11/KB-3): UTF-8 IME text injection =============
 * The Android IME sink maps printable ASCII to evdev keycodes only; every other
 * committed character was silently discarded (zero keystrokes for CJK/emoji/…).
 * The host now batches unmapped characters into typetext.in and pokes IN_TYPE_TEXT;
 * each codepoint is typed as an XKB "direct Unicode" keysym (0x01000000 | cp) —
 * the same technique xdotool uses: if the current keymap already has the keysym,
 * fake its keycode; otherwise temporarily bind it to a keycode with no keysyms,
 * fake press/release, restore the map. */
static int find_spare_keycode(Display *dpy, KeyCode *out) {
    int min_kc = 8, max_kc = 255, syms_per = 1;
    XDisplayKeycodes(dpy, &min_kc, &max_kc);
    if (max_kc <= min_kc) return 0;
    KeySym *map = XGetKeyboardMapping(dpy, (KeyCode)min_kc, max_kc - min_kc + 1, &syms_per);
    /* R15 (audit F-41): XFreeKeymap() does not exist in Xlib (only XFreeModifiermap
     * does; libX11 exports no such symbol) — the r14 build of this file failed at
     * link with an undefined reference, so the IN_TYPE_TEXT typetext feature could
     * not have shipped. XGetKeyboardMapping's result is freed with XFree(3). */
    if (!map || syms_per <= 0) { if (map) XFree(map); return 0; }
    int found = 0;
    for (int kc = min_kc; kc <= max_kc && !found; kc++) {
        KeySym *row = map + (size_t)(kc - min_kc) * (size_t)syms_per;
        int all_none = 1;
        for (int i = 0; i < syms_per; i++) {
            if (row[i] != NoSymbol) { all_none = 0; break; }
        }
        if (all_none) { *out = (KeyCode)kc; found = 1; }
    }
    XFree(map);
    return found;
}

static void type_unicode_codepoint(Display *dpy, uint32_t cp, KeyCode spare_kc) {
    if (cp > 0x10FFFFu || (cp >= 0xD800u && cp <= 0xDFFFu)) cp = (uint32_t)'?';
    KeySym ks = (KeySym)(0x01000000u | cp);
    KeyCode kc = XKeysymToKeycode(dpy, ks);
    if (kc != 0) {
        XTestFakeKeyEvent(dpy, kc, True, CurrentTime);
        XTestFakeKeyEvent(dpy, kc, False, CurrentTime);
        XFlush(dpy);
        return;
    }
    if (spare_kc == 0) return; /* no free keycode: skip (logged once by the caller) */
    /* Temporary binding on the spare keycode (xdotool's unicode technique). */
    if (XChangeKeyboardMapping(dpy, (int)spare_kc, 1, &ks, 1) != 0) return;
    XSync(dpy, False);
    XTestFakeKeyEvent(dpy, spare_kc, True, CurrentTime);
    XTestFakeKeyEvent(dpy, spare_kc, False, CurrentTime);
    XSync(dpy, False);
    KeySym none = NoSymbol;
    XChangeKeyboardMapping(dpy, (int)spare_kc, 1, &none, 1);
    XSync(dpy, False);
}

static void type_text_from_android(Display *dpy, int has_xtest) {
    /* R15 (audit F-48): consume-by-rename. The old flow (open/read the shared path,
     * then unlink it) lost a batch whenever the host's tmp+rename replaced the file
     * between our read and our unlink — the fresh batch was unlinked unread. Rename
     * FIRST: we atomically take exclusive ownership of whatever is at the path, and
     * any host write that lands afterwards creates a brand-new file for the next
     * poke. The take-file is unlinked below, so nothing accumulates. */
    if (rename(TYPE_TEXT_IN_PATH, TYPE_TEXT_TAKE_PATH) != 0) return; /* nothing to type */
    int fd = open(TYPE_TEXT_TAKE_PATH, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return;
    struct stat st;
    if (fstat(fd, &st) != 0 || st.st_size <= 0) { close(fd); unlink(TYPE_TEXT_TAKE_PATH); return; }
    size_t want = (size_t)st.st_size;
    if (want > TYPE_TEXT_MAX) want = TYPE_TEXT_MAX;
    char *buf = (char *)malloc(want + 1u);
    if (!buf) { close(fd); unlink(TYPE_TEXT_TAKE_PATH); return; }
    size_t got = 0;
    while (got < want) {
        ssize_t r = read(fd, buf + got, want - got);
        if (r <= 0) break;
        got += (size_t)r;
    }
    close(fd);
    unlink(TYPE_TEXT_TAKE_PATH); /* consume: one poke types exactly one batch */
    buf[got] = '\0';
    if (got == 0) { free(buf); return; }
    if (!has_xtest) { free(buf); return; } /* consumed anyway so it cannot pile up */
    static KeyCode s_spare_kc = 0;
    static int s_spare_checked = 0;
    if (!s_spare_checked) {
        s_spare_checked = 1;
        KeyCode sk = 0;
        if (find_spare_keycode(dpy, &sk)) s_spare_kc = sk;
        else tlog("TYPE_TEXT: no spare keycode for direct-Unicode keysyms (unmapped chars will be skipped)");
    }
    size_t i = 0;
    while (i < got) {
        unsigned char c = (unsigned char)buf[i];
        uint32_t cp;
        size_t used;
        if (c < 0x80u) { cp = c; used = 1; }
        else if ((c & 0xE0u) == 0xC0u && i + 1 < got && ((unsigned char)buf[i+1] & 0xC0u) == 0x80u) {
            cp = ((uint32_t)(c & 0x1Fu) << 6) | ((uint32_t)((unsigned char)buf[i+1] & 0x3Fu)); used = 2;
        } else if ((c & 0xF0u) == 0xE0u && i + 2 < got && ((unsigned char)buf[i+1] & 0xC0u) == 0x80u && ((unsigned char)buf[i+2] & 0xC0u) == 0x80u) {
            cp = ((uint32_t)(c & 0x0Fu) << 12) | ((uint32_t)((unsigned char)buf[i+1] & 0x3Fu) << 6) | ((uint32_t)((unsigned char)buf[i+2] & 0x3Fu)); used = 3;
        } else if ((c & 0xF8u) == 0xF0u && i + 3 < got && ((unsigned char)buf[i+1] & 0xC0u) == 0x80u && ((unsigned char)buf[i+2] & 0xC0u) == 0x80u && ((unsigned char)buf[i+3] & 0xC0u) == 0x80u) {
            cp = ((uint32_t)(c & 0x07u) << 18) | ((uint32_t)((unsigned char)buf[i+1] & 0x3Fu) << 12) | ((uint32_t)((unsigned char)buf[i+2] & 0x3Fu) << 6) | ((uint32_t)((unsigned char)buf[i+3] & 0x3Fu)); used = 4;
        } else {
            cp = (uint32_t)'?'; used = 1; /* invalid/truncated sequence (host trims whole codepoints) */
        }
        if (cp < 0x80u && cp != (uint32_t)'\n' && cp != (uint32_t)'\t') {
            /* Plain ASCII went through the evdev lane already; typing it here as
             * well would double characters when a mixed run is committed. */
        } else {
            type_unicode_codepoint(dpy, cp, s_spare_kc);
        }
        i += used;
    }
    free(buf);
}

static void clip_load_from_android(Display *dpy, ClipboardState *cs) {
    if (cs->win == None) return;
    int fd = open(CLIP_IN_PATH, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return;
    struct stat st;
    if (fstat(fd, &st) != 0 || st.st_size <= 0) {
        close(fd);
        return;
    }
    size_t want = (size_t)st.st_size;
    if (want > CLIP_MAX_BYTES) want = CLIP_MAX_BYTES;
    char *nbuf = (char *)malloc(want + 1u);
    if (!nbuf) {
        close(fd);
        return;
    }
    size_t got = 0;
    while (got < want) {
        ssize_t r = read(fd, nbuf + got, want - got);
        if (r <= 0) break;
        got += (size_t)r;
    }
    close(fd);
    nbuf[got] = '\0';
    free(cs->buf);
    cs->buf = nbuf;
    cs->len = got;
    cs->pending_utf8 = 0;
    clip_write_out_file(cs->buf, cs->len);
    XSetSelectionOwner(dpy, cs->atom_clipboard, cs->win, CurrentTime);
    XSetSelectionOwner(dpy, cs->atom_primary, cs->win, CurrentTime);
    XFlush(dpy);
}

static void clip_request_linux_selection(Display *dpy, ClipboardState *cs) {
    if (cs->win == None || cs->atom_clipboard == None) return;
    Window owner = XGetSelectionOwner(dpy, cs->atom_clipboard);
    if (owner != None && owner != cs->win) {
        cs->pending_utf8 = 1;
        XConvertSelection(dpy, cs->atom_clipboard, cs->atom_utf8, cs->atom_prop, cs->win, CurrentTime);
        XFlush(dpy);
    }
}

/* D19: XA_STRING is Latin-1 on the wire; transcoding UTF-8 selection bytes for it
 * keeps legacy clients mojibake-free. Unencodable / invalid code points -> '?'. */
static size_t utf8_to_latin1(const char *in, size_t in_len, char *out, size_t out_cap) {
    size_t o = 0, i = 0;
    while (i < in_len && o + 1 < out_cap) {
        unsigned char c = (unsigned char)in[i];
        uint32_t cp;
        size_t used;
        if (c < 0x80u) {
            cp = c; used = 1;
        } else if ((c & 0xE0u) == 0xC0u && i + 1 < in_len &&
                   ((unsigned char)in[i + 1] & 0xC0u) == 0x80u) {
            cp = ((uint32_t)(c & 0x1Fu) << 6) | ((uint32_t)(unsigned char)in[i + 1] & 0x3Fu);
            used = 2;
        } else if ((c & 0xF0u) == 0xE0u && i + 2 < in_len &&
                   ((unsigned char)in[i + 1] & 0xC0u) == 0x80u &&
                   ((unsigned char)in[i + 2] & 0xC0u) == 0x80u) {
            cp = ((uint32_t)(c & 0x0Fu) << 12) |
                 ((uint32_t)((unsigned char)in[i + 1] & 0x3Fu) << 6) |
                 ((uint32_t)(unsigned char)in[i + 2] & 0x3Fu);
            used = 3;
        } else if ((c & 0xF8u) == 0xF0u && i + 3 < in_len &&
                   ((unsigned char)in[i + 1] & 0xC0u) == 0x80u &&
                   ((unsigned char)in[i + 2] & 0xC0u) == 0x80u &&
                   ((unsigned char)in[i + 3] & 0xC0u) == 0x80u) {
            cp = ((uint32_t)(c & 0x07u) << 18) |
                 ((uint32_t)((unsigned char)in[i + 1] & 0x3Fu) << 12) |
                 ((uint32_t)((unsigned char)in[i + 2] & 0x3Fu) << 6) |
                 ((uint32_t)(unsigned char)in[i + 3] & 0x3Fu);
            used = 4;
        } else {
            cp = '?'; used = 1; /* stray continuation / truncated sequence */
        }
        i += used;
        out[o++] = (cp <= 0xFFu) ? (char)cp : '?';
    }
    return o;
}

static void clip_handle_request(Display *dpy, ClipboardState *cs, const XSelectionRequestEvent *req) {
    XSelectionEvent resp;
    memset(&resp, 0, sizeof(resp));
    resp.type      = SelectionNotify;
    resp.display   = req->display;
    resp.requestor = req->requestor;
    resp.selection = req->selection;
    resp.target    = req->target;
    resp.time      = req->time;
    resp.property  = None;

    Atom prop = (req->property != None) ? req->property : req->target;
    if (req->target == cs->atom_targets) {
        Atom targets[3] = { cs->atom_targets, cs->atom_utf8, XA_STRING };
        XChangeProperty(dpy, req->requestor, prop, XA_ATOM, 32, PropModeReplace,
                        (const unsigned char *)targets, 3);
        resp.property = prop;
    } else if (req->target == cs->atom_utf8 || req->target == XA_STRING) {
        if (cs->buf != NULL && cs->len > 0) {
            if (req->target == XA_STRING) {
                /* D19: serve Latin-1 for XA_STRING (output never exceeds the UTF-8 input) */
                char *latin = (char *)malloc(cs->len + 1u);
                if (latin != NULL) {
                    size_t n = utf8_to_latin1(cs->buf, cs->len, latin, cs->len + 1u);
                    XChangeProperty(dpy, req->requestor, prop, XA_STRING, 8, PropModeReplace,
                                    (const unsigned char *)latin, (int)n);
                    free(latin);
                    resp.property = prop;
                }
            } else {
                XChangeProperty(dpy, req->requestor, prop, req->target, 8, PropModeReplace,
                                (const unsigned char *)cs->buf, (int)cs->len);
                resp.property = prop;
            }
        }
    }
    XSendEvent(dpy, req->requestor, False, 0, (XEvent *)&resp);
    XFlush(dpy);
}

static void clip_handle_notify(Display *dpy, ClipboardState *cs, const XSelectionEvent *ev) {
    if (cs->win == None) return;
    if (ev->property == None) {
        if (cs->pending_utf8 && ev->target == cs->atom_utf8) {
            cs->pending_utf8 = 0;
            XConvertSelection(dpy, cs->atom_clipboard, XA_STRING, cs->atom_prop, cs->win, CurrentTime);
            XFlush(dpy);
        }
        return;
    }
    cs->pending_utf8 = 0;
    Atom actual_type = None;
    int actual_fmt = 0;
    unsigned long nitems = 0, bytes_after = 0;
    unsigned char *data = NULL;
    if (XGetWindowProperty(dpy, cs->win, ev->property, 0, (long)(CLIP_MAX_BYTES / 4u), True,
                           AnyPropertyType, &actual_type, &actual_fmt, &nitems, &bytes_after, &data) == Success) {
        if (data != NULL && actual_fmt == 8 && nitems > 0) {
            clip_write_out_file(data, (size_t)nitems);
        }
        if (data != NULL) XFree(data);
    }
}

/* R10-3: Xlib's default IO-error handler exit(1)'s the process — an X-server
 * restart/crash mid-session permanently killed the presenter AND bypassed the
 * cleanup path (dead socket, stale STATE_HDR), despite the design comment below.
 * Install an IO handler that flips the same stop flag the signal path uses so the
 * main loop exits through its normal cleanup path. R14 (audit CD-5): the handler
 * also raises g_x_io_dead, and every subsequent X call site (event drain, damage
 * commit, teardown) re-checks that flag — Xlib tolerates the handler returning,
 * but each extra call on the dead connection would just re-enter this handler. */
static int x_io_error_handler(Display *d) {
    (void)d;
    tlog("ERR X11 connection lost (IO error) — stopping presenter for clean exit");
    g_x_io_dead = 1;
    g_running = 0;
    return 0;
}

/* Transient protocol errors (BadWindow/BadDrawable from vanished popups etc.) must never kill the presenter. */
static int x_nonfatal_error_handler(Display *d, XErrorEvent *ev) {
    char msg[96];
    msg[0] = '\0';
    XGetErrorText(d, ev->error_code, msg, (int)sizeof(msg));
    tlog("WARN X11 error ignored: %s req=%u minor=%u res=0x%lx", msg,
         (unsigned)ev->request_code, (unsigned)ev->minor_code, (unsigned long)ev->resourceid);
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 2 && (strcmp(argv[1], "--version") == 0 || strcmp(argv[1], "-V") == 0)) {
        printf("entropic-presentd-v2\n");
        return 0;
    }

    g_boot_ns = now_ns();
    if (argc < 4) {
        fprintf(stderr, "usage: %s <display> <xwd_fb> <sock_path> [initial_hz]\n", argv[0]);
        return 2;
    }
    const char *disp_name = argv[1];
    const char *xwd_path  = argv[2];
    const char *sock_path = NULL;
    uint32_t refresh_hz   = 60u;

    if (argc >= 5 && strstr(argv[3], ".ring") != NULL) {
        sock_path = argv[4];
        if (argc >= 6 && atoi(argv[5]) > 0) refresh_hz = (uint32_t)atoi(argv[5]);
    } else {
        sock_path = argv[3];
        if (argc >= 5 && atoi(argv[4]) > 0) refresh_hz = (uint32_t)atoi(argv[4]);
    }
    if (refresh_hz < 30u) refresh_hz = 60u;
    if (refresh_hz > 240u) refresh_hz = 240u;

    signal(SIGPIPE, SIG_IGN);
    /* R15 (audit F-43): glibc signal() installs BSD semantics (SA_RESTART) — the main
     * poll runs with timeout −1 whenever the desktop is idle (the 0%-CPU design goal),
     * so a session-shutdown SIGTERM was swallowed by an auto-restarted poll and the
     * process hung until the supervisor escalated. CW-10 fixed this in wl-presentd
     * with sigaction/ no SA_RESTART; apply the same here so EINTR breaks the poll. */
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_signal;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);

    tlog("BOOT pid=%d disp=%s xwd=%s sock=%s hz=%u", (int)getpid(), disp_name, xwd_path, sock_path, refresh_hz);

    if (sizeof(CtrlHeader) != 128u || sizeof(PresentPacket) != 96u) {
        tlog("ERR ABI struct size mismatch (%zu / %zu)", sizeof(CtrlHeader), sizeof(PresentPacket));
        return 2;
    }

    XSetErrorHandler(x_nonfatal_error_handler);
    XSetIOErrorHandler(x_io_error_handler);
    tlog("STEP1 XOpenDisplay(%s)...", disp_name);
    Display *dpy = NULL;
    for (int i = 0; i < 80 && g_running; i++) {
        dpy = XOpenDisplay(disp_name);
        if (dpy) {
            tlog("STEP1 OK XOpenDisplay(%s) attempt=%d fd=%d", disp_name, i + 1, ConnectionNumber(dpy));
            break;
        }
        if (i == 0 || i == 25 || i == 50) {
            tlog("STEP1 retry=%d XOpenDisplay(%s)=NULL errno=%d(%s)", i + 1, disp_name, errno, strerror(errno));
        }
        usleep(40000);
    }
    if (!dpy) {
        tlog("ERR XOpenDisplay(%s) failed after retries", disp_name);
        return 1;
    }

    tlog("STEP2 open XWD(%s)...", xwd_path);
    int xwd_fd = -1;
    struct stat xwd_st;
    uint32_t fb_w = 0u, fb_h = 0u, fb_bpp = 0u, fb_stride = 0u, fb_fmt = FMT_BGRX8888;
    size_t xwd_map_size = 0u, xwd_pix_off = 0u;

    for (int i = 0; i < 80 && g_running; i++) {
        xwd_fd = open(xwd_path, O_RDONLY | O_CLOEXEC);
        if (xwd_fd >= 0 && fstat(xwd_fd, &xwd_st) == 0 && (size_t)xwd_st.st_size >= sizeof(XWDFileHeader)) {
            XWDFileHeader xhdr;
            if (pread(xwd_fd, &xhdr, sizeof(xhdr), 0) == (ssize_t)sizeof(xhdr)) {
                uint32_t ver   = ntohl(xhdr.file_version);
                uint32_t hsz   = ntohl(xhdr.header_size);
                uint32_t nc    = ntohl(xhdr.ncolors);
                fb_w           = ntohl(xhdr.pixmap_width);
                fb_h           = ntohl(xhdr.pixmap_height);
                fb_bpp         = ntohl(xhdr.bits_per_pixel);
                fb_stride      = ntohl(xhdr.bytes_per_line);
                uint32_t rmask = ntohl(xhdr.red_mask);
                fb_fmt         = (rmask == 0x00FF0000u) ? FMT_BGRX8888 : FMT_RGBX8888;
                xwd_pix_off    = (size_t)hsz + (size_t)nc * (size_t)sz_XWDColor;
                size_t needed  = xwd_pix_off + (size_t)fb_stride * (size_t)fb_h;
                /* A7: XWD geometry must fit the uint16 tile range (the dmabuf relay's D18 rule) —
                 * a width of 65536+ would wrap tiles_mark_full's uint16 casts to an empty tile. */
                if (ver == XWD_FILE_VERSION && fb_bpp == 32u && fb_w > 0u && fb_h > 0u &&
                    fb_w <= 0xFFFFu && fb_h <= 0xFFFFu && fb_stride >= 4u * fb_w &&
                    (size_t)xwd_st.st_size >= needed) {
                    xwd_map_size = needed;
                    tlog("STEP2 OK XWD %ux%u bpp=%u stride=%u off=%zu size=%lld",
                         fb_w, fb_h, fb_bpp, fb_stride, xwd_pix_off, (long long)xwd_st.st_size);
                    break;
                }
                if (i == 0 || i == 25) {
                    tlog("STEP2 retry=%d header mismatch ver=%u bpp=%u %ux%u st=%lld needed=%zu",
                         i + 1, ver, fb_bpp, fb_w, fb_h, (long long)xwd_st.st_size, needed);
                }
            }
            close(xwd_fd);
            xwd_fd = -1;
        } else {
            if (i == 0 || i == 25) {
                tlog("STEP2 retry=%d open(%s) fd=%d errno=%d(%s)", i + 1, xwd_path, xwd_fd, errno, strerror(errno));
            }
            if (xwd_fd >= 0) {
                close(xwd_fd);
                xwd_fd = -1;
            }
        }
        usleep(40000);
    }
    if (xwd_fd < 0) {
        tlog("ERR Failed opening/validating XWD arena %s", xwd_path);
        XCloseDisplay(dpy);
        return 1;
    }

    const char *ctrl_kind = "none";
    int ctrl_fd = create_ctrl_arena(CTRL_TOTAL_BYTES, &ctrl_kind);
    if (ctrl_fd < 0) {
        tlog("ERR Failed creating control arena: errno=%d(%s)", errno, strerror(errno));
        close(xwd_fd);
        XCloseDisplay(dpy);
        return 1;
    }
    uint8_t *ctrl_base = (uint8_t *)mmap(NULL, CTRL_TOTAL_BYTES, PROT_READ | PROT_WRITE, MAP_SHARED, ctrl_fd, 0);
    if (ctrl_base == MAP_FAILED) {
        tlog("ERR Failed mmap control arena (%s): errno=%d(%s)", ctrl_kind, errno, strerror(errno));
        close(ctrl_fd);
        close(xwd_fd);
        XCloseDisplay(dpy);
        return 1;
    }
    memset(ctrl_base, 0, CTRL_TOTAL_BYTES);
    tlog("STEP3 OK ctrl_arena kind=%s fd=%d bytes=%u", ctrl_kind, ctrl_fd, CTRL_TOTAL_BYTES);

    int srv_fd = make_server_socket(sock_path);
    if (srv_fd < 0) {
        tlog("ERR Failed display socket %s: errno=%d(%s)", sock_path, errno, strerror(errno));
        return 1;
    }
    tlog("STEP4 OK display socket bound %s fd=%d", sock_path, srv_fd);

    const char *dmabuf_sock_path = getenv("ENTROPIC_DMABUF_SOCK");
    if (!dmabuf_sock_path || !dmabuf_sock_path[0]) dmabuf_sock_path = DMABUF_SOCK_DEFAULT;
    int dma_srv_fd = make_server_socket(dmabuf_sock_path);
    if (dma_srv_fd < 0) {
        tlog("WARN dmabuf socket %s failed errno=%d(%s) (non-fatal)", dmabuf_sock_path, errno, strerror(errno));
    }

    Window root = DefaultRootWindow(dpy);
    int dmg_ev = 0, dmg_err = 0;
    int has_damage = XDamageQueryExtension(dpy, &dmg_ev, &dmg_err);
    Damage damage = has_damage ? XDamageCreate(dpy, root, XDamageReportNonEmpty) : None;

    int fix_ev = 0, fix_err = 0;
    int has_fixes = XFixesQueryExtension(dpy, &fix_ev, &fix_err);
    XserverRegion dmg_region = (has_damage && has_fixes) ? XFixesCreateRegion(dpy, NULL, 0) : None;
    if (has_fixes) {
        XFixesSelectCursorInput(dpy, root, XFixesDisplayCursorNotifyMask);
    }

    int xtest_ev = 0, xtest_err = 0, xtest_maj = 0, xtest_min = 0;
    int has_xtest = XTestQueryExtension(dpy, &xtest_ev, &xtest_err, &xtest_maj, &xtest_min);

    CtrlHeader *hdr = (CtrlHeader *)ctrl_base;
    hdr->magic           = CTRL_MAGIC;
    hdr->version         = CTRL_VERSION;
    hdr->width           = fb_w;
    hdr->height          = fb_h;
    hdr->stride          = fb_stride;
    hdr->format          = fb_fmt;
    hdr->pixel_offset    = (uint32_t)xwd_pix_off;
    hdr->map_bytes       = (uint32_t)xwd_map_size;
    hdr->host_refresh_hz = refresh_hz;
    hdr->transport_mode  = MODE_SHM_DIRECT;
    hdr->flags           = 1u | (has_damage ? 2u : 0u) | ((dma_srv_fd >= 0) ? 4u : 0u);
    if (has_fixes) update_cursor(dpy, hdr, ctrl_base);
    publish_state_snapshot(hdr);

    TileAccumulator pending;
    tiles_reset(&pending);
    tiles_mark_full(&pending, fb_w, fb_h);

    ClipboardState clip;
    clip_init(dpy, root, has_fixes, &clip);

    int client_fd     = -1;
    int dma_client_fd = -1;
    int x11_fd        = ConnectionNumber(dpy);
    /* D16: stream-safe 24-byte InputMsg ring (mirrors entropic-wl-presentd's hwc_rx) */
    uint8_t in_rx[1024];
    size_t in_rx_len = 0;
    uint64_t seq      = 0ull;
    uint64_t ack_seq  = 0ull;
    uint64_t last_emit_ns = 0ull;
    uint64_t frame_interval_ns = 1000000000ull / (uint64_t)refresh_hz;
    int cursor_hidden = 0;
    int damage_signaled = 1;

    tlog("READY %ux%u stride=%u fmt=%u vblank=%uHz xwd_off=%zu ctrl=%s dmg=%d fix=%d xtest=%d dmabuf=%d",
         fb_w, fb_h, fb_stride, fb_fmt, refresh_hz, xwd_pix_off, ctrl_kind,
         has_damage, has_fixes, has_xtest, (dma_srv_fd >= 0));

    while (g_running) {
        uint64_t t_now = now_ns();

        if (seq > ack_seq && (t_now - last_emit_ns) >= ACK_WATCHDOG_NS) {
            ack_seq = seq;
            hdr->ack_seq = ack_seq;
        }

        uint32_t in_flight = (seq > ack_seq) ? (uint32_t)(seq - ack_seq) : 0u;
        int has_work = (client_fd >= 0) && (pending.count > 0u || damage_signaled);
        int timeout_ms = -1;

        if (!has_damage && client_fd >= 0) {
            timeout_ms = 16;
        } else if (has_work) {
            if (in_flight >= MAX_IN_FLIGHT) {
                uint64_t elapsed = t_now - last_emit_ns;
                uint64_t wait_ns = (elapsed < ACK_WATCHDOG_NS) ? (ACK_WATCHDOG_NS - elapsed) : 1000000ull;
                timeout_ms = (int)(wait_ns / 1000000ull);
                if (timeout_ms < 1) timeout_ms = 1;
            } else {
                uint64_t next_due = last_emit_ns + frame_interval_ns;
                if (t_now >= next_due) {
                    timeout_ms = 0;
                } else {
                    uint64_t rem_ns = next_due - t_now;
                    timeout_ms = (int)((rem_ns + 500000ull) / 1000000ull);
                    if (timeout_ms < 1) timeout_ms = 1;
                }
            }
        }

        struct pollfd pfds[5];
        nfds_t nfds = 0;
        pfds[nfds].fd = x11_fd; pfds[nfds].events = POLLIN; pfds[nfds].revents = 0; nfds++;
        pfds[nfds].fd = srv_fd; pfds[nfds].events = POLLIN; pfds[nfds].revents = 0; nfds++;
        int idx_client = -1, idx_dma_srv = -1, idx_dma_cli = -1;
        if (client_fd >= 0) {
            idx_client = (int)nfds;
            pfds[nfds].fd = client_fd; pfds[nfds].events = POLLIN; pfds[nfds].revents = 0; nfds++;
        }
        if (dma_srv_fd >= 0) {
            idx_dma_srv = (int)nfds;
            pfds[nfds].fd = dma_srv_fd; pfds[nfds].events = POLLIN; pfds[nfds].revents = 0; nfds++;
        }
        if (dma_client_fd >= 0) {
            idx_dma_cli = (int)nfds;
            pfds[nfds].fd = dma_client_fd; pfds[nfds].events = POLLIN; pfds[nfds].revents = 0; nfds++;
        }

        int pr = poll(pfds, nfds, timeout_ms);
        if (pr < 0 && errno != EINTR) break;

        /* 1. Accept new Android :display HWC client and deliver (xwd_fd, ctrl_fd) via SCM_RIGHTS */
        if (pfds[1].revents & POLLIN) {
            int cfd = accept4(srv_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
            if (cfd >= 0) {
                if (client_fd >= 0) close(client_fd);
                client_fd = cfd;
                ack_seq = seq;
                in_rx_len = 0; /* D16: fresh client, fresh input framing */

                PresentPacket hello;
                memset(&hello, 0, sizeof(hello));
                hello.type   = PKT_HELLO_FDS;
                hello.seq    = seq;
                hello.width  = fb_w;
                hello.height = fb_h;
                hello.stride = fb_stride;
                hello.format = fb_fmt;
                int fds[2] = { xwd_fd, ctrl_fd };
                if (send_packet_with_fds(client_fd, &hello, fds, 2) != 0) {
                    tlog("ERR HELLO_FDS sendmsg failed errno=%d(%s)", errno, strerror(errno));
                    close(client_fd);
                    client_fd = -1;
                    in_rx_len = 0;
                } else {
                    tlog("CLIENT_ACCEPT fd=%d sent HELLO_FDS (xwd_fd=%d ctrl_fd=%d)", client_fd, xwd_fd, ctrl_fd);
                    if (has_fixes && !g_x_io_dead) {
                        update_cursor(dpy, hdr, ctrl_base);
                        PresentPacket cpkt;
                        memset(&cpkt, 0, sizeof(cpkt));
                        cpkt.type   = PKT_CURSOR_SHAPE;
                        cpkt.seq    = hdr->cursor_seq;
                        cpkt.width  = hdr->cursor_w;
                        cpkt.height = hdr->cursor_h;
                        /* R15 (audit F-42): a failed cursor-shape send left the client
                         * open with a possibly half-written 96-byte frame — the exact
                         * framing the host relies on. Treat it like a HELLO failure. */
                        if (send_packet_with_fds(client_fd, &cpkt, NULL, 0) != 0) {
                            tlog("CLIENT_DROP on cursor shape (post-HELLO) errno=%d(%s)", errno, strerror(errno));
                            close(client_fd);
                            client_fd = -1;
                            in_rx_len = 0;
                        }
                    }
                    tiles_mark_full(&pending, fb_w, fb_h);
                    damage_signaled = 1;
                    last_emit_ns = 0ull;
                }
            }
        }

        /* 2. Drain input + VSync credits from Android :display */
        if (idx_client >= 0 && client_fd >= 0 && (pfds[idx_client].revents & (POLLIN | POLLHUP | POLLERR))) {
            /* D16: a 24-byte InputMsg may legally arrive fragmented on SOCK_STREAM.
             * Buffer partial reads in a ring with a remainder memmove (the exact
             * framing entropic-wl-presentd uses) — discarding a partial read would
             * permanently desync input AND IN_FRAME_ACK credits. */
            while (1) {
                if (in_rx_len >= sizeof(in_rx)) in_rx_len = 0; /* only reachable on garbage */
                ssize_t r = recv(client_fd, in_rx + in_rx_len, sizeof(in_rx) - in_rx_len, MSG_DONTWAIT);
                if (r > 0) {
                    in_rx_len += (size_t)r;
                } else if (r == 0 || (r < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR)) {
                    close(client_fd);
                    client_fd = -1;
                    in_rx_len = 0;
                    break;
                } else {
                    if (r < 0 && errno == EINTR) continue;
                    break; /* EAGAIN: nothing more right now */
                }
                size_t off = 0;
                while (off + sizeof(InputMsg) <= in_rx_len) {
                    InputMsg in_msg;
                    memcpy(&in_msg, in_rx + off, sizeof(in_msg));
                    if (g_x_io_dead) {
                        /* R14 (audit CD-5): X connection is dead — drain queued client
                         * input without issuing further X calls; loop is exiting. */
                        off += sizeof(InputMsg);
                        continue;
                    }
                    if (in_msg.type == IN_MOUSE_MOVE) {
                        if (has_xtest) XTestFakeMotionEvent(dpy, -1, in_msg.a, in_msg.b, CurrentTime);
                        hdr->cursor_x = in_msg.a;
                        hdr->cursor_y = in_msg.b;
                        XFlush(dpy);
                    } else if (in_msg.type == IN_MOUSE_BUTTON) {
                        if (has_xtest) XTestFakeButtonEvent(dpy, (unsigned int)in_msg.a, in_msg.b ? True : False, CurrentTime);
                        XFlush(dpy);
                    } else if (in_msg.type == IN_KEY_EVENT) {
                        if (has_xtest) XTestFakeKeyEvent(dpy, (unsigned int)in_msg.a, in_msg.b ? True : False, CurrentTime);
                        XFlush(dpy);
                    } else if (in_msg.type == IN_FULL_REFRESH) {
                        tiles_mark_full(&pending, fb_w, fb_h);
                        damage_signaled = 1;
                    } else if (in_msg.type == IN_HIDE_CURSOR && has_fixes) {
                        if (in_msg.a && !cursor_hidden) {
                            XFixesHideCursor(dpy, root);
                            cursor_hidden = 1;
                        } else if (!in_msg.a && cursor_hidden) {
                            XFixesShowCursor(dpy, root);
                            cursor_hidden = 0;
                        }
                        XFlush(dpy);
                    } else if (in_msg.type == IN_SET_REFRESH_HZ) {
                        uint32_t hz = (in_msg.a >= 30 && in_msg.a <= 240) ? (uint32_t)in_msg.a : 60u;
                        refresh_hz = hz;
                        hdr->host_refresh_hz = hz;
                        frame_interval_ns = 1000000000ull / (uint64_t)hz;
                        publish_state_snapshot(hdr);
                    } else if (in_msg.type == IN_FRAME_ACK) {
                        uint64_t aseq = ((uint64_t)(uint32_t)in_msg.b << 32) | (uint64_t)(uint32_t)in_msg.a;
                        if (aseq > ack_seq) {
                            ack_seq = aseq;
                            hdr->ack_seq = ack_seq;
                        }
                    } else if (in_msg.type == IN_CLIPBOARD_SYNC) {
                        if (in_msg.a == 0) {
                            clip_load_from_android(dpy, &clip);
                        } else {
                            clip_request_linux_selection(dpy, &clip);
                        }
                    } else if (in_msg.type == IN_TYPE_TEXT) {
                        type_text_from_android(dpy, has_xtest); /* R14 (audit F-11/KB-3) */
                    }
                    off += sizeof(InputMsg);
                }
                if (off > 0) {
                    size_t rem = in_rx_len - off;
                    if (rem > 0) memmove(in_rx, in_rx + off, rem);
                    in_rx_len = rem;
                }
            }
        }

        /* 3. Optional direct KGSL/Vulkan DMA-BUF zero-CPU-copy relay */
        if (idx_dma_srv >= 0 && (pfds[idx_dma_srv].revents & POLLIN)) {
            int dfd = accept4(dma_srv_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
            if (dfd >= 0) {
                /* R15 (audit F-44): a new relay client preempting the old one must also
                 * drop the old client's partial stash — a half-received 32-byte msg plus
                 * its ≤2 stashed fds would otherwise complete with the NEW client's
                 * bytes and forward the OLD client's fds into the new client's commit. */
                if (dma_client_fd >= 0) {
                    close(dma_client_fd);
                    dmx_stash_reset();
                }
                dma_client_fd = dfd;
            }
        }
        if (idx_dma_cli >= 0 && dma_client_fd >= 0 && (pfds[idx_dma_cli].revents & (POLLIN | POLLHUP | POLLERR))) {
            DmabufClientMsg dmsg;
            int dfds[2] = { -1, -1 };
            int dfd_cnt = 0;
            int dm_rc = recv_dmabuf_packet(dma_client_fd, &dmsg, dfds, &dfd_cnt);
            if (dm_rc == 1) {
                /* R10-8: fragmented DmabufClientMsg — stash holds the head; retry on
                 * the next poll instead of dropping the transport to SHM. */
            } else if (dm_rc == 0) {
                if (dmsg.magic == DMABUF_CLIENT_MAGIC && dfd_cnt >= 1 && client_fd >= 0) {
                    /* D18: validate dimensions against the actual buffer BEFORE the uint16_t
                     * tile casts (65536 would wrap to an empty tile) and before the host
                     * imports the dma-buf with these extents. */
                    struct stat dst;
                    int have_stat = (fstat(dfds[0], &dst) == 0) ? 1 : 0;
                    int dims_ok = (dmsg.width > 0u && dmsg.height > 0u &&
                                   dmsg.width <= 0xFFFFu && dmsg.height <= 0xFFFFu &&
                                   dmsg.stride > 0u &&
                                   (!have_stat || (dst.st_size > 0 &&
                                    (uint64_t)dmsg.stride * (uint64_t)dmsg.height <= (uint64_t)dst.st_size))) ? 1 : 0;
                    if (!dims_ok) {
                        tlog("WARN dmabuf commit rejected: %ux%u stride=%u fd_size=%lld",
                             dmsg.width, dmsg.height, dmsg.stride,
                             have_stat ? (long long)dst.st_size : -1LL);
                    } else {
                        seq++;
                        hdr->transport_mode  = MODE_DMABUF_GPU;
                        hdr->dmabuf_fourcc   = dmsg.fourcc;
                        hdr->dmabuf_modifier = dmsg.modifier;
                        __atomic_store_n(&hdr->frame_seq, seq, __ATOMIC_RELEASE);

                        PresentPacket dpkt;
                        memset(&dpkt, 0, sizeof(dpkt));
                        dpkt.type       = PKT_DMABUF_COMMIT;
                        dpkt.rect_count = 1u;
                        dpkt.seq        = seq;
                        dpkt.width      = dmsg.width;
                        dpkt.height     = dmsg.height;
                        dpkt.stride     = dmsg.stride;
                        dpkt.format     = dmsg.fourcc;
                        dpkt.rects[0].x1 = 0u;
                        dpkt.rects[0].y1 = 0u;
                        dpkt.rects[0].x2 = (uint16_t)dmsg.width;
                        dpkt.rects[0].y2 = (uint16_t)dmsg.height;
                        if (send_packet_with_fds(client_fd, &dpkt, dfds, dfd_cnt) != 0 &&
                            errno != EAGAIN && errno != EWOULDBLOCK) {
                            tlog("CLIENT_DROP on dmabuf commit errno=%d(%s)", errno, strerror(errno));
                            close(client_fd);
                            client_fd = -1;
                            in_rx_len = 0;
                        }
                        last_emit_ns = now_ns();
                    }
                }
                for (int k = 0; k < dfd_cnt; k++) {
                    if (dfds[k] >= 0) close(dfds[k]);
                }
            } else {
                close(dma_client_fd);
                dma_client_fd = -1;
                hdr->transport_mode = MODE_SHM_DIRECT;
            }
        }

        /* 4. Drain X11 Damage, Cursor & Clipboard Selection events */
        while (!g_x_io_dead && XPending(dpy) > 0) {
            XEvent ev;
            XNextEvent(dpy, &ev);
            if (has_damage && ev.type == dmg_ev + XDamageNotify) {
                damage_signaled = 1;
            } else if (has_fixes && ev.type == fix_ev + XFixesCursorNotify) {
                update_cursor(dpy, hdr, ctrl_base);
                if (client_fd >= 0) {
                    PresentPacket cpkt;
                    memset(&cpkt, 0, sizeof(cpkt));
                    cpkt.type   = PKT_CURSOR_SHAPE;
                    cpkt.seq    = hdr->cursor_seq;
                    cpkt.width  = hdr->cursor_w;
                    cpkt.height = hdr->cursor_h;
                    /* R15 (audit F-42): same as the post-HELLO site — a failed send
                     * must close the client, never leave a desynced half-frame. */
                    if (send_packet_with_fds(client_fd, &cpkt, NULL, 0) != 0) {
                        tlog("CLIENT_DROP on cursor shape errno=%d(%s)", errno, strerror(errno));
                        close(client_fd);
                        client_fd = -1;
                        in_rx_len = 0;
                    }
                }
            } else if (has_fixes && ev.type == fix_ev + XFixesSelectionNotify) {
                XFixesSelectionNotifyEvent *sev = (XFixesSelectionNotifyEvent *)&ev;
                if (sev->selection == clip.atom_clipboard && sev->owner != None && sev->owner != clip.win) {
                    clip_request_linux_selection(dpy, &clip);
                }
            } else if (ev.type == SelectionRequest) {
                clip_handle_request(dpy, &clip, &ev.xselectionrequest);
            } else if (ev.type == SelectionNotify) {
                clip_handle_notify(dpy, &clip, &ev.xselection);
            }
        }

        /* 5. Event-driven VSync-paced multi-tile commit (zero guest memcpy!) */
        t_now = now_ns();
        in_flight = (seq > ack_seq) ? (uint32_t)(seq - ack_seq) : 0u;
        if (!has_damage && client_fd >= 0 && (t_now - last_emit_ns) >= frame_interval_ns) {
            tiles_mark_full(&pending, fb_w, fb_h);
        }

        if (client_fd >= 0 && in_flight < MAX_IN_FLIGHT && (t_now - last_emit_ns) >= frame_interval_ns) {
            if (damage_signaled && damage != None && !g_x_io_dead) {
                if (dmg_region != None) {
                    XDamageSubtract(dpy, damage, None, dmg_region);
                    int nrects = 0;
                    XRectangle *xr = XFixesFetchRegion(dpy, dmg_region, &nrects);
                    if (xr != NULL && nrects > 0) {
                        for (int i = 0; i < nrects; i++) {
                            tiles_add(&pending, xr[i].x, xr[i].y, xr[i].width, xr[i].height, fb_w, fb_h);
                        }
                    } else {
                        tiles_mark_full(&pending, fb_w, fb_h);
                    }
                    if (xr != NULL) XFree(xr);
                } else {
                    XDamageSubtract(dpy, damage, None, None);
                    tiles_mark_full(&pending, fb_w, fb_h);
                }
                damage_signaled = 0;
            }

            if (pending.count > 0u) {
                seq++;
                hdr->transport_mode = MODE_SHM_DIRECT;
                __atomic_store_n(&hdr->frame_seq, seq, __ATOMIC_RELEASE);

                PresentPacket fpkt;
                memset(&fpkt, 0, sizeof(fpkt));
                fpkt.type       = PKT_FRAME_COMMIT;
                fpkt.rect_count = pending.count;
                fpkt.seq        = seq;
                fpkt.width      = fb_w;
                fpkt.height     = fb_h;
                fpkt.stride     = fb_stride;
                fpkt.format     = fb_fmt;
                for (uint32_t i = 0; i < pending.count; i++) {
                    fpkt.rects[i] = pending.tiles[i];
                }

                if (send_packet_with_fds(client_fd, &fpkt, NULL, 0) == 0) {
                    if (seq == 1ull || seq == 5ull || seq == 30ull) {
                        tlog("COMMIT seq=%llu tiles=%u first=%u,%u->%u,%u hz=%u ack=%llu",
                             (unsigned long long)seq, pending.count,
                             pending.tiles[0].x1, pending.tiles[0].y1,
                             pending.tiles[0].x2, pending.tiles[0].y2,
                             refresh_hz, (unsigned long long)ack_seq);
                        publish_state_snapshot(hdr);
                    }
                    tiles_reset(&pending);
                    last_emit_ns = t_now;
                } else if (errno != EAGAIN && errno != EWOULDBLOCK) {
                    tlog("CLIENT_DROP on commit errno=%d(%s)", errno, strerror(errno));
                    close(client_fd);
                    client_fd = -1;
                    in_rx_len = 0;
                }
            }
        }
    }

    if (dma_client_fd >= 0) close(dma_client_fd);
    if (dma_srv_fd >= 0) {
        close(dma_srv_fd);
        unlink(dmabuf_sock_path);
    }
    if (client_fd >= 0) close(client_fd);
    close(srv_fd);
    unlink(sock_path);
    unlink(STATE_HDR_PATH);
    munmap(ctrl_base, CTRL_TOTAL_BYTES);
    close(ctrl_fd);
    close(xwd_fd);
    if (clip.buf) free(clip.buf);
    /* R14 (audit CD-5): once the connection died (IO-error handler fired) the X
     * teardown calls are skipped — each one would only re-enter the dead-
     * connection IO handler; process exit reclaims the socket fd regardless. */
    if (!g_x_io_dead) {
        if (clip.win != None) XDestroyWindow(dpy, clip.win);
        if (dmg_region != None) XFixesDestroyRegion(dpy, dmg_region);
        if (damage != None) XDamageDestroy(dpy, damage);
        XCloseDisplay(dpy);
    }
    return 0;
}
