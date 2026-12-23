#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <X11/Xlib.h>
#include <X11/XWDFile.h>
#include <X11/extensions/Xdamage.h>
#include <X11/extensions/Xfixes.h>
#include <X11/extensions/XTest.h>

#define RING_MAGIC       0x454E5452u
#define RING_VERSION     1u
#define RING_SLOTS       3u
#define CURSOR_MAX_DIM   64u
#define CURSOR_OFFSET    128u
#define SLOTS_OFFSET     20480u
#define FMT_BGRX8888     1u
#define FMT_RGBX8888     2u

#define MSG_FRAME        1u
#define MSG_CURSOR       2u
#define MSG_HEARTBEAT    3u

#define IN_MOUSE_MOVE    1u
#define IN_MOUSE_BUTTON  2u
#define IN_KEY_EVENT     3u
#define IN_FULL_REFRESH  4u
#define IN_HIDE_CURSOR   5u

typedef struct __attribute__((packed)) {
    uint32_t magic;
    uint32_t version;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t format;
    uint32_t slot_count;
    uint32_t slot_bytes;
    uint32_t active_slot;
    uint32_t target_fps;
    uint64_t frame_seq;
    uint32_t dirty_x;
    uint32_t dirty_y;
    uint32_t dirty_w;
    uint32_t dirty_h;
    uint32_t cursor_seq;
    uint32_t cursor_w;
    uint32_t cursor_h;
    uint32_t cursor_xhot;
    uint32_t cursor_yhot;
    int32_t  cursor_x;
    int32_t  cursor_y;
    uint32_t cursor_visible;
    uint32_t flags;
    uint32_t reserved[7];
} RingHeader;

typedef struct __attribute__((packed)) {
    uint32_t type;
    uint32_t slot;
    uint64_t seq;
    uint32_t dirty_x;
    uint32_t dirty_y;
    uint32_t dirty_w;
    uint32_t dirty_h;
} FrameMsg;

typedef struct __attribute__((packed)) {
    uint32_t type;
    int32_t  a;
    int32_t  b;
    int32_t  c;
    int32_t  d;
    int32_t  e;
} InputMsg;

typedef struct {
    int valid;
    uint32_t x1, y1, x2, y2;
} DirtyBox;

static volatile sig_atomic_t g_running = 1;

static void on_signal(int sig) {
    (void)sig;
    g_running = 0;
}

static uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static void dirty_reset(DirtyBox *b) {
    b->valid = 0;
    b->x1 = b->y1 = b->x2 = b->y2 = 0;
}

static void dirty_union(DirtyBox *b, uint32_t x, uint32_t y, uint32_t w, uint32_t h, uint32_t max_w, uint32_t max_h) {
    if (w == 0 || h == 0 || x >= max_w || y >= max_h) return;
    uint32_t x2 = x + w;
    uint32_t y2 = y + h;
    if (x2 > max_w) x2 = max_w;
    if (y2 > max_h) y2 = max_h;
    if (!b->valid) {
        b->valid = 1;
        b->x1 = x; b->y1 = y; b->x2 = x2; b->y2 = y2;
    } else {
        if (x < b->x1) b->x1 = x;
        if (y < b->y1) b->y1 = y;
        if (x2 > b->x2) b->x2 = x2;
        if (y2 > b->y2) b->y2 = y2;
    }
}

static void mark_all_full(DirtyBox slot_dirty[RING_SLOTS], DirtyBox *frame_dirty, uint32_t w, uint32_t h) {
    dirty_union(frame_dirty, 0, 0, w, h, w, h);
    for (uint32_t s = 0; s < RING_SLOTS; s++) {
        dirty_union(&slot_dirty[s], 0, 0, w, h, w, h);
    }
}

