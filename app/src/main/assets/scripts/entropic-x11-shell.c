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
#define MAX_ZONES       32
#define MAX_POP_ROWS    10
#define MAX_WS          8
#define MAX_OV_RECTS    128
#define X_EV_LEAVE_NOTIFY      8

/* X11 event codes */
#define X_EV_KEY_PRESS         2
#define X_EV_BUTTON_PRESS      4
#define X_EV_BUTTON_RELEASE    5
#define X_EV_MOTION_NOTIFY     6
#define X_EV_ENTER_NOTIFY      7
#define X_EV_FOCUS_IN          9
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
#define X_MASK_ENTER_WINDOW         (1u << 4)
#define X_MASK_LEAVE_WINDOW         (1u << 5)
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
    char comment[96];
    char keywords[96];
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
    int ws;
    int snap;
    char title[96];
    bool has_delete; /* R14 (audit GX-10): client listed WM_DELETE_WINDOW in WM_PROTOCOLS */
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

typedef enum { Z_APPS = 1, Z_OVERVIEW, Z_WS, Z_NET, Z_SND, Z_BAT, Z_NOT, Z_SET, Z_PWR } ZoneKind;
typedef struct { int kind; int arg; int32_t x, w; } Zone;
typedef struct { char left[48]; char right[72]; char cmd[160]; } PopRow;
typedef struct { int32_t x, y, w, h; int ws; uint32_t wid; } OvRect;

#define MAX_NOTIFS 64
#define MAX_RULES  24
#define MAX_SRES   24
typedef struct { uint32_t id; char app[48]; char summary[96]; char body[200]; char android_pkg[96]; int urgency; time_t when; bool read; } Notif;
typedef struct { char app[48]; int mode; } NotifRule;
typedef struct { char title[80]; char sub[96]; int kind; int arg; int score; } SRes;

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

    /* Band 1 tray state */
    Zone zones[MAX_ZONES];
    int zone_count;
    int hover_zone;
    int bat_pct;
    bool bat_chg;
    int temp_c;
    bool net_online;
    char net_sum[96];
    int vol_pct;
    bool vol_muted;
    bool show_temp;
    time_t stat_at;

    /* Welded L1/L2 surfaces */
    SurfaceWin pop;
    int pop_kind;
    PopRow pop_rows[MAX_POP_ROWS];
    int pop_nrows;
    int32_t pop_anchor;
    SurfaceWin setw;
    bool set_open;
    SurfaceWin ov;
    bool ov_open;
    OvRect ov_rects[MAX_OV_RECTS];
    int ov_n;
    uint32_t scrim_wid;
    bool scrim_mapped;

    /* Dock auto-hide / pins */
    uint32_t edge_wid;
    bool dock_autohide;
    bool dock_hidden;
    bool dock_hover;
    char pin_names[MAX_PINS][96];
    int pin_n;
    int dock_press;

    /* Drawer chips, recents, grid */
    int cat;
    char recent[8][96];
    int recent_n;
    int cols_pref;

    /* Workspaces */
    int cur_ws;
    int ws_count;

    /* Window resize */
    uint32_t rs_frame;
    int rs_edges;
    /* Notifications */
    Notif notes[MAX_NOTIFS];
    int note_n;
    uint32_t note_next;
    bool dnd;
    NotifRule rules[MAX_RULES];
    int rule_n;
    int dbus_fd;
    uint32_t dbus_serial;
    uint8_t dbuf[16384];
    size_t dbuf_n;
    size_t dbus_skip; /* R10-7: bytes still to discard of an oversized message */
    time_t dbus_retry;
    bool dbus_spawned;
    SurfaceWin ncw;
    bool nc_open;
    int nc_tab;
    int nc_scroll;
    SurfaceWin toast;
    long toast_until;
    bool toast_pending;
    int toast_idx;
    /* Unified settings search */
    char sq[64];
    size_t sq_len;
    SRes sres[MAX_SRES];
    int sres_n;
    /* Drawer */
    int app_press;
    bool list_mode;
    int32_t rs_rx, rs_ry, rs_x, rs_y, rs_w, rs_h;
    /* R14 (audit GX-10): ICCCM close handshake — interned at startup; 0 = interning
     * failed and every close falls back to KillClient (the pre-R14 behavior). */
    uint32_t atom_wm_protocols;
    uint32_t atom_wm_delete;
} ShellState;

static void update_dock_visibility(ShellState *st);
static void toggle_sheet(ShellState *st, bool open);
static void set_client_frame_geometry(ShellState *st, ClientWin *cw, int32_t fx, int32_t fy, int32_t cw_w, int32_t cw_h);
static void mark_all_titles_dirty(ShellState *st);
static void reconcile_workspaces(ShellState *st);
static void close_nc(ShellState *st);
static void render_nc(ShellState *st);
static void render_toast(ShellState *st);
static void toggle_client_maximize(ShellState *st, ClientWin *cw);
static void layout_dock_window(ShellState *st);
static void load_apps(ShellState *st);
static void launch_app(const ShellState *st, int idx);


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

static long now_ms(void);

/* V3: protocol deadlines must run on the MONOTONIC clock. now_ms() uses the
 * wall clock — a backward step (NTP correction, manual set) inflated the poll
 * budget, and an extreme step made (int)remain negative, which blocks poll()
 * indefinitely (permanent shell hang). */
static long mono_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long)(ts.tv_sec * 1000L) + (long)(ts.tv_nsec / 1000000L);
}

/* R2: EAGAIN-tolerant exact reader for the non-blocking X socket. read_all()
 * consumes k < len bytes and then discards them when the socket EAGAINs
 * mid-packet — permanently misframing the 32-byte event stream. This variant
 * keeps every byte it consumed and waits (bounded by timeout_ms overall) for
 * the rest, so a split server write can never shift the framing.
 * V2: *consumed reports how many bytes were taken from the socket even when
 * the read does not complete, so the caller can stash them instead of
 * discarding a partial packet (see x_query_wm_name). */
static bool read_all_poll(int fd, void *buf, size_t len, int timeout_ms, size_t *consumed) {
    uint8_t *p = (uint8_t *)buf;
    size_t off = 0;
    long deadline = mono_ms() + timeout_ms;
    while (off < len) {
        long remain = deadline - mono_ms();
        if (remain <= 0) break;
        struct pollfd pfd = { .fd = fd, .events = POLLIN, .revents = 0 };
        int pr = poll(&pfd, 1, (int)remain);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pr == 0) break; /* timed out */
        ssize_t n = read(fd, p + off, len - off);
        if (n > 0) {
            off += (size_t)n;
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            continue; /* poll said readable but the race lost — retry within budget */
        } else {
            break;
        }
    }
    if (consumed) *consumed = off;
    return off == len;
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

    /* W6: bound the handshake. The socket is still BLOCKING here (O_NONBLOCK
     * is applied only after setup succeeds), so a server that accepts, reads
     * the setup request and then never replies would hang read_all() forever
     * — the last unbounded protocol read in this file. A 10 s socket timeout
     * turns that stall into an ordinary setup failure; read_all already
     * treats the resulting EAGAIN as fatal. */
    struct timeval r7_tv = { .tv_sec = 10, .tv_usec = 0 };
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &r7_tv, sizeof(r7_tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &r7_tv, sizeof(r7_tv));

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
    /* B9: a short/lying setup reply must never be parsed — the fixed header alone is
     * 22 bytes past the first 8; a truncated payload would read past the allocation. */
    if (extra_bytes < 30u) { free(setup); close(fd); return false; }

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
    if (!write_all(x->fd, buf, len)) {
        /* R10-6: a half-written request permanently poisons the wire — the next
         * request's bytes land inside the truncated one. The old code returned
         * false to callers that mostly ignored it and kept drawing. Kill the
         * connection so the poll loop sees EOF/HUP and tears down instead. */
        shutdown(x->fd, SHUT_RDWR);
        return false;
    }
    return true;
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

static uint32_t x_create_input_window(XConn *x, int32_t wx, int32_t wy, int32_t ww, int32_t wh, uint32_t ev_mask) {
    uint32_t wid = x_alloc_id(x);
    uint32_t req[10];
    memset(req, 0, sizeof(req));
    req[0] = 1u | (10u << 16); /* CreateWindow, depth 0 */
    req[1] = wid;
    req[2] = x->root;
    uint8_t *p = (uint8_t *)&req[3];
    p[0] = (uint8_t)(wx & 0xFF); p[1] = (uint8_t)((wx >> 8) & 0xFF);
    p[2] = (uint8_t)(wy & 0xFF); p[3] = (uint8_t)((wy >> 8) & 0xFF);
    p[4] = (uint8_t)(ww & 0xFF); p[5] = (uint8_t)((ww >> 8) & 0xFF);
    p[6] = (uint8_t)(wh & 0xFF); p[7] = (uint8_t)((wh >> 8) & 0xFF);
    p[10] = 2; /* InputOnly */
    req[6] = 0;
    req[7] = X_CW_OVERRIDE_REDIRECT | X_CW_EVENT_MASK;
    req[8] = 1u;
    req[9] = ev_mask;
    x_send_req(x, req, sizeof(req));
    return wid;
}

