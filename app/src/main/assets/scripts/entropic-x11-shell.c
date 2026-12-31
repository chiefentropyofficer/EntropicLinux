#define _GNU_SOURCE
/*
 * EntropicLinux DATUM Pantheon X11 Shell & Lightweight WM (entropic-x11-shell)
 * ----------------------------------------------------------------------------
 * Pure C11 zero-dependency X11 split matching entropic-wl-presentd (Wayland split).
 *   - Speaks raw X11 wire protocol over /tmp/.X11-unix/X<n> (zero libX11/libxcb deps).
 *   - Compiles identically as a static aarch64-linux-musl binary OR on-device via gcc/clang.
 *   - Shares the exact DATUM design system via datum_tokens.h & datum_fonts.h:
 *       * Band 1 Wingpanel top spine (40dp phone / 54dp TV, NEVER covered):
 *         Applications left, dead-center tabular date & time, monochrome indicators right.
 *       * Band 2 flat ground field (zero desktop icons, zero gradients, zero shadows).
 *       * Plank centred bottom dock (0dp bottom weld, pinned apps + running pips + focus tick).
 *       * Welded L1 Applications sheet (1/3 width 320-420dp; 100% < 600dp), live search,
 *         .desktop parser, Esc / outside-click dismiss.
 *       * Optional EWMH-lite window management (SubstructureRedirect on root) keeping
 *         client windows inside the Wingpanel..Plank safe work area; degrades gracefully
 *         to panel+dock+launcher if another WM already holds SubstructureRedirect.
 *       * True 0.0% idle CPU via exact minute-aligned poll() timeout.
 *
 * Strictly zero raw hex color literals outside datum_tokens.h.
 */

#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include "datum_tokens.h"
#include "datum_fonts.h"

/* ==================== CONSTANTS & LIMITS ==================== */

#define MAX_APPS        256
#define MAX_WINS        64
#define MAX_DOCK_SLOTS  16
#define MAX_PINS        8

/* X11 event codes */
#define X_EV_KEY_PRESS         2
#define X_EV_BUTTON_PRESS      4
#define X_EV_BUTTON_RELEASE    5
#define X_EV_MOTION_NOTIFY     6
#define X_EV_ENTER_NOTIFY      7
#define X_EV_FOCUS_IN          9
#define X_EV_BUTTON_RELEASE    5
#define X_EV_EXPOSE            12
#define X_EV_CREATE_NOTIFY     16
#define X_EV_DESTROY_NOTIFY    17
#define X_EV_UNMAP_NOTIFY      18
#define X_EV_MAP_NOTIFY        19
#define X_EV_MAP_REQUEST       20
#define X_EV_REPARENT_NOTIFY   21
#define X_EV_CONFIGURE_NOTIFY  22
#define X_EV_CONFIGURE_REQUEST 23
#define X_EV_PROPERTY_NOTIFY   28

/* X11 event masks */
#define X_MASK_KEY_PRESS            (1u << 0)
#define X_MASK_BUTTON_PRESS         (1u << 2)
#define X_MASK_BUTTON_RELEASE       (1u << 3)
#define X_MASK_POINTER_MOTION       (1u << 6)
#define X_MASK_EXPOSURE             (1u << 15)
#define X_MASK_STRUCTURE_NOTIFY     (1u << 17)
#define X_MASK_SUBSTRUCTURE_NOTIFY  (1u << 19)
#define X_MASK_SUBSTRUCTURE_REDIR   (1u << 20)
#define X_MASK_FOCUS_CHANGE         (1u << 21)
#define X_MASK_PROPERTY_CHANGE      (1u << 22)

/* X11 CW attribute bits */
#define X_CW_BACK_PIXEL        (1u << 1)
#define X_CW_BORDER_PIXEL      (1u << 3)
#define X_CW_OVERRIDE_REDIRECT (1u << 9)
#define X_CW_EVENT_MASK        (1u << 11)

/* X11 ConfigureWindow value masks */
#define X_CFG_X            (1u << 0)
#define X_CFG_Y            (1u << 1)
#define X_CFG_WIDTH        (1u << 2)
#define X_CFG_HEIGHT       (1u << 3)
#define X_CFG_BORDER_WIDTH (1u << 4)
#define X_CFG_STACK_MODE   (1u << 6)

/* X11 Stack modes */
#define X_STACK_ABOVE 0

/* X11 Atoms (predefined) */
#define X_ATOM_STRING  31u
#define X_ATOM_WM_NAME 39u

/* ==================== DATA STRUCTURES ==================== */

typedef struct {
    char name[96];
    char exec[256];
    char category[48];
    bool is_terminal;
} AppEntry;

typedef struct {
    uint32_t wid;
    uint32_t frame_wid;
    uint32_t *title_pixels;
    int32_t title_w;
    bool title_dirty;
    int32_t x, y, w, h;
    int32_t saved_x, saved_y, saved_w, saved_h;
    bool mapped;
    bool minimized;
    bool maximized;
    bool override_redirect;
    char title[96];
} ClientWin;

typedef enum {
    XICON_DRAWER = 0,
    XICON_TERMINAL,
    XICON_FILES,
    XICON_WEB,
    XICON_EDIT,
    XICON_SETTINGS,
    XICON_MEDIA,
    XICON_APP
} XIconKind;

typedef struct {
    bool is_drawer;
    bool is_pin;
    int app_idx;
    uint32_t wid;
    int32_t x, y, w, h;
    XIconKind icon;
    char label[48];
} DockSlot;

typedef struct {
    uint32_t wid;
    int32_t x, y, w, h;
    uint32_t *pixels;
    bool dirty;
} SurfaceWin;

typedef struct {
    int fd;
    uint32_t rid_base;
    uint32_t rid_mask;
    uint32_t rid_next;
    uint32_t max_req_words;
    uint32_t root;
    uint32_t root_visual;
    uint8_t root_depth;
    int32_t scr_w;
    int32_t scr_h;
    uint16_t seq;
    uint32_t gc;
    bool wm_owner;
    uint8_t ev_buf[65536];
    size_t ev_len;
} XConn;

typedef struct {
    int is_tv;
    int is_paper;
    float density;
    const DatumPalette *pal;
    const DatumFontAtlas *f_t0;
    const DatumFontAtlas *f_t1;
    const DatumFontAtlas *f_t2;
    int32_t panel_h;
    int32_t dock_h;
    int32_t title_h;
    int32_t frame_border;
    int32_t dock_tile;
    int32_t sheet_w;
    int32_t sheet_base_w;

    XConn x;
    SurfaceWin panel;
    SurfaceWin dock;
    SurfaceWin sheet;

    bool sheet_open;
    bool sheet_max;
    char search[64];
    size_t search_len;
    int app_scroll;
    int hover_dock;
    int hover_app;
    bool hover_apps_btn;

    AppEntry apps[MAX_APPS];
    int app_count;
    int filtered[MAX_APPS];
    int filtered_count;

    ClientWin wins[MAX_WINS];
    int win_count;
    uint32_t focused_wid;

    uint32_t drag_frame_wid;
    int32_t drag_start_rx;
    int32_t drag_start_ry;
    int32_t drag_win_x;
    int32_t drag_win_y;

    DockSlot dock_slots[MAX_DOCK_SLOTS];
    int dock_count;

    int last_minute;
} ShellState;

static volatile sig_atomic_t g_running = 1;
static void on_sig(int s) { (void)s; g_running = 0; }

/* ==================== LOGGING & SMALL HELPERS ==================== */

static void slog(const char *fmt, ...) {
    va_list ap;
    fprintf(stderr, "[ENTROPIC:DATUM-X11] ");
    va_start(ap, fmt);
    vfprintf(stderr, fmt, ap);
    va_end(ap);
    fprintf(stderr, "\n");
    fflush(stderr);
}

static size_t pad4(size_t n) { return (n + 3u) & ~3u; }

static int parse_display_num(const char *disp) {
    if (!disp || !*disp) return 0;
    const char *c = strchr(disp, ':');
    if (!c) return 0;
    int n = atoi(c + 1);
    return (n >= 0 && n < 256) ? n : 0;
}

static uint32_t x_alloc_id(XConn *x) {
    uint32_t id = x->rid_base | (x->rid_next & x->rid_mask);
    x->rid_next++;
    return id;
}

/* ==================== X11 AUTH (MIT-MAGIC-COOKIE-1) ==================== */

static bool read_be16(int fd, uint16_t *out) {
    uint8_t b[2];
    if (read(fd, b, 2) != 2) return false;
    *out = (uint16_t)((b[0] << 8) | b[1]);
    return true;
}

static bool load_xauth(int disp_num, char *name_out, size_t *name_len, uint8_t *data_out, size_t *data_len) {
    *name_len = 0;
    *data_len = 0;
    char path[512];
    const char *env_xa = getenv("XAUTHORITY");
    if (env_xa && env_xa[0]) {
        snprintf(path, sizeof(path), "%s", env_xa);
    } else {
        const char *home = getenv("HOME");
        if (!home || !home[0]) return false;
        snprintf(path, sizeof(path), "%s/.Xauthority", home);
    }
    int fd = open(path, O_RDONLY);
    if (fd < 0) return false;

    char target_disp[16];
    snprintf(target_disp, sizeof(target_disp), "%d", disp_num);
    bool found = false;

    while (!found) {
        uint16_t family, alen, dlen, nlen, vlen;
        if (!read_be16(fd, &family)) break;
        if (!read_be16(fd, &alen)) break;
        if (alen > 256) break;
        char addr[257];
        if (alen > 0 && read(fd, addr, alen) != (ssize_t)alen) break;
        if (!read_be16(fd, &dlen) || dlen > 64) break;
        char disp[65];
        if (dlen > 0 && read(fd, disp, dlen) != (ssize_t)dlen) break;
        disp[dlen] = '\0';
        if (!read_be16(fd, &nlen) || nlen > 64) break;
        char name[65];
        if (nlen > 0 && read(fd, name, nlen) != (ssize_t)nlen) break;
        name[nlen] = '\0';
        if (!read_be16(fd, &vlen) || vlen > 64) break;
        uint8_t val[64];
        if (vlen > 0 && read(fd, val, vlen) != (ssize_t)vlen) break;

        if ((dlen == 0 || strcmp(disp, target_disp) == 0) && strcmp(name, "MIT-MAGIC-COOKIE-1") == 0) {
            memcpy(name_out, name, nlen);
            *name_len = nlen;
            memcpy(data_out, val, vlen);
            *data_len = vlen;
            found = true;
        }
    }
    close(fd);
    return found;
}

/* ==================== RAW X11 WIRE I/O ==================== */

static bool write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, p + off, len - off);
        if (n > 0) {
            off += (size_t)n;
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            struct pollfd pfd = { .fd = fd, .events = POLLOUT };
            if (poll(&pfd, 1, 2000) <= 0) return false;
        } else {
            return false;
        }
    }
    return true;
}