static void update_cursor(Display *dpy, RingHeader *hdr, uint8_t *ring_base) {
    XFixesCursorImage *ci = XFixesGetCursorImage(dpy);
    if (!ci) return;
    uint32_t cw = ci->width > CURSOR_MAX_DIM ? CURSOR_MAX_DIM : (uint32_t)ci->width;
    uint32_t ch = ci->height > CURSOR_MAX_DIM ? CURSOR_MAX_DIM : (uint32_t)ci->height;
    uint8_t *dst = ring_base + CURSOR_OFFSET;
    for (uint32_t y = 0; y < ch; y++) {
        const unsigned long *row = ci->pixels + (size_t)y * (size_t)ci->width;
        uint8_t *out = dst + (size_t)y * (size_t)cw * 4u;
        for (uint32_t x = 0; x < cw; x++) {
            uint32_t px = (uint32_t)row[x];
            out[x * 4u + 0u] = (uint8_t)((px >> 16) & 0xFFu);
            out[x * 4u + 1u] = (uint8_t)((px >> 8) & 0xFFu);
            out[x * 4u + 2u] = (uint8_t)(px & 0xFFu);
            out[x * 4u + 3u] = (uint8_t)((px >> 24) & 0xFFu);
        }
    }
    hdr->cursor_w = cw;
    hdr->cursor_h = ch;
    hdr->cursor_xhot = (uint32_t)ci->xhot;
    hdr->cursor_yhot = (uint32_t)ci->yhot;
    hdr->cursor_x = (int32_t)ci->x;
    hdr->cursor_y = (int32_t)ci->y;
    hdr->cursor_visible = (cw > 0 && ch > 0) ? 1u : 0u;
    __atomic_store_n(&hdr->cursor_seq, hdr->cursor_seq + 1u, __ATOMIC_RELEASE);
    XFree(ci);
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
        close(fd);
        return -1;
    }
    chmod(path, 0666);
    if (listen(fd, 4) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static void send_msg(int client_fd, const FrameMsg *msg) {
    if (client_fd < 0) return;
    ssize_t n = send(client_fd, msg, sizeof(*msg), MSG_NOSIGNAL | MSG_DONTWAIT);
    (void)n;
}

int main(int argc, char **argv) {
    if (argc < 5) {
        fprintf(stderr, "usage: %s <display> <xwd_fb> <ring_file> <sock_path> [fps]\n", argv[0]);
        return 2;
    }
    const char *disp_name = argv[1];
    const char *xwd_path  = argv[2];
    const char *ring_path = argv[3];
    const char *sock_path = argv[4];
    uint32_t target_fps = (argc >= 6 && atoi(argv[5]) > 0) ? (uint32_t)atoi(argv[5]) : 30u;
    if (target_fps > 60u) target_fps = 60u;
    const uint64_t frame_interval_ns = 1000000000ull / (uint64_t)target_fps;

    signal(SIGPIPE, SIG_IGN);
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);

    Display *dpy = NULL;
    for (int i = 0; i < 80 && g_running; i++) {
        dpy = XOpenDisplay(disp_name);
        if (dpy) break;
        usleep(50000);
    }
    if (!dpy) {
        fprintf(stderr, "[presentd] XOpenDisplay(%s) failed\n", disp_name);
        return 1;
    }

    int xwd_fd = -1;
    struct stat xwd_st;
    uint32_t fb_w = 0, fb_h = 0, fb_bpp = 0, fb_stride = 0, fb_fmt = FMT_BGRX8888;
    size_t xwd_map_size = 0, xwd_pix_off = 0;
    uint8_t *xwd_map = MAP_FAILED;

    for (int i = 0; i < 80 && g_running; i++) {
        xwd_fd = open(xwd_path, O_RDONLY | O_CLOEXEC);
        if (xwd_fd >= 0 && fstat(xwd_fd, &xwd_st) == 0 && (size_t)xwd_st.st_size >= sizeof(XWDFileHeader)) {
            XWDFileHeader hdr;
            if (pread(xwd_fd, &hdr, sizeof(hdr), 0) == (ssize_t)sizeof(hdr)) {
                uint32_t ver = ntohl(hdr.file_version);
                uint32_t hsz = ntohl(hdr.header_size);
                uint32_t nc  = ntohl(hdr.ncolors);
                fb_w      = ntohl(hdr.pixmap_width);
                fb_h      = ntohl(hdr.pixmap_height);
                fb_bpp    = ntohl(hdr.bits_per_pixel);
                fb_stride = ntohl(hdr.bytes_per_line);
                uint32_t rmask = ntohl(hdr.red_mask);
                fb_fmt = (rmask == 0x00FF0000u) ? FMT_BGRX8888 : FMT_RGBX8888;
                xwd_pix_off = (size_t)hsz + (size_t)nc * (size_t)sz_XWDColor;
                size_t needed = xwd_pix_off + (size_t)fb_stride * (size_t)fb_h;
                if (ver == XWD_FILE_VERSION && fb_bpp == 32u && fb_w > 0u && fb_h > 0u && (size_t)xwd_st.st_size >= needed) {
                    xwd_map_size = (size_t)xwd_st.st_size;
                    xwd_map = (uint8_t *)mmap(NULL, xwd_map_size, PROT_READ, MAP_SHARED, xwd_fd, 0);
                    if (xwd_map != MAP_FAILED) break;
                }
            }
            close(xwd_fd);
            xwd_fd = -1;
        }
        usleep(50000);
    }
    if (xwd_map == MAP_FAILED) {
        fprintf(stderr, "[presentd] Failed to mmap XWD framebuffer %s\n", xwd_path);
        XCloseDisplay(dpy);
        return 1;
    }
    const uint8_t *xwd_pixels = xwd_map + xwd_pix_off;

    uint32_t ring_stride = fb_w * 4u;
    uint32_t raw_slot_bytes = ring_stride * fb_h;
    uint32_t slot_bytes = (raw_slot_bytes + 4095u) & ~4095u;
    size_t ring_size = (size_t)SLOTS_OFFSET + (size_t)slot_bytes * (size_t)RING_SLOTS;

    int ring_fd = open(ring_path, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0666);
    if (ring_fd < 0 || ftruncate(ring_fd, (off_t)ring_size) != 0) {
        fprintf(stderr, "[presentd] Failed creating ring %s: %s\n", ring_path, strerror(errno));
        return 1;
    }
    chmod(ring_path, 0666);
    uint8_t *ring_base = (uint8_t *)mmap(NULL, ring_size, PROT_READ | PROT_WRITE, MAP_SHARED, ring_fd, 0);
    if (ring_base == MAP_FAILED) {
        fprintf(stderr, "[presentd] Failed mmap ring: %s\n", strerror(errno));
        return 1;
    }
    memset(ring_base, 0, SLOTS_OFFSET);

    int srv_fd = make_server_socket(sock_path);
    if (srv_fd < 0) {
        fprintf(stderr, "[presentd] Failed socket %s: %s\n", sock_path, strerror(errno));
        return 1;
    }

    Window root = DefaultRootWindow(dpy);
    int dmg_ev = 0, dmg_err = 0;
    int has_damage = XDamageQueryExtension(dpy, &dmg_ev, &dmg_err);
    Damage damage = has_damage ? XDamageCreate(dpy, root, XDamageReportBoundingBox) : None;

    int fix_ev = 0, fix_err = 0;
    int has_fixes = XFixesQueryExtension(dpy, &fix_ev, &fix_err);
    if (has_fixes) {
        XFixesSelectCursorInput(dpy, root, XFixesDisplayCursorNotifyMask);
    }

    int xtest_ev = 0, xtest_err = 0, xtest_maj = 0, xtest_min = 0;
    int has_xtest = XTestQueryExtension(dpy, &xtest_ev, &xtest_err, &xtest_maj, &xtest_min);

    RingHeader *hdr = (RingHeader *)ring_base;
    hdr->magic = RING_MAGIC;
    hdr->version = RING_VERSION;
    hdr->width = fb_w;
    hdr->height = fb_h;
    hdr->stride = ring_stride;
    hdr->format = fb_fmt;
    hdr->slot_count = RING_SLOTS;
    hdr->slot_bytes = slot_bytes;
    hdr->active_slot = 0u;
    hdr->target_fps = target_fps;
    hdr->flags = 1u | (has_damage ? 2u : 0u);
    if (has_fixes) update_cursor(dpy, hdr, ring_base);

    DirtyBox slot_dirty[RING_SLOTS];
    DirtyBox frame_dirty;
    for (uint32_t s = 0; s < RING_SLOTS; s++) dirty_reset(&slot_dirty[s]);
    dirty_reset(&frame_dirty);
    mark_all_full(slot_dirty, &frame_dirty, fb_w, fb_h);

    int client_fd = -1;
    int x11_fd = ConnectionNumber(dpy);
    uint32_t next_slot = 0u;
    uint64_t seq = 0ull;
    uint64_t next_tick_ns = now_ns();
    int cursor_hidden = 0;

    printf("[presentd] READY %ux%u fmt=%u fps=%u xwd_off=%zu ring_bytes=%zu damage=%d fixes=%d xtest=%d\n",
           fb_w, fb_h, fb_fmt, target_fps, xwd_pix_off, ring_size, has_damage, has_fixes, has_xtest);
    fflush(stdout);

    while (g_running) {
        uint64_t t_now = now_ns();
        int timeout_ms = 2;
        if (t_now < next_tick_ns) {
            uint64_t rem_ms = (next_tick_ns - t_now) / 1000000ull;
            timeout_ms = (rem_ms > 16ull) ? 16 : (int)rem_ms;
            if (timeout_ms < 1) timeout_ms = 1;
        } else {
            timeout_ms = 0;
        }

        struct pollfd pfds[3];
        nfds_t nfds = 2;
        pfds[0].fd = x11_fd; pfds[0].events = POLLIN; pfds[0].revents = 0;
        pfds[1].fd = srv_fd; pfds[1].events = POLLIN; pfds[1].revents = 0;
        if (client_fd >= 0) {
            pfds[2].fd = client_fd; pfds[2].events = POLLIN; pfds[2].revents = 0;
            nfds = 3;
        }
        int pr = poll(pfds, nfds, timeout_ms);
        if (pr < 0 && errno != EINTR) break;

        if (pfds[1].revents & POLLIN) {
            int cfd = accept4(srv_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
            if (cfd >= 0) {
                if (client_fd >= 0) close(client_fd);
                client_fd = cfd;
                mark_all_full(slot_dirty, &frame_dirty, fb_w, fb_h);
            }
        }

        if (client_fd >= 0 && nfds == 3 && (pfds[2].revents & (POLLIN | POLLHUP | POLLERR))) {
            InputMsg in_msg;
            while (1) {
                ssize_t r = recv(client_fd, &in_msg, sizeof(in_msg), MSG_DONTWAIT);
                if (r == (ssize_t)sizeof(in_msg)) {
                    if (has_xtest) {
                        if (in_msg.type == IN_MOUSE_MOVE) {
                            XTestFakeMotionEvent(dpy, -1, in_msg.a, in_msg.b, CurrentTime);
                            hdr->cursor_x = in_msg.a;
                            hdr->cursor_y = in_msg.b;
                        } else if (in_msg.type == IN_MOUSE_BUTTON) {
                            XTestFakeButtonEvent(dpy, (unsigned int)in_msg.a, in_msg.b ? True : False, CurrentTime);
                        } else if (in_msg.type == IN_KEY_EVENT) {
                            XTestFakeKeyEvent(dpy, (unsigned int)in_msg.a, in_msg.b ? True : False, CurrentTime);
                        }
                    }
                    if (in_msg.type == IN_FULL_REFRESH) {
                        mark_all_full(slot_dirty, &frame_dirty, fb_w, fb_h);
                    } else if (in_msg.type == IN_HIDE_CURSOR && has_fixes) {
                        if (in_msg.a && !cursor_hidden) {
                            XFixesHideCursor(dpy, root);
                            cursor_hidden = 1;
                        } else if (!in_msg.a && cursor_hidden) {
                            XFixesShowCursor(dpy, root);
                            cursor_hidden = 0;
                        }
                    }
                    XFlush(dpy);
                } else if (r == 0 || (r < 0 && errno != EAGAIN && errno != EWOULDBLOCK)) {
                    close(client_fd);
                    client_fd = -1;
                    break;
                } else {
                    break;
                }
            }
        }

        while (XPending(dpy) > 0) {
            XEvent ev;
            XNextEvent(dpy, &ev);
            if (has_damage && ev.type == dmg_ev + XDamageNotify) {
                XDamageNotifyEvent *dev = (XDamageNotifyEvent *)&ev;
                uint32_t dx = dev->area.x < 0 ? 0u : (uint32_t)dev->area.x;
                uint32_t dy = dev->area.y < 0 ? 0u : (uint32_t)dev->area.y;
                uint32_t dw = (uint32_t)dev->area.width;
                uint32_t dh = (uint32_t)dev->area.height;
                dirty_union(&frame_dirty, dx, dy, dw, dh, fb_w, fb_h);
                for (uint32_t s = 0; s < RING_SLOTS; s++) {
                    dirty_union(&slot_dirty[s], dx, dy, dw, dh, fb_w, fb_h);
                }
            } else if (has_fixes && ev.type == fix_ev + XFixesCursorNotify) {
                update_cursor(dpy, hdr, ring_base);
                FrameMsg cmsg = { MSG_CURSOR, hdr->active_slot, hdr->cursor_seq, hdr->cursor_w, hdr->cursor_h, hdr->cursor_xhot, hdr->cursor_yhot };
                send_msg(client_fd, &cmsg);
            }
        }

        t_now = now_ns();
        if (t_now >= next_tick_ns) {
            next_tick_ns += frame_interval_ns;
            if (next_tick_ns + frame_interval_ns < t_now) {
                next_tick_ns = t_now + frame_interval_ns;
            }
            if (!has_damage) {
                mark_all_full(slot_dirty, &frame_dirty, fb_w, fb_h);
            }
            if (frame_dirty.valid) {
                if (damage != None) {
                    XDamageSubtract(dpy, damage, None, None);
                    XFlush(dpy);
                }
                uint32_t s = next_slot;
                uint8_t *dst_slot = ring_base + SLOTS_OFFSET + (size_t)s * (size_t)slot_bytes;
                DirtyBox *sd = &slot_dirty[s];
                if (sd->valid) {
                    uint32_t row_bytes = (sd->x2 - sd->x1) * 4u;
                    for (uint32_t y = sd->y1; y < sd->y2; y++) {
                        const uint8_t *src_row = xwd_pixels + (size_t)y * (size_t)fb_stride + (size_t)sd->x1 * 4u;
                        uint8_t *dst_row = dst_slot + (size_t)y * (size_t)ring_stride + (size_t)sd->x1 * 4u;
                        memcpy(dst_row, src_row, row_bytes);
                    }
                    dirty_reset(sd);
                }
                hdr->dirty_x = frame_dirty.x1;
                hdr->dirty_y = frame_dirty.y1;
                hdr->dirty_w = frame_dirty.x2 - frame_dirty.x1;
                hdr->dirty_h = frame_dirty.y2 - frame_dirty.y1;
                hdr->active_slot = s;
                seq++;
                __atomic_store_n(&hdr->frame_seq, seq, __ATOMIC_RELEASE);
                if (seq == 1ull || seq == 5ull) {
                    printf("[presentd] FRAME seq=%llu slot=%u dirty=%u,%u %ux%u\n",
                           (unsigned long long)seq, s, hdr->dirty_x, hdr->dirty_y, hdr->dirty_w, hdr->dirty_h);
                    fflush(stdout);
                }
                FrameMsg fmsg = { MSG_FRAME, s, seq, hdr->dirty_x, hdr->dirty_y, hdr->dirty_w, hdr->dirty_h };
                send_msg(client_fd, &fmsg);
                dirty_reset(&frame_dirty);
                next_slot = (s + 1u) % RING_SLOTS;
            }
        }
    }

    if (client_fd >= 0) close(client_fd);
    close(srv_fd);
    unlink(sock_path);
    munmap(ring_base, ring_size);
    close(ring_fd);
    munmap(xwd_map, xwd_map_size);
    close(xwd_fd);
    if (damage != None) XDamageDestroy(dpy, damage);
    XCloseDisplay(dpy);
    return 0;
}