static void x_grab_key(XConn *x, uint32_t win, uint16_t mods, uint8_t key) {
    static const uint16_t locks[4] = { 0, 2, 16, 18 };
    for (int i = 0; i < 4; i++) {
        uint8_t r[16];
        memset(r, 0, sizeof(r));
        r[0] = 33; r[1] = 1; r[2] = 4;
        r[4] = (uint8_t)(win & 0xFF); r[5] = (uint8_t)((win >> 8) & 0xFF);
        r[6] = (uint8_t)((win >> 16) & 0xFF); r[7] = (uint8_t)((win >> 24) & 0xFF);
        uint16_t m = (uint16_t)(mods | locks[i]);
        r[8] = (uint8_t)(m & 0xFF); r[9] = (uint8_t)(m >> 8);
        r[10] = key; r[11] = 1; r[12] = 1;
        x_send_req(x, r, sizeof(r));
    }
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

/* W1: true when ev_buf holds a trailing incomplete unit — its continuation
 * is then the next bytes on the socket. Walks the same framing grammar as
 * the main loop (32-byte events; replies with a 32+4*extra_words body). A
 * query invoked from handle_event while a partial is pending would read
 * those continuation bytes off the socket and re-chunk them from a
 * misaligned offset: a continuation led by 0x00 or 0x01 gets consumed as an
 * Error/Reply and ev_buf develops a permanent gap (misframed stream). */
static bool x_evbuf_has_partial(const XConn *x) {
    size_t pos = 0;
    while (x->ev_len - pos >= 32u) {
        size_t sz = 32u;
        if (x->ev_buf[pos] == 1u) { /* R10-5: exact reply byte — 0x81 is a synthetic event */
            uint32_t extra_words = u32(x->ev_buf + pos + 4);
            sz = 32u + (size_t)extra_words * 4u;
            if (sz > sizeof(x->ev_buf)) return true; /* hostile unit — the main loop's D10 drop clears it */
        }
        if (x->ev_len - pos < sz) return true;
        pos += sz;
    }
    return pos != x->ev_len;
}

static bool x_query_wm_name(XConn *x, uint32_t wid, char *out, size_t out_cap) {
    if (!out || out_cap == 0) return false;
    out[0] = '\0';
    /* W1: defer while a partial unit is pending — the title text is cosmetic
     * and the next main-loop iteration re-runs this query on an aligned
     * stream (the saved-events + part-tail machinery then preserves wire
     * order exactly). */
    if (x_evbuf_has_partial(x)) return false;
    uint32_t req[6];
    req[0] = 20u | (6u << 16); /* GetProperty, delete=0 */
    req[1] = wid;
    req[2] = X_ATOM_WM_NAME;
    req[3] = X_ATOM_STRING;
    req[4] = 0u;   /* long offset */
    req[5] = 64u;  /* long length (256 bytes max) */
    if (!x_send_req(x, req, sizeof(req))) return false;

    /* Read packets until reply (1) or error (0), buffering interleaved events into x->ev_buf.
     * D10: cap is 128 events; a burst beyond it is dropped with a one-shot diagnostic
     * rather than silently (the X server replays nothing, so drops are the only option
     * short of blocking the shell on a busy connection). */
    uint8_t saved_evs[128 * 32];
    size_t saved_len = 0;
    bool got_name = false;
    /* V2: bytes consumed off the socket but not framed into a complete packet
     * are stashed here (never discarded) so the main loop's length-aware
     * framing completes them when the rest arrives — a discarded partial
     * permanently misframed the event stream. Sized to cover a legitimate
     * GetProperty reply (32 + <=288 payload — this shell's own requests cap
     * long_length at 64 longs). A nonconformant reply larger than the stash
     * cannot be reframed and is dropped WITH a diagnostic (W4) — only a
     * hostile or broken server sends one. Appended to ev_buf AFTER the saved
     * events to preserve wire order. */
    uint8_t part_tail[352];
    size_t part_tail_len = 0;
    for (int iter = 0; iter < 64; iter++) {
        struct pollfd pfd = { .fd = x->fd, .events = POLLIN };
        if (poll(&pfd, 1, 80) <= 0) break;
        uint8_t pkt[32];
        size_t got = 0;
        if (!read_all_poll(x->fd, pkt, 32, 250, &got)) {
            if (got > 0 && part_tail_len + got <= sizeof(part_tail)) {
                memcpy(part_tail + part_tail_len, pkt, got);
                part_tail_len += got;
            }
            break;
        }
        if (pkt[0] == 1u) { /* Reply */
            uint32_t extra_words = u32(pkt + 4);
            uint32_t val_len = u32(pkt + 16);
            size_t extra_bytes = (size_t)extra_words * 4u;
            uint8_t *extra = extra_bytes ? (uint8_t *)malloc(extra_bytes) : NULL;
            if (extra_bytes && extra) {
                size_t egot = 0;
                if (read_all_poll(x->fd, extra, extra_bytes, 250, &egot)) {
                    if (val_len > 0) {
                        size_t n = val_len < extra_bytes ? val_len : extra_bytes;
                        if (n >= out_cap) n = out_cap - 1;
                        memcpy(out, extra, n);
                        out[n] = '\0';
                        got_name = true;
                    }
                } else if (part_tail_len + 32u + egot <= sizeof(part_tail)) {
                    /* header consumed, payload partial: stash both so the main
                     * loop's reply-drain completes the framing */
                    memcpy(part_tail + part_tail_len, pkt, 32u);
                    part_tail_len += 32u;
                    memcpy(part_tail + part_tail_len, extra, egot);
                    part_tail_len += egot;
                } else {
                    /* W4: a nonconformant reply (extra_words > 80 — larger
                     * than any legitimate answer to this shell's own
                     * 256-byte query) stalled mid-payload. The stash cannot
                     * hold it and the wire cannot be reframed after a partial
                     * drop (contrary to an earlier comment, there is no D10
                     * resync from mid-stream); say so loudly instead of
                     * silently corrupting the stream. */
                    slog("GetProperty reply partial (%zu of %zu bytes) exceeds the %zu-byte stash; dropping (nonconformant server)",
                         egot, extra_bytes, sizeof(part_tail));
                }
            } else if (extra_bytes > 0 && part_tail_len + 32u <= sizeof(part_tail)) {
                /* malloc failed but the header was consumed: the payload is
                 * still coming — stash the header so the stream stays framed */
                memcpy(part_tail + part_tail_len, pkt, 32u);
                part_tail_len += 32u;
            }
            free(extra);
            break;
        } else if (pkt[0] == 0u) { /* Error */
            break;
        } else { /* Event */
            if (saved_len + 32 <= sizeof(saved_evs)) {
                memcpy(saved_evs + saved_len, pkt, 32);
                saved_len += 32;
            } else if (saved_len == sizeof(saved_evs)) {
                static bool s_evdrop_logged = false;
                if (!s_evdrop_logged) {
                    s_evdrop_logged = true;
                    slog("event burst during GetProperty exceeded %d-entry buffer; dropping extras", 128);
                }
            }
        }
    }
    if (saved_len > 0 && x->ev_len + saved_len <= sizeof(x->ev_buf)) {
        memcpy(x->ev_buf + x->ev_len, saved_evs, saved_len);
        x->ev_len += saved_len;
    }
    /* V2: wire order is [events saved above][partial packet] — append the
     * tail after them so the main loop frames the stream exactly as sent. */
    if (part_tail_len > 0 && x->ev_len + part_tail_len <= sizeof(x->ev_buf)) {
        memcpy(x->ev_buf + x->ev_len, part_tail, part_tail_len);
        x->ev_len += part_tail_len;
    }
    return got_name;
}

/* R14 (audit GX-10): InternAtom with the same wire discipline as x_query_wm_name
 * (events buffered to ev_buf, 32-byte reply, no payload). Returns 0 on failure —
 * callers treat 0 as "feature unavailable" and fall back gracefully. */
static uint32_t x_intern_atom(XConn *x, const char *name) {
    if (!x || !name || !name[0]) return 0;
    size_t nlen = strlen(name);
    size_t nwords = (nlen + 3u) / 4u;
    if (nwords > 8u) return 0;
    uint32_t req[2 + 8];
    memset(req, 0, sizeof(req));
    req[0] = 16u | ((uint32_t)(2u + nwords) << 16); /* InternAtom */
    req[1] = (uint32_t)nlen << 16;                   /* only-if-exists = 0 */
    memcpy((uint8_t *)req + 8, name, nlen);
    if (x_evbuf_has_partial(x)) return 0; /* W1: retry on a later aligned iteration */
    if (!x_send_req(x, req, 4u + (uint32_t)nwords * 4u)) return 0;
    uint8_t saved_evs[128 * 32];
    size_t saved_len = 0;
    uint8_t part_tail[64];
    size_t part_tail_len = 0;
    uint32_t atom = 0;
    for (int iter = 0; iter < 16; iter++) {
        struct pollfd pfd = { .fd = x->fd, .events = POLLIN };
        if (poll(&pfd, 1, 80) <= 0) break;
        uint8_t pkt[32];
        size_t got = 0;
        if (!read_all_poll(x->fd, pkt, 32, 250, &got)) {
            if (got > 0 && part_tail_len + got <= sizeof(part_tail)) {
                memcpy(part_tail + part_tail_len, pkt, got);
                part_tail_len += got;
            }
            break;
        }
        if (pkt[0] == 1u && u32(pkt + 4) == 0u) { /* Reply (no extra payload) */
            atom = u32(pkt + 24);
            break;
        } else if (pkt[0] == 1u && u32(pkt + 4) != 0u) {
            /* R15 (audit F-49): a stale payload-bearing reply (e.g. a delayed
             * GetProperty answer from a prior query that hit its 80ms x 16 poll
             * timeout) landing inside this window. The old code fell through to
             * the Event branch, buffering the 32-byte header while the payload
             * stayed on the socket — the main loop's framing walk then re-read
             * the payload as a fresh unit and the resync dropped the buffer.
             * Drain the full payload (extra_words * 4 bytes) and keep waiting
             * for the real InternAtom reply. */
            size_t extra_bytes = (size_t)u32(pkt + 4) * 4u;
            uint8_t drain[512];
            while (extra_bytes > 0) {
                size_t chunk = extra_bytes < sizeof(drain) ? extra_bytes : sizeof(drain);
                if (!read_all_poll(x->fd, drain, chunk, 250, NULL)) break; /* misframed: give up */
                extra_bytes -= chunk;
            }
        } else if (pkt[0] == 0u) { /* Error */
            break;
        } else { /* Event — buffer it (32 or more bytes; read_all_poll got exactly 32) */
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
    if (part_tail_len > 0 && x->ev_len + part_tail_len <= sizeof(x->ev_buf)) {
        memcpy(x->ev_buf + x->ev_len, part_tail, part_tail_len);
        x->ev_len += part_tail_len;
    }
    return atom;
}

/* R14 (audit GX-10): does the window list `wanted` in its WM_PROTOCOLS property? */
static bool x_query_wm_protocols_has(XConn *x, uint32_t wid, uint32_t protocols_atom, uint32_t wanted) {
    if (!x || protocols_atom == 0u || wanted == 0u) return false;
    if (x_evbuf_has_partial(x)) return false; /* W1: retry later; caller falls back safely */
    uint32_t req[6];
    req[0] = 20u | (6u << 16); /* GetProperty, delete=0 */
    req[1] = wid;
    req[2] = protocols_atom;
    req[3] = 4u;  /* ATOM */
    req[4] = 0u;  /* long offset */
    req[5] = 16u; /* long length (64 bytes / up to 16 protocols) */
    if (!x_send_req(x, req, sizeof(req))) return false;
    uint8_t saved_evs[128 * 32];
    size_t saved_len = 0;
    uint8_t part_tail[96];
    size_t part_tail_len = 0;
    bool found = false;
    for (int iter = 0; iter < 64; iter++) {
        struct pollfd pfd = { .fd = x->fd, .events = POLLIN };
        if (poll(&pfd, 1, 80) <= 0) break;
        uint8_t pkt[32];
        size_t got = 0;
        if (!read_all_poll(x->fd, pkt, 32, 250, &got)) {
            if (got > 0 && part_tail_len + got <= sizeof(part_tail)) {
                memcpy(part_tail + part_tail_len, pkt, got);
                part_tail_len += got;
            }
            break;
        }
        if (pkt[0] == 1u) { /* Reply */
            uint32_t extra_words = u32(pkt + 4);
            uint32_t val_len = u32(pkt + 16); /* in 32-bit units for format 32 */
            size_t extra_bytes = (size_t)extra_words * 4u;
            uint8_t *extra = extra_bytes ? (uint8_t *)malloc(extra_bytes) : NULL;
            if (extra_bytes && extra) {
                size_t egot = 0;
                if (read_all_poll(x->fd, extra, extra_bytes, 250, &egot)) {
                    size_t n = val_len < extra_bytes ? val_len : extra_bytes;
                    for (size_t i = 0; i + 4u <= n; i += 4u) {
                        if (u32(extra + i) == wanted) { found = true; break; }
                    }
                } else if (part_tail_len + 32u + egot <= sizeof(part_tail)) {
                    memcpy(part_tail + part_tail_len, pkt, 32u);
                    part_tail_len += 32u;
                    memcpy(part_tail + part_tail_len, extra, egot);
                    part_tail_len += egot;
                }
            } else if (extra_bytes > 0 && part_tail_len + 32u <= sizeof(part_tail)) {
                memcpy(part_tail + part_tail_len, pkt, 32u);
                part_tail_len += 32u;
            }
            free(extra);
            break;
        } else if (pkt[0] == 0u) { /* Error (property unset is BadAtom/BadWindow-free: no property -> type=0 reply) */
            break;
        } else {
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
    if (part_tail_len > 0 && x->ev_len + part_tail_len <= sizeof(x->ev_buf)) {
        memcpy(x->ev_buf + x->ev_len, part_tail, part_tail_len);
        x->ev_len += part_tail_len;
    }
    return found;
}

/* R14 (audit GX-10): titlebar close = ICCCM WM_DELETE_WINDOW handshake when the
 * client supports it (SendEvent ClientMessage); KillClient only as the fallback.
 * The old unconditional KillClient tore down the client's whole X connection —
 * for a multi-window app (Firefox, IDEs) one titlebar x closed EVERY window and
 * killed the process with unsaved work. */
static void request_close_client(ShellState *st, ClientWin *cw) {
    if (!cw) return;
    if (cw->has_delete && st->atom_wm_protocols != 0u && st->atom_wm_delete != 0u) {
        /* R15 (audit F-40): xSendEventReq is 11 words / 44 bytes per Xproto.h —
         * opcode (1 byte), propagate (1 byte at offset 1), length (bytes 2-3),
         * destination (bytes 4-7), event-mask (bytes 8-9), 2 pad bytes, and the
         * 32-byte event at byte offset 12 (req+3). The r14 code emitted 12 words
         * with the event at req+4; ProcSendEvent's REQUEST_SIZE_MATCH rejected it
         * with BadLength (swallowed by the error handler), so the close button was
         * a silent no-op wherever has_delete was set. */
        uint32_t req[11];
        memset(req, 0, sizeof(req));
        req[0] = 25u | (11u << 16); /* SendEvent; propagate byte (offset 1) = 0 = false */
        req[1] = cw->wid;           /* destination */
        req[2] = 0u;                /* event-mask = 0 (delivered regardless) + 2 pad bytes */
        uint8_t ev[32];
        memset(ev, 0, sizeof(ev));
        ev[0] = 33u;                       /* ClientMessage */
        ev[1] = 32u;                       /* format 32 */
        uint32_t wput = cw->wid;
        ev[4] = (uint8_t)(wput & 0xFFu); ev[5] = (uint8_t)((wput >> 8) & 0xFFu);
        ev[6] = (uint8_t)((wput >> 16) & 0xFFu); ev[7] = (uint8_t)((wput >> 24) & 0xFFu);
        uint32_t mput = st->atom_wm_protocols;
        ev[8] = (uint8_t)(mput & 0xFFu); ev[9] = (uint8_t)((mput >> 8) & 0xFFu);
        ev[10] = (uint8_t)((mput >> 16) & 0xFFu); ev[11] = (uint8_t)((mput >> 24) & 0xFFu);
        uint32_t dput = st->atom_wm_delete;
        ev[12] = (uint8_t)(dput & 0xFFu); ev[13] = (uint8_t)((dput >> 8) & 0xFFu);
        ev[14] = (uint8_t)((dput >> 16) & 0xFFu); ev[15] = (uint8_t)((dput >> 24) & 0xFFu);
        memcpy(req + 3, ev, sizeof(ev));
        if (x_send_req(&st->x, req, sizeof(req))) return;
        /* send failed (connection dying) — fall through to the hard path */
    }
    x_kill_client(&st->x, cw->wid);
}

static void x_put_image_chunked(XConn *x, uint32_t wid, const uint32_t *px, int32_t w, int32_t h) {
    if (!px || w <= 0 || h <= 0) return;
    size_t row_bytes = (size_t)w * 4u;
    size_t max_bytes = (size_t)x->max_req_words * 4u;
    if (max_bytes < 4096) max_bytes = 4096;
    if (max_bytes > 262144) max_bytes = 262144;
    size_t hdr_bytes = 24u;
    int32_t max_rows = (int32_t)((max_bytes - hdr_bytes) / row_bytes);
    if (max_rows < 1) {
        /* D14: even a single row exceeds the server's max request size; flooring to 1
         * would send an oversized PutImage the server rejects (and a rejecting server
         * kills the request/reply sequence). Skip with a diagnostic instead. */
        slog("PutImage skipped: row_bytes=%zu exceeds server max request %zu", row_bytes, max_bytes);
        return;
    }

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

/* ==================== VECTOR GLYPHS (always vector, never text) ==================== */

typedef enum { G_WIFI = 1, G_SPEAKER, G_BATTERY, G_BELL, G_GEAR, G_POWER, G_OVERVIEW, G_APPS, G_SEARCH,
               G_CHEV, G_GRID, G_LIST, G_TRASH, G_MOON } GlyphKind;

static float g_sin(float x) {
    const float PI = 3.14159265f;
    while (x > PI) x -= 2.0f * PI;
    while (x < -PI) x += 2.0f * PI;
    float x2 = x * x;
    return x * (1.0f - x2 / 6.0f * (1.0f - x2 / 20.0f * (1.0f - x2 / 42.0f * (1.0f - x2 / 72.0f))));
}
static float g_cos(float x) { return g_sin(x + 1.57079633f); }

/* Arc in screen space; angles in degrees, 0 = +x, counter-clockwise visually (y inverted). */
static void fb_arc(SurfaceWin *s, int32_t cx, int32_t cy, float r, float a0, float a1, int32_t t, uint32_t c) {
    const float D2R = 0.01745329f;
    int steps = (int)((a1 - a0) / 12.0f);
    if (steps < 3) steps = 3;
    int32_t px = 0, py = 0;
    for (int i = 0; i <= steps; i++) {
        float a = (a0 + (a1 - a0) * (float)i / (float)steps) * D2R;
        int32_t x = cx + (int32_t)(r * g_cos(a) + (g_cos(a) >= 0 ? 0.5f : -0.5f));
        int32_t y = cy - (int32_t)(r * g_sin(a) + (g_sin(a) >= 0 ? 0.5f : -0.5f));
        if (i > 0) fb_line_thick(s, px, py, x, y, t, c);
        px = x; py = y;
    }
}

/* value: battery percent (0..100) or 1 for muted speaker / 1 for slashed wifi (offline) / 1 for slashed bell (DND). */
static void fb_glyph(SurfaceWin *s, int32_t cx, int32_t cy, int32_t sz, GlyphKind kind, uint32_t c, int value) {
    int32_t t = sz / 12; if (t < 1) t = 1;
    int32_t h = sz / 2;
    switch (kind) {
    case G_WIFI: {
        int32_t by = cy + h * 3 / 5;
        for (int i = 1; i <= 3; i++) fb_arc(s, cx, by, (float)(sz * i) / 4.2f, 45, 135, t, c);
        fb_rect(s, cx - t, by - t, t * 2, t * 2, c);
        if (value) fb_line_thick(s, cx - h, cy + h, cx + h, cy - h, t, c);
        break; }
    case G_SPEAKER: {
        int32_t bx = cx - h, q = sz / 5;
        fb_rect_outline(s, bx, cy - q, q + 1, q * 2, c);
        fb_line_thick(s, bx + q, cy - q, bx + q * 2 + 2, cy - h + 1, t, c);
        fb_line_thick(s, bx + q, cy + q, bx + q * 2 + 2, cy + h - 1, t, c);
        fb_line_thick(s, bx + q * 2 + 2, cy - h + 1, bx + q * 2 + 2, cy + h - 1, t, c);
        if (value) { fb_line_thick(s, cx + q, cy - q, cx + h, cy + q, t, c); fb_line_thick(s, cx + h, cy - q, cx + q, cy + q, t, c); }
        else { fb_arc(s, bx + q * 2, cy, (float)sz / 4.0f, -50, 50, t, c); fb_arc(s, bx + q * 2, cy, (float)sz / 2.6f, -50, 50, t, c); }
        break; }
    case G_BATTERY: {
        int32_t bw = sz, bh = sz * 5 / 10, x0 = cx - bw / 2 - t, y0 = cy - bh / 2;
        fb_rect_outline_thick(s, x0, y0, bw, bh, t, c);
        fb_rect(s, x0 + bw, cy - bh / 5, t * 2, bh * 2 / 5, c);
        int32_t inner = bw - t * 4;
        int pct = value < 0 ? 0 : (value > 100 ? 100 : value);
        if (pct > 0) fb_rect(s, x0 + t * 2, y0 + t * 2, inner * pct / 100 > 0 ? inner * pct / 100 : 1, bh - t * 4, c);
        break; }
    case G_BELL: {
        fb_arc(s, cx, cy - h / 6, (float)sz / 3.2f, 0, 180, t, c);
        int32_t r = sz * 10 / 32;
        fb_line_thick(s, cx - r, cy - h / 6, cx - r - t * 2, cy + h / 2, t, c);
        fb_line_thick(s, cx + r, cy - h / 6, cx + r + t * 2, cy + h / 2, t, c);
        fb_line_thick(s, cx - r - t * 2, cy + h / 2, cx + r + t * 2, cy + h / 2, t, c);
        fb_rect(s, cx - t * 2, cy + h / 2 + t + 1, t * 4, t * 2, c);
        if (value) fb_line_thick(s, cx - h, cy + h, cx + h, cy - h, t, c);
        break; }
    case G_GEAR: {
        float ro = (float)sz / 2.0f, ri = ro * 0.72f;
        const float D2R = 0.01745329f;
        for (int i = 0; i < 8; i++) {
            float a = (float)(i * 45) * D2R;
            fb_line_thick(s, cx + (int32_t)(ri * g_cos(a)), cy - (int32_t)(ri * g_sin(a)),
                          cx + (int32_t)(ro * g_cos(a)), cy - (int32_t)(ro * g_sin(a)), t + 1, c);
        }
        fb_arc(s, cx, cy, ri, 0, 360, t, c);
        fb_arc(s, cx, cy, ro * 0.3f, 0, 360, t, c);
        break; }
    case G_POWER:
        fb_arc(s, cx, cy + t, (float)sz / 2.4f, 120, 420, t, c);
        fb_line_thick(s, cx, cy - h, cx, cy - 1, t, c);
        break;
    case G_OVERVIEW: {
        int32_t b = sz * 4 / 10, g = sz / 6;
        fb_rect_outline(s, cx - b - g / 2, cy - b - g / 2, b, b, c);
        fb_rect_outline(s, cx + g / 2, cy - b - g / 2, b, b, c);
        fb_rect_outline(s, cx - b - g / 2, cy + g / 2, b, b, c);
        fb_rect_outline(s, cx + g / 2, cy + g / 2, b, b, c);
        break; }
    case G_APPS: {
        int32_t d = sz / 5; if (d < 2) d = 2;
        int32_t step = sz / 3;
        for (int r = -1; r <= 1; r++) for (int q = -1; q <= 1; q++) fb_rect(s, cx + q * step - d / 2, cy + r * step - d / 2, d, d, c);
        break; }
    case G_SEARCH:
        fb_arc(s, cx - t, cy - t, (float)sz / 3.0f, 0, 360, t, c);
        fb_line_thick(s, cx + sz / 4, cy + sz / 4, cx + h, cy + h, t + 1, c);
        break;
    case G_CHEV:
        fb_line_thick(s, cx - h / 3, cy - h / 2, cx + h / 3, cy, t, c);
        fb_line_thick(s, cx + h / 3, cy, cx - h / 3, cy + h / 2, t, c);
        break;
    case G_GRID: {
        int32_t b = sz * 4 / 10, g = sz / 6;
        fb_rect(s, cx - b - g / 2, cy - b - g / 2, b, b, c); fb_rect(s, cx + g / 2, cy - b - g / 2, b, b, c);
        fb_rect(s, cx - b - g / 2, cy + g / 2, b, b, c);     fb_rect(s, cx + g / 2, cy + g / 2, b, b, c);
        break; }
    case G_LIST:
        for (int i = -1; i <= 1; i++) { fb_rect(s, cx - h, cy + i * (sz / 3) - t / 2, sz / 6 + 1, t + 1, c); fb_rect(s, cx - h + sz / 4, cy + i * (sz / 3) - t / 2, sz * 3 / 4 - sz / 4, t, c); }
        break;
    case G_TRASH:
        fb_rect_outline(s, cx - h * 2 / 3, cy - h / 3, h * 4 / 3, h + h / 3, c);
        fb_rect(s, cx - h, cy - h / 3 - t, h * 2, t, c);
        fb_rect(s, cx - h / 3, cy - h / 3 - t * 3, h * 2 / 3, t * 2, c);
        break;
    case G_MOON:
        fb_arc(s, cx, cy, (float)sz / 2.6f, 60, 330, t, c);
        fb_arc(s, cx + sz / 6, cy - sz / 8, (float)sz / 3.2f, 70, 250, t, c);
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
        char name[96] = {0}, exec[256] = {0}, cat[48] = {0}, cmt[96] = {0}, kws[96] = {0};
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
            else if (strncmp(line, "Comment=", 8) == 0 && !cmt[0]) snprintf(cmt, sizeof(cmt), "%.*s", (int)sizeof(cmt) - 1, line + 8);
            else if (strncmp(line, "Keywords=", 9) == 0 && !kws[0]) snprintf(kws, sizeof(kws), "%.*s", (int)sizeof(kws) - 1, line + 9);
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
        snprintf(a->comment, sizeof(a->comment), "%s", cmt);
        snprintf(a->keywords, sizeof(a->keywords), "%s", kws);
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

static int app_by_name_fwd(const ShellState *st, const char *name) {
    for (int i = 0; i < st->app_count; i++) if (strcasecmp(st->apps[i].name, name) == 0) return i;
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
    for (int i = 0; i < st->pin_n && st->dock_count < MAX_DOCK_SLOTS; i++) {
        int ai = app_by_name_fwd(st, st->pin_names[i]);
        if (ai < 0) continue;
        DockSlot *ds = &st->dock_slots[st->dock_count++];
        memset(ds, 0, sizeof(*ds));
        ds->is_pin = true;
        ds->app_idx = ai;
        ds->icon = classify_app_icon(st->apps[ai].name, st->apps[ai].exec);
        char _lbl[96]; memcpy(_lbl, st->apps[ai].name, sizeof(_lbl)); snprintf(ds->label, sizeof(ds->label), "%.8s", _lbl);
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
    reconcile_workspaces(st);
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
    st->panel.dirty = true;
    update_dock_visibility(st);
}

/* ==================== PANTHEON-UNDER-DATUM RENDERERS ==================== */

/* ==================== TRAY STATE (Band 1) ==================== */

static int read_int_file(const char *path) {
    FILE *f = fopen(path, "r");
    if (!f) return -1;
    int v = -1;
    if (fscanf(f, "%d", &v) != 1) v = -1;
    fclose(f);
    return v;
}

static void refresh_stats(ShellState *st) {
    static const char *const cap[] = { "/sys/class/power_supply/battery/capacity",
        "/sys/class/power_supply/BAT0/capacity", "/sys/class/power_supply/BAT1/capacity" };
    static const char *const sta[] = { "/sys/class/power_supply/battery/status",
        "/sys/class/power_supply/BAT0/status", "/sys/class/power_supply/BAT1/status" };
    st->bat_pct = -1;
    st->bat_chg = false;
    for (int i = 0; i < 3 && st->bat_pct < 0; i++) {
        st->bat_pct = read_int_file(cap[i]);
        if (st->bat_pct >= 0) {
            FILE *f = fopen(sta[i], "r");
            if (f) {
                char b[48] = {0};
                if (fgets(b, sizeof(b), f)) {
                    trim_crlf(b);
                    st->bat_chg = (strcasecmp(b, "Charging") == 0 || strcasecmp(b, "Full") == 0);
                }
                fclose(f);
            }
        }
    }
    int t = read_int_file("/sys/class/thermal/thermal_zone0/temp");
    st->temp_c = t > 1000 ? t / 1000 : t;

    /* Host bridge (same socket the Wayland shell uses), then /proc/net/route fallback */
    st->net_online = false;
    snprintf(st->net_sum, sizeof(st->net_sum), "Host bridge");
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd >= 0) {
        struct timeval tv = { 0, 50000 };
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
        struct sockaddr_un sa;
        memset(&sa, 0, sizeof(sa));
        sa.sun_family = AF_UNIX;
        snprintf(sa.sun_path, sizeof(sa.sun_path), "/tmp/entropic/radio.sock");
        if (connect(fd, (struct sockaddr *)&sa, sizeof(sa)) == 0) {
            const char *req = "wifi status\n";
            if (send(fd, req, strlen(req), MSG_NOSIGNAL) > 0) {
                char buf[384];
                ssize_t n = recv(fd, buf, sizeof(buf) - 1, 0);
                if (n > 0) {
                    buf[n] = '\0';
                    if (strstr(buf, "Wi-Fi Radio: ON") || strstr(buf, "Active Transport: Wi-Fi")) {
                        st->net_online = true;
                        snprintf(st->net_sum, sizeof(st->net_sum), "Android Wi-Fi bridge");
                    }
                    const char *ssid = strstr(buf, "SSID:");
                    if (ssid) {
                        ssid += 5;
                        while (*ssid == ' ' || *ssid == '"') ssid++;
                        char tmp[64];
                        size_t j = 0;
                        while (ssid[j] && ssid[j] != '|' && ssid[j] != '\n' && ssid[j] != '"' && j + 1 < sizeof(tmp)) { tmp[j] = ssid[j]; j++; }
                        while (j > 0 && tmp[j - 1] == ' ') j--;
                        tmp[j] = '\0';
                        if (tmp[0] && strcmp(tmp, "<unknown ssid>") != 0) snprintf(st->net_sum, sizeof(st->net_sum), "%.60s", tmp);
                    }
                }
            }
        }
        close(fd);
    }
    if (!st->net_online) {
        FILE *f = fopen("/proc/net/route", "r");
        if (f) {
            char line[256];
            int lines = 0;
            while (fgets(line, sizeof(line), f)) lines++;
            fclose(f);
            if (lines > 1) { st->net_online = true; snprintf(st->net_sum, sizeof(st->net_sum), "Host network active"); }
        }
    }

    st->vol_pct = -1;
    st->vol_muted = false;
    FILE *p = popen("amixer sget Master 2>/dev/null", "r");
    if (p) {
        char line[256];
        while (fgets(line, sizeof(line), p)) {
            char *pc = strchr(line, '%');
            if (pc && st->vol_pct < 0) {
                char *lb = pc;
                while (lb > line && *(lb - 1) != '[') lb--;
                st->vol_pct = atoi(lb);
            }
            if (strstr(line, "[off]")) st->vol_muted = true;
        }
        pclose(p);
    }
}

/* ==================== NOTIFICATION SOURCE (org.freedesktop.Notifications + spool) ==================== */

static long now_ms(void) {
    struct timeval tv;
    gettimeofday(&tv, NULL);
    return (long)(tv.tv_sec * 1000L + tv.tv_usec / 1000L);
}

static int rule_mode(const ShellState *st, const char *app) {
    for (int i = 0; i < st->rule_n; i++) if (strcasecmp(st->rules[i].app, app) == 0) return st->rules[i].mode;
    return 0;
}

static void rule_set(ShellState *st, const char *app, int mode) {
    for (int i = 0; i < st->rule_n; i++) if (strcasecmp(st->rules[i].app, app) == 0) { st->rules[i].mode = mode; return; }
    if (st->rule_n < MAX_RULES) {
        snprintf(st->rules[st->rule_n].app, sizeof(st->rules[0].app), "%s", app);
        st->rules[st->rule_n++].mode = mode;
    }
}

static const char *rule_label(int mode) {
    switch (mode) { case 1: return "Urgent only"; case 2: return "Silent"; case 3: return "Blocked"; }
    return "All alerts";
}

static int unread_count(const ShellState *st) {
    int n = 0;
    for (int i = 0; i < st->note_n; i++) if (!st->notes[i].read) n++;
    return n;
}

static void emit_android_open_hook(const char *pkg) {
    if (!pkg || !pkg[0]) return;
    mkdir("/tmp/entropic", 0700);
    const char *tmp = "/tmp/entropic/.android-open.req.tmp";
    FILE *f = fopen(tmp, "w");
    if (!f) return;
    fprintf(f, "%s\n", pkg);
    if (fclose(f) == 0) {
        if (rename(tmp, "/tmp/entropic/android-open.req") != 0) unlink(tmp);
    } else {
        unlink(tmp);
    }
}

/* D13: keep the toast banner pinned to the same notification across list removals —
 * call after every memmove that drops cnt entries at index idx. */
static void notes_removed_at(ShellState *st, int idx, int cnt) {
    if (st->toast_idx < 0) return;
    if (st->toast_idx < idx) return;                          /* below the removal: unaffected */
    if (st->toast_idx < idx + cnt) { st->toast_idx = -1; return; } /* the toasted note itself is gone */
    st->toast_idx -= cnt;
}

static uint32_t notify_post_pkg(ShellState *st, const char *app, uint32_t replaces, const char *summary, const char *body, int urgency, const char *android_pkg) {
    if (!app || !app[0]) app = "System";
    int mode = rule_mode(st, app);
    uint32_t id = replaces ? replaces : st->note_next++;
    if (mode == 3) return id; /* permanently silenced: never stored, never shown */
    Notif *n = NULL;
    if (replaces) for (int i = 0; i < st->note_n; i++) if (st->notes[i].id == replaces) { n = &st->notes[i]; break; }
    if (!n) {
        if (st->note_n >= MAX_NOTIFS) {
            memmove(&st->notes[0], &st->notes[1], sizeof(Notif) * (MAX_NOTIFS - 1));
            st->note_n--;
            notes_removed_at(st, 0, 1);
        }
        n = &st->notes[st->note_n++];
    }
    memset(n, 0, sizeof(*n));
    n->id = id; n->urgency = urgency; n->when = time(NULL);
    snprintf(n->app, sizeof(n->app), "%s", app);
    snprintf(n->summary, sizeof(n->summary), "%s", summary ? summary : "");
    snprintf(n->body, sizeof(n->body), "%s", body ? body : "");
    if (android_pkg && android_pkg[0]) snprintf(n->android_pkg, sizeof(n->android_pkg), "%s", android_pkg);
    bool toast = !st->dnd && (mode == 0 || (mode == 1 && urgency == 2));
    if (toast) { st->toast_pending = true; st->toast_idx = (int)(n - st->notes); }
    st->panel.dirty = true;
    st->ncw.dirty = true;
    return id;
}

static uint32_t notify_post(ShellState *st, const char *app, uint32_t replaces, const char *summary, const char *body, int urgency) {
    return notify_post_pkg(st, app, replaces, summary, body, urgency, NULL);
}

/* --- minimal D-Bus wire encoder/decoder --- */
typedef struct { uint8_t d[2048]; size_t n; } MB;
static void mb_al(MB *m, size_t a) { while (m->n % a && m->n < sizeof(m->d)) m->d[m->n++] = 0; }
static void mb_b(MB *m, uint8_t v) { if (m->n < sizeof(m->d)) m->d[m->n++] = v; }
static void mb_u32(MB *m, uint32_t v) { mb_al(m, 4); for (int i = 0; i < 4; i++) mb_b(m, (uint8_t)(v >> (8 * i))); }
static void mb_str(MB *m, const char *s) { size_t l = strlen(s); mb_u32(m, (uint32_t)l); for (size_t i = 0; i <= l; i++) mb_b(m, (uint8_t)s[i]); }
static void mb_sig(MB *m, const char *s) { size_t l = strlen(s); mb_b(m, (uint8_t)l); for (size_t i = 0; i <= l; i++) mb_b(m, (uint8_t)s[i]); }
static void mb_f_str(MB *f, uint8_t code, char type, const char *v) {
    mb_al(f, 8); mb_b(f, code); char sg[2] = { type, 0 }; mb_sig(f, sg);
    if (type == 'g') mb_sig(f, v); else mb_str(f, v);
}
static void mb_f_u32(MB *f, uint8_t code, uint32_t v) { mb_al(f, 8); mb_b(f, code); mb_sig(f, "u"); mb_u32(f, v); }

static void dbus_send(ShellState *st, uint8_t type, uint32_t reply_serial, const char *dest, const char *path,
                      const char *iface, const char *member, const char *errname, const char *sig, const MB *body) {
    MB f; f.n = 0;
    if (path) mb_f_str(&f, 1, 'o', path);
    if (iface) mb_f_str(&f, 2, 's', iface);
    if (member) mb_f_str(&f, 3, 's', member);
    if (errname) mb_f_str(&f, 4, 's', errname);
    if (type >= 2) mb_f_u32(&f, 5, reply_serial);
    if (dest) mb_f_str(&f, 6, 's', dest);
    if (sig && sig[0]) mb_f_str(&f, 8, 'g', sig);
    uint8_t out[4300]; size_t n = 0;
    uint32_t bl = body ? (uint32_t)body->n : 0, ser = ++st->dbus_serial, fl = (uint32_t)f.n;
    out[n++] = 'l'; out[n++] = type; out[n++] = 0; out[n++] = 1;
    for (int i = 0; i < 4; i++) out[n++] = (uint8_t)(bl >> (8 * i));
    for (int i = 0; i < 4; i++) out[n++] = (uint8_t)(ser >> (8 * i));
    for (int i = 0; i < 4; i++) out[n++] = (uint8_t)(fl >> (8 * i));
    memcpy(out + n, f.d, f.n); n += f.n;
    while (n % 8) out[n++] = 0;
    if (body) { memcpy(out + n, body->d, body->n); n += body->n; }
    if (!write_all(st->dbus_fd, out, n)) { close(st->dbus_fd); st->dbus_fd = -1; }
}

static bool dbus_connect(ShellState *st) {
    char addr[256] = {0};
    const char *e = getenv("DBUS_SESSION_BUS_ADDRESS");
    if (e && *e) snprintf(addr, sizeof(addr), "%s", e);
    else {
        char p[96]; snprintf(p, sizeof(p), "/run/user/%u/bus", (unsigned)getuid());
        if (access(p, F_OK) == 0) snprintf(addr, sizeof(addr), "unix:path=%s", p);
        else if (!st->dbus_spawned && access("/usr/bin/dbus-daemon", X_OK) == 0) {
            st->dbus_spawned = true;
            FILE *fp = popen("dbus-daemon --session --fork --print-address 2>/dev/null", "r");
            if (fp) { if (fgets(addr, sizeof(addr), fp)) trim_crlf(addr); pclose(fp); }
            if (addr[0]) setenv("DBUS_SESSION_BUS_ADDRESS", addr, 1); /* so launched apps (Firefox) find us */
        }
    }
    if (!addr[0]) return false;
    char *c = strchr(addr, ','); if (c) *c = 0;
    struct sockaddr_un sa; memset(&sa, 0, sizeof(sa)); sa.sun_family = AF_UNIX;
    socklen_t len;
    if (!strncmp(addr, "unix:path=", 10)) { snprintf(sa.sun_path, sizeof(sa.sun_path), "%.*s", (int)(sizeof(sa.sun_path) - 1), addr + 10); len = sizeof(sa); }
    else if (!strncmp(addr, "unix:abstract=", 14)) { size_t l = strlen(addr + 14); if (l > sizeof(sa.sun_path) - 2) return false; memcpy(sa.sun_path + 1, addr + 14, l); len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + l); }
    else return false;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return false;
    struct timeval tv = { 1, 0 };
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    if (connect(fd, (struct sockaddr *)&sa, len) != 0) { close(fd); return false; }
    char uid[16], hex[40]; snprintf(uid, sizeof(uid), "%u", (unsigned)getuid());
    size_t hl = 0; for (size_t i = 0; uid[i]; i++) hl += (size_t)snprintf(hex + hl, sizeof(hex) - hl, "%02x", (unsigned char)uid[i]);
    char au[128]; size_t an = (size_t)snprintf(au + 1, sizeof(au) - 1, "AUTH EXTERNAL %s\r\n", hex); au[0] = 0;
    if (!write_all(fd, au, an + 1)) { close(fd); return false; }
    char rb[128]; size_t rn = 0;
    while (rn < sizeof(rb) - 1) { char ch; ssize_t r = read(fd, &ch, 1); if (r <= 0) break; rb[rn++] = ch; if (rn >= 2 && rb[rn - 2] == '\r' && rb[rn - 1] == '\n') break; }
    rb[rn] = 0;
    if (strncmp(rb, "OK", 2) != 0 || !write_all(fd, "BEGIN\r\n", 7)) { close(fd); return false; }
    int fl = fcntl(fd, F_GETFL, 0); fcntl(fd, F_SETFL, fl | O_NONBLOCK);
    st->dbus_fd = fd; st->dbus_serial = 0; st->dbuf_n = 0;
    dbus_send(st, 1, 0, "org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "Hello", NULL, NULL, NULL);
    MB b; b.n = 0; mb_str(&b, "org.freedesktop.Notifications"); mb_u32(&b, 4u);
    dbus_send(st, 1, 0, "org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "RequestName", NULL, "su", &b);
    return st->dbus_fd >= 0;
}

typedef struct { const uint8_t *d; size_t n, o; bool bad; } RD;
static void rd_al(RD *r, size_t a) { r->o = (r->o + a - 1) & ~(a - 1); }
static uint32_t rd_u32(RD *r) { rd_al(r, 4); if (r->o + 4 > r->n) { r->bad = true; return 0; } uint32_t v = u32(r->d + r->o); r->o += 4; return v; }
static void rd_str(RD *r, char *out, size_t cap) {
    uint32_t l = rd_u32(r);
    if (r->bad || r->o + l + 1 > r->n) { r->bad = true; if (cap) out[0] = 0; return; }
    snprintf(out, cap, "%.*s", (int)(l < cap - 1 ? l : cap - 1), (const char *)r->d + r->o);
    r->o += l + 1;
}

static void dbus_handle_msg(ShellState *st, const uint8_t *m, size_t total, size_t hdr_end, uint32_t flen, uint8_t type, uint8_t flags, uint32_t serial) {
    if (type != 1) return;
    char member[48] = "", iface[64] = "", sender[64] = "";
    size_t o = 16, fend = 16 + flen;
    while (o < fend && o < total) {
        o = (o + 7) & ~(size_t)7; if (o >= fend) break;
        uint8_t code = m[o++]; if (o >= total) break;
        uint8_t sl = m[o++]; if (o + sl + 1 > total) break;
        char vs = (char)m[o]; o += sl + 1;
        if (vs == 's' || vs == 'o') {
            o = (o + 3) & ~(size_t)3; if (o + 4 > total) break;
            uint32_t l = u32(m + o); o += 4; if (o + l + 1 > total) break;
            if (code == 3) snprintf(member, sizeof(member), "%.*s", (int)(l < sizeof(member) - 1 ? l : sizeof(member) - 1), (const char *)m + o);
            else if (code == 2) snprintf(iface, sizeof(iface), "%.*s", (int)(l < sizeof(iface) - 1 ? l : sizeof(iface) - 1), (const char *)m + o);
            else if (code == 7) snprintf(sender, sizeof(sender), "%.*s", (int)(l < sizeof(sender) - 1 ? l : sizeof(sender) - 1), (const char *)m + o);
            o += l + 1;
        } else if (vs == 'g') { /* A4: 'g' length byte may land exactly on the message boundary */
            if (o >= total) break;
            uint8_t l = m[o++];
            if (o + (size_t)l + 1 > total) break;
            o += (size_t)l + 1;
        }
        else if (vs == 'u') { o = (o + 3) & ~(size_t)3; o += 4; }
        else break;
    }
    bool want_reply = !(flags & 1);
    RD r = { m + hdr_end, total - hdr_end, 0, false };
    MB b; b.n = 0;
    if (!strcmp(member, "Notify")) {
        char app[48], icon[8], sum[96], body[200];
        rd_str(&r, app, sizeof(app));
        uint32_t rep = rd_u32(&r);
        rd_str(&r, icon, sizeof(icon));
        rd_str(&r, sum, sizeof(sum));
        rd_str(&r, body, sizeof(body));
        uint32_t al = rd_u32(&r); r.o += al;
        int urgency = 1;
        uint32_t dl = rd_u32(&r);
        if (!r.bad) {
            rd_al(&r, 8);
            size_t dend = r.o + dl;
            while (!r.bad && r.o < dend && dend <= r.n) {
                rd_al(&r, 8);
                char key[32]; rd_str(&r, key, sizeof(key));
                if (r.bad || r.o >= r.n) break;
                uint8_t sl = r.d[r.o++];
                /* D12: bounds-check the signature byte so we never read past the
                 * hint array into adjacent memory */
                if (r.o >= r.n) { r.bad = true; break; }
                char vs = (char)r.d[r.o];
                r.o += sl + 1;
                if (vs == 'y') { if (r.o < r.n) { if (!strcmp(key, "urgency")) urgency = r.d[r.o]; r.o++; } }
                else if (vs == 'b' || vs == 'i' || vs == 'u') rd_u32(&r);
                else if (vs == 's') { char tmp[8]; rd_str(&r, tmp, sizeof(tmp)); }
                else break;
            }
        }
        uint32_t id = notify_post(st, app, rep, sum, body, urgency);
        if (want_reply) { mb_u32(&b, id); dbus_send(st, 2, serial, sender, NULL, NULL, NULL, NULL, "u", &b); }
    } else if (!strcmp(member, "GetCapabilities")) {
        MB arr; arr.n = 0; mb_str(&arr, "body"); mb_str(&arr, "persistence");
        mb_u32(&b, (uint32_t)arr.n); memcpy(b.d + b.n, arr.d, arr.n); b.n += arr.n;
        if (want_reply) dbus_send(st, 2, serial, sender, NULL, NULL, NULL, NULL, "as", &b);
    } else if (!strcmp(member, "GetServerInformation")) {
        mb_str(&b, "Entropic Datum"); mb_str(&b, "Entropic"); mb_str(&b, "1.0"); mb_str(&b, "1.2");
        if (want_reply) dbus_send(st, 2, serial, sender, NULL, NULL, NULL, NULL, "ssss", &b);
    } else if (!strcmp(member, "CloseNotification")) {
        uint32_t id = rd_u32(&r);
        for (int i = 0; i < st->note_n; i++) if (st->notes[i].id == id) {
            memmove(&st->notes[i], &st->notes[i + 1], sizeof(Notif) * (size_t)(st->note_n - i - 1));
            st->note_n--;
            notes_removed_at(st, i, 1); /* D13 */
            break;
        }
        st->panel.dirty = true; st->ncw.dirty = true;
        if (want_reply) dbus_send(st, 2, serial, sender, NULL, NULL, NULL, NULL, NULL, NULL);
    } else if (!strcmp(iface, "org.freedesktop.DBus.Peer")) {
        if (want_reply) dbus_send(st, 2, serial, sender, NULL, NULL, NULL, NULL, NULL, NULL);
    } else if (want_reply) {
        dbus_send(st, 3, serial, sender, NULL, NULL, NULL, "org.freedesktop.DBus.Error.UnknownMethod", NULL, NULL);
    }
}

static void dbus_pump(ShellState *st) {
    if (st->dbus_fd < 0) return;
    uint8_t _dtmp[4096];
    size_t _dspace = st->dbuf_n < sizeof(st->dbuf) ? sizeof(st->dbuf) - st->dbuf_n : 0;
    if (_dspace == 0) { st->dbuf_n = 0; _dspace = sizeof(st->dbuf); }
    if (_dspace > sizeof(_dtmp)) _dspace = sizeof(_dtmp);
    ssize_t n = read(st->dbus_fd, _dtmp, _dspace);
    if (n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR)) { close(st->dbus_fd); st->dbus_fd = -1; return; }
    if (n > 0) { memcpy(st->dbuf + st->dbuf_n, _dtmp, (size_t)n); st->dbuf_n += (size_t)n; }
    /* R10-7: an oversized (but legitimate — D-Bus allows multi-MB notification
     * payloads) message used to be discarded with dbuf_n=0 and the still-arriving
     * tail re-parsed from offset 0 as a garbage header. Skip exactly total bytes
     * (known from the header) before parsing anything new. */
    if (st->dbus_skip > 0 && n > 0) {
        size_t eaten = st->dbus_skip < (size_t)n ? st->dbus_skip : (size_t)n;
        st->dbus_skip -= eaten;
        /* R14 (audit F-6/CD-2/GX-3): the discarded span sits at the FRONT of dbuf —
         * dbuf_n was zeroed when the skip was armed, so this read landed at offset 0
         * and the valid tail of the read (if any) is [eaten, n). Compact on EVERY
         * pump, not just the completing one: the old code early-returned with the
         * residue still in dbuf, so a skip spanning several 4KB reads (any payload
         * over ~4KB — the multi-MB image-data class R10-7 was written for)
         * accumulated stale bytes, the completing memmove then moved from the wrong
         * base, a garbage dbus_skip was armed from junk, and every subsequent
         * notification was silently discarded until restart. Proven by two
         * independent simulations of the verbatim production logic. */
        memmove(st->dbuf, st->dbuf + eaten, (size_t)n - eaten);
        st->dbuf_n = (size_t)n - eaten;
        n = (ssize_t)st->dbuf_n;
        if (st->dbus_skip > 0) return; /* rest of the oversized message still in flight */
    }
    while (st->dbuf_n >= 16) {
        const uint8_t *m = st->dbuf;
        uint32_t bl = u32(m + 4), ser = u32(m + 8), fl = u32(m + 12);
        size_t hdr_end = (16 + (size_t)fl + 7) & ~(size_t)7;
        size_t total = hdr_end + bl;
        if (total > sizeof(st->dbuf)) {
            /* Track how many bytes to discard across reads: the remainder of the
             * current buffer plus whatever still arrives. */
            st->dbus_skip = total - st->dbuf_n;
            st->dbuf_n = 0;
            break;
        }
        if (st->dbuf_n < total) break;
        dbus_handle_msg(st, m, total, hdr_end, fl, m[1], m[2], ser);
        if (st->dbus_fd < 0) { st->dbuf_n = 0; return; }
        memmove(st->dbuf, st->dbuf + total, st->dbuf_n - total);
        st->dbuf_n -= total;
    }
}

/* Read one line safely into buf, discarding any overflow before the next newline. */
static bool read_spool_line(FILE *f, char *buf, size_t sz) {
    if (!fgets(buf, (int)sz, f)) return false;
    size_t l = strlen(buf);
    if (l > 0 && buf[l - 1] != '\n') {
        int ch;
        while ((ch = fgetc(f)) != '\n' && ch != EOF) {}
    }
    trim_crlf(buf);
    return true;
}

/* Spool fallback: any process may drop /tmp/entropic/notify/<name> = app\nsummary\nbody\nurgency(0-2)\nandroid_pkg(optional) */
static void spool_scan(ShellState *st) {
    DIR *d = opendir("/tmp/entropic/notify");
    if (!d) return;
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        if (de->d_name[0] == '.') continue;
        char p[320]; snprintf(p, sizeof(p), "/tmp/entropic/notify/%s", de->d_name);
        FILE *f = fopen(p, "r");
        if (!f) continue;
        char a[48] = "", s[96] = "", b[200] = "", u[8] = "1", pkg[96] = "";
        if (read_spool_line(f, a, sizeof(a)) &&
            read_spool_line(f, s, sizeof(s)) &&
            read_spool_line(f, b, sizeof(b)) &&
            read_spool_line(f, u, sizeof(u))) {
            read_spool_line(f, pkg, sizeof(pkg));
        }
        fclose(f);
        unlink(p);
        notify_post_pkg(st, a, 0, s, b, atoi(u), pkg[0] ? pkg : NULL);
    }
    closedir(d);
}

static bool zone_active(const ShellState *st, const Zone *z) {
    switch (z->kind) {
    case Z_APPS: return st->sheet_open;
    case Z_OVERVIEW: return st->ov_open;
    case Z_WS: return z->arg == st->cur_ws;
    case Z_NET: return st->pop_kind == 1;
    case Z_SND: return st->pop_kind == 2;
    case Z_BAT: return st->pop_kind == 3;
    case Z_NOT: return st->nc_open;
    case Z_PWR: return st->pop_kind == 5;
    case Z_SET: return st->set_open;
    }
    return false;
}

static void render_panel(ShellState *st) {
    SurfaceWin *s = &st->panel;
    if (!s->pixels) return;
    const DatumPalette *p = st->pal;
    int32_t rule = datum_dp_px(DATUM_RULE_STROKE_DP, st->density);
    int32_t tick = datum_dp_px(DATUM_TICK_STROKE_DP, st->density);
    int32_t pad_x = datum_dp_px(12, st->density);
    int32_t tk_in = datum_dp_px(9, st->density);
    int32_t gsz = datum_dp_px(st->is_tv ? 20 : 16, st->density);
    int32_t gap = datum_dp_px(6, st->density);
    int32_t base_y = (s->h + st->f_t1->ascent - st->f_t1->descent) / 2;
    int32_t c_base = (s->h + st->f_t0->ascent - st->f_t0->descent) / 2;
    int32_t cyc = (s->h - rule) / 2;

    fb_fill(s, p->plate);
    fb_rect(s, 0, s->h - rule, s->w, rule, p->rule);
    st->zone_count = 0;

    /* ---- Left group: [apps glyph] Applications | workspaces | [overview glyph] Overview ---- */
    int32_t x = 0;
    struct { int kind; int arg; char lbl[32]; int32_t w; } L[16];
    int ln = 0;
    L[ln].kind = Z_APPS; L[ln].arg = 0; snprintf(L[ln].lbl, sizeof(L[ln].lbl), "Applications");
    L[ln].w = pad_x * 2 + gsz + gap + datum_font_measure_utf8(st->f_t1, L[ln].lbl); ln++;
    for (int w = 1; w <= st->ws_count && ln < 14; w++) {
        L[ln].kind = Z_WS; L[ln].arg = w; snprintf(L[ln].lbl, sizeof(L[ln].lbl), "%d", w);
        L[ln].w = datum_dp_px(28, st->density); ln++;
    }
    L[ln].kind = Z_OVERVIEW; L[ln].arg = 0; snprintf(L[ln].lbl, sizeof(L[ln].lbl), "Overview");
    L[ln].w = pad_x * 2 + gsz + gap + datum_font_measure_utf8(st->f_t1, L[ln].lbl); ln++;
    for (int i = 0; i < ln; i++) {
        Zone z = { L[i].kind, L[i].arg, x, L[i].w };
        if (st->zone_count < MAX_ZONES) st->zones[st->zone_count++] = z;
        int zi = st->zone_count - 1;
        bool act = zone_active(st, &z);
        if (act) {
            fb_rect_blend(s, x, 0, L[i].w, s->h - rule, p->signal_wash);
            fb_rect(s, x, s->h - rule - tick, L[i].w, tick, p->signal);
        } else if (zi == st->hover_zone) {
            fb_rect(s, x, 0, L[i].w, s->h - rule, p->plate_hover);
        }
        if (z.kind == Z_WS) {
            int32_t tw = datum_font_measure_utf8(st->f_t0, L[i].lbl);
            fb_text(s, st->f_t0, x + (L[i].w - tw) / 2, c_base, L[i].lbl, p->ink, L[i].w);
        } else {
            fb_glyph(s, x + pad_x + gsz / 2, cyc, gsz, z.kind == Z_APPS ? G_APPS : G_OVERVIEW, p->ink, 0);
            fb_text(s, st->f_t1, x + pad_x + gsz + gap, base_y, L[i].lbl, p->ink, L[i].w);
        }
        x += L[i].w;
        fb_rect(s, x - rule, tk_in, rule, s->h - tk_in * 2, p->rule);
    }

    /* ---- Center clock ---- */
    time_t now = time(NULL);
    struct tm tm;
    localtime_r(&now, &tm);
    st->last_minute = tm.tm_min;
    char clock_buf[64];
    strftime(clock_buf, sizeof(clock_buf), "%a %d %b  %H:%M", &tm);
    int32_t cw = datum_font_measure_utf8(st->f_t0, clock_buf);
    fb_text(s, st->f_t0, (s->w - cw) / 2, c_base, clock_buf, p->ink, cw + 4);

    /* ---- Right group (right-to-left): vector glyph + optional tabular value ---- */
    char snd_v[16] = "", bat_v[40] = "", not_v[8] = "";
    if (st->vol_pct >= 0 && !st->vol_muted) snprintf(snd_v, sizeof(snd_v), "%d%%", st->vol_pct);
    if (st->bat_pct >= 0) snprintf(bat_v, sizeof(bat_v), "%d%%", st->bat_pct);
    if (st->show_temp && st->temp_c > 0) {
        size_t l = strlen(bat_v);
        snprintf(bat_v + l, sizeof(bat_v) - l, "%s%d\xC2\xB0""C", l ? " \xC2\xB7 " : "", st->temp_c);
    }
    int unread = unread_count(st);
    if (unread > 0) snprintf(not_v, sizeof(not_v), "%d", unread > 99 ? 99 : unread);
    struct { int kind; GlyphKind g; const char *val; int gv; uint32_t col; } R[] = {
        { Z_NET, G_WIFI, "", st->net_online ? 0 : 1, st->net_online ? p->ink : p->caution },
        { Z_SND, G_SPEAKER, snd_v, (st->vol_muted || st->vol_pct < 0) ? 1 : 0, p->ink },
        { Z_BAT, G_BATTERY, bat_v, st->bat_pct < 0 ? 100 : st->bat_pct,
          (st->bat_pct >= 0 && st->bat_pct <= 15 && !st->bat_chg) ? p->stop : p->ink },
        { Z_NOT, G_BELL, not_v, st->dnd ? 1 : 0, st->dnd ? p->ink_secondary : p->ink },
        { Z_SET, G_GEAR, "", 0, p->ink },
        { Z_PWR, G_POWER, "", 0, p->ink },
    };
    int32_t rx = s->w;
    for (int i = (int)(sizeof(R) / sizeof(R[0])) - 1; i >= 0; i--) {
        int32_t vw = R[i].val[0] ? datum_font_measure_utf8(st->f_t0, R[i].val) + gap : 0;
        int32_t w = pad_x * 2 + gsz + vw;
        rx -= w;
        Zone z = { R[i].kind, 0, rx, w };
        if (st->zone_count < MAX_ZONES) st->zones[st->zone_count++] = z;
        int zi = st->zone_count - 1;
        if (zone_active(st, &z)) {
            fb_rect_blend(s, rx, 0, w, s->h - rule, p->signal_wash);
            fb_rect(s, rx, s->h - rule - tick, w, tick, p->signal);
        } else if (zi == st->hover_zone) {
            fb_rect(s, rx, 0, w, s->h - rule, p->plate_hover);
        }
        fb_glyph(s, rx + pad_x + gsz / 2, cyc, gsz, R[i].g, R[i].col, R[i].gv);
        if (R[i].val[0]) fb_text(s, st->f_t0, rx + pad_x + gsz + gap, c_base, R[i].val, R[i].col, vw);
        fb_rect(s, rx, tk_in, rule, s->h - tk_in * 2, p->rule);
    }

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

/* ==================== SHEET LAYOUT (shared by render + hit-test) ==================== */

typedef struct {
    int32_t hdr_h, pad, sb_y, sb_h, chip_y, chip_h, side_w;
    int32_t grid_x, grid_y, grid_w, grid_h, foot_y, foot_h, cell_w, cell_h;
    int cols, vis_rows;
} SheetL;

static const char *const k_cats[7] = { "All", "Recent", "Linux", "Media", "Web", "Tools", "System" };

static void sheet_layout(const ShellState *st, SheetL *L) {
    float d = st->density;
    L->pad = datum_dp_px(14, d);
    L->hdr_h = datum_dp_px(st->is_tv ? 44 : 36, d);
    L->sb_y = L->hdr_h + L->pad;
    L->sb_h = datum_dp_px(32, d);
    L->chip_y = L->sb_y + L->sb_h + L->pad / 2;
    L->chip_h = datum_dp_px(24, d);
    L->side_w = st->sheet.w >= datum_dp_px(480, d) ? st->sheet.w / 4 : 0;
    L->foot_h = datum_dp_px(34, d);
    L->foot_y = st->sheet.h - L->foot_h;
    L->grid_x = L->side_w + L->pad;
    L->grid_w = st->sheet.w - L->side_w - L->pad * 2;
    L->grid_y = L->chip_y + L->chip_h + L->pad;
    L->grid_h = L->foot_y - L->grid_y - L->pad / 2;
    L->cell_h = datum_dp_px(st->is_tv ? 92 : 76, d);
    int cols = st->cols_pref > 0 ? st->cols_pref : L->grid_w / datum_dp_px(st->is_tv ? 130 : 104, d);
    if (cols < 2) cols = 2;
    if (cols > 8) cols = 8;
    L->cols = cols;
    if (st->list_mode) { cols = 1; L->cell_h = datum_dp_px(36, d); }
    L->cols = cols;
    L->cell_w = L->grid_w / cols;
    L->vis_rows = L->grid_h / L->cell_h;
    if (L->vis_rows < 1) L->vis_rows = 1;
}


static int32_t chip_pos(const ShellState *st, const SheetL *L, int i, int32_t *w_out) {
    int32_t x = L->pad + L->side_w;
    int32_t gap = datum_dp_px(6, st->density);
    for (int k = 0; k < 7; k++) {
        int32_t w = datum_font_measure_utf8(st->f_t0, k_cats[k]) + datum_dp_px(16, st->density);
        if (k == i) { *w_out = w; return x; }
        x += w + gap;
    }
    *w_out = 0;
    return x;
}

static const struct { const char *label; const char *cmd; } k_places[] = {
    { "Home", "xdg-open \"$HOME\"" }, { "Documents", "xdg-open \"$HOME/Documents\"" },
    { "Downloads", "xdg-open \"$HOME/Downloads\"" }, { "Files", "xdg-open /" },
};
#define N_PLACES 4

/* Sidebar rows: kind 0=header 1=pin 2=place */
typedef struct { int kind; int arg; int32_t y; const char *label; } SideItem;

static int sidebar_items(const ShellState *st, const SheetL *L, SideItem *out, int cap) {
    int n = 0;
    int32_t row = datum_dp_px(26, st->density);
    int32_t y = L->sb_y;
    if (n < cap) out[n++] = (SideItem){ 0, 0, y, "Pinned" };
    y += row;
    for (int i = 0; i < st->pin_n && n < cap; i++) { out[n++] = (SideItem){ 1, i, y, st->pin_names[i] }; y += row; }
    y += row / 2;
    if (n < cap) out[n++] = (SideItem){ 0, 0, y, "Places" };
    y += row;
    for (int i = 0; i < N_PLACES && n < cap; i++) { out[n++] = (SideItem){ 2, i, y, k_places[i].label }; y += row; }
    return n;
}

static void footer_rects(const ShellState *st, const SheetL *L, int32_t x[3], int32_t w[3]) {
    int32_t pad = L->pad;
    const char *lbl[3] = { "Settings", "Theme", "Sleep" };
    for (int i = 0; i < 3; i++) w[i] = datum_font_measure_utf8(st->f_t0, lbl[i]) + pad * 2;
    x[0] = 0; x[1] = w[0];
    x[2] = st->sheet.w - w[2];
}

static int app_by_name(const ShellState *st, const char *name) {
    for (int i = 0; i < st->app_count; i++) if (strcasecmp(st->apps[i].name, name) == 0) return i;
    return -1;
}

static bool pin_has(const ShellState *st, const char *name) {
    for (int i = 0; i < st->pin_n; i++) if (strcasecmp(st->pin_names[i], name) == 0) return true;
    return false;
}

static void save_config(const ShellState *st) {
    const char *home = getenv("HOME");
    if (!home) return;
    char dir[400], path[440];
    snprintf(dir, sizeof(dir), "%s/.config", home); mkdir(dir, 0755);
    snprintf(dir, sizeof(dir), "%s/.config/entropic", home); mkdir(dir, 0755);
    snprintf(path, sizeof(path), "%s/x11-shell.conf", dir);
    FILE *f = fopen(path, "w");
    if (!f) return;
    fprintf(f, "theme=%s\nscale=%.2f\nautohide=%d\ntemp=%d\ncols=%d\ndnd=%d\nlist=%d\n", st->is_paper ? "paper" : "graphite",
            (double)st->density, st->dock_autohide ? 1 : 0, st->show_temp ? 1 : 0, st->cols_pref, st->dnd ? 1 : 0, st->list_mode ? 1 : 0);
    for (int i = 0; i < st->rule_n; i++) fprintf(f, "rule=%s|%d\n", st->rules[i].app, st->rules[i].mode);
    for (int i = 0; i < st->pin_n; i++) fprintf(f, "pin=%s\n", st->pin_names[i]);
    fclose(f);
}

static void pin_toggle(ShellState *st, const char *name) {
    for (int i = 0; i < st->pin_n; i++) {
        if (strcasecmp(st->pin_names[i], name) == 0) {
            for (int k = i; k + 1 < st->pin_n; k++) memcpy(st->pin_names[k], st->pin_names[k + 1], sizeof(st->pin_names[0]));
            st->pin_n--;
            goto done;
        }
    }
    if (st->pin_n < MAX_PINS) snprintf(st->pin_names[st->pin_n++], sizeof(st->pin_names[0]), "%s", name);
done:
    save_config(st);
    layout_dock_window(st);
    st->sheet.dirty = true;
}

static void note_recent(ShellState *st, int ai) {
    const char *name = st->apps[ai].name;
    int pos = st->recent_n < 8 ? st->recent_n : 7;
    for (int i = 0; i < st->recent_n; i++) if (strcasecmp(st->recent[i], name) == 0) { pos = i; break; }
    for (int i = pos; i > 0; i--) memcpy(st->recent[i], st->recent[i - 1], sizeof(st->recent[0]));
    snprintf(st->recent[0], sizeof(st->recent[0]), "%s", name);
    if (pos == st->recent_n && st->recent_n < 8) st->recent_n++;
}

static void launch_app_noted(ShellState *st, int ai) {
    if (ai < 0 || ai >= st->app_count) return;
    note_recent(st, ai);
    launch_app(st, ai);
}

static bool cat_match(const ShellState *st, const AppEntry *a, int cat) {
    const char *c = a->category;
    switch (cat) {
    case 1: for (int i = 0; i < st->recent_n; i++) if (strcasecmp(st->recent[i], a->name) == 0) return true; return false;
    case 2: return a->is_terminal || strcasestr(c, "System") || strcasestr(c, "TerminalEmulator") || strcasestr(c, "Development") || strcasestr(c, "ConsoleOnly");
    case 3: return strcasestr(c, "AudioVideo") || strcasestr(c, "Audio") || strcasestr(c, "Video") || strcasestr(c, "Graphics") || strcasestr(c, "Player");
    case 4: return strcasestr(c, "Network") || strcasestr(c, "WebBrowser") || strcasestr(c, "Email");
    case 5: return strcasestr(c, "Utility") || strcasestr(c, "Office") || strcasestr(c, "TextEditor") || strcasestr(c, "Accessories");
    case 6: return strcasestr(c, "System") || strcasestr(c, "Settings") || strcasestr(c, "Monitor") || strcasestr(c, "PackageManager");
    default: return true;
    }
}

static void refilter_cat(ShellState *st) {
    st->filtered_count = 0;
    for (int i = 0; i < st->app_count; i++) {
        if (!cat_match(st, &st->apps[i], st->cat)) continue;
        if (st->search_len == 0 || strcasestr(st->apps[i].name, st->search) != NULL) st->filtered[st->filtered_count++] = i;
    }
    st->app_scroll = 0;
    st->hover_app = -1;
    st->sheet.dirty = true;
}

static void render_sheet(ShellState *st) {
    SurfaceWin *s = &st->sheet;
    if (!s->pixels || !st->sheet_open) return;
    const DatumPalette *p = st->pal;
    int32_t rule = datum_dp_px(DATUM_RULE_STROKE_DP, st->density);
    SheetL L; sheet_layout(st, &L);
    int32_t pad = L.pad, hdr_h = L.hdr_h, btn_w = hdr_h;
    int32_t icon_sz = datum_dp_px(st->is_tv ? 10 : 8, st->density);
    int32_t t0b = st->f_t0->ascent - st->f_t0->descent;

    fb_fill(s, p->plate);
    if (!st->sheet_max) fb_rect(s, s->w - rule, 0, rule, s->h, p->rule_active);
    fb_rect(s, 0, s->h - rule, s->w, rule, p->rule_active);

    /* Header */
    fb_rect(s, 0, hdr_h - rule, s->w, rule, p->rule);
    fb_text(s, st->f_t1, pad, (hdr_h + st->f_t1->ascent - st->f_t1->descent) / 2, "Apps", p->ink, s->w - btn_w * 3 - pad * 2);
    int32_t cy = hdr_h / 2;
    fb_rect(s, s->w - btn_w * 3, 0, rule, hdr_h - rule, p->rule);
    fb_icon_min(s, s->w - btn_w * 3 + btn_w / 2, cy, icon_sz, p->ink_secondary);
    fb_rect(s, s->w - btn_w * 2, 0, rule, hdr_h - rule, p->rule);
    fb_icon_max(s, s->w - btn_w * 2 + btn_w / 2, cy, icon_sz, p->ink_secondary, st->sheet_max);
    fb_rect(s, s->w - btn_w, 0, rule, hdr_h - rule, p->rule);
    fb_icon_close(s, s->w - btn_w / 2, cy, icon_sz, p->ink_secondary);

    /* Focused live search well (signal border: it is the focus) */
    int32_t sx = L.grid_x - pad + pad;
    int32_t sw = s->w - sx - pad;
    fb_rect(s, sx, L.sb_y, sw, L.sb_h, p->well);
    fb_rect_outline(s, sx, L.sb_y, sw, L.sb_h, p->signal);
    char shown[80];
    if (st->search_len > 0) snprintf(shown, sizeof(shown), "%s_", st->search);
    else snprintf(shown, sizeof(shown), "Search apps & Linux systems...");
    fb_glyph(s, sx + datum_dp_px(14, st->density), L.sb_y + L.sb_h / 2, datum_dp_px(14, st->density), G_SEARCH, p->ink_secondary, 0);
    fb_text(s, st->f_t1, sx + datum_dp_px(30, st->density), L.sb_y + (L.sb_h + st->f_t1->ascent - st->f_t1->descent) / 2,
            shown, st->search_len ? p->ink : p->ink_secondary, sw - 40);

    /* Category chips */
    for (int i = 0; i < 7; i++) {
        int32_t cw; int32_t cx = chip_pos(st, &L, i, &cw);
        if (cx + cw > s->w - pad) break;
        bool act = (i == st->cat);
        if (act) fb_rect_blend(s, cx, L.chip_y, cw, L.chip_h, p->signal_wash);
        fb_rect_outline(s, cx, L.chip_y, cw, L.chip_h, act ? p->signal : p->rule);
        fb_text(s, st->f_t0, cx + datum_dp_px(8, st->density), L.chip_y + (L.chip_h + t0b) / 2, k_cats[i],
                act ? p->ink : p->ink_secondary, cw);
    }

    {   /* Grid | List switch (vector) */
        int32_t bsz = L.chip_h, bx = s->w - pad - bsz * 2;
        for (int k = 0; k < 2; k++) {
            bool act = (k == 1) == st->list_mode;
            if (act) fb_rect_blend(s, bx + k * bsz, L.chip_y, bsz, L.chip_h, p->signal_wash);
            fb_rect_outline(s, bx + k * bsz, L.chip_y, bsz, L.chip_h, act ? p->signal : p->rule);
            fb_glyph(s, bx + k * bsz + bsz / 2, L.chip_y + L.chip_h / 2, bsz * 5 / 8, k ? G_LIST : G_GRID, act ? p->ink : p->ink_secondary, 0);
        }
    }

    /* Left 1/4 sidebar: Pinned + Places */
    if (L.side_w > 0) {
        fb_rect(s, L.side_w - rule, hdr_h, rule, L.foot_y - hdr_h, p->rule);
        SideItem it[24];
        int n = sidebar_items(st, &L, it, 24);
        int32_t row = datum_dp_px(26, st->density);
        for (int i = 0; i < n; i++) {
            int32_t ty = it[i].y + (row + t0b) / 2;
            if (it[i].kind == 0) fb_text(s, st->f_t0, pad, ty, it[i].label, p->ink_muted, L.side_w - pad);
            else fb_text(s, st->f_t0, pad + datum_dp_px(6, st->density), ty, it[i].label, p->ink, L.side_w - pad * 2);
        }
    }

    /* Icon grid (scrollable) */
    int total_rows = (st->filtered_count + L.cols - 1) / L.cols;
    int32_t g_icon_sz = datum_dp_px(st->is_tv ? 28 : 22, st->density);
    for (int i = st->app_scroll * L.cols; i < st->filtered_count; i++) {
        int rel = i - st->app_scroll * L.cols;
        int row = rel / L.cols, col = rel % L.cols;
        if (row >= L.vis_rows) break;
        int32_t cx = L.grid_x + col * L.cell_w;
        int32_t cyc = L.grid_y + row * L.cell_h;
        if (i == st->hover_app) fb_rect(s, cx + 2, cyc + 2, L.cell_w - 4, L.cell_h - 4, p->plate_hover);
        const AppEntry *a = &st->apps[st->filtered[i]];
        XIconKind ik = classify_app_icon(a->name, a->exec);
        if (st->list_mode) {
            fb_vector_icon(s, cx + datum_dp_px(18, st->density), cyc + L.cell_h / 2, datum_dp_px(16, st->density), ik, p->ink);
            fb_text(s, st->f_t1, cx + datum_dp_px(38, st->density), cyc + (L.cell_h + st->f_t1->ascent - st->f_t1->descent) / 2, a->name, p->ink, L.cell_w - datum_dp_px(50, st->density));
            fb_rect(s, cx, cyc + L.cell_h - rule, L.cell_w, rule, p->rule);
            continue;
        }
        fb_vector_icon(s, cx + L.cell_w / 2, cyc + L.cell_h / 2 - datum_dp_px(10, st->density), g_icon_sz, ik, p->ink);
        int32_t tw = datum_font_measure_utf8(st->f_t0, a->name);
        int32_t max_tw = L.cell_w - datum_dp_px(10, st->density);
        int32_t tx = cx + (L.cell_w - (tw < max_tw ? tw : max_tw)) / 2;
        if (tx < cx + 4) tx = cx + 4;
        fb_text(s, st->f_t0, tx, cyc + L.cell_h - datum_dp_px(14, st->density), a->name, p->ink, max_tw);
    }
    if (total_rows > L.vis_rows) { /* scroll indicator */
        int32_t tr_x = s->w - datum_dp_px(4, st->density) - rule;
        int32_t th = L.grid_h * L.vis_rows / total_rows;
        if (th < datum_dp_px(12, st->density)) th = datum_dp_px(12, st->density);
        int32_t ty = L.grid_y + (L.grid_h - th) * st->app_scroll / (total_rows - L.vis_rows);
        fb_rect(s, tr_x, ty, datum_dp_px(2, st->density), th, p->ink_muted);
    }

    /* Ledger footer: Settings | Theme | N/M | Sleep */
    fb_rect(s, 0, L.foot_y, s->w, rule, p->rule);
    int32_t fx[3], fw[3]; footer_rects(st, &L, fx, fw);
    const char *fl[3] = { "Settings", "Theme", "Sleep" };
    for (int i = 0; i < 3; i++) {
        fb_text(s, st->f_t0, fx[i] + pad, L.foot_y + (L.foot_h + t0b) / 2, fl[i], p->ink, fw[i]);
        if (i < 2) fb_rect(s, fx[i] + fw[i] - rule, L.foot_y + rule, rule, L.foot_h - rule * 2, p->rule);
    }
    char cnt[32];
    snprintf(cnt, sizeof(cnt), "%d/%d", st->filtered_count, st->app_count);
    int32_t ctw = datum_font_measure_utf8(st->f_t0, cnt);
    fb_text(s, st->f_t0, (s->w - ctw) / 2, L.foot_y + (L.foot_h + t0b) / 2, cnt, p->ink_secondary, ctw + 4);
    fb_rect(s, fx[2], L.foot_y + rule, rule, L.foot_h - rule * 2, p->rule);

    x_put_image_chunked(&st->x, s->wid, s->pixels, s->w, s->h);
    s->dirty = false;
}

/* ==================== OVERLAYS: scrim, slide, popover, settings, overview ==================== */

static void surf_resize(ShellState *st, SurfaceWin *s, int32_t x, int32_t y, int32_t w, int32_t h) {
    if (s->x == x && s->y == y && s->w == w && s->h == h && s->pixels) return;
    if (s->w != w || s->h != h || !s->pixels) {
        free(s->pixels);
        s->pixels = (uint32_t *)calloc((size_t)w * (size_t)h, sizeof(uint32_t));
    }
    s->x = x; s->y = y; s->w = w; s->h = h;
    uint32_t v[4] = { (uint32_t)x, (uint32_t)y, (uint32_t)w, (uint32_t)h };
    x_configure_window(&st->x, s->wid, X_CFG_X | X_CFG_Y | X_CFG_WIDTH | X_CFG_HEIGHT, v, 4);
    s->dirty = true;
}

static void resize_sheet_window(ShellState *st) {
    int32_t target_w = st->sheet_max ? st->x.scr_w : st->sheet_base_w;
    int32_t target_h = st->x.scr_h - st->panel_h - st->dock_h;
    if (target_h < datum_dp_px(180, st->density)) target_h = st->x.scr_h - st->panel_h;
    surf_resize(st, &st->sheet, 0, st->panel_h, target_w, target_h);
}

static void raise_overlays(ShellState *st) {
    if (st->scrim_mapped) x_raise_window(&st->x, st->scrim_wid);
    if (st->sheet_open) x_raise_window(&st->x, st->sheet.wid);
    if (st->set_open) x_raise_window(&st->x, st->setw.wid);
    if (st->nc_open) x_raise_window(&st->x, st->ncw.wid);
    if (st->pop_kind) x_raise_window(&st->x, st->pop.wid);
    if (st->ov_open) x_raise_window(&st->x, st->ov.wid);
    if (!st->dock_hidden) x_raise_window(&st->x, st->dock.wid);
}

static void scrim_sync(ShellState *st) {
    bool need = st->sheet_open || st->pop_kind || st->set_open || st->nc_open;
    if (need && !st->scrim_mapped) {
        uint32_t v[4] = { 0, (uint32_t)st->panel_h, (uint32_t)st->x.scr_w, (uint32_t)(st->x.scr_h - st->panel_h) };
        x_configure_window(&st->x, st->scrim_wid, X_CFG_X | X_CFG_Y | X_CFG_WIDTH | X_CFG_HEIGHT, v, 4);
        x_map_window(&st->x, st->scrim_wid);
        st->scrim_mapped = true;
    } else if (!need && st->scrim_mapped) {
        x_unmap_window(&st->x, st->scrim_wid);
        st->scrim_mapped = false;
    }
}

/* 120 ms slide-in, ~10dp travel; dir=-1 slides from the left, +1 from the right */
static void slide_in(ShellState *st, SurfaceWin *s, int dir) {
    int32_t off = datum_dp_px(10, st->density);
    for (int i = 1; i <= 6; i++) {
        int32_t cur = s->x + dir * off * (6 - i) / 6;
        uint32_t v[1] = { (uint32_t)cur };
        x_configure_window(&st->x, s->wid, X_CFG_X, v, 1);
        usleep(20000);
    }
}

static void close_popover(ShellState *st) {
    if (!st->pop_kind) return;
    st->pop_kind = 0;
    x_unmap_window(&st->x, st->pop.wid);
    scrim_sync(st);
    st->panel.dirty = true;
}

static void close_settings(ShellState *st) {
    if (!st->set_open) return;
    st->set_open = false;
    x_unmap_window(&st->x, st->setw.wid);
    scrim_sync(st);
    st->panel.dirty = true;
}

static void close_overview(ShellState *st) {
    if (!st->ov_open) return;
    st->ov_open = false;
    x_unmap_window(&st->x, st->ov.wid);
    st->panel.dirty = true;
}

static void close_overlays(ShellState *st) {
    if (st->sheet_open) toggle_sheet(st, false);
    close_popover(st);
    close_settings(st);
    close_overview(st);
    close_nc(st);
}

static void pop_row(ShellState *st, const char *l, const char *r, const char *cmd) {
    if (st->pop_nrows >= MAX_POP_ROWS) return;
    PopRow *pr = &st->pop_rows[st->pop_nrows++];
    snprintf(pr->left, sizeof(pr->left), "%s", l);
    snprintf(pr->right, sizeof(pr->right), "%.*s", (int)(sizeof(pr->right) - 1), r ? r : "");
    snprintf(pr->cmd, sizeof(pr->cmd), "%s", cmd ? cmd : "");
}

static const char *pop_title(int kind) {
    switch (kind) { case 1: return "Network"; case 2: return "Sound"; case 3: return "Battery"; case 4: return "Notifications"; case 5: return "Session"; }
    return "";
}

static void build_popover_rows(ShellState *st) {
    char b[64];
    st->pop_nrows = 0;
    switch (st->pop_kind) {
    case 1:
        pop_row(st, "Wi-Fi", st->net_sum, "");
        pop_row(st, "Host bridge", st->net_online ? "Online" : "Offline", "");
        pop_row(st, "Network settings", ">", "nm-connection-editor");
        break;
    case 2:
        if (st->vol_pct >= 0) snprintf(b, sizeof(b), "%s%d%%", st->vol_muted ? "muted " : "", st->vol_pct); else snprintf(b, sizeof(b), "no mixer");
        pop_row(st, "Volume", b, "");
        pop_row(st, "Volume up", "+5%", "+amixer -q sset Master 5%+");
        pop_row(st, "Volume down", "-5%", "+amixer -q sset Master 5%-");
        pop_row(st, "Mute / unmute", "", "+amixer -q sset Master toggle");
        break;
    case 3:
        if (st->bat_pct >= 0) snprintf(b, sizeof(b), "%d%%", st->bat_pct); else snprintf(b, sizeof(b), "AC / host");
        pop_row(st, "Charge", b, "");
        pop_row(st, "State", st->bat_chg ? "Charging" : "Discharging", "");
        if (st->temp_c > 0) { snprintf(b, sizeof(b), "%d\xC2\xB0""C", st->temp_c); pop_row(st, "Temperature", b, ""); }
        break;
    case 4:
        pop_row(st, "No new notifications", "", "");
        break;
    case 5:
        pop_row(st, "Lock", "", "loginctl lock-session || xdg-screensaver lock");
        pop_row(st, "Sleep", "", "systemctl suspend");
        pop_row(st, "Log out", "", "@quit");
        pop_row(st, "Restart", "", "systemctl reboot");
        pop_row(st, "Shut down", "", "systemctl poweroff");
        break;
    }
}

static void render_popover(ShellState *st) {
    SurfaceWin *s = &st->pop;
    if (!s->pixels || !st->pop_kind) return;
    const DatumPalette *p = st->pal;
    int32_t rule = datum_dp_px(DATUM_RULE_STROKE_DP, st->density);
    int32_t pad = datum_dp_px(12, st->density);
    int32_t hdr = datum_dp_px(34, st->density), row = datum_dp_px(30, st->density);
    int32_t t0b = st->f_t0->ascent - st->f_t0->descent;
    fb_fill(s, p->plate);
    fb_rect_outline(s, 0, 0, s->w, s->h, p->rule_active);
    fb_text(s, st->f_t1, pad, (hdr + st->f_t1->ascent - st->f_t1->descent) / 2, pop_title(st->pop_kind), p->ink, s->w - pad * 2);
    fb_rect(s, 0, hdr - rule, s->w, rule, p->rule);
    for (int i = 0; i < st->pop_nrows; i++) {
        int32_t y = hdr + i * row;
        const PopRow *r = &st->pop_rows[i];
        int32_t ty = y + (row + t0b) / 2;
        fb_text(s, st->f_t0, pad, ty, r->left, p->ink, s->w / 2);
        if (r->right[0]) {
            int32_t tw = datum_font_measure_utf8(st->f_t0, r->right);
            fb_text(s, st->f_t0, s->w - pad - tw, ty, r->right, p->ink_secondary, tw + 4);
        }
        fb_rect(s, pad, y + row - rule, s->w - pad * 2, rule, p->rule);
    }
    x_put_image_chunked(&st->x, s->wid, s->pixels, s->w, s->h);
    s->dirty = false;
}

static void open_popover(ShellState *st, int kind, int32_t anchor_right) {
    if (st->pop_kind == kind) { close_popover(st); return; }
    if (st->sheet_open) toggle_sheet(st, false);
    close_settings(st);
    close_overview(st);
    close_nc(st);
    if (kind == 2 || kind == 3 || kind == 1) refresh_stats(st);
    st->pop_kind = kind;
    build_popover_rows(st);
    int32_t w = datum_dp_px(260, st->density);
    int32_t h = datum_dp_px(34, st->density) + st->pop_nrows * datum_dp_px(30, st->density) + datum_dp_px(2, st->density);
    int32_t x = anchor_right - w;
    if (x + w > st->x.scr_w) x = st->x.scr_w - w;
    if (x < 0) x = 0;
    surf_resize(st, &st->pop, x, st->panel_h, w, h);
    x_map_window(&st->x, st->pop.wid);
    scrim_sync(st);
    raise_overlays(st);
    render_popover(st);
    st->panel.dirty = true;
}

static void apply_theme(ShellState *st) {
    st->pal = datum_palette(st->is_paper);
    uint32_t v = st->pal->ground;
    x_change_attrs(&st->x, st->x.root, X_CW_BACK_PIXEL, &v, 1);
    x_clear_window(&st->x, st->x.root);
    uint32_t pl = st->pal->plate;
    SurfaceWin *all[] = { &st->panel, &st->dock, &st->sheet, &st->pop, &st->setw, &st->ov, &st->ncw, &st->toast };
    for (size_t i = 0; i < sizeof(all) / sizeof(all[0]); i++) { x_change_attrs(&st->x, all[i]->wid, X_CW_BACK_PIXEL, &pl, 1); all[i]->dirty = true; }
    for (int i = 0; i < st->win_count; i++) if (st->wins[i].frame_wid) x_change_attrs(&st->x, st->wins[i].frame_wid, X_CW_BACK_PIXEL, &pl, 1);
    mark_all_titles_dirty(st);
}

static int32_t compute_sheet_w(const ShellState *st) {
    int32_t scr_dp_w = (int32_t)((float)st->x.scr_w / st->density);
    if (scr_dp_w < DATUM_COMPACT_BREAKPOINT_DP) return st->x.scr_w;
    int32_t w = (st->x.scr_w * 2) / 3;
    int32_t mn = datum_dp_px(DATUM_SHEET_MIN_W_DP, st->density);
    return w < mn ? mn : w;
}

static void apply_density(ShellState *st, float d) {
    st->density = d;
    st->panel_h = datum_dp_px(st->is_tv ? DATUM_RAIL_H_TV_DP : 34, d);
    st->dock_h = datum_dp_px(st->is_tv ? DATUM_DOCK_H_TV_DP : DATUM_DOCK_H_PHONE_DP, d);
    st->title_h = datum_dp_px(st->is_tv ? DATUM_TITLEBAR_H_TV_DP : 28, d);
    st->frame_border = datum_dp_px(4, d);
    st->sheet_base_w = compute_sheet_w(st);
    surf_resize(st, &st->panel, 0, 0, st->x.scr_w, st->panel_h);
    st->dock.x = -1;
    layout_dock_window(st);
    if (st->sheet_open) resize_sheet_window(st);
    for (int i = 0; i < st->win_count; i++) {
        ClientWin *cw = &st->wins[i];
        if (cw->frame_wid && !cw->maximized) set_client_frame_geometry(st, cw, cw->x, cw->y, cw->w, cw->h);
    }
    mark_all_titles_dirty(st);
    st->panel.dirty = true;
}

/* ---- Settings sheet (right-welded 1/3) with unified semantic search ---- */
#define SET_ROWS 6

static const char *const k_syn[][14] = {
    { "wifi", "wi-fi", "internet", "network", "wireless", "connection", "ethernet", "online", "offline", NULL },
    { "sound", "volume", "audio", "speaker", "music", "mute", "loud", "quiet", "headphones", NULL },
    { "dark", "light", "theme", "appearance", "color", "colour", "night", "paper", "graphite", "mode", "look", NULL },
    { "alerts", "alert", "notification", "notifications", "notify", "dnd", "disturb", "silence", "silent", "banner", "popup", "toast", NULL },
    { "power", "battery", "shutdown", "sleep", "suspend", "energy", "charge", "restart", "reboot", "logout", "lock", NULL },
    { "display", "scale", "resolution", "dpi", "zoom", "size", "screen", "monitor", "bigger", "smaller", "density", NULL },
    { "keyboard", "shortcut", "shortcuts", "keys", "typing", "layout", "input", NULL },
    { "mouse", "touchpad", "pointer", "cursor", "trackpad", "click", NULL },
    { "bluetooth", "pair", "pairing", "headset", NULL },
    { "dock", "taskbar", "panel", "launcher", "autohide", "hide", "bar", NULL },
    { "apps", "applications", "grid", "tiles", "columns", "icons", "default", NULL },
    { "printer", "print", "printing", "scanner", NULL },
    { "user", "account", "password", "login", "users", NULL },
    { "language", "locale", "region", "time", "date", "clock", "timezone", NULL },
};
#define N_SYN ((int)(sizeof(k_syn) / sizeof(k_syn[0])))

static const struct { const char *title; const char *kw; const char *sub; } k_builtin[] = {
    { "Theme", "dark light mode appearance color paper graphite night", "Datum Graphite / Drafting Paper" },
    { "Scale", "display zoom size density dpi resolution bigger smaller", "Interface scale" },
    { "Dock", "taskbar launcher autohide hide panel overlap", "Auto-hide behaviour" },
    { "Status tray", "temperature battery clock indicators spine", "Top spine indicators" },
    { "Grid & tiles", "apps columns layout icons launcher", "App drawer columns" },
    { "Notifications", "alerts do not disturb dnd silence mute banner popup toast firefox", "Notification centre" },
    { "Network", "wifi wi-fi internet wireless connection ethernet", "Network status" },
    { "Sound", "volume audio speaker mute music", "Volume and mute" },
    { "Battery & temperature", "power charge energy thermal", "Battery status" },
    { "Session & power", "shutdown restart reboot sleep suspend lock logout", "Lock, sleep, restart" },
};
#define N_BUILTIN ((int)(sizeof(k_builtin) / sizeof(k_builtin[0])))

static int tok_score(const char *title, const char *text, const char *tok) {
    int sc = 0;
    if (strcasestr(title, tok)) sc += 6;
    if (strcasestr(text, tok)) sc += 3;
    for (int g = 0; g < N_SYN; g++) {
        bool in = false;
        for (int k = 0; k < 14 && k_syn[g][k]; k++) if (strcasecmp(k_syn[g][k], tok) == 0 || (strlen(tok) >= 3 && strcasestr(k_syn[g][k], tok) == k_syn[g][k])) { in = true; break; }
        if (!in) continue;
        for (int k = 0; k < 14 && k_syn[g][k]; k++) {
            if (strcasestr(title, k_syn[g][k])) sc += 4;
            else if (strcasestr(text, k_syn[g][k])) sc += 1;
        }
    }
    return sc;
}

static bool app_is_settings(const AppEntry *a) {
    return strcasestr(a->category, "Settings") || strcasestr(a->category, "DesktopSettings") ||
           strcasestr(a->name, "Settings") || strcasestr(a->name, "Preferences") || strcasestr(a->name, "Configuration") ||
           strcasestr(a->exec, "settings") || strcasestr(a->exec, "nm-connection") || strcasestr(a->exec, "pavucontrol");
}

static void settings_search(ShellState *st) {
    st->sres_n = 0;
    if (st->sq_len == 0) return;
    char toks[6][32]; int nt = 0;
    char q[64]; snprintf(q, sizeof(q), "%s", st->sq);
    for (char *t = strtok(q, " "); t && nt < 6; t = strtok(NULL, " ")) snprintf(toks[nt++], sizeof(toks[0]), "%s", t);
    for (int pass = 0; pass < 2; pass++) {
        int lim = pass == 0 ? N_BUILTIN : st->app_count;
        for (int i = 0; i < lim; i++) {
            const char *title, *text; char buf[400];
            if (pass == 0) { title = k_builtin[i].title; snprintf(buf, sizeof(buf), "%s %s", k_builtin[i].kw, k_builtin[i].sub); }
            else {
                const AppEntry *a = &st->apps[i];
                if (!app_is_settings(a)) continue;
                title = a->name; snprintf(buf, sizeof(buf), "%s %s %s", a->comment, a->keywords, a->category);
            }
            text = buf;
            int sc = 0;
            for (int t = 0; t < nt; t++) sc += tok_score(title, text, toks[t]);
            if (sc <= 0) continue;
            if (pass == 1) sc -= 1; /* prefer built-in EntropicUI controls on ties */
            SRes r; memset(&r, 0, sizeof(r));
            snprintf(r.title, sizeof(r.title), "%s", title);
            snprintf(r.sub, sizeof(r.sub), "%s", pass == 0 ? k_builtin[i].sub : (st->apps[i].comment[0] ? st->apps[i].comment : "System settings"));
            r.kind = pass; r.arg = i; r.score = sc;
            int pos;
            if (st->sres_n < MAX_SRES) pos = st->sres_n++;
            else if (sc > st->sres[MAX_SRES - 1].score) pos = MAX_SRES - 1;
            else continue;
            st->sres[pos] = r;
            while (pos > 0 && st->sres[pos - 1].score < st->sres[pos].score) { SRes tmp = st->sres[pos - 1]; st->sres[pos - 1] = st->sres[pos]; st->sres[pos] = tmp; pos--; }
        }
    }
}

static void toggle_nc(ShellState *st);

static void set_row_text(const ShellState *st, int i, char *label, size_t ln, char *val, size_t vn) {
    switch (i) {
    case 0: snprintf(label, ln, "Theme"); snprintf(val, vn, "%s", st->is_paper ? "Drafting Paper" : "Datum Graphite"); break;
    case 1: snprintf(label, ln, "Scale"); snprintf(val, vn, "%.2fx", (double)st->density); break;
    case 2: snprintf(label, ln, "Dock"); snprintf(val, vn, "%s", st->dock_autohide ? "Auto-hide on overlap" : "Always visible"); break;
    case 3: snprintf(label, ln, "Status tray"); snprintf(val, vn, "Temperature %s", st->show_temp ? "on" : "off"); break;
    case 4: snprintf(label, ln, "Grid & tiles"); if (st->cols_pref) snprintf(val, vn, "%d columns", st->cols_pref); else snprintf(val, vn, "Auto"); break;
    default: snprintf(label, ln, "Notifications"); snprintf(val, vn, "%s", st->dnd ? "Do not disturb" : "On"); break;
    }
}

static void set_metrics(const ShellState *st, int32_t *hdr, int32_t *well_y, int32_t *well_h, int32_t *rows_y, int32_t *row) {
    *hdr = datum_dp_px(60, st->density);
    *well_y = *hdr + datum_dp_px(10, st->density);
    *well_h = datum_dp_px(32, st->density);
    *rows_y = *well_y + *well_h + datum_dp_px(10, st->density);
    *row = datum_dp_px(44, st->density);
}

static void render_settings(ShellState *st) {
    SurfaceWin *s = &st->setw;
    if (!s->pixels || !st->set_open) return;
    const DatumPalette *p = st->pal;
    int32_t rule = datum_dp_px(DATUM_RULE_STROKE_DP, st->density);
    int32_t pad = datum_dp_px(16, st->density);
    int32_t hdr, wy, wh, ry, row; set_metrics(st, &hdr, &wy, &wh, &ry, &row);
    int32_t t0b = st->f_t0->ascent - st->f_t0->descent;
    int32_t gsz = datum_dp_px(14, st->density);
    fb_fill(s, p->plate);
    fb_rect(s, 0, 0, rule, s->h, p->rule_active);
    fb_text(s, st->f_t1, pad, hdr / 2 - datum_dp_px(2, st->density), "EntropicUI", p->ink, s->w - pad * 4);
    char sub[96];
    snprintf(sub, sizeof(sub), "Linux \xC2\xB7 %.1f:1 \xC2\xB7 %s", (double)st->x.scr_w / (double)st->x.scr_h, st->is_paper ? "Drafting Paper" : "Datum Graphite");
    fb_text(s, st->f_t0, pad, hdr - datum_dp_px(12, st->density), sub, p->ink_secondary, s->w - pad * 2);
    fb_icon_close(s, s->w - datum_dp_px(24, st->density), hdr / 2, datum_dp_px(10, st->density), p->ink_secondary);
    fb_rect(s, 0, hdr - rule, s->w, rule, p->rule);

    /* Search well with vector magnifier */
    fb_rect(s, pad, wy, s->w - pad * 2, wh, p->well);
    fb_rect_outline(s, pad, wy, s->w - pad * 2, wh, st->sq_len ? p->signal : p->rule);
    fb_glyph(s, pad + datum_dp_px(14, st->density), wy + wh / 2, gsz, G_SEARCH, p->ink_secondary, 0);
    char shown[80];
    if (st->sq_len) snprintf(shown, sizeof(shown), "%s_", st->sq); else snprintf(shown, sizeof(shown), "Search settings...");
    fb_text(s, st->f_t1, pad + datum_dp_px(30, st->density), wy + (wh + st->f_t1->ascent - st->f_t1->descent) / 2,
            shown, st->sq_len ? p->ink : p->ink_secondary, s->w - pad * 2 - 40);

    int n = st->sq_len ? st->sres_n : SET_ROWS;
    if (st->sq_len && n == 0) fb_text(s, st->f_t0, pad, ry + row / 2 + t0b / 2, "No matching settings", p->ink_muted, s->w - pad * 2);
    for (int i = 0; i < n; i++) {
        int32_t y = ry + i * row;
        if (y + row > s->h) break;
        char l[80], v[96];
        if (st->sq_len) {
            snprintf(l, sizeof(l), "%s", st->sres[i].title);
            snprintf(v, sizeof(v), "%s", st->sres[i].kind ? "System" : "EntropicUI");
        } else set_row_text(st, i, l, sizeof(l), v, sizeof(v));
        int32_t ty = y + (row + t0b) / 2;
        int32_t chev = datum_dp_px(16, st->density);
        int32_t vw = datum_font_measure_utf8(st->f_t0, v);
        fb_text(s, st->f_t0, pad, ty, l, p->ink, s->w - pad * 2 - vw - chev - 8);
        fb_text(s, st->f_t0, s->w - pad - chev - vw, ty, v, p->ink_secondary, vw + 4);
        fb_glyph(s, s->w - pad - chev / 2 + 2, y + row / 2, chev, G_CHEV, p->ink_muted, 0);
        fb_rect(s, 0, y + row - rule, s->w, rule, p->rule);
    }
    x_put_image_chunked(&st->x, s->wid, s->pixels, s->w, s->h);
    s->dirty = false;
}

static void toggle_settings(ShellState *st) {
    if (st->set_open) { close_settings(st); return; }
    if (st->sheet_open) toggle_sheet(st, false);
    close_popover(st);
    close_overview(st);
    close_nc(st);
    int32_t w = st->x.scr_w / 3;
    int32_t mn = datum_dp_px(320, st->density);
    if (w < mn) w = mn;
    if (w > st->x.scr_w) w = st->x.scr_w;
    st->set_open = true;
    st->sq[0] = 0; st->sq_len = 0; st->sres_n = 0;
    surf_resize(st, &st->setw, st->x.scr_w - w, st->panel_h, w, st->x.scr_h - st->panel_h - st->dock_h);
    x_map_window(&st->x, st->setw.wid);
    scrim_sync(st);
    raise_overlays(st);
    x_set_input_focus(&st->x, st->setw.wid);
    render_settings(st);
    slide_in(st, &st->setw, +1);
    st->panel.dirty = true;
}

static void settings_run_builtin(ShellState *st, int i) {
    switch (i) {
    case 0: st->is_paper = !st->is_paper; apply_theme(st); break;
    case 1: {
        float max_d = (st->x.scr_h <= 1200) ? 1.25f : ((st->x.scr_h <= 1600) ? 1.5f : 2.0f);
        float next = st->density + 0.25f;
        if (next > max_d + 0.001f) next = 1.0f;
        apply_density(st, next);
        if (st->set_open) {
            int32_t w = st->x.scr_w / 3; int32_t mn = datum_dp_px(320, st->density);
            if (w < mn) w = mn;
            surf_resize(st, &st->setw, st->x.scr_w - w, st->panel_h, w, st->x.scr_h - st->panel_h - st->dock_h);
        }
        break; }
    case 2: st->dock_autohide = !st->dock_autohide; update_dock_visibility(st); break;
    case 3: st->show_temp = !st->show_temp; st->panel.dirty = true; break;
    case 4: { int c = st->cols_pref; c = (c == 0) ? 3 : (c >= 6 ? 0 : c + 1); st->cols_pref = c; st->sheet.dirty = true; break; }
    case 5: close_settings(st); toggle_nc(st); return;
    case 6: close_settings(st); open_popover(st, 1, st->x.scr_w - datum_dp_px(150, st->density)); return;
    case 7: close_settings(st); open_popover(st, 2, st->x.scr_w - datum_dp_px(110, st->density)); return;
    case 8: close_settings(st); open_popover(st, 3, st->x.scr_w - datum_dp_px(70, st->density)); return;
    default: close_settings(st); open_popover(st, 5, st->x.scr_w); return;
    }
    st->setw.dirty = true;
    st->panel.dirty = true;
    save_config(st);
}

static void settings_run_result(ShellState *st, int i) {
    if (i < 0 || i >= st->sres_n) return;
    SRes r = st->sres[i];
    if (r.kind == 0) settings_run_builtin(st, r.arg);
    else { close_settings(st); launch_app_noted(st, r.arg); }
}

static void settings_click(ShellState *st, int32_t ex, int32_t ey) {
    int32_t hdr, wy, wh, ry, row; set_metrics(st, &hdr, &wy, &wh, &ry, &row);
    if (ey < hdr) { if (ex >= st->setw.w - datum_dp_px(48, st->density)) close_settings(st); return; }
    if (ey < ry) return;
    int i = (ey - ry) / row;
    if (st->sq_len) { settings_run_result(st, i); return; }
    if (i < 0 || i >= SET_ROWS) return;
    settings_run_builtin(st, i);
}

/* ---- Workspaces & Multitasking view ---- */
static void reconcile_workspaces(ShellState *st) {
    for (;;) {
        int hi = 0;
        for (int i = 0; i < st->win_count; i++) if (st->wins[i].frame_wid && st->wins[i].ws > hi) hi = st->wins[i].ws;
        int lim = hi > st->cur_ws ? hi : st->cur_ws;
        int hole = 0;
        for (int w = 1; w < lim; w++) {
            bool used = (w == st->cur_ws);
            for (int i = 0; i < st->win_count && !used; i++) if (st->wins[i].frame_wid && st->wins[i].ws == w) used = true;
            if (!used) { hole = w; break; }
        }
        if (!hole) { st->ws_count = lim + 1; break; }
        for (int i = 0; i < st->win_count; i++) if (st->wins[i].ws > hole) st->wins[i].ws--;
        if (st->cur_ws > hole) st->cur_ws--;
    }
    if (st->ws_count > MAX_WS) st->ws_count = MAX_WS;
    if (st->ws_count < 1) st->ws_count = 1;
}

static void switch_ws(ShellState *st, int n) {
    if (n < 1 || n > st->ws_count || n > MAX_WS) return;
    st->cur_ws = n;
    for (int i = 0; i < st->win_count; i++) {
        ClientWin *cw = &st->wins[i];
        if (!cw->frame_wid) continue;
        if (cw->ws == n && !cw->minimized && cw->mapped) x_map_window(&st->x, cw->frame_wid);
        else x_unmap_window(&st->x, cw->frame_wid);
    }
    st->focused_wid = 0;
    layout_dock_window(st);
    mark_all_titles_dirty(st);
    st->panel.dirty = true;
    st->ov.dirty = true;
}

static void render_overview(ShellState *st) {
    SurfaceWin *s = &st->ov;
    if (!s->pixels || !st->ov_open) return;
    const DatumPalette *p = st->pal;
    int32_t rule = datum_dp_px(DATUM_RULE_STROKE_DP, st->density);
    int32_t pad = datum_dp_px(24, st->density), head = datum_dp_px(34, st->density);
    int32_t card_h = datum_dp_px(40, st->density), gap = datum_dp_px(8, st->density);
    int32_t t0b = st->f_t0->ascent - st->f_t0->descent;
    fb_fill(s, p->ground);
    st->ov_n = 0;
    int32_t colw = (s->w - pad * 2) / st->ws_count;
    for (int w = 1; w <= st->ws_count; w++) {
        int32_t cx = pad + (w - 1) * colw, cw = colw - gap;
        fb_rect(s, cx, pad, cw, s->h - pad * 2 - datum_dp_px(24, st->density), p->plate);
        fb_rect_outline(s, cx, pad, cw, s->h - pad * 2 - datum_dp_px(24, st->density), w == st->cur_ws ? p->signal : p->rule);
        char hl[40]; snprintf(hl, sizeof(hl), "Workspace %d", w);
        fb_text(s, st->f_t1, cx + gap * 2, pad + (head + st->f_t1->ascent - st->f_t1->descent) / 2, hl, p->ink, cw);
        fb_rect(s, cx, pad + head - rule, cw, rule, w == st->cur_ws ? p->signal : p->rule);
        if (st->ov_n < MAX_OV_RECTS) st->ov_rects[st->ov_n++] = (OvRect){ cx, pad, cw, head, w, 0 };
        int32_t y = pad + head + gap;
        int count = 0;
        for (int i = 0; i < st->win_count; i++) {
            ClientWin *c = &st->wins[i];
            if (!c->frame_wid || c->ws != w) continue;
            count++;
            if (y + card_h > s->h - pad * 2) break;
            fb_rect(s, cx + gap, y, cw - gap * 2, card_h, p->well);
            fb_rect_outline(s, cx + gap, y, cw - gap * 2, card_h, c->wid == st->focused_wid ? p->signal : p->rule_active);
            fb_text(s, st->f_t0, cx + gap * 2, y + (card_h + t0b) / 2, c->title[0] ? c->title : "Window", p->ink, cw - gap * 4);
            if (st->ov_n < MAX_OV_RECTS) st->ov_rects[st->ov_n++] = (OvRect){ cx + gap, y, cw - gap * 2, card_h, w, c->wid };
            y += card_h + gap;
        }
        if (!count) fb_text(s, st->f_t0, cx + gap * 2, pad + head + gap + t0b + gap, "Empty", p->ink_muted, cw);
    }
    fb_text(s, st->f_t0, pad, s->h - datum_dp_px(10, st->density),
            "Super+Down overview  /  Ctrl+Alt+Left/Right workspaces  /  Super+Left/Right/Up snap  /  Super+Shift+Left/Up/Right thirds  /  right-click card: move",
            p->ink_muted, s->w - pad * 2);
    x_put_image_chunked(&st->x, s->wid, s->pixels, s->w, s->h);
    s->dirty = false;
}

static void toggle_overview(ShellState *st) {
    if (st->ov_open) { close_overview(st); return; }
    if (st->sheet_open) toggle_sheet(st, false);
    close_popover(st);
    close_settings(st);
    close_nc(st);
    reconcile_workspaces(st);
    st->ov_open = true;
    surf_resize(st, &st->ov, 0, st->panel_h, st->x.scr_w, st->x.scr_h - st->panel_h);
    x_map_window(&st->x, st->ov.wid);
    raise_overlays(st);
    x_set_input_focus(&st->x, st->ov.wid);
    render_overview(st);
    st->panel.dirty = true;
}

static ClientWin *find_win(ShellState *st, uint32_t wid);

static void ov_click(ShellState *st, int32_t ex, int32_t ey, uint8_t btn) {
    for (int i = 0; i < st->ov_n; i++) {
        const OvRect *r = &st->ov_rects[i];
        if (ex < r->x || ex >= r->x + r->w || ey < r->y || ey >= r->y + r->h) continue;
        if (btn == 3 && r->wid) {
            ClientWin *cw = find_win(st, r->wid);
            if (cw && cw->ws < MAX_WS) { cw->ws++; reconcile_workspaces(st); switch_ws(st, st->cur_ws); render_overview(st); }
            return;
        }
        close_overview(st);
        switch_ws(st, r->ws);
        if (r->wid) {
            ClientWin *cw = find_win(st, r->wid);
            if (cw && cw->frame_wid) {
                cw->minimized = false;
                x_map_window(&st->x, cw->frame_wid);
                x_raise_window(&st->x, cw->frame_wid);
                x_set_input_focus(&st->x, cw->wid);
                st->focused_wid = cw->wid;
                mark_all_titles_dirty(st);
            }
        }
        return;
    }
    close_overview(st);
}

/* ---- Notification centre (right-welded) + toast banner ---- */
static const char *const k_known_apps[] = { "Firefox", "Thunderbird", "Chromium", "Brave", "Telegram", "Discord", "System" };

static int nc_app_list(const ShellState *st, char names[][48], int cap) {
    int n = 0;
    for (size_t i = 0; i < sizeof(k_known_apps) / sizeof(k_known_apps[0]) && n < cap; i++) snprintf(names[n++], 48, "%s", k_known_apps[i]);
    for (int i = 0; i < st->rule_n && n < cap; i++) {
        bool dup = false; for (int k = 0; k < n; k++) if (!strcasecmp(names[k], st->rules[i].app)) dup = true;
        if (!dup) snprintf(names[n++], 48, "%s", st->rules[i].app);
    }
    for (int i = 0; i < st->note_n && n < cap; i++) {
        bool dup = false; for (int k = 0; k < n; k++) if (!strcasecmp(names[k], st->notes[i].app)) dup = true;
        if (!dup) snprintf(names[n++], 48, "%s", st->notes[i].app);
    }
    return n;
}

typedef struct { int32_t hdr, tab_y, tab_h, ctl_y, ctl_h, list_y, item_h, pad; } NcL;
static void nc_layout(const ShellState *st, NcL *L) {
    float d = st->density;
    L->pad = datum_dp_px(14, d); L->hdr = datum_dp_px(48, d);
    L->tab_y = L->hdr + datum_dp_px(8, d); L->tab_h = datum_dp_px(26, d);
    L->ctl_y = L->tab_y + L->tab_h + datum_dp_px(8, d); L->ctl_h = datum_dp_px(28, d);
    L->list_y = L->ctl_y + L->ctl_h + datum_dp_px(10, d);
    L->item_h = datum_dp_px(st->nc_tab == 0 ? 66 : 44, d);
}

static void nc_chip(ShellState *st, int32_t x, int32_t y, int32_t w, int32_t h, bool act, GlyphKind g, const char *lbl) {
    SurfaceWin *s = &st->ncw; const DatumPalette *p = st->pal;
    int32_t t0b = st->f_t0->ascent - st->f_t0->descent;
    if (act) fb_rect_blend(s, x, y, w, h, p->signal_wash);
    fb_rect_outline(s, x, y, w, h, act ? p->signal : p->rule);
    int32_t tx = x + datum_dp_px(8, st->density);
    if (g) { fb_glyph(s, tx + datum_dp_px(6, st->density), y + h / 2, datum_dp_px(12, st->density), g, act ? p->ink : p->ink_secondary, 0); tx += datum_dp_px(18, st->density); }
    fb_text(s, st->f_t0, tx, y + (h + t0b) / 2, lbl, act ? p->ink : p->ink_secondary, w);
}

static int32_t nc_chip_w(const ShellState *st, const char *lbl, bool glyph) {
    return datum_font_measure_utf8(st->f_t0, lbl) + datum_dp_px(16, st->density) + (glyph ? datum_dp_px(18, st->density) : 0);
}

static void render_nc(ShellState *st) {
    SurfaceWin *s = &st->ncw;
    if (!s->pixels || !st->nc_open) return;
    const DatumPalette *p = st->pal;
    int32_t rule = datum_dp_px(DATUM_RULE_STROKE_DP, st->density);
    NcL L; nc_layout(st, &L);
    int32_t t0b = st->f_t0->ascent - st->f_t0->descent;
    int32_t pad = L.pad;
    fb_fill(s, p->plate);
    fb_rect(s, 0, 0, rule, s->h, p->rule_active);
    fb_glyph(s, pad + datum_dp_px(8, st->density), L.hdr / 2, datum_dp_px(16, st->density), G_BELL, p->ink, st->dnd);
    fb_text(s, st->f_t1, pad + datum_dp_px(26, st->density), (L.hdr + st->f_t1->ascent - st->f_t1->descent) / 2, "Notifications", p->ink, s->w - pad * 4);
    fb_icon_close(s, s->w - datum_dp_px(24, st->density), L.hdr / 2, datum_dp_px(10, st->density), p->ink_secondary);
    fb_rect(s, 0, L.hdr - rule, s->w, rule, p->rule);

    int32_t x = pad;
    int32_t w0 = nc_chip_w(st, "Inbox", false), w1 = nc_chip_w(st, "Apps", false);
    nc_chip(st, x, L.tab_y, w0, L.tab_h, st->nc_tab == 0, 0, "Inbox"); x += w0 + datum_dp_px(6, st->density);
    nc_chip(st, x, L.tab_y, w1, L.tab_h, st->nc_tab == 1, 0, "Apps");

    if (st->nc_tab == 0) {
        int32_t cw0 = nc_chip_w(st, "Clear all", true), cw1 = nc_chip_w(st, "Do not disturb", true);
        nc_chip(st, pad, L.ctl_y, cw0, L.ctl_h, false, G_TRASH, "Clear all");
        nc_chip(st, pad + cw0 + datum_dp_px(6, st->density), L.ctl_y, cw1, L.ctl_h, st->dnd, G_MOON, "Do not disturb");
        if (st->note_n == 0) fb_text(s, st->f_t0, pad, L.list_y + L.item_h / 2, "No notifications", p->ink_muted, s->w - pad * 2);
        for (int k = 0; k < st->note_n; k++) {
            int idx = st->note_n - 1 - k - st->nc_scroll;
            if (idx < 0) break;
            int32_t y = L.list_y + k * L.item_h;
            if (y + L.item_h > s->h) break;
            const Notif *n = &st->notes[idx];
            char top[120], tm[16]; struct tm t; localtime_r(&n->when, &t); strftime(tm, sizeof(tm), "%H:%M", &t);
            snprintf(top, sizeof(top), "%s \xC2\xB7 %s", n->app, rule_label(rule_mode(st, n->app)));
            int32_t tmw = datum_font_measure_utf8(st->f_t0, tm);
            int32_t xr = s->w - pad - datum_dp_px(14, st->density);
            fb_text(s, st->f_t0, pad, y + datum_dp_px(16, st->density), top, p->ink_secondary, xr - tmw - pad * 2);
            fb_text(s, st->f_t0, xr - tmw - datum_dp_px(8, st->density), y + datum_dp_px(16, st->density), tm, p->ink_muted, tmw + 4);
            fb_icon_close(s, xr + datum_dp_px(2, st->density), y + datum_dp_px(11, st->density), datum_dp_px(8, st->density), p->ink_secondary);
            fb_text(s, st->f_t1, pad, y + datum_dp_px(36, st->density), n->summary, n->urgency == 2 ? p->stop : p->ink, s->w - pad * 2);
            fb_text(s, st->f_t0, pad, y + datum_dp_px(54, st->density), n->body, p->ink_secondary, s->w - pad * 2);
            fb_rect(s, 0, y + L.item_h - rule, s->w, rule, p->rule);
        }
    } else {
        fb_text(s, st->f_t0, pad, L.ctl_y + (L.ctl_h + t0b) / 2, "Alert for... (click to cycle; Blocked = permanently silenced)", p->ink_muted, s->w - pad * 2);
        char names[24][48]; int n = nc_app_list(st, names, 24);
        for (int i = 0; i < n; i++) {
            int32_t y = L.list_y + i * L.item_h;
            if (y + L.item_h > s->h) break;
            const char *lab = rule_label(rule_mode(st, names[i]));
            int32_t lw = datum_font_measure_utf8(st->f_t0, lab), chev = datum_dp_px(16, st->density);
            int32_t ty = y + (L.item_h + t0b) / 2;
            fb_text(s, st->f_t0, pad, ty, names[i], p->ink, s->w / 2);
            fb_text(s, st->f_t0, s->w - pad - chev - lw, ty, lab, rule_mode(st, names[i]) == 3 ? p->stop : p->ink_secondary, lw + 4);
            fb_glyph(s, s->w - pad - chev / 2 + 2, y + L.item_h / 2, chev, G_CHEV, p->ink_muted, 0);
            fb_rect(s, 0, y + L.item_h - rule, s->w, rule, p->rule);
        }
    }
    x_put_image_chunked(&st->x, s->wid, s->pixels, s->w, s->h);
    s->dirty = false;
}

static void close_nc(ShellState *st) {
    if (!st->nc_open) return;
    st->nc_open = false;
    x_unmap_window(&st->x, st->ncw.wid);
    scrim_sync(st);
    st->panel.dirty = true;
}

static void toggle_nc(ShellState *st) {
    if (st->nc_open) { close_nc(st); return; }
    if (st->sheet_open) toggle_sheet(st, false);
    close_popover(st); close_settings(st); close_overview(st);
    int32_t w = st->x.scr_w / 3, mn = datum_dp_px(340, st->density);
    if (w < mn) w = mn;
    if (w > st->x.scr_w) w = st->x.scr_w;
    st->nc_open = true; st->nc_tab = 0; st->nc_scroll = 0;
    for (int i = 0; i < st->note_n; i++) st->notes[i].read = true;
    surf_resize(st, &st->ncw, st->x.scr_w - w, st->panel_h, w, st->x.scr_h - st->panel_h - st->dock_h);
    x_map_window(&st->x, st->ncw.wid);
    scrim_sync(st);
    raise_overlays(st);
    render_nc(st);
    slide_in(st, &st->ncw, +1);
    st->panel.dirty = true;
}

static void nc_click(ShellState *st, int32_t ex, int32_t ey, uint8_t btn) {
    NcL L; nc_layout(st, &L);
    if (btn == 4 || btn == 5) {
        st->nc_scroll += (btn == 5) ? 1 : -1;
        if (st->nc_scroll < 0) st->nc_scroll = 0;
        if (st->nc_scroll > st->note_n - 1) st->nc_scroll = st->note_n > 0 ? st->note_n - 1 : 0;
        st->ncw.dirty = true;
        return;
    }
    int32_t pad = L.pad;
    if (ey < L.hdr) { if (ex >= st->ncw.w - datum_dp_px(48, st->density)) close_nc(st); return; }
    if (ey >= L.tab_y && ey < L.tab_y + L.tab_h) {
        int32_t w0 = nc_chip_w(st, "Inbox", false), w1 = nc_chip_w(st, "Apps", false);
        if (ex >= pad && ex < pad + w0) { st->nc_tab = 0; st->nc_scroll = 0; }
        else if (ex >= pad + w0 + datum_dp_px(6, st->density) && ex < pad + w0 + datum_dp_px(6, st->density) + w1) st->nc_tab = 1;
        st->ncw.dirty = true;
        return;
    }
    if (st->nc_tab == 0) {
        if (ey >= L.ctl_y && ey < L.ctl_y + L.ctl_h) {
            int32_t cw0 = nc_chip_w(st, "Clear all", true);
            if (ex >= pad && ex < pad + cw0) { st->note_n = 0; st->nc_scroll = 0; st->toast_idx = -1; }
            else if (ex >= pad + cw0 + datum_dp_px(6, st->density)) { st->dnd = !st->dnd; save_config(st); }
            st->ncw.dirty = true; st->panel.dirty = true;
            return;
        }
        if (ey >= L.list_y) {
            int k = (ey - L.list_y) / L.item_h;
            int idx = st->note_n - 1 - k - st->nc_scroll;
            if (idx < 0 || idx >= st->note_n) return;
            int32_t yin = (ey - L.list_y) % L.item_h;
            if (ex >= st->ncw.w - pad - datum_dp_px(22, st->density) && yin < datum_dp_px(24, st->density)) {
                memmove(&st->notes[idx], &st->notes[idx + 1], sizeof(Notif) * (size_t)(st->note_n - idx - 1));
                st->note_n--;
                notes_removed_at(st, idx, 1); /* D13 */
            } else if (yin < datum_dp_px(24, st->density)) {
                char app[48]; snprintf(app, sizeof(app), "%s", st->notes[idx].app);
                rule_set(st, app, (rule_mode(st, app) + 1) % 4);
                if (rule_mode(st, app) == 3) { /* permanently silenced: also purge existing */
                    for (int i = st->note_n - 1; i >= 0; i--) if (!strcasecmp(st->notes[i].app, app)) {
                        memmove(&st->notes[i], &st->notes[i + 1], sizeof(Notif) * (size_t)(st->note_n - i - 1));
                        st->note_n--;
                        notes_removed_at(st, i, 1); /* D13 */
                    }
                }
                save_config(st);
            } else if (st->notes[idx].android_pkg[0]) {
                emit_android_open_hook(st->notes[idx].android_pkg);
            }
            st->ncw.dirty = true; st->panel.dirty = true;
        }
    } else if (ey >= L.list_y) {
        char names[24][48]; int n = nc_app_list(st, names, 24);
        int i = (ey - L.list_y) / L.item_h;
        if (i >= 0 && i < n) { rule_set(st, names[i], (rule_mode(st, names[i]) + 1) % 4); save_config(st); st->ncw.dirty = true; }
    }
}

static void render_toast(ShellState *st) {
    SurfaceWin *s = &st->toast;
    if (!s->pixels || st->toast_idx < 0 || st->toast_idx >= st->note_n) return;
    const Notif *n = &st->notes[st->toast_idx];
    const DatumPalette *p = st->pal;
    int32_t rule = datum_dp_px(DATUM_RULE_STROKE_DP, st->density), pad = datum_dp_px(12, st->density);
    fb_fill(s, p->plate);
    fb_rect_outline(s, 0, 0, s->w, s->h, n->urgency == 2 ? p->stop : p->rule_active);
    fb_rect(s, 0, 0, datum_dp_px(DATUM_TICK_STROKE_DP, st->density), s->h, p->signal);
    fb_glyph(s, pad + datum_dp_px(6, st->density), datum_dp_px(16, st->density), datum_dp_px(12, st->density), G_BELL, p->ink_secondary, 0);
    fb_text(s, st->f_t0, pad + datum_dp_px(20, st->density), datum_dp_px(20, st->density), n->app, p->ink_secondary, s->w - pad * 2);
    fb_text(s, st->f_t1, pad, datum_dp_px(40, st->density), n->summary, p->ink, s->w - pad * 2);
    fb_text(s, st->f_t0, pad, datum_dp_px(58, st->density), n->body, p->ink_secondary, s->w - pad * 2);
    (void)rule;
    x_put_image_chunked(&st->x, s->wid, s->pixels, s->w, s->h);
    s->dirty = false;
}

static void toast_show(ShellState *st) {
    st->toast_pending = false;
    int32_t w = datum_dp_px(340, st->density), h = datum_dp_px(70, st->density);
    surf_resize(st, &st->toast, st->x.scr_w - w - datum_dp_px(8, st->density), st->panel_h + datum_dp_px(8, st->density), w, h);
    x_map_window(&st->x, st->toast.wid);
    x_raise_window(&st->x, st->toast.wid);
    render_toast(st);
    st->toast_until = now_ms() + 5000;
}

static void toast_hide(ShellState *st) {
    if (!st->toast_until) return;
    st->toast_until = 0;
    x_unmap_window(&st->x, st->toast.wid);
}

/* ---- Dock auto-hide ---- */
static void update_dock_visibility(ShellState *st) {
    if (!st->dock.wid) return;
    bool overlap = false;
    if (st->dock_autohide) {
        for (int i = 0; i < st->win_count && !overlap; i++) {
            const ClientWin *c = &st->wins[i];
            if (!c->frame_wid || !c->mapped || c->minimized || c->ws != st->cur_ws) continue;
            int32_t bottom = c->y + c->h + st->title_h + st->frame_border;
            if (bottom >= st->x.scr_h - st->dock_h - 1 && c->x < st->dock.x + st->dock.w && c->x + c->w + st->frame_border * 2 > st->dock.x) overlap = true;
        }
    }
    bool want = overlap && !st->dock_hover;
    if (want) {
        uint32_t v[4] = { (uint32_t)st->dock.x, (uint32_t)(st->x.scr_h - 2), (uint32_t)st->dock.w, 2u };
        x_configure_window(&st->x, st->edge_wid, X_CFG_X | X_CFG_Y | X_CFG_WIDTH | X_CFG_HEIGHT, v, 4);
    }
    if (want != st->dock_hidden) {
        st->dock_hidden = want;
        if (want) { x_unmap_window(&st->x, st->dock.wid); x_map_window(&st->x, st->edge_wid); x_raise_window(&st->x, st->edge_wid); }
        else { x_map_window(&st->x, st->dock.wid); x_raise_window(&st->x, st->dock.wid); x_unmap_window(&st->x, st->edge_wid); st->dock.dirty = true; }
    }
}

/* ---- Snapping (halves / thirds / maximize) ---- */
static void snap_window(ShellState *st, ClientWin *cw, int mode) {
    if (!cw || !cw->frame_wid) return;
    if (mode == 2) { toggle_client_maximize(st, cw); cw->snap = cw->maximized ? 3 : 0; update_dock_visibility(st); return; }
    int32_t b = st->frame_border, th = st->title_h;
    int32_t work_h = st->x.scr_h - st->panel_h - st->dock_h;
    int32_t W = st->x.scr_w;
    int32_t fx, fw;
    switch (mode) {
    case 0: fx = 0; fw = W / 2; break;
    case 1: fx = W / 2; fw = W - W / 2; break;
    case 3: fx = 0; fw = W / 3; break;
    case 4: fx = W / 3; fw = W / 3; break;
    default: fx = (W * 2) / 3; fw = W - (W * 2) / 3; break;
    }
    if (!cw->maximized && cw->snap == 0) { cw->saved_x = cw->x; cw->saved_y = cw->y; cw->saved_w = cw->w; cw->saved_h = cw->h; }
    cw->maximized = false;
    cw->snap = mode + 10;
    set_client_frame_geometry(st, cw, fx, st->panel_h, fw - b * 2, work_h - th - b);
    cw->title_dirty = true;
}

static void toggle_sheet(ShellState *st, bool open) {
    if (st->sheet_open == open) return;
    st->sheet_open = open;
    if (open) {
        close_popover(st);
        close_settings(st);
        close_overview(st);
        close_nc(st);
        st->search[0] = '\0';
        st->search_len = 0;
        st->cat = 0;
        st->app_scroll = 0;
        st->hover_app = -1;
        load_apps(st);
        resize_sheet_window(st);
        refilter_cat(st);
        x_map_window(&st->x, st->sheet.wid);
        scrim_sync(st);
        raise_overlays(st);
        x_set_input_focus(&st->x, st->sheet.wid);
        render_sheet(st);
        slide_in(st, &st->sheet, -1);
    } else {
        st->sheet_max = false;
        x_unmap_window(&st->x, st->sheet.wid);
        scrim_sync(st);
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
    if (wid == st->panel.wid || wid == st->dock.wid || wid == st->sheet.wid || wid == st->pop.wid ||
        wid == st->setw.wid || wid == st->ov.wid || wid == st->ncw.wid || wid == st->toast.wid || wid == st->scrim_wid || wid == st->edge_wid) return true;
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
    update_dock_visibility(st);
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
        cw->ws = st->cur_ws;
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
        /* R15 (audit F-39): M-34's has_delete query ran only in add_or_update_win —
         * but in the WM-owner flow (the primary mode) a new client window reaches
         * frame_client_window first (MAP_REQUEST), so the record was created here
         * with has_delete == false and the later MAP_NOTIFY found it already
         * existing, never re-querying. Every titlebar close on the main path fell
         * back to KillClient — killing the whole client process. Query here too. */
        cw->has_delete = x_query_wm_protocols_has(&st->x, wid, st->atom_wm_protocols, st->atom_wm_delete);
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
    cw->ws = st->cur_ws;
    cw->snap = 0;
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
        /* R14 (audit GX-10): does this client honor WM_DELETE_WINDOW? */
        cw->has_delete = x_query_wm_protocols_has(&st->x, wid, st->atom_wm_protocols, st->atom_wm_delete);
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

static int zone_at(const ShellState *st, int32_t ex) {
    for (int i = 0; i < st->zone_count; i++) if (ex >= st->zones[i].x && ex < st->zones[i].x + st->zones[i].w) return i;
    return -1;
}

static void zone_click(ShellState *st, const Zone *z) {
    switch (z->kind) {
    case Z_APPS: toggle_sheet(st, !st->sheet_open); break;
    case Z_OVERVIEW: toggle_overview(st); break;
    case Z_WS: close_overlays(st); switch_ws(st, z->arg); break;
    case Z_NET: open_popover(st, 1, z->x + z->w); break;
    case Z_SND: open_popover(st, 2, z->x + z->w); break;
    case Z_BAT: open_popover(st, 3, z->x + z->w); break;
    case Z_NOT: toggle_nc(st); break;
    case Z_PWR: open_popover(st, 5, z->x + z->w); break;
    case Z_SET: toggle_settings(st); break;
    }
}

static void dock_activate(ShellState *st, const DockSlot *ds) {
    if (ds->is_drawer) { toggle_sheet(st, !st->sheet_open); return; }
    close_overlays(st);
    if (ds->is_pin) { launch_app_noted(st, ds->app_idx); return; }
    ClientWin *cw = find_win(st, ds->wid);
    if (cw && cw->frame_wid != 0) {
        if (cw->ws != st->cur_ws) switch_ws(st, cw->ws);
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

static int dock_slot_at(const ShellState *st, int16_t ex, int16_t ey) {
    for (int i = 0; i < st->dock_count; i++) {
        const DockSlot *ds = &st->dock_slots[i];
        if (ex >= ds->x && ex <= ds->x + ds->w && ey >= ds->y && ey <= ds->y + ds->h) return i;
    }
    return -1;
}

static void handle_sheet_press(ShellState *st, int16_t ex, int16_t ey, uint8_t btn) {
    SheetL L; sheet_layout(st, &L);
    if (btn == 4 || btn == 5) {
        int total = (st->filtered_count + L.cols - 1) / L.cols;
        int maxs = total - L.vis_rows; if (maxs < 0) maxs = 0;
        st->app_scroll += (btn == 5) ? 1 : -1;
        if (st->app_scroll < 0) st->app_scroll = 0;
        if (st->app_scroll > maxs) st->app_scroll = maxs;
        st->sheet.dirty = true;
        return;
    }
    int32_t btn_w = L.hdr_h;
    if (ey < L.hdr_h) {
        if (ex >= st->sheet.w - btn_w) toggle_sheet(st, false);
        else if (ex >= st->sheet.w - btn_w * 2) { st->sheet_max = !st->sheet_max; resize_sheet_window(st); }
        else if (ex >= st->sheet.w - btn_w * 3) toggle_sheet(st, false);
        return;
    }
    if (ey >= L.foot_y) {
        int32_t fx[3], fw[3]; footer_rects(st, &L, fx, fw);
        if (ex >= fx[0] && ex < fx[0] + fw[0]) { toggle_sheet(st, false); toggle_settings(st); }
        else if (ex >= fx[1] && ex < fx[1] + fw[1]) { st->is_paper = !st->is_paper; apply_theme(st); save_config(st); }
        else if (ex >= fx[2]) { toggle_sheet(st, false); launch_cmd("systemctl suspend"); }
        return;
    }
    if (ey >= L.chip_y && ey < L.chip_y + L.chip_h) {
        int32_t bsz = L.chip_h, bx = st->sheet.w - L.pad - bsz * 2;
        if (ex >= bx) { st->list_mode = (ex >= bx + bsz); st->app_scroll = 0; st->sheet.dirty = true; save_config(st); return; }
        for (int i = 0; i < 7; i++) {
            int32_t w; int32_t x = chip_pos(st, &L, i, &w);
            if (ex >= x && ex < x + w) { st->cat = i; refilter_cat(st); return; }
        }
        return;
    }
    if (L.side_w > 0 && ex < L.side_w) {
        SideItem it[24]; int n = sidebar_items(st, &L, it, 24);
        int32_t row = datum_dp_px(26, st->density);
        for (int i = 0; i < n; i++) {
            if (ey < it[i].y || ey >= it[i].y + row || it[i].kind == 0) continue;
            if (it[i].kind == 1) {
                char nm[96]; snprintf(nm, sizeof(nm), "%s", st->pin_names[it[i].arg]);
                if (btn == 3) { pin_toggle(st, nm); return; }
                int ai = app_by_name(st, nm);
                toggle_sheet(st, false);
                launch_app_noted(st, ai);
            } else {
                toggle_sheet(st, false);
                launch_cmd(k_places[it[i].arg].cmd);
            }
            return;
        }
        return;
    }
    if (ey >= L.grid_y && ex >= L.grid_x && ex < L.grid_x + L.cell_w * L.cols) {
        int col = (ex - L.grid_x) / L.cell_w;
        int row = (ey - L.grid_y) / L.cell_h;
        if (row >= L.vis_rows) return;
        int idx = (row + st->app_scroll) * L.cols + col;
        if (idx >= 0 && idx < st->filtered_count) {
            int ai = st->filtered[idx];
            if (btn == 3) { pin_toggle(st, st->apps[ai].name); return; }
            st->app_press = ai; /* launch or pin-to-dock decided on release */
        }
    }
}

static void handle_button_press(ShellState *st, uint32_t wid, int16_t ex, int16_t ey, int16_t rx, int16_t ry, uint8_t btn) {
    if (wid == st->scrim_wid) { close_overlays(st); return; }
    if (wid == st->panel.wid) {
        int zi = zone_at(st, ex);
        if (zi >= 0) { Zone z = st->zones[zi]; zone_click(st, &z); }
        else if (st->pop_kind || st->set_open) close_overlays(st);
        return;
    }
    if (wid == st->ov.wid && st->ov_open) { ov_click(st, ex, ey, btn); return; }
    if (wid == st->pop.wid && st->pop_kind) {
        int32_t hdr = datum_dp_px(34, st->density), row = datum_dp_px(30, st->density);
        if (ey < hdr) return;
        int i = (ey - hdr) / row;
        if (i < 0 || i >= st->pop_nrows) return;
        char cmd[160]; snprintf(cmd, sizeof(cmd), "%s", st->pop_rows[i].cmd);
        if (!cmd[0]) return;
        if (cmd[0] == '+') {
            if (system(cmd + 1) != 0) { /* mixer may be absent */ }
            refresh_stats(st);
            build_popover_rows(st);
            st->pop.dirty = true;
            st->panel.dirty = true;
        } else if (strcmp(cmd, "@quit") == 0) { g_running = 0; }
        else { close_popover(st); launch_cmd(cmd); }
        return;
    }
    if (wid == st->setw.wid && st->set_open) { settings_click(st, ex, ey); return; }
    if (wid == st->ncw.wid && st->nc_open) { nc_click(st, ex, ey, btn); return; }
    if (wid == st->toast.wid) { toast_hide(st); toggle_nc(st); return; }
    if (wid == st->dock.wid) {
        int i = dock_slot_at(st, ex, ey);
        if (i < 0) return;
        const DockSlot *ds = &st->dock_slots[i];
        if (btn == 3) {
            if (ds->is_pin) pin_toggle(st, st->apps[ds->app_idx].name);
            return;
        }
        st->dock_press = i;
        return;
    }
    if (wid == st->sheet.wid && st->sheet_open) { handle_sheet_press(st, ex, ey, btn); return; }

    ClientWin *cw = find_win_by_frame(st, wid);
    if (cw) {
        if (st->sheet_open || st->pop_kind || st->set_open) close_overlays(st);
        x_raise_window(&st->x, cw->frame_wid);
        x_set_input_focus(&st->x, cw->wid);
        st->focused_wid = cw->wid;
        mark_all_titles_dirty(st);
        st->dock.dirty = true;

        int32_t fw = cw->w + st->frame_border * 2;
        int32_t fh = cw->h + st->title_h + st->frame_border;
        int32_t th = st->title_h;
        int32_t btn_w = th;
        int32_t g = st->frame_border * 2;
        int edges = 0;
        if (ex < g) edges |= 1;
        if (ex >= fw - g) edges |= 2;
        if (ey >= fh - g) edges |= 8;
        if (ey >= 0 && ey < st->frame_border) edges |= 4;
        bool in_btn = (ey >= 0 && ey < th && ex >= fw - btn_w * 3 && ex < fw - g);
        if (in_btn) {
            if (ex >= fw - btn_w) request_close_client(st, cw); /* R14 (audit GX-10) */
            else if (ex >= fw - btn_w * 2) toggle_client_maximize(st, cw);
            else {
                cw->minimized = true;
                x_unmap_window(&st->x, cw->frame_wid);
                if (st->focused_wid == cw->wid) st->focused_wid = 0;
                mark_all_titles_dirty(st);
                st->dock.dirty = true;
                update_dock_visibility(st);
            }
        } else if (edges && !cw->maximized) {
            st->rs_frame = cw->frame_wid; st->rs_edges = edges;
            st->rs_rx = rx; st->rs_ry = ry;
            st->rs_x = cw->x; st->rs_y = cw->y; st->rs_w = cw->w; st->rs_h = cw->h;
        } else if (ey >= 0 && ey < th && !cw->maximized) {
            st->drag_frame_wid = cw->frame_wid;
            st->drag_start_rx = rx; st->drag_start_ry = ry;
            st->drag_win_x = cw->x; st->drag_win_y = cw->y;
            if (cw->snap >= 10) {
                /* drag out of a snap restores the previous size */
                cw->snap = 0;
                set_client_frame_geometry(st, cw, rx - cw->saved_w / 2, cw->y, cw->saved_w, cw->saved_h);
                st->drag_win_x = cw->x; st->drag_win_y = cw->y;
            }
        }
        return;
    }
    if (st->sheet_open || st->pop_kind || st->set_open) close_overlays(st);
}

static void handle_button_release(ShellState *st, uint32_t wid, int16_t ex, int16_t ey, int16_t rx, int16_t ry) {
    if (wid == st->dock.wid && st->dock_press >= 0) {
        int from = st->dock_press;
        st->dock_press = -1;
        int to = dock_slot_at(st, ex, ey);
        if (to == from && to >= 0) { DockSlot ds = st->dock_slots[to]; dock_activate(st, &ds); }
        else if (to >= 0 && st->dock_slots[from].is_pin && st->dock_slots[to].is_pin) {
            int a = from - 1, b = to - 1;
            if (a >= 0 && b >= 0 && a < st->pin_n && b < st->pin_n) {
                char tmp[96]; snprintf(tmp, sizeof(tmp), "%s", st->pin_names[a]);
                if (a < b) for (int k = a; k < b; k++) memcpy(st->pin_names[k], st->pin_names[k + 1], sizeof(st->pin_names[0]));
                else for (int k = a; k > b; k--) memcpy(st->pin_names[k], st->pin_names[k - 1], sizeof(st->pin_names[0]));
                snprintf(st->pin_names[b], sizeof(st->pin_names[0]), "%s", tmp);
                save_config(st);
                layout_dock_window(st);
            }
        }
    }
    if (wid == st->sheet.wid && st->app_press >= 0) {
        int ai = st->app_press;
        st->app_press = -1;
        if (rx >= st->dock.x && rx < st->dock.x + st->dock.w && ry >= st->x.scr_h - st->dock_h) {
            if (!pin_has(st, st->apps[ai].name)) pin_toggle(st, st->apps[ai].name);
        } else {
            SheetL L; sheet_layout(st, &L);
            if (ey >= L.grid_y && ex >= L.grid_x && ex < L.grid_x + L.cell_w * L.cols) {
                int idx = ((ey - L.grid_y) / L.cell_h + st->app_scroll) * L.cols + (ex - L.grid_x) / L.cell_w;
                if (idx >= 0 && idx < st->filtered_count && st->filtered[idx] == ai) { toggle_sheet(st, false); launch_app_noted(st, ai); }
            }
        }
    }
    st->rs_frame = 0;
    if (st->drag_frame_wid != 0) {
        ClientWin *dcw = find_win_by_frame(st, st->drag_frame_wid);
        st->drag_frame_wid = 0;
        if (dcw && !dcw->maximized) {
            int32_t e = datum_dp_px(4, st->density);
            if (ry <= st->panel_h + e) snap_window(st, dcw, 2);
            else if (rx <= e) snap_window(st, dcw, 0);
            else if (rx >= st->x.scr_w - e) snap_window(st, dcw, 1);
        }
    }
    (void)wid;
}

static void handle_motion(ShellState *st, uint32_t wid, int16_t ex, int16_t ey, int16_t rx, int16_t ry) {
    if (st->rs_frame != 0) {
        ClientWin *r = find_win_by_frame(st, st->rs_frame);
        if (r && !r->maximized) {
            int32_t dx = rx - st->rs_rx, dy = ry - st->rs_ry;
            int32_t nx = st->rs_x, ny = st->rs_y, nw = st->rs_w, nh = st->rs_h;
            if (st->rs_edges & 2) nw = st->rs_w + dx;
            if (st->rs_edges & 1) { nw = st->rs_w - dx; nx = st->rs_x + dx; if (nw < 120) { nx -= 120 - nw; nw = 120; } }
            if (st->rs_edges & 8) nh = st->rs_h + dy;
            if (st->rs_edges & 4) { nh = st->rs_h - dy; ny = st->rs_y + dy; if (nh < 80) { ny -= 80 - nh; nh = 80; } }
            r->snap = 0;
            set_client_frame_geometry(st, r, nx, ny, nw, nh);
        }
        return;
    }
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
        int h = zone_at(st, ex);
        if (h != st->hover_zone) { st->hover_zone = h; st->panel.dirty = true; }
    } else if (wid == st->edge_wid) {
        st->dock_hover = true; update_dock_visibility(st);
    } else if (wid == st->dock.wid) {
        int h = dock_slot_at(st, ex, ey);
        if (h != st->hover_dock) { st->hover_dock = h; st->dock.dirty = true; }
    } else if (wid == st->sheet.wid && st->sheet_open) {
        SheetL L; sheet_layout(st, &L);
        int h = -1;
        if (ey >= L.grid_y && ey < L.grid_y + L.vis_rows * L.cell_h && ex >= L.grid_x && ex < L.grid_x + L.cell_w * L.cols) {
            int idx = ((ey - L.grid_y) / L.cell_h + st->app_scroll) * L.cols + (ex - L.grid_x) / L.cell_w;
            if (idx >= 0 && idx < st->filtered_count) h = idx;
        }
        if (h != st->hover_app) { st->hover_app = h; st->sheet.dirty = true; }
    }
}

static char key_to_char(uint8_t kc) {
    if (kc >= 10 && kc <= 19) return "1234567890"[kc - 10];
    if (kc >= 24 && kc <= 33) return "qwertyuiop"[kc - 24];
    if (kc >= 38 && kc <= 46) return "asdfghjkl"[kc - 38];
    if (kc >= 52 && kc <= 58) return "zxcvbnm"[kc - 52];
    if (kc == 65) return ' ';
    if (kc == 20) return '-';
    if (kc == 60) return '.';
    return 0;
}

static void handle_key(ShellState *st, uint8_t kc, uint16_t state) {
    state &= 0x4D; /* shift, ctrl, alt, super; drop lock bits */
    ClientWin *fw = st->focused_wid ? find_win(st, st->focused_wid) : NULL;
    if (state == 64) {
        if (kc == 116) { toggle_overview(st); return; }
        if (kc == 113) { snap_window(st, fw, 0); return; }
        if (kc == 114) { snap_window(st, fw, 1); return; }
        if (kc == 111) { snap_window(st, fw, 2); return; }
    } else if (state == 65) {
        if (kc == 113) { snap_window(st, fw, 3); return; }
        if (kc == 111) { snap_window(st, fw, 4); return; }
        if (kc == 114) { snap_window(st, fw, 5); return; }
    } else if (state == 12) {
        if (kc == 113) { switch_ws(st, st->cur_ws - 1); return; }
        if (kc == 114) { switch_ws(st, st->cur_ws + 1); return; }
    }
    if (kc == 9) { close_overlays(st); return; }
    if (st->set_open && !(state & 0x0C)) {
        if (kc == 22) { if (st->sq_len > 0) st->sq[--st->sq_len] = '\0'; }
        else if (kc == 36) { settings_run_result(st, 0); return; }
        else { char c = key_to_char(kc); if (!c || st->sq_len + 1 >= sizeof(st->sq)) return; st->sq[st->sq_len++] = c; st->sq[st->sq_len] = '\0'; }
        settings_search(st);
        st->setw.dirty = true;
        return;
    }
    if (!st->sheet_open || (state & 0x0C)) return;
    if (kc == 22) {
        if (st->search_len > 0) st->search[--st->search_len] = '\0';
    } else if (kc == 36) {
        if (st->filtered_count > 0) { int ai = st->filtered[0]; toggle_sheet(st, false); launch_app_noted(st, ai); }
        return;
    } else {
        char c = key_to_char(kc);
        if (!c || st->search_len + 1 >= sizeof(st->search)) return;
        st->search[st->search_len++] = c;
        st->search[st->search_len] = '\0';
    }
    refilter_cat(st);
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
        else if (wid == st->pop.wid) st->pop.dirty = true;
        else if (wid == st->setw.wid) st->setw.dirty = true;
        else if (wid == st->ov.wid) st->ov.dirty = true;
        else if (wid == st->ncw.wid) st->ncw.dirty = true;
        else if (wid == st->toast.wid) st->toast.dirty = true;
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
        handle_button_release(st, u32(ev + 12), s16(ev + 24), s16(ev + 26), s16(ev + 20), s16(ev + 22));
        break;
    case X_EV_ENTER_NOTIFY: {
        uint32_t wid = u32(ev + 12);
        if (wid == st->edge_wid) { st->dock_hover = true; update_dock_visibility(st); }
        break;
    }
    case X_EV_LEAVE_NOTIFY: {
        uint32_t wid = u32(ev + 12);
        if (wid == st->dock.wid && st->dock_hover) { st->dock_hover = false; update_dock_visibility(st); }
        break;
    }
    case X_EV_MOTION_NOTIFY: {
        uint32_t wid = u32(ev + 12);
        handle_motion(st, wid, s16(ev + 24), s16(ev + 26), s16(ev + 20), s16(ev + 22));
        break;
    }
    case X_EV_KEY_PRESS:
        handle_key(st, ev[1], u16(ev + 28));
        break;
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
                if (cw->frame_wid != 0) {
                    cw->title_dirty = true;
                    /* B2: re-map of a withdrawn framed client — restore its frame too */
                    if (cw->ws == st->cur_ws && !cw->minimized) {
                        x_map_window(&st->x, cw->frame_wid);
                        x_raise_window(&st->x, cw->frame_wid);
                    }
                }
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
            if (cw && cw->frame_wid != 0) {
                /* B2: ICCCM withdrawal (XWithdrawWindow, dockapps) — unmap the frame too
                 * instead of leaving an empty ghost frame on screen that corrupts dock
                 * autohide overlap accounting. Keep the record so a re-map restores it. */
                x_unmap_window(&st->x, cw->frame_wid);
                cw->mapped = false;
                cw->title_dirty = true;
                if (st->focused_wid == wid) st->focused_wid = 0; /* no stale focus tint */
                layout_dock_window(st);
                break;
            }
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

static void load_config(ShellState *st, float *scale) {
    const char *home = getenv("HOME");
    if (!home) return;
    char path[440];
    snprintf(path, sizeof(path), "%s/.config/entropic/x11-shell.conf", home);
    FILE *f = fopen(path, "r");
    if (!f) return;
    char line[160];
    while (fgets(line, sizeof(line), f)) {
        trim_crlf(line);
        if (!strncmp(line, "theme=", 6)) { st->is_paper = strcasecmp(line + 6, "paper") == 0; }
        else if (!strncmp(line, "scale=", 6)) { float v = (float)atof(line + 6); if (v >= 1.0f) *scale = v; }
        else if (!strncmp(line, "autohide=", 9)) st->dock_autohide = atoi(line + 9) != 0;
        else if (!strncmp(line, "temp=", 5)) st->show_temp = atoi(line + 5) != 0;
        else if (!strncmp(line, "cols=", 5)) st->cols_pref = atoi(line + 5);
        else if (!strncmp(line, "dnd=", 4)) st->dnd = atoi(line + 4) != 0;
        else if (!strncmp(line, "list=", 5)) st->list_mode = atoi(line + 5) != 0;
        else if (!strncmp(line, "rule=", 5)) { char *bar = strrchr(line + 5, '|'); if (bar) { *bar = 0; rule_set(st, line + 5, atoi(bar + 1)); } }
        else if (!strncmp(line, "pin=", 4) && st->pin_n < MAX_PINS) snprintf(st->pin_names[st->pin_n++], sizeof(st->pin_names[0]), "%.*s", (int)(sizeof(st->pin_names[0]) - 1), line + 4);
    }
    fclose(f);
}

static void default_pins(ShellState *st) {
    static const char *const k_term[]  = { "terminal", "xfce4-terminal", "foot", "xterm" };
    static const char *const k_files[] = { "thunar", "files", "pcmanfm", "nautilus" };
    static const char *const k_web[]   = { "firefox", "chromium", "epiphany", "web" };
    static const char *const k_edit[]  = { "mousepad", "geany", "kate", "editor" };
    const char *const *groups[4] = { k_term, k_files, k_web, k_edit };
    for (int g = 0; g < 4; g++) {
        int ai = find_pin_app(st, groups[g], 4);
        if (ai >= 0 && !pin_has(st, st->apps[ai].name) && st->pin_n < MAX_PINS)
            { char _pn[96]; memcpy(_pn, st->apps[ai].name, sizeof(_pn)); snprintf(st->pin_names[st->pin_n++], sizeof(st->pin_names[0]), "%.*s", (int)(sizeof(st->pin_names[0]) - 1), _pn); }
    }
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

    st.dock_autohide = true;
    st.show_temp = true;
    st.dock_press = -1;
    st.dbus_fd = -1;
    st.note_next = 1;
    st.app_press = -1;
    st.toast_idx = -1;
    st.hover_zone = -1;
    st.cur_ws = 1;
    st.ws_count = 2;
    load_config(&st, &raw_density);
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

    st.title_h = datum_dp_px(st.is_tv ? DATUM_TITLEBAR_H_TV_DP : 28, st.density);
    st.frame_border = datum_dp_px(4, st.density);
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
    /* R14 (audit GX-10): intern the ICCCM close-handshake atoms right after connect.
     * Failure leaves them 0 and every close falls back to KillClient (pre-R14). */
    st.atom_wm_protocols = x_intern_atom(&st.x, "WM_PROTOCOLS");
    st.atom_wm_delete = x_intern_atom(&st.x, "WM_DELETE_WINDOW");
    st.x.wm_owner = true;
    uint32_t root_vals[2] = {
        st.pal->ground,
        X_MASK_SUBSTRUCTURE_REDIR | X_MASK_SUBSTRUCTURE_NOTIFY | X_MASK_PROPERTY_CHANGE | X_MASK_FOCUS_CHANGE
    };
    x_change_attrs(&st.x, st.x.root, X_CW_BACK_PIXEL | X_CW_EVENT_MASK, root_vals, 2);
    x_clear_window(&st.x, st.x.root);

    load_apps(&st);
    if (st.pin_n == 0) default_pins(&st);
    refresh_stats(&st);

    /* Band 1 Wingpanel top spine */
    st.panel.w = st.x.scr_w;
    st.panel.h = st.panel_h;
    st.panel.pixels = (uint32_t *)calloc((size_t)st.panel.w * (size_t)st.panel.h, sizeof(uint32_t));
    st.panel.wid = x_create_window(&st.x, 0, 0, st.panel.w, st.panel.h, st.pal->plate, true,
                                   X_MASK_EXPOSURE | X_MASK_BUTTON_PRESS | X_MASK_POINTER_MOTION | X_MASK_LEAVE_WINDOW);
    st.panel.dirty = true;
    x_map_window(&st.x, st.panel.wid);

    /* Plank bottom dock */
    st.dock.w = datum_dp_px(280, st.density);
    st.dock.h = st.dock_h;
    st.dock.x = (st.x.scr_w - st.dock.w) / 2;
    st.dock.y = st.x.scr_h - st.dock_h;
    st.dock.pixels = (uint32_t *)calloc((size_t)st.dock.w * (size_t)st.dock.h, sizeof(uint32_t));
    st.dock.wid = x_create_window(&st.x, st.dock.x, st.dock.y, st.dock.w, st.dock.h, st.pal->plate, true,
                                  X_MASK_EXPOSURE | X_MASK_BUTTON_PRESS | X_MASK_BUTTON_RELEASE | X_MASK_POINTER_MOTION | X_MASK_LEAVE_WINDOW);
    layout_dock_window(&st);
    x_map_window(&st.x, st.dock.wid);

    /* Welded L1 Applications sheet (initially unmapped) */
    st.sheet.x = 0;
    st.sheet.y = st.panel_h;
    st.sheet.w = st.sheet_w;
    st.sheet.h = st.x.scr_h - st.panel_h;
    st.sheet.pixels = (uint32_t *)calloc((size_t)st.sheet.w * (size_t)st.sheet.h, sizeof(uint32_t));
    st.sheet.wid = x_create_window(&st.x, st.sheet.x, st.sheet.y, st.sheet.w, st.sheet.h, st.pal->plate, true,
                                   X_MASK_EXPOSURE | X_MASK_BUTTON_PRESS | X_MASK_BUTTON_RELEASE | X_MASK_POINTER_MOTION | X_MASK_KEY_PRESS);

    /* Popover, settings, overview, scrim and dock-return edge */
    st.pop.wid = x_create_window(&st.x, 0, st.panel_h, 10, 10, st.pal->plate, true, X_MASK_EXPOSURE | X_MASK_BUTTON_PRESS);
    st.setw.wid = x_create_window(&st.x, 0, st.panel_h, 10, 10, st.pal->plate, true, X_MASK_EXPOSURE | X_MASK_BUTTON_PRESS | X_MASK_KEY_PRESS);
    st.ov.wid = x_create_window(&st.x, 0, st.panel_h, 10, 10, st.pal->ground, true, X_MASK_EXPOSURE | X_MASK_BUTTON_PRESS | X_MASK_KEY_PRESS);
    st.scrim_wid = x_create_input_window(&st.x, 0, st.panel_h, st.x.scr_w, st.x.scr_h - st.panel_h, X_MASK_BUTTON_PRESS);
    st.edge_wid = x_create_input_window(&st.x, st.dock.x, st.x.scr_h - 2, st.dock.w, 2, X_MASK_ENTER_WINDOW | X_MASK_POINTER_MOTION);
    st.ncw.wid = x_create_window(&st.x, 0, st.panel_h, 10, 10, st.pal->plate, true, X_MASK_EXPOSURE | X_MASK_BUTTON_PRESS);
    st.toast.wid = x_create_window(&st.x, 0, st.panel_h, 10, 10, st.pal->plate, true, X_MASK_EXPOSURE | X_MASK_BUTTON_PRESS);
    st.panel.dirty = true;
    dbus_connect(&st);

    /* WM shortcuts: Super+Arrows snap, Super+Shift thirds, Super+Down overview, Ctrl+Alt+Left/Right workspaces */
    {
        static const uint8_t k4[4] = { 113, 114, 111, 116 };
        for (int i = 0; i < 4; i++) x_grab_key(&st.x, st.x.root, 64, k4[i]);
        for (int i = 0; i < 3; i++) x_grab_key(&st.x, st.x.root, 65, k4[i]);
        x_grab_key(&st.x, st.x.root, 12, 113);
        x_grab_key(&st.x, st.x.root, 12, 114);
    }

    slog("Started DATUM Pantheon X11 split on %s (%dx%d, tv=%d, theme=%s, apps=%d)",
         disp, st.x.scr_w, st.x.scr_h, st.is_tv, st.is_paper ? "paper" : "graphite", st.app_count);

    while (g_running) {
        if (st.panel.dirty) render_panel(&st);
        if (st.dock.dirty) render_dock(&st);
        if (st.sheet_open && st.sheet.dirty) render_sheet(&st);
        if (st.pop_kind && st.pop.dirty) render_popover(&st);
        if (st.set_open && st.setw.dirty) render_settings(&st);
        if (st.ov_open && st.ov.dirty) render_overview(&st);
        if (st.nc_open && st.ncw.dirty) render_nc(&st);
        if (st.toast_pending) toast_show(&st);
        if (st.toast_until && now_ms() >= st.toast_until) toast_hide(&st);
        for (int i = 0; i < st.win_count; i++) {
            if (st.wins[i].frame_wid != 0 && st.wins[i].title_dirty && st.wins[i].mapped && !st.wins[i].minimized) {
                render_client_titlebar(&st, &st.wins[i]);
            }
        }

        struct pollfd pfds[2] = { { .fd = st.x.fd, .events = POLLIN }, { .fd = st.dbus_fd, .events = POLLIN } };
        struct pollfd pfd = pfds[0];
        int to = ms_until_next_minute();
        if (st.toast_until) { long rem = st.toast_until - now_ms(); if (rem < 20) rem = 20; if (rem < to) to = (int)rem; }
        if (to > 2000) to = 2000; /* spool scan cadence */
        int pr = poll(pfds, 2, to);
        pfd = pfds[0];
        if (pr > 0 && st.dbus_fd >= 0 && (pfds[1].revents & (POLLIN | POLLHUP | POLLERR))) dbus_pump(&st);
        spool_scan(&st);
        if (st.dbus_fd < 0 && time(NULL) - st.dbus_retry >= 15) { st.dbus_retry = time(NULL); dbus_connect(&st); }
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
                /* D10: a Reply (code 1) whose query gave up still lands here. It is not a
                 * 32-byte event — its 4*extra_words payload (length at bytes 4-7) must be
                 * drained too, or every following "event" is misframed (garbage window ids,
                 * phantom input). Replies are never expected in this loop, so just skip them. */
                size_t ev_size = 32u;
                /* R10-5: a true Reply carries byte0 == 1 EXACTLY; bit 7 (0x80) is the
                 * SendEvent "synthetic" marker, so a client-sent event of type 1
                 * arrives as 0x81. The old (b & 0x7F) == 1 conflated the two, read the
                 * event's own fields as extra_words, and stalled the whole event
                 * stream waiting for a reply payload that never comes. */
                if (st.x.ev_buf[0] == 1u) {
                    uint32_t extra_words = u32(st.x.ev_buf + 4);
                    ev_size = 32u + (size_t)extra_words * 4u;
                    if (ev_size > sizeof(st.x.ev_buf)) {
                        slog("stray reply of %u words exceeds event buffer; resyncing", (unsigned)extra_words);
                        st.x.ev_len = 0;
                        break;
                    }
                    if (st.x.ev_len < ev_size) break; /* wait for the rest of the reply */
                }
                handle_event(&st, st.x.ev_buf);
                st.x.ev_len -= ev_size;
                if (st.x.ev_len > 0) memmove(st.x.ev_buf, st.x.ev_buf + ev_size, st.x.ev_len);
            }
        }
        time_t now = time(NULL);
        struct tm tm;
        localtime_r(&now, &tm);
        if (tm.tm_min != st.last_minute) {
            st.panel.dirty = true;
        }
        if (now - st.stat_at >= 15) {
            st.stat_at = now;
            int ob = st.bat_pct, ot = st.temp_c, ov = st.vol_pct; bool on = st.net_online;
            refresh_stats(&st);
            if (ob != st.bat_pct || ot != st.temp_c || ov != st.vol_pct || on != st.net_online) st.panel.dirty = true;
        }
    }

    free(st.panel.pixels);
    free(st.dock.pixels);
    free(st.sheet.pixels);
    free(st.pop.pixels);
    free(st.setw.pixels);
    free(st.ov.pixels);
    close(st.x.fd);
    slog("Stopped cleanly");
    return 0;
}