static bool read_all(int fd, void *buf, size_t len) {
    uint8_t *p = (uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        ssize_t n = read(fd, p + off, len - off);
        if (n > 0) {
            off += (size_t)n;
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else {
            return false;
        }
    }
    return true;
}

static uint16_t u16(const uint8_t *p) { return (uint16_t)(p[0] | (p[1] << 8)); }
static uint32_t u32(const uint8_t *p) { return (uint32_t)(p[0] | (p[1] << 8) | (p[2] << 16) | (p[3] << 24)); }
static int16_t  s16(const uint8_t *p) { return (int16_t)u16(p); }

static bool x_connect(XConn *x, const char *disp_str) {
    memset(x, 0, sizeof(*x));
    x->fd = -1;
    int disp_num = parse_display_num(disp_str);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return false;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof(addr.sun_path), "/tmp/.X11-unix/X%d", disp_num);
    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        close(fd);
        return false;
    }

    char aname[65] = {0};
    uint8_t adata[64] = {0};
    size_t anlen = 0, adlen = 0;
    load_xauth(disp_num, aname, &anlen, adata, &adlen);

    uint8_t req[256];
    memset(req, 0, sizeof(req));
    req[0] = 'l'; /* LSB first */
    req[2] = 11;  /* protocol major 11 */
    req[4] = 0;   /* minor 0 */
    req[6] = (uint8_t)(anlen & 0xFF);
    req[7] = (uint8_t)((anlen >> 8) & 0xFF);
    req[8] = (uint8_t)(adlen & 0xFF);
    req[9] = (uint8_t)((adlen >> 8) & 0xFF);
    size_t off = 12;
    if (anlen) { memcpy(req + off, aname, anlen); off += pad4(anlen); }
    if (adlen) { memcpy(req + off, adata, adlen); off += pad4(adlen); }
    if (!write_all(fd, req, off)) { close(fd); return false; }

    uint8_t hdr[8];
    if (!read_all(fd, hdr, 8)) { close(fd); return false; }
    uint16_t extra_words = u16(hdr + 6);
    size_t extra_bytes = (size_t)extra_words * 4u;
    if (hdr[0] != 1) {
        slog("X11 setup failed (status=%u)", hdr[0]);
        close(fd);
        return false;
    }
    uint8_t *setup = (uint8_t *)malloc(extra_bytes);
    if (!setup) { close(fd); return false; }
    if (!read_all(fd, setup, extra_bytes)) { free(setup); close(fd); return false; }

    /* Offsets relative to byte 8 (start of setup payload) */
    x->rid_base = u32(setup + 4);
    x->rid_mask = u32(setup + 8);
    uint16_t vendor_len = u16(setup + 16);
    uint8_t num_screens = setup[20];
    uint8_t num_formats = setup[21];
    x->max_req_words = u16(setup + 18);
    if (x->max_req_words < 256) x->max_req_words = 16384;

    size_t pos = 32u + pad4(vendor_len) + (size_t)num_formats * 8u;
    if (num_screens > 0 && pos + 40u <= extra_bytes) {
        const uint8_t *scr = setup + pos;
        x->root = u32(scr + 0);
        x->scr_w = (int32_t)u16(scr + 20);
        x->scr_h = (int32_t)u16(scr + 22);
        x->root_visual = u32(scr + 32);
        x->root_depth = scr[38];
    }
    free(setup);

    if (x->root == 0 || x->scr_w <= 0 || x->scr_h <= 0) {
        close(fd);
        return false;
    }
    x->fd = fd;
    x->rid_next = 1;
    int fl = fcntl(fd, F_GETFL, 0);
    if (fl >= 0) fcntl(fd, F_SETFL, fl | O_NONBLOCK);
    return true;
}

static bool x_send_req(XConn *x, const void *buf, size_t len) {
    x->seq++;
    return write_all(x->fd, buf, len);
}

static void x_create_gc(XConn *x) {
    uint32_t req[4];
    x->gc = x_alloc_id(x);
    req[0] = 55u | (4u << 16); /* CreateGC */
    req[1] = x->gc;
    req[2] = x->root;
    req[3] = 0u; /* value mask */
    x_send_req(x, req, sizeof(req));
}

static void x_change_attrs(XConn *x, uint32_t wid, uint32_t mask, const uint32_t *vals, uint32_t nvals) {
    uint32_t req[16];
    req[0] = 2u | ((3u + nvals) << 16); /* ChangeWindowAttributes */
    req[1] = wid;
    req[2] = mask;
    for (uint32_t i = 0; i < nvals; i++) req[3 + i] = vals[i];
    x_send_req(x, req, (3u + nvals) * 4u);
}

static uint32_t x_create_window(XConn *x, int32_t wx, int32_t wy, int32_t ww, int32_t wh,
                                uint32_t bg_pixel, bool override_redirect, uint32_t ev_mask) {
    uint32_t wid = x_alloc_id(x);
    uint32_t vals[3];
    uint32_t mask = 0;
    uint32_t nvals = 0;
    mask |= X_CW_BACK_PIXEL;        vals[nvals++] = bg_pixel;
    if (override_redirect) {
        mask |= X_CW_OVERRIDE_REDIRECT; vals[nvals++] = 1u;
    }
    mask |= X_CW_EVENT_MASK;        vals[nvals++] = ev_mask;

    uint32_t req[16];
    memset(req, 0, sizeof(req));
    req[0] = 1u | ((uint32_t)x->root_depth << 8) | ((8u + nvals) << 16); /* CreateWindow */
    req[1] = wid;
    req[2] = x->root;
    uint8_t *p = (uint8_t *)&req[3];
    p[0] = (uint8_t)(wx & 0xFF); p[1] = (uint8_t)((wx >> 8) & 0xFF);
    p[2] = (uint8_t)(wy & 0xFF); p[3] = (uint8_t)((wy >> 8) & 0xFF);
    p[4] = (uint8_t)(ww & 0xFF); p[5] = (uint8_t)((ww >> 8) & 0xFF);
    p[6] = (uint8_t)(wh & 0xFF); p[7] = (uint8_t)((wh >> 8) & 0xFF);
    p[8] = 0; p[9] = 0; /* border width */
    p[10] = 1; p[11] = 0; /* InputOutput */
    req[6] = x->root_visual;
    req[7] = mask;
    for (uint32_t i = 0; i < nvals; i++) req[8 + i] = vals[i];
    x_send_req(x, req, (8u + nvals) * 4u);
    return wid;
}

static void x_map_window(XConn *x, uint32_t wid) {
    uint32_t req[2] = { 8u | (2u << 16), wid }; /* MapWindow */
    x_send_req(x, req, sizeof(req));
}

static void x_unmap_window(XConn *x, uint32_t wid) {
    uint32_t req[2] = { 10u | (2u << 16), wid }; /* UnmapWindow */
    x_send_req(x, req, sizeof(req));
}

static void x_clear_window(XConn *x, uint32_t wid) {
    uint32_t req[4] = { 61u | (4u << 16), wid, 0u, 0u }; /* ClearArea full */
    x_send_req(x, req, sizeof(req));
}

static void x_set_input_focus(XConn *x, uint32_t wid) {
    uint32_t req[3] = { 42u | (2u << 8) | (3u << 16), wid, 0u }; /* revert-to Parent, CurrentTime */
    x_send_req(x, req, sizeof(req));
}

static void x_configure_window(XConn *x, uint32_t wid, uint32_t mask, const uint32_t *vals, uint32_t nvals) {
    uint32_t req[12];
    req[0] = 12u | ((3u + nvals) << 16); /* ConfigureWindow */
    req[1] = wid;
    req[2] = mask;
    for (uint32_t i = 0; i < nvals; i++) req[3 + i] = vals[i];
    x_send_req(x, req, (3u + nvals) * 4u);
}

static void x_raise_window(XConn *x, uint32_t wid) {
    uint32_t v = X_STACK_ABOVE;
    x_configure_window(x, wid, X_CFG_STACK_MODE, &v, 1);
}

static void x_destroy_window(XConn *x, uint32_t wid) {
    uint32_t req[2] = { 4u | (2u << 16), wid }; /* DestroyWindow */
    x_send_req(x, req, sizeof(req));
}

static void x_reparent_window(XConn *x, uint32_t child, uint32_t parent, int16_t px, int16_t py) {
    uint32_t req[4];
    req[0] = 7u | (4u << 16); /* ReparentWindow */
    req[1] = child;
    req[2] = parent;
    uint8_t *p = (uint8_t *)&req[3];
    p[0] = (uint8_t)(px & 0xFF); p[1] = (uint8_t)((px >> 8) & 0xFF);
    p[2] = (uint8_t)(py & 0xFF); p[3] = (uint8_t)((py >> 8) & 0xFF);
    x_send_req(x, req, sizeof(req));
}

static void x_kill_client(XConn *x, uint32_t wid) {
    uint32_t req[2] = { 113u | (2u << 16), wid }; /* KillClient */
    x_send_req(x, req, sizeof(req));
}

static bool x_query_wm_name(XConn *x, uint32_t wid, char *out, size_t out_cap) {
    if (!out || out_cap == 0) return false;
    out[0] = '\0';
    uint32_t req[6];
    req[0] = 20u | (6u << 16); /* GetProperty, delete=0 */
    req[1] = wid;
    req[2] = X_ATOM_WM_NAME;
    req[3] = X_ATOM_STRING;
    req[4] = 0u;   /* long offset */
    req[5] = 64u;  /* long length (256 bytes max) */
    if (!x_send_req(x, req, sizeof(req))) return false;

    /* Read packets until reply (1) or error (0), buffering interleaved events into x->ev_buf */
    uint8_t saved_evs[32 * 32];
    size_t saved_len = 0;
    bool got_name = false;
    for (int iter = 0; iter < 64; iter++) {
        struct pollfd pfd = { .fd = x->fd, .events = POLLIN };
        if (poll(&pfd, 1, 80) <= 0) break;
        uint8_t pkt[32];
        if (!read_all(x->fd, pkt, 32)) break;
        if (pkt[0] == 1u) { /* Reply */
            uint32_t extra_words = u32(pkt + 4);
            uint32_t val_len = u32(pkt + 16);
            size_t extra_bytes = (size_t)extra_words * 4u;
            uint8_t *extra = extra_bytes ? (uint8_t *)malloc(extra_bytes) : NULL;
            if (extra_bytes && extra) {
                if (read_all(x->fd, extra, extra_bytes) && val_len > 0) {
                    size_t n = val_len < extra_bytes ? val_len : extra_bytes;
                    if (n >= out_cap) n = out_cap - 1;
                    memcpy(out, extra, n);
                    out[n] = '\0';
                    got_name = true;
                }
            }
            free(extra);
            break;
        } else if (pkt[0] == 0u) { /* Error */
            break;
        } else { /* Event */
            if (saved_len + 32 <= sizeof(saved_evs)) {
                memcpy(saved_evs + saved_len, pkt, 32);
                saved_len += 32;
            }
        }
    }
    if (saved_len > 0 && x->ev_len + saved_len <= sizeof(x->ev_buf)) {
        memcpy(x->ev_buf + x->ev_len, saved_evs, saved_len);
        x->ev_len += saved_len;
    }
    return got_name;
}

static void x_put_image_chunked(XConn *x, uint32_t wid, const uint32_t *px, int32_t w, int32_t h) {
    if (!px || w <= 0 || h <= 0) return;
    size_t row_bytes = (size_t)w * 4u;
    size_t max_bytes = (size_t)x->max_req_words * 4u;
    if (max_bytes < 4096) max_bytes = 4096;
    if (max_bytes > 262144) max_bytes = 262144;
    size_t hdr_bytes = 24u;
    int32_t max_rows = (int32_t)((max_bytes - hdr_bytes) / row_bytes);
    if (max_rows < 1) max_rows = 1;

    uint8_t *buf = (uint8_t *)malloc(hdr_bytes + (size_t)max_rows * row_bytes);
    if (!buf) return;

    for (int32_t y = 0; y < h; y += max_rows) {
        int32_t ch = (y + max_rows <= h) ? max_rows : (h - y);
        size_t data_bytes = (size_t)ch * row_bytes;
        size_t total = hdr_bytes + data_bytes;
        uint32_t words = (uint32_t)(total / 4u);
        buf[0] = 72u; /* PutImage */
        buf[1] = 2u;  /* ZPixmap */
        buf[2] = (uint8_t)(words & 0xFF);
        buf[3] = (uint8_t)((words >> 8) & 0xFF);
        uint32_t *u = (uint32_t *)buf;
        u[1] = wid;
        u[2] = x->gc;
        buf[12] = (uint8_t)(w & 0xFF); buf[13] = (uint8_t)((w >> 8) & 0xFF);
        buf[14] = (uint8_t)(ch & 0xFF); buf[15] = (uint8_t)((ch >> 8) & 0xFF);
        buf[16] = 0; buf[17] = 0; /* dst x */
        buf[18] = (uint8_t)(y & 0xFF); buf[19] = (uint8_t)((y >> 8) & 0xFF); /* dst y */
        buf[20] = 0; /* left pad */
        buf[21] = x->root_depth;
        buf[22] = 0; buf[23] = 0;
        memcpy(buf + hdr_bytes, px + (size_t)y * (size_t)w, data_bytes);
        x_send_req(x, buf, total);
    }
    free(buf);
}

/* ==================== 2D DATUM RENDERING PRIMITIVES ==================== */

static void fb_fill(SurfaceWin *s, uint32_t c) {
    size_t n = (size_t)s->w * (size_t)s->h;
    for (size_t i = 0; i < n; i++) s->pixels[i] = c;
}

static void fb_rect(SurfaceWin *s, int32_t x, int32_t y, int32_t w, int32_t h, uint32_t c) {
    if (w <= 0 || h <= 0) return;
    int32_t x0 = x < 0 ? 0 : x;
    int32_t y0 = y < 0 ? 0 : y;
    int32_t x1 = x + w; if (x1 > s->w) x1 = s->w;
    int32_t y1 = y + h; if (y1 > s->h) y1 = s->h;
    for (int32_t yy = y0; yy < y1; yy++) {
        uint32_t *row = s->pixels + (size_t)yy * (size_t)s->w;
        for (int32_t xx = x0; xx < x1; xx++) row[xx] = c;
    }
}

static void fb_rect_blend(SurfaceWin *s, int32_t x, int32_t y, int32_t w, int32_t h, uint32_t argb) {
    if (w <= 0 || h <= 0) return;
    int32_t x0 = x < 0 ? 0 : x;
    int32_t y0 = y < 0 ? 0 : y;
    int32_t x1 = x + w; if (x1 > s->w) x1 = s->w;
    int32_t y1 = y + h; if (y1 > s->h) y1 = s->h;
    for (int32_t yy = y0; yy < y1; yy++) {
        uint32_t *row = s->pixels + (size_t)yy * (size_t)s->w;
        for (int32_t xx = x0; xx < x1; xx++) row[xx] = datum_blend_bgrx(row[xx], argb);
    }
}

static void fb_px(SurfaceWin *s, int32_t x, int32_t y, uint32_t c) {
    if (x >= 0 && y >= 0 && x < s->w && y < s->h) {
        s->pixels[(size_t)y * (size_t)s->w + (size_t)x] = c;
    }
}

static void fb_line(SurfaceWin *s, int32_t x0, int32_t y0, int32_t x1, int32_t y1, uint32_t c) {
    int32_t dx = abs(x1 - x0), sx = x0 < x1 ? 1 : -1;
    int32_t dy = -abs(y1 - y0), sy = y0 < y1 ? 1 : -1;
    int32_t err = dx + dy;
    for (;;) {
        fb_px(s, x0, y0, c);
        if (x0 == x1 && y0 == y1) break;
        int32_t e2 = 2 * err;
        if (e2 >= dy) { err += dy; x0 += sx; }
        if (e2 <= dx) { err += dx; y0 += sy; }
    }
}

static void fb_line_thick(SurfaceWin *s, int32_t x0, int32_t y0, int32_t x1, int32_t y1, int32_t t, uint32_t c) {
    if (t <= 1) { fb_line(s, x0, y0, x1, y1, c); return; }
    for (int32_t dy = 0; dy < t; dy++) {
        for (int32_t dx = 0; dx < t; dx++) {
            fb_line(s, x0 + dx, y0 + dy, x1 + dx, y1 + dy, c);
        }
    }
}

static void fb_rect_outline(SurfaceWin *s, int32_t x, int32_t y, int32_t w, int32_t h, uint32_t c) {
    if (w <= 0 || h <= 0) return;
    fb_rect(s, x, y, w, 1, c);
    fb_rect(s, x, y + h - 1, w, 1, c);
    fb_rect(s, x, y, 1, h, c);
    fb_rect(s, x + w - 1, y, 1, h, c);
}

static void fb_rect_outline_thick(SurfaceWin *s, int32_t x, int32_t y, int32_t w, int32_t h, int32_t t, uint32_t c) {
    if (w <= 0 || h <= 0) return;
    if (t <= 1) { fb_rect_outline(s, x, y, w, h, c); return; }
    fb_rect(s, x, y, w, t, c);
    fb_rect(s, x, y + h - t, w, t, c);
    fb_rect(s, x, y, t, h, c);
    fb_rect(s, x + w - t, y, t, h, c);
}

/* Window control: _ (minimize) */
static void fb_icon_min(SurfaceWin *s, int32_t cx, int32_t cy, int32_t sz, uint32_t c) {
    int32_t r = sz / 2;
    int32_t t = (sz >= 12) ? 2 : 1;
    fb_rect(s, cx - r, cy + r - t, r * 2 + 1, t, c);
}

/* Window control: ◳ (floating -> maximize) and ◱ (maximized -> restore) */
static void fb_icon_max(SurfaceWin *s, int32_t cx, int32_t cy, int32_t sz, uint32_t c, bool maximized) {
    int32_t r = sz / 2;
    if (r < 4) r = 4;
    int32_t t = (sz >= 12) ? 2 : 1;
    int32_t box = r * 2 + 1;
    int32_t x = cx - r;
    int32_t y = cy - r;
    fb_rect_outline_thick(s, x, y, box, box, t, c);
    int32_t q = r - t;
    if (q < 2) q = 2;
    if (!maximized) {
        /* ◳: top-right quadrant filled (expand to full size) */
        fb_rect(s, cx, y + t, q + 1, q + 1, c);
    } else {
        /* ◱: bottom-left quadrant filled (restore to floating/half size) */
        fb_rect(s, x + t, cy, q + 1, q + 1, c);
    }
}

/* Window control: × (close) */
static void fb_icon_close(SurfaceWin *s, int32_t cx, int32_t cy, int32_t sz, uint32_t c) {
    int32_t r = sz / 2;
    int32_t t = (sz >= 12) ? 2 : 1;
    fb_line_thick(s, cx - r, cy - r, cx + r - (t - 1), cy + r - (t - 1), t, c);
    fb_line_thick(s, cx + r - (t - 1), cy - r, cx - r, cy + r - (t - 1), t, c);
}

static XIconKind classify_app_icon(const char *name, const char *exec) {
    const char *n = name ? name : "";
    const char *e = exec ? exec : "";
    if (strcasestr(n, "term") || strcasestr(e, "term") || strcasestr(e, "foot") || strcasestr(e, "kitty") || strcasestr(e, "xterm")) return XICON_TERMINAL;
    if (strcasestr(n, "file") || strcasestr(n, "thunar") || strcasestr(n, "pcmanfm") || strcasestr(e, "nautilus")) return XICON_FILES;
    if (strcasestr(n, "web") || strcasestr(n, "browser") || strcasestr(e, "firefox") || strcasestr(e, "chromium") || strcasestr(e, "epiphany")) return XICON_WEB;
    if (strcasestr(n, "edit") || strcasestr(n, "note") || strcasestr(e, "mousepad") || strcasestr(e, "geany") || strcasestr(e, "kate")) return XICON_EDIT;
    if (strcasestr(n, "setting") || strcasestr(n, "pref") || strcasestr(n, "config") || strcasestr(e, "settings")) return XICON_SETTINGS;
    if (strcasestr(n, "media") || strcasestr(n, "audio") || strcasestr(n, "video") || strcasestr(n, "image") || strcasestr(n, "music")) return XICON_MEDIA;
    return XICON_APP;
}

static void fb_vector_icon(SurfaceWin *s, int32_t cx, int32_t cy, int32_t sz, XIconKind kind, uint32_t c) {
    int32_t r = sz / 2;
    if (r < 6) r = 6;
    int32_t t = (sz >= 16) ? 2 : 1;
    switch (kind) {
    case XICON_DRAWER: {
        int32_t cell = (sz >= 20) ? 4 : 3;
        int32_t gap = (sz >= 20) ? 3 : 2;
        int32_t total = cell * 3 + gap * 2;
        int32_t ox = cx - total / 2;
        int32_t oy = cy - total / 2;
        for (int gy = 0; gy < 3; gy++) {
            for (int gx = 0; gx < 3; gx++) {
                fb_rect(s, ox + gx * (cell + gap), oy + gy * (cell + gap), cell, cell, c);
            }
        }
        break;
    }
    case XICON_TERMINAL:
        fb_rect_outline_thick(s, cx - r, cy - r + 2, r * 2 + 1, r * 2 - 3, t, c);
        fb_line_thick(s, cx - r + 4, cy - 3, cx - 1, cy, t, c);
        fb_line_thick(s, cx - 1, cy, cx - r + 4, cy + 3, t, c);
        fb_rect(s, cx + 1, cy + 3, r - 4, t, c);
        break;
    case XICON_FILES:
        fb_rect_outline_thick(s, cx - r, cy - r + 4, r * 2 + 1, r * 2 - 5, t, c);
        fb_rect(s, cx - r, cy - r + 2, r, 3, c);
        break;
    case XICON_WEB:
        fb_rect_outline_thick(s, cx - r + 1, cy - r + 1, r * 2 - 1, r * 2 - 1, t, c);
        fb_rect(s, cx - r + 1, cy - t / 2, r * 2 - 1, t, c);
        fb_rect(s, cx - t / 2, cy - r + 1, t, r * 2 - 1, c);
        break;
    case XICON_EDIT:
        fb_rect_outline_thick(s, cx - r + 2, cy - r + 1, r * 2 - 3, r * 2 - 1, t, c);
        fb_rect(s, cx - r + 5, cy - 3, r * 2 - 9, t, c);
        fb_rect(s, cx - r + 5, cy, r * 2 - 9, t, c);
        fb_rect(s, cx - r + 5, cy + 3, r - 2, t, c);
        break;
    case XICON_SETTINGS:
        fb_rect_outline_thick(s, cx - r + 2, cy - r + 2, r * 2 - 3, r * 2 - 3, t, c);
        fb_rect_outline_thick(s, cx - 3, cy - 3, 7, 7, t, c);
        fb_rect(s, cx - 2, cy - r, 4, 2, c);
        fb_rect(s, cx - 2, cy + r - 1, 4, 2, c);
        break;
    case XICON_MEDIA:
        fb_rect_outline_thick(s, cx - r, cy - r + 2, r * 2 + 1, r * 2 - 3, t, c);
        fb_line_thick(s, cx - 3, cy - 4, cx + 4, cy, t, c);
        fb_line_thick(s, cx + 4, cy, cx - 3, cy + 4, t, c);
        fb_line_thick(s, cx - 3, cy - 4, cx - 3, cy + 4, t, c);
        break;
    case XICON_APP:
    default:
        fb_rect_outline_thick(s, cx - r + 2, cy - r + 2, r * 2 - 3, r * 2 - 3, t, c);
        fb_rect(s, cx - r + 2, cy - r + 2, r * 2 - 3, 4, c);
        break;
    }
}

static void fb_text(SurfaceWin *s, const DatumFontAtlas *font, int32_t x, int32_t baseline_y,
                    const char *utf8, uint32_t fg, int32_t max_w) {
    if (!font || !utf8) return;
    int32_t pen_x = x;
    int32_t limit = max_w > 0 ? (x + max_w) : s->w;
    const char *p = utf8;
    uint32_t cp;
    while ((cp = datum_utf8_next(&p)) != 0u) {
        const DatumGlyph *g = datum_font_find_glyph(font, cp);
        if (!g) continue;
        if (pen_x + g->advance > limit) break;
        const uint8_t *alpha = k_datum_font_alpha_pool + g->bitmap_offset;
        int32_t gx = pen_x + g->xoff;
        int32_t gy = baseline_y + g->yoff;
        for (uint16_t row = 0; row < g->height; row++) {
            int32_t py = gy + row;
            if (py < 0 || py >= s->h) continue;
            uint32_t *dst = s->pixels + (size_t)py * (size_t)s->w;
            for (uint16_t col = 0; col < g->width; col++) {
                int32_t px = gx + col;
                if (px < 0 || px >= s->w) continue;
                uint8_t a = alpha[(size_t)row * g->width + col];
                if (a) dst[px] = datum_blend_alpha_bgrx(dst[px], fg, a);
            }
        }
        pen_x += g->advance;
    }
}

/* ==================== .DESKTOP APP PARSER & LAUNCHER ==================== */

static void trim_crlf(char *s) {
    size_t n = strlen(s);
    while (n > 0 && (s[n - 1] == '\n' || s[n - 1] == '\r' || s[n - 1] == ' ' || s[n - 1] == '\t')) {
        s[--n] = '\0';
    }
}

static void strip_exec_field_codes(char *exec) {
    char out[256];
    size_t oi = 0;
    for (size_t i = 0; exec[i] && oi + 1 < sizeof(out); i++) {
        if (exec[i] == '%' && exec[i + 1]) {
            if (exec[i + 1] == '%') {
                out[oi++] = '%';
            }
            i++;
            continue;
        }
        out[oi++] = exec[i];
    }
    out[oi] = '\0';
    trim_crlf(out);
    snprintf(exec, 256, "%s", out);
}

static void scan_desktop_dir(ShellState *st, const char *dir_path) {
    DIR *d = opendir(dir_path);
    if (!d) return;
    struct dirent *de;
    while ((de = readdir(d)) != NULL && st->app_count < MAX_APPS) {
        size_t nl = strlen(de->d_name);
        if (nl < 9 || strcmp(de->d_name + nl - 8, ".desktop") != 0) continue;
        char fp[512];
        snprintf(fp, sizeof(fp), "%s/%s", dir_path, de->d_name);
        FILE *f = fopen(fp, "r");
        if (!f) continue;

        bool in_entry = false, no_display = false, is_app = false, is_term = false;
        char name[96] = {0}, exec[256] = {0}, cat[48] = {0};
        char line[512];
        while (fgets(line, sizeof(line), f)) {
            trim_crlf(line);
            if (line[0] == '[') {
                in_entry = (strcmp(line, "[Desktop Entry]") == 0);
                continue;
            }
            if (!in_entry) continue;
            if (strncmp(line, "Type=", 5) == 0) is_app = (strcmp(line + 5, "Application") == 0);
            else if (strncmp(line, "Name=", 5) == 0 && !name[0]) snprintf(name, sizeof(name), "%.*s", (int)sizeof(name) - 1, line + 5);
            else if (strncmp(line, "Exec=", 5) == 0 && !exec[0]) snprintf(exec, sizeof(exec), "%.*s", (int)sizeof(exec) - 1, line + 5);
            else if (strncmp(line, "NoDisplay=true", 14) == 0 || strncmp(line, "Hidden=true", 11) == 0) no_display = true;
            else if (strncmp(line, "Terminal=true", 13) == 0) is_term = true;
            else if (strncmp(line, "Categories=", 11) == 0 && !cat[0]) snprintf(cat, sizeof(cat), "%.*s", (int)sizeof(cat) - 1, line + 11);
        }
        fclose(f);
        if (!is_app || no_display || !name[0] || !exec[0]) continue;
        strip_exec_field_codes(exec);
        if (!exec[0]) continue;

        bool dup = false;
        for (int i = 0; i < st->app_count; i++) {
            if (strcasecmp(st->apps[i].name, name) == 0) { dup = true; break; }
        }
        if (dup) continue;

        AppEntry *a = &st->apps[st->app_count++];
        snprintf(a->name, sizeof(a->name), "%s", name);
        snprintf(a->exec, sizeof(a->exec), "%s", exec);
        snprintf(a->category, sizeof(a->category), "%s", cat);
        a->is_terminal = is_term;
    }
    closedir(d);
}

static int cmp_app(const void *pa, const void *pb) {
    const AppEntry *a = (const AppEntry *)pa;
    const AppEntry *b = (const AppEntry *)pb;
    return strcasecmp(a->name, b->name);
}

static void refilter_apps(ShellState *st) {
    st->filtered_count = 0;
    for (int i = 0; i < st->app_count; i++) {
        if (st->search_len == 0 || strcasestr(st->apps[i].name, st->search) != NULL) {
            st->filtered[st->filtered_count++] = i;
        }
    }
    if (st->app_scroll >= st->filtered_count) st->app_scroll = 0;
}

static void load_apps(ShellState *st) {
    st->app_count = 0;
    const char *home = getenv("HOME");
    if (home && home[0]) {
        char local_apps[512];
        snprintf(local_apps, sizeof(local_apps), "%s/.local/share/applications", home);
        scan_desktop_dir(st, local_apps);
    }
    scan_desktop_dir(st, "/usr/share/applications");
    scan_desktop_dir(st, "/usr/local/share/applications");
    if (st->app_count > 1) qsort(st->apps, (size_t)st->app_count, sizeof(AppEntry), cmp_app);
    refilter_apps(st);
}

static void launch_cmd(const char *cmd) {
    if (!cmd || !*cmd) return;
    pid_t pid = fork();
    if (pid == 0) {
        setsid();
        execl("/bin/sh", "sh", "-c", cmd, (char *)NULL);
        _exit(127);
    }
}

static void launch_app(const ShellState *st, int idx) {
    if (idx < 0 || idx >= st->app_count) return;
    const AppEntry *a = &st->apps[idx];
    if (a->is_terminal) {
        char cmd[384];
        snprintf(cmd, sizeof(cmd), "xfce4-terminal -e '%s' || x-terminal-emulator -e '%s' || xterm -e '%s'",
                 a->exec, a->exec, a->exec);
        launch_cmd(cmd);
    } else {
        launch_cmd(a->exec);
    }
}

static int find_pin_app(const ShellState *st, const char *const *keys, int nkeys) {
    for (int k = 0; k < nkeys; k++) {
        for (int i = 0; i < st->app_count; i++) {
            if (strcasestr(st->apps[i].name, keys[k]) || strcasestr(st->apps[i].exec, keys[k])) {
                return i;
            }
        }
    }
    return -1;
}

static void rebuild_dock_slots(ShellState *st) {
    st->dock_count = 0;
    if (st->dock_count < MAX_DOCK_SLOTS) {
        DockSlot *dr = &st->dock_slots[st->dock_count++];
        memset(dr, 0, sizeof(*dr));
        dr->is_drawer = true;
        dr->is_pin = false;
        dr->app_idx = -2;
        dr->wid = 0;
        dr->icon = XICON_DRAWER;
        snprintf(dr->label, sizeof(dr->label), "Apps");
    }
    static const char *const k_term[]   = { "terminal", "xfce4-terminal", "foot", "xterm" };
    static const char *const k_files[]  = { "thunar", "files", "pcmanfm", "nautilus" };
    static const char *const k_web[]    = { "firefox", "chromium", "epiphany", "web" };
    static const char *const k_edit[]   = { "mousepad", "geany", "kate", "editor" };
    static const struct { const char *const *keys; int n; const char *label; XIconKind icon; } k_pins[] = {
        { k_term,  4, "Term",  XICON_TERMINAL },
        { k_files, 4, "Files", XICON_FILES    },
        { k_web,   4, "Web",   XICON_WEB      },
        { k_edit,  4, "Edit",  XICON_EDIT     },
    };
    for (size_t i = 0; i < sizeof(k_pins) / sizeof(k_pins[0]) && st->dock_count < MAX_DOCK_SLOTS; i++) {
        int ai = find_pin_app(st, k_pins[i].keys, k_pins[i].n);
        if (ai >= 0) {
            DockSlot *ds = &st->dock_slots[st->dock_count++];
            memset(ds, 0, sizeof(*ds));
            ds->is_drawer = false;
            ds->is_pin = true;
            ds->app_idx = ai;
            ds->wid = 0;
            ds->icon = k_pins[i].icon;
            snprintf(ds->label, sizeof(ds->label), "%s", k_pins[i].label);
        }
    }
    for (int i = 0; i < st->win_count && st->dock_count < MAX_DOCK_SLOTS; i++) {
        if (!st->wins[i].mapped || st->wins[i].override_redirect) continue;
        DockSlot *ds = &st->dock_slots[st->dock_count++];
        memset(ds, 0, sizeof(*ds));
        ds->is_drawer = false;
        ds->is_pin = false;
        ds->app_idx = -1;
        ds->wid = st->wins[i].wid;
        ds->icon = classify_app_icon(st->wins[i].title, "");
        snprintf(ds->label, sizeof(ds->label), "%.10s",
                 st->wins[i].title[0] ? st->wins[i].title : "Window");
    }
}

static void layout_dock_window(ShellState *st) {
    rebuild_dock_slots(st);
    int32_t pad = datum_dp_px(6, st->density);
    int32_t gap = datum_dp_px(4, st->density);
    int32_t sep_extra = (st->dock_count > 1 && st->dock_slots[0].is_drawer) ? datum_dp_px(6, st->density) : 0;
    int32_t tile_w = datum_dp_px(st->is_tv ? 50 : 40, st->density);
    int count = st->dock_count > 0 ? st->dock_count : 1;
    int32_t new_w = pad * 2 + count * tile_w + (count - 1) * gap + sep_extra;
    if (new_w > st->x.scr_w) new_w = st->x.scr_w;
    int32_t new_x = (st->x.scr_w - new_w) / 2;
    int32_t new_y = st->x.scr_h - st->dock_h;

    if (st->dock.w != new_w || st->dock.x != new_x || st->dock.y != new_y) {
        st->dock.w = new_w;
        st->dock.x = new_x;
        st->dock.y = new_y;
        free(st->dock.pixels);
        st->dock.pixels = (uint32_t *)calloc((size_t)new_w * (size_t)st->dock_h, sizeof(uint32_t));
        uint32_t vals[4] = { (uint32_t)new_x, (uint32_t)new_y, (uint32_t)new_w, (uint32_t)st->dock_h };
        x_configure_window(&st->x, st->dock.wid, X_CFG_X | X_CFG_Y | X_CFG_WIDTH | X_CFG_HEIGHT, vals, 4);
    }
    int32_t cx = pad;
    for (int i = 0; i < st->dock_count; i++) {
        if (i == 1 && st->dock_slots[0].is_drawer) cx += sep_extra;
        st->dock_slots[i].x = cx;
        st->dock_slots[i].y = datum_dp_px(4, st->density);
        st->dock_slots[i].w = tile_w;
        st->dock_slots[i].h = st->dock_h - datum_dp_px(8, st->density);
        cx += tile_w + gap;
    }
    st->dock.dirty = true;
}

/* ==================== PANTHEON-UNDER-DATUM RENDERERS ==================== */

static void render_panel(ShellState *st) {
    SurfaceWin *s = &st->panel;
    if (!s->pixels) return;
    const DatumPalette *p = st->pal;
    int32_t rule = datum_dp_px(DATUM_RULE_STROKE_DP, st->density);
    int32_t tick = datum_dp_px(DATUM_TICK_STROKE_DP, st->density);
    int32_t pad_x = datum_dp_px(14, st->density);

    fb_fill(s, p->plate);
    fb_rect(s, 0, s->h - rule, s->w, rule, p->rule);

    /* Left: Applications button */
    const char *apps_lbl = "Applications";
    int32_t aw = datum_font_measure_utf8(st->f_t1, apps_lbl) + pad_x * 2;
    if (st->sheet_open) {
        fb_rect_blend(s, 0, 0, aw, s->h - rule, p->signal_wash);
        fb_rect(s, 0, s->h - rule - tick, aw, tick, p->signal);
    } else if (st->hover_apps_btn) {
        fb_rect(s, 0, 0, aw, s->h - rule, p->plate_hover);
    }
    int32_t base_y = (s->h + st->f_t1->ascent - st->f_t1->descent) / 2;
    fb_text(s, st->f_t1, pad_x, base_y, apps_lbl, st->sheet_open ? p->ink : p->ink, aw);

    /* Center: dead-center tabular date & time */
    time_t now = time(NULL);
    struct tm tm;
    localtime_r(&now, &tm);
    st->last_minute = tm.tm_min;
    char clock_buf[64];
    strftime(clock_buf, sizeof(clock_buf), "%a %d %b  %H:%M", &tm);
    int32_t cw = datum_font_measure_utf8(st->f_t0, clock_buf);
    int32_t c_base = (s->h + st->f_t0->ascent - st->f_t0->descent) / 2;
    fb_text(s, st->f_t0, (s->w - cw) / 2, c_base, clock_buf, p->ink, cw + 4);

    /* Right: Entropic Datum label */
    const char *badge = "Entropic Datum";
    int32_t bw = datum_font_measure_utf8(st->f_t0, badge);
    fb_text(s, st->f_t0, s->w - bw - pad_x, c_base, badge, p->ink_secondary, bw + 4);

    x_put_image_chunked(&st->x, s->wid, s->pixels, s->w, s->h);
    s->dirty = false;
}

static void render_dock(ShellState *st) {
    SurfaceWin *s = &st->dock;
    if (!s->pixels) return;
    const DatumPalette *p = st->pal;
    int32_t rule = datum_dp_px(DATUM_RULE_STROKE_DP, st->density);
    int32_t tick = datum_dp_px(DATUM_TICK_STROKE_DP, st->density);
    int32_t icon_sz = datum_dp_px(st->is_tv ? 22 : 18, st->density);

    fb_fill(s, p->plate);
    /* Top, left, right rules; 0dp bottom weld */
    fb_rect(s, 0, 0, s->w, rule, p->rule_active);
    fb_rect(s, 0, 0, rule, s->h, p->rule);
    fb_rect(s, s->w - rule, 0, rule, s->h, p->rule);

    for (int i = 0; i < st->dock_count; i++) {
        const DockSlot *ds = &st->dock_slots[i];
        bool focused = (ds->is_drawer && st->sheet_open) || (!ds->is_drawer && !ds->is_pin && ds->wid == st->focused_wid);
        if (focused) {
            fb_rect_blend(s, ds->x, ds->y, ds->w, ds->h, p->signal_wash);
            fb_rect(s, ds->x + datum_dp_px(8, st->density), s->h - tick,
                    ds->w - datum_dp_px(16, st->density), tick, p->signal);
        } else if (i == st->hover_dock) {
            fb_rect(s, ds->x, ds->y, ds->w, ds->h, p->plate_hover);
        }
        /* Subtle hairline separator after the App Drawer icon */
        if (i == 1 && st->dock_slots[0].is_drawer) {
            fb_rect(s, ds->x - datum_dp_px(2, st->density), datum_dp_px(8, st->density),
                    rule, s->h - datum_dp_px(16, st->density), p->rule);
        }
        uint32_t ic = focused ? p->ink : (ds->is_drawer || ds->is_pin ? p->ink : p->ink_secondary);
        fb_vector_icon(s, ds->x + ds->w / 2, ds->y + ds->h / 2 - datum_dp_px(1, st->density), icon_sz, ds->icon, ic);
        if (!ds->is_drawer && !ds->is_pin && !focused) {
            int32_t pw = datum_dp_px(8, st->density);
            fb_rect(s, ds->x + (ds->w - pw) / 2, s->h - rule - tick, pw, rule, p->ink_secondary);
        }
    }

    x_put_image_chunked(&st->x, s->wid, s->pixels, s->w, s->h);
    s->dirty = false;
}

static void resize_sheet_window(ShellState *st) {
    int32_t target_w = st->sheet_max ? st->x.scr_w : st->sheet_base_w;
    int32_t target_h = st->x.scr_h - st->panel_h - st->dock_h;
    if (target_h < datum_dp_px(180, st->density)) target_h = st->x.scr_h - st->panel_h;
    if (st->sheet.w != target_w || st->sheet.h != target_h || st->sheet.y != st->panel_h) {
        st->sheet.x = 0;
        st->sheet.y = st->panel_h;
        st->sheet.w = target_w;
        st->sheet.h = target_h;
        free(st->sheet.pixels);
        st->sheet.pixels = (uint32_t *)calloc((size_t)target_w * (size_t)target_h, sizeof(uint32_t));
        uint32_t vals[4] = { 0, (uint32_t)st->panel_h, (uint32_t)target_w, (uint32_t)target_h };
        x_configure_window(&st->x, st->sheet.wid, X_CFG_X | X_CFG_Y | X_CFG_WIDTH | X_CFG_HEIGHT, vals, 4);
    }
    st->sheet.dirty = true;
}

static int sheet_cols(const ShellState *st) {
    if (st->sheet_max && st->x.scr_w >= datum_dp_px(620, st->density)) return 6;
    if (st->sheet.w >= datum_dp_px(480, st->density)) return 4;
    return 3;
}

static void render_sheet(ShellState *st) {
    SurfaceWin *s = &st->sheet;
    if (!s->pixels || !st->sheet_open) return;
    const DatumPalette *p = st->pal;
    int32_t rule = datum_dp_px(DATUM_RULE_STROKE_DP, st->density);
    int32_t pad = datum_dp_px(14, st->density);
    int32_t hdr_h = datum_dp_px(st->is_tv ? 44 : 36, st->density);
    int32_t btn_w = hdr_h;
    int32_t icon_sz = datum_dp_px(st->is_tv ? 10 : 8, st->density);

    fb_fill(s, p->plate);
    if (!st->sheet_max) {
        fb_rect(s, s->w - rule, 0, rule, s->h, p->rule_active);
    }
    fb_rect(s, 0, s->h - rule, s->w, rule, p->rule_active);

    /* 1. Clean Header Row: "Apps" left + top-right [ _ ] [ □ / half-size ] [ × ] */
    fb_rect(s, 0, hdr_h - rule, s->w, rule, p->rule);
    fb_text(s, st->f_t1, pad, (hdr_h + st->f_t1->ascent - st->f_t1->descent) / 2, "Apps", p->ink, s->w - btn_w * 3 - pad * 2);

    int32_t cy = hdr_h / 2;
    fb_rect(s, s->w - btn_w * 3, 0, rule, hdr_h - rule, p->rule);
    fb_icon_min(s, s->w - btn_w * 3 + btn_w / 2, cy, icon_sz, p->ink_secondary);

    fb_rect(s, s->w - btn_w * 2, 0, rule, hdr_h - rule, p->rule);
    fb_icon_max(s, s->w - btn_w * 2 + btn_w / 2, cy, icon_sz, p->ink_secondary, st->sheet_max);

    fb_rect(s, s->w - btn_w, 0, rule, hdr_h - rule, p->rule);
    fb_icon_close(s, s->w - btn_w / 2, cy, icon_sz, p->ink_secondary);

    /* 2. Single recessed search well */
    int32_t sb_y = hdr_h + pad;
    int32_t sb_h = datum_dp_px(32, st->density);
    fb_rect(s, pad, sb_y, s->w - pad * 2, sb_h, p->well);
    fb_rect_outline(s, pad, sb_y, s->w - pad * 2, sb_h, p->rule);
    const char *stxt = st->search_len > 0 ? st->search : "Search apps...";
    uint32_t scol = st->search_len > 0 ? p->ink : p->ink_secondary;
    fb_text(s, st->f_t1, pad + datum_dp_px(10, st->density),
            sb_y + (sb_h + st->f_t1->ascent - st->f_t1->descent) / 2,
            stxt, scol, s->w - pad * 2 - 20);

    /* 3. Clean monochrome vector icon grid */
    int cols = sheet_cols(st);
    int32_t grid_y = sb_y + sb_h + pad;
    int32_t grid_w = s->w - pad * 2;
    int32_t cell_w = grid_w / cols;
    int32_t cell_h = datum_dp_px(st->is_tv ? 92 : 76, st->density);
    int32_t g_icon_sz = datum_dp_px(st->is_tv ? 28 : 22, st->density);

    for (int i = st->app_scroll * cols; i < st->filtered_count; i++) {
        int rel = i - st->app_scroll * cols;
        int row = rel / cols;
        int col = rel % cols;
        int32_t cx = pad + col * cell_w;
        int32_t cy_cell = grid_y + row * cell_h;
        if (cy_cell + cell_h > s->h - pad) break;

        if (i == st->hover_app) {
            fb_rect(s, cx + 2, cy_cell + 2, cell_w - 4, cell_h - 4, p->plate_hover);
        }
        const AppEntry *a = &st->apps[st->filtered[i]];
        XIconKind kind = classify_app_icon(a->name, a->exec);
        fb_vector_icon(s, cx + cell_w / 2, cy_cell + cell_h / 2 - datum_dp_px(10, st->density), g_icon_sz, kind, p->ink);

        int32_t tw = datum_font_measure_utf8(st->f_t0, a->name);
        int32_t max_tw = cell_w - datum_dp_px(10, st->density);
        int32_t tx = cx + (cell_w - (tw < max_tw ? tw : max_tw)) / 2;
        if (tx < cx + 4) tx = cx + 4;
        fb_text(s, st->f_t0, tx, cy_cell + cell_h - datum_dp_px(14, st->density), a->name, p->ink, max_tw);
    }

    x_put_image_chunked(&st->x, s->wid, s->pixels, s->w, s->h);
    s->dirty = false;
}

static void toggle_sheet(ShellState *st, bool open) {
    if (st->sheet_open == open) return;
    st->sheet_open = open;
    if (open) {
        st->search[0] = '\0';
        st->search_len = 0;
        st->app_scroll = 0;
        st->hover_app = -1;
        load_apps(st);
        resize_sheet_window(st);
        x_map_window(&st->x, st->sheet.wid);
        x_raise_window(&st->x, st->sheet.wid);
        x_set_input_focus(&st->x, st->sheet.wid);
        st->sheet.dirty = true;
    } else {
        st->sheet_max = false;
        x_unmap_window(&st->x, st->sheet.wid);
    }
    st->panel.dirty = true;
    st->dock.dirty = true;
}

/* ==================== CLIENT WINDOW TRACKING & FRAMES ==================== */

static ClientWin *find_win(ShellState *st, uint32_t wid) {
    for (int i = 0; i < st->win_count; i++) {
        if (st->wins[i].wid == wid) return &st->wins[i];
    }
    return NULL;
}

static ClientWin *find_win_by_frame(ShellState *st, uint32_t frame_wid) {
    if (frame_wid == 0) return NULL;
    for (int i = 0; i < st->win_count; i++) {
        if (st->wins[i].frame_wid == frame_wid) return &st->wins[i];
    }
    return NULL;
}

static bool is_shell_win(const ShellState *st, uint32_t wid) {
    if (wid == st->panel.wid || wid == st->dock.wid || wid == st->sheet.wid) return true;
    for (int i = 0; i < st->win_count; i++) {
        if (st->wins[i].frame_wid == wid) return true;
    }
    return false;
}

static void render_client_titlebar(ShellState *st, ClientWin *cw) {
    if (!cw || cw->frame_wid == 0 || !cw->mapped || cw->minimized) return;
    int32_t fw = cw->w + st->frame_border * 2;
    int32_t th = st->title_h;
    if (fw <= 0 || th <= 0) return;
    if (cw->title_w != fw || !cw->title_pixels) {
        free(cw->title_pixels);
        cw->title_pixels = (uint32_t *)calloc((size_t)fw * (size_t)th, sizeof(uint32_t));
        cw->title_w = fw;
    }
    if (!cw->title_pixels) return;

    SurfaceWin s = { .wid = cw->frame_wid, .x = 0, .y = 0, .w = fw, .h = th, .pixels = cw->title_pixels, .dirty = false };
    const DatumPalette *p = st->pal;
    bool focused = (st->focused_wid == cw->wid);
    int32_t rule = datum_dp_px(DATUM_RULE_STROKE_DP, st->density);
    int32_t btn_w = th;
    int32_t icon_sz = datum_dp_px(st->is_tv ? 14 : 12, st->density);
    int32_t pad = datum_dp_px(10, st->density);
    uint32_t bg = focused ? p->plate : p->ground;
    uint32_t bcol = focused ? p->rule_active : p->rule;
    uint32_t ic_col = focused ? p->ink : p->ink_secondary;

    fb_fill(&s, bg);
    fb_rect(&s, 0, 0, fw, rule, bcol);
    fb_rect(&s, 0, 0, rule, th, bcol);
    fb_rect(&s, fw - rule, 0, rule, th, bcol);
    fb_rect(&s, 0, th - rule, fw, rule, p->rule);

    /* Left: window title */
    const char *title = cw->title[0] ? cw->title : "Window";
    int32_t max_tw = fw - btn_w * 3 - pad * 2;
    if (max_tw > 16) {
        int32_t base_y = (th + st->f_t0->ascent - st->f_t0->descent) / 2;
        fb_text(&s, st->f_t0, pad, base_y, title, focused ? p->ink : p->ink_secondary, max_tw);
    }

    /* Right: [ _ ] [ ◳ / ◱ ] [ × ] */
    int32_t cy = th / 2;
    fb_rect(&s, fw - btn_w * 3, rule, rule, th - rule * 2, p->rule);
    fb_icon_min(&s, fw - btn_w * 3 + btn_w / 2, cy, icon_sz, ic_col);

    fb_rect(&s, fw - btn_w * 2, rule, rule, th - rule * 2, p->rule);
    fb_icon_max(&s, fw - btn_w * 2 + btn_w / 2, cy, icon_sz, ic_col, cw->maximized);

    fb_rect(&s, fw - btn_w, rule, rule, th - rule * 2, p->rule);
    fb_icon_close(&s, fw - btn_w / 2, cy, icon_sz, ic_col);

    x_put_image_chunked(&st->x, cw->frame_wid, cw->title_pixels, fw, th);
    cw->title_dirty = false;
}

static void mark_all_titles_dirty(ShellState *st) {
    for (int i = 0; i < st->win_count; i++) {
        if (st->wins[i].frame_wid != 0) st->wins[i].title_dirty = true;
    }
}

static void set_client_frame_geometry(ShellState *st, ClientWin *cw, int32_t fx, int32_t fy, int32_t cw_w, int32_t cw_h) {
    int32_t b = st->frame_border;
    int32_t th = st->title_h;
    int32_t min_y = st->panel_h;
    int32_t work_h = st->x.scr_h - st->panel_h - st->dock_h;
    if (cw_w < 120) cw_w = 120;
    if (cw_h < 80) cw_h = 80;
    if (cw_w + b * 2 > st->x.scr_w) cw_w = st->x.scr_w - b * 2;
    if (cw_h + th + b > work_h) cw_h = work_h - th - b;
    if (cw_w < 120) cw_w = 120;
    if (cw_h < 80) cw_h = 80;
    if (fx < 0) fx = 0;
    if (fx + cw_w + b * 2 > st->x.scr_w) fx = st->x.scr_w - (cw_w + b * 2);
    if (fy < min_y) fy = min_y;
    if (fy + cw_h + th + b > st->x.scr_h - st->dock_h) fy = st->x.scr_h - st->dock_h - (cw_h + th + b);
    if (fy < min_y) fy = min_y;

    cw->x = fx; cw->y = fy; cw->w = cw_w; cw->h = cw_h;
    uint32_t fvals[4] = { (uint32_t)fx, (uint32_t)fy, (uint32_t)(cw_w + b * 2), (uint32_t)(cw_h + th + b) };
    x_configure_window(&st->x, cw->frame_wid, X_CFG_X | X_CFG_Y | X_CFG_WIDTH | X_CFG_HEIGHT, fvals, 4);
    uint32_t cvals[5] = { (uint32_t)b, (uint32_t)th, (uint32_t)cw_w, (uint32_t)cw_h, 0u };
    x_configure_window(&st->x, cw->wid, X_CFG_X | X_CFG_Y | X_CFG_WIDTH | X_CFG_HEIGHT | X_CFG_BORDER_WIDTH, cvals, 5);
    cw->title_dirty = true;
}

static void toggle_client_maximize(ShellState *st, ClientWin *cw) {
    if (!cw || cw->frame_wid == 0) return;
    int32_t b = st->frame_border;
    int32_t th = st->title_h;
    if (!cw->maximized) {
        cw->saved_x = cw->x;
        cw->saved_y = cw->y;
        cw->saved_w = cw->w;
        cw->saved_h = cw->h;
        cw->maximized = true;
        int32_t work_h = st->x.scr_h - st->panel_h - st->dock_h;
        set_client_frame_geometry(st, cw, 0, st->panel_h, st->x.scr_w - b * 2, work_h - th - b);
    } else {
        cw->maximized = false;
        set_client_frame_geometry(st, cw, cw->saved_x, cw->saved_y, cw->saved_w, cw->saved_h);
    }
    cw->title_dirty = true;
}

static void clamp_client_to_workarea(ShellState *st, uint32_t wid, int32_t wx, int32_t wy, int32_t ww, int32_t wh) {
    int32_t min_y = st->panel_h;
    int32_t max_h = st->x.scr_h - st->panel_h - st->dock_h;
    if (ww <= 0) ww = st->x.scr_w / 2;
    if (wh <= 0) wh = max_h / 2;
    if (ww > st->x.scr_w) ww = st->x.scr_w;
    if (wh > max_h) wh = max_h;
    if (wy < min_y) wy = min_y;
    if (wy + wh > st->x.scr_h - st->dock_h) wy = st->x.scr_h - st->dock_h - wh;
    if (wy < min_y) wy = min_y;
    uint32_t vals[4] = { (uint32_t)wx, (uint32_t)wy, (uint32_t)ww, (uint32_t)wh };
    x_configure_window(&st->x, wid, X_CFG_X | X_CFG_Y | X_CFG_WIDTH | X_CFG_HEIGHT, vals, 4);
}

static ClientWin *frame_client_window(ShellState *st, uint32_t wid, int32_t req_x, int32_t req_y, int32_t req_w, int32_t req_h) {
    if (wid == 0 || wid == st->x.root || is_shell_win(st, wid)) return NULL;
    ClientWin *cw = find_win(st, wid);
    if (cw && cw->frame_wid != 0) {
        cw->mapped = true;
        cw->minimized = false;
        x_map_window(&st->x, cw->wid);
        x_map_window(&st->x, cw->frame_wid);
        x_raise_window(&st->x, cw->frame_wid);
        x_set_input_focus(&st->x, cw->wid);
        st->focused_wid = cw->wid;
        mark_all_titles_dirty(st);
        layout_dock_window(st);
        return cw;
    }
    if (!cw) {
        if (st->win_count >= MAX_WINS) return NULL;
        cw = &st->wins[st->win_count++];
        memset(cw, 0, sizeof(*cw));
        cw->wid = wid;
        snprintf(cw->title, sizeof(cw->title), "App %u", wid & 0xFFu);
    }

    int32_t b = st->frame_border;
    int32_t th = st->title_h;
    int32_t work_h = st->x.scr_h - st->panel_h - st->dock_h;
    if (req_w <= 0) req_w = (st->x.scr_w * 3) / 4;
    if (req_h <= 0) req_h = (work_h * 3) / 4;
    if (req_w + b * 2 > st->x.scr_w) req_w = st->x.scr_w - b * 2;
    if (req_h + th + b > work_h) req_h = work_h - th - b;
    if (req_x <= 0) req_x = (st->x.scr_w - (req_w + b * 2)) / 2;
    if (req_y < st->panel_h) req_y = st->panel_h + datum_dp_px(12, st->density);

    uint32_t frame = x_create_window(
        &st->x, req_x, req_y, req_w + b * 2, req_h + th + b, st->pal->plate, false,
        X_MASK_EXPOSURE | X_MASK_BUTTON_PRESS | X_MASK_BUTTON_RELEASE | X_MASK_POINTER_MOTION |
        X_MASK_SUBSTRUCTURE_NOTIFY | X_MASK_SUBSTRUCTURE_REDIR
    );
    cw->frame_wid = frame;
    cw->mapped = true;
    cw->minimized = false;
    cw->maximized = false;

    uint32_t cmask = X_MASK_PROPERTY_CHANGE | X_MASK_STRUCTURE_NOTIFY;
    x_change_attrs(&st->x, wid, X_CW_EVENT_MASK, &cmask, 1);
    x_reparent_window(&st->x, wid, frame, (int16_t)b, (int16_t)th);
    set_client_frame_geometry(st, cw, req_x, req_y, req_w, req_h);
    cw->saved_x = cw->x; cw->saved_y = cw->y; cw->saved_w = cw->w; cw->saved_h = cw->h;

    char qname[96];
    if (x_query_wm_name(&st->x, wid, qname, sizeof(qname)) && qname[0]) {
        snprintf(cw->title, sizeof(cw->title), "%s", qname);
    }

    x_map_window(&st->x, wid);
    x_map_window(&st->x, frame);
    x_raise_window(&st->x, frame);
    x_set_input_focus(&st->x, wid);
    st->focused_wid = wid;
    mark_all_titles_dirty(st);
    layout_dock_window(st);
    return cw;
}

static void add_or_update_win(ShellState *st, uint32_t wid, int32_t wx, int32_t wy, int32_t ww, int32_t wh, bool mapped) {
    if (wid == 0 || wid == st->x.root || is_shell_win(st, wid)) return;
    ClientWin *cw = find_win(st, wid);
    if (!cw) {
        if (st->win_count >= MAX_WINS) return;
        cw = &st->wins[st->win_count++];
        memset(cw, 0, sizeof(*cw));
        cw->wid = wid;
        snprintf(cw->title, sizeof(cw->title), "App %u", wid & 0xFFu);
    }
    if (cw->frame_wid == 0) {
        cw->x = wx; cw->y = wy; cw->w = ww; cw->h = wh;
    }
    cw->mapped = mapped;
    layout_dock_window(st);
}

static void remove_win(ShellState *st, uint32_t wid) {
    for (int i = 0; i < st->win_count; i++) {
        if (st->wins[i].wid == wid) {
            if (st->drag_frame_wid == st->wins[i].frame_wid) st->drag_frame_wid = 0;
            if (st->wins[i].frame_wid != 0) x_destroy_window(&st->x, st->wins[i].frame_wid);
            free(st->wins[i].title_pixels);
            st->wins[i] = st->wins[--st->win_count];
            if (st->focused_wid == wid) st->focused_wid = 0;
            mark_all_titles_dirty(st);
            layout_dock_window(st);
            return;
        }
    }
}

/* ==================== X11 EVENT HANDLER ==================== */

static void handle_button_press(ShellState *st, uint32_t wid, int16_t ex, int16_t ey, int16_t rx, int16_t ry, uint8_t btn) {
    (void)btn;
    if (wid == st->panel.wid) {
        int32_t pad_x = datum_dp_px(14, st->density);
        int32_t aw = datum_font_measure_utf8(st->f_t1, "Applications") + pad_x * 2;
        if (ex >= 0 && ex <= aw) {
            toggle_sheet(st, !st->sheet_open);
        }
        return;
    }
    if (wid == st->dock.wid) {
        for (int i = 0; i < st->dock_count; i++) {
            const DockSlot *ds = &st->dock_slots[i];
            if (ex >= ds->x && ex <= ds->x + ds->w && ey >= ds->y && ey <= ds->y + ds->h) {
                if (ds->is_drawer) {
                    toggle_sheet(st, !st->sheet_open);
                    return;
                }
                toggle_sheet(st, false);
                if (ds->is_pin) {
                    launch_app(st, ds->app_idx);
                } else {
                    ClientWin *cw = find_win(st, ds->wid);
                    if (cw && cw->frame_wid != 0) {
                        cw->minimized = false;
                        x_map_window(&st->x, cw->wid);
                        x_map_window(&st->x, cw->frame_wid);
                        x_raise_window(&st->x, cw->frame_wid);
                        x_set_input_focus(&st->x, cw->wid);
                    } else {
                        x_map_window(&st->x, ds->wid);
                        x_raise_window(&st->x, ds->wid);
                        x_set_input_focus(&st->x, ds->wid);
                    }
                    st->focused_wid = ds->wid;
                    mark_all_titles_dirty(st);
                    st->dock.dirty = true;
                }
                return;
            }
        }
        return;
    }
    if (wid == st->sheet.wid && st->sheet_open) {
        int32_t pad = datum_dp_px(14, st->density);
        int32_t hdr_h = datum_dp_px(st->is_tv ? 44 : 36, st->density);
        int32_t btn_w = hdr_h;
        if (ey >= 0 && ey < hdr_h) {
            if (ex >= st->sheet.w - btn_w) {
                toggle_sheet(st, false);
            } else if (ex >= st->sheet.w - btn_w * 2) {
                st->sheet_max = !st->sheet_max;
                resize_sheet_window(st);
            } else if (ex >= st->sheet.w - btn_w * 3) {
                toggle_sheet(st, false);
            }
            return;
        }
        int32_t sb_h = datum_dp_px(32, st->density);
        int32_t grid_y = hdr_h + pad + sb_h + pad;
        int cols = sheet_cols(st);
        int32_t grid_w = st->sheet.w - pad * 2;
        int32_t cell_w = cols > 0 ? (grid_w / cols) : grid_w;
        int32_t cell_h = datum_dp_px(st->is_tv ? 92 : 76, st->density);
        if (ey >= grid_y && ex >= pad && ex < pad + cell_w * cols && cell_w > 0 && cell_h > 0) {
            int col = (ex - pad) / cell_w;
            int row = (ey - grid_y) / cell_h + st->app_scroll;
            int idx = row * cols + col;
            if (idx >= 0 && idx < st->filtered_count) {
                int ai = st->filtered[idx];
                toggle_sheet(st, false);
                launch_app(st, ai);
            }
        }
        return;
    }

    ClientWin *cw = find_win_by_frame(st, wid);
    if (cw) {
        x_raise_window(&st->x, cw->frame_wid);
        x_set_input_focus(&st->x, cw->wid);
        st->focused_wid = cw->wid;
        mark_all_titles_dirty(st);
        st->dock.dirty = true;

        int32_t fw = cw->w + st->frame_border * 2;
        int32_t th = st->title_h;
        int32_t btn_w = th;
        if (ey >= 0 && ey < th) {
            if (ex >= fw - btn_w) {
                x_kill_client(&st->x, cw->wid);
            } else if (ex >= fw - btn_w * 2) {
                toggle_client_maximize(st, cw);
            } else if (ex >= fw - btn_w * 3) {
                cw->minimized = true;
                x_unmap_window(&st->x, cw->frame_wid);
                if (st->focused_wid == cw->wid) st->focused_wid = 0;
                mark_all_titles_dirty(st);
                st->dock.dirty = true;
            } else if (!cw->maximized) {
                st->drag_frame_wid = cw->frame_wid;
                st->drag_start_rx = rx;
                st->drag_start_ry = ry;
                st->drag_win_x = cw->x;
                st->drag_win_y = cw->y;
            }
        }
        return;
    }
}

static void handle_motion(ShellState *st, uint32_t wid, int16_t ex, int16_t ey, int16_t rx, int16_t ry) {
    if (st->drag_frame_wid != 0) {
        ClientWin *dcw = find_win_by_frame(st, st->drag_frame_wid);
        if (dcw && !dcw->maximized) {
            int32_t nx = st->drag_win_x + (rx - st->drag_start_rx);
            int32_t ny = st->drag_win_y + (ry - st->drag_start_ry);
            set_client_frame_geometry(st, dcw, nx, ny, dcw->w, dcw->h);
        }
        return;
    }
    if (wid == st->panel.wid) {
        int32_t pad_x = datum_dp_px(14, st->density);
        int32_t aw = datum_font_measure_utf8(st->f_t1, "Applications") + pad_x * 2;
        bool h = (ex >= 0 && ex <= aw);
        if (h != st->hover_apps_btn) { st->hover_apps_btn = h; st->panel.dirty = true; }
    } else if (wid == st->dock.wid) {
        int h = -1;
        for (int i = 0; i < st->dock_count; i++) {
            const DockSlot *ds = &st->dock_slots[i];
            if (ex >= ds->x && ex <= ds->x + ds->w && ey >= ds->y && ey <= ds->y + ds->h) { h = i; break; }
        }
        if (h != st->hover_dock) { st->hover_dock = h; st->dock.dirty = true; }
    } else if (wid == st->sheet.wid && st->sheet_open) {
        int32_t pad = datum_dp_px(14, st->density);
        int32_t hdr_h = datum_dp_px(st->is_tv ? 44 : 36, st->density);
        int32_t sb_h = datum_dp_px(32, st->density);
        int32_t grid_y = hdr_h + pad + sb_h + pad;
        int cols = sheet_cols(st);
        int32_t grid_w = st->sheet.w - pad * 2;
        int32_t cell_w = cols > 0 ? (grid_w / cols) : grid_w;
        int32_t cell_h = datum_dp_px(st->is_tv ? 92 : 76, st->density);
        int h = -1;
        if (ey >= grid_y && ex >= pad && ex < pad + cell_w * cols && cell_w > 0 && cell_h > 0) {
            int col = (ex - pad) / cell_w;
            int row = (ey - grid_y) / cell_h + st->app_scroll;
            int idx = row * cols + col;
            if (idx >= 0 && idx < st->filtered_count) h = idx;
        }
        if (h != st->hover_app) { st->hover_app = h; st->sheet.dirty = true; }
    }
}

static void handle_event(ShellState *st, const uint8_t *ev) {
    uint8_t code = ev[0] & 0x7Fu;
    switch (code) {
    case 0: /* Error */
        if (ev[1] == 10 /* BadAccess */ && st->x.wm_owner) {
            slog("Another WM owns root SubstructureRedirect; running DATUM X11 shell alongside it.");
            st->x.wm_owner = false;
        }
        break;
    case X_EV_EXPOSE: {
        uint32_t wid = u32(ev + 4);
        if (wid == st->panel.wid) st->panel.dirty = true;
        else if (wid == st->dock.wid) st->dock.dirty = true;
        else if (wid == st->sheet.wid) st->sheet.dirty = true;
        else {
            ClientWin *cw = find_win_by_frame(st, wid);
            if (cw) cw->title_dirty = true;
        }
        break;
    }
    case X_EV_BUTTON_PRESS: {
        uint32_t wid = u32(ev + 12);
        handle_button_press(st, wid, s16(ev + 24), s16(ev + 26), s16(ev + 20), s16(ev + 22), ev[1]);
        break;
    }
    case X_EV_BUTTON_RELEASE:
        st->drag_frame_wid = 0;
        break;
    case X_EV_MOTION_NOTIFY: {
        uint32_t wid = u32(ev + 12);
        handle_motion(st, wid, s16(ev + 24), s16(ev + 26), s16(ev + 20), s16(ev + 22));
        break;
    }
    case X_EV_KEY_PRESS: {
        uint8_t keycode = ev[1];
        /* Standard evdev/X11 keycode 9 = Escape */
        if (keycode == 9 && st->sheet_open) {
            toggle_sheet(st, false);
        }
        break;
    }
    case X_EV_MAP_REQUEST: {
        uint32_t wid = u32(ev + 8);
        if (!is_shell_win(st, wid)) {
            if (st->x.wm_owner) {
                frame_client_window(st, wid, 0, 0, 0, 0);
            } else {
                clamp_client_to_workarea(st, wid, datum_dp_px(24, st->density),
                                         st->panel_h + datum_dp_px(16, st->density),
                                         st->x.scr_w - datum_dp_px(48, st->density),
                                         st->x.scr_h - st->panel_h - st->dock_h - datum_dp_px(32, st->density));
                x_map_window(&st->x, wid);
                x_set_input_focus(&st->x, wid);
                st->focused_wid = wid;
                add_or_update_win(st, wid, 0, st->panel_h, st->x.scr_w, st->x.scr_h - st->panel_h - st->dock_h, true);
            }
        }
        break;
    }
    case X_EV_CONFIGURE_REQUEST: {
        uint32_t wid = u32(ev + 8);
        int16_t wx = s16(ev + 16), wy = s16(ev + 18);
        uint16_t ww = u16(ev + 20), wh = u16(ev + 22);
        if (!is_shell_win(st, wid)) {
            ClientWin *cw = find_win(st, wid);
            if (cw && cw->frame_wid != 0) {
                if (!cw->maximized) set_client_frame_geometry(st, cw, wx, wy, ww, wh);
            } else {
                clamp_client_to_workarea(st, wid, wx, wy, ww, wh);
            }
        }
        break;
    }
    case X_EV_PROPERTY_NOTIFY: {
        uint32_t wid = u32(ev + 4);
        uint32_t atom = u32(ev + 8);
        if (atom == X_ATOM_WM_NAME) {
            ClientWin *cw = find_win(st, wid);
            if (cw) {
                char qname[96];
                if (x_query_wm_name(&st->x, wid, qname, sizeof(qname)) && qname[0]) {
                    snprintf(cw->title, sizeof(cw->title), "%s", qname);
                    cw->title_dirty = true;
                }
            }
        }
        break;
    }
    case X_EV_MAP_NOTIFY: {
        uint32_t wid = u32(ev + 8);
        if (!is_shell_win(st, wid) && ev[12] == 0 /* not override_redirect */) {
            ClientWin *cw = find_win(st, wid);
            if (!cw) {
                add_or_update_win(st, wid, 0, st->panel_h, st->x.scr_w, st->x.scr_h - st->panel_h - st->dock_h, true);
            } else {
                cw->mapped = true;
                if (cw->frame_wid != 0) cw->title_dirty = true;
                layout_dock_window(st);
            }
        }
        break;
    }
    case X_EV_UNMAP_NOTIFY: {
        uint32_t wid = u32(ev + 8);
        if (!is_shell_win(st, wid)) {
            ClientWin *cw = find_win(st, wid);
            if (cw && cw->minimized) break;
            if (cw && cw->frame_wid != 0) break; /* wait for DestroyNotify or explicit minimize */
            remove_win(st, wid);
        }
        break;
    }
    case X_EV_DESTROY_NOTIFY: {
        uint32_t wid = u32(ev + 8);
        if (!is_shell_win(st, wid)) remove_win(st, wid);
        break;
    }
    case X_EV_FOCUS_IN: {
        uint32_t wid = u32(ev + 4);
        if (!is_shell_win(st, wid) && wid != st->x.root) {
            st->focused_wid = wid;
            mark_all_titles_dirty(st);
            st->dock.dirty = true;
        }
        break;
    }
    default:
        break;
    }
}

/* ==================== MAIN ==================== */

static int ms_until_next_minute(void) {
    struct timeval tv;
    gettimeofday(&tv, NULL);
    int sec = (int)(tv.tv_sec % 60);
    int ms = (60 - sec) * 1000 - (int)(tv.tv_usec / 1000) + 50;
    if (ms < 50) ms = 50;
    if (ms > 60500) ms = 60500;
    return ms;
}

int main(int argc, char **argv) {
    (void)argc; (void)argv;
    signal(SIGINT, on_sig);
    signal(SIGTERM, on_sig);
    signal(SIGCHLD, SIG_IGN);
    signal(SIGPIPE, SIG_IGN);

    ShellState st;
    memset(&st, 0, sizeof(st));
    st.hover_dock = -1;
    st.hover_app = -1;
    st.last_minute = -1;

    const char *env_tv = getenv("ENTROPIC_UI_TV");
    st.is_tv = (env_tv && strcmp(env_tv, "1") == 0) ? 1 : 0;
    const char *env_theme = getenv("ENTROPIC_DATUM_THEME");
    st.is_paper = (env_theme && strcasecmp(env_theme, "paper") == 0) ? 1 : 0;
    const char *env_dens = getenv("ENTROPIC_UI_DENSITY");
    float raw_density = (env_dens && atof(env_dens) > 0.2) ? (float)atof(env_dens) : 1.0f;

    st.pal = datum_palette(st.is_paper);

    const char *disp = getenv("DISPLAY");
    if (!disp || !*disp) disp = ":0";
    if (!x_connect(&st.x, disp)) {
        slog("Failed to connect to X11 display %s", disp);
        return 1;
    }
    x_create_gc(&st.x);

    /* Android reports raw phone density (2.5-3.0x), which made 40dp bars 110-130px tall
     * while the compiled font atlases stayed fixed-pixel. Clamp chrome scale to desktop
     * proportions and automatically step up to the crisp larger TrueType atlas. */
    float max_d = (st.x.scr_h <= 1200) ? 1.25f : ((st.x.scr_h <= 1600) ? 1.5f : 2.0f);
    st.density = raw_density;
    if (st.density < 1.0f) st.density = 1.0f;
    if (st.density > max_d) st.density = max_d;
    int use_large_font = (st.is_tv || raw_density >= 1.35f) ? 1 : 0;
    st.f_t0 = datum_font_select(0, use_large_font);
    st.f_t1 = datum_font_select(1, use_large_font);
    st.f_t2 = datum_font_select(2, use_large_font);

    st.panel_h = datum_dp_px(st.is_tv ? DATUM_RAIL_H_TV_DP : 34, st.density);
    st.dock_h  = datum_dp_px(st.is_tv ? DATUM_DOCK_H_TV_DP : DATUM_DOCK_H_PHONE_DP, st.density);
    int32_t scr_dp_w = (int32_t)((float)st.x.scr_w / st.density);
    if (scr_dp_w < DATUM_COMPACT_BREAKPOINT_DP) {
        st.sheet_base_w = st.x.scr_w;
    } else {
        st.sheet_base_w = (st.x.scr_w * 2) / 3;
        int32_t min_w = datum_dp_px(DATUM_SHEET_MIN_W_DP, st.density);
        if (st.sheet_base_w < min_w) st.sheet_base_w = min_w;
    }
    st.sheet_w = st.sheet_base_w;

    /* Flat Band 2 ground field & WM root subscription */
    st.x.wm_owner = true;
    uint32_t root_vals[2] = {
        st.pal->ground,
        X_MASK_SUBSTRUCTURE_REDIR | X_MASK_SUBSTRUCTURE_NOTIFY | X_MASK_PROPERTY_CHANGE | X_MASK_FOCUS_CHANGE
    };
    x_change_attrs(&st.x, st.x.root, X_CW_BACK_PIXEL | X_CW_EVENT_MASK, root_vals, 2);
    x_clear_window(&st.x, st.x.root);

    load_apps(&st);

    /* Band 1 Wingpanel top spine */
    st.panel.w = st.x.scr_w;
    st.panel.h = st.panel_h;
    st.panel.pixels = (uint32_t *)calloc((size_t)st.panel.w * (size_t)st.panel.h, sizeof(uint32_t));
    st.panel.wid = x_create_window(&st.x, 0, 0, st.panel.w, st.panel.h, st.pal->plate, true,
                                   X_MASK_EXPOSURE | X_MASK_BUTTON_PRESS | X_MASK_POINTER_MOTION);
    st.panel.dirty = true;
    x_map_window(&st.x, st.panel.wid);

    /* Plank bottom dock */
    st.dock.w = datum_dp_px(280, st.density);
    st.dock.h = st.dock_h;
    st.dock.x = (st.x.scr_w - st.dock.w) / 2;
    st.dock.y = st.x.scr_h - st.dock_h;
    st.dock.pixels = (uint32_t *)calloc((size_t)st.dock.w * (size_t)st.dock.h, sizeof(uint32_t));
    st.dock.wid = x_create_window(&st.x, st.dock.x, st.dock.y, st.dock.w, st.dock.h, st.pal->plate, true,
                                  X_MASK_EXPOSURE | X_MASK_BUTTON_PRESS | X_MASK_POINTER_MOTION);
    layout_dock_window(&st);
    x_map_window(&st.x, st.dock.wid);

    /* Welded L1 Applications sheet (initially unmapped) */
    st.sheet.x = 0;
    st.sheet.y = st.panel_h;
    st.sheet.w = st.sheet_w;
    st.sheet.h = st.x.scr_h - st.panel_h;
    st.sheet.pixels = (uint32_t *)calloc((size_t)st.sheet.w * (size_t)st.sheet.h, sizeof(uint32_t));
    st.sheet.wid = x_create_window(&st.x, st.sheet.x, st.sheet.y, st.sheet.w, st.sheet.h, st.pal->plate, true,
                                   X_MASK_EXPOSURE | X_MASK_BUTTON_PRESS | X_MASK_POINTER_MOTION | X_MASK_KEY_PRESS);

    slog("Started DATUM Pantheon X11 split on %s (%dx%d, tv=%d, theme=%s, apps=%d)",
         disp, st.x.scr_w, st.x.scr_h, st.is_tv, st.is_paper ? "paper" : "graphite", st.app_count);

    while (g_running) {
        if (st.panel.dirty) render_panel(&st);
        if (st.dock.dirty) render_dock(&st);
        if (st.sheet_open && st.sheet.dirty) render_sheet(&st);
        for (int i = 0; i < st.win_count; i++) {
            if (st.wins[i].frame_wid != 0 && st.wins[i].title_dirty && st.wins[i].mapped && !st.wins[i].minimized) {
                render_client_titlebar(&st, &st.wins[i]);
            }
        }

        struct pollfd pfd = { .fd = st.x.fd, .events = POLLIN };
        int to = ms_until_next_minute();
        int pr = poll(&pfd, 1, to);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pr > 0 && (pfd.revents & (POLLIN | POLLHUP | POLLERR))) {
            uint8_t tmp[4096];
            ssize_t n = read(st.x.fd, tmp, sizeof(tmp));
            if (n <= 0) {
                if (n < 0 && (errno == EAGAIN || errno == EINTR)) continue;
                slog("X11 connection closed");
                break;
            }
            if (st.x.ev_len + (size_t)n > sizeof(st.x.ev_buf)) st.x.ev_len = 0;
            size_t copy_n = (size_t)n <= sizeof(st.x.ev_buf) ? (size_t)n : sizeof(st.x.ev_buf);
            memcpy(st.x.ev_buf + st.x.ev_len, tmp, copy_n);
            st.x.ev_len += copy_n;
            while (st.x.ev_len >= 32u) {
                handle_event(&st, st.x.ev_buf);
                st.x.ev_len -= 32u;
                if (st.x.ev_len > 0) memmove(st.x.ev_buf, st.x.ev_buf + 32u, st.x.ev_len);
            }
        }
        time_t now = time(NULL);
        struct tm tm;
        localtime_r(&now, &tm);
        if (tm.tm_min != st.last_minute) {
            st.panel.dirty = true;
        }
    }

    free(st.panel.pixels);
    free(st.dock.pixels);
    free(st.sheet.pixels);
    close(st.x.fd);
    slog("Stopped cleanly");
    return 0;
}
