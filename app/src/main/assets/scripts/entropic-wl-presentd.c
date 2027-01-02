#define _GNU_SOURCE
/*
 * EntropicLinux Native Wayland Compositor, Pantheon-under-DATUM Shell & HWC Presenter (entropic-wl-presentd)
 * ----------------------------------------------------------------------------------------------------------
 * Pure C11 static aarch64-linux-musl Wayland compositor (zero external -dev dependencies):
 *   - Speaks native Wayland (wayland-0) to Linux clients and presents directly to libentropic_hwc.so
 *   - Part B3 Pantheon-under-DATUM shell:
 *       * Band 1 Wingpanel top spine (40dp phone / 54dp TV, NEVER covered): Applications left,
 *         dead-center tabular date & time, 5 monochrome indicators right (Network, Sound, Battery,
 *         Notifications, Session). Zero window tabs.
 *       * Band 2 flat ground field (zero desktop icons, zero gradients, zero shadows).
 *         Pantheon SSD window frames (close left, centred title, maximise right, 1dp rule_active).
 *         Interactive edge snapping to halves & thirds + Super+Left/Right/Up.
 *       * Plank centred bottom dock (content-sized, 0dp bottom weld, 2dp top corners, intellihide,
 *         running ink_secondary pip, focused 2dp signal tick, drag-to-reorder & right-click pin).
 *       * Welded L1 Applications sheet (1/3 width 320-420dp; 100% < 600dp), focused Search,
 *         Grid / Categories tabs, muted X11-only entries ("Needs Thin or Fat").
 *       * Single-sheet focus with scrim strictly below Wingpanel, 120ms 10dp slide, Esc dismiss.
 *       * Multitasking view (Super+Down / 3-finger swipe up) with live window previews and
 *         dynamic workspaces (always one empty workspace trailing the last used one).
 *       * True 0.0% idle CPU via exact minute-aligned poll() timeout.
 *   - Part C §7 strict token law: zero raw hex color literals or pack_bgrx() calls; all colors and
 *     8-bit anti-aliased TrueType glyph atlases come exclusively from datum_tokens.h & datum_fonts.h.
 */

#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <poll.h>
#include <setjmp.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

#include "datum_tokens.h"
#include "datum_fonts.h"

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001u
#endif

/* Self-contained Linux DMA-BUF cache sync ioctl (zero kernel-headers dependency) */
struct wl_dma_buf_sync {
    uint64_t flags;
};
#define WL_DMA_BUF_SYNC_READ  (1ull << 0)
#define WL_DMA_BUF_SYNC_START (0ull << 2)
#define WL_DMA_BUF_SYNC_END   (1ull << 2)
#define WL_DMA_BUF_IOCTL_SYNC _IOW('b', 0, struct wl_dma_buf_sync)

/* ==================== HWC WIRE PROTOCOL (EXACT MATCH TO libentropic_hwc.so) ==================== */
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
#define ACK_WATCHDOG_NS     40000000ull

#define IN_MOUSE_MOVE       1u
#define IN_MOUSE_BUTTON     2u
#define IN_KEY_EVENT        3u
#define IN_FULL_REFRESH     4u
#define IN_HIDE_CURSOR      5u
#define IN_SET_REFRESH_HZ   6u
#define IN_FRAME_ACK        7u
#define IN_CLIPBOARD_SYNC   8u

#define CLIP_IN_PATH        "/tmp/entropic/clipboard.in"
#define CLIP_OUT_PATH       "/tmp/entropic/clipboard.out"
#define STATE_HDR_PATH      "/tmp/entropic/entropic-display.hdr"
#define CLIP_MAX_BYTES      (256u * 1024u)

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

typedef struct {
    uint32_t count;
    TileRect tiles[MAX_DAMAGE_TILES];
} TileAcc;

/* ==================== WAYLAND COMPOSITOR CONSTANTS ==================== */
#define WL_MAX_CLIENTS      24
#define WL_MAX_OBJECTS      768
#define WL_MAX_POOLS        48
#define WL_MAX_BUFFERS      192
#define WL_MAX_SURFACES     96
#define WL_MAX_POSITIONERS  24
#define WL_MAX_DMABUF_P     16
#define WL_MAX_FDS_Q        96
#define WL_MAX_TX_FDS       4
#define WL_TX_BUDGET        65536u
#define WL_RX_CAP           65536
#define WL_TX_CAP           131072

#define DRM_FORMAT_XRGB8888 0x34325258u
#define DRM_FORMAT_ARGB8888 0x34325241u
#define WL_SHM_ARGB8888     0u
#define WL_SHM_XRGB8888     1u

/* Advertised Wayland global numeric names */
#define GLOB_COMPOSITOR     1u
#define GLOB_SHM            2u
#define GLOB_XDG_WM_BASE    3u
#define GLOB_SEAT           4u
#define GLOB_OUTPUT         5u
#define GLOB_SUBCOMPOSITOR  6u
#define GLOB_DATA_DEV_MGR   7u
#define GLOB_LAYER_SHELL    8u
#define GLOB_XDG_DECO       9u
#define GLOB_DMABUF         10u

/* Part B3 DATUM Pantheon shell capacities & enums */
#define MAX_LAUNCHER_APPS   64
#define MAX_DOCK_PINNED     12
#define MAX_WORKSPACES      8
#define MAX_NOTIFS          16
#define MAX_CTX_ITEMS       8
#define MAX_DEMO_WINS       4

typedef enum {
    SHEET_NONE = 0,
    SHEET_APPS,
    SHEET_NETWORK,
    SHEET_SOUND,
    SHEET_BATTERY,
    SHEET_NOTIFICATIONS,
    SHEET_SESSION,
    SHEET_SETTINGS,
    SHEET_MULTITASKING
} DatumSheet;

typedef enum {
    SNAP_NONE = 0,
    SNAP_MAX,
    SNAP_LEFT_HALF,
    SNAP_RIGHT_HALF,
    SNAP_LEFT_THIRD,
    SNAP_CENTER_THIRD,
    SNAP_RIGHT_THIRD,
    SNAP_LEFT_TWO_THIRDS,
    SNAP_RIGHT_TWO_THIRDS
} SnapMode;

typedef enum {
    ICON_GENERIC = 0,
    ICON_TERMINAL,
    ICON_FILES,
    ICON_MONITOR,
    ICON_MEDIA,
    ICON_WEB,
    ICON_DEV,
    ICON_X11,
    ICON_DRAWER
} AppIconKind;

typedef struct {
    int32_t x, y, w, h;
} RectI;

/* Minimal full US-QWERTY XKB keymap including F1-F12, arrows, navigation, Super */
static const char k_xkb_keymap[] =
"xkb_keymap {\n"
"xkb_keycodes \"evdev\" {\n"
"  minimum = 8; maximum = 255;\n"
"  <ESC> = 9; <AE01> = 10; <AE02> = 11; <AE03> = 12; <AE04> = 13; <AE05> = 14;\n"
"  <AE06> = 15; <AE07> = 16; <AE08> = 17; <AE09> = 18; <AE10> = 19; <AE11> = 20; <AE12> = 21;\n"
"  <BKSP> = 22; <TAB> = 23;\n"
"  <AD01> = 24; <AD02> = 25; <AD03> = 26; <AD04> = 27; <AD05> = 28; <AD06> = 29;\n"
"  <AD07> = 30; <AD08> = 31; <AD09> = 32; <AD10> = 33; <AD11> = 34; <AD12> = 35; <RTRN> = 36;\n"
"  <LCTL> = 37; <AC01> = 38; <AC02> = 39; <AC03> = 40; <AC04> = 41; <AC05> = 42;\n"
"  <AC06> = 43; <AC07> = 44; <AC08> = 45; <AC09> = 46; <AC10> = 47; <AC11> = 48; <TLDE> = 49;\n"
"  <LFSH> = 50; <BKSL> = 51; <AB01> = 52; <AB02> = 53; <AB03> = 54; <AB04> = 55;\n"
"  <AB05> = 56; <AB06> = 57; <AB07> = 58; <AB08> = 59; <AB09> = 60; <AB10> = 61; <RTSH> = 62;\n"
"  <LALT> = 64; <SPCE> = 65; <CAPS> = 66;\n"
"  <FK01> = 67; <FK02> = 68; <FK03> = 69; <FK04> = 70; <FK05> = 71; <FK06> = 72;\n"
"  <FK07> = 73; <FK08> = 74; <FK09> = 75; <FK10> = 76; <FK11> = 95; <FK12> = 96;\n"
"  <RCTL> = 105; <RALT> = 108; <HOME> = 110; <UP> = 111; <PGUP> = 112;\n"
"  <LEFT> = 113; <RGHT> = 114; <END> = 115; <DOWN> = 116; <PGDN> = 117;\n"
"  <INS> = 118; <DELE> = 119; <LWIN> = 133; <RWIN> = 134;\n"
"};\n"
"xkb_types \"complete\" {\n"
"  type \"ONE_LEVEL\" { modifiers = none; level_name[Level1] = \"Any\"; };\n"
"  type \"TWO_LEVEL\" { modifiers = Shift; map[Shift] = Level2; level_name[Level1] = \"Base\"; level_name[Level2] = \"Shift\"; };\n"
"  type \"ALPHABETIC\" { modifiers = Shift+Lock; map[Shift] = Level2; map[Lock] = Level2; level_name[Level1] = \"Base\"; level_name[Level2] = \"Caps\"; };\n"
"};\n"
"xkb_compatibility \"complete\" { interpret.useModMapMods = AnyLevel; };\n"
"xkb_symbols \"pc+us\" {\n"
"  key <ESC>  { [ Escape ] };\n"
"  key <AE01> { [ 1, exclam ] }; key <AE02> { [ 2, at ] }; key <AE03> { [ 3, numbersign ] };\n"
"  key <AE04> { [ 4, dollar ] }; key <AE05> { [ 5, percent ] }; key <AE06> { [ 6, asciicircum ] };\n"
"  key <AE07> { [ 7, ampersand ] }; key <AE08> { [ 8, asterisk ] }; key <AE09> { [ 9, parenleft ] };\n"
"  key <AE10> { [ 0, parenright ] }; key <AE11> { [ minus, underscore ] }; key <AE12> { [ equal, plus ] };\n"
"  key <BKSP> { [ BackSpace ] }; key <TAB> { [ Tab, ISO_Left_Tab ] };\n"
"  key <AD01> { [ q, Q ] }; key <AD02> { [ w, W ] }; key <AD03> { [ e, E ] }; key <AD04> { [ r, R ] };\n"
"  key <AD05> { [ t, T ] }; key <AD06> { [ y, Y ] }; key <AD07> { [ u, U ] }; key <AD08> { [ i, I ] };\n"
"  key <AD09> { [ o, O ] }; key <AD10> { [ p, P ] }; key <AD11> { [ bracketleft, braceleft ] };\n"
"  key <AD12> { [ bracketright, braceright ] }; key <RTRN> { [ Return ] };\n"
"  key <LCTL> { [ Control_L ] }; key <RCTL> { [ Control_R ] };\n"
"  key <AC01> { [ a, A ] }; key <AC02> { [ s, S ] }; key <AC03> { [ d, D ] }; key <AC04> { [ f, F ] };\n"
"  key <AC05> { [ g, G ] }; key <AC06> { [ h, H ] }; key <AC07> { [ j, J ] }; key <AC08> { [ k, K ] };\n"
"  key <AC09> { [ l, L ] }; key <AC10> { [ semicolon, colon ] }; key <AC11> { [ apostrophe, quotedbl ] };\n"
"  key <TLDE> { [ grave, asciitilde ] }; key <LFSH> { [ Shift_L ] }; key <RTSH> { [ Shift_R ] };\n"
"  key <BKSL> { [ backslash, bar ] };\n"
"  key <AB01> { [ z, Z ] }; key <AB02> { [ x, X ] }; key <AB03> { [ c, C ] }; key <AB04> { [ v, V ] };\n"
"  key <AB05> { [ b, B ] }; key <AB06> { [ n, N ] }; key <AB07> { [ m, M ] }; key <AB08> { [ comma, less ] };\n"
"  key <AB09> { [ period, greater ] }; key <AB10> { [ slash, question ] };\n"
"  key <LALT> { [ Alt_L ] }; key <RALT> { [ Alt_R ] }; key <SPCE> { [ space ] }; key <CAPS> { [ Caps_Lock ] };\n"
"  key <FK01> { [ F1 ] }; key <FK02> { [ F2 ] }; key <FK03> { [ F3 ] }; key <FK04> { [ F4 ] };\n"
"  key <FK05> { [ F5 ] }; key <FK06> { [ F6 ] }; key <FK07> { [ F7 ] }; key <FK08> { [ F8 ] };\n"
"  key <FK09> { [ F9 ] }; key <FK10> { [ F10 ] }; key <FK11> { [ F11 ] }; key <FK12> { [ F12 ] };\n"
"  key <HOME> { [ Home ] }; key <END> { [ End ] }; key <PGUP> { [ Prior ] }; key <PGDN> { [ Next ] };\n"
"  key <UP> { [ Up ] }; key <DOWN> { [ Down ] }; key <LEFT> { [ Left ] }; key <RGHT> { [ Right ] };\n"
"  key <INS> { [ Insert ] }; key <DELE> { [ Delete ] }; key <LWIN> { [ Super_L ] }; key <RWIN> { [ Super_R ] };\n"
"  modifier_map Shift { <LFSH>, <RTSH> }; modifier_map Lock { <CAPS> };\n"
"  modifier_map Control { <LCTL>, <RCTL> }; modifier_map Mod1 { <LALT>, <RALT> };\n"
"  modifier_map Mod4 { <LWIN>, <RWIN> };\n"
"};\n"
"};\n";

/* ==================== WAYLAND OBJECT & STATE STRUCTURES ==================== */
typedef enum {
    OBJ_NONE = 0,
    OBJ_DISPLAY,
    OBJ_REGISTRY,
    OBJ_COMPOSITOR,
    OBJ_SHM,
    OBJ_SHM_POOL,
    OBJ_BUFFER,
    OBJ_SURFACE,
    OBJ_REGION,
    OBJ_CALLBACK,
    OBJ_XDG_WM_BASE,
    OBJ_XDG_POSITIONER,
    OBJ_XDG_SURFACE,
    OBJ_XDG_TOPLEVEL,
    OBJ_XDG_POPUP,
    OBJ_XDG_DECO_MGR,
    OBJ_XDG_DECO,
    OBJ_SEAT,
    OBJ_POINTER,
    OBJ_KEYBOARD,
    OBJ_TOUCH,
    OBJ_OUTPUT,
    OBJ_SUBCOMPOSITOR,
    OBJ_SUBSURFACE,
    OBJ_DATA_DEV_MGR,
    OBJ_DATA_DEVICE,
    OBJ_DATA_SOURCE,
    OBJ_DATA_OFFER,
    OBJ_LAYER_SHELL,
    OBJ_LAYER_SURFACE,
    OBJ_DMABUF,
    OBJ_DMABUF_PARAMS
} WlObjKind;

typedef struct {
    uint32_t  id;
    WlObjKind kind;
    int32_t   aux;
} WlObj;

typedef struct {
    bool     in_use;
    uint32_t obj_id;
    int      fd;
    void    *base;
    size_t   size;
} WlShmPool;

typedef struct {
    bool     in_use;
    uint32_t obj_id;
    bool     is_dmabuf;
    int32_t  pool_idx;
    int      dmabuf_fd;
    uint32_t offset;
    int32_t  width;
    int32_t  height;
    int32_t  stride;
    uint32_t format;
} WlBuffer;

typedef struct {
    bool     in_use;
    uint32_t obj_id;
    int      fd;
    int32_t  offset;
    int32_t  stride;
    uint32_t mod_hi, mod_lo; /* R14 (audit F-3/CW-2): kept so create-time validation can reject non-LINEAR */
} WlDmabufParams;

typedef struct {
    bool     in_use;
    uint32_t obj_id;
    int32_t  w, h;
    int32_t  ax, ay, aw, ah;
    uint32_t anchor;
    uint32_t gravity;
    int32_t  ox, oy;
} WlPositioner;

typedef struct {
    bool     in_use;
    uint32_t obj_id;
    uint32_t xdg_surf_id;
    uint32_t xdg_toplevel_id;
    uint32_t xdg_acked_serial; /* R14 (audit CW-3): last ack_configure serial (was untracked) */
    uint32_t xdg_popup_id;
    uint32_t xdg_deco_id;
    uint32_t layer_surf_id;
    uint32_t subsurf_id;

    int32_t  parent_surf_idx; /* for subsurface or popup */
    int32_t  sub_x, sub_y;
    int32_t  pending_sub_x, pending_sub_y;
    bool     sub_pos_dirty;

    int32_t  pending_buf_idx;
    bool     has_pending_attach;
    int32_t  committed_buf_idx;
    bool     buf_released;
    uint32_t pending_cb_id;
    uint32_t active_cb_id;

    bool     mapped;
    bool     configured;
    bool     is_cursor_role;
    bool     has_ssd;
    bool     is_maximized;
    bool     is_fullscreen;
    bool     is_minimized;

    int      workspace;
    SnapMode snap_mode;

    int32_t  x, y, w, h;
    int32_t  saved_x, saved_y, saved_w, saved_h;
    int32_t  geom_x, geom_y, geom_w, geom_h;
    int32_t  buf_scale;

    /* Layer shell attributes */
    uint32_t layer_anchor;
    int32_t  layer_excl;
    int32_t  layer_req_w, layer_req_h;
    int32_t  layer_mt, layer_mr, layer_mb, layer_ml;

    uint64_t z_order;
    char     title[96];
    char     app_id[64];
    bool     logged_first_frame;
} WlSurface;

typedef struct {
    bool         active;
    int          fd;
    uint8_t      rx[WL_RX_CAP];
    size_t       rx_len;
    uint8_t      tx[WL_TX_CAP];
    size_t       tx_len;
    /* D9: SCM_RIGHTS fds queued for deferred flush, each pinned to the tx byte
     * offset of the message it must ride; drained by the POLLOUT path */
    int          tx_fd[WL_MAX_TX_FDS];
    size_t       tx_fd_off[WL_MAX_TX_FDS];
    int          tx_fd_n;
    int          rx_fds[WL_MAX_FDS_Q];
    int          rx_fd_head;
    int          rx_fd_tail;
    uint32_t     next_serial;
    uint32_t     next_srv_id;

    WlObj          objs[WL_MAX_OBJECTS];
    WlShmPool      pools[WL_MAX_POOLS];
    WlBuffer       buffers[WL_MAX_BUFFERS];
    WlSurface      surfaces[WL_MAX_SURFACES];
    WlPositioner   positioners[WL_MAX_POSITIONERS];
    WlDmabufParams dmabuf_params[WL_MAX_DMABUF_P];

    uint32_t     pointer_id;
    uint32_t     keyboard_id;
    uint32_t     touch_id;
    uint32_t     output_id;
    uint32_t     data_dev_id;
    uint32_t     data_src_id;
    uint32_t     srv_offer_id;
    int32_t      cursor_surf_idx;
    int32_t      cursor_xhot;
    int32_t      cursor_yhot;
    uint32_t     focused_surf_id;
    uint32_t     ptr_surf_id;
    bool         pointer_entered;
    bool         kbd_entered;
} WlClient;

typedef struct {
    char        name[48];
    char        exec_cmd[192];
    char        category[24];
    char        subtitle[48];
    AppIconKind icon;
    bool        wayland_ok;
} LauncherApp;

typedef struct {
    int         app_idx;
    int         win_ci;
    int         win_si;
    bool        running;
    bool        focused;
    AppIconKind icon;
} DockEntry;

typedef struct {
    uint32_t id;
    char title[48];
    char body[96];
    char time_str[12];
    char android_pkg[96];
    int  urgency;
} NotifItem;

#define MAX_NOTIF_RULES 32
typedef struct {
    char app[48];
    int  mode; /* 0=normal, 1=banner-off, 2=urgent-only, 3=silenced */
} NotifRule;

typedef enum {
    CTX_NONE = 0,
    CTX_OPEN_TERM,
    CTX_OPEN_FILES,
    CTX_OPEN_APPS,
    CTX_OPEN_MULTITASK,
    CTX_TOGGLE_THEME,
    CTX_WIN_SNAP_LHALF,
    CTX_WIN_SNAP_RHALF,
    CTX_WIN_SNAP_LTHIRD,
    CTX_WIN_SNAP_CTHIRD,
    CTX_WIN_SNAP_RTHIRD,
    CTX_WIN_MAX,
    CTX_WIN_NEXT_WS,
    CTX_WIN_CLOSE,
    CTX_DOCK_OPEN,
    CTX_DOCK_PIN_TOGGLE
} CtxAction;

typedef struct {
    char      label[48];
    CtxAction action;
} CtxItem;

typedef struct {
    bool        active;
    int         workspace;
    bool        maximized;
    int32_t     x, y, w, h;
    char        title[64];
    char        app_id[32];
    AppIconKind icon;
    int         kind;
} DemoWin;

typedef struct {
    int32_t safe_inset;
    int32_t frame_x, frame_y, frame_w, frame_h;
    int32_t spine_h;
    int32_t spine_bottom;
    int32_t field_x, field_y, field_w, field_h;
    int32_t titlebar_h;
    int32_t dock_tile;
    int32_t dock_h;
    int32_t rule_w;
    int32_t tick_w;
    int32_t r_well;
    int32_t r_btn;
    int32_t sheet_w;
    int32_t popover_w;
    int32_t apps_btn_w;
    int32_t ind_btn_w;
    bool    is_narrow;
    bool    use_tv_font;
    float   eff_density;
} DatumMetrics;

typedef enum {
    DRAG_NONE = 0,
    DRAG_MOVE,
    DRAG_RESIZE
} DragMode;

typedef struct {
    /* HWC connection & shared memory */
    char      hwc_sock_path[256];
    char      wl_sock_path[256];
    int       hwc_listen_fd;
    int       hwc_fd;
    unsigned  hwc_gen; /* R6-15: bumped on every accepted connection — fd numbers get reused */
    int       wl_listen_fd;
    uint8_t   hwc_rx[1024];
    size_t    hwc_rx_len;

    int       fb_fd;
    uint32_t *fb_px; /* FMT_BGRX8888: 0xFFRRGGBB */
    size_t    fb_bytes;
    int       ctrl_fd;
    uint8_t  *ctrl_map;

    uint32_t  fb_w;
    uint32_t  fb_h;
    uint32_t  fb_stride;
    int       refresh_hz;
    bool      dmabuf_enabled;
    bool      hide_guest_cursor;

    /* Active 2D draw clip bounds */
    int32_t   clip_x0, clip_y0, clip_x1, clip_y1;

    /* Part B2 / B3 DATUM shell presentation state */
    float      ui_density;
    bool       is_tv;
    bool       is_paper;
    bool       safe_inset;
    DatumSheet active_sheet;
    uint64_t   sheet_anim_start_ns;
    bool       sheet_anim_active;
    int        spine_hover;

    /* Applications menu state */
    int        apps_tab; /* 0=Grid, 1=Categories */
    char       apps_query[64];
    int        apps_scroll;
    int        apps_hover;

    /* Plank centred dock state */
    int        dock_pinned[MAX_DOCK_PINNED];
    int        dock_pinned_count;
    bool       dock_hover_reveal;
    int        dock_hover_idx;
    int        dock_drag_idx;
    bool       dock_dragging;
    int32_t    dock_drag_start_x;

    /* Dynamic workspaces & edge snapping */
    int        active_workspace;
    int        workspace_count;
    SnapMode   pending_snap;
    bool       snap_preview_visible;
    int32_t    snap_rx, snap_ry, snap_rw, snap_rh;
    int        mt_drag_ci;
    int        mt_drag_si;
    int        mt_hover_ws;

    /* Indicator telemetry & notifications */
    int        volume_pct;
    bool       audio_muted;
    bool       dnd_enabled;
    int        power_profile_idx;
    bool       wifi_online;
    char       wifi_summary[96];
    char       wifi_detail[96];
    int        battery_pct;
    bool       battery_charging;
    char       battery_status[48];
    NotifItem  notifs[MAX_NOTIFS];
    int        notif_count;
    uint32_t   notif_next_id;
    int        unread_notifs;
    NotifRule  rules[MAX_NOTIF_RULES];
    int        rule_n;
    uint64_t   toast_expire_ns;
    int        dbus_fd;
    uint32_t   dbus_serial;
    uint8_t    dbuf[65536];
    size_t     dbuf_n;
    time_t     dbus_retry;
    bool       dbus_spawned;
    char       settings_query[64];
    int        settings_query_len;
    int        settings_scroll;

    /* Headless snapshot proof state */
    bool       snapshot_mode;
    DemoWin    demo_wins[MAX_DEMO_WINS];
    int        demo_win_count;
    int        demo_focused_idx;

    uint64_t  frame_seq;
    uint64_t  ack_seq;
    uint64_t  last_commit_ns;
    bool      scene_dirty;
    TileAcc   dirty_tiles;

    /* Pointer & Keyboard state */
    int32_t   ptr_x;
    int32_t   ptr_y;
    uint32_t  kbd_mods;
    uint32_t  kbd_mods_locked;
    int       ptr_ci;
    int       kbd_ci;
    int       active_win_ci;
    int       active_win_si;
    uint64_t  z_counter;
    int       cascade_idx;

    /* Interactive window drag / resize */
    DragMode  drag_mode;
    int       drag_ci;
    int       drag_si;
    int32_t   drag_start_px;
    int32_t   drag_start_py;
    int32_t   drag_orig_x;
    int32_t   drag_orig_y;
    int32_t   drag_orig_w;
    int32_t   drag_orig_h;
    /* R15 (audit F-34): implicit-grab tracking for xdg_toplevel.move/resize.
     * ptr_btn_down mirrors the host pointer button state; grab_serial is the
     * serial of the button PRESS currently held. move/resize are honored only
     * while the button is down AND the request echoes grabSerial — a background
     * client cannot know the serial of a press delivered to another surface, so
     * forged move/resize (input theft: next motion drags ITS window, the click
     * never reaches the foreground client) is rejected. */
    bool      ptr_btn_down;
    uint32_t  grab_serial;

    /* Context menu & launcher catalog */
    bool        ctx_menu_open;
    int32_t     ctx_menu_x;
    int32_t     ctx_menu_y;
    int         ctx_menu_hover;
    CtxItem     ctx_items[MAX_CTX_ITEMS];
    int         ctx_count;
    int         ctx_target_ci;
    int         ctx_target_si;
    int         ctx_target_app;
    LauncherApp apps[MAX_LAUNCHER_APPS];
    int         app_count;
    int         last_clock_min;

    /* Cursor sprite tracking */
    bool      cursor_is_default;
    uint32_t  cursor_seq;
    uint32_t  cursor_sent_seq; /* R14 (CW-12): last shape seq actually shipped to the host */

    /* Two-way clipboard cache */
    char      host_clip[CLIP_MAX_BYTES];
    size_t    host_clip_len;
    int       sel_ci; /* client index owning Wayland clipboard selection (-1 = host/none) */

    WlClient  clients[WL_MAX_CLIENTS];
} Comp;

static volatile sig_atomic_t g_running = 1;
static uint64_t g_boot_ns = 0ull;

static void on_sig(int s) { (void)s; g_running = 0; }

static uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static uint32_t now_ms(void) {
    return (uint32_t)(now_ns() / 1000000ull);
}

static void wlog(const char *fmt, ...) {
    uint64_t ms = g_boot_ns ? ((now_ns() - g_boot_ns) / 1000000ull) : 0ull;
    fprintf(stderr, "[wl-presentd +%llums] ", (unsigned long long)ms);
    va_list ap;
    va_start(ap, fmt);
    vfprintf(stderr, fmt, ap);
    va_end(ap);
    fputc('\n', stderr);
    fflush(stderr);
}

static void mark_dirty_full(Comp *g);
static void populate_launcher_apps(Comp *g);

/* ==================== CENTRALIZED DATUM ANCHORS & WORKSPACE HELPERS ==================== */
static float datum_eff_density(const Comp *g) {
    float d = g->ui_density;
    if (d < 0.75f) d = 1.0f;
    if (d > 4.0f) d = 4.0f;
    int32_t base_rail = g->is_tv ? DATUM_RAIL_H_TV_DP : DATUM_RAIL_H_PHONE_DP;
    float max_d = (float)g->fb_h / (float)(base_rail * 5);
    if (max_d < 0.75f) max_d = 0.75f;
    if (d > max_d) d = max_d;
    return d;
}

static inline int32_t dpx(const Comp *g, int32_t dp) {
    return datum_dp_px(dp, datum_eff_density(g));
}

static void datum_compute_metrics(const Comp *g, DatumMetrics *m) {
    memset(m, 0, sizeof(*m));
    m->eff_density = datum_eff_density(g);
    m->safe_inset = g->safe_inset ? datum_dp_px(DATUM_TV_SAFE_INSET_DP, m->eff_density) : 0;
    m->frame_x = m->safe_inset;
    m->frame_y = m->safe_inset;
    m->frame_w = (int32_t)g->fb_w - m->safe_inset * 2;
    m->frame_h = (int32_t)g->fb_h - m->safe_inset * 2;
    if (m->frame_w < 240) { m->safe_inset = 0; m->frame_x = 0; m->frame_w = (int32_t)g->fb_w; }
    if (m->frame_h < 200) { m->safe_inset = 0; m->frame_y = 0; m->frame_h = (int32_t)g->fb_h; }

    /* Part B2: TV uses Part A TV dp constants directly (no second 1.35x multiplication) */
    m->spine_h = datum_dp_px(g->is_tv ? DATUM_RAIL_H_TV_DP : DATUM_RAIL_H_PHONE_DP, m->eff_density);
    m->spine_bottom = m->frame_y + m->spine_h;
    m->field_x = m->frame_x;
    m->field_y = m->spine_bottom;
    m->field_w = m->frame_w;
    m->field_h = m->frame_h - m->spine_h;
    m->titlebar_h = datum_dp_px(g->is_tv ? DATUM_TITLEBAR_H_TV_DP : DATUM_TITLEBAR_H_PHONE_DP, m->eff_density);
    m->dock_tile = datum_dp_px(g->is_tv ? DATUM_DOCK_TILE_TV_DP : DATUM_DOCK_TILE_PHONE_DP, m->eff_density);
    m->dock_h = m->dock_tile + 2;
    m->rule_w = datum_dp_px(DATUM_RULE_STROKE_DP, m->eff_density);
    m->tick_w = datum_dp_px(DATUM_TICK_STROKE_DP, m->eff_density);
    m->r_well = datum_clamp_radius_px(datum_dp_px(DATUM_RADIUS_WELL_DP, m->eff_density), m->eff_density);
    m->r_btn  = datum_clamp_radius_px(datum_dp_px(DATUM_RADIUS_BUTTON_DP, m->eff_density), m->eff_density);

    float vp_dp_w = (float)m->frame_w / m->eff_density;
    m->is_narrow = (vp_dp_w < (float)DATUM_COMPACT_BREAKPOINT_DP);
    m->use_tv_font = g->is_tv || (m->eff_density >= 1.3f);

    if (m->is_narrow) {
        m->sheet_w = m->field_w;
        m->popover_w = m->field_w;
    } else {
        int32_t min_w = datum_dp_px(DATUM_SHEET_MIN_W_DP, m->eff_density);
        int32_t max_w = datum_dp_px(DATUM_SHEET_MAX_W_DP, m->eff_density);
        int32_t third = m->field_w / 3;
        if (third < min_w) third = min_w;
        if (third > max_w) third = max_w;
        if (third > m->field_w) third = m->field_w;
        m->sheet_w = third;
        int32_t pw = datum_dp_px(g->is_tv ? 410 : 320, m->eff_density);
        if (pw > m->field_w) pw = m->field_w;
        m->popover_w = pw;
    }

    const DatumFontAtlas *f1 = datum_font_select(1, m->use_tv_font ? 1 : 0);
    m->apps_btn_w = datum_font_measure_utf8(f1, "Applications") + datum_dp_px(g->is_tv ? 32 : 24, m->eff_density);
    m->ind_btn_w = datum_dp_px(g->is_tv ? 48 : 38, m->eff_density);
    if (m->apps_btn_w + m->ind_btn_w * 5 > m->frame_w - datum_dp_px(40, m->eff_density)) {
        m->ind_btn_w = datum_dp_px(32, m->eff_density);
    }
}

/* Dynamic workspaces: always maintain one empty trailing workspace after the last used workspace */
static void reconcile_workspaces(Comp *g) {
    int max_used = 0;
    for (int ci = 0; ci < WL_MAX_CLIENTS; ci++) {
        const WlClient *c = &g->clients[ci];
        if (!c->active) continue;
        for (int si = 0; si < WL_MAX_SURFACES; si++) {
            const WlSurface *s = &c->surfaces[si];
            if (s->in_use && s->mapped && s->xdg_toplevel_id != 0) {
                int ws = (s->workspace >= 1) ? s->workspace : 1;
                if (ws > max_used) max_used = ws;
            }
        }
    }
    if (g->snapshot_mode) {
        for (int i = 0; i < g->demo_win_count; i++) {
            if (g->demo_wins[i].active && g->demo_wins[i].workspace > max_used) {
                max_used = g->demo_wins[i].workspace;
            }
        }
    }
    int cnt = max_used + 1;
    if (cnt < 2) cnt = 2;
    if (cnt > MAX_WORKSPACES) cnt = MAX_WORKSPACES;
    g->workspace_count = cnt;
    if (g->active_workspace < 1) g->active_workspace = 1;
    if (g->active_workspace > g->workspace_count) g->active_workspace = g->workspace_count;
}

static void datum_refresh_network_status(Comp *g) {
    g->wifi_online = false;
    snprintf(g->wifi_summary, sizeof(g->wifi_summary), "Host bridge");
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd >= 0) {
        struct timeval tv = { 0, 50000 }; /* 50ms timeout */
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
                        g->wifi_online = true;
                        snprintf(g->wifi_summary, sizeof(g->wifi_summary), "Android Wi-Fi bridge");
                    }
                    const char *ssid = strstr(buf, "SSID:");
                    if (ssid) {
                        ssid += 5;
                        while (*ssid == ' ' || *ssid == '"') ssid++;
                        char tmp[64];
                        size_t j = 0;
                        while (ssid[j] && ssid[j] != '|' && ssid[j] != '\n' && ssid[j] != '"' && j + 1 < sizeof(tmp)) {
                            tmp[j] = ssid[j]; j++;
                        }
                        while (j > 0 && tmp[j - 1] == ' ') j--;
                        tmp[j] = '\0';
                        if (tmp[0] && strcmp(tmp, "<unknown ssid>") != 0) {
                            snprintf(g->wifi_summary, sizeof(g->wifi_summary), "%.60s", tmp);
                        }
                    }
                }
            }
        }
        close(fd);
    }
    if (!g->wifi_online) {
        FILE *f = fopen("/proc/net/route", "r");
        if (f) {
            char line[256];
            int lines = 0;
            while (fgets(line, sizeof(line), f)) lines++;
            fclose(f);
            if (lines > 1) {
                g->wifi_online = true;
                snprintf(g->wifi_summary, sizeof(g->wifi_summary), "Host network active");
            }
        }
    }
}

static void datum_refresh_battery_status(Comp *g) {
    static const char *k_caps[3] = {
        "/sys/class/power_supply/battery/capacity",
        "/sys/class/power_supply/BAT0/capacity",
        "/sys/class/power_supply/BAT1/capacity"
    };
    static const char *k_stats[3] = {
        "/sys/class/power_supply/battery/status",
        "/sys/class/power_supply/BAT0/status",
        "/sys/class/power_supply/BAT1/status"
    };
    g->battery_pct = -1;
    snprintf(g->battery_status, sizeof(g->battery_status), "Host power");
    for (int i = 0; i < 3; i++) {
        FILE *fc = fopen(k_caps[i], "r");
        if (fc) {
            int val = -1;
            if (fscanf(fc, "%d", &val) == 1 && val >= 0 && val <= 100) {
                g->battery_pct = val;
                FILE *fs = fopen(k_stats[i], "r");
                if (fs) {
                    char st[40] = {0};
                    if (fgets(st, sizeof(st), fs)) {
                        size_t l = strlen(st);
                        while (l > 0 && (st[l - 1] == '\n' || st[l - 1] == '\r')) st[--l] = '\0';
                        if (st[0]) snprintf(g->battery_status, sizeof(g->battery_status), "%s", st);
                    }
                    fclose(fs);
                }
                g->battery_charging = (strcasecmp(g->battery_status, "Charging") == 0 ||
                                       strcasecmp(g->battery_status, "Full") == 0);
            }
            fclose(fc);
            if (g->battery_pct >= 0) break;
        }
    }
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

static int wl_rule_mode(const Comp *g, const char *app) {
    if (!app || !app[0]) return 0;
    for (int i = 0; i < g->rule_n; i++) {
        if (strcasecmp(g->rules[i].app, app) == 0) return g->rules[i].mode;
    }
    return 0;
}

static uint32_t push_notification_pkg_r(Comp *g, uint32_t replaces, const char *title, const char *body, bool show_toast, int urgency, const char *android_pkg) {
    int slot = -1;
    uint32_t id = replaces ? replaces : (++g->notif_next_id);
    int rmode = wl_rule_mode(g, android_pkg && android_pkg[0] ? android_pkg : title);
    if (rmode == 3) return id; /* permanently silenced */
    if (replaces) {
        for (int i = 0; i < g->notif_count; i++) {
            if (g->notifs[i].id == replaces) { slot = i; break; }
        }
    }
    if (slot < 0) {
        if (g->notif_count >= MAX_NOTIFS) g->notif_count = MAX_NOTIFS - 1;
        for (int i = g->notif_count; i > 0; i--) g->notifs[i] = g->notifs[i - 1];
        g->notif_count++;
        slot = 0;
    }
    time_t now_t = time(NULL);
    struct tm tm_now;
    localtime_r(&now_t, &tm_now);
    g->notifs[slot].id = id;
    snprintf(g->notifs[slot].title, sizeof(g->notifs[slot].title), "%s", title ? title : "Notice");
    snprintf(g->notifs[slot].body, sizeof(g->notifs[slot].body), "%s", body ? body : "");
    snprintf(g->notifs[slot].time_str, sizeof(g->notifs[slot].time_str), "%02d:%02d", tm_now.tm_hour, tm_now.tm_min);
    if (android_pkg && android_pkg[0]) {
        snprintf(g->notifs[slot].android_pkg, sizeof(g->notifs[slot].android_pkg), "%s", android_pkg);
    } else {
        g->notifs[slot].android_pkg[0] = '\0';
    }
    if (urgency < 0) urgency = 0;
    if (urgency > 2) urgency = 2;
    g->notifs[slot].urgency = urgency;
    if (g->active_sheet != SHEET_NOTIFICATIONS) g->unread_notifs++;
    bool allow_toast = show_toast && (!g->dnd_enabled || urgency >= 2);
    if (rmode == 1 && urgency < 2) allow_toast = false; /* urgent only */
    else if (rmode == 2) allow_toast = false;           /* silent / banner off */
    if (allow_toast) {
        g->toast_expire_ns = now_ns() + 4000000000ull;
    }
    mark_dirty_full(g);
    return id;
}

static void push_notification_pkg_u(Comp *g, const char *title, const char *body, bool show_toast, int urgency, const char *android_pkg) {
    (void)push_notification_pkg_r(g, 0, title, body, show_toast, urgency, android_pkg);
}

static void push_notification_pkg(Comp *g, const char *title, const char *body, bool show_toast, const char *android_pkg) {
    push_notification_pkg_u(g, title, body, show_toast, show_toast ? 1 : 0, android_pkg);
}

static void push_notification(Comp *g, const char *title, const char *body, bool show_toast) {
    push_notification_pkg(g, title, body, show_toast, NULL);
}

static void wl_trim_crlf(char *s) {
    size_t l = strlen(s);
    while (l > 0 && (s[l - 1] == '\n' || s[l - 1] == '\r')) s[--l] = '\0';
}

/* ==================== D-BUS org.freedesktop.Notifications LISTENER ==================== */
typedef struct { uint8_t d[2048]; size_t n; } DbusMB;
static uint32_t dbus_u32(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}
static bool dbus_write_all(int fd, const void *buf, size_t n) {
    const uint8_t *p = (const uint8_t *)buf;
    while (n > 0) {
        ssize_t w = write(fd, p, n);
        if (w < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (w == 0) return false;
        p += (size_t)w;
        n -= (size_t)w;
    }
    return true;
}
static void mb_al(DbusMB *m, size_t a) { while ((m->n % a) && m->n < sizeof(m->d)) m->d[m->n++] = 0; }
static void mb_b(DbusMB *m, uint8_t v) { if (m->n < sizeof(m->d)) m->d[m->n++] = v; }
static void mb_u32(DbusMB *m, uint32_t v) { mb_al(m, 4); for (int i = 0; i < 4; i++) mb_b(m, (uint8_t)(v >> (8 * i))); }
static void mb_str(DbusMB *m, const char *s) { size_t l = strlen(s); mb_u32(m, (uint32_t)l); for (size_t i = 0; i <= l; i++) mb_b(m, (uint8_t)s[i]); }
static void mb_sig(DbusMB *m, const char *s) { size_t l = strlen(s); mb_b(m, (uint8_t)l); for (size_t i = 0; i <= l; i++) mb_b(m, (uint8_t)s[i]); }
static void mb_f_str(DbusMB *f, uint8_t code, char type, const char *v) {
    mb_al(f, 8); mb_b(f, code); char sg[2] = { type, 0 }; mb_sig(f, sg);
    if (type == 'g') mb_sig(f, v); else mb_str(f, v);
}
static void mb_f_u32(DbusMB *f, uint8_t code, uint32_t v) { mb_al(f, 8); mb_b(f, code); mb_sig(f, "u"); mb_u32(f, v); }

static void dbus_send(Comp *g, uint8_t type, uint32_t reply_serial, const char *dest, const char *path,
                      const char *iface, const char *member, const char *errname, const char *sig, const DbusMB *body) {
    if (g->dbus_fd < 0) return;
    DbusMB f; f.n = 0;
    if (path) mb_f_str(&f, 1, 'o', path);
    if (iface) mb_f_str(&f, 2, 's', iface);
    if (member) mb_f_str(&f, 3, 's', member);
    if (errname) mb_f_str(&f, 4, 's', errname);
    if (type >= 2) mb_f_u32(&f, 5, reply_serial);
    if (dest) mb_f_str(&f, 6, 's', dest);
    if (sig && sig[0]) mb_f_str(&f, 8, 'g', sig);
    uint8_t out[4300]; size_t n = 0;
    uint32_t bl = body ? (uint32_t)body->n : 0, ser = ++g->dbus_serial, fl = (uint32_t)f.n;
    out[n++] = 'l'; out[n++] = type; out[n++] = 0; out[n++] = 1;
    for (int i = 0; i < 4; i++) out[n++] = (uint8_t)(bl >> (8 * i));
    for (int i = 0; i < 4; i++) out[n++] = (uint8_t)(ser >> (8 * i));
    for (int i = 0; i < 4; i++) out[n++] = (uint8_t)(fl >> (8 * i));
    memcpy(out + n, f.d, f.n); n += f.n;
    while (n % 8) out[n++] = 0;
    if (body) { memcpy(out + n, body->d, body->n); n += body->n; }
    if (!dbus_write_all(g->dbus_fd, out, n)) { close(g->dbus_fd); g->dbus_fd = -1; }
}

static bool dbus_connect(Comp *g) {
    char addr[256] = {0};
    const char *e = getenv("DBUS_SESSION_BUS_ADDRESS");
    if (e && *e) snprintf(addr, sizeof(addr), "%s", e);
    else {
        char p[96]; snprintf(p, sizeof(p), "/run/user/%u/bus", (unsigned)getuid());
        if (access(p, F_OK) == 0) snprintf(addr, sizeof(addr), "unix:path=%s", p);
        else if (!g->dbus_spawned && access("/usr/bin/dbus-daemon", X_OK) == 0) {
            g->dbus_spawned = true;
            FILE *fp = popen("dbus-daemon --session --fork --print-address 2>/dev/null", "r");
            if (fp) { if (fgets(addr, sizeof(addr), fp)) wl_trim_crlf(addr); pclose(fp); }
            if (addr[0]) setenv("DBUS_SESSION_BUS_ADDRESS", addr, 1);
        }
    }
    if (!addr[0]) return false;
    char *c = strchr(addr, ','); if (c) *c = 0;
    struct sockaddr_un sa; memset(&sa, 0, sizeof(sa)); sa.sun_family = AF_UNIX;
    socklen_t len;
    if (!strncmp(addr, "unix:path=", 10)) {
        snprintf(sa.sun_path, sizeof(sa.sun_path), "%.*s", (int)(sizeof(sa.sun_path) - 1), addr + 10);
        len = (socklen_t)sizeof(sa);
    } else if (!strncmp(addr, "unix:abstract=", 14)) {
        size_t l = strlen(addr + 14);
        if (l > sizeof(sa.sun_path) - 2) return false;
        memcpy(sa.sun_path + 1, addr + 14, l);
        len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + l);
    } else return false;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return false;
    struct timeval tv = { 1, 0 };
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    if (connect(fd, (struct sockaddr *)&sa, len) != 0) { close(fd); return false; }
    char uid[16], hex[40]; snprintf(uid, sizeof(uid), "%u", (unsigned)getuid());
    size_t hl = 0; for (size_t i = 0; uid[i]; i++) hl += (size_t)snprintf(hex + hl, sizeof(hex) - hl, "%02x", (unsigned char)uid[i]);
    char au[128]; size_t an = (size_t)snprintf(au + 1, sizeof(au) - 1, "AUTH EXTERNAL %s\r\n", hex); au[0] = 0;
    if (!dbus_write_all(fd, au, an + 1)) { close(fd); return false; }
    char rb[128]; size_t rn = 0;
    while (rn < sizeof(rb) - 1) {
        char ch; ssize_t r = read(fd, &ch, 1);
        if (r <= 0) break;
        rb[rn++] = ch;
        if (rn >= 2 && rb[rn - 2] == '\r' && rb[rn - 1] == '\n') break;
    }
    rb[rn] = 0;
    if (strncmp(rb, "OK", 2) != 0 || !dbus_write_all(fd, "BEGIN\r\n", 7)) { close(fd); return false; }
    int fl = fcntl(fd, F_GETFL, 0);
    if (fl >= 0) fcntl(fd, F_SETFL, fl | O_NONBLOCK);
    g->dbus_fd = fd; g->dbus_serial = 0; g->dbuf_n = 0;
    dbus_send(g, 1, 0, "org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "Hello", NULL, NULL, NULL);
    DbusMB b; b.n = 0; mb_str(&b, "org.freedesktop.Notifications"); mb_u32(&b, 4u);
    dbus_send(g, 1, 0, "org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "RequestName", NULL, "su", &b);
    return g->dbus_fd >= 0;
}

typedef struct { const uint8_t *d; size_t n, o; bool bad; } DbusRD;
static void rd_al(DbusRD *r, size_t a) { r->o = (r->o + a - 1) & ~(a - 1); }
static uint32_t rd_u32(DbusRD *r) {
    rd_al(r, 4);
    if (r->o + 4 > r->n) { r->bad = true; return 0; }
    uint32_t v = dbus_u32(r->d + r->o); r->o += 4; return v;
}
static void rd_str(DbusRD *r, char *out, size_t cap) {
    uint32_t l = rd_u32(r);
    if (r->bad || r->o + l + 1 > r->n) { r->bad = true; if (cap) out[0] = 0; return; }
    snprintf(out, cap, "%.*s", (int)(l < cap - 1 ? l : cap - 1), (const char *)r->d + r->o);
    r->o += l + 1;
}

static void dbus_handle_msg(Comp *g, const uint8_t *m, size_t total, size_t hdr_end, uint32_t flen, uint8_t type, uint8_t flags, uint32_t serial) {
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
            uint32_t l = dbus_u32(m + o); o += 4; if (o + l + 1 > total) break;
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
    DbusRD r = { m + hdr_end, total - hdr_end, 0, false };
    DbusMB b; b.n = 0;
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
                /* D7: the signature byte lives one past the length byte; bounds-check
                 * it so we never read past the hint array into adjacent memory */
                if (r.o >= r.n) { r.bad = true; break; }
                char vs = (char)r.d[r.o];
                r.o += sl + 1;
                if (vs == 'y') { if (r.o < r.n) { if (!strcmp(key, "urgency")) urgency = r.d[r.o]; r.o++; } }
                else if (vs == 'b' || vs == 'i' || vs == 'u') rd_u32(&r);
                else if (vs == 's') { char tmp[8]; rd_str(&r, tmp, sizeof(tmp)); }
                else break;
            }
        }
        uint32_t id = push_notification_pkg_r(g, rep, sum[0] ? sum : app, body, true, urgency, app[0] ? app : NULL);
        if (want_reply) { mb_u32(&b, id); dbus_send(g, 2, serial, sender, NULL, NULL, NULL, NULL, "u", &b); }
    } else if (!strcmp(member, "GetCapabilities")) {
        DbusMB arr; arr.n = 0; mb_str(&arr, "body"); mb_str(&arr, "persistence");
        mb_u32(&b, (uint32_t)arr.n); memcpy(b.d + b.n, arr.d, arr.n); b.n += arr.n;
        if (want_reply) dbus_send(g, 2, serial, sender, NULL, NULL, NULL, NULL, "as", &b);
    } else if (!strcmp(member, "GetServerInformation")) {
        mb_str(&b, "Entropic Datum"); mb_str(&b, "Entropic"); mb_str(&b, "1.0"); mb_str(&b, "1.2");
        if (want_reply) dbus_send(g, 2, serial, sender, NULL, NULL, NULL, NULL, "ssss", &b);
    } else if (!strcmp(member, "CloseNotification")) {
        uint32_t id = rd_u32(&r);
        for (int i = 0; i < g->notif_count; i++) {
            if (g->notifs[i].id == id) {
                memmove(&g->notifs[i], &g->notifs[i + 1], sizeof(NotifItem) * (size_t)(g->notif_count - i - 1));
                g->notif_count--;
                break;
            }
        }
        mark_dirty_full(g);
        if (want_reply) dbus_send(g, 2, serial, sender, NULL, NULL, NULL, NULL, NULL, NULL);
    } else if (!strcmp(iface, "org.freedesktop.DBus.Peer")) {
        if (want_reply) dbus_send(g, 2, serial, sender, NULL, NULL, NULL, NULL, NULL, NULL);
    } else if (want_reply) {
        dbus_send(g, 3, serial, sender, NULL, NULL, NULL, "org.freedesktop.DBus.Error.UnknownMethod", NULL, NULL);
    }
}

static void dbus_pump(Comp *g) {
    if (g->dbus_fd < 0) return;
    uint8_t dtmp[4096];
    size_t dspace = g->dbuf_n < sizeof(g->dbuf) ? sizeof(g->dbuf) - g->dbuf_n : 0;
    if (dspace == 0) { g->dbuf_n = 0; dspace = sizeof(g->dbuf); }
    if (dspace > sizeof(dtmp)) dspace = sizeof(dtmp);
    ssize_t n = read(g->dbus_fd, dtmp, dspace);
    if (n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR)) { close(g->dbus_fd); g->dbus_fd = -1; return; }
    if (n > 0) { memcpy(g->dbuf + g->dbuf_n, dtmp, (size_t)n); g->dbuf_n += (size_t)n; }
    while (g->dbuf_n >= 16) {
        const uint8_t *m = g->dbuf;
        uint32_t bl = dbus_u32(m + 4), ser = dbus_u32(m + 8), fl = dbus_u32(m + 12);
        size_t hdr_end = (16 + (size_t)fl + 7) & ~(size_t)7;
        size_t total = hdr_end + bl;
        if (total > sizeof(g->dbuf)) { g->dbuf_n = 0; break; }
        if (g->dbuf_n < total) break;
        dbus_handle_msg(g, m, total, hdr_end, fl, m[1], m[2], ser);
        if (g->dbus_fd < 0) { g->dbuf_n = 0; return; }
        memmove(g->dbuf, g->dbuf + total, g->dbuf_n - total);
        g->dbuf_n -= total;
    }
}

/* Read one line safely into buf, discarding any overflow before the next newline. */
static bool wl_read_spool_line(FILE *f, char *buf, size_t sz) {
    if (!fgets(buf, (int)sz, f)) return false;
    size_t l = strlen(buf);
    if (l > 0 && buf[l - 1] != '\n') {
        int ch;
        while ((ch = fgetc(f)) != '\n' && ch != EOF) {}
    }
    wl_trim_crlf(buf);
    return true;
}

/* Spool fallback matching X11 shell: /tmp/entropic/notify/<name> = app\nsummary\nbody\nurgency(0-2)\nandroid_pkg(optional) */
static void spool_scan(Comp *g) {
    DIR *d = opendir("/tmp/entropic/notify");
    if (!d) return;
    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        if (de->d_name[0] == '.') continue;
        char p[320];
        snprintf(p, sizeof(p), "/tmp/entropic/notify/%s", de->d_name);
        FILE *f = fopen(p, "r");
        if (!f) continue;
        char a[48] = "", s[96] = "", b[200] = "", u[8] = "1", pkg[96] = "";
        if (wl_read_spool_line(f, a, sizeof(a)) &&
            wl_read_spool_line(f, s, sizeof(s)) &&
            wl_read_spool_line(f, b, sizeof(b)) &&
            wl_read_spool_line(f, u, sizeof(u))) {
            wl_read_spool_line(f, pkg, sizeof(pkg));
        }
        fclose(f);
        unlink(p);
        char combined[192];
        if (a[0] && s[0]) snprintf(combined, sizeof(combined), "%s: %s", a, s);
        else snprintf(combined, sizeof(combined), "%s", s[0] ? s : (a[0] ? a : "Notice"));
        int urg = atoi(u);
        bool show_toast = (urg >= 1);
        push_notification_pkg_u(g, combined, b, show_toast, urg, pkg[0] ? pkg : NULL);
    }
    closedir(d);
}

static void close_sheets(Comp *g) {
    g->active_sheet = SHEET_NONE;
    g->sheet_anim_active = false;
    g->mt_drag_ci = -1;
    g->mt_drag_si = -1;
    g->mt_hover_ws = -1;
    mark_dirty_full(g);
}

/* Single-sheet focus: opening any L1 sheet closes the previous one and starts 120ms slide */
static void open_sheet(Comp *g, DatumSheet sh) {
    g->ctx_menu_open = false;
    if (g->active_sheet == sh) {
        close_sheets(g);
        return;
    }
    g->active_sheet = sh;
    g->sheet_anim_start_ns = now_ns();
    g->sheet_anim_active = (sh != SHEET_NONE && sh != SHEET_MULTITASKING);
    if (sh == SHEET_APPS) {
        populate_launcher_apps(g);
        g->apps_query[0] = '\0';
        g->apps_scroll = 0;
    } else if (sh == SHEET_NETWORK) {
        datum_refresh_network_status(g);
    } else if (sh == SHEET_BATTERY) {
        datum_refresh_battery_status(g);
    } else if (sh == SHEET_NOTIFICATIONS) {
        g->unread_notifs = 0;
        g->toast_expire_ns = 0ull;
    } else if (sh == SHEET_SETTINGS) {
        g->settings_query[0] = '\0';
        g->settings_query_len = 0;
        g->settings_scroll = 0;
    } else if (sh == SHEET_MULTITASKING) {
        reconcile_workspaces(g);
    }
    mark_dirty_full(g);
}

/* ==================== TILE ACCUMULATOR ==================== */
static void tiles_reset(TileAcc *a) { a->count = 0; }

static void tiles_add(TileAcc *a, int32_t x, int32_t y, int32_t w, int32_t h, uint32_t mw, uint32_t mh) {
    if (w <= 0 || h <= 0) return;
    int64_t x1 = (x < 0) ? 0 : (int64_t)x;
    int64_t y1 = (y < 0) ? 0 : (int64_t)y;
    /* 64-bit sum prevents signed 32-bit overflow when GTK3/Qt6 send damage(0,0,INT32_MAX,INT32_MAX) */
    int64_t x2 = (int64_t)x + (int64_t)w;
    int64_t y2 = (int64_t)y + (int64_t)h;
    if (x1 >= (int64_t)mw || y1 >= (int64_t)mh) return;
    if (x2 > (int64_t)mw) x2 = (int64_t)mw;
    if (y2 > (int64_t)mh) y2 = (int64_t)mh;
    if (x2 <= x1 || y2 <= y1) return;
    TileRect nr = { (uint16_t)x1, (uint16_t)y1, (uint16_t)x2, (uint16_t)y2 };
    for (uint32_t i = 0; i < a->count; i++) {
        TileRect *t = &a->tiles[i];
        if (!(t->x2 + 12u < nr.x1 || nr.x2 + 12u < t->x1 || t->y2 + 12u < nr.y1 || nr.y2 + 12u < t->y1)) {
            if (nr.x1 < t->x1) t->x1 = nr.x1;
            if (nr.y1 < t->y1) t->y1 = nr.y1;
            if (nr.x2 > t->x2) t->x2 = nr.x2;
            if (nr.y2 > t->y2) t->y2 = nr.y2;
            return;
        }
    }
    if (a->count < MAX_DAMAGE_TILES) {
        a->tiles[a->count++] = nr;
        return;
    }
    /* Coalesce into tile 0 */
    TileRect *t = &a->tiles[0];
    if (nr.x1 < t->x1) t->x1 = nr.x1;
    if (nr.y1 < t->y1) t->y1 = nr.y1;
    if (nr.x2 > t->x2) t->x2 = nr.x2;
    if (nr.y2 > t->y2) t->y2 = nr.y2;
}

static void mark_dirty_full(Comp *g) {
    tiles_reset(&g->dirty_tiles);
    tiles_add(&g->dirty_tiles, 0, 0, (int32_t)g->fb_w, (int32_t)g->fb_h, g->fb_w, g->fb_h);
    g->scene_dirty = true;
}

static void mark_dirty_rect(Comp *g, int32_t x, int32_t y, int32_t w, int32_t h) {
    tiles_add(&g->dirty_tiles, x, y, w, h, g->fb_w, g->fb_h);
    g->scene_dirty = true;
}

/* ==================== MEMFD & UNIX SOCKET HELPERS ==================== */
static int create_shm_arena(const char *memfd_name, const char *fallback_path, size_t size, void **out_map) {
    int fd = -1;
#ifdef __NR_memfd_create
    fd = (int)syscall(__NR_memfd_create, memfd_name, MFD_CLOEXEC);
#endif
    if (fd < 0 && fallback_path) {
        mkdir("/dev/shm", 01777);
        fd = open(fallback_path, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0666);
        if (fd >= 0) chmod(fallback_path, 0666);
    }
    if (fd < 0) return -1;
    if (ftruncate(fd, (off_t)size) != 0) {
        close(fd);
        return -1;
    }
    void *m = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (m == MAP_FAILED) {
        close(fd);
        return -1;
    }
    memset(m, 0, size);
    *out_map = m;
    return fd;
}

static int bind_unix_listener(const char *path) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(path) >= sizeof(addr.sun_path)) { close(fd); return -1; }
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", path);
    unlink(path);
    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0 || listen(fd, 16) != 0) {
        close(fd);
        return -1;
    }
    chmod(path, 0666);
    return fd;
}

static int send_hwc_packet(int hwc_fd, const PresentPacket *pkt, const int *fds, int fd_count) {
    if (hwc_fd < 0) return -1;
    struct iovec iov = { (void *)pkt, sizeof(*pkt) };
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    char cbuf[CMSG_SPACE(sizeof(int) * 2)];
    if (fds && fd_count > 0 && fd_count <= 2) {
        memset(cbuf, 0, sizeof(cbuf));
        msg.msg_control = cbuf;
        msg.msg_controllen = CMSG_SPACE(sizeof(int) * (size_t)fd_count);
        struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
        cm->cmsg_level = SOL_SOCKET;
        cm->cmsg_type  = SCM_RIGHTS;
        cm->cmsg_len   = CMSG_LEN(sizeof(int) * (size_t)fd_count);
        memcpy(CMSG_DATA(cm), fds, sizeof(int) * (size_t)fd_count);
    }
    /* R10-4: the HWC socket is SOCK_NONBLOCK — a near-full host backlog yields SHORT
     * sendmsg counts, and the old code dropped the tail (the host's exact-96-byte
     * framing then desynced permanently). Flush the remainder with plain send(); the
     * SCM_RIGHTS fds already transferred with the first fragment and must never be
     * re-sent. EINTR/EAGAIN are waited on. */
    ssize_t n;
    for (;;) {
        n = sendmsg(hwc_fd, &msg, MSG_NOSIGNAL);
        if (n >= 0) break;
        if (errno == EINTR) continue;
        if (errno == EAGAIN || errno == EWOULDBLOCK) {
            struct pollfd pfd = { .fd = hwc_fd, .events = POLLOUT };
            /* R14 (audit F-2/CW-1): a poll() TIMEOUT does not clear errno — it stays
             * EAGAIN, and the caller deliberately keeps the connection on EAGAIN, so the
             * partial 96-byte frame stays orphaned mid-stream: every later packet splices
             * onto the tail and the host's fixed-size framing desyncs PERMANENTLY (the
             * exact R10-4 failure class this flush exists to prevent). A timeout is
             * fatal-for-the-connection: surface a non-EAGAIN errno so the caller closes
             * and the next loop iteration reconnects with clean framing. */
            if (poll(&pfd, 1, 250) <= 0) { errno = ETIMEDOUT; return -1; }
            continue;
        }
        return -1;
    }
    if (n < (ssize_t)sizeof(*pkt)) {
        const char *rest = (const char *)pkt + n;
        size_t left = sizeof(*pkt) - (size_t)n;
        while (left > 0) {
            ssize_t m = send(hwc_fd, rest, left, MSG_NOSIGNAL);
            if (m < 0) {
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) {
                    struct pollfd pfd = { .fd = hwc_fd, .events = POLLOUT };
                    /* R14 (audit F-2/CW-1): a poll() TIMEOUT does not clear errno — it stays
                     * EAGAIN, and the caller deliberately keeps the connection on EAGAIN, so the
                     * partial 96-byte frame stays orphaned mid-stream: every later packet splices
                     * onto the tail and the host's fixed-size framing desyncs PERMANENTLY (the
                     * exact R10-4 failure class this flush exists to prevent). A timeout is
                     * fatal-for-the-connection: surface a non-EAGAIN errno so the caller closes
                     * and the next loop iteration reconnects with clean framing. */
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

static void write_state_hdr_snapshot(Comp *g) {
    if (!g->ctrl_map) return;
    int fd = open(STATE_HDR_PATH ".tmp", O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return;
    ssize_t wr = write(fd, g->ctrl_map, sizeof(CtrlHeader));
    (void)wr;
    close(fd);
    rename(STATE_HDR_PATH ".tmp", STATE_HDR_PATH);
}

/* ==================== HARDWARE DPU CURSOR SPRITE (cursor_sc) ==================== */
/* Crisp 20x20 arrow derived from active DATUM palette tokens (zero raw color literals) */
static void ship_cursor_shape_packet(Comp *g) {
    /* R14 (CW-12): single chokepoint for shape packets; records the shipped seq so
     * per-motion callers over shell chrome stop re-rendering AND re-shipping an
     * unchanged sprite (cursor_seq bumped + 96-byte packet on every event). */
    if (!g->ctrl_map || g->hwc_fd < 0) return;
    CtrlHeader *hdr = (CtrlHeader *)g->ctrl_map;
    if (hdr->cursor_seq == g->cursor_sent_seq) return; /* host already has this shape */
    PresentPacket pkt;
    memset(&pkt, 0, sizeof(pkt));
    pkt.type = PKT_CURSOR_SHAPE;
    pkt.seq = hdr->cursor_seq;
    if (send_hwc_packet(g->hwc_fd, &pkt, NULL, 0) == 0) {
        g->cursor_sent_seq = hdr->cursor_seq;
    } else if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
        /* R15 (audit F-30): F-2's close-on-failure was applied to the frame commit
         * path only. This caller ignored −1, which can occur after N ∈ (0,96) bytes
         * of the shape packet hit the wire — hwc_fd stayed open and the next
         * PKT_FRAME_COMMIT spliced onto the orphaned tail, permanently desyncing
         * the host's exact-96-byte framing (session-wide frozen display). Close
         * exactly like the frame path; the accept path resets cursor_sent_seq on
         * reconnect. */
        wlog("HWC cursor-shape send failed (errno=%d); waiting for reconnect", errno);
        close(g->hwc_fd);
        g->hwc_fd = -1;
        g->hwc_rx_len = 0;
    }
}

static void load_default_cursor_sprite(Comp *g, bool notify_hwc) {
    if (!g->ctrl_map) return;
    if (g->cursor_is_default) {
        /* R14 (CW-12): sprite already rendered — ship only when the host has not
         * seen this seq (fresh reconnect / first use); per-motion re-renders are
         * gone. A theme flip re-renders via the not-default path only when a
         * custom cursor was active; the default sprite's palette is re-derived
         * on the next explicit reload after is_paper changes. */
        if (notify_hwc) ship_cursor_shape_packet(g);
        return;
    }
    static const char *k_arrow[20] = {
        "X...................",
        "XX..................",
        "XOX.................",
        "XOOX................",
        "XOOOX...............",
        "XOOOOX..............",
        "XOOOOOX.............",
        "XOOOOOOX............",
        "XOOOOOOOX...........",
        "XOOOOOOOOX..........",
        "XOOOOOOOOOX.........",
        "XOOOOOXXXXXX........",
        "XOOXOOX.............",
        "XOX.XOOX............",
        "XX..XOOX............",
        "X....XOOX...........",
        ".....XOOX...........",
        "......XOOX..........",
        "......XX............",
        "...................."
    };
    const DatumPalette *pal = datum_palette(g->is_paper);
    uint32_t outline_c = g->is_paper ? pal->ink : pal->well;
    uint32_t fill_c    = g->is_paper ? pal->plate : pal->ink;
    uint8_t or_ = (uint8_t)((outline_c >> 16) & 0xFFu);
    uint8_t og_ = (uint8_t)((outline_c >> 8) & 0xFFu);
    uint8_t ob_ = (uint8_t)(outline_c & 0xFFu);
    uint8_t fr_ = (uint8_t)((fill_c >> 16) & 0xFFu);
    uint8_t fg_ = (uint8_t)((fill_c >> 8) & 0xFFu);
    uint8_t fb_ = (uint8_t)(fill_c & 0xFFu);

    uint8_t *dst = g->ctrl_map + CURSOR_OFFSET;
    memset(dst, 0, 20u * 20u * 4u);
    for (int y = 0; y < 20; y++) {
        for (int x = 0; x < 20; x++) {
            uint8_t *p = dst + ((size_t)y * 20u + (size_t)x) * 4u;
            char ch = k_arrow[y][x];
            if (ch == 'X') {
                p[0] = or_; p[1] = og_; p[2] = ob_; p[3] = 255u;
            } else if (ch == 'O') {
                p[0] = fr_; p[1] = fg_; p[2] = fb_; p[3] = 255u;
            }
        }
    }
    CtrlHeader *hdr = (CtrlHeader *)g->ctrl_map;
    hdr->cursor_w = 20u;
    hdr->cursor_h = 20u;
    hdr->cursor_xhot = 1u;
    hdr->cursor_yhot = 1u;
    hdr->cursor_visible = 1u;
    hdr->cursor_seq = ++g->cursor_seq;
    g->cursor_is_default = true;
    if (notify_hwc) ship_cursor_shape_packet(g);
}

/* ==================== R7: REGISTERED-RANGE SIGBUS RECOVERY ====================
 *
 * R1/V1 close the create_pool/resize declared-size holes, but a client keeps
 * its own fd to the pool file and can ftruncate() it AFTER the compositor
 * verified and mapped it — the mapping then extends past the real EOF and
 * the first pool read SIGBUSes, killing the whole single-threaded compositor
 * and every client with it (the N3 impact class; weston installs the same
 * class of defense). Every client-shared mapping — shm pools and the
 * per-commit dmabuf maps — is registered here. A SIGBUS inside a registered
 * range while a guard is armed recovers via siglongjmp to the innermost
 * guard, which closes the offending client and unwinds normally. A SIGBUS
 * anywhere else, or with no guard armed, is a real bug and dies loudly
 * (SIG_DFL; returning re-executes the faulting instruction).
 *
 * All shared-memory reads happen on this single thread, so the registry and
 * the guard stack need no locking; the handler only reads them from signal
 * context. Guard nesting is bounded by composite_surface_and_subsurfaces'
 * own depth cap (4) plus the leaf sites, so 16 slots are ample. */
static void wl_close_client(Comp *g, int ci); /* R7 recovery (definition in Part D) */

#define R7_GUARD_MAX_DEPTH 16

typedef struct {
    const uint8_t *base;
    size_t len;
    int ci;
    int live;
} R7Range;

static R7Range g_r7_ranges[WL_MAX_CLIENTS * WL_MAX_POOLS + WL_MAX_SURFACES + 64]; /* R14 (CW-9): +64 headroom over the exact worst-case load (a full table silently skipped registration and re-enabled the pre-R7 whole-compositor SIGBUS) */
static sigjmp_buf g_r7_jmp[R7_GUARD_MAX_DEPTH];
static volatile sig_atomic_t g_r7_depth = 0;
static volatile sig_atomic_t g_r7_hit_ci = -1;

static void r7_range_add(const void *base, size_t len, int ci) {
    if (!base || len == 0) return;
    const size_t n = sizeof(g_r7_ranges) / sizeof(g_r7_ranges[0]);
    for (size_t i = 0; i < n; i++) {
        if (!g_r7_ranges[i].live) {
            g_r7_ranges[i].base = (const uint8_t *)base;
            g_r7_ranges[i].len = len;
            g_r7_ranges[i].ci = ci;
            g_r7_ranges[i].live = 1;
            return;
        }
    }
    /* Unreachable in practice (live pools + one dmabuf map per composite
     * level sit far below the table size): drop the registration rather
     * than fail the map — reads of this mapping then fault loudly if the
     * client truncates it, exactly like the pre-R7 behavior. */
}

static void r7_range_del(const void *base, size_t len) {
    if (!base) return;
    const size_t n = sizeof(g_r7_ranges) / sizeof(g_r7_ranges[0]);
    for (size_t i = 0; i < n; i++) {
        if (g_r7_ranges[i].live &&
            g_r7_ranges[i].base == (const uint8_t *)base &&
            g_r7_ranges[i].len == len) {
            g_r7_ranges[i].live = 0;
            return;
        }
    }
}

static void r7_sigbus_handler(int sig, siginfo_t *si, void *uctx) {
    (void)uctx;
    if (g_r7_depth > 0) {
        uintptr_t a = (uintptr_t)si->si_addr;
        const size_t n = sizeof(g_r7_ranges) / sizeof(g_r7_ranges[0]);
        for (size_t i = 0; i < n; i++) {
            R7Range *r = &g_r7_ranges[i];
            if (r->live && a >= (uintptr_t)r->base &&
                a - (uintptr_t)r->base < (uintptr_t)r->len) {
                g_r7_hit_ci = r->ci;
                siglongjmp(g_r7_jmp[g_r7_depth - 1], 1);
            }
        }
    }
    /* Not a registered client mapping, or no guard armed: a real bug.
     * Restore the default disposition and return — the faulting
     * instruction re-executes and the process dies loudly. */
    signal(sig, SIG_DFL);
}

static void r7_install(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = r7_sigbus_handler;
    sa.sa_flags = SA_SIGINFO;
    sigemptyset(&sa.sa_mask);
    if (sigaction(SIGBUS, &sa, NULL) != 0) {
        wlog("R7_SIGBUS_INSTALL_FAILED errno=%d", errno);
    }
}

/* Runs in NORMAL context after siglongjmp (sigsetjmp was taken with
 * savesigs=1, so the signal mask is restored). Closes the client whose
 * mapping was yanked out from under the read. */
static void r7_recover(Comp *g, int ci) {
    int hit = (int)g_r7_hit_ci;
    g_r7_hit_ci = -1;
    wlog("SHM_SIGBUS ci=%d (client mapping truncated mid-read)", hit);
    if (hit >= 0 && hit < WL_MAX_CLIENTS) wl_close_client(g, hit);
    (void)ci;
}

/* Standard guard shape at each read site (explicit, no macro, so every
 * recovery path is reviewable in place):
 *
 *     if (sigsetjmp(g_r7_jmp[g_r7_depth], savesigs=1) == 0) {
 *         g_r7_depth++;
 *         ... reads of client-shared memory ...
 *         g_r7_depth--;
 *     } else {
 *         g_r7_depth--;
 *         r7_recover(g, ci);
 *         return;   (per-site)
 *     }
 */

static void upload_wl_cursor_surface(Comp *g, WlClient *c, int surf_idx, int32_t xhot, int32_t yhot) {
    if (!g->ctrl_map) return;
    if (surf_idx < 0 || surf_idx >= WL_MAX_SURFACES) {
        load_default_cursor_sprite(g, true);
        return;
    }
    WlSurface *s = &c->surfaces[surf_idx];
    if (!s->in_use || s->committed_buf_idx < 0 || s->committed_buf_idx >= WL_MAX_BUFFERS) {
        load_default_cursor_sprite(g, true);
        return;
    }
    WlBuffer *b = &c->buffers[s->committed_buf_idx];
    if (!b->in_use || b->is_dmabuf || b->pool_idx < 0 || b->pool_idx >= WL_MAX_POOLS ||
        b->width <= 0 || b->height <= 0 || b->stride <= 0) {
        load_default_cursor_sprite(g, true);
        return;
    }
    WlShmPool *pool = &c->pools[b->pool_idx];
    if (!pool->in_use || !pool->base) {
        load_default_cursor_sprite(g, true);
        return;
    }
    /* D1 defense: same geometry re-check the blit path applies */
    if (b->stride <= 0 || (uint64_t)b->offset > (uint64_t)pool->size ||
        (uint64_t)b->stride < (uint64_t)b->width * 4ull) {
        load_default_cursor_sprite(g, true);
        return;
    }
    size_t need = (size_t)b->offset + (size_t)b->stride * (size_t)b->height;
    if (need > pool->size) {
        load_default_cursor_sprite(g, true);
        return;
    }
    size_t src_cap = pool->size - (size_t)b->offset;
    uint32_t row_cols = (uint32_t)b->stride / 4u;
    uint32_t cw = (uint32_t)((b->width > (int32_t)CURSOR_MAX_DIM) ? (int32_t)CURSOR_MAX_DIM : b->width);
    uint32_t ch = (uint32_t)((b->height > (int32_t)CURSOR_MAX_DIM) ? (int32_t)CURSOR_MAX_DIM : b->height);
    if (cw > row_cols) cw = row_cols; /* D1 defense: never exceed the row pitch */
    const uint8_t *src = (const uint8_t *)pool->base + b->offset;
    uint8_t *dst = g->ctrl_map + CURSOR_OFFSET;
    volatile bool any_visible_px = false;
    /* R7: volatile so the values survive the sigsetjmp below (-Wclobbered):
     * they are only read on the normal path, but the compiler must keep them
     * in memory rather than registers across the setjmp. */
    volatile int32_t hot_x = xhot, hot_y = yhot;

    /* R7: the client can ftruncate its own pool fd under this mapping at any
     * moment — guard the read. */
    if (sigsetjmp(g_r7_jmp[g_r7_depth], 1) == 0) {
        g_r7_depth++;
        for (uint32_t y = 0; y < ch; y++) {
            size_t row_off = (size_t)y * (size_t)b->stride;
            if (row_off >= src_cap) break; /* D1 defense: past mapping */
            size_t row_avail = src_cap - row_off;
            uint32_t row_px = cw;
            if ((size_t)row_px * 4u > row_avail) row_px = (uint32_t)(row_avail / 4u);
            const uint8_t *sr = src + row_off;
            uint8_t *dr = dst + (size_t)y * cw * 4u;
            for (uint32_t x = 0; x < row_px; x++) {
                uint8_t sb = sr[x * 4u + 0];
                uint8_t sg = sr[x * 4u + 1];
                uint8_t sr_c = sr[x * 4u + 2];
                uint8_t sa = (b->format == WL_SHM_XRGB8888) ? 255u : sr[x * 4u + 3];
                dr[x * 4u + 0] = sr_c; /* BGRA -> RGBA for cursor_sc */
                dr[x * 4u + 1] = sg;
                dr[x * 4u + 2] = sb;
                dr[x * 4u + 3] = sa;
                if (sa > 20u) any_visible_px = true;
            }
        }
        g_r7_depth--;
    } else {
        g_r7_depth--;
        r7_recover(g, (int)(c - g->clients));
        load_default_cursor_sprite(g, true);
        return;
    }
    if (!any_visible_px) {
        load_default_cursor_sprite(g, true);
        return;
    }
    if (hot_x < 0) hot_x = 0;
    if (hot_y < 0) hot_y = 0;
    if ((uint32_t)hot_x >= cw) hot_x = (int32_t)(cw - 1u);
    if ((uint32_t)hot_y >= ch) hot_y = (int32_t)(ch - 1u);

    CtrlHeader *hdr = (CtrlHeader *)g->ctrl_map;
    hdr->cursor_w = cw;
    hdr->cursor_h = ch;
    hdr->cursor_xhot = (uint32_t)hot_x;
    hdr->cursor_yhot = (uint32_t)hot_y;
    hdr->cursor_visible = 1u;
    hdr->cursor_seq = ++g->cursor_seq;
    g->cursor_is_default = false;

    ship_cursor_shape_packet(g); /* R14 (CW-12): shared ship path + seq tracking */
}

/* ==================== APPLICATION LAUNCHER (.desktop PARSER) & PLANK PINS ==================== */
static bool is_known_x11_only_binary(const char *bin) {
    if (!bin || !bin[0]) return false;
    const char *base = strrchr(bin, '/');
    base = base ? (base + 1) : bin;
    static const char *k_x11_bins[] = {
        "xterm", "uxterm", "xclock", "xeyes", "xcalc", "xpdf", "xmag", "xedit",
        "rxvt", "urxvt", "st", "xboard", "xv", "gimp-2.10", NULL
    };
    for (int i = 0; k_x11_bins[i]; i++) {
        if (strcasecmp(base, k_x11_bins[i]) == 0) return true;
    }
    return false;
}

static AppIconKind classify_app_icon(const char *name, const char *exec_cmd, const char *cat, bool wayland_ok) {
    if (!wayland_ok) return ICON_X11;
    if (strstr(exec_cmd, "foot") || strstr(exec_cmd, "term") || strstr(name, "Terminal") || strstr(name, "Foot")) return ICON_TERMINAL;
    if (strstr(exec_cmd, "thunar") || strstr(exec_cmd, "caja") || strstr(exec_cmd, "pcmanfm") ||
        strstr(exec_cmd, "dolphin") || strstr(exec_cmd, "nautilus") || strcasecmp(cat, "Files") == 0) return ICON_FILES;
    if (strstr(exec_cmd, "htop") || strstr(exec_cmd, "btop") || strstr(name, "Monitor") || strstr(name, "monitor")) return ICON_MONITOR;
    if (strstr(exec_cmd, "kdenlive") || strstr(exec_cmd, "vlc") || strstr(exec_cmd, "mpv") ||
        strstr(exec_cmd, "gimp") || strstr(exec_cmd, "blender") || strcasecmp(cat, "Media") == 0) return ICON_MEDIA;
    if (strstr(exec_cmd, "firefox") || strstr(exec_cmd, "chromium") || strstr(exec_cmd, "epiphany") || strcasecmp(cat, "Web") == 0) return ICON_WEB;
    if (strcasecmp(cat, "Development") == 0 || strstr(exec_cmd, "code") || strstr(exec_cmd, "kate") || strstr(exec_cmd, "mousepad")) return ICON_DEV;
    return ICON_GENERIC;
}

static void add_launcher_app_full(
    Comp *g, const char *name, const char *exec_cmd, const char *cat,
    const char *subtitle, AppIconKind icon, bool wayland_ok
) {
    if (g->app_count >= MAX_LAUNCHER_APPS || !name[0] || !exec_cmd[0]) return;
    for (int i = 0; i < g->app_count; i++) {
        if (strcasecmp(g->apps[i].name, name) == 0) return;
    }
    LauncherApp *a = &g->apps[g->app_count++];
    memset(a, 0, sizeof(*a));
    snprintf(a->name, sizeof(a->name), "%s", name);
    snprintf(a->exec_cmd, sizeof(a->exec_cmd), "%s", exec_cmd);
    snprintf(a->category, sizeof(a->category), "%s", cat && cat[0] ? cat : "Utilities");
    a->wayland_ok = wayland_ok;
    a->icon = icon;
    if (!wayland_ok) {
        snprintf(a->subtitle, sizeof(a->subtitle), "Needs Thin or Fat");
    } else if (subtitle && subtitle[0]) {
        snprintf(a->subtitle, sizeof(a->subtitle), "%.47s", subtitle);
    } else {
        snprintf(a->subtitle, sizeof(a->subtitle), "Wayland · %.23s", (cat && cat[0]) ? cat : "Utilities");
    }
}

static bool bin_exists(const char *cmd) {
    char path[256];
    static const char *dirs[4] = { "/usr/local/bin", "/usr/bin", "/bin", "/usr/games" };
    for (int i = 0; i < 4; i++) {
        snprintf(path, sizeof(path), "%s/%s", dirs[i], cmd);
        if (access(path, X_OK) == 0) return true;
    }
    return false;
}

static void strip_desktop_exec_codes(const char *in, char *out, size_t cap) {
    size_t o = 0;
    for (size_t i = 0; in[i] && o + 1 < cap; i++) {
        if (in[i] == '%' && in[i + 1]) {
            i++;
            continue;
        }
        out[o++] = in[i];
    }
    while (o > 0 && isspace((unsigned char)out[o - 1])) o--;
    out[o] = '\0';
}

static void scan_desktop_dir(Comp *g, const char *dirpath) {
    DIR *d = opendir(dirpath);
    if (!d) return;
    struct dirent *de;
    while ((de = readdir(d)) != NULL && g->app_count < MAX_LAUNCHER_APPS) {
        size_t nl = strlen(de->d_name);
        if (nl < 9 || strcmp(de->d_name + nl - 8, ".desktop") != 0) continue;
        char fp[512];
        snprintf(fp, sizeof(fp), "%s/%s", dirpath, de->d_name);
        FILE *f = fopen(fp, "r");
        if (!f) continue;
        bool in_entry = false, no_display = false, is_app = false, is_term = false, x11_only = false;
        char name[64] = {0}, exec_raw[256] = {0}, cat[32] = "Utilities";
        char line[512];
        while (fgets(line, sizeof(line), f)) {
            size_t l = strlen(line);
            while (l > 0 && (line[l - 1] == '\n' || line[l - 1] == '\r')) line[--l] = '\0';
            if (line[0] == '[') {
                in_entry = (strcmp(line, "[Desktop Entry]") == 0);
                continue;
            }
            if (!in_entry) continue;
            if (strncmp(line, "Type=Application", 16) == 0) is_app = true;
            else if (strncmp(line, "NoDisplay=true", 14) == 0 || strncmp(line, "Hidden=true", 11) == 0) no_display = true;
            else if (strncmp(line, "Terminal=true", 13) == 0) is_term = true;
            else if (strncmp(line, "X-Entropic-X11Only=true", 23) == 0) x11_only = true;
            else if (strncmp(line, "Name=", 5) == 0 && !name[0]) snprintf(name, sizeof(name), "%.63s", line + 5);
            else if (strncmp(line, "Exec=", 5) == 0 && !exec_raw[0]) snprintf(exec_raw, sizeof(exec_raw), "%.255s", line + 5);
            else if (strncmp(line, "Categories=", 11) == 0) {
                if (strstr(line, "AudioVideo") || strstr(line, "Video") || strstr(line, "Graphics")) snprintf(cat, sizeof(cat), "Media");
                else if (strstr(line, "FileManager")) snprintf(cat, sizeof(cat), "Files");
                else if (strstr(line, "Network") || strstr(line, "WebBrowser")) snprintf(cat, sizeof(cat), "Web");
                else if (strstr(line, "Development")) snprintf(cat, sizeof(cat), "Development");
                else if (strstr(line, "System") || strstr(line, "Terminal")) snprintf(cat, sizeof(cat), "System");
                else snprintf(cat, sizeof(cat), "Utilities");
            }
        }
        fclose(f);
        if (is_app && !no_display && !is_term && name[0] && exec_raw[0]) {
            char clean[192];
            strip_desktop_exec_codes(exec_raw, clean, sizeof(clean));
            char bin[128] = {0};
            const char *p = clean;
            while (*p && isspace((unsigned char)*p)) p++;
            if (*p == '"') p++;
            size_t bi = 0;
            while (p[bi] && !isspace((unsigned char)p[bi]) && p[bi] != '"' && bi + 1 < sizeof(bin)) {
                bin[bi] = p[bi]; bi++;
            }
            bin[bi] = '\0';
            if (bin[0] == '/' ? (access(bin, X_OK) == 0) : bin_exists(bin)) {
                bool wl_ok = !x11_only && !is_known_x11_only_binary(bin);
                AppIconKind ik = classify_app_icon(name, clean, cat, wl_ok);
                add_launcher_app_full(g, name, clean, cat, NULL, ik, wl_ok);
            }
        }
    }
    closedir(d);
}

static bool is_app_pinned(const Comp *g, int app_idx) {
    for (int i = 0; i < g->dock_pinned_count; i++) {
        if (g->dock_pinned[i] == app_idx) return true;
    }
    return false;
}

static void toggle_dock_pin(Comp *g, int app_idx) {
    if (app_idx < 0 || app_idx >= g->app_count || !g->apps[app_idx].wayland_ok) return;
    for (int i = 0; i < g->dock_pinned_count; i++) {
        if (g->dock_pinned[i] == app_idx) {
            for (int j = i; j + 1 < g->dock_pinned_count; j++) g->dock_pinned[j] = g->dock_pinned[j + 1];
            g->dock_pinned_count--;
            mark_dirty_full(g);
            return;
        }
    }
    if (g->dock_pinned_count < MAX_DOCK_PINNED) {
        g->dock_pinned[g->dock_pinned_count++] = app_idx;
        mark_dirty_full(g);
    }
}

static void datum_init_default_dock(Comp *g) {
    g->dock_pinned_count = 0;
    for (int i = 0; i < g->app_count && g->dock_pinned_count < 4; i++) {
        if (g->apps[i].wayland_ok) {
            g->dock_pinned[g->dock_pinned_count++] = i;
        }
    }
}

static void populate_launcher_apps(Comp *g) {
    /* Preserve previously pinned command names across catalog rescans */
    char prev_pins[MAX_DOCK_PINNED][192];
    int prev_pin_cnt = g->dock_pinned_count;
    for (int i = 0; i < prev_pin_cnt && i < MAX_DOCK_PINNED; i++) {
        int ai = g->dock_pinned[i];
        if (ai >= 0 && ai < g->app_count) snprintf(prev_pins[i], sizeof(prev_pins[i]), "%s", g->apps[ai].exec_cmd);
        else prev_pins[i][0] = '\0';
    }

    g->app_count = 0;
    /* Priority Wayland-first items (only if installed!) */
    if (bin_exists("foot"))                add_launcher_app_full(g, "Foot terminal", "foot", "System", "Wayland · foot", ICON_TERMINAL, true);
    else if (bin_exists("xfce4-terminal")) add_launcher_app_full(g, "Terminal", "xfce4-terminal", "System", "GTK3 · Wayland", ICON_TERMINAL, true);
    else if (bin_exists("mate-terminal"))  add_launcher_app_full(g, "Terminal", "mate-terminal", "System", "GTK3 · Wayland", ICON_TERMINAL, true);
    else if (bin_exists("qterminal"))      add_launcher_app_full(g, "Terminal", "qterminal", "System", "Qt · Wayland", ICON_TERMINAL, true);
    else if (bin_exists("lxterminal"))     add_launcher_app_full(g, "Terminal", "lxterminal", "System", "GTK3 · Wayland", ICON_TERMINAL, true);

    if (bin_exists("thunar"))          add_launcher_app_full(g, "Files", "thunar", "Files", "GTK3 · Wayland", ICON_FILES, true);
    else if (bin_exists("nautilus"))   add_launcher_app_full(g, "Files", "nautilus", "Files", "GTK4 · Wayland", ICON_FILES, true);
    else if (bin_exists("pcmanfm-qt")) add_launcher_app_full(g, "Files", "pcmanfm-qt", "Files", "Qt6 · Wayland", ICON_FILES, true);
    else if (bin_exists("pcmanfm"))    add_launcher_app_full(g, "Files", "pcmanfm", "Files", "GTK3 · Wayland", ICON_FILES, true);
    else if (bin_exists("caja"))       add_launcher_app_full(g, "Files", "caja", "Files", "GTK3 · Wayland", ICON_FILES, true);
    else if (bin_exists("dolphin"))    add_launcher_app_full(g, "Files", "dolphin", "Files", "Qt6 · Wayland", ICON_FILES, true);

    if (bin_exists("kdenlive"))        add_launcher_app_full(g, "Kdenlive", "kdenlive", "Media", "Qt6 · Wayland", ICON_MEDIA, true);
    if (bin_exists("firefox-esr"))     add_launcher_app_full(g, "Firefox", "firefox-esr", "Web", "Wayland native", ICON_WEB, true);
    else if (bin_exists("firefox"))    add_launcher_app_full(g, "Firefox", "firefox", "Web", "Wayland native", ICON_WEB, true);
    else if (bin_exists("chromium"))   add_launcher_app_full(g, "Chromium", "chromium --ozone-platform=wayland --no-sandbox", "Web", "Ozone · Wayland", ICON_WEB, true);

    if (bin_exists("mousepad"))        add_launcher_app_full(g, "Mousepad", "mousepad", "Development", "GTK3 · Wayland", ICON_DEV, true);
    else if (bin_exists("kate"))       add_launcher_app_full(g, "Kate", "kate", "Development", "Qt6 · Wayland", ICON_DEV, true);
    else if (bin_exists("pluma"))      add_launcher_app_full(g, "Pluma", "pluma", "Development", "GTK3 · Wayland", ICON_DEV, true);

    if (bin_exists("blender"))         add_launcher_app_full(g, "Blender", "blender", "Media", "Wayland native", ICON_MEDIA, true);
    if (bin_exists("vlc"))             add_launcher_app_full(g, "VLC media player", "vlc", "Media", "Qt · Wayland", ICON_MEDIA, true);
    if (bin_exists("mpv"))             add_launcher_app_full(g, "MPV player", "mpv --player-operation-mode=pseudo-gui", "Media", "Wayland native", ICON_MEDIA, true);
    if (bin_exists("gimp"))            add_launcher_app_full(g, "GIMP", "gimp", "Media", "Wayland / GTK", ICON_MEDIA, true);
    if (bin_exists("xterm"))           add_launcher_app_full(g, "XTerm", "xterm", "System", "Needs Thin or Fat", ICON_X11, false);

    scan_desktop_dir(g, "/usr/share/applications");
    scan_desktop_dir(g, "/usr/local/share/applications");

    if (prev_pin_cnt > 0) {
        g->dock_pinned_count = 0;
        for (int p = 0; p < prev_pin_cnt && g->dock_pinned_count < MAX_DOCK_PINNED; p++) {
            if (!prev_pins[p][0]) continue;
            for (int i = 0; i < g->app_count; i++) {
                if (strcmp(g->apps[i].exec_cmd, prev_pins[p]) == 0 && !is_app_pinned(g, i)) {
                    g->dock_pinned[g->dock_pinned_count++] = i;
                    break;
                }
            }
        }
    }
}

/* D3: launched apps must never inherit the compositor's sockets or shm arenas */
static void close_all_fds_above_2(void) {
#ifdef __NR_close_range
    /* Linux 5.9+: one atomic sweep */
    if (syscall(__NR_close_range, 3u, ~0u, 0u) == 0) return;
#endif
    long mf = sysconf(_SC_OPEN_MAX);
    for (int fdi = 3; fdi < (int)mf; fdi++) close(fdi);
}

static void spawn_detached_app(const char *cmd) {
    if (!cmd || !cmd[0]) return;
    wlog("LAUNCH app='%s'", cmd);
    pid_t pid = fork();
    if (pid == 0) {
        setsid();
        pid_t gp = fork();
        if (gp == 0) {
            int devnull = open("/dev/null", O_RDONLY);
            if (devnull >= 0) {
                dup2(devnull, STDIN_FILENO);
                if (devnull > 2) close(devnull);
            }
            int logfd = open("/tmp/entropic/wayland-apps.log", O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
            if (logfd >= 0) {
                dup2(logfd, STDOUT_FILENO);
                dup2(logfd, STDERR_FILENO);
                if (logfd > 2) close(logfd);
            }
            /* D3: drop every compositor-owned fd (HWC + Wayland sockets, fb/ctrl arenas)
             * before exec so long-running children can't double-connect or hold arenas */
            close_all_fds_above_2();
            char full_cmd[384];
            snprintf(full_cmd, sizeof(full_cmd),
                     "[ -f /etc/profile.d/entropic-hw.sh ] && . /etc/profile.d/entropic-hw.sh; exec %s",
                     cmd);
            execl("/bin/sh", "sh", "-c", full_cmd, (char *)NULL);
            _exit(127);
        }
        _exit(0);
    } else if (pid > 0) {
        int st = 0;
        waitpid(pid, &st, 0);
    }
}

/* ==================== WAYLAND WIRE SERIALIZATION & QUEUED TX ==================== */
static void wl_close_client(Comp *g, int ci);

static void wl_flush_tx(Comp *g, int ci) {
    WlClient *c = &g->clients[ci];
    if (!c->active || c->fd < 0 || c->tx_len == 0) return;
    /* D9: bounded per-iteration writes; the POLLOUT pollfd wakes us to drain the rest */
    size_t budget = WL_TX_BUDGET;
    while (c->active && c->tx_len > 0 && budget > 0) {
        size_t chunk = c->tx_len;
        int fd = -1;
        if (c->tx_fd_n > 0) {
            if (c->tx_fd_off[0] == 0) {
                /* FD rides the first byte of this sendmsg; never send past the next FD boundary */
                fd = c->tx_fd[0];
                if (c->tx_fd_n > 1) chunk = c->tx_fd_off[1];
            } else {
                chunk = c->tx_fd_off[0];
            }
        }
        if (chunk > budget) chunk = budget;
        ssize_t n;
        if (fd >= 0) {
            struct iovec iov = { c->tx, chunk };
            struct msghdr msg;
            memset(&msg, 0, sizeof(msg));
            msg.msg_iov = &iov;
            msg.msg_iovlen = 1;
            char cbuf[CMSG_SPACE(sizeof(int))];
            memset(cbuf, 0, sizeof(cbuf));
            msg.msg_control = cbuf;
            msg.msg_controllen = sizeof(cbuf);
            struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
            cm->cmsg_level = SOL_SOCKET;
            cm->cmsg_type = SCM_RIGHTS;
            cm->cmsg_len = CMSG_LEN(sizeof(int));
            memcpy(CMSG_DATA(cm), &fd, sizeof(int));
            n = sendmsg(c->fd, &msg, MSG_NOSIGNAL | MSG_DONTWAIT);
            if (n > 0) {
                /* FD was delivered with the first byte; our copy is done */
                close(fd);
                for (int k = 1; k < c->tx_fd_n; k++) {
                    c->tx_fd[k - 1] = c->tx_fd[k];
                    c->tx_fd_off[k - 1] = c->tx_fd_off[k];
                }
                c->tx_fd_n--;
            }
        } else {
            n = send(c->fd, c->tx, chunk, MSG_NOSIGNAL | MSG_DONTWAIT);
        }
        if (n > 0) {
            /* every remaining fd attachment shifts left with the consumed bytes */
            for (int k = 0; k < c->tx_fd_n; k++) c->tx_fd_off[k] -= (size_t)n;
            size_t rem = c->tx_len - (size_t)n;
            if (rem > 0) memmove(c->tx, c->tx + n, rem);
            c->tx_len = rem;
            budget -= (size_t)n;
        } else if (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
            wl_close_client(g, ci);
            return;
        } else {
            break; /* send buffer full: wait for POLLOUT */
        }
    }
}

/* Takes ownership of attach_fd on every path (closes it once delivered or on client death). */
static void wl_send_raw(Comp *g, int ci, const void *data, size_t len, int attach_fd) {
    WlClient *c = &g->clients[ci];
    if (!c->active || c->fd < 0 || len == 0) {
        if (attach_fd >= 0) close(attach_fd);
        return;
    }

    if (attach_fd >= 0) {
        /* D9: an SCM_RIGHTS fd must land on the exact message boundary. If the socket
         * is backlogged, queue the fd pinned to its byte offset and let the POLLOUT
         * path flush it — never spin-drain on the single compositor thread. */
        if (c->tx_len == 0) {
            struct iovec iov = { (void *)data, len };
            struct msghdr msg;
            memset(&msg, 0, sizeof(msg));
            msg.msg_iov = &iov;
            msg.msg_iovlen = 1;
            char cbuf[CMSG_SPACE(sizeof(int))];
            memset(cbuf, 0, sizeof(cbuf));
            msg.msg_control = cbuf;
            msg.msg_controllen = sizeof(cbuf);
            struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
            cm->cmsg_level = SOL_SOCKET;
            cm->cmsg_type = SCM_RIGHTS;
            cm->cmsg_len = CMSG_LEN(sizeof(int));
            memcpy(CMSG_DATA(cm), &attach_fd, sizeof(int));
            ssize_t n = sendmsg(c->fd, &msg, MSG_NOSIGNAL | MSG_DONTWAIT);
            if (n == (ssize_t)len) {
                close(attach_fd);
                return;
            }
            if (n > 0) {
                /* FD delivered with the first byte; only the plain byte remainder is left */
                close(attach_fd);
                size_t rem = len - (size_t)n;
                if (rem > WL_TX_CAP) {
                    wlog("TX overflow client=%d; closing", ci);
                    wl_close_client(g, ci);
                    return;
                }
                memcpy(c->tx, (const uint8_t *)data + n, rem);
                c->tx_len = rem;
                return;
            }
            if (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
                close(attach_fd);
                wl_close_client(g, ci);
                return;
            }
            /* EAGAIN: fall through and queue data with the fd attached at offset 0 */
        }
        if (c->tx_fd_n >= WL_MAX_TX_FDS || c->tx_len + len > WL_TX_CAP) {
            /* Client severely backlogged */
            wlog("TX overflow client=%d; closing", ci);
            close(attach_fd);
            wl_close_client(g, ci);
            return;
        }
        memcpy(c->tx + c->tx_len, data, len);
        c->tx_fd[c->tx_fd_n] = attach_fd;
        c->tx_fd_off[c->tx_fd_n] = c->tx_len;
        c->tx_fd_n++;
        c->tx_len += len;
        return;
    }

    if (c->tx_len == 0) {
        ssize_t n = send(c->fd, data, len, MSG_NOSIGNAL | MSG_DONTWAIT);
        if (n == (ssize_t)len) return;
        if (n > 0) {
            data = (const uint8_t *)data + n;
            len -= (size_t)n;
        } else if (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
            wl_close_client(g, ci);
            return;
        }
    }
    if (c->tx_len + len <= WL_TX_CAP) {
        memcpy(c->tx + c->tx_len, data, len);
        c->tx_len += len;
    } else {
        /* Client severely backlogged */
        wlog("TX overflow client=%d; closing", ci);
        wl_close_client(g, ci);
    }
}

static size_t wl_put_str(uint32_t *w, const char *s) {
    uint32_t len = (uint32_t)strlen(s) + 1u;
    uint32_t words = (len + 3u) / 4u;
    w[0] = len;
    memset(&w[1], 0, words * 4u);
    memcpy(&w[1], s, len);
    return 1u + words;
}

static void wl_send_msg(Comp *g, int ci, uint32_t obj_id, uint16_t op, const uint32_t *payload, size_t words, int fd) {
    uint32_t buf[256];
    if (words + 2u > 256u) return;
    uint32_t bytes = (uint32_t)((words + 2u) * 4u);
    buf[0] = obj_id;
    buf[1] = (bytes << 16) | (uint32_t)op;
    if (words > 0 && payload) memcpy(&buf[2], payload, words * 4u);
    wl_send_raw(g, ci, buf, bytes, fd);
}

static void wl_send_global(Comp *g, int ci, uint32_t reg_id, uint32_t name, const char *iface, uint32_t ver) {
    uint32_t p[64];
    size_t idx = 0;
    p[idx++] = name;
    idx += wl_put_str(&p[idx], iface);
    p[idx++] = ver;
    wl_send_msg(g, ci, reg_id, 0, p, idx, -1);
}

static int wl_pop_fd(WlClient *c) {
    if (c->rx_fd_head == c->rx_fd_tail) return -1;
    int fd = c->rx_fds[c->rx_fd_head];
    c->rx_fd_head = (c->rx_fd_head + 1) % WL_MAX_FDS_Q;
    return fd;
}

/* Post wl_display.error(object_id, code, message) and dismiss the client.
 * Codes: 0=invalid_object 1=invalid_method 2=no_memory 3=implementation
 * (wl_shm.error codes ride the same event with the wl_shm object id). */
static void wl_post_error(Comp *g, int ci, uint32_t object_id, uint32_t code, const char *msg) {
    WlClient *c = &g->clients[ci];
    if (!c->active) return;
    uint32_t p[2 + 24];
    p[0] = object_id;
    p[1] = code;
    size_t words = 2u + wl_put_str(&p[2], (msg && msg[0]) ? msg : "protocol error");
    wl_send_msg(g, ci, 1u, 0 /* wl_display.error */, p, words, -1);
    wl_flush_tx(g, ci);
    wl_close_client(g, ci);
}

static WlObj *wl_find_obj(WlClient *c, uint32_t id) {
    for (int i = 0; i < WL_MAX_OBJECTS; i++) {
        if (c->objs[i].kind != OBJ_NONE && c->objs[i].id == id) return &c->objs[i];
    }
    return NULL;
}

static bool wl_add_obj_int(WlClient *c, uint32_t id, WlObjKind kind, int32_t aux, bool server_minted) {
    /* R10-10: ids >= 0xFF000000 are the SERVER namespace (data offers, dmabuf
     * buffers). A client-chosen new-id in that range aliases server objects —
     * wl_find_obj/wl_del_obj first-match on the wrong kind. Reject it (the object
     * stays untracked; any later use of the id hits wl_post_error and kills only
     * the offending client). Duplicate live ids are rejected for the same reason. */
    if (!server_minted && id >= 0xFF000000u) return false;
    for (int i = 0; i < WL_MAX_OBJECTS; i++) {
        if (c->objs[i].kind != OBJ_NONE && c->objs[i].id == id) return false;
    }
    for (int i = 0; i < WL_MAX_OBJECTS; i++) {
        if (c->objs[i].kind == OBJ_NONE) {
            c->objs[i].id = id;
            c->objs[i].kind = kind;
            c->objs[i].aux = aux;
            return true;
        }
    }
    return false;
}

static bool wl_add_obj(WlClient *c, uint32_t id, WlObjKind kind, int32_t aux) {
    return wl_add_obj_int(c, id, kind, aux, false);
}

static bool wl_add_obj_server(WlClient *c, uint32_t id, WlObjKind kind, int32_t aux) {
    return wl_add_obj_int(c, id, kind, aux, true);
}

static void wl_del_obj(Comp *g, int ci, uint32_t id) {
    WlClient *c = &g->clients[ci];
    for (int i = 0; i < WL_MAX_OBJECTS; i++) {
        if (c->objs[i].kind != OBJ_NONE && c->objs[i].id == id) {
            c->objs[i].kind = OBJ_NONE;
            c->objs[i].id = 0;
            c->objs[i].aux = -1;
            if (id < 0xFF000000u) {
                uint32_t p[1] = { id };
                wl_send_msg(g, ci, 1u, 1 /* delete_id */, p, 1, -1);
            }
            return;
        }
    }
}

static void wl_send_output(Comp *g, int ci, uint32_t out_id) {
    uint32_t p[64];
    size_t idx = 0;
    p[idx++] = 0; p[idx++] = 0;
    p[idx++] = g->fb_w / 4u; p[idx++] = g->fb_h / 4u;
    p[idx++] = 0;
    idx += wl_put_str(&p[idx], "Entropic");
    idx += wl_put_str(&p[idx], "HWC-Wayland");
    p[idx++] = 0;
    wl_send_msg(g, ci, out_id, 0 /* geometry */, p, idx, -1);

    uint32_t m[4] = { 3u, g->fb_w, g->fb_h, (uint32_t)(g->refresh_hz * 1000) };
    wl_send_msg(g, ci, out_id, 1 /* mode */, m, 4, -1);

    uint32_t sc[1] = { 1u };
    wl_send_msg(g, ci, out_id, 3 /* scale */, sc, 1, -1);
    wl_send_msg(g, ci, out_id, 2 /* done */, NULL, 0, -1);
}

static void wl_configure_toplevel(Comp *g, int ci, int si, int32_t req_w, int32_t req_h) {
    WlClient *c = &g->clients[ci];
    WlSurface *s = &c->surfaces[si];
    if (!s->in_use || s->xdg_toplevel_id == 0 || s->xdg_surf_id == 0) return;

    if (s->xdg_deco_id != 0) {
        uint32_t dm[1] = { 2u /* ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE */ };
        wl_send_msg(g, ci, s->xdg_deco_id, 0 /* configure */, dm, 1, -1);
        s->has_ssd = true;
    }

    uint32_t states[4];
    uint32_t nst = 0;
    if (s->is_maximized)  states[nst++] = 1u; /* maximized */
    if (s->is_fullscreen) states[nst++] = 2u; /* fullscreen */
    if (g->drag_mode == DRAG_RESIZE && g->drag_ci == ci && g->drag_si == si) states[nst++] = 3u; /* resizing */
    if (g->active_win_ci == ci && g->active_win_si == si) states[nst++] = 4u; /* activated */

    uint32_t p[10];
    p[0] = (uint32_t)(req_w > 0 ? req_w : 0);
    p[1] = (uint32_t)(req_h > 0 ? req_h : 0);
    p[2] = nst * 4u;
    for (uint32_t i = 0; i < nst; i++) p[3 + i] = states[i];
    wl_send_msg(g, ci, s->xdg_toplevel_id, 0 /* configure */, p, 3u + nst, -1);

    uint32_t sp[1] = { ++c->next_serial };
    wl_send_msg(g, ci, s->xdg_surf_id, 0 /* configure */, sp, 1, -1);
    s->configured = true;
}

static void wl_set_keyboard_focus(Comp *g, int new_ci, int new_si) {
    int old_ci = g->kbd_ci;
    if (old_ci >= 0 && old_ci < WL_MAX_CLIENTS) {
        WlClient *oc = &g->clients[old_ci];
        if (oc->active && oc->kbd_entered && oc->keyboard_id != 0 && oc->focused_surf_id != 0) {
            if (old_ci != new_ci || new_si < 0 || oc->focused_surf_id != g->clients[new_ci].surfaces[new_si].obj_id) {
                uint32_t lp[2] = { ++oc->next_serial, oc->focused_surf_id };
                wl_send_msg(g, old_ci, oc->keyboard_id, 2 /* leave */, lp, 2, -1);
                oc->kbd_entered = false;
            }
        }
    }
    int prev_aci = g->active_win_ci;
    int prev_asi = g->active_win_si;
    g->kbd_ci = new_ci;
    g->active_win_ci = new_ci;
    g->active_win_si = new_si;

    if (prev_aci >= 0 && prev_asi >= 0 && (prev_aci != new_ci || prev_asi != new_si)) {
        WlClient *pc = &g->clients[prev_aci];
        if (pc->active && pc->surfaces[prev_asi].in_use && pc->surfaces[prev_asi].xdg_toplevel_id != 0) {
            wl_configure_toplevel(g, prev_aci, prev_asi, pc->surfaces[prev_asi].w, pc->surfaces[prev_asi].h);
        }
    }

    if (new_ci >= 0 && new_si >= 0 && g->clients[new_ci].active) {
        WlClient *nc = &g->clients[new_ci];
        WlSurface *ns = &nc->surfaces[new_si];
        ns->z_order = ++g->z_counter;
        ns->is_minimized = false;
        nc->focused_surf_id = ns->obj_id;
        if (nc->keyboard_id != 0 && !nc->kbd_entered) {
            uint32_t ep[3] = { ++nc->next_serial, ns->obj_id, 0u /* empty keys array */ };
            wl_send_msg(g, new_ci, nc->keyboard_id, 1 /* enter */, ep, 3, -1);
            uint32_t mp[5] = { ++nc->next_serial, g->kbd_mods, 0u, g->kbd_mods_locked, 0u };
            wl_send_msg(g, new_ci, nc->keyboard_id, 4 /* modifiers */, mp, 5, -1);
            nc->kbd_entered = true;
        }
        if (ns->xdg_toplevel_id != 0 && ns->configured && ns->mapped && ns->w > 0 && ns->h > 0) {
            wl_configure_toplevel(g, new_ci, new_si, ns->w, ns->h);
        }
    }
    mark_dirty_full(g);
}

/* ==================== 2D DATUM PRIMITIVES & ANTI-ALIASED FONT ENGINE ==================== */
static void wl_focus_next_topmost(Comp *g);

static void set_clip(Comp *g, int32_t x, int32_t y, int32_t w, int32_t h) {
    if (x < 0) { w += x; x = 0; }
    if (y < 0) { h += y; y = 0; }
    int32_t x1 = x + w, y1 = y + h;
    if (x1 > (int32_t)g->fb_w) x1 = (int32_t)g->fb_w;
    if (y1 > (int32_t)g->fb_h) y1 = (int32_t)g->fb_h;
    if (x1 < x) x1 = x;
    if (y1 < y) y1 = y;
    g->clip_x0 = x; g->clip_y0 = y;
    g->clip_x1 = x1; g->clip_y1 = y1;
}

static void reset_clip(Comp *g) {
    g->clip_x0 = 0; g->clip_y0 = 0;
    g->clip_x1 = (int32_t)g->fb_w;
    g->clip_y1 = (int32_t)g->fb_h;
}

static inline void put_px_blend(Comp *g, int32_t x, int32_t y, uint32_t argb) {
    if (!g->fb_px || x < g->clip_x0 || y < g->clip_y0 || x >= g->clip_x1 || y >= g->clip_y1) return;
    uint32_t *dst = &g->fb_px[(size_t)y * g->fb_w + (size_t)x];
    *dst = datum_blend_bgrx(*dst, argb);
}

static void fill_rect(Comp *g, int32_t x, int32_t y, int32_t w, int32_t h, uint32_t bgrx) {
    if (!g->fb_px || w <= 0 || h <= 0) return;
    int32_t x0 = (x < g->clip_x0) ? g->clip_x0 : x;
    int32_t y0 = (y < g->clip_y0) ? g->clip_y0 : y;
    int32_t x1 = (x + w > g->clip_x1) ? g->clip_x1 : (x + w);
    int32_t y1 = (y + h > g->clip_y1) ? g->clip_y1 : (y + h);
    if (x1 <= x0 || y1 <= y0) return;
    uint32_t a = (bgrx >> 24) & 0xFFu;
    if (a != 255u) {
        for (int32_t ry = y0; ry < y1; ry++) {
            uint32_t *row = g->fb_px + (size_t)ry * g->fb_w;
            for (int32_t rx = x0; rx < x1; rx++) row[rx] = datum_blend_bgrx(row[rx], bgrx);
        }
        return;
    }
    uint32_t cw = (uint32_t)(x1 - x0);
#if defined(__aarch64__)
    uint32x4_t v = vdupq_n_u32(bgrx);
#endif
    for (int32_t ry = y0; ry < y1; ry++) {
        uint32_t *row = g->fb_px + (size_t)ry * g->fb_w + x0;
        uint32_t i = 0;
#if defined(__aarch64__)
        for (; i + 4u <= cw; i += 4u) vst1q_u32(row + i, v);
#endif
        for (; i < cw; i++) row[i] = bgrx;
    }
}

/* Corner mask bits: 1=TL, 2=TR, 4=BL, 8=BR. Radius strictly clamped <= 4dp (DATUM law). */
static void fill_round_rect_mask(Comp *g, int32_t x, int32_t y, int32_t w, int32_t h, int32_t r_px, uint32_t mask, uint32_t col) {
    if (w <= 0 || h <= 0) return;
    int32_t r = datum_clamp_radius_px(r_px, g->ui_density);
    if (r * 2 > w) r = w / 2;
    if (r * 2 > h) r = h / 2;
    if (r <= 0 || mask == 0u) {
        fill_rect(g, x, y, w, h, col);
        return;
    }
    for (int32_t dy = 0; dy < h; dy++) {
        int32_t xl = 0, xr = w;
        if (dy < r) {
            int32_t d = r - 1 - dy;
            int32_t cut = r - (int32_t)sqrtf((float)(r * r - d * d) + 0.25f);
            if (cut < 0) cut = 0;
            if (mask & 1u) xl = cut;
            if (mask & 2u) xr = w - cut;
        } else if (dy >= h - r) {
            int32_t d = dy - (h - r);
            int32_t cut = r - (int32_t)sqrtf((float)(r * r - d * d) + 0.25f);
            if (cut < 0) cut = 0;
            if (mask & 4u) xl = cut;
            if (mask & 8u) xr = w - cut;
        }
        if (xr > xl) fill_rect(g, x + xl, y + dy, xr - xl, 1, col);
    }
}

static void draw_rect_outline(Comp *g, int32_t x, int32_t y, int32_t w, int32_t h, uint32_t col) {
    if (w <= 0 || h <= 0) return;
    fill_rect(g, x, y, w, 1, col);
    fill_rect(g, x, y + h - 1, w, 1, col);
    fill_rect(g, x, y, 1, h, col);
    fill_rect(g, x + w - 1, y, 1, h, col);
}

static void draw_line_px(Comp *g, int32_t x0, int32_t y0, int32_t x1, int32_t y1, uint32_t col) {
    int32_t dx = abs(x1 - x0), sx = (x0 < x1) ? 1 : -1;
    int32_t dy = -abs(y1 - y0), sy = (y0 < y1) ? 1 : -1;
    int32_t err = dx + dy;
    for (;;) {
        put_px_blend(g, x0, y0, col);
        if (x0 == x1 && y0 == y1) break;
        int32_t e2 = 2 * err;
        if (e2 >= dy) { err += dy; x0 += sx; }
        if (e2 <= dx) { err += dx; y0 += sy; }
    }
}

/* Crisp 8-bit anti-aliased TrueType glyph atlas renderer (replaces legacy 5x7 font). */
static void draw_text_atlas(Comp *g, const DatumFontAtlas *font, int32_t x, int32_t y_base, const char *utf8, uint32_t fg, int32_t max_px) {
    if (!g->fb_px || !font || !utf8 || !utf8[0]) return;
    if (max_px > 0 && datum_font_measure_utf8(font, utf8) <= max_px) {
        max_px = 0;
    }
    int32_t pen = x;
    int32_t ellip_w = (max_px > 0) ? datum_font_measure_utf8(font, "...") : 0;
    const char *p = utf8;
    uint32_t cp;
    while ((cp = datum_utf8_next(&p)) != 0u) {
        const DatumGlyph *gl = datum_font_find_glyph(font, cp);
        if (!gl) continue;
        if (max_px > 0) {
            bool has_more = (*p != '\0');
            if (has_more && (pen - x) + gl->advance + ellip_w > max_px && max_px > ellip_w) {
                draw_text_atlas(g, font, pen, y_base, "...", fg, 0);
                break;
            }
            if (!has_more && (pen - x) + gl->advance > max_px) {
                break;
            }
        }
        const uint8_t *bm = &k_datum_font_alpha_pool[gl->bitmap_offset];
        for (int row = 0; row < (int)gl->height; row++) {
            int32_t py = y_base + gl->yoff + row;
            if (py < g->clip_y0 || py >= g->clip_y1) continue;
            uint32_t *fb_row = g->fb_px + (size_t)py * g->fb_w;
            const uint8_t *bm_row = bm + (size_t)row * (size_t)gl->width;
            for (int col = 0; col < (int)gl->width; col++) {
                uint8_t a = bm_row[col];
                if (a == 0u) continue;
                int32_t px = pen + gl->xoff + col;
                if (px >= g->clip_x0 && px < g->clip_x1) {
                    fb_row[px] = datum_blend_alpha_bgrx(fb_row[px], fg, a);
                }
            }
        }
        pen += gl->advance;
    }
}

static int32_t text_center_baseline(const DatumFontAtlas *font, int32_t rect_y, int32_t rect_h) {
    return rect_y + (rect_h + font->ascent - font->descent) / 2;
}

/* ==================== MONOCHROME HAIRLINE ICONS (INK / INK_SECONDARY ONLY) ==================== */
static void draw_icon_network(Comp *g, int32_t cx, int32_t cy, int32_t sz, uint32_t col, bool online) {
    int32_t w1 = sz / 5, w2 = (sz * 2) / 5, w3 = (sz * 3) / 5;
    int32_t y_bot = cy + sz / 3;
    fill_rect(g, cx - 1, y_bot - 1, 3, 3, col);
    fill_rect(g, cx - w1, y_bot - sz / 4, w1 * 2 + 1, 1, col);
    fill_rect(g, cx - w2, y_bot - (sz * 2) / 4, w2 * 2 + 1, 1, col);
    fill_rect(g, cx - w3, y_bot - (sz * 3) / 4, w3 * 2 + 1, 1, col);
    if (!online) {
        draw_line_px(g, cx - sz / 2, cy - sz / 2, cx + sz / 2, cy + sz / 2, col);
    }
}

static void draw_icon_sound(Comp *g, int32_t cx, int32_t cy, int32_t sz, uint32_t col, bool muted) {
    int32_t s = sz / 2;
    draw_rect_outline(g, cx - s, cy - s / 2, s / 2 + 2, s, col);
    draw_line_px(g, cx - s / 2 + 1, cy - s / 2, cx + 1, cy - s + 1, col);
    draw_line_px(g, cx + 1, cy - s + 1, cx + 1, cy + s - 1, col);
    draw_line_px(g, cx - s / 2 + 1, cy + s / 2 - 1, cx + 1, cy + s - 1, col);
    if (muted) {
        draw_line_px(g, cx + 4, cy - 3, cx + s, cy + 3, col);
        draw_line_px(g, cx + s, cy - 3, cx + 4, cy + 3, col);
    } else {
        fill_rect(g, cx + 4, cy - s / 2, 1, s, col);
        fill_rect(g, cx + 7, cy - (s * 3) / 4, 1, (s * 3) / 2, col);
    }
}

static void draw_icon_battery(Comp *g, int32_t cx, int32_t cy, int32_t sz, uint32_t col, int pct) {
    int32_t bw = sz + 2, bh = (sz * 5) / 8;
    if (bh < 8) bh = 8;
    int32_t x = cx - bw / 2 - 1, y = cy - bh / 2;
    draw_rect_outline(g, x, y, bw, bh, col);
    fill_rect(g, x + bw, cy - bh / 4, 2, bh / 2, col);
    int p = (pct < 0) ? 75 : pct;
    if (p > 100) p = 100;
    int32_t inner_w = bw - 4;
    int32_t fill_w = (inner_w * p) / 100;
    if (fill_w < 1 && p > 0) fill_w = 1;
    fill_rect(g, x + 2, y + 2, fill_w, bh - 4, col);
}

static void draw_icon_bell(Comp *g, int32_t cx, int32_t cy, int32_t sz, uint32_t col) {
    int32_t s = sz / 2;
    draw_rect_outline(g, cx - s + 2, cy - s + 2, (s - 2) * 2 + 1, sz - 5, col);
    fill_rect(g, cx - s, cy + s - 3, sz + 1, 1, col);
    fill_rect(g, cx - 1, cy + s - 1, 3, 2, col);
    fill_rect(g, cx, cy - s, 1, 2, col);
}

static void draw_icon_power(Comp *g, int32_t cx, int32_t cy, int32_t sz, uint32_t col) {
    int32_t r = sz / 2 - 1;
    if (r < 4) r = 4;
    draw_rect_outline(g, cx - r, cy - r + 2, r * 2 + 1, r * 2 - 1, col);
    fill_rect(g, cx - 2, cy - r + 2, 5, 1, datum_palette(g->is_paper)->ground);
    fill_rect(g, cx, cy - r - 1, 1, r + 1, col);
}

static void draw_icon_close(Comp *g, int32_t cx, int32_t cy, int32_t sz, uint32_t col) {
    int32_t r = sz / 2;
    draw_line_px(g, cx - r, cy - r, cx + r, cy + r, col);
    draw_line_px(g, cx + r, cy - r, cx - r, cy + r, col);
}

static void draw_icon_min(Comp *g, int32_t cx, int32_t cy, int32_t sz, uint32_t col) {
    int32_t r = sz / 2;
    fill_rect(g, cx - r, cy + r - 1, r * 2 + 1, 1, col);
}

static void draw_icon_max(Comp *g, int32_t cx, int32_t cy, int32_t sz, uint32_t col, bool maximized) {
    int32_t r = sz / 2;
    if (r < 4) r = 4;
    int32_t box = r * 2 + 1;
    int32_t x = cx - r;
    int32_t y = cy - r;
    draw_rect_outline(g, x, y, box, box, col);
    int32_t q = r - 1;
    if (q < 2) q = 2;
    if (!maximized) {
        /* ◳: top-right quadrant filled (expand to full size) */
        fill_rect(g, cx, y + 1, q + 1, q + 1, col);
    } else {
        /* ◱: bottom-left quadrant filled (restore to floating/half size) */
        fill_rect(g, x + 1, cy, q + 1, q + 1, col);
    }
}

static void draw_app_icon(Comp *g, int32_t cx, int32_t cy, int32_t sz, AppIconKind kind, uint32_t col) {
    int32_t s = sz / 2;
    if (s < 5) s = 5;
    switch (kind) {
        case ICON_DRAWER: {
            int32_t cell = (sz >= 18) ? 3 : 2;
            int32_t gap = (sz >= 18) ? 3 : 2;
            int32_t total = cell * 3 + gap * 2;
            int32_t ox = cx - total / 2;
            int32_t oy = cy - total / 2;
            for (int gy = 0; gy < 3; gy++) {
                for (int gx = 0; gx < 3; gx++) {
                    fill_rect(g, ox + gx * (cell + gap), oy + gy * (cell + gap), cell, cell, col);
                }
            }
            break;
        }
        case ICON_TERMINAL:
            draw_rect_outline(g, cx - s, cy - s + 2, s * 2 + 1, s * 2 - 3, col);
            draw_line_px(g, cx - s + 3, cy - 2, cx - 1, cy + 1, col);
            draw_line_px(g, cx - 1, cy + 1, cx - s + 3, cy + 4, col);
            fill_rect(g, cx + 1, cy + 4, s - 3, 1, col);
            break;
        case ICON_FILES:
            draw_rect_outline(g, cx - s, cy - s + 4, s * 2 + 1, s * 2 - 5, col);
            fill_rect(g, cx - s, cy - s + 2, s, 2, col);
            break;
        case ICON_MONITOR:
            draw_rect_outline(g, cx - s, cy - s + 2, s * 2 + 1, s * 2 - 3, col);
            draw_line_px(g, cx - s + 2, cy + 2, cx - 3, cy + 2, col);
            draw_line_px(g, cx - 3, cy + 2, cx - 1, cy - 3, col);
            draw_line_px(g, cx - 1, cy - 3, cx + 2, cy + 4, col);
            draw_line_px(g, cx + 2, cy + 4, cx + 4, cy, col);
            draw_line_px(g, cx + 4, cy, cx + s - 2, cy, col);
            break;
        case ICON_MEDIA:
            draw_rect_outline(g, cx - s, cy - s + 2, s * 2 + 1, s * 2 - 3, col);
            fill_rect(g, cx, cy - s + 2, 1, s * 2 - 3, col);
            draw_rect_outline(g, cx - s + 3, cy - 3, s - 5, 4, col);
            draw_rect_outline(g, cx + 3, cy + 1, s - 5, 4, col);
            break;
        case ICON_WEB:
            draw_rect_outline(g, cx - s, cy - s + 1, s * 2 + 1, s * 2 - 1, col);
            fill_rect(g, cx - s, cy, s * 2 + 1, 1, col);
            fill_rect(g, cx, cy - s + 1, 1, s * 2 - 1, col);
            break;
        case ICON_DEV:
            draw_line_px(g, cx - 3, cy - s + 3, cx - s + 1, cy, col);
            draw_line_px(g, cx - s + 1, cy, cx - 3, cy + s - 3, col);
            draw_line_px(g, cx + 3, cy - s + 3, cx + s - 1, cy, col);
            draw_line_px(g, cx + s - 1, cy, cx + 3, cy + s - 3, col);
            draw_line_px(g, cx + 1, cy - s + 2, cx - 1, cy + s - 2, col);
            break;
        case ICON_X11:
            draw_rect_outline(g, cx - s, cy - s + 2, s * 2 + 1, s * 2 - 3, col);
            draw_line_px(g, cx - 4, cy - 3, cx + 4, cy + 5, col);
            draw_line_px(g, cx + 4, cy - 3, cx - 4, cy + 5, col);
            break;
        default:
            draw_rect_outline(g, cx - s + 1, cy - s + 1, s * 2 - 1, s * 2 - 1, col);
            fill_rect(g, cx - 2, cy - 2, 5, 5, col);
            break;
    }
}

/* Part B4 neutral machined switch — NEVER vermilion (signal)! */
static void draw_datum_switch(Comp *g, const DatumMetrics *m, int32_t x, int32_t y, bool on) {
    const DatumPalette *pal = datum_palette(g->is_paper);
    int32_t sw = dpx(g, g->is_tv ? 44 : 34);
    int32_t sh = dpx(g, g->is_tv ? 24 : 18);
    uint32_t track = on ? pal->rule_active : pal->rule;
    uint32_t thumb = on ? pal->ink : pal->ink_muted;
    fill_round_rect_mask(g, x, y, sw, sh, m->r_well, 0xFu, track);
    int32_t pad = dpx(g, 3);
    int32_t tw = sh - pad * 2;
    int32_t tx = on ? (x + sw - pad - tw) : (x + pad);
    fill_rect(g, tx, y + pad, tw, tw, thumb);
}

/* Part B4/B5 machined button: max 4dp radius; primary uses ground on signal (5.06:1) */
static void draw_datum_button(Comp *g, const DatumMetrics *m, RectI r, const char *label, int style /* 0=std, 1=primary, 2=stop */) {
    const DatumPalette *pal = datum_palette(g->is_paper);
    const DatumFontAtlas *f1 = datum_font_select(1, m->use_tv_font ? 1 : 0);
    uint32_t bg = (style == 1) ? pal->signal : pal->plate;
    uint32_t fg = (style == 1) ? pal->signal_fg : (style == 2 ? pal->stop : pal->ink);
    uint32_t bd = (style == 1) ? pal->signal : (style == 2 ? pal->stop : pal->rule);
    fill_round_rect_mask(g, r.x, r.y, r.w, r.h, m->r_btn, 0xFu, bg);
    draw_rect_outline(g, r.x, r.y, r.w, r.h, bd);
    int32_t tw = datum_font_measure_utf8(f1, label);
    int32_t tx = r.x + (r.w - tw) / 2;
    if (tx < r.x + dpx(g, 6)) tx = r.x + dpx(g, 6);
    draw_text_atlas(g, f1, tx, text_center_baseline(f1, r.y, r.h), label, fg, r.w - dpx(g, 12));
}

/* ==================== PANTHEON-DATUM SHELL GEOMETRY & ACTIONS ==================== */
typedef struct {
    int ci;
    int si;
    uint64_t z;
} WinRef;

static int collect_toplevels(Comp *g, WinRef *out, int cap, bool include_minimized, int filter_ws) {
    int cnt = 0;
    for (int ci = 0; ci < WL_MAX_CLIENTS; ci++) {
        WlClient *c = &g->clients[ci];
        if (!c->active) continue;
        for (int si = 0; si < WL_MAX_SURFACES; si++) {
            WlSurface *s = &c->surfaces[si];
            if (!s->in_use || !s->mapped || s->xdg_toplevel_id == 0) continue;
            if (!include_minimized && s->is_minimized) continue;
            int ws = (s->workspace >= 1) ? s->workspace : 1;
            if (filter_ws > 0 && ws != filter_ws) continue;
            if (cnt < cap) {
                out[cnt].ci = ci;
                out[cnt].si = si;
                out[cnt].z = s->z_order;
                cnt++;
            }
        }
    }
    for (int i = 1; i < cnt; i++) {
        WinRef k = out[i];
        int j = i - 1;
        while (j >= 0 && out[j].z > k.z) { out[j + 1] = out[j]; j--; }
        out[j + 1] = k;
    }
    return cnt;
}

static bool str_icontains(const char *hay, const char *needle) {
    if (!needle || !needle[0]) return true;
    if (!hay || !hay[0]) return false;
    size_t nlen = strlen(needle);
    for (const char *p = hay; *p; p++) {
        if (strncasecmp(p, needle, nlen) == 0) return true;
    }
    return false;
}

static int collect_filtered_apps(const Comp *g, int *out_idx, int cap) {
    int cnt = 0;
    for (int i = 0; i < g->app_count && cnt < cap; i++) {
        if (str_icontains(g->apps[i].name, g->apps_query) ||
            str_icontains(g->apps[i].category, g->apps_query) ||
            str_icontains(g->apps[i].exec_cmd, g->apps_query)) {
            out_idx[cnt++] = i;
        }
    }
    return cnt;
}

static int match_window_to_app(const Comp *g, const WlSurface *s) {
    for (int i = 0; i < g->app_count; i++) {
        if (s->app_id[0] && (str_icontains(g->apps[i].exec_cmd, s->app_id) || str_icontains(s->app_id, g->apps[i].exec_cmd))) return i;
        if (s->title[0] && str_icontains(s->title, g->apps[i].name)) return i;
    }
    return -1;
}

static int build_dock_items(const Comp *g, DockEntry *out, int cap) {
    int cnt = 0;
    if (cnt < cap) {
        DockEntry *dr = &out[cnt++];
        memset(dr, 0, sizeof(*dr));
        dr->app_idx = -2; /* App Drawer toggle sentinel */
        dr->win_ci = -1; dr->win_si = -1;
        dr->icon = ICON_DRAWER;
        dr->focused = (g->active_sheet == SHEET_APPS);
    }
    for (int p = 0; p < g->dock_pinned_count && cnt < cap; p++) {
        int ai = g->dock_pinned[p];
        if (ai < 0 || ai >= g->app_count) continue;
        DockEntry *e = &out[cnt++];
        memset(e, 0, sizeof(*e));
        e->app_idx = ai;
        e->win_ci = -1; e->win_si = -1;
        e->icon = g->apps[ai].icon;
    }
    /* Match live Wayland windows */
    for (int ci = 0; ci < WL_MAX_CLIENTS; ci++) {
        const WlClient *c = &g->clients[ci];
        if (!c->active) continue;
        for (int si = 0; si < WL_MAX_SURFACES; si++) {
            const WlSurface *s = &c->surfaces[si];
            if (!s->in_use || !s->mapped || s->xdg_toplevel_id == 0) continue;
            int ai = match_window_to_app(g, s);
            bool is_foc = (g->active_win_ci == ci && g->active_win_si == si && s->workspace == g->active_workspace);
            int found = -1;
            if (ai >= 0) {
                for (int k = 0; k < cnt; k++) if (out[k].app_idx == ai) { found = k; break; }
            }
            if (found >= 0) {
                out[found].running = true;
                if (is_foc) out[found].focused = true;
                if (out[found].win_ci < 0 || is_foc) { out[found].win_ci = ci; out[found].win_si = si; }
            } else if (cnt < cap) {
                DockEntry *e = &out[cnt++];
                memset(e, 0, sizeof(*e));
                e->app_idx = ai;
                e->win_ci = ci; e->win_si = si;
                e->running = true; e->focused = is_foc;
                e->icon = (ai >= 0) ? g->apps[ai].icon : ICON_GENERIC;
            }
        }
    }
    /* Match snapshot demo windows */
    if (g->snapshot_mode) {
        for (int i = 0; i < g->demo_win_count; i++) {
            const DemoWin *dw = &g->demo_wins[i];
            if (!dw->active) continue;
            for (int k = 0; k < cnt; k++) {
                if (out[k].app_idx >= 0 && str_icontains(g->apps[out[k].app_idx].name, dw->title)) {
                    out[k].running = true;
                    if (i == g->demo_focused_idx) out[k].focused = true;
                }
            }
        }
    }
    return cnt;
}

static RectI rect_wingpanel_apps(const DatumMetrics *m) {
    RectI r = { m->frame_x, m->frame_y, m->apps_btn_w, m->spine_h - m->rule_w };
    return r;
}

static RectI rect_wingpanel_ind(const DatumMetrics *m, int idx) {
    int32_t right_edge = m->frame_x + m->frame_w;
    int32_t x = right_edge - (5 - idx) * m->ind_btn_w;
    RectI r = { x, m->frame_y, m->ind_btn_w, m->spine_h - m->rule_w };
    return r;
}

static RectI rect_plank_dock(const Comp *g, const DatumMetrics *m, int count) {
    (void)g;
    int32_t w = count * m->dock_tile + 2;
    if (w > m->field_w) w = m->field_w;
    int32_t x = m->field_x + (m->field_w - w) / 2;
    int32_t y = m->field_y + m->field_h - m->dock_h;
    RectI r = { x, y, w, m->dock_h };
    return r;
}

static bool is_dock_hidden(const Comp *g, const DatumMetrics *m) {
    if (g->active_sheet == SHEET_MULTITASKING) return true;
    if (g->dock_hover_reveal || g->active_sheet == SHEET_APPS) return false;
    DockEntry entries[MAX_DOCK_PINNED + 8];
    int dcnt = build_dock_items(g, entries, MAX_DOCK_PINNED + 8);
    if (dcnt <= 0) return true;
    RectI dr = rect_plank_dock(g, m, dcnt);
    for (int ci = 0; ci < WL_MAX_CLIENTS; ci++) {
        const WlClient *c = &g->clients[ci];
        if (!c->active) continue;
        for (int si = 0; si < WL_MAX_SURFACES; si++) {
            const WlSurface *s = &c->surfaces[si];
            if (!s->in_use || !s->mapped || s->xdg_toplevel_id == 0 || s->is_minimized) continue;
            int ws = (s->workspace >= 1) ? s->workspace : 1;
            if (ws != g->active_workspace) continue;
            if (s->is_maximized || s->is_fullscreen) return true;
            if (s->y + s->h > dr.y && s->x < dr.x + dr.w && s->x + s->w > dr.x) return true;
        }
    }
    return false;
}

static int32_t sheet_slide_offset_y(const Comp *g) {
    if (!g->sheet_anim_active) return 0;
    uint64_t now = now_ns();
    uint64_t elapsed_ms = (now >= g->sheet_anim_start_ns) ? ((now - g->sheet_anim_start_ns) / 1000000ull) : (uint64_t)DATUM_MOTION_SHEET_MS;
    if (elapsed_ms >= (uint64_t)DATUM_MOTION_SHEET_MS) return 0;
    float t = (float)elapsed_ms / (float)DATUM_MOTION_SHEET_MS;
    float ease = 1.0f - (1.0f - t) * (1.0f - t);
    int32_t travel = dpx(g, 10);
    return -(int32_t)((float)travel * (1.0f - ease));
}

static RectI rect_apps_sheet(const Comp *g, const DatumMetrics *m) {
    int32_t max_h = m->field_h - dpx(g, 20);
    int32_t desired_h = dpx(g, g->is_tv ? 460 : 380);
    if (desired_h > max_h) desired_h = max_h;
    if (desired_h < dpx(g, 180)) desired_h = max_h;
    RectI r = { m->field_x, m->spine_bottom + sheet_slide_offset_y(g), m->sheet_w, desired_h };
    return r;
}

static RectI rect_popover_sheet(const Comp *g, const DatumMetrics *m, int32_t content_h) {
    int32_t max_h = m->field_h - dpx(g, 12);
    int32_t h = (content_h > max_h) ? max_h : content_h;
    int32_t x = m->is_narrow ? m->field_x : (m->field_x + m->field_w - m->popover_w);
    RectI r = { x, m->spine_bottom + sheet_slide_offset_y(g), m->popover_w, h };
    return r;
}

static SnapMode detect_snap_zone(const Comp *g, const DatumMetrics *m, int32_t px, int32_t py, RectI *out_rect) {
    int32_t edge = dpx(g, 20);
    int32_t rx = px - m->field_x;
    int32_t ry = py - m->field_y;
    if (ry <= dpx(g, 16)) {
        out_rect->x = m->field_x; out_rect->y = m->field_y;
        out_rect->w = m->field_w; out_rect->h = m->field_h;
        return SNAP_MAX;
    }
    if (rx <= edge) {
        if (ry > (m->field_h * 2) / 3) {
            out_rect->x = m->field_x; out_rect->y = m->field_y;
            out_rect->w = m->field_w / 3; out_rect->h = m->field_h;
            return SNAP_LEFT_THIRD;
        }
        out_rect->x = m->field_x; out_rect->y = m->field_y;
        out_rect->w = m->field_w / 2; out_rect->h = m->field_h;
        return SNAP_LEFT_HALF;
    }
    if (rx >= m->field_w - edge) {
        if (ry > (m->field_h * 2) / 3) {
            out_rect->w = m->field_w / 3;
            out_rect->x = m->field_x + m->field_w - out_rect->w;
            out_rect->y = m->field_y; out_rect->h = m->field_h;
            return SNAP_RIGHT_THIRD;
        }
        out_rect->w = m->field_w / 2;
        out_rect->x = m->field_x + m->field_w - out_rect->w;
        out_rect->y = m->field_y; out_rect->h = m->field_h;
        return SNAP_RIGHT_HALF;
    }
    if (ry >= m->field_h - dpx(g, 22) && rx > m->field_w / 3 && rx < (m->field_w * 2) / 3) {
        out_rect->w = m->field_w / 3;
        out_rect->x = m->field_x + m->field_w / 3;
        out_rect->y = m->field_y; out_rect->h = m->field_h;
        return SNAP_CENTER_THIRD;
    }
    return SNAP_NONE;
}

static void snap_toplevel_window(Comp *g, int ci, int si, SnapMode mode) {
    WlSurface *s = &g->clients[ci].surfaces[si];
    if (!s->in_use || s->xdg_toplevel_id == 0) return;
    DatumMetrics m;
    datum_compute_metrics(g, &m);
    int32_t tb = s->has_ssd ? m.titlebar_h : 0;

    if (mode == SNAP_NONE) {
        s->is_maximized = false;
        s->snap_mode = SNAP_NONE;
        s->x = (s->saved_x >= m.field_x) ? s->saved_x : (m.field_x + dpx(g, 24));
        s->y = (s->saved_y >= m.field_y + tb) ? s->saved_y : (m.field_y + tb + dpx(g, 20));
        int32_t rw = (s->saved_w > dpx(g, 240)) ? s->saved_w : (m.field_w * 64) / 100;
        int32_t rh = (s->saved_h > dpx(g, 180)) ? s->saved_h : (m.field_h * 68) / 100;
        wl_configure_toplevel(g, ci, si, rw, rh);
        mark_dirty_full(g);
        return;
    }

    if (s->snap_mode == SNAP_NONE && !s->is_maximized) {
        s->saved_x = s->x; s->saved_y = s->y; s->saved_w = s->w; s->saved_h = s->h;
    }
    s->is_maximized = (mode == SNAP_MAX);
    s->snap_mode = mode;

    int32_t nx = m.field_x, nw = m.field_w;
    if (mode == SNAP_LEFT_HALF) { nx = m.field_x; nw = m.field_w / 2; }
    else if (mode == SNAP_RIGHT_HALF) { nw = m.field_w / 2; nx = m.field_x + m.field_w - nw; }
    else if (mode == SNAP_LEFT_THIRD) { nx = m.field_x; nw = m.field_w / 3; }
    else if (mode == SNAP_CENTER_THIRD) { nw = m.field_w / 3; nx = m.field_x + m.field_w / 3; }
    else if (mode == SNAP_RIGHT_THIRD) { nw = m.field_w / 3; nx = m.field_x + m.field_w - nw; }
    else if (mode == SNAP_LEFT_TWO_THIRDS) { nx = m.field_x; nw = (m.field_w * 2) / 3; }
    else if (mode == SNAP_RIGHT_TWO_THIRDS) { nw = (m.field_w * 2) / 3; nx = m.field_x + m.field_w - nw; }

    s->x = nx;
    s->y = m.field_y + tb;
    wl_configure_toplevel(g, ci, si, nw, m.field_h - tb);
    mark_dirty_full(g);
}

static void switch_workspace(Comp *g, int ws) {
    if (ws < 1) ws = 1;
    if (ws > g->workspace_count) ws = g->workspace_count;
    g->active_workspace = ws;
    wl_focus_next_topmost(g);
    mark_dirty_full(g);
}

static void launch_or_focus_app(Comp *g, int app_idx) {
    if (app_idx < 0 || app_idx >= g->app_count) return;
    if (!g->apps[app_idx].wayland_ok) return;
    /* Focus an already-running window for this app if present on active workspace */
    WinRef wins[32];
    int nwin = collect_toplevels(g, wins, 32, true, g->active_workspace);
    for (int i = nwin - 1; i >= 0; i--) {
        WlSurface *s = &g->clients[wins[i].ci].surfaces[wins[i].si];
        if (match_window_to_app(g, s) == app_idx) {
            s->is_minimized = false;
            wl_set_keyboard_focus(g, wins[i].ci, wins[i].si);
            return;
        }
    }
    spawn_detached_app(g->apps[app_idx].exec_cmd);
}

static void datum_toggle_theme(Comp *g) {
    g->is_paper = !g->is_paper;
    g->cursor_is_default = false; /* R14 (CW-12): force the default sprite to re-render in the new palette */
    load_default_cursor_sprite(g, true);
    const char *theme = g->is_paper ? "paper" : "graphite";
    char cmd[256];
    snprintf(cmd, sizeof(cmd),
             "sh /opt/entropic/datum/bin/entropic-theme-sync.sh --home \"$HOME\" --tier entropic --theme %s",
             theme);
    spawn_detached_app(cmd);
    mark_dirty_full(g);
}

static void datum_apply_volume(Comp *g, int pct, bool muted) {
    if (pct < 0) pct = 0;
    if (pct > 100) pct = 100;
    g->volume_pct = pct;
    g->audio_muted = muted;
    char cmd[192];
    snprintf(cmd, sizeof(cmd),
             "command -v pactl >/dev/null 2>&1 && pactl set-sink-volume @DEFAULT_SINK@ %d%% && pactl set-sink-mute @DEFAULT_SINK@ %d",
             pct, muted ? 1 : 0);
    spawn_detached_app(cmd);
    mark_dirty_full(g);
}

static void datum_send_host_power(const char *cmd) {
    FILE *f = fopen("/tmp/entropic/host-power.req", "wb");
    if (f) {
        fprintf(f, "%s\n", cmd);
        fclose(f);
    }
}

static void datum_query_radio_async(Comp *g, const char *cmd) {
    (void)g;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return;
    struct timeval tv = { 0, 60000 }; /* 60ms cap so compositor never blocks */
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    struct sockaddr_un sa;
    memset(&sa, 0, sizeof(sa));
    sa.sun_family = AF_UNIX;
    snprintf(sa.sun_path, sizeof(sa.sun_path), "/tmp/entropic/radio.sock");
    if (connect(fd, (struct sockaddr *)&sa, sizeof(sa)) == 0) {
        char req[64];
        int n = snprintf(req, sizeof(req), "%s\n", cmd);
        if (n > 0) (void)send(fd, req, (size_t)n, MSG_NOSIGNAL);
    }
    close(fd);
}

/* ==================== SURFACE BLITTING & LIVE THUMBNAIL SCALING ==================== */
/* src_cap = number of readable bytes at src. Reads are bounds-clamped per row so a
 * buffer that slipped past create_buffer validation can never index past the mapping. */
static void blit_bgra_surface(
    Comp *g, const uint8_t *src, size_t src_cap, uint32_t src_stride, int32_t sw, int32_t sh,
    int32_t dx, int32_t dy, bool alpha_blend
) {
    if (!g->fb_px || !src || sw <= 0 || sh <= 0 || src_stride < 4u || src_cap == 0) return;
    int32_t x0 = dx, y0 = dy, sx0 = 0, sy0 = 0, bw = sw, bh = sh;
    if (x0 < g->clip_x0) { sx0 = g->clip_x0 - x0; bw -= sx0; x0 = g->clip_x0; }
    if (y0 < g->clip_y0) { sy0 = g->clip_y0 - y0; bh -= sy0; y0 = g->clip_y0; }
    if (x0 + bw > g->clip_x1) bw = g->clip_x1 - x0;
    if (y0 + bh > g->clip_y1) bh = g->clip_y1 - y0;
    if (bw <= 0 || bh <= 0) return;
    /* D1 defense: never read columns past the row pitch */
    uint32_t row_cols = src_stride / 4u;
    if ((uint32_t)sx0 >= row_cols) return;
    if (bw > (int32_t)(row_cols - (uint32_t)sx0)) bw = (int32_t)(row_cols - (uint32_t)sx0);

    for (int32_t y = 0; y < bh; y++) {
        /* D1 defense: never read past the end of the mapping (last row may be short) */
        size_t row_off = (size_t)(sy0 + y) * (size_t)src_stride;
        if (row_off >= src_cap) break;
        size_t row_avail = src_cap - row_off - (size_t)sx0 * 4u;
        int32_t rbw = bw;
        if (row_avail < (size_t)rbw * 4u) rbw = (int32_t)(row_avail / 4u);
        if (rbw <= 0) break;
        const uint8_t *s = src + row_off + (size_t)sx0 * 4u;
        uint8_t *d = (uint8_t *)(g->fb_px + (size_t)(y0 + y) * g->fb_w + x0);
        if (!alpha_blend) {
            memcpy(d, s, (size_t)rbw * 4u);
        } else {
            for (int32_t x = 0; x < rbw; x++) {
                uint32_t sa = s[3];
                if (sa == 255u) {
                    d[0] = s[0]; d[1] = s[1]; d[2] = s[2]; d[3] = 255u;
                } else if (sa > 0u) {
                    uint32_t inv = 255u - sa;
                    uint32_t b = (uint32_t)s[0] + (((uint32_t)d[0] * inv + 127u) / 255u);
                    uint32_t gr = (uint32_t)s[1] + (((uint32_t)d[1] * inv + 127u) / 255u);
                    uint32_t r = (uint32_t)s[2] + (((uint32_t)d[2] * inv + 127u) / 255u);
                    d[0] = (uint8_t)(b > 255u ? 255u : b);
                    d[1] = (uint8_t)(gr > 255u ? 255u : gr);
                    d[2] = (uint8_t)(r > 255u ? 255u : r);
                    d[3] = 255u;
                }
                s += 4; d += 4;
            }
        }
    }
}

static bool blit_surface_thumbnail(Comp *g, int ci, int si, RectI dst) {
    WlClient *c = &g->clients[ci];
    WlSurface *s = &c->surfaces[si];
    if (!s->in_use || !s->mapped || s->committed_buf_idx < 0 || s->committed_buf_idx >= WL_MAX_BUFFERS) return false;
    WlBuffer *b = &c->buffers[s->committed_buf_idx];
    if (!b->in_use || b->is_dmabuf || b->pool_idx < 0 || b->pool_idx >= WL_MAX_POOLS || b->width <= 0 || b->height <= 0) return false;
    WlShmPool *pool = &c->pools[b->pool_idx];
    if (!pool->in_use || !pool->base) return false;
    /* D1 defense: same stride>0 / offset / dimension checks as create_buffer — a
     * negative stride used to wrap to a huge size_t and read BEFORE the pool base */
    if (b->stride <= 0 || (uint64_t)b->offset > (uint64_t)pool->size ||
        (uint64_t)b->stride < (uint64_t)b->width * 4ull) return false;
    size_t need = (size_t)b->offset + (size_t)b->stride * (size_t)b->height;
    if (need > pool->size || dst.w <= 0 || dst.h <= 0) return false;
    size_t src_cap = pool->size - (size_t)b->offset;
    uint32_t row_cols = (uint32_t)b->stride / 4u;

    const uint8_t *src = (const uint8_t *)pool->base + b->offset;
    /* R7: guard the pool read (client-side ftruncate defense). */
    if (sigsetjmp(g_r7_jmp[g_r7_depth], 1) == 0) {
        g_r7_depth++;
        for (int32_t y = 0; y < dst.h; y++) {
            int32_t dy = dst.y + y;
            if (dy < g->clip_y0 || dy >= g->clip_y1) continue;
            int32_t sy = (int32_t)(((int64_t)y * b->height) / dst.h);
            size_t row_off = (size_t)sy * (size_t)b->stride;
            if (row_off >= src_cap) continue; /* D1 defense: past mapping */
            const uint8_t *srow = src + row_off;
            uint32_t *drow = g->fb_px + (size_t)dy * g->fb_w;
            for (int32_t x = 0; x < dst.w; x++) {
                int32_t dx = dst.x + x;
                if (dx < g->clip_x0 || dx >= g->clip_x1) continue;
                int32_t sx = (int32_t)(((int64_t)x * b->width) / dst.w);
                if ((uint32_t)sx >= row_cols) continue; /* D1 defense: past row pitch */
                if ((size_t)sx * 4u + 4u > src_cap - row_off) continue; /* D1 defense: past mapping */
                const uint8_t *sp = srow + (size_t)sx * 4u;
                drow[dx] = ((uint32_t)255u << 24) | ((uint32_t)sp[2] << 16) | ((uint32_t)sp[1] << 8) | (uint32_t)sp[0];
            }
        }
        g_r7_depth--;
    } else {
        g_r7_depth--;
        r7_recover(g, ci);
        return false;
    }
    return true;
}

static void composite_surface_and_subsurfaces(Comp *g, int ci, int si, int32_t base_x, int32_t base_y, int depth) {
    if (depth > 4) return;
    WlClient *c = &g->clients[ci];
    WlSurface *s = &c->surfaces[si];
    if (!s->in_use || !s->mapped || s->committed_buf_idx < 0 || s->committed_buf_idx >= WL_MAX_BUFFERS) return;
    WlBuffer *b = &c->buffers[s->committed_buf_idx];
    if (!b->in_use || b->width <= 0 || b->height <= 0 || b->stride <= 0) return;

    /* R7: volatile because these live across the sigsetjmp guard below
     * (-Wclobbered): the pointer VARIABLES are volatile, the memory they
     * point at is not — reads through them are ordinary loads. */
    const uint8_t * volatile src = NULL;
    volatile size_t src_cap = 0;
    void * volatile dma_map = NULL;
    volatile size_t dma_len = 0;
    if (!b->is_dmabuf) {
        if (b->pool_idx < 0 || b->pool_idx >= WL_MAX_POOLS) return;
        WlShmPool *pool = &c->pools[b->pool_idx];
        if (!pool->in_use || !pool->base) return;
        /* D1 defense: re-check offset/stride geometry before trusting the mapping */
        if (b->stride <= 0 || (uint64_t)b->offset > (uint64_t)pool->size ||
            (uint64_t)b->stride < (uint64_t)b->width * 4ull) return;
        size_t need = (size_t)b->offset + (size_t)b->stride * (size_t)b->height;
        if (need > pool->size) return;
        src = (const uint8_t *)pool->base + b->offset;
        src_cap = pool->size - (size_t)b->offset;
    } else {
        if (b->dmabuf_fd < 0) return;
        struct wl_dma_buf_sync sync_st = { WL_DMA_BUF_SYNC_START | WL_DMA_BUF_SYNC_READ };
        (void)ioctl(b->dmabuf_fd, WL_DMA_BUF_IOCTL_SYNC, &sync_st);
        dma_len = (size_t)b->offset + (size_t)b->stride * (size_t)b->height;
        struct stat dst;
        if (fstat(b->dmabuf_fd, &dst) == 0 && dst.st_size > 0 && (size_t)dst.st_size < dma_len) {
            static bool s_logged_short_dma = false;
            if (!s_logged_short_dma) {
                s_logged_short_dma = true;
                wlog("DMABUF_SHORT fd_size=%lld need=%zu", (long long)dst.st_size, dma_len);
            }
            return;
        }
        dma_map = mmap(NULL, dma_len, PROT_READ, MAP_SHARED, b->dmabuf_fd, 0);
        if (dma_map == MAP_FAILED) {
            static bool s_logged_dma_err = false;
            if (!s_logged_dma_err) {
                s_logged_dma_err = true;
                wlog("DMABUF_MMAP_FAIL errno=%d len=%zu", errno, dma_len);
            }
            return;
        }
        /* R7: register the transient mapping — a hostile client can pass a
         * memfd as its "dmabuf" and ftruncate it under the blit exactly like
         * a shm pool. */
        r7_range_add(dma_map, dma_len, ci);
        src = (const uint8_t *)dma_map + b->offset;
        src_cap = dma_len - (size_t)b->offset;
    }

    volatile bool alpha = (b->format == WL_SHM_ARGB8888 || b->format == DRM_FORMAT_ARGB8888);
    if (s->xdg_toplevel_id != 0 && s->has_ssd && depth == 0) alpha = false;

    /* R7: src is either a shm pool mapping (the client can ftruncate its own
     * fd under it at any time) or a transiently-mapped dmabuf fd (a hostile
     * client can pass a truncatable memfd there the same way) — guard the
     * blit. */
    if (sigsetjmp(g_r7_jmp[g_r7_depth], 1) == 0) {
        g_r7_depth++;
        blit_bgra_surface(g, src, src_cap, (uint32_t)b->stride, b->width, b->height, base_x, base_y, alpha);
        g_r7_depth--;
    } else {
        g_r7_depth--;
        if (dma_map && dma_map != MAP_FAILED) {
            r7_range_del(dma_map, dma_len);
            munmap(dma_map, dma_len);
        }
        r7_recover(g, ci);
        return;
    }

    if (dma_map && dma_map != MAP_FAILED) {
        r7_range_del(dma_map, dma_len); /* R7 */
        munmap(dma_map, dma_len);
        struct wl_dma_buf_sync sync_end = { WL_DMA_BUF_SYNC_END | WL_DMA_BUF_SYNC_READ };
        (void)ioctl(b->dmabuf_fd, WL_DMA_BUF_IOCTL_SYNC, &sync_end);
    }

    if (!s->buf_released) {
        s->buf_released = true;
        wl_send_msg(g, ci, b->obj_id, 0 /* release */, NULL, 0, -1);
    }

    for (int subi = 0; subi < WL_MAX_SURFACES; subi++) {
        WlSurface *sub = &c->surfaces[subi];
        if (sub->in_use && sub->subsurf_id != 0 && sub->parent_surf_idx == si && sub->mapped) {
            composite_surface_and_subsurfaces(g, ci, subi, base_x + sub->sub_x, base_y + sub->sub_y, depth + 1);
        }
    }
}

/* ==================== PART B3 PANTHEON-UNDER-DATUM RENDERERS ==================== */
/* Entropic Datum SSD Frame: Title centered/left, Minimize (_), Maximise (□ / half-size), Close (×) at TOP RIGHT */
static void draw_ssd_frame_box(Comp *g, const DatumMetrics *m, int32_t x, int32_t y, int32_t w, int32_t h, const char *title, bool active, bool maximized) {
    const DatumPalette *pal = datum_palette(g->is_paper);
    const DatumFontAtlas *f1 = datum_font_select(1, m->use_tv_font ? 1 : 0);
    int32_t ty = y - m->titlebar_h;
    int32_t tw = (w < dpx(g, 140)) ? dpx(g, 140) : w;
    uint32_t border = active ? pal->rule_active : pal->rule;
    uint32_t icon_col = active ? pal->ink_secondary : pal->ink_muted;

    /* Plate titlebar + 1px bottom hairline + outer 1px seam */
    fill_rect(g, x, ty, tw, m->titlebar_h, pal->plate);
    fill_rect(g, x, y - m->rule_w, tw, m->rule_w, pal->rule);
    draw_rect_outline(g, x - m->rule_w, ty - m->rule_w, tw + 2 * m->rule_w, h + m->titlebar_h + 2 * m->rule_w, border);

    int32_t btn_w = m->titlebar_h;
    int32_t icon_sz = dpx(g, g->is_tv ? 10 : 8);
    int32_t cy = ty + m->titlebar_h / 2;

    /* Top-right controls: [ _ ] [ □ ] [ × ] */
    fill_rect(g, x + tw - btn_w * 3 - m->rule_w, ty, m->rule_w, m->titlebar_h - m->rule_w, pal->rule);
    draw_icon_min(g, x + tw - btn_w * 3 + btn_w / 2, cy, icon_sz, icon_col);

    fill_rect(g, x + tw - btn_w * 2 - m->rule_w, ty, m->rule_w, m->titlebar_h - m->rule_w, pal->rule);
    draw_icon_max(g, x + tw - btn_w * 2 + btn_w / 2, cy, icon_sz, icon_col, maximized);

    fill_rect(g, x + tw - btn_w - m->rule_w, ty, m->rule_w, m->titlebar_h - m->rule_w, pal->rule);
    draw_icon_close(g, x + tw - btn_w / 2, cy, icon_sz, icon_col);

    /* Title (clamped away from the 3 right-edge buttons) */
    const char *lbl = (title && title[0]) ? title : "Window";
    int32_t max_tw = tw - btn_w * 3 - dpx(g, 16);
    if (max_tw < 20) max_tw = 20;
    int32_t text_w = datum_font_measure_utf8(f1, lbl);
    int32_t tx = x + (tw - btn_w * 3 - ((text_w < max_tw) ? text_w : max_tw)) / 2;
    if (tx < x + dpx(g, 10)) tx = x + dpx(g, 10);
    draw_text_atlas(g, f1, tx, text_center_baseline(f1, ty, m->titlebar_h), lbl, active ? pal->ink : pal->ink_secondary, max_tw);
}

static void draw_ssd_frame(Comp *g, const DatumMetrics *m, int ci, int si, const WlSurface *s) {
    bool active = (g->active_win_ci == ci && g->active_win_si == si);
    const char *title = s->title[0] ? s->title : (s->app_id[0] ? s->app_id : "Wayland window");
    draw_ssd_frame_box(g, m, s->x, s->y, s->w, s->h, title, active, s->is_maximized);
}

/* Snapshot-mode representative DATUM window interior (Part B4 terminal & files) */
static void draw_demo_window_interior(Comp *g, const DatumMetrics *m, const DemoWin *dw) {
    const DatumPalette *pal = datum_palette(g->is_paper);
    const DatumFontAtlas *f0 = datum_font_select(0, m->use_tv_font ? 1 : 0);
    const DatumFontAtlas *f1 = datum_font_select(1, m->use_tv_font ? 1 : 0);
    if (dw->kind == 0) {
        /* Foot terminal: well ground, ink text, tabular mono */
        fill_rect(g, dw->x, dw->y, dw->w, dw->h, pal->well);
        int32_t lh = f0->line_height + dpx(g, 4);
        int32_t ly = dw->y + dpx(g, 14) + f0->ascent;
        int32_t lx = dw->x + dpx(g, 12);
        int32_t mw = dw->w - dpx(g, 24);
        draw_text_atlas(g, f0, lx, ly, "entropic@datum:~$ env | grep ENTROPIC", pal->ink, mw); ly += lh;
        draw_text_atlas(g, f0, lx, ly, "ENTROPIC_GUI_TIER=entropic", pal->proven, mw); ly += lh;
        draw_text_atlas(g, f0, lx, ly, g->is_tv ? "ENTROPIC_UI_TV=1 (1.35x scale)" : "ENTROPIC_UI_TV=0 (1x scale)", pal->ink_secondary, mw); ly += lh;
        draw_text_atlas(g, f0, lx, ly, g->is_paper ? "ENTROPIC_DATUM_THEME=paper" : "ENTROPIC_DATUM_THEME=graphite", pal->ink_secondary, mw); ly += lh;
        draw_text_atlas(g, f0, lx, ly, "FONTCONFIG_FILE=/opt/entropic/datum/etc/fonts/fonts.conf", pal->ink_secondary, mw); ly += lh;
        draw_text_atlas(g, f0, lx, ly, "entropic@datum:~$ ", pal->signal, mw);
    } else {
        /* Files window: ground sidebar + well list + 2dp vermilion tick + wash selected row */
        fill_rect(g, dw->x, dw->y, dw->w, dw->h, pal->ground);
        int32_t bar_h = dpx(g, g->is_tv ? 36 : 30);
        fill_rect(g, dw->x, dw->y, dw->w, bar_h, pal->ground);
        fill_rect(g, dw->x, dw->y + bar_h - m->rule_w, dw->w, m->rule_w, pal->rule);
        draw_text_atlas(g, f0, dw->x + dpx(g, 10), text_center_baseline(f0, dw->y, bar_h), "/home/entropic", pal->ink_secondary, dw->w - dpx(g, 20));
        int32_t side_w = (dw->w > dpx(g, 360)) ? dpx(g, 124) : 0;
        int32_t body_y = dw->y + bar_h;
        int32_t body_h = dw->h - bar_h;
        int32_t row_h = dpx(g, g->is_tv ? 36 : 30);
        if (side_w > 0) {
            fill_rect(g, dw->x + side_w, body_y, m->rule_w, body_h, pal->rule);
            static const char *k_places[4] = { "Home", "Projects", "Footage", "Datum" };
            for (int i = 0; i < 4 && (i + 1) * row_h <= body_h; i++) {
                int32_t ry = body_y + i * row_h;
                if (i == 0) {
                    fill_rect(g, dw->x, ry, side_w, row_h, pal->signal_wash);
                    fill_rect(g, dw->x, ry, m->tick_w, row_h, pal->signal);
                }
                fill_rect(g, dw->x, ry + row_h - m->rule_w, side_w, m->rule_w, pal->rule);
                draw_text_atlas(g, f1, dw->x + dpx(g, 12), text_center_baseline(f1, ry, row_h), k_places[i], i == 0 ? pal->ink : pal->ink_secondary, side_w - dpx(g, 18));
            }
        }
        int32_t lx = dw->x + side_w + (side_w > 0 ? m->rule_w : 0);
        int32_t lw = dw->w - (lx - dw->x);
        fill_rect(g, lx, body_y, lw, body_h, pal->well);
        static const char *k_files[4] = { "projects/", "footage/", ".config/", "notes.md" };
        static const char *k_sizes[4] = { "4 items", "3 items", "2 items", "4.2 KiB" };
        for (int i = 0; i < 4 && (i + 1) * row_h <= body_h; i++) {
            int32_t ry = body_y + i * row_h;
            if (i == 0) {
                fill_rect(g, lx, ry, lw, row_h, pal->signal_wash);
                fill_rect(g, lx, ry, m->tick_w, row_h, pal->signal);
            }
            fill_rect(g, lx, ry + row_h - m->rule_w, lw, m->rule_w, pal->rule);
            draw_text_atlas(g, f1, lx + dpx(g, 12), text_center_baseline(f1, ry, row_h), k_files[i], pal->ink, lw - dpx(g, 80));
            int32_t sw = datum_font_measure_utf8(f0, k_sizes[i]);
            draw_text_atlas(g, f0, lx + lw - sw - dpx(g, 10), text_center_baseline(f0, ry, row_h), k_sizes[i], pal->ink_secondary, dpx(g, 70));
        }
    }
}

static void draw_field_background(Comp *g, const DatumMetrics *m, int visible_wins) {
    const DatumPalette *pal = datum_palette(g->is_paper);
    /* Root overscan safe inset border in well tone when enabled in TV mode */
    if (m->safe_inset > 0) {
        fill_rect(g, 0, 0, (int32_t)g->fb_w, (int32_t)g->fb_h, pal->well);
    }
    /* Flat ground field: ZERO wallpaper gradient, ZERO watermark, ZERO desktop icons */
    fill_rect(g, m->field_x, m->field_y, m->field_w, m->field_h, pal->ground);
    if (visible_wins == 0 && g->active_sheet == SHEET_NONE) {
        const DatumFontAtlas *f2 = datum_font_select(2, m->use_tv_font ? 1 : 0);
        const DatumFontAtlas *f0 = datum_font_select(0, m->use_tv_font ? 1 : 0);
        char l1[48];
        snprintf(l1, sizeof(l1), "Workspace %d is empty", g->active_workspace);
        const char *l2 = "Open Applications, click the dock, or press Super+Down";
        int32_t w1 = datum_font_measure_utf8(f2, l1);
        int32_t w2 = datum_font_measure_utf8(f0, l2);
        int32_t cy = m->field_y + (m->field_h - m->dock_h) / 2;
        /* Part B5: empty prompts use ink_secondary (never ink_muted) */
        draw_text_atlas(g, f2, m->field_x + (m->field_w - w1) / 2, cy, l1, pal->ink_secondary, m->field_w - dpx(g, 24));
        if (w2 < m->field_w - dpx(g, 24)) {
            draw_text_atlas(g, f0, m->field_x + (m->field_w - w2) / 2, cy + f2->line_height + dpx(g, 4), l2, pal->ink_secondary, m->field_w - dpx(g, 24));
        }
    }
}

static void draw_snap_preview(Comp *g, const DatumMetrics *m) {
    if (!g->snap_preview_visible || g->snap_rw <= 0 || g->snap_rh <= 0) return;
    const DatumPalette *pal = datum_palette(g->is_paper);
    int32_t y = (g->snap_ry < m->spine_bottom) ? m->spine_bottom : g->snap_ry;
    fill_rect(g, g->snap_rx, y, g->snap_rw, g->snap_rh, pal->signal_wash);
    draw_rect_outline(g, g->snap_rx, y, g->snap_rw, g->snap_rh, pal->signal);
}

/* Plank: Centred, content-sized, welded 0dp bottom, 2dp top corners, rule_active border */
static void draw_plank_dock(Comp *g, const DatumMetrics *m) {
    if (is_dock_hidden(g, m)) return;
    DockEntry entries[MAX_DOCK_PINNED + 8];
    int dcnt = build_dock_items(g, entries, MAX_DOCK_PINNED + 8);
    if (dcnt <= 0) return;

    const DatumPalette *pal = datum_palette(g->is_paper);
    RectI dr = rect_plank_dock(g, m, dcnt);
    fill_round_rect_mask(g, dr.x, dr.y, dr.w, dr.h, m->r_well, 0x3u /* TL + TR only; 0dp bottom weld */, pal->plate);
    /* Top, left, right 1dp rule_active border (bottom edge is 0dp welded) */
    fill_rect(g, dr.x + m->r_well, dr.y, dr.w - m->r_well * 2, m->rule_w, pal->rule_active);
    fill_rect(g, dr.x, dr.y + m->r_well, m->rule_w, dr.h - m->r_well, pal->rule_active);
    fill_rect(g, dr.x + dr.w - m->rule_w, dr.y + m->r_well, m->rule_w, dr.h - m->r_well, pal->rule_active);

    int32_t icon_sz = dpx(g, g->is_tv ? 22 : 18);
    for (int i = 0; i < dcnt; i++) {
        int32_t tx = dr.x + 1 + i * m->dock_tile;
        if (i == g->dock_hover_idx) {
            fill_rect(g, tx, dr.y + 1, m->dock_tile, dr.h - 1, pal->plate_hover);
        }
        if (i > 0) {
            fill_rect(g, tx, dr.y + 1, m->rule_w, dr.h - 1, pal->rule);
        }
        uint32_t ic = entries[i].focused ? pal->ink : pal->ink_secondary;
        draw_app_icon(g, tx + m->dock_tile / 2, dr.y + (dr.h - dpx(g, 6)) / 2, icon_sz, entries[i].icon, ic);
        if (entries[i].focused) {
            int32_t pw = dpx(g, g->is_tv ? 20 : 16);
            fill_rect(g, tx + (m->dock_tile - pw) / 2, dr.y + dr.h - dpx(g, 5), pw, m->tick_w, pal->signal);
        } else if (entries[i].running) {
            int32_t pw = dpx(g, g->is_tv ? 8 : 6);
            fill_rect(g, tx + (m->dock_tile - pw) / 2, dr.y + dr.h - dpx(g, 5), pw, m->tick_w, pal->ink_secondary);
        }
    }
}

/* Applications Menu: welded under Applications, 1/3 width (320-420dp; 100% < 600dp) */
/* ---- Settings sheet (right-welded 1/3) with semantic search ---- */
static const char *const k_wl_syn[][14] = {
    { "wifi", "wi-fi", "internet", "network", "wireless", "connection", "ethernet", "online", "offline", NULL },
    { "sound", "volume", "audio", "speaker", "music", "mute", "loud", "quiet", "headphones", NULL },
    { "dark", "light", "theme", "appearance", "color", "colour", "night", "paper", "graphite", "mode", "look", NULL },
    { "alerts", "alert", "notification", "notifications", "notify", "dnd", "disturb", "silence", "silent", "banner", "popup", "toast", NULL },
    { "power", "battery", "shutdown", "sleep", "suspend", "energy", "charge", "restart", "reboot", "logout", "lock", NULL },
    { "display", "scale", "resolution", "dpi", "zoom", "size", "screen", "monitor", "bigger", "smaller", "density", NULL },
    { "dock", "taskbar", "panel", "launcher", "autohide", "hide", "bar", NULL },
    { "apps", "applications", "grid", "tiles", "columns", "icons", "default", NULL },
};
#define WL_N_SYN ((int)(sizeof(k_wl_syn) / sizeof(k_wl_syn[0])))

static const struct { const char *title; const char *kw; const char *sub; } k_wl_settings_builtin[] = {
    { "Theme", "dark light mode appearance color paper graphite night", "Datum Graphite / Drafting Paper" },
    { "Scale", "display zoom size density dpi resolution bigger smaller", "Interface scale" },
    { "Dock", "taskbar launcher autohide hide panel overlap", "Auto-hide behaviour" },
    { "Notifications", "alerts do not disturb dnd silence mute banner popup toast", "Notification centre & rules" },
    { "Network", "wifi wi-fi internet wireless connection ethernet", "Network status" },
    { "Sound", "volume audio speaker mute music", "Volume and mute" },
    { "Battery", "power charge energy thermal", "Battery status" },
    { "Session", "shutdown restart reboot sleep suspend lock logout", "Lock, sleep, restart" },
};
#define WL_N_BUILTIN ((int)(sizeof(k_wl_settings_builtin) / sizeof(k_wl_settings_builtin[0])))

static int wl_settings_tok_score(const char *title, const char *text, const char *tok) {
    int sc = 0;
    if (strcasestr(title, tok)) sc += 6;
    if (strcasestr(text, tok)) sc += 3;
    for (int grp = 0; grp < WL_N_SYN; grp++) {
        bool in = false;
        for (int k = 0; k < 14 && k_wl_syn[grp][k]; k++) {
            if (strcasecmp(k_wl_syn[grp][k], tok) == 0 ||
                (strlen(tok) >= 3 && strcasestr(k_wl_syn[grp][k], tok) == k_wl_syn[grp][k])) {
                in = true;
                break;
            }
        }
        if (!in) continue;
        for (int k = 0; k < 14 && k_wl_syn[grp][k]; k++) {
            if (strcasestr(title, k_wl_syn[grp][k])) sc += 4;
            else if (strcasestr(text, k_wl_syn[grp][k])) sc += 1;
        }
    }
    return sc;
}

static void draw_settings_sheet(Comp *g, const DatumMetrics *m) {
    const DatumPalette *pal = datum_palette(g->is_paper);
    const DatumFontAtlas *f0 = datum_font_select(0, m->use_tv_font ? 1 : 0);
    const DatumFontAtlas *f1 = datum_font_select(1, m->use_tv_font ? 1 : 0);
    int32_t sw = m->is_narrow ? m->field_w : (m->field_w / 3);
    int32_t min_sw = dpx(g, 300);
    if (!m->is_narrow && sw < min_sw) sw = min_sw;
    if (sw > m->field_w) sw = m->field_w;
    RectI sr = { m->field_x + m->field_w - sw, m->spine_bottom, sw, m->field_h };
    uint32_t bl_mask = m->is_narrow ? 0u : 0x4u;

    fill_round_rect_mask(g, sr.x, sr.y, sr.w, sr.h, m->r_well, bl_mask, pal->plate);
    if (!m->is_narrow) {
        fill_rect(g, sr.x, sr.y, m->rule_w, sr.h, pal->rule_active);
    }

    int32_t pad = dpx(g, 12);
    int32_t hdr_h = dpx(g, g->is_tv ? 34 : 28);
    draw_text_atlas(g, f1, sr.x + pad, text_center_baseline(f1, sr.y + pad / 2, hdr_h), "Settings", pal->ink, sr.w - pad * 2);

    int32_t search_h = dpx(g, g->is_tv ? 42 : 34);
    RectI sb = { sr.x + pad, sr.y + pad / 2 + hdr_h + dpx(g, 4), sr.w - pad * 2, search_h };
    fill_round_rect_mask(g, sb.x, sb.y, sb.w, sb.h, m->r_well, 0xFu, pal->well);
    draw_rect_outline(g, sb.x, sb.y, sb.w, sb.h, pal->rule_active);
    if (g->settings_query[0]) {
        draw_text_atlas(g, f1, sb.x + dpx(g, 10), text_center_baseline(f1, sb.y, sb.h), g->settings_query, pal->ink, sb.w - dpx(g, 24));
    } else {
        draw_text_atlas(g, f0, sb.x + dpx(g, 10), text_center_baseline(f0, sb.y, sb.h), "Search settings...", pal->ink_secondary, sb.w - dpx(g, 24));
    }

    int32_t y = sb.y + sb.h + dpx(g, 10);
    int32_t row_h = dpx(g, g->is_tv ? 50 : 44);
    char toks[6][32];
    int nt = 0;
    if (g->settings_query[0]) {
        char q[64];
        snprintf(q, sizeof(q), "%s", g->settings_query);
        for (char *t = strtok(q, " "); t && nt < 6; t = strtok(NULL, " ")) {
            snprintf(toks[nt++], sizeof(toks[0]), "%s", t);
        }
    }

    for (int i = 0; i < WL_N_BUILTIN; i++) {
        if (nt > 0) {
            char hay[256];
            snprintf(hay, sizeof(hay), "%s %s", k_wl_settings_builtin[i].kw, k_wl_settings_builtin[i].sub);
            int sc = 0;
            for (int t = 0; t < nt; t++) sc += wl_settings_tok_score(k_wl_settings_builtin[i].title, hay, toks[t]);
            if (sc <= 0) continue;
        }
        if (y + row_h > sr.y + sr.h - pad) break;
        fill_rect(g, sr.x + pad, y, sr.w - pad * 2, row_h - dpx(g, 4), pal->plate_hover);
        fill_rect(g, sr.x + pad, y + row_h - dpx(g, 4) - m->rule_w, sr.w - pad * 2, m->rule_w, pal->rule);
        draw_text_atlas(g, f1, sr.x + pad + dpx(g, 10), y + dpx(g, 16), k_wl_settings_builtin[i].title, pal->ink, sr.w - pad * 2 - dpx(g, 20));
        draw_text_atlas(g, f0, sr.x + pad + dpx(g, 10), y + dpx(g, 32), k_wl_settings_builtin[i].sub, pal->ink_secondary, sr.w - pad * 2 - dpx(g, 20));
        y += row_h;
    }
}

static void draw_apps_sheet(Comp *g, const DatumMetrics *m) {
    const DatumPalette *pal = datum_palette(g->is_paper);
    const DatumFontAtlas *f0 = datum_font_select(0, m->use_tv_font ? 1 : 0);
    const DatumFontAtlas *f1 = datum_font_select(1, m->use_tv_font ? 1 : 0);
    RectI sr = rect_apps_sheet(g, m);
    uint32_t br_mask = m->is_narrow ? 0u : 0x8u /* BR 2dp corner only */;

    fill_round_rect_mask(g, sr.x, sr.y, sr.w, sr.h, m->r_well, br_mask, pal->plate);
    if (!m->is_narrow) {
        fill_rect(g, sr.x + sr.w - m->rule_w, sr.y, m->rule_w, sr.h, pal->rule_active);
    }
    fill_rect(g, sr.x, sr.y + sr.h - m->rule_w, sr.w, m->rule_w, pal->rule_active);

    /* Search well (focused automatically on open!) */
    int32_t pad = dpx(g, 12);
    int32_t search_h = dpx(g, g->is_tv ? 42 : 34);
    RectI sb = { sr.x + pad, sr.y + pad, sr.w - pad * 2, search_h };
    fill_round_rect_mask(g, sb.x, sb.y, sb.w, sb.h, m->r_well, 0xFu, pal->well);
    draw_rect_outline(g, sb.x, sb.y, sb.w, sb.h, pal->rule_active);
    if (g->apps_query[0]) {
        draw_text_atlas(g, f1, sb.x + dpx(g, 10), text_center_baseline(f1, sb.y, sb.h), g->apps_query, pal->ink, sb.w - dpx(g, 24));
        int32_t qw = datum_font_measure_utf8(f1, g->apps_query);
        int32_t cx = sb.x + dpx(g, 12) + qw;
        if (cx < sb.x + sb.w - dpx(g, 6)) {
            fill_rect(g, cx, sb.y + dpx(g, 6), m->tick_w, sb.h - dpx(g, 12), pal->signal);
        }
    } else {
        /* Part B5: placeholder uses ink_secondary, NEVER ink_muted */
        draw_text_atlas(g, f1, sb.x + dpx(g, 10), text_center_baseline(f1, sb.y, sb.h), "Search applications", pal->ink_secondary, sb.w - dpx(g, 20));
    }

    int32_t tabs_y = sr.y + pad + search_h + pad;
    int32_t tabs_h = dpx(g, g->is_tv ? 40 : 34);
    fill_rect(g, sr.x, tabs_y - m->rule_w, sr.w, m->rule_w, pal->rule);
    int32_t half_w = sr.w / 2;
    for (int t = 0; t < 2; t++) {
        int32_t tx = sr.x + t * half_w;
        int32_t tw = (t == 0) ? half_w : (sr.w - half_w);
        bool act = (g->apps_tab == t);
        if (act) {
            fill_rect(g, tx, tabs_y, tw, tabs_h, pal->signal_wash);
            fill_rect(g, tx, tabs_y + tabs_h - m->tick_w, tw, m->tick_w, pal->signal);
        }
        const char *tlbl = (t == 0) ? "Grid" : "Categories";
        int32_t lw = datum_font_measure_utf8(f1, tlbl);
        draw_text_atlas(g, f1, tx + (tw - lw) / 2, text_center_baseline(f1, tabs_y, tabs_h), tlbl, act ? pal->ink : pal->ink_secondary, tw - dpx(g, 8));
    }
    fill_rect(g, sr.x + half_w, tabs_y, m->rule_w, tabs_h, pal->rule);
    fill_rect(g, sr.x, tabs_y + tabs_h - m->rule_w, sr.w, m->rule_w, pal->rule);

    int32_t list_y = tabs_y + tabs_h;
    int32_t list_end = sr.y + sr.h - m->rule_w;
    int filtered[MAX_LAUNCHER_APPS];
    int fcnt = collect_filtered_apps(g, filtered, MAX_LAUNCHER_APPS);

    if (fcnt == 0) {
        draw_text_atlas(g, f1, sr.x + dpx(g, 16), list_y + dpx(g, 28), "No matching applications", pal->ink_secondary, sr.w - dpx(g, 32));
        return;
    }

    if (g->apps_tab == 0) {
        int cols = 2;
        int32_t cell_w = sr.w / cols;
        int32_t cell_h = dpx(g, g->is_tv ? 72 : 60);
        int32_t icon_sz = dpx(g, g->is_tv ? 20 : 16);
        for (int i = 0; i < fcnt; i++) {
            int r = i / cols, c = i % cols;
            int32_t cx = sr.x + c * cell_w;
            int32_t cy = list_y + r * cell_h;
            if (cy + cell_h > list_end + 1) break;
            int32_t cw = (c == 0) ? cell_w : (sr.w - cell_w);
            const LauncherApp *a = &g->apps[filtered[i]];
            /* Part B5: ink_muted ONLY for disabled X11-only entries */
            uint32_t name_col = a->wayland_ok ? pal->ink : pal->ink_muted;
            uint32_t sub_col  = a->wayland_ok ? pal->ink_secondary : pal->ink_muted;
            uint32_t ic_col   = a->wayland_ok ? pal->ink_secondary : pal->ink_muted;
            if (c > 0) fill_rect(g, cx, cy, m->rule_w, cell_h, pal->rule);
            fill_rect(g, cx, cy + cell_h - m->rule_w, cw, m->rule_w, pal->rule);
            draw_app_icon(g, cx + dpx(g, 20), cy + dpx(g, g->is_tv ? 24 : 20), icon_sz, a->icon, ic_col);
            draw_text_atlas(g, f1, cx + dpx(g, 36), cy + dpx(g, g->is_tv ? 28 : 24), a->name, name_col, cw - dpx(g, 44));
            const char *sub = a->wayland_ok ? a->subtitle : "Needs Thin or Fat";
            draw_text_atlas(g, f0, cx + dpx(g, 12), cy + cell_h - dpx(g, g->is_tv ? 16 : 12), sub, sub_col, cw - dpx(g, 20));
        }
    } else {
        static const char *k_cats[6] = { "System", "Files", "Media", "Development", "Web", "Utilities" };
        int32_t cat_h = dpx(g, g->is_tv ? 30 : 24);
        int32_t row_h = dpx(g, g->is_tv ? 46 : 38);
        int32_t cur_y = list_y;
        int32_t icon_sz = dpx(g, g->is_tv ? 18 : 14);
        for (int c = 0; c < 6 && cur_y < list_end; c++) {
            int cat_items[MAX_LAUNCHER_APPS];
            int cn = 0;
            for (int i = 0; i < fcnt; i++) {
                int ai = filtered[i];
                bool match = (strcasecmp(g->apps[ai].category, k_cats[c]) == 0);
                if (c == 5 && !match) {
                    bool known = false;
                    for (int k = 0; k < 5; k++) if (strcasecmp(g->apps[ai].category, k_cats[k]) == 0) known = true;
                    if (!known) match = true;
                }
                if (match) cat_items[cn++] = ai;
            }
            if (cn == 0) continue;
            if (cur_y + cat_h > list_end) break;
            fill_rect(g, sr.x, cur_y, sr.w - m->rule_w, cat_h, pal->ground);
            fill_rect(g, sr.x, cur_y + cat_h - m->rule_w, sr.w, m->rule_w, pal->rule);
            draw_text_atlas(g, f0, sr.x + dpx(g, 14), text_center_baseline(f0, cur_y, cat_h), k_cats[c], pal->ink_secondary, sr.w - dpx(g, 28));
            cur_y += cat_h;
            for (int j = 0; j < cn && cur_y + row_h <= list_end; j++) {
                const LauncherApp *a = &g->apps[cat_items[j]];
                uint32_t nc = a->wayland_ok ? pal->ink : pal->ink_muted;
                uint32_t sc = a->wayland_ok ? pal->ink_secondary : pal->ink_muted;
                fill_rect(g, sr.x, cur_y + row_h - m->rule_w, sr.w, m->rule_w, pal->rule);
                draw_app_icon(g, sr.x + dpx(g, 20), cur_y + row_h / 2, icon_sz, a->icon, sc);
                const char *sub = a->wayland_ok ? a->subtitle : "Needs Thin or Fat";
                int32_t sw = datum_font_measure_utf8(f0, sub);
                draw_text_atlas(g, f1, sr.x + dpx(g, 38), text_center_baseline(f1, cur_y, row_h), a->name, nc, sr.w - sw - dpx(g, 56));
                draw_text_atlas(g, f0, sr.x + sr.w - sw - dpx(g, 14), text_center_baseline(f0, cur_y, row_h), sub, sc, sw + 4);
                cur_y += row_h;
            }
        }
    }
}

static void draw_popover_chrome(Comp *g, const DatumMetrics *m, RectI sr, const char *title, const char *right_tag, uint32_t tag_col, bool tag_boxed) {
    const DatumPalette *pal = datum_palette(g->is_paper);
    const DatumFontAtlas *f0 = datum_font_select(0, m->use_tv_font ? 1 : 0);
    const DatumFontAtlas *f2 = datum_font_select(2, m->use_tv_font ? 1 : 0);
    int32_t hdr_h = dpx(g, g->is_tv ? 52 : 44);
    uint32_t bl_mask = m->is_narrow ? 0u : 0x4u /* BL 2dp corner only */;

    fill_round_rect_mask(g, sr.x, sr.y, sr.w, sr.h, m->r_well, bl_mask, pal->plate);
    if (!m->is_narrow) fill_rect(g, sr.x, sr.y, m->rule_w, sr.h, pal->rule_active);
    fill_rect(g, sr.x, sr.y + sr.h - m->rule_w, sr.w, m->rule_w, pal->rule_active);

    fill_rect(g, sr.x + m->rule_w, sr.y, sr.w - m->rule_w, hdr_h, pal->ground);
    fill_rect(g, sr.x, sr.y + hdr_h - m->rule_w, sr.w, m->rule_w, pal->rule);
    draw_text_atlas(g, f2, sr.x + dpx(g, 16), text_center_baseline(f2, sr.y, hdr_h), title, pal->ink, sr.w / 2);

    if (right_tag && right_tag[0]) {
        int32_t tw = datum_font_measure_utf8(f0, right_tag);
        int32_t tx = sr.x + sr.w - tw - dpx(g, 16);
        if (tag_boxed) {
            int32_t bh = dpx(g, g->is_tv ? 26 : 22);
            RectI br = { tx - dpx(g, 8), sr.y + (hdr_h - bh) / 2, tw + dpx(g, 16), bh };
            draw_rect_outline(g, br.x, br.y, br.w, br.h, tag_col);
            draw_text_atlas(g, f0, tx, text_center_baseline(f0, br.y, br.h), right_tag, tag_col, tw + 2);
        } else {
            draw_text_atlas(g, f0, tx, text_center_baseline(f0, sr.y, hdr_h), right_tag, tag_col, tw + 2);
        }
    }
}

static void draw_kv_row(Comp *g, const DatumMetrics *m, int32_t x, int32_t y, int32_t w, int32_t h, const char *lbl, const char *sub, const char *val) {
    const DatumPalette *pal = datum_palette(g->is_paper);
    const DatumFontAtlas *f0 = datum_font_select(0, m->use_tv_font ? 1 : 0);
    const DatumFontAtlas *f1 = datum_font_select(1, m->use_tv_font ? 1 : 0);
    fill_rect(g, x, y + h - m->rule_w, w, m->rule_w, pal->rule);
    int32_t vw = (val && val[0]) ? datum_font_measure_utf8(f0, val) : 0;
    int32_t right_res = (vw > 0) ? (vw + dpx(g, 28)) : dpx(g, g->is_tv ? 76 : 64);
    int32_t max_lw = w - dpx(g, 20) - right_res;
    if (max_lw < dpx(g, 80)) max_lw = dpx(g, 80);
    if (sub && sub[0]) {
        draw_text_atlas(g, f1, x + dpx(g, 16), y + dpx(g, g->is_tv ? 24 : 20), lbl, pal->ink, max_lw);
        draw_text_atlas(g, f0, x + dpx(g, 16), y + h - dpx(g, g->is_tv ? 12 : 10), sub, pal->ink_secondary, max_lw);
    } else {
        draw_text_atlas(g, f1, x + dpx(g, 16), text_center_baseline(f1, y, h), lbl, pal->ink, max_lw);
    }
    if (val && val[0]) {
        draw_text_atlas(g, f0, x + w - vw - dpx(g, 16), text_center_baseline(f0, y, h), val, pal->ink_secondary, vw + 4);
    }
}

static void draw_indicator_popover(Comp *g, const DatumMetrics *m) {
    const DatumPalette *pal = datum_palette(g->is_paper);
    int32_t hdr_h = dpx(g, g->is_tv ? 52 : 44);
    int32_t row_h = dpx(g, g->is_tv ? 58 : 48);
    int32_t foot_h = dpx(g, g->is_tv ? 54 : 46);
    int32_t sw_w = dpx(g, g->is_tv ? 44 : 34);
    int32_t sw_h = dpx(g, g->is_tv ? 24 : 18);

    if (g->active_sheet == SHEET_NETWORK) {
        RectI sr = rect_popover_sheet(g, m, hdr_h + row_h * 3);
        draw_popover_chrome(g, m, sr, "Network", g->wifi_online ? "Proven" : "Offline",
                            g->wifi_online ? pal->proven : pal->caution, true);
        int32_t y = sr.y + hdr_h;
        draw_kv_row(g, m, sr.x, y, sr.w, row_h, "Wi-Fi", g->wifi_summary, "Settings"); y += row_h;
        draw_kv_row(g, m, sr.x, y, sr.w, row_h, "Bluetooth", "Android host bridge", "Settings"); y += row_h;
        draw_kv_row(g, m, sr.x, y, sr.w, row_h, "Wayland transport", "Host HWC scanout", g->dmabuf_enabled ? "DMA-BUF" : "SHM");
        return;
    }

    if (g->active_sheet == SHEET_SOUND) {
        RectI sr = rect_popover_sheet(g, m, hdr_h + row_h * 2);
        char vstr[16];
        snprintf(vstr, sizeof(vstr), g->audio_muted ? "Muted" : "%d%%", g->volume_pct);
        draw_popover_chrome(g, m, sr, "Sound", vstr, pal->ink_secondary, false);
        int32_t y1 = sr.y + hdr_h;
        fill_rect(g, sr.x, y1 + row_h - m->rule_w, sr.w, m->rule_w, pal->rule);
        /* Machined hairline volume bar (well + rule_active fill — NEVER signal!) */
        int32_t bar_h = dpx(g, g->is_tv ? 22 : 18);
        int32_t bx = sr.x + dpx(g, 16), by = y1 + (row_h - bar_h) / 2, bw = sr.w - dpx(g, 32);
        fill_round_rect_mask(g, bx, by, bw, bar_h, m->r_well, 0xFu, pal->well);
        draw_rect_outline(g, bx, by, bw, bar_h, pal->rule);
        int32_t fw = g->audio_muted ? 0 : ((bw - 2) * g->volume_pct) / 100;
        if (fw > 0) fill_rect(g, bx + 1, by + 1, fw, bar_h - 2, pal->rule_active);

        int32_t y2 = y1 + row_h;
        draw_kv_row(g, m, sr.x, y2, sr.w, row_h, "Mute output", "Android audio sink", NULL);
        draw_datum_switch(g, m, sr.x + sr.w - sw_w - dpx(g, 16), y2 + (row_h - sw_h) / 2, g->audio_muted);
        return;
    }

    if (g->active_sheet == SHEET_BATTERY) {
        RectI sr = rect_popover_sheet(g, m, hdr_h + row_h * 2);
        char bstr[40];
        if (g->battery_pct >= 0) snprintf(bstr, sizeof(bstr), "%d%% · %.24s", g->battery_pct, g->battery_status);
        else snprintf(bstr, sizeof(bstr), "%.32s", g->battery_status);
        uint32_t bcol = (g->battery_pct >= 0 && g->battery_pct <= 20) ? pal->caution : pal->proven;
        draw_popover_chrome(g, m, sr, "Battery", bstr, bcol, false);
        static const char *k_prof[3] = { "Power saver", "Balanced", "Performance" };
        int32_t y = sr.y + hdr_h;
        draw_kv_row(g, m, sr.x, y, sr.w, row_h, "Power profile", "Workstation budget", k_prof[g->power_profile_idx % 3]); y += row_h;
        draw_kv_row(g, m, sr.x, y, sr.w, row_h, "Idle shell load", "Minute-aligned poll", "0.0% CPU");
        return;
    }

    if (g->active_sheet == SHEET_NOTIFICATIONS) {
        int show_n = g->notif_count;
        if (show_n > 4) show_n = 4;
        int32_t list_h = (show_n > 0 ? show_n : 1) * row_h;
        RectI sr = rect_popover_sheet(g, m, hdr_h + row_h + list_h + foot_h);
        draw_popover_chrome(g, m, sr, "Notifications", "Clear all", pal->ink, true);
        int32_t y = sr.y + hdr_h;
        draw_kv_row(g, m, sr.x, y, sr.w, row_h, "Do not disturb", "Suppress toast notices", NULL);
        draw_datum_switch(g, m, sr.x + sr.w - sw_w - dpx(g, 16), y + (row_h - sw_h) / 2, g->dnd_enabled);
        y += row_h;
        if (show_n == 0) {
            draw_kv_row(g, m, sr.x, y, sr.w, row_h, "No notifications", NULL, NULL);
            y += row_h;
        } else {
            for (int i = 0; i < show_n; i++) {
                draw_kv_row(g, m, sr.x, y, sr.w, row_h, g->notifs[i].title, g->notifs[i].body, g->notifs[i].time_str);
                y += row_h;
            }
        }
        int32_t fy = sr.y + sr.h - foot_h;
        fill_rect(g, sr.x + m->rule_w, fy, sr.w - m->rule_w, foot_h - m->rule_w, pal->ground);
        int32_t bh = dpx(g, g->is_tv ? 34 : 28);
        int32_t by = fy + (foot_h - bh) / 2;
        int32_t bw = (sr.w - dpx(g, 40)) / 2;
        RectI b1 = { sr.x + dpx(g, 14), by, bw, bh };
        RectI b2 = { sr.x + sr.w - dpx(g, 14) - bw, by, bw, bh };
        draw_datum_button(g, m, b1, "Test notice", 1 /* primary */);
        draw_datum_button(g, m, b2, "Close", 0);
        return;
    }

    if (g->active_sheet == SHEET_SESSION) {
        RectI sr = rect_popover_sheet(g, m, hdr_h + row_h * 4 + foot_h);
        draw_popover_chrome(g, m, sr, "Session", "Close", pal->ink, true);
        int32_t y = sr.y + hdr_h;
        draw_kv_row(g, m, sr.x, y, sr.w, row_h, "Palette", "Graphite matte / Paper", g->is_paper ? "Paper" : "Graphite"); y += row_h;
        draw_kv_row(g, m, sr.x, y, sr.w, row_h, "External display (TV 1.35x)", "54dp spine, 1.35x type", NULL);
        draw_datum_switch(g, m, sr.x + sr.w - sw_w - dpx(g, 16), y + (row_h - sw_h) / 2, g->is_tv); y += row_h;
        draw_kv_row(g, m, sr.x, y, sr.w, row_h, "Overscan safe inset", "16dp root, 0dp welds", NULL);
        draw_datum_switch(g, m, sr.x + sr.w - sw_w - dpx(g, 16), y + (row_h - sw_h) / 2, g->safe_inset); y += row_h;
        draw_kv_row(g, m, sr.x, y, sr.w, row_h, "Multitasking view", "Dynamic workspaces", "Super+Down"); y += row_h;

        int32_t fy = sr.y + sr.h - foot_h;
        fill_rect(g, sr.x + m->rule_w, fy, sr.w - m->rule_w, foot_h - m->rule_w, pal->ground);
        int32_t bh = dpx(g, g->is_tv ? 34 : 28);
        int32_t by = fy + (foot_h - bh) / 2;
        int32_t bw = (sr.w - dpx(g, 40)) / 2;
        RectI b1 = { sr.x + dpx(g, 14), by, bw, bh };
        RectI b2 = { sr.x + sr.w - dpx(g, 14) - bw, by, bw, bh };
        draw_datum_button(g, m, b1, "Suspend", 0);
        draw_datum_button(g, m, b2, "Shut down", 2 /* stop */);
    }
}

/* Multitasking View: Full Band 2 field strictly below spine (Spine NEVER covered!) */
static void draw_multitasking_view(Comp *g, const DatumMetrics *m) {
    const DatumPalette *pal = datum_palette(g->is_paper);
    const DatumFontAtlas *f0 = datum_font_select(0, m->use_tv_font ? 1 : 0);
    const DatumFontAtlas *f1 = datum_font_select(1, m->use_tv_font ? 1 : 0);
    const DatumFontAtlas *f2 = datum_font_select(2, m->use_tv_font ? 1 : 0);

    fill_rect(g, m->field_x, m->field_y, m->field_w, m->field_h, pal->ground);

    /* Header strip strictly below spine */
    int32_t hdr_h = m->titlebar_h + dpx(g, 10);
    fill_rect(g, m->field_x, m->field_y, m->field_w, hdr_h, pal->ground);
    fill_rect(g, m->field_x, m->field_y + hdr_h - m->rule_w, m->field_w, m->rule_w, pal->rule);
    draw_text_atlas(g, f2, m->field_x + dpx(g, 16), text_center_baseline(f2, m->field_y, hdr_h), "Multitasking view", pal->ink, m->field_w / 2);
    if (!m->is_narrow) {
        const char *hint = "Click preview to focus · drag title onto workspace below";
        int32_t hw = datum_font_measure_utf8(f0, hint);
        int32_t hx = m->field_x + (m->field_w - hw) / 2;
        if (hx > m->field_x + dpx(g, 190)) {
            draw_text_atlas(g, f0, hx, text_center_baseline(f0, m->field_y, hdr_h), hint, pal->ink_secondary, m->field_w / 2);
        }
    }
    int32_t cb_w = dpx(g, 72), cb_h = dpx(g, g->is_tv ? 32 : 26);
    RectI close_btn = { m->field_x + m->field_w - cb_w - dpx(g, 14), m->field_y + (hdr_h - cb_h) / 2, cb_w, cb_h };
    draw_datum_button(g, m, close_btn, "Close", 0);

    /* Dynamic Workspace Strip along bottom (1dp seams, always 1 empty trailing workspace) */
    int32_t ws_h = dpx(g, g->is_tv ? 92 : 72);
    int32_t ws_y = m->field_y + m->field_h - ws_h;
    fill_rect(g, m->field_x, ws_y, m->field_w, ws_h, pal->ground);
    fill_rect(g, m->field_x, ws_y, m->field_w, m->rule_w, pal->rule);

    int ws_cnt = (g->workspace_count >= 2) ? g->workspace_count : 2;
    int32_t tile_w = m->field_w / ws_cnt;
    for (int w = 1; w <= ws_cnt; w++) {
        int32_t tx = m->field_x + (w - 1) * tile_w;
        int32_t tw = (w == ws_cnt) ? (m->field_x + m->field_w - tx) : tile_w;
        bool act = (w == g->active_workspace);
        bool drop = (w == g->mt_hover_ws);
        if (act || drop) {
            fill_rect(g, tx, ws_y + m->rule_w, tw, ws_h - m->rule_w, pal->signal_wash);
            fill_rect(g, tx, ws_y, tw, m->tick_w, pal->signal);
        }
        if (w > 1) fill_rect(g, tx, ws_y, m->rule_w, ws_h, pal->rule);

        int wcnt = 0;
        if (g->snapshot_mode) {
            for (int k = 0; k < g->demo_win_count; k++) if (g->demo_wins[k].active && g->demo_wins[k].workspace == w) wcnt++;
        } else {
            WinRef tmp[16];
            wcnt = collect_toplevels(g, tmp, 16, true, w);
        }
        char wlbl[32], wsub[32];
        snprintf(wlbl, sizeof(wlbl), "Workspace %d", w);
        if (wcnt == 0) snprintf(wsub, sizeof(wsub), "Empty");
        else snprintf(wsub, sizeof(wsub), "%d window%s", wcnt, wcnt == 1 ? "" : "s");
        int32_t l1w = datum_font_measure_utf8(f1, wlbl);
        int32_t l2w = datum_font_measure_utf8(f0, wsub);
        draw_text_atlas(g, f1, tx + (tw - l1w) / 2, ws_y + ws_h / 2 - dpx(g, 2), wlbl, act ? pal->ink : pal->ink_secondary, tw - dpx(g, 12));
        draw_text_atlas(g, f0, tx + (tw - l2w) / 2, ws_y + ws_h / 2 + f0->line_height + dpx(g, 2), wsub, pal->ink_secondary, tw - dpx(g, 12));
    }

    /* Window Preview Cards Stage */
    int32_t stage_y = m->field_y + hdr_h;
    int32_t stage_h = ws_y - stage_y;
    WinRef wins[16];
    int nwin = g->snapshot_mode ? 0 : collect_toplevels(g, wins, 16, true, g->active_workspace);
    int total_cards = g->snapshot_mode ? 0 : nwin;
    if (g->snapshot_mode) {
        for (int k = 0; k < g->demo_win_count; k++) if (g->demo_wins[k].active && g->demo_wins[k].workspace == g->active_workspace) total_cards++;
    }

    if (total_cards == 0) {
        char elbl[64];
        snprintf(elbl, sizeof(elbl), "Workspace %d has no open windows", g->active_workspace);
        int32_t ew = datum_font_measure_utf8(f1, elbl);
        int32_t bx = m->field_x + dpx(g, 24), by = stage_y + dpx(g, 24);
        int32_t bw = m->field_w - dpx(g, 48), bh = dpx(g, 72);
        draw_rect_outline(g, bx, by, bw, bh, pal->rule);
        draw_text_atlas(g, f1, bx + (bw - ew) / 2, text_center_baseline(f1, by, bh), elbl, pal->ink_secondary, bw - dpx(g, 24));
        return;
    }

    int cols = m->is_narrow ? 1 : (total_cards <= 2 ? total_cards : 3);
    if (cols < 1) cols = 1;
    int rows = (total_cards + cols - 1) / cols;
    int32_t pad = dpx(g, 18), gap = dpx(g, 14);
    int32_t card_w = (m->field_w - pad * 2 - gap * (cols - 1)) / cols;
    int32_t card_h = (stage_h - pad * 2 - gap * (rows - 1)) / rows;
    if (card_h > dpx(g, 240)) card_h = dpx(g, 240);
    int32_t head_h = dpx(g, g->is_tv ? 36 : 30);

    int card_i = 0;
    for (int i = 0; i < (g->snapshot_mode ? g->demo_win_count : nwin); i++) {
        bool focused = false;
        const char *title = "Window";
        char dim[48];
        int ci = -1, si = -1;
        if (g->snapshot_mode) {
            const DemoWin *dw = &g->demo_wins[i];
            if (!dw->active || dw->workspace != g->active_workspace) continue;
            focused = (i == g->demo_focused_idx);
            title = dw->title;
            snprintf(dim, sizeof(dim), "%dx%dpx · Workspace %d", dw->w, dw->h, dw->workspace);
        } else {
            ci = wins[i].ci; si = wins[i].si;
            WlSurface *s = &g->clients[ci].surfaces[si];
            focused = (g->active_win_ci == ci && g->active_win_si == si);
            title = s->title[0] ? s->title : (s->app_id[0] ? s->app_id : "Window");
            snprintf(dim, sizeof(dim), "%dx%dpx%s", s->w, s->h, s->is_maximized ? " · Maximised" : "");
        }
        int r = card_i / cols, c = card_i % cols;
        card_i++;
        int32_t cx = m->field_x + pad + c * (card_w + gap);
        int32_t cy = stage_y + pad + r * (card_h + gap);

        fill_rect(g, cx, cy, card_w, card_h, pal->well);
        fill_rect(g, cx, cy, card_w, head_h, pal->plate);
        fill_rect(g, cx, cy + head_h - m->rule_w, card_w, m->rule_w, pal->rule);
        draw_rect_outline(g, cx, cy, card_w, card_h, focused ? pal->rule_active : pal->rule);
        if (focused) fill_rect(g, cx, cy, card_w, m->tick_w, pal->signal);

        draw_text_atlas(g, f1, cx + dpx(g, 12), text_center_baseline(f1, cy, head_h), title, pal->ink, card_w - head_h - dpx(g, 72));
        /* Quick workspace move tag + close button */
        int32_t mv_w = dpx(g, 48);
        int32_t mv_x = cx + card_w - head_h - mv_w - dpx(g, 4);
        int next_ws = (g->active_workspace % ws_cnt) + 1;
        char mv_lbl[16];
        snprintf(mv_lbl, sizeof(mv_lbl), "WS %d", next_ws);
        draw_text_atlas(g, f0, mv_x + dpx(g, 4), text_center_baseline(f0, cy, head_h), mv_lbl, pal->ink_secondary, mv_w);
        fill_rect(g, cx + card_w - head_h, cy, m->rule_w, head_h, pal->rule);
        draw_icon_close(g, cx + card_w - head_h / 2, cy + head_h / 2, dpx(g, 8), pal->ink_secondary);

        RectI body = { cx + 1, cy + head_h, card_w - 2, card_h - head_h - 1 };
        if (ci >= 0 && blit_surface_thumbnail(g, ci, si, body)) {
            /* Live client framebuffer preview rendered */
        } else {
            int32_t dw_px = datum_font_measure_utf8(f0, dim);
            draw_text_atlas(g, f0, body.x + (body.w - dw_px) / 2, text_center_baseline(f0, body.y, body.h), dim, pal->ink_secondary, body.w - dpx(g, 16));
        }
    }
}

static void draw_toast_stack(Comp *g, const DatumMetrics *m) {
    if (g->toast_expire_ns == 0ull || g->dnd_enabled || g->notif_count <= 0) return;
    if (g->active_sheet != SHEET_NONE) return;
    const DatumPalette *pal = datum_palette(g->is_paper);
    const DatumFontAtlas *f0 = datum_font_select(0, m->use_tv_font ? 1 : 0);
    const DatumFontAtlas *f1 = datum_font_select(1, m->use_tv_font ? 1 : 0);
    int32_t tw = m->is_narrow ? (m->field_w - dpx(g, 16)) : dpx(g, 300);
    int32_t th = dpx(g, g->is_tv ? 64 : 52);
    int32_t tx = m->field_x + m->field_w - tw;
    int32_t ty = m->spine_bottom + dpx(g, 8);
    fill_rect(g, tx, ty, tw, th, pal->plate);
    draw_rect_outline(g, tx, ty, tw, th, pal->rule_active);
    fill_rect(g, tx, ty, m->tick_w, th, pal->signal);
    draw_text_atlas(g, f1, tx + dpx(g, 12), ty + dpx(g, g->is_tv ? 24 : 20), g->notifs[0].title, pal->ink, tw - dpx(g, 24));
    draw_text_atlas(g, f0, tx + dpx(g, 12), ty + th - dpx(g, g->is_tv ? 14 : 11), g->notifs[0].body, pal->ink_secondary, tw - dpx(g, 24));
}

/* Band 1 — Wingpanel Top Spine (40dp / 54dp TV): ALWAYS drawn LAST over Band 2! NEVER COVERED! */
static void draw_wingpanel(Comp *g, const DatumMetrics *m) {
    const DatumPalette *pal = datum_palette(g->is_paper);
    const DatumFontAtlas *f0 = datum_font_select(0, m->use_tv_font ? 1 : 0);
    const DatumFontAtlas *f1 = datum_font_select(1, m->use_tv_font ? 1 : 0);

    fill_rect(g, m->frame_x, m->frame_y, m->frame_w, m->spine_h, pal->ground);
    fill_rect(g, m->frame_x, m->spine_bottom - m->rule_w, m->frame_w, m->rule_w, pal->rule);

    /* Left: Applications button (NO window tabs anywhere in Wingpanel!) */
    RectI ar = rect_wingpanel_apps(m);
    bool apps_act = (g->active_sheet == SHEET_APPS);
    if (apps_act) {
        fill_rect(g, ar.x, ar.y, ar.w, ar.h, pal->signal_wash);
        fill_rect(g, ar.x, m->spine_bottom - m->tick_w, ar.w, m->tick_w, pal->signal);
    } else if (g->spine_hover == 0) {
        fill_rect(g, ar.x, ar.y, ar.w, ar.h, pal->plate_hover);
    }
    fill_rect(g, ar.x + ar.w, ar.y, m->rule_w, ar.h, pal->rule);
    int32_t alw = datum_font_measure_utf8(f1, "Applications");
    draw_text_atlas(g, f1, ar.x + (ar.w - alw) / 2, text_center_baseline(f1, ar.y, ar.h), "Applications", pal->ink, ar.w - dpx(g, 8));

    /* Right: 5 monochrome indicators (Network, Sound, Battery, Notifications, Session) */
    static const DatumSheet k_ind_sheets[5] = {
        SHEET_NETWORK, SHEET_SOUND, SHEET_BATTERY, SHEET_NOTIFICATIONS, SHEET_SESSION
    };
    int32_t icon_sz = dpx(g, g->is_tv ? 17 : 13);
    for (int i = 0; i < 5; i++) {
        RectI ir = rect_wingpanel_ind(m, i);
        bool act = (g->active_sheet == k_ind_sheets[i]);
        if (act) {
            fill_rect(g, ir.x, ir.y, ir.w, ir.h, pal->signal_wash);
            fill_rect(g, ir.x, m->spine_bottom - m->tick_w, ir.w, m->tick_w, pal->signal);
        } else if (g->spine_hover == 1 + i) {
            fill_rect(g, ir.x, ir.y, ir.w, ir.h, pal->plate_hover);
        }
        fill_rect(g, ir.x, ir.y, m->rule_w, ir.h, pal->rule);
        /* Part B3: Monochrome glyphs in ink_secondary when idle, ink when active (NEVER signal!) */
        uint32_t gc = act ? pal->ink : pal->ink_secondary;
        int32_t cx = ir.x + ir.w / 2, cy = ir.y + ir.h / 2;
        if (i == 0) draw_icon_network(g, cx, cy, icon_sz, gc, g->wifi_online);
        else if (i == 1) draw_icon_sound(g, cx, cy, icon_sz, gc, g->audio_muted);
        else if (i == 2) draw_icon_battery(g, cx, cy, icon_sz, gc, g->battery_pct);
        else if (i == 3) {
            draw_icon_bell(g, cx, cy, icon_sz, gc);
            if (g->unread_notifs > 0) {
                int32_t pip = dpx(g, g->is_tv ? 6 : 5);
                fill_rect(g, cx + icon_sz / 2 - 1, cy - icon_sz / 2 - 1, pip, pip, pal->signal);
            }
        } else {
            draw_icon_power(g, cx, cy, icon_sz, gc);
        }
    }

    /* Dead Center: Tabular Date & Time (compacts to HH:MM on narrow viewports to avoid collision) */
    time_t now_t = time(NULL);
    struct tm tm_now;
    localtime_r(&now_t, &tm_now);
    g->last_clock_min = tm_now.tm_min;
    static const char *k_days[7] = { "Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat" };
    static const char *k_mons[12] = { "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec" };
    char clk_full[40], clk_short[16];
    snprintf(clk_full, sizeof(clk_full), "%s %d %s · %02d:%02d",
             k_days[tm_now.tm_wday % 7], tm_now.tm_mday, k_mons[tm_now.tm_mon % 12],
             tm_now.tm_hour, tm_now.tm_min);
    snprintf(clk_short, sizeof(clk_short), "%02d:%02d", tm_now.tm_hour, tm_now.tm_min);

    int32_t left_lim = ar.x + ar.w + dpx(g, 10);
    int32_t right_lim = rect_wingpanel_ind(m, 0).x - dpx(g, 10);
    int32_t max_cw = right_lim - left_lim;
    int32_t full_w = datum_font_measure_utf8(f0, clk_full);
    const char *clk_use = (full_w <= max_cw) ? clk_full : clk_short;
    int32_t cw = datum_font_measure_utf8(f0, clk_use);
    int32_t cx = m->frame_x + (m->frame_w - cw) / 2;
    if (cx < left_lim) cx = left_lim;
    if (cx + cw > right_lim) cx = right_lim - cw;
    if (max_cw > dpx(g, 24)) {
        draw_text_atlas(g, f0, cx, text_center_baseline(f0, m->frame_y, m->spine_h), clk_use, pal->ink, max_cw);
    }
}

static void draw_ctx_menu(Comp *g, const DatumMetrics *m) {
    if (!g->ctx_menu_open || g->ctx_count <= 0) return;
    const DatumPalette *pal = datum_palette(g->is_paper);
    const DatumFontAtlas *f1 = datum_font_select(1, m->use_tv_font ? 1 : 0);
    int32_t item_h = dpx(g, g->is_tv ? 38 : 32);
    int32_t mw = dpx(g, g->is_tv ? 240 : 210);
    int32_t mh = g->ctx_count * item_h + dpx(g, 8);
    int32_t mx = g->ctx_menu_x, my = g->ctx_menu_y;
    if (mx + mw > m->field_x + m->field_w) mx = m->field_x + m->field_w - mw - 2;
    if (my + mh > m->field_y + m->field_h) my = m->field_y + m->field_h - mh - 2;
    if (mx < m->field_x) mx = m->field_x;
    if (my < m->spine_bottom) my = m->spine_bottom;
    g->ctx_menu_x = mx; g->ctx_menu_y = my;

    fill_round_rect_mask(g, mx, my, mw, mh, m->r_well, 0xFu, pal->plate);
    draw_rect_outline(g, mx, my, mw, mh, pal->rule_active);
    for (int i = 0; i < g->ctx_count; i++) {
        int32_t iy = my + dpx(g, 4) + i * item_h;
        if (i == g->ctx_menu_hover) {
            fill_rect(g, mx + 1, iy, mw - 2, item_h, pal->plate_hover);
        }
        if (i > 0) fill_rect(g, mx + 1, iy, mw - 2, m->rule_w, pal->rule);
        draw_text_atlas(g, f1, mx + dpx(g, 12), text_center_baseline(f1, iy, item_h), g->ctx_items[i].label, pal->ink, mw - dpx(g, 24));
    }
}

/* Unified compositor scene assembly (used identically by live HWC loop and --render-snapshot) */
static void compose_desktop_scene(Comp *g) {
    DatumMetrics m;
    datum_compute_metrics(g, &m);
    const DatumPalette *pal = datum_palette(g->is_paper);

    reset_clip(g);
    WinRef wins[32];
    int nwin = g->snapshot_mode ? 0 : collect_toplevels(g, wins, 32, false, g->active_workspace);
    int demo_vis = 0;
    if (g->snapshot_mode) {
        for (int i = 0; i < g->demo_win_count; i++) {
            if (g->demo_wins[i].active && g->demo_wins[i].workspace == g->active_workspace) demo_vis++;
        }
    }

    draw_field_background(g, &m, nwin + demo_vis);

    /* Band 2 is strictly clipped to [field_x..field_x+field_w, spine_bottom..field_y+field_h] */
    set_clip(g, m.field_x, m.spine_bottom, m.field_w, m.field_h);

    /* Layer 1: Stacked windows on active workspace */
    if (g->snapshot_mode) {
        for (int i = g->demo_win_count - 1; i >= 0; i--) {
            const DemoWin *dw = &g->demo_wins[i];
            if (!dw->active || dw->workspace != g->active_workspace) continue;
            draw_ssd_frame_box(g, &m, dw->x, dw->y, dw->w, dw->h, dw->title, i == g->demo_focused_idx, dw->maximized);
            draw_demo_window_interior(g, &m, dw);
        }
    } else {
        for (int i = 0; i < nwin; i++) {
            WlSurface *s = &g->clients[wins[i].ci].surfaces[wins[i].si];
            if (s->has_ssd && !s->is_fullscreen) {
                draw_ssd_frame(g, &m, wins[i].ci, wins[i].si, s);
            }
            composite_surface_and_subsurfaces(g, wins[i].ci, wins[i].si, s->x, s->y, 0);
        }
    }

    /* Layer 2: Snap preview (while dragging window toward edge) */
    draw_snap_preview(g, &m);

    /* Layer 3: zwlr_layer_shell_v1 surfaces */
    for (int ci = 0; ci < WL_MAX_CLIENTS; ci++) {
        WlClient *c = &g->clients[ci];
        if (!c->active) continue;
        for (int si = 0; si < WL_MAX_SURFACES; si++) {
            WlSurface *s = &c->surfaces[si];
            if (s->in_use && s->mapped && s->layer_surf_id != 0) {
                composite_surface_and_subsurfaces(g, ci, si, s->x, s->y, 0);
            }
        }
    }

    /* Layer 4: Plank centred bottom dock (intellihide) */
    draw_plank_dock(g, &m);

    /* Layer 5: Wayland xdg_popup menus */
    for (int ci = 0; ci < WL_MAX_CLIENTS; ci++) {
        WlClient *c = &g->clients[ci];
        if (!c->active) continue;
        for (int si = 0; si < WL_MAX_SURFACES; si++) {
            WlSurface *s = &c->surfaces[si];
            if (s->in_use && s->mapped && s->xdg_popup_id != 0) {
                composite_surface_and_subsurfaces(g, ci, si, s->x, s->y, 0);
            }
        }
    }

    /* Layer 6: Right-welded toast notifications */
    draw_toast_stack(g, &m);

    /* Layer 7: Scrim strictly below spine + Single active L1 welded sheet or Multitasking view */
    if (g->active_sheet != SHEET_NONE) {
        if (g->active_sheet == SHEET_MULTITASKING) {
            draw_multitasking_view(g, &m);
        } else {
            /* Scrim sits strictly below Wingpanel (y >= spine_bottom) */
            fill_rect(g, m.field_x, m.spine_bottom, m.field_w, m.field_h, pal->scrim);
            if (g->active_sheet == SHEET_APPS) draw_apps_sheet(g, &m);
            else if (g->active_sheet == SHEET_SETTINGS) draw_settings_sheet(g, &m);
            else draw_indicator_popover(g, &m);
        }
    }

    /* Layer 8: Pointer-anchored 2dp context menu (still clipped below spine) */
    draw_ctx_menu(g, &m);

    /* Layer 9 (FINAL): Band 1 — Wingpanel Top Spine (NEVER covered by anything in Band 2!) */
    reset_clip(g);
    draw_wingpanel(g, &m);
}

/* Check if a single fullscreen DMA-BUF surface qualifies for zero-CPU-copy Host Vulkan scanout */
static int find_direct_dmabuf_scanout(Comp *g, int *out_ci, int *out_si) {
    /* In DATUM shell, Wingpanel spine is never covered; direct full-screen bypass only if no shell chrome is open and buffer fills fb */
    if (!g->dmabuf_enabled || g->active_sheet != SHEET_NONE || g->ctx_menu_open) return -1;
    for (int ci = 0; ci < WL_MAX_CLIENTS; ci++) {
        WlClient *c = &g->clients[ci];
        if (!c->active) continue;
        for (int si = 0; si < WL_MAX_SURFACES; si++) {
            WlSurface *s = &c->surfaces[si];
            if (s->in_use && s->mapped && (s->xdg_popup_id != 0 || s->layer_surf_id != 0)) return -1;
        }
    }
    int aci = g->active_win_ci, asi = g->active_win_si;
    if (aci < 0 || asi < 0 || !g->clients[aci].active) return -1;
    WlClient *c = &g->clients[aci];
    WlSurface *s = &c->surfaces[asi];
    if (!s->in_use || !s->mapped || !s->is_fullscreen || s->is_minimized) return -1;
    if (s->committed_buf_idx < 0 || s->committed_buf_idx >= WL_MAX_BUFFERS) return -1;
    WlBuffer *b = &c->buffers[s->committed_buf_idx];
    if (!b->in_use || !b->is_dmabuf || b->dmabuf_fd < 0 || b->offset != 0u) return -1;
    if (b->format != DRM_FORMAT_XRGB8888 && b->format != DRM_FORMAT_ARGB8888) return -1;
    if ((uint32_t)b->width != g->fb_w || (uint32_t)b->height != g->fb_h) return -1;
    /* R15 (audit F-32): F-3's TOCTOU fix validated the fd span at create time and
     * the CPU-blit path re-fstats before every mmap — but this path forwarded the
     * fd to the host with no present-time re-check. A guest that passes a memfd,
     * clears create-time validation, then ftruncates it to 0 before going
     * fullscreen makes the host mmap stride*height past EOF → SIGBUS kills the
     * whole app process. Re-validate the span at the handoff (fail closed → the
     * SHM compose path takes over). */
    {
        uint64_t span = (uint64_t)(b->stride < 0 ? 0 : b->stride) * (uint64_t)(uint32_t)b->height + (uint64_t)b->offset;
        struct stat st;
        if (b->stride <= 0 || fstat(b->dmabuf_fd, &st) != 0 || st.st_size <= 0 ||
            span > (uint64_t)st.st_size) {
            return -1;
        }
    }
    *out_ci = aci;
    *out_si = asi;
    return b->dmabuf_fd;
}

static void fire_pending_frame_callbacks(Comp *g) {
    uint32_t ms = now_ms();
    for (int ci = 0; ci < WL_MAX_CLIENTS; ci++) {
        WlClient *c = &g->clients[ci];
        if (!c->active) continue;
        for (int si = 0; si < WL_MAX_SURFACES; si++) {
            WlSurface *s = &c->surfaces[si];
            if (s->in_use && s->active_cb_id != 0) {
                uint32_t cb = s->active_cb_id;
                s->active_cb_id = 0;
                uint32_t p[1] = { ms };
                wl_send_msg(g, ci, cb, 0 /* done */, p, 1, -1);
                wl_del_obj(g, ci, cb);
            }
        }
    }
}

static void present_frame_if_ready(Comp *g, bool force) {
    if (!g->scene_dirty && !force) return;
    if (g->hwc_fd < 0 || !g->fb_px) return;

    uint64_t now = now_ns();
    if (!force && (g->frame_seq - g->ack_seq) >= MAX_IN_FLIGHT && (now - g->last_commit_ns) < ACK_WATCHDOG_NS) {
        return;
    }

    int dci = -1, dsi = -1;
    int direct_fd = find_direct_dmabuf_scanout(g, &dci, &dsi);
    if (direct_fd >= 0) {
        WlClient *c = &g->clients[dci];
        WlSurface *s = &c->surfaces[dsi];
        WlBuffer *b = &c->buffers[s->committed_buf_idx];
        g->frame_seq++;
        PresentPacket pkt;
        memset(&pkt, 0, sizeof(pkt));
        pkt.type = PKT_DMABUF_COMMIT;
        pkt.rect_count = 1u;
        pkt.seq = g->frame_seq;
        pkt.width = (uint32_t)b->width;
        pkt.height = (uint32_t)b->height;
        pkt.stride = (uint32_t)b->stride;
        /* D8: report the committed buffer's actual DRM fourcc (ARGB8888/XRGB8888),
         * exactly like presentd's EDMA relay — not a hardcoded HWC SHM format */
        pkt.format = b->format;
        pkt.rects[0].x2 = (uint16_t)b->width;
        pkt.rects[0].y2 = (uint16_t)b->height;
        if (send_hwc_packet(g->hwc_fd, &pkt, &direct_fd, 1) == 0) {
            if (!s->buf_released) {
                s->buf_released = true;
                wl_send_msg(g, dci, b->obj_id, 0 /* release */, NULL, 0, -1);
            }
            CtrlHeader *hdr = (CtrlHeader *)g->ctrl_map;
            /* D5: match presentd — release-store the host-shared sequence fields */
            __atomic_store_n(&hdr->frame_seq, g->frame_seq, __ATOMIC_RELEASE);
            hdr->transport_mode = MODE_DMABUF_GPU;
            g->last_commit_ns = now;
            g->scene_dirty = false;
            tiles_reset(&g->dirty_tiles);
            fire_pending_frame_callbacks(g);
            return;
        }
        /* R15 (audit F-30): a failed direct-scanout send must NOT fall through to
         * the SHM path on the same fd — send_hwc_packet never escapes with EAGAIN
         * (a poll timeout is surfaced as ETIMEDOUT), so any −1 here means fatal or
         * timed-out-mid-flush, possibly with N of the 96 bytes already on the wire.
         * The SHM PKT_FRAME_COMMIT would splice onto that orphaned tail and desync
         * the host's framing permanently. Close and return; the reconnect path does
         * mark_dirty_full + a forced present, so nothing is lost. */
        if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
            wlog("HWC direct-scanout send failed (errno=%d); waiting for reconnect", errno);
            close(g->hwc_fd);
            g->hwc_fd = -1;
            g->hwc_rx_len = 0;
            return;
        }
    }

    compose_desktop_scene(g);

    g->frame_seq++;
    PresentPacket pkt;
    memset(&pkt, 0, sizeof(pkt));
    pkt.type = PKT_FRAME_COMMIT;
    pkt.seq = g->frame_seq;
    pkt.width = g->fb_w;
    pkt.height = g->fb_h;
    pkt.stride = g->fb_stride;
    pkt.format = FMT_BGRX8888;
    if (g->dirty_tiles.count == 0 || force) {
        pkt.rect_count = 1u;
        pkt.rects[0].x1 = 0; pkt.rects[0].y1 = 0;
        pkt.rects[0].x2 = (uint16_t)g->fb_w; pkt.rects[0].y2 = (uint16_t)g->fb_h;
    } else {
        pkt.rect_count = g->dirty_tiles.count;
        for (uint32_t i = 0; i < g->dirty_tiles.count; i++) pkt.rects[i] = g->dirty_tiles.tiles[i];
    }

    CtrlHeader *hdr = (CtrlHeader *)g->ctrl_map;
    /* D5: match presentd — release-store the host-shared sequence fields */
    __atomic_store_n(&hdr->frame_seq, g->frame_seq, __ATOMIC_RELEASE);
    hdr->transport_mode = MODE_SHM_DIRECT;

    if (send_hwc_packet(g->hwc_fd, &pkt, NULL, 0) != 0) {
        if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
            wlog("HWC send failed (errno=%d); waiting for reconnect", errno);
            close(g->hwc_fd);
            g->hwc_fd = -1;
            g->hwc_rx_len = 0;
        }
    } else {
        g->last_commit_ns = now;
        g->scene_dirty = false;
        tiles_reset(&g->dirty_tiles);
        fire_pending_frame_callbacks(g);
    }
}

/* ==================== CLIPBOARD BRIDGE (ANDROID <-> WAYLAND) ==================== */
static void send_host_clipboard_to_client(Comp *g, int ci) {
    if (ci < 0 || ci >= WL_MAX_CLIENTS || g->host_clip_len == 0) return;
    WlClient *c = &g->clients[ci];
    if (!c->active || c->data_dev_id == 0) return;

    /* R15 (audit F-37): every Android->Linux clipboard copy minted a fresh
     * 0xFF100000+ offer and overwrote srv_offer_id — a client that never sends
     * wl_data_offer.destroy (opcode 2) filled its 768-entry object table and
     * self-wedged (wl_add_obj fails for all new objects). Retire the previous
     * server-minted offer first (if the client already destroyed it, the sweep
     * finds nothing and we mint fresh as before): at most one live server offer
     * per client, so repeated copies can never accumulate. */
    if (c->srv_offer_id != 0u) {
        for (int i = 0; i < WL_MAX_OBJECTS; i++) {
            if (c->objs[i].kind == OBJ_DATA_OFFER && c->objs[i].id == c->srv_offer_id) {
                wl_del_obj(g, ci, c->srv_offer_id);
                break;
            }
        }
    }
    uint32_t oid = 0xFF100000u + (++c->next_srv_id);
    if (!wl_add_obj_server(c, oid, OBJ_DATA_OFFER, 0)) return;
    c->srv_offer_id = oid;

    uint32_t dp[1] = { oid };
    wl_send_msg(g, ci, c->data_dev_id, 0 /* data_offer */, dp, 1, -1);

    uint32_t mp[32];
    size_t mw = wl_put_str(mp, "text/plain;charset=utf-8");
    wl_send_msg(g, ci, oid, 0 /* offer */, mp, mw, -1);
    mw = wl_put_str(mp, "text/plain");
    wl_send_msg(g, ci, oid, 0 /* offer */, mp, mw, -1);
    mw = wl_put_str(mp, "UTF8_STRING");
    wl_send_msg(g, ci, oid, 0 /* offer */, mp, mw, -1);

    wl_send_msg(g, ci, c->data_dev_id, 5 /* selection */, dp, 1, -1);
}

static void handle_clipboard_sync(Comp *g, int32_t dir) {
    if (dir == 0) {
        /* Android -> Linux */
        int fd = open(CLIP_IN_PATH, O_RDONLY | O_CLOEXEC);
        if (fd < 0) return;
        ssize_t n = read(fd, g->host_clip, CLIP_MAX_BYTES - 1);
        close(fd);
        if (n <= 0) return;
        g->host_clip[n] = '\0';
        g->host_clip_len = (size_t)n;
        g->sel_ci = -1;
        if (g->kbd_ci >= 0) send_host_clipboard_to_client(g, g->kbd_ci);
    } else if (dir == 1) {
        /* Linux -> Android */
        if (g->sel_ci < 0 || g->sel_ci >= WL_MAX_CLIENTS) return;
        WlClient *c = &g->clients[g->sel_ci];
        if (!c->active || c->data_src_id == 0) return;
        int pfd[2];
        if (pipe(pfd) != 0) return;
        fcntl(pfd[0], F_SETFL, O_NONBLOCK);
        uint32_t sp[32];
        size_t sw = wl_put_str(sp, "text/plain;charset=utf-8");
        wl_send_msg(g, g->sel_ci, c->data_src_id, 1 /* send(mime, fd) */, sp, sw, pfd[1]);
        /* pfd[1] ownership passes to wl_send_raw (queued if socket is full) */

        /* Brief non-blocking drain (up to 90ms) */
        char buf[65536];
        size_t got = 0;
        uint64_t end_ns = now_ns() + 90000000ull;
        while (got + 1 < sizeof(buf) && now_ns() < end_ns) {
            struct pollfd pf = { pfd[0], POLLIN, 0 };
            int pr = poll(&pf, 1, 15);
            if (pr <= 0) { if (got > 0) break; continue; }
            ssize_t r = read(pfd[0], buf + got, sizeof(buf) - 1 - got);
            if (r <= 0) break;
            got += (size_t)r;
        }
        close(pfd[0]);
        if (got > 0) {
            int ofd = open(CLIP_OUT_PATH ".tmp", O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0666);
            if (ofd >= 0) {
                ssize_t w = write(ofd, buf, got);
                (void)w;
                close(ofd);
                rename(CLIP_OUT_PATH ".tmp", CLIP_OUT_PATH);
            }
        }
    }
}

/* ==================== HIT TESTING & SHELL INTERACTION ==================== */
static void dismiss_all_popups(Comp *g) {
    bool changed = false;
    for (int ci = 0; ci < WL_MAX_CLIENTS; ci++) {
        WlClient *c = &g->clients[ci];
        if (!c->active) continue;
        for (int si = 0; si < WL_MAX_SURFACES; si++) {
            WlSurface *s = &c->surfaces[si];
            if (s->in_use && s->xdg_popup_id != 0 && s->mapped) {
                wl_send_msg(g, ci, s->xdg_popup_id, 1 /* popup_done */, NULL, 0, -1);
                s->mapped = false;
                changed = true;
            }
        }
    }
    if (changed) mark_dirty_full(g);
}

/* Pick topmost Wayland surface under (px, py) on active workspace */
static bool pick_surface(Comp *g, int32_t px, int32_t py, int *out_ci, int *out_si, int32_t *out_lx, int32_t *out_ly) {
    /* 1. Popups first */
    for (int ci = WL_MAX_CLIENTS - 1; ci >= 0; ci--) {
        WlClient *c = &g->clients[ci];
        if (!c->active) continue;
        for (int si = WL_MAX_SURFACES - 1; si >= 0; si--) {
            WlSurface *s = &c->surfaces[si];
            if (s->in_use && s->mapped && s->xdg_popup_id != 0 && s->w > 0 && s->h > 0) {
                if (px >= s->x && py >= s->y && px < s->x + s->w && py < s->y + s->h) {
                    *out_ci = ci; *out_si = si;
                    *out_lx = px - s->x; *out_ly = py - s->y;
                    return true;
                }
            }
        }
    }
    /* 2. Layer surfaces */
    for (int ci = WL_MAX_CLIENTS - 1; ci >= 0; ci--) {
        WlClient *c = &g->clients[ci];
        if (!c->active) continue;
        for (int si = WL_MAX_SURFACES - 1; si >= 0; si--) {
            WlSurface *s = &c->surfaces[si];
            if (s->in_use && s->mapped && s->layer_surf_id != 0 && s->w > 0 && s->h > 0) {
                if (px >= s->x && py >= s->y && px < s->x + s->w && py < s->y + s->h) {
                    *out_ci = ci; *out_si = si;
                    *out_lx = px - s->x; *out_ly = py - s->y;
                    return true;
                }
            }
        }
    }
    /* 3. Toplevels on active workspace in descending Z order (checking child subsurfaces first!) */
    WinRef wins[32];
    int nwin = collect_toplevels(g, wins, 32, false, g->active_workspace);
    for (int i = nwin - 1; i >= 0; i--) {
        int ci = wins[i].ci, si = wins[i].si;
        WlClient *c = &g->clients[ci];
        WlSurface *s = &c->surfaces[si];
        for (int subi = WL_MAX_SURFACES - 1; subi >= 0; subi--) {
            WlSurface *sub = &c->surfaces[subi];
            if (sub->in_use && sub->mapped && sub->subsurf_id != 0 && sub->parent_surf_idx == si && sub->w > 0 && sub->h > 0) {
                int32_t sx = s->x + sub->sub_x, sy = s->y + sub->sub_y;
                if (px >= sx && py >= sy && px < sx + sub->w && py < sy + sub->h) {
                    *out_ci = ci; *out_si = subi;
                    *out_lx = px - sx; *out_ly = py - sy;
                    return true;
                }
            }
        }
        if (px >= s->x && py >= s->y && px < s->x + s->w && py < s->y + s->h) {
            *out_ci = ci; *out_si = si;
            *out_lx = px - s->x; *out_ly = py - s->y;
            return true;
        }
    }
    return false;
}

static bool rect_contains(RectI r, int32_t px, int32_t py) {
    return px >= r.x && py >= r.y && px < r.x + r.w && py < r.y + r.h;
}

static void open_desktop_ctx_menu(Comp *g, int32_t px, int32_t py) {
    g->ctx_count = 0;
    g->ctx_target_ci = -1;
    g->ctx_target_si = -1;
    g->ctx_target_app = -1;
    snprintf(g->ctx_items[g->ctx_count].label, sizeof(g->ctx_items[0].label), "Open terminal");
    g->ctx_items[g->ctx_count++].action = CTX_OPEN_TERM;
    snprintf(g->ctx_items[g->ctx_count].label, sizeof(g->ctx_items[0].label), "Open files");
    g->ctx_items[g->ctx_count++].action = CTX_OPEN_FILES;
    snprintf(g->ctx_items[g->ctx_count].label, sizeof(g->ctx_items[0].label), "Applications");
    g->ctx_items[g->ctx_count++].action = CTX_OPEN_APPS;
    snprintf(g->ctx_items[g->ctx_count].label, sizeof(g->ctx_items[0].label), "Multitasking view");
    g->ctx_items[g->ctx_count++].action = CTX_OPEN_MULTITASK;
    snprintf(g->ctx_items[g->ctx_count].label, sizeof(g->ctx_items[0].label),
             g->is_paper ? "Switch to Graphite matte" : "Switch to Drafting paper");
    g->ctx_items[g->ctx_count++].action = CTX_TOGGLE_THEME;
    g->ctx_menu_open = true;
    g->ctx_menu_x = px;
    g->ctx_menu_y = py;
    g->ctx_menu_hover = -1;
    mark_dirty_full(g);
}

static void open_window_ctx_menu(Comp *g, int ci, int si, int32_t px, int32_t py) {
    WlSurface *s = &g->clients[ci].surfaces[si];
    int next_ws = (s->workspace % g->workspace_count) + 1;
    g->ctx_count = 0;
    g->ctx_target_ci = ci;
    g->ctx_target_si = si;
    g->ctx_target_app = -1;
    snprintf(g->ctx_items[g->ctx_count].label, sizeof(g->ctx_items[0].label), "Snap left half");
    g->ctx_items[g->ctx_count++].action = CTX_WIN_SNAP_LHALF;
    snprintf(g->ctx_items[g->ctx_count].label, sizeof(g->ctx_items[0].label), "Snap right half");
    g->ctx_items[g->ctx_count++].action = CTX_WIN_SNAP_RHALF;
    snprintf(g->ctx_items[g->ctx_count].label, sizeof(g->ctx_items[0].label), "Snap left 1/3");
    g->ctx_items[g->ctx_count++].action = CTX_WIN_SNAP_LTHIRD;
    snprintf(g->ctx_items[g->ctx_count].label, sizeof(g->ctx_items[0].label), "Snap centre 1/3");
    g->ctx_items[g->ctx_count++].action = CTX_WIN_SNAP_CTHIRD;
    snprintf(g->ctx_items[g->ctx_count].label, sizeof(g->ctx_items[0].label), "Snap right 1/3");
    g->ctx_items[g->ctx_count++].action = CTX_WIN_SNAP_RTHIRD;
    snprintf(g->ctx_items[g->ctx_count].label, sizeof(g->ctx_items[0].label), s->is_maximized ? "Restore" : "Maximise");
    g->ctx_items[g->ctx_count++].action = CTX_WIN_MAX;
    snprintf(g->ctx_items[g->ctx_count].label, sizeof(g->ctx_items[0].label), "Move to Workspace %d", next_ws);
    g->ctx_items[g->ctx_count++].action = CTX_WIN_NEXT_WS;
    snprintf(g->ctx_items[g->ctx_count].label, sizeof(g->ctx_items[0].label), "Close window");
    g->ctx_items[g->ctx_count++].action = CTX_WIN_CLOSE;
    g->ctx_menu_open = true;
    g->ctx_menu_x = px;
    g->ctx_menu_y = py;
    g->ctx_menu_hover = -1;
    mark_dirty_full(g);
}

static void open_dock_ctx_menu(Comp *g, int app_idx, int32_t px, int32_t py) {
    if (app_idx < 0 || app_idx >= g->app_count) return;
    bool pinned = is_app_pinned(g, app_idx);
    g->ctx_count = 0;
    g->ctx_target_ci = -1;
    g->ctx_target_si = -1;
    g->ctx_target_app = app_idx;
    snprintf(g->ctx_items[g->ctx_count].label, sizeof(g->ctx_items[0].label), "Open %.36s", g->apps[app_idx].name);
    g->ctx_items[g->ctx_count++].action = CTX_DOCK_OPEN;
    snprintf(g->ctx_items[g->ctx_count].label, sizeof(g->ctx_items[0].label), pinned ? "Unpin from dock" : "Pin to dock");
    g->ctx_items[g->ctx_count++].action = CTX_DOCK_PIN_TOGGLE;
    g->ctx_menu_open = true;
    g->ctx_menu_x = px;
    g->ctx_menu_y = py;
    g->ctx_menu_hover = -1;
    mark_dirty_full(g);
}

static void execute_ctx_action(Comp *g, CtxAction act) {
    switch (act) {
        case CTX_OPEN_TERM: {
            const char *term = bin_exists("foot") ? "foot" : bin_exists("xfce4-terminal") ? "xfce4-terminal"
                             : bin_exists("mate-terminal") ? "mate-terminal" : bin_exists("qterminal") ? "qterminal" : "foot";
            spawn_detached_app(term);
            break;
        }
        case CTX_OPEN_FILES: {
            const char *fm = bin_exists("thunar") ? "thunar" : bin_exists("caja") ? "caja"
                           : bin_exists("pcmanfm-qt") ? "pcmanfm-qt" : bin_exists("nautilus") ? "nautilus" : "dolphin";
            spawn_detached_app(fm);
            break;
        }
        case CTX_OPEN_APPS:
            open_sheet(g, SHEET_APPS);
            break;
        case CTX_OPEN_MULTITASK:
            open_sheet(g, SHEET_MULTITASKING);
            break;
        case CTX_TOGGLE_THEME:
            datum_toggle_theme(g);
            break;
        case CTX_WIN_SNAP_LHALF:
        case CTX_WIN_SNAP_RHALF:
        case CTX_WIN_SNAP_LTHIRD:
        case CTX_WIN_SNAP_CTHIRD:
        case CTX_WIN_SNAP_RTHIRD:
        case CTX_WIN_MAX:
        case CTX_WIN_NEXT_WS:
        case CTX_WIN_CLOSE: {
            int ci = g->ctx_target_ci, si = g->ctx_target_si;
            if (ci >= 0 && ci < WL_MAX_CLIENTS && si >= 0 && si < WL_MAX_SURFACES && g->clients[ci].active) {
                WlSurface *s = &g->clients[ci].surfaces[si];
                if (s->in_use && s->xdg_toplevel_id != 0) {
                    if (act == CTX_WIN_SNAP_LHALF) snap_toplevel_window(g, ci, si, SNAP_LEFT_HALF);
                    else if (act == CTX_WIN_SNAP_RHALF) snap_toplevel_window(g, ci, si, SNAP_RIGHT_HALF);
                    else if (act == CTX_WIN_SNAP_LTHIRD) snap_toplevel_window(g, ci, si, SNAP_LEFT_THIRD);
                    else if (act == CTX_WIN_SNAP_CTHIRD) snap_toplevel_window(g, ci, si, SNAP_CENTER_THIRD);
                    else if (act == CTX_WIN_SNAP_RTHIRD) snap_toplevel_window(g, ci, si, SNAP_RIGHT_THIRD);
                    else if (act == CTX_WIN_MAX) snap_toplevel_window(g, ci, si, s->is_maximized ? SNAP_NONE : SNAP_MAX);
                    else if (act == CTX_WIN_NEXT_WS) {
                        s->workspace = (s->workspace % g->workspace_count) + 1;
                        reconcile_workspaces(g);
                        wl_focus_next_topmost(g);
                        mark_dirty_full(g);
                    } else if (act == CTX_WIN_CLOSE) {
                        wl_send_msg(g, ci, s->xdg_toplevel_id, 1 /* close */, NULL, 0, -1);
                    }
                }
            }
            break;
        }
        case CTX_DOCK_OPEN:
            launch_or_focus_app(g, g->ctx_target_app);
            break;
        case CTX_DOCK_PIN_TOGGLE:
            toggle_dock_pin(g, g->ctx_target_app);
            break;
        default:
            break;
    }
}

static bool handle_sheet_click(Comp *g, const DatumMetrics *m, int32_t btn, bool down) {
    int32_t px = g->ptr_x, py = g->ptr_y;
    if (g->active_sheet == SHEET_NONE) return false;
    if (py < m->spine_bottom) return false; /* Let Wingpanel handle clicks on Band 1 */

    if (g->active_sheet == SHEET_MULTITASKING) {
        int32_t hdr_h = m->titlebar_h + dpx(g, 10);
        int32_t ws_h = dpx(g, g->is_tv ? 92 : 72);
        int32_t ws_y = m->field_y + m->field_h - ws_h;
        int32_t stage_y = m->field_y + hdr_h;
        int32_t stage_h = ws_y - stage_y;
        int ws_cnt = g->workspace_count;
        if (ws_cnt < 2) ws_cnt = 2;
        int32_t tile_w = m->field_w / ws_cnt;

        /* Release drag of a window preview onto a workspace tile */
        if (!down) {
            if (g->mt_drag_ci >= 0 && g->mt_drag_si >= 0) {
                if (py >= ws_y && py < ws_y + ws_h && px >= m->field_x && px < m->field_x + m->field_w) {
                    int target_ws = ((px - m->field_x) / (tile_w > 0 ? tile_w : 1)) + 1;
                    if (target_ws < 1) target_ws = 1;
                    if (target_ws > ws_cnt) target_ws = ws_cnt;
                    if (g->clients[g->mt_drag_ci].active) {
                        WlSurface *s = &g->clients[g->mt_drag_ci].surfaces[g->mt_drag_si];
                        if (s->in_use && s->xdg_toplevel_id != 0) {
                            s->workspace = target_ws;
                            reconcile_workspaces(g);
                            wl_focus_next_topmost(g);
                        }
                    }
                }
                g->mt_drag_ci = -1;
                g->mt_drag_si = -1;
                g->mt_hover_ws = -1;
                mark_dirty_full(g);
            }
            return true;
        }
        if (btn != 1) return true;

        /* Close Multitasking button in top-right of header */
        int32_t close_w = dpx(g, 76);
        int32_t close_x = m->field_x + m->field_w - close_w - dpx(g, 16);
        if (py < stage_y && px >= close_x && px < close_x + close_w) {
            close_sheets(g);
            return true;
        }

        /* Bottom dynamic workspace strip click */
        if (py >= ws_y && py < ws_y + ws_h) {
            int target_ws = ((px - m->field_x) / (tile_w > 0 ? tile_w : 1)) + 1;
            if (target_ws < 1) target_ws = 1;
            if (target_ws > ws_cnt) target_ws = ws_cnt;
            switch_workspace(g, target_ws);
            return true;
        }

        /* Window preview cards on active workspace */
        WinRef wins[16];
        int nwin = collect_toplevels(g, wins, 16, true, g->active_workspace);
        if (nwin > 0 && stage_h > dpx(g, 80)) {
            int cols = m->is_narrow ? 1 : (nwin <= 2 ? nwin : 3);
            if (cols < 1) cols = 1;
            int rows = (nwin + cols - 1) / cols;
            int32_t pad = dpx(g, 18);
            int32_t gap = dpx(g, 14);
            int32_t card_w = (m->field_w - pad * 2 - gap * (cols - 1)) / cols;
            int32_t card_h = (stage_h - pad * 2 - gap * (rows - 1)) / rows;
            if (card_h > dpx(g, 240)) card_h = dpx(g, 240);
            int32_t head_h = dpx(g, g->is_tv ? 36 : 30);

            for (int i = 0; i < nwin; i++) {
                int r = i / cols, col = i % cols;
                int32_t cx = m->field_x + pad + col * (card_w + gap);
                int32_t cy = stage_y + pad + r * (card_h + gap);
                RectI card = { cx, cy, card_w, card_h };
                if (rect_contains(card, px, py)) {
                    int ci = wins[i].ci, si = wins[i].si;
                    WlSurface *s = &g->clients[ci].surfaces[si];
                    /* Close button on top-right of preview header */
                    if (py < cy + head_h && px >= cx + card_w - head_h) {
                        wl_send_msg(g, ci, s->xdg_toplevel_id, 1 /* close */, NULL, 0, -1);
                        return true;
                    }
                    /* Quick move-to-next-workspace button adjacent to close */
                    int32_t mv_w = dpx(g, 52);
                    if (py < cy + head_h && px >= cx + card_w - head_h - mv_w - dpx(g, 4)) {
                        s->workspace = (s->workspace % g->workspace_count) + 1;
                        reconcile_workspaces(g);
                        wl_focus_next_topmost(g);
                        mark_dirty_full(g);
                        return true;
                    }
                    /* Click preview body -> focus window & exit multitasking, or start drag if moving */
                    if (py < cy + head_h) {
                        g->mt_drag_ci = ci;
                        g->mt_drag_si = si;
                        return true;
                    }
                    s->is_minimized = false;
                    wl_set_keyboard_focus(g, ci, si);
                    close_sheets(g);
                    return true;
                }
            }
        }
        return true;
    }

    if (!down) return true;

    if (g->active_sheet == SHEET_APPS) {
        RectI sr = rect_apps_sheet(g, m);
        if (!rect_contains(sr, px, py)) {
            close_sheets(g);
            return true;
        }
        int32_t pad = dpx(g, 12);
        int32_t search_h = dpx(g, g->is_tv ? 42 : 34);
        int32_t tabs_y = sr.y + pad + search_h + pad;
        int32_t tabs_h = dpx(g, g->is_tv ? 40 : 34);
        int32_t list_y = tabs_y + tabs_h;
        int32_t list_h = sr.y + sr.h - list_y;

        /* Segmented tabs: Grid | Categories */
        if (py >= tabs_y && py < list_y && btn == 1) {
            int new_tab = (px < sr.x + sr.w / 2) ? 0 : 1;
            if (new_tab != g->apps_tab) {
                g->apps_tab = new_tab;
                g->apps_scroll = 0;
                mark_dirty_full(g);
            }
            return true;
        }

        if (py >= list_y && py < sr.y + sr.h && list_h > 0) {
            int filtered[MAX_LAUNCHER_APPS];
            int fcnt = collect_filtered_apps(g, filtered, MAX_LAUNCHER_APPS);
            if (g->apps_tab == 0) {
                /* 2-column machined grid */
                int cols = 2;
                int32_t cell_w = sr.w / cols;
                int32_t cell_h = dpx(g, g->is_tv ? 72 : 60);
                int col = (px - sr.x) / (cell_w > 0 ? cell_w : 1);
                int row = (py - list_y) / (cell_h > 0 ? cell_h : 1);
                if (col >= 0 && col < cols && row >= 0) {
                    int idx = row * cols + col;
                    if (idx >= 0 && idx < fcnt) {
                        int aidx = filtered[idx];
                        if (btn == 3 && g->apps[aidx].wayland_ok) {
                            open_dock_ctx_menu(g, aidx, px, py);
                        } else if (btn == 1 && g->apps[aidx].wayland_ok) {
                            close_sheets(g);
                            launch_or_focus_app(g, aidx);
                        }
                    }
                }
            } else {
                /* Categories list: mirror draw_apps_sheet row walk */
                static const char *k_cats[6] = { "System", "Files", "Media", "Development", "Web", "Utilities" };
                int32_t cat_h = dpx(g, g->is_tv ? 30 : 24);
                int32_t row_h = dpx(g, g->is_tv ? 46 : 38);
                int32_t cur_y = list_y;
                for (int c = 0; c < 6; c++) {
                    int cat_items[MAX_LAUNCHER_APPS];
                    int cn = 0;
                    for (int i = 0; i < fcnt; i++) {
                        int ai = filtered[i];
                        bool match = (strcasecmp(g->apps[ai].category, k_cats[c]) == 0);
                        if (c == 5 && !match) {
                            bool known = false;
                            for (int k = 0; k < 5; k++) {
                                if (strcasecmp(g->apps[ai].category, k_cats[k]) == 0) known = true;
                            }
                            if (!known) match = true;
                        }
                        if (match) cat_items[cn++] = ai;
                    }
                    if (cn == 0) continue;
                    cur_y += cat_h;
                    for (int j = 0; j < cn; j++) {
                        if (py >= cur_y && py < cur_y + row_h) {
                            int aidx = cat_items[j];
                            if (btn == 3 && g->apps[aidx].wayland_ok) {
                                open_dock_ctx_menu(g, aidx, px, py);
                            } else if (btn == 1 && g->apps[aidx].wayland_ok) {
                                close_sheets(g);
                                launch_or_focus_app(g, aidx);
                            }
                            return true;
                        }
                        cur_y += row_h;
                    }
                }
            }
        }
        return true;
    }

    /* Right-welded indicator popovers */
    int32_t hdr_h = dpx(g, g->is_tv ? 52 : 44);
    int32_t row_h = dpx(g, g->is_tv ? 58 : 48);
    int32_t foot_h = dpx(g, g->is_tv ? 54 : 46);

    if (g->active_sheet == SHEET_NETWORK) {
        RectI sr = rect_popover_sheet(g, m, hdr_h + row_h * 3);
        if (!rect_contains(sr, px, py)) { close_sheets(g); return true; }
        if (btn == 1) {
            int32_t y1 = sr.y + hdr_h;
            int32_t y2 = y1 + row_h;
            int32_t y3 = y2 + row_h;
            if (py >= y1 && py < y2) {
                datum_query_radio_async(g, "wifi panel");
                close_sheets(g);
            } else if (py >= y2 && py < y3) {
                datum_query_radio_async(g, "bt panel");
                close_sheets(g);
            } else if (py >= y3 && py < sr.y + sr.h) {
                datum_refresh_network_status(g);
                mark_dirty_full(g);
            }
        }
        return true;
    }

    if (g->active_sheet == SHEET_SOUND) {
        RectI sr = rect_popover_sheet(g, m, hdr_h + row_h * 2);
        if (!rect_contains(sr, px, py)) { close_sheets(g); return true; }
        if (btn == 1) {
            int32_t y1 = sr.y + hdr_h;
            int32_t y2 = y1 + row_h;
            if (py >= y1 && py < y2) {
                int32_t bx = sr.x + dpx(g, 16);
                int32_t bw = sr.w - dpx(g, 32);
                if (bw > 0) {
                    int pct = ((px - bx) * 100) / bw;
                    if (pct < 0) pct = 0;
                    if (pct > 100) pct = 100;
                    datum_apply_volume(g, pct, false);
                }
            } else if (py >= y2 && py < sr.y + sr.h) {
                datum_apply_volume(g, g->volume_pct, !g->audio_muted);
            }
        }
        return true;
    }

    if (g->active_sheet == SHEET_BATTERY) {
        RectI sr = rect_popover_sheet(g, m, hdr_h + row_h * 2);
        if (!rect_contains(sr, px, py)) { close_sheets(g); return true; }
        if (btn == 1) {
            int32_t y1 = sr.y + hdr_h;
            int32_t y2 = y1 + row_h;
            if (py >= y1 && py < y2) {
                g->power_profile_idx = (g->power_profile_idx + 1) % 3;
                mark_dirty_full(g);
            }
        }
        return true;
    }

    if (g->active_sheet == SHEET_NOTIFICATIONS) {
        int show_n = g->notif_count;
        if (show_n > 4) show_n = 4;
        int32_t list_h = (show_n > 0 ? show_n : 1) * row_h;
        RectI sr = rect_popover_sheet(g, m, hdr_h + row_h + list_h + foot_h);
        if (!rect_contains(sr, px, py)) { close_sheets(g); return true; }
        if (btn == 1) {
            int32_t dnd_y = sr.y + hdr_h;
            int32_t fy = sr.y + sr.h - foot_h;
            if (py < dnd_y && px >= sr.x + sr.w - dpx(g, 92)) {
                g->notif_count = 0;
                g->unread_notifs = 0;
                g->toast_expire_ns = 0ull;
                mark_dirty_full(g);
            } else if (py >= dnd_y && py < dnd_y + row_h) {
                g->dnd_enabled = !g->dnd_enabled;
                if (g->dnd_enabled) g->toast_expire_ns = 0ull;
                mark_dirty_full(g);
            } else if (py >= dnd_y + row_h && py < fy && show_n > 0) {
                int idx = (py - (dnd_y + row_h)) / row_h;
                if (idx >= 0 && idx < show_n) {
                    if (g->notifs[idx].android_pkg[0]) {
                        emit_android_open_hook(g->notifs[idx].android_pkg);
                    }
                    close_sheets(g);
                }
            } else if (py >= fy) {
                if (px < sr.x + sr.w / 2) {
                    push_notification(g, "DATUM shell check", "Welded notifications active", true);
                } else {
                    close_sheets(g);
                }
            }
        }
        return true;
    }

    if (g->active_sheet == SHEET_SESSION) {
        RectI sr = rect_popover_sheet(g, m, hdr_h + row_h * 4 + foot_h);
        if (!rect_contains(sr, px, py)) { close_sheets(g); return true; }
        if (btn == 1) {
            int32_t y0 = sr.y + hdr_h;
            int32_t fy = sr.y + sr.h - foot_h;
            if (py < y0 && px >= sr.x + sr.w - dpx(g, 80)) {
                close_sheets(g);
            } else if (py >= y0 && py < y0 + row_h) {
                datum_toggle_theme(g);
            } else if (py >= y0 + row_h && py < y0 + row_h * 2) {
                g->is_tv = !g->is_tv;
                mark_dirty_full(g);
            } else if (py >= y0 + row_h * 2 && py < y0 + row_h * 3) {
                g->safe_inset = !g->safe_inset;
                mark_dirty_full(g);
            } else if (py >= y0 + row_h * 3 && py < fy) {
                open_sheet(g, SHEET_MULTITASKING);
            } else if (py >= fy) {
                close_sheets(g);
                if (px < sr.x + sr.w / 2) {
                    datum_send_host_power("suspend");
                } else {
                    datum_send_host_power("poweroff");
                }
            }
        }
        return true;
    }

    return true;
}

static bool handle_shell_click(Comp *g, int32_t btn, bool down) {
    int32_t px = g->ptr_x, py = g->ptr_y;
    DatumMetrics m;
    datum_compute_metrics(g, &m);

    /* End active window drag / snap commit / resize */
    if (!down && g->drag_mode != DRAG_NONE) {
        int dci = g->drag_ci, dsi = g->drag_si;
        DragMode prev_mode = g->drag_mode;
        SnapMode snap = g->pending_snap;
        g->drag_mode = DRAG_NONE;
        g->snap_preview_visible = false;
        g->pending_snap = SNAP_NONE;
        if (dci >= 0 && dsi >= 0 && g->clients[dci].active) {
            WlSurface *s = &g->clients[dci].surfaces[dsi];
            if (s->in_use && s->xdg_toplevel_id != 0) {
                if (prev_mode == DRAG_MOVE && snap != SNAP_NONE) {
                    snap_toplevel_window(g, dci, dsi, snap);
                } else {
                    wl_configure_toplevel(g, dci, dsi, s->w, s->h);
                }
            }
        }
        mark_dirty_full(g);
        return true;
    }

    /* End dock drag reorder / click */
    if (!down && g->dock_drag_idx >= 0) {
        DockEntry entries[MAX_DOCK_PINNED + 8];
        int dcnt = build_dock_items(g, entries, MAX_DOCK_PINNED + 8);
        int idx = g->dock_drag_idx;
        bool was_dragging = g->dock_dragging;
        g->dock_drag_idx = -1;
        g->dock_dragging = false;
        if (!was_dragging && idx >= 0 && idx < dcnt) {
            if (entries[idx].app_idx == -2) {
                open_sheet(g, g->active_sheet == SHEET_APPS ? SHEET_NONE : SHEET_APPS);
            } else if (entries[idx].app_idx >= 0) {
                launch_or_focus_app(g, entries[idx].app_idx);
            } else if (entries[idx].win_ci >= 0 && entries[idx].win_si >= 0) {
                WlSurface *ws = &g->clients[entries[idx].win_ci].surfaces[entries[idx].win_si];
                if (ws->workspace >= 1 && ws->workspace != g->active_workspace) {
                    g->active_workspace = ws->workspace;
                }
                wl_set_keyboard_focus(g, entries[idx].win_ci, entries[idx].win_si);
            }
        }
        mark_dirty_full(g);
        return true;
    }

    /* Pointer-anchored context menu */
    if (g->ctx_menu_open) {
        if (!down) return true;
        int32_t item_h = dpx(g, g->is_tv ? 38 : 32);
        int32_t mw = dpx(g, g->is_tv ? 240 : 210);
        int32_t mh = g->ctx_count * item_h + dpx(g, 8);
        RectI cr = { g->ctx_menu_x, g->ctx_menu_y, mw, mh };
        if (rect_contains(cr, px, py)) {
            int idx = (py - (cr.y + dpx(g, 4))) / (item_h > 0 ? item_h : 1);
            CtxAction act = (idx >= 0 && idx < g->ctx_count) ? g->ctx_items[idx].action : CTX_NONE;
            g->ctx_menu_open = false;
            mark_dirty_full(g);
            execute_ctx_action(g, act);
            return true;
        }
        g->ctx_menu_open = false;
        mark_dirty_full(g);
        return true;
    }

    /* Band 1 — Wingpanel top spine (ALWAYS reachable, NEVER covered) */
    if (py >= m.frame_y && py < m.spine_bottom && px >= m.frame_x && px < m.frame_x + m.frame_w) {
        if (!down) return true;
        dismiss_all_popups(g);
        if (btn == 1) {
            if (rect_contains(rect_wingpanel_apps(&m), px, py)) {
                open_sheet(g, SHEET_APPS);
                return true;
            }
            static const DatumSheet k_ind_sheets[5] = {
                SHEET_NETWORK, SHEET_SOUND, SHEET_BATTERY, SHEET_NOTIFICATIONS, SHEET_SESSION
            };
            for (int i = 0; i < 5; i++) {
                if (rect_contains(rect_wingpanel_ind(&m, i), px, py)) {
                    open_sheet(g, k_ind_sheets[i]);
                    return true;
                }
            }
        }
        return true;
    }

    /* Active L1 welded sheet or Multitasking view (strictly below spine) */
    if (g->active_sheet != SHEET_NONE) {
        return handle_sheet_click(g, &m, btn, down);
    }

    /* Centred Plank dock (if visible) */
    if (!is_dock_hidden(g, &m)) {
        DockEntry entries[MAX_DOCK_PINNED + 8];
        int dcnt = build_dock_items(g, entries, MAX_DOCK_PINNED + 8);
        if (dcnt > 0) {
            RectI dr = rect_plank_dock(g, &m, dcnt);
            if (rect_contains(dr, px, py)) {
                if (!down) return true;
                dismiss_all_popups(g);
                int idx = (px - (dr.x + 1)) / (m.dock_tile > 0 ? m.dock_tile : 1);
                if (idx >= 0 && idx < dcnt) {
                    if (btn == 1) {
                        g->dock_drag_idx = idx;
                        g->dock_dragging = false;
                        g->dock_drag_start_x = px;
                    } else if (btn == 3 && entries[idx].app_idx >= 0) {
                        open_dock_ctx_menu(g, entries[idx].app_idx, px, py);
                    }
                }
                return true;
            }
        }
    }

    /* Pantheon SSD Titlebar & Resize-corner hit-testing (topmost window on active workspace first) */
    if (down && (btn == 1 || btn == 3)) {
        WinRef wins[32];
        int nwin = collect_toplevels(g, wins, 32, false, g->active_workspace);
        for (int i = nwin - 1; i >= 0; i--) {
            int ci = wins[i].ci, si = wins[i].si;
            WlSurface *s = &g->clients[ci].surfaces[si];
            if (!s->has_ssd || s->is_fullscreen) continue;
            int32_t ty = s->y - m.titlebar_h;
            int32_t tw = (s->w < dpx(g, 140)) ? dpx(g, 140) : s->w;
            if (px >= s->x && px < s->x + tw && py >= ty && py < s->y) {
                dismiss_all_popups(g);
                wl_set_keyboard_focus(g, ci, si);
                if (btn == 3) {
                    open_window_ctx_menu(g, ci, si, px, py);
                    return true;
                }
                /* Entropic Datum layout: [ _ ] [ □ ] [ × ] at TOP RIGHT */
                if (px >= s->x + tw - m.titlebar_h && px < s->x + tw) {
                    wl_send_msg(g, ci, s->xdg_toplevel_id, 1 /* close */, NULL, 0, -1);
                    return true;
                }
                if (px >= s->x + tw - m.titlebar_h * 2 && px < s->x + tw - m.titlebar_h) {
                    snap_toplevel_window(g, ci, si, s->is_maximized ? SNAP_NONE : SNAP_MAX);
                    return true;
                }
                if (px >= s->x + tw - m.titlebar_h * 3 && px < s->x + tw - m.titlebar_h * 2) {
                    s->is_minimized = true;
                    wl_set_keyboard_focus(g, -1, -1);
                    mark_dirty_full(g);
                    return true;
                }
                /* Titlebar drag to move (or drag down out of maximised) */
                g->drag_mode = DRAG_MOVE;
                g->drag_ci = ci; g->drag_si = si;
                g->drag_start_px = px; g->drag_start_py = py;
                g->drag_orig_x = s->x; g->drag_orig_y = s->y;
                g->pending_snap = SNAP_NONE;
                g->snap_preview_visible = false;
                return true;
            }
            /* Bottom-right resize grip */
            if (btn == 1 && !s->is_maximized &&
                px >= s->x + s->w - dpx(g, 14) && px <= s->x + s->w + dpx(g, 4) &&
                py >= s->y + s->h - dpx(g, 14) && py <= s->y + s->h + dpx(g, 4)) {
                wl_set_keyboard_focus(g, ci, si);
                g->drag_mode = DRAG_RESIZE;
                g->drag_ci = ci; g->drag_si = si;
                g->drag_start_px = px; g->drag_start_py = py;
                g->drag_orig_w = s->w; g->drag_orig_h = s->h;
                return true;
            }
        }
    }

    return false;
}

/* ==================== HWC INPUT DISPATCH -> WAYLAND CLIENTS ==================== */
static void wl_pointer_leave_current(Comp *g) {
    if (g->ptr_ci >= 0 && g->ptr_ci < WL_MAX_CLIENTS) {
        WlClient *oc = &g->clients[g->ptr_ci];
        if (oc->active && oc->pointer_entered && oc->pointer_id != 0 && oc->ptr_surf_id != 0) {
            uint32_t lp[2] = { ++oc->next_serial, oc->ptr_surf_id };
            wl_send_msg(g, g->ptr_ci, oc->pointer_id, 1 /* leave */, lp, 2, -1);
            wl_send_msg(g, g->ptr_ci, oc->pointer_id, 5 /* frame */, NULL, 0, -1);
        }
        if (oc->active) {
            oc->pointer_entered = false;
            oc->ptr_surf_id = 0;
        }
    }
    g->ptr_ci = -1;
}

static void wl_focus_next_topmost(Comp *g) {
    WinRef wins[32];
    int nwin = collect_toplevels(g, wins, 32, false, g->active_workspace);
    if (nwin > 0) {
        wl_set_keyboard_focus(g, wins[nwin - 1].ci, wins[nwin - 1].si);
    } else {
        g->kbd_ci = -1;
        g->active_win_ci = -1;
        g->active_win_si = -1;
    }
}

static char evdev_to_search_char(uint32_t evdev, bool shift) {
    /* Unsized so the NUL fits (GCC 15 -Wextra flags the dropped-terminator form);
     * indices below stay within the visible characters exactly as before. */
    static const char k_row1[] = "1234567890-=";
    static const char k_qwer[] = "qwertyuiop";
    static const char k_asdf[] = "asdfghjkl";
    static const char k_zxcv[] = "zxcvbnm";
    char ch = 0;
    if (evdev >= 2u && evdev <= 13u) ch = k_row1[evdev - 2u];
    else if (evdev >= 16u && evdev <= 25u) ch = k_qwer[evdev - 16u];
    else if (evdev >= 30u && evdev <= 38u) ch = k_asdf[evdev - 30u];
    else if (evdev >= 44u && evdev <= 50u) ch = k_zxcv[evdev - 44u];
    else if (evdev == 57u) ch = ' ';
    else if (evdev == 52u) ch = '.';
    else if (evdev == 53u) ch = '/';
    if (ch >= 'a' && ch <= 'z' && shift) ch = (char)(ch - 'a' + 'A');
    return ch;
}

static void handle_hwc_input(Comp *g, const InputMsg *m) {
    uint32_t ts = now_ms();
    if (m->type == IN_FRAME_ACK) {
        uint64_t a = ((uint64_t)(uint32_t)m->b << 32) | (uint64_t)(uint32_t)m->a;
        if (a > g->ack_seq) g->ack_seq = a;
        if (g->ctrl_map) __atomic_store_n(&((CtrlHeader *)g->ctrl_map)->ack_seq, g->ack_seq, __ATOMIC_RELEASE);
        fire_pending_frame_callbacks(g);
        return;
    }
    if (m->type == IN_FULL_REFRESH) {
        mark_dirty_full(g);
        present_frame_if_ready(g, true);
        return;
    }
    if (m->type == IN_SET_REFRESH_HZ) {
        if (m->a >= 30 && m->a <= 240) {
            g->refresh_hz = m->a;
            if (g->ctrl_map) ((CtrlHeader *)g->ctrl_map)->host_refresh_hz = (uint32_t)m->a;
        }
        return;
    }
    if (m->type == IN_HIDE_CURSOR) {
        g->hide_guest_cursor = (m->a != 0);
        return;
    }
    if (m->type == IN_CLIPBOARD_SYNC) {
        handle_clipboard_sync(g, m->a);
        return;
    }

    DatumMetrics dm;
    datum_compute_metrics(g, &dm);

    if (m->type == IN_MOUSE_MOVE) {
        g->ptr_x = m->a;
        g->ptr_y = m->b;
        if (g->ptr_x < 0) g->ptr_x = 0;
        if (g->ptr_y < 0) g->ptr_y = 0;
        if (g->ptr_x >= (int32_t)g->fb_w) g->ptr_x = (int32_t)g->fb_w - 1;
        if (g->ptr_y >= (int32_t)g->fb_h) g->ptr_y = (int32_t)g->fb_h - 1;

        /* Active window drag (with halves/thirds snap preview) or resize */
        if (g->drag_mode != DRAG_NONE && g->drag_ci >= 0 && g->drag_si >= 0 && g->clients[g->drag_ci].active) {
            WlSurface *s = &g->clients[g->drag_ci].surfaces[g->drag_si];
            if (s->in_use) {
                int32_t dx = g->ptr_x - g->drag_start_px;
                int32_t dy = g->ptr_y - g->drag_start_py;
                if (g->drag_mode == DRAG_MOVE) {
                    if (s->is_maximized && (abs(dx) > dpx(g, 8) || abs(dy) > dpx(g, 8))) {
                        s->is_maximized = false;
                        s->snap_mode = SNAP_NONE;
                        int32_t rw = s->saved_w > dpx(g, 240) ? s->saved_w : (dm.field_w * 56) / 100;
                        int32_t rh = s->saved_h > dpx(g, 180) ? s->saved_h : (dm.field_h * 64) / 100;
                        g->drag_orig_x = g->ptr_x - rw / 2;
                        g->drag_orig_y = dm.spine_bottom + (s->has_ssd ? dm.titlebar_h : 0);
                        g->drag_start_px = g->ptr_x;
                        g->drag_start_py = g->ptr_y;
                        wl_configure_toplevel(g, g->drag_ci, g->drag_si, rw, rh);
                        dx = 0; dy = 0;
                    }
                    s->x = g->drag_orig_x + dx;
                    s->y = g->drag_orig_y + dy;
                    int32_t min_y = dm.spine_bottom + (s->has_ssd ? dm.titlebar_h : 0);
                    if (s->y < min_y) s->y = min_y;
                    RectI snap_r = { 0, 0, 0, 0 };
                    SnapMode sm = detect_snap_zone(g, &dm, g->ptr_x, g->ptr_y, &snap_r);
                    g->pending_snap = sm;
                    g->snap_preview_visible = (sm != SNAP_NONE);
                    g->snap_rx = snap_r.x; g->snap_ry = snap_r.y;
                    g->snap_rw = snap_r.w; g->snap_rh = snap_r.h;
                } else if (g->drag_mode == DRAG_RESIZE) {
                    int32_t nw = g->drag_orig_w + dx;
                    int32_t nh = g->drag_orig_h + dy;
                    if (nw < dpx(g, 260)) nw = dpx(g, 260);
                    if (nh < dpx(g, 180)) nh = dpx(g, 180);
                    wl_configure_toplevel(g, g->drag_ci, g->drag_si, nw, nh);
                }
                mark_dirty_full(g);
                return;
            }
            g->drag_mode = DRAG_NONE;
        }

        /* Dock drag-to-reorder pinned items */
        if (g->dock_drag_idx >= 0) {
            if (abs(g->ptr_x - g->dock_drag_start_x) >= dpx(g, 10)) g->dock_dragging = true;
            if (g->dock_dragging && g->dock_drag_idx < g->dock_pinned_count) {
                DockEntry entries[MAX_DOCK_PINNED + 8];
                int dcnt = build_dock_items(g, entries, MAX_DOCK_PINNED + 8);
                RectI dr = rect_plank_dock(g, &dm, dcnt);
                int target = (g->ptr_x - (dr.x + 1)) / (dm.dock_tile > 0 ? dm.dock_tile : 1);
                if (target < 0) target = 0;
                if (target >= g->dock_pinned_count) target = g->dock_pinned_count - 1;
                if (target != g->dock_drag_idx) {
                    int tmp = g->dock_pinned[g->dock_drag_idx];
                    g->dock_pinned[g->dock_drag_idx] = g->dock_pinned[target];
                    g->dock_pinned[target] = tmp;
                    g->dock_drag_idx = target;
                    mark_dirty_full(g);
                }
            }
            return;
        }

        /* Multitasking window drag hover feedback over dynamic workspace strip */
        if (g->active_sheet == SHEET_MULTITASKING && g->mt_drag_ci >= 0) {
            int32_t ws_h = dpx(g, g->is_tv ? 92 : 72);
            int32_t ws_y = dm.field_y + dm.field_h - ws_h;
            int hov_ws = -1;
            if (g->ptr_y >= ws_y && g->ptr_y < ws_y + ws_h && g->workspace_count > 0) {
                int32_t tw = dm.field_w / g->workspace_count;
                hov_ws = ((g->ptr_x - dm.field_x) / (tw > 0 ? tw : 1)) + 1;
                if (hov_ws < 1) hov_ws = 1;
                if (hov_ws > g->workspace_count) hov_ws = g->workspace_count;
            }
            if (hov_ws != g->mt_hover_ws) {
                g->mt_hover_ws = hov_ws;
                mark_dirty_full(g);
            }
            return;
        }

        /* Plank dock intellihide bottom-edge hotzone & hover */
        bool prev_rev = g->dock_hover_reveal;
        if (g->ptr_y >= dm.field_y + dm.field_h - dpx(g, 10)) {
            g->dock_hover_reveal = true;
        } else if (g->dock_hover_reveal && g->ptr_y < dm.field_y + dm.field_h - dm.dock_h - dpx(g, 12)) {
            g->dock_hover_reveal = false;
        }
        if (g->dock_hover_reveal != prev_rev) mark_dirty_full(g);

        /* Spine hover tracking */
        int new_shov = -1;
        if (g->ptr_y >= dm.frame_y && g->ptr_y < dm.spine_bottom) {
            if (rect_contains(rect_wingpanel_apps(&dm), g->ptr_x, g->ptr_y)) new_shov = 0;
            else {
                for (int i = 0; i < 5; i++) {
                    if (rect_contains(rect_wingpanel_ind(&dm, i), g->ptr_x, g->ptr_y)) {
                        new_shov = 1 + i;
                        break;
                    }
                }
            }
        }
        if (new_shov != g->spine_hover) {
            g->spine_hover = new_shov;
            mark_dirty_rect(g, dm.frame_x, dm.frame_y, dm.frame_w, dm.spine_h);
        }

        /* Context menu hover */
        if (g->ctx_menu_open) {
            wl_pointer_leave_current(g);
            int32_t item_h = dpx(g, g->is_tv ? 38 : 32);
            int32_t mw = dpx(g, g->is_tv ? 240 : 210);
            int32_t mh = g->ctx_count * item_h + dpx(g, 8);
            int hov = -1;
            if (g->ptr_x >= g->ctx_menu_x && g->ptr_x < g->ctx_menu_x + mw &&
                g->ptr_y >= g->ctx_menu_y + dpx(g, 4) && g->ptr_y < g->ctx_menu_y + mh - dpx(g, 4)) {
                hov = (g->ptr_y - (g->ctx_menu_y + dpx(g, 4))) / (item_h > 0 ? item_h : 1);
            }
            if (hov != g->ctx_menu_hover) {
                g->ctx_menu_hover = hov;
                mark_dirty_rect(g, g->ctx_menu_x, g->ctx_menu_y, mw, mh);
            }
            load_default_cursor_sprite(g, true);
            return;
        }

        /* When any L1 sheet or Wingpanel is under pointer, keep pointer out of Wayland clients */
        if (g->active_sheet != SHEET_NONE || g->ptr_y < dm.spine_bottom) {
            wl_pointer_leave_current(g);
            load_default_cursor_sprite(g, true);
            return;
        }

        /* Dock hover highlight */
        int new_dhov = -1;
        if (!is_dock_hidden(g, &dm)) {
            DockEntry entries[MAX_DOCK_PINNED + 8];
            int dcnt = build_dock_items(g, entries, MAX_DOCK_PINNED + 8);
            if (dcnt > 0) {
                RectI dr = rect_plank_dock(g, &dm, dcnt);
                if (rect_contains(dr, g->ptr_x, g->ptr_y)) {
                    new_dhov = (g->ptr_x - (dr.x + 1)) / (dm.dock_tile > 0 ? dm.dock_tile : 1);
                    if (new_dhov < 0 || new_dhov >= dcnt) new_dhov = -1;
                }
            }
        }
        if (new_dhov != g->dock_hover_idx) {
            g->dock_hover_idx = new_dhov;
            mark_dirty_full(g);
        }
        if (new_dhov >= 0) {
            wl_pointer_leave_current(g);
            load_default_cursor_sprite(g, true);
            return;
        }

        int pci = -1, psi = -1;
        int32_t lx = 0, ly = 0;
        if (!pick_surface(g, g->ptr_x, g->ptr_y, &pci, &psi, &lx, &ly)) {
            wl_pointer_leave_current(g);
            load_default_cursor_sprite(g, true);
            return;
        }

        WlClient *nc = &g->clients[pci];
        uint32_t nsid = nc->surfaces[psi].obj_id;
        if (g->ptr_ci >= 0 && (g->ptr_ci != pci || g->clients[g->ptr_ci].ptr_surf_id != nsid)) {
            WlClient *oc = &g->clients[g->ptr_ci];
            if (oc->active && oc->pointer_entered && oc->pointer_id != 0 && oc->ptr_surf_id != 0) {
                uint32_t lp[2] = { ++oc->next_serial, oc->ptr_surf_id };
                wl_send_msg(g, g->ptr_ci, oc->pointer_id, 1 /* leave */, lp, 2, -1);
                wl_send_msg(g, g->ptr_ci, oc->pointer_id, 5 /* frame */, NULL, 0, -1);
            }
            oc->pointer_entered = false;
            oc->ptr_surf_id = 0;
        }
        g->ptr_ci = pci;
        if (nc->pointer_id != 0) {
            uint32_t fx = (uint32_t)(lx * 256), fy = (uint32_t)(ly * 256);
            if (!nc->pointer_entered) {
                uint32_t ep[4] = { ++nc->next_serial, nsid, fx, fy };
                wl_send_msg(g, pci, nc->pointer_id, 0 /* enter */, ep, 4, -1);
                nc->pointer_entered = true;
                nc->ptr_surf_id = nsid;
            }
            uint32_t mp[3] = { ts, fx, fy };
            wl_send_msg(g, pci, nc->pointer_id, 2 /* motion */, mp, 3, -1);
            wl_send_msg(g, pci, nc->pointer_id, 5 /* frame */, NULL, 0, -1);
        }
        return;
    }

    if (m->type == IN_MOUSE_BUTTON) {
        int32_t btn = m->a;
        bool down = (m->b != 0);
        if (handle_shell_click(g, btn, down)) return;

        int pci = -1, psi = -1;
        int32_t lx = 0, ly = 0;
        if (!pick_surface(g, g->ptr_x, g->ptr_y, &pci, &psi, &lx, &ly)) {
            if (down) {
                dismiss_all_popups(g);
                if (btn == 3) open_desktop_ctx_menu(g, g->ptr_x, g->ptr_y);
            }
            return;
        }

        WlClient *c = &g->clients[pci];
        WlSurface *s = &c->surfaces[psi];
        if (down && btn >= 1 && btn <= 3) {
            if (s->xdg_popup_id == 0) {
                dismiss_all_popups(g);
                int top_si = (s->subsurf_id != 0 && s->parent_surf_idx >= 0) ? s->parent_surf_idx : psi;
                wl_set_keyboard_focus(g, pci, top_si);
            }
        }
        if (c->pointer_id == 0) return;
        if (!c->pointer_entered || c->ptr_surf_id != s->obj_id) {
            uint32_t ep[4] = { ++c->next_serial, s->obj_id, (uint32_t)(lx * 256), (uint32_t)(ly * 256) };
            wl_send_msg(g, pci, c->pointer_id, 0 /* enter */, ep, 4, -1);
            c->pointer_entered = true;
            c->ptr_surf_id = s->obj_id;
        }
        if (btn == 4 || btn == 5) {
            if (down) {
                int32_t val = (btn == 4) ? -(15 << 8) : (15 << 8);
                int32_t disc = (btn == 4) ? -1 : 1;
                uint32_t src_p[1] = { 0u /* wheel */ };
                uint32_t disc_p[2] = { 0u /* vertical */, (uint32_t)disc };
                uint32_t ax_p[3] = { ts, 0u /* vertical */, (uint32_t)val };
                wl_send_msg(g, pci, c->pointer_id, 6 /* axis_source */, src_p, 1, -1);
                wl_send_msg(g, pci, c->pointer_id, 8 /* axis_discrete */, disc_p, 2, -1);
                wl_send_msg(g, pci, c->pointer_id, 4 /* axis */, ax_p, 3, -1);
                wl_send_msg(g, pci, c->pointer_id, 5 /* frame */, NULL, 0, -1);
            }
        } else {
            uint32_t evbtn = (btn == 3) ? 0x111u : (btn == 2) ? 0x112u : 0x110u;
            uint32_t bser = ++c->next_serial;
            uint32_t bp[4] = { bser, ts, evbtn, down ? 1u : 0u };
            wl_send_msg(g, pci, c->pointer_id, 3 /* button */, bp, 4, -1);
            wl_send_msg(g, pci, c->pointer_id, 5 /* frame */, NULL, 0, -1);
            /* R15 (audit F-34): record the implicit grab for move/resize validation */
            g->ptr_btn_down = down;
            if (down) g->grab_serial = bser;
        }
        return;
    }

    if (m->type == IN_KEY_EVENT) {
        uint32_t evdev = (m->a >= 8) ? (uint32_t)(m->a - 8) : (uint32_t)m->a;
        uint32_t keymap_kc = (uint32_t)m->a; /* R10-2: keymap-space keycode as received — clients resolve against the served xkb keymap (minimum 8); the -8 kernel code is only for the shortcut tables below. */
        bool down = (m->b != 0);
        uint32_t old_dep = g->kbd_mods, old_lck = g->kbd_mods_locked;
        uint32_t bit = 0u;
        if (evdev == 42u || evdev == 54u) bit = 0x01u;
        else if (evdev == 29u || evdev == 97u) bit = 0x04u;
        else if (evdev == 56u || evdev == 100u) bit = 0x08u;
        else if (evdev == 125u || evdev == 126u) bit = 0x40u;
        if (bit != 0u) {
            if (down) g->kbd_mods |= bit; else g->kbd_mods &= ~bit;
        } else if (evdev == 58u && down) {
            g->kbd_mods_locked ^= 0x02u;
        }
        bool mods_changed = (g->kbd_mods != old_dep) || (g->kbd_mods_locked != old_lck);

        bool super_held = (g->kbd_mods & 0x40u) != 0u;
        bool alt_held   = (g->kbd_mods & 0x08u) != 0u;
        bool shift_held = (g->kbd_mods & 0x01u) != 0u;

        /* Part B3 global shell shortcuts */
        if (down) {
            /* Esc dismisses context menu or any open L1 sheet */
            if (evdev == 1u && (g->ctx_menu_open || g->active_sheet != SHEET_NONE)) {
                g->ctx_menu_open = false;
                close_sheets(g);
                return;
            }
            /* Super+Down or Alt+M toggles Multitasking View (also triggered by 3-finger swipe up!) */
            if ((super_held && evdev == 108u) || (alt_held && evdev == 50u)) {
                open_sheet(g, SHEET_MULTITASKING);
                return;
            }
            /* Super+Space opens Applications Menu */
            if (super_held && evdev == 57u) {
                open_sheet(g, SHEET_APPS);
                return;
            }
            /* Super+Left / Super+Right / Super+Up snaps focused window (halves & thirds cycle) */
            if (super_held && (evdev == 105u || evdev == 106u || evdev == 103u) &&
                g->active_win_ci >= 0 && g->active_win_si >= 0 && g->clients[g->active_win_ci].active) {
                WlSurface *s = &g->clients[g->active_win_ci].surfaces[g->active_win_si];
                if (s->in_use && s->xdg_toplevel_id != 0) {
                    if (evdev == 103u) {
                        snap_toplevel_window(g, g->active_win_ci, g->active_win_si,
                                             s->is_maximized ? SNAP_NONE : SNAP_MAX);
                    } else if (evdev == 105u) {
                        SnapMode next = (s->snap_mode == SNAP_LEFT_HALF) ? SNAP_LEFT_THIRD
                                      : (s->snap_mode == SNAP_LEFT_THIRD) ? SNAP_LEFT_TWO_THIRDS
                                      : SNAP_LEFT_HALF;
                        snap_toplevel_window(g, g->active_win_ci, g->active_win_si, next);
                    } else if (evdev == 106u) {
                        SnapMode next = (s->snap_mode == SNAP_RIGHT_HALF) ? SNAP_RIGHT_THIRD
                                      : (s->snap_mode == SNAP_RIGHT_THIRD) ? SNAP_RIGHT_TWO_THIRDS
                                      : SNAP_RIGHT_HALF;
                        snap_toplevel_window(g, g->active_win_ci, g->active_win_si, next);
                    }
                    return;
                }
            }
            /* Super+1..8 switches workspace directly */
            if (super_held && evdev >= 2u && evdev <= 9u) {
                int ws = (int)(evdev - 1u);
                if (ws >= 1 && ws <= g->workspace_count) {
                    switch_workspace(g, ws);
                    return;
                }
            }
            /* Applications menu live search typing (search field focused on open!) */
            if (g->active_sheet == SHEET_APPS && !super_held && !alt_held && !(g->kbd_mods & 0x04u)) {
                size_t qlen = strlen(g->apps_query);
                if (evdev == 14u /* BackSpace */) {
                    if (qlen > 0) {
                        g->apps_query[qlen - 1] = '\0';
                        mark_dirty_full(g);
                    }
                    return;
                } else if (evdev == 28u /* Return */) {
                    int filtered[MAX_LAUNCHER_APPS];
                    int fcnt = collect_filtered_apps(g, filtered, MAX_LAUNCHER_APPS);
                    for (int i = 0; i < fcnt; i++) {
                        if (g->apps[filtered[i]].wayland_ok) {
                            close_sheets(g);
                            launch_or_focus_app(g, filtered[i]);
                            break;
                        }
                    }
                    return;
                } else if (evdev == 15u /* Tab */) {
                    g->apps_tab = g->apps_tab ? 0 : 1;
                    mark_dirty_full(g);
                    return;
                } else {
                    char ch = evdev_to_search_char(evdev, shift_held);
                    if (ch != 0 && qlen + 1 < sizeof(g->apps_query)) {
                        g->apps_query[qlen] = ch;
                        g->apps_query[qlen + 1] = '\0';
                        mark_dirty_full(g);
                        return;
                    }
                }
            }
            /* Super+I: toggle right-welded Settings sheet */
            if (super_held && !alt_held && !(g->kbd_mods & 0x04u) && evdev == 23u /* I */) {
                open_sheet(g, SHEET_SETTINGS);
                return;
            }
            /* Settings sheet live semantic search typing */
            if (g->active_sheet == SHEET_SETTINGS && !super_held && !alt_held && !(g->kbd_mods & 0x04u)) {
                size_t qlen = (size_t)(g->settings_query_len > 0 ? g->settings_query_len : 0);
                if (evdev == 14u /* BackSpace */) {
                    if (qlen > 0) {
                        qlen--;
                        g->settings_query[qlen] = '\0';
                        g->settings_query_len = (int)qlen;
                        mark_dirty_full(g);
                    }
                    return;
                } else {
                    char ch = evdev_to_search_char(evdev, shift_held);
                    if (ch != 0 && qlen + 1 < sizeof(g->settings_query)) {
                        g->settings_query[qlen] = ch;
                        g->settings_query[qlen + 1] = '\0';
                        g->settings_query_len = (int)(qlen + 1);
                        mark_dirty_full(g);
                        return;
                    }
                }
            }
        }

        /* Never leak key events into background windows while an L1 sheet is open */
        if (g->active_sheet != SHEET_NONE) return;

        int kci = g->kbd_ci;
        if (kci < 0 || kci >= WL_MAX_CLIENTS || !g->clients[kci].active || g->clients[kci].keyboard_id == 0) {
            WinRef wins[8];
            int nwin = collect_toplevels(g, wins, 8, false, g->active_workspace);
            if (nwin > 0) {
                wl_set_keyboard_focus(g, wins[nwin - 1].ci, wins[nwin - 1].si);
                kci = g->kbd_ci;
            }
        }
        if (kci < 0 || kci >= WL_MAX_CLIENTS) return;
        WlClient *c = &g->clients[kci];
        if (!c->active || c->keyboard_id == 0 || c->focused_surf_id == 0) return;
        if (!c->kbd_entered) {
            uint32_t ep[3] = { ++c->next_serial, c->focused_surf_id, 0u };
            wl_send_msg(g, kci, c->keyboard_id, 1 /* enter */, ep, 3, -1);
            uint32_t mp[5] = { ++c->next_serial, g->kbd_mods, 0u, g->kbd_mods_locked, 0u };
            wl_send_msg(g, kci, c->keyboard_id, 4 /* modifiers */, mp, 5, -1);
            c->kbd_entered = true;
        }
        uint32_t kp[4] = { ++c->next_serial, ts, keymap_kc, down ? 1u : 0u };
        wl_send_msg(g, kci, c->keyboard_id, 3 /* key */, kp, 4, -1);
        if (mods_changed) {
            uint32_t mp[5] = { ++c->next_serial, g->kbd_mods, 0u, g->kbd_mods_locked, 0u };
            wl_send_msg(g, kci, c->keyboard_id, 4 /* modifiers */, mp, 5, -1);
        }
    }
}

/* ==================== WAYLAND PROTOCOL DISPATCHER ==================== */
static void wl_close_client(Comp *g, int ci) {
    WlClient *c = &g->clients[ci];
    if (!c->active) return;
    if (c->fd >= 0) { close(c->fd); c->fd = -1; }
    for (int k = 0; k < c->tx_fd_n; k++) {
        if (c->tx_fd[k] >= 0) close(c->tx_fd[k]);
    }
    c->tx_fd_n = 0;
    while (c->rx_fd_head != c->rx_fd_tail) {
        int f = wl_pop_fd(c);
        if (f >= 0) close(f);
    }
    for (int i = 0; i < WL_MAX_POOLS; i++) {
        if (c->pools[i].in_use) {
            if (c->pools[i].base && c->pools[i].size > 0) {
                r7_range_del(c->pools[i].base, c->pools[i].size); /* R7 */
                munmap(c->pools[i].base, c->pools[i].size);
            }
            if (c->pools[i].fd >= 0) close(c->pools[i].fd);
        }
    }
    for (int i = 0; i < WL_MAX_BUFFERS; i++) {
        if (c->buffers[i].in_use && c->buffers[i].dmabuf_fd >= 0) close(c->buffers[i].dmabuf_fd);
    }
    for (int i = 0; i < WL_MAX_DMABUF_P; i++) {
        if (c->dmabuf_params[i].in_use && c->dmabuf_params[i].fd >= 0) close(c->dmabuf_params[i].fd);
    }
    memset(c, 0, sizeof(*c));
    c->fd = -1;
    c->cursor_surf_idx = -1;
    if (g->ptr_ci == ci) { g->ptr_ci = -1; load_default_cursor_sprite(g, true); }
    if (g->kbd_ci == ci) g->kbd_ci = -1;
    if (g->active_win_ci == ci) { g->active_win_ci = -1; g->active_win_si = -1; }
    if (g->drag_ci == ci) g->drag_mode = DRAG_NONE;
    if (g->mt_drag_ci == ci) { g->mt_drag_ci = -1; g->mt_drag_si = -1; }
    if (g->sel_ci == ci) g->sel_ci = -1;
    reconcile_workspaces(g);
    wl_focus_next_topmost(g);
    mark_dirty_full(g);
}

static void place_new_toplevel(Comp *g, WlSurface *s, int32_t *out_w, int32_t *out_h) {
    DatumMetrics m;
    datum_compute_metrics(g, &m);
    s->workspace = g->active_workspace;
    s->snap_mode = SNAP_NONE;
    int32_t work_h = m.field_h - m.titlebar_h - m.dock_h - dpx(g, 16);
    if (work_h < dpx(g, 200)) work_h = m.field_h - m.titlebar_h - dpx(g, 16);
    int32_t w = (m.field_w * 72) / 100;
    int32_t h = (work_h * 84) / 100;
    if (m.is_narrow) w = m.field_w - dpx(g, 16);
    if (w < dpx(g, 520) && m.field_w > dpx(g, 560)) w = dpx(g, 520);
    if (h < dpx(g, 360) && work_h > dpx(g, 380)) h = dpx(g, 360);
    if (w > m.field_w - dpx(g, 16)) w = m.field_w - dpx(g, 16);
    if (h > work_h) h = work_h;

    int step = (g->cascade_idx++ % 5) * dpx(g, 24);
    int32_t x = m.field_x + (m.field_w - w) / 2 + step - dpx(g, 36);
    int32_t y = m.field_y + m.titlebar_h + dpx(g, 16) + step;
    if (x < m.field_x + dpx(g, 8)) x = m.field_x + dpx(g, 8);
    if (x + w > m.field_x + m.field_w - dpx(g, 8)) x = m.field_x + m.field_w - w - dpx(g, 8);
    if (y + h > m.field_y + m.field_h - dpx(g, 8)) y = m.field_y + m.titlebar_h + dpx(g, 8);
    s->x = x; s->y = y;
    s->saved_x = x; s->saved_y = y; s->saved_w = w; s->saved_h = h;
    *out_w = w; *out_h = h;
}

static void read_wl_str(const uint32_t *args, size_t nwords, char *out, size_t cap) {
    if (nwords < 2 || cap == 0) { if (cap) out[0] = '\0'; return; }
    uint32_t slen = args[0];
    if (slen == 0 || slen > (nwords - 1u) * 4u) { out[0] = '\0'; return; }
    size_t cp = (slen < cap) ? slen : (cap - 1u);
    memcpy(out, &args[1], cp);
    out[cp] = '\0';
}

/* R14 (audit F-3/CW-2): the wl_shm lane rigorously validates client geometry
 * (offset+stride*height vs pool size, stride>=width*4, format whitelist) but the
 * zwp_linux_dmabuf lane copied client numbers into WlBuffer with ZERO checks and the
 * direct-scanout path forwarded pkt.stride raw to the more-privileged Android host,
 * whose no-VK fallback mmaps stride*height unvalidated (audit F-3/CD-1: a tiny memfd
 * claiming 2560x1440/stride 10240 SIGBUSes the whole app process). Reject here, at the
 * compositor's trust boundary: only XRGB8888/ARGB8888, LINEAR modifier (the only one
 * advertised), positive bounded geometry, stride >= width*4, and the full plane span
 * inside the dma-buf's real size. */
static bool dmabuf_plane_span_ok(int fd, const WlDmabufParams *pp,
                                 uint32_t width, uint32_t height, uint32_t format) {
    if (fd < 0 || !pp) return false;
    if (pp->mod_hi != 0u || pp->mod_lo != 0u) return false; /* LINEAR only */
    if (format != DRM_FORMAT_XRGB8888 && format != DRM_FORMAT_ARGB8888) return false;
    if (width == 0u || height == 0u || width > 8192u || height > 8192u) return false;
    uint64_t stride = (uint64_t)(pp->stride < 0 ? -1 : pp->stride);
    if (stride < (uint64_t)width * 4u) return false;   /* 32bpp row */
    uint64_t off = (uint64_t)(pp->offset < 0 ? -1 : pp->offset);
    struct stat st;
    if (fstat(fd, &st) != 0) return false;
    if (st.st_size <= 0) return false;
    if (off + stride * (uint64_t)height > (uint64_t)st.st_size) return false;
    return true;
}

static void wl_dispatch(Comp *g, int ci, uint32_t obj_id, uint16_t op, const uint32_t *args, size_t nwords) {
    WlClient *c = &g->clients[ci];
    WlObj *o = wl_find_obj(c, obj_id);
    if (!o) {
        /* D2: a request for an unknown/destroyed object never pops the SCM_RIGHTS fd
         * it may carry, desyncing the whole fd queue — kill the client instead of
         * silently dropping it (matches reference libwayland behaviour). */
        wl_post_error(g, ci, obj_id, 0u /* wl_display.error.invalid_object */, "invalid object");
        return;
    }

    switch (o->kind) {
        case OBJ_DISPLAY:
            if (op == 0 && nwords >= 1) { /* sync */
                uint32_t cb = args[0];
                uint32_t p[1] = { ++c->next_serial };
                wl_send_msg(g, ci, cb, 0, p, 1, -1);
                uint32_t dp[1] = { cb };
                wl_send_msg(g, ci, 1u, 1, dp, 1, -1);
            } else if (op == 1 && nwords >= 1) { /* get_registry */
                uint32_t reg = args[0];
                wl_add_obj(c, reg, OBJ_REGISTRY, 0);
                wl_send_global(g, ci, reg, GLOB_COMPOSITOR,    "wl_compositor", 4);
                wl_send_global(g, ci, reg, GLOB_SHM,           "wl_shm", 1);
                wl_send_global(g, ci, reg, GLOB_XDG_WM_BASE,   "xdg_wm_base", 3);
                wl_send_global(g, ci, reg, GLOB_SEAT,          "wl_seat", 5);
                wl_send_global(g, ci, reg, GLOB_OUTPUT,        "wl_output", 3);
                wl_send_global(g, ci, reg, GLOB_SUBCOMPOSITOR, "wl_subcompositor", 1);
                wl_send_global(g, ci, reg, GLOB_DATA_DEV_MGR,  "wl_data_device_manager", 3);
                wl_send_global(g, ci, reg, GLOB_LAYER_SHELL,   "zwlr_layer_shell_v1", 4);
                wl_send_global(g, ci, reg, GLOB_XDG_DECO,      "zxdg_decoration_manager_v1", 1);
                if (g->dmabuf_enabled) {
                    wl_send_global(g, ci, reg, GLOB_DMABUF, "zwp_linux_dmabuf_v1", 3);
                }
            }
            break;

        case OBJ_REGISTRY:
            if (op == 0 && nwords >= 4) { /* bind(name, str iface, ver, new_id) */
                uint32_t gname = args[0];
                uint32_t slen = args[1];
                size_t swords = (slen + 3u) / 4u;
                if (2u + swords + 2u > nwords) break;
                uint32_t nid = args[2u + swords + 1u];
                switch (gname) {
                    case GLOB_COMPOSITOR: wl_add_obj(c, nid, OBJ_COMPOSITOR, 0); break;
                    case GLOB_SHM:
                        wl_add_obj(c, nid, OBJ_SHM, 0);
                        {
                            uint32_t f0[1] = { WL_SHM_ARGB8888 }, f1[1] = { WL_SHM_XRGB8888 };
                            wl_send_msg(g, ci, nid, 0, f0, 1, -1);
                            wl_send_msg(g, ci, nid, 0, f1, 1, -1);
                        }
                        break;
                    case GLOB_XDG_WM_BASE: wl_add_obj(c, nid, OBJ_XDG_WM_BASE, 0); break;
                    case GLOB_XDG_DECO:    wl_add_obj(c, nid, OBJ_XDG_DECO_MGR, 0); break;
                    case GLOB_SEAT:
                        wl_add_obj(c, nid, OBJ_SEAT, 0);
                        {
                            uint32_t caps[1] = { 7u /* pointer|keyboard|touch */ };
                            wl_send_msg(g, ci, nid, 0, caps, 1, -1);
                            uint32_t nm[8]; size_t nw = wl_put_str(nm, "seat0");
                            wl_send_msg(g, ci, nid, 1, nm, nw, -1);
                        }
                        break;
                    case GLOB_OUTPUT:
                        wl_add_obj(c, nid, OBJ_OUTPUT, 0);
                        c->output_id = nid;
                        wl_send_output(g, ci, nid);
                        break;
                    case GLOB_SUBCOMPOSITOR: wl_add_obj(c, nid, OBJ_SUBCOMPOSITOR, 0); break;
                    case GLOB_DATA_DEV_MGR:  wl_add_obj(c, nid, OBJ_DATA_DEV_MGR, 0); break;
                    case GLOB_LAYER_SHELL:   wl_add_obj(c, nid, OBJ_LAYER_SHELL, 0); break;
                    case GLOB_DMABUF:
                        wl_add_obj(c, nid, OBJ_DMABUF, 0);
                        {
                            uint32_t fmts[2] = { DRM_FORMAT_XRGB8888, DRM_FORMAT_ARGB8888 };
                            for (int i = 0; i < 2; i++) {
                                uint32_t fp[1] = { fmts[i] };
                                wl_send_msg(g, ci, nid, 0 /* format */, fp, 1, -1);
                                uint32_t mp[3] = { fmts[i], 0u, 0u /* LINEAR */ };
                                wl_send_msg(g, ci, nid, 1 /* modifier */, mp, 3, -1);
                            }
                        }
                        break;
                    default: break;
                }
            }
            break;

        case OBJ_COMPOSITOR:
            if (op == 0 && nwords >= 1) { /* create_surface */
                int idx = -1;
                for (int i = 0; i < WL_MAX_SURFACES; i++) if (!c->surfaces[i].in_use) { idx = i; break; }
                if (idx >= 0) {
                    WlSurface *s = &c->surfaces[idx];
                    memset(s, 0, sizeof(*s));
                    s->in_use = true;
                    s->obj_id = args[0];
                    s->parent_surf_idx = -1;
                    s->pending_buf_idx = -1;
                    s->committed_buf_idx = -1;
                    s->buf_scale = 1;
                    /* D4: roll the slot back if the object table is full (buffer paths already did) */
                    if (!wl_add_obj(c, args[0], OBJ_SURFACE, idx)) s->in_use = false;
                }
            } else if (op == 1 && nwords >= 1) {
                wl_add_obj(c, args[0], OBJ_REGION, 0);
            }
            break;

        case OBJ_SHM:
            if (op == 0) { /* create_pool(id, size) + fd */
                int fd = wl_pop_fd(c); /* A2: pop even on truncated payloads — this request always carries an fd */
                uint32_t pid = (nwords >= 1) ? args[0] : 0u;
                size_t sz = (nwords >= 2) ? (size_t)args[1] : 0u;
                int idx = -1;
                for (int i = 0; i < WL_MAX_POOLS; i++) if (!c->pools[i].in_use) { idx = i; break; }
                if (idx >= 0 && fd >= 0 && sz > 0 && sz <= (512u * 1024u * 1024u)) {
                    /* R1: clamp the mapping to the fd's REAL size. mmap past EOF
                     * succeeds on memfd/tmpfs and only faults on access (SIGBUS),
                     * so a client-declared 512 MB pool over a 4 KB memfd would
                     * kill the whole compositor on first commit — the N3 class. */
                    struct stat st;
                    if (fstat(fd, &st) == 0 && st.st_size > 0) {
                        if ((uint64_t)st.st_size < (uint64_t)sz) sz = (size_t)st.st_size;
                        void *m = mmap(NULL, sz, PROT_READ, MAP_SHARED, fd, 0);
                        if (m != MAP_FAILED) {
                            c->pools[idx].in_use = true;
                            c->pools[idx].obj_id = pid;
                            c->pools[idx].fd = fd;
                            c->pools[idx].base = m;
                            c->pools[idx].size = sz;
                            if (!wl_add_obj(c, pid, OBJ_SHM_POOL, idx)) {
                                munmap(m, sz); close(fd);
                                memset(&c->pools[idx], 0, sizeof(c->pools[idx]));
                                c->pools[idx].fd = -1;
                                wlog("SHM_POOL_REJECTED ci=%d obj=%u object_table_full", ci, pid);
                                wl_post_error(g, ci, 1u, 3u /* wl_display.error.implementation */,
                                              "wl_shm: client object table full");
                            } else {
                                r7_range_add(m, sz, ci); /* R7 */
                            }
                        } else {
                            close(fd);
                            wlog("SHM_POOL_REJECTED ci=%d obj=%u mmap_failed sz=%zu", ci, pid, sz);
                            wl_post_error(g, ci, obj_id, 2u /* wl_shm.error.invalid_fd */,
                                          "wl_shm: create_pool mmap failed");
                        }
                    } else {
                        /* fstat failed or the fd is empty: unverifiable — reject */
                        close(fd);
                        wlog("SHM_POOL_REJECTED ci=%d obj=%u fd_size_unverifiable sz=%zu", ci, pid, sz);
                        wl_post_error(g, ci, obj_id, 2u /* wl_shm.error.invalid_fd */,
                                      "wl_shm: create_pool fd size unverifiable");
                    }
                } else {
                    /* V5: reject LOUDLY and specifically (weston posts a wl_shm
                     * error at once) — the old silent drop made the client learn
                     * late and generically, via an invalid-object error on the
                     * pool id's first use. fd ownership stays correct on every
                     * path. */
                    if (fd >= 0) close(fd);
                    wlog("SHM_POOL_REJECTED ci=%d obj=%u bad_request", ci, pid);
                    if (fd < 0) {
                        wl_post_error(g, ci, obj_id, 2u /* wl_shm.error.invalid_fd */,
                                      "wl_shm: create_pool arrived without an fd");
                    } else if (idx < 0) {
                        wl_post_error(g, ci, 1u, 3u /* wl_display.error.implementation */,
                                      "wl_shm: pool table full");
                    } else {
                        wl_post_error(g, ci, obj_id, 2u /* wl_shm.error.invalid_fd */,
                                      "wl_shm: create_pool size out of range");
                    }
                }
            }
            break;

        case OBJ_SHM_POOL:
            if (op == 0 && nwords >= 6) { /* create_buffer(id, offset, w, h, stride, format) */
                int bidx = -1;
                for (int i = 0; i < WL_MAX_BUFFERS; i++) if (!c->buffers[i].in_use) { bidx = i; break; }
                if (bidx < 0) break;
                WlShmPool *pool = (o->aux >= 0 && o->aux < WL_MAX_POOLS) ? &c->pools[o->aux] : NULL;
                int32_t bw = (int32_t)args[2], bh = (int32_t)args[3], bstride = (int32_t)args[4];
                int32_t boff = (int32_t)args[1];
                uint32_t bfmt = args[5];
                bool bad_fmt = (bfmt != WL_SHM_ARGB8888 && bfmt != WL_SHM_XRGB8888);
                /* D1: wl_shm buffers are 100% client-controlled; validate dimensions,
                 * format and geometry in uint64_t at this single choke point so no
                 * consumer (blit / cursor / thumbnail) can ever index past the mapping.
                 * Both supported formats are exactly 4 bytes per pixel. */
                if (!pool || !pool->in_use ||
                    bw <= 0 || bh <= 0 || bstride <= 0 || boff < 0 || bad_fmt ||
                    (uint64_t)bstride < (uint64_t)bw * 4ull ||
                    (uint64_t)boff > (uint64_t)pool->size ||
                    (uint64_t)boff + (uint64_t)bstride * (uint64_t)bh > (uint64_t)pool->size) {
                    wlog("SHM_BUFFER_REJECTED ci=%d %dx%d stride=%d off=%d fmt=%u pool=%zu",
                         ci, bw, bh, bstride, boff, bfmt, pool ? pool->size : 0u);
                    wl_post_error(g, ci, obj_id, bad_fmt ? 0u /* wl_shm.error.invalid_format */
                                                         : 1u /* wl_shm.error.invalid_stride */,
                                  bad_fmt ? "wl_shm: unsupported buffer format"
                                          : "wl_shm: invalid buffer stride/geometry");
                    return;
                }
                {
                    WlBuffer *b = &c->buffers[bidx];
                    memset(b, 0, sizeof(*b));
                    b->in_use = true;
                    b->obj_id = args[0];
                    b->is_dmabuf = false;
                    b->pool_idx = o->aux;
                    b->dmabuf_fd = -1;
                    b->offset = args[1];
                    b->width = bw;
                    b->height = bh;
                    b->stride = bstride;
                    b->format = bfmt;
                    if (!wl_add_obj(c, args[0], OBJ_BUFFER, bidx)) b->in_use = false;
                }
            } else if (op == 1) { /* destroy */
                if (o->aux >= 0 && o->aux < WL_MAX_POOLS) {
                    WlShmPool *p = &c->pools[o->aux];
                    /* R14 (audit CW-4): buffers hold a pool reference — the destroy
                     * path munmap'd the pool and freed the SLOT without touching the
                     * buffers still pointing at it, so the next create_pool reused
                     * the slot and a stale buffer validated against (and blitted
                     * from) a DIFFERENT client pool. Orphan those buffers so every
                     * later use fails closed instead of reading the wrong pool. */
                    for (int i = 0; i < WL_MAX_BUFFERS; i++) {
                        if (c->buffers[i].in_use && !c->buffers[i].is_dmabuf &&
                            c->buffers[i].pool_idx == o->aux) {
                            c->buffers[i].pool_idx = -1;
                        }
                    }
                    if (p->base && p->size > 0) {
                        r7_range_del(p->base, p->size); /* R7 */
                        munmap(p->base, p->size);
                    }
                    if (p->fd >= 0) close(p->fd);
                    memset(p, 0, sizeof(*p));
                    p->fd = -1;
                }
                wl_del_obj(g, ci, obj_id);
            } else if (op == 2 && nwords >= 1) { /* resize */
                if (o->aux >= 0 && o->aux < WL_MAX_POOLS) {
                    WlShmPool *p = &c->pools[o->aux];
                    size_t nsz = (size_t)args[0];
                    if (p->in_use && p->fd >= 0 && nsz > p->size && nsz <= (512u * 1024u * 1024u)) {
                        /* R1/V1: fail CLOSED, exactly like create_pool — remap only
                         * when the fd's real size is verified AND strictly larger
                         * than the current mapping. On fstat failure or a
                         * shrunk/empty file, keep the existing mapping: the old
                         * form skipped the clamp when fstat failed or st_size==0,
                         * so a client could ftruncate(0) its memfd and then
                         * resize(512MB) — mmap past EOF succeeds on tmpfs and the
                         * first commit blit SIGBUSed the whole compositor. */
                        struct stat st;
                        if (fstat(p->fd, &st) == 0 &&
                            (uint64_t)st.st_size > (uint64_t)p->size) {
                            size_t want = nsz;
                            if ((uint64_t)st.st_size < (uint64_t)want) want = (size_t)st.st_size;
                            void *nm = mmap(NULL, want, PROT_READ, MAP_SHARED, p->fd, 0);
                            if (nm != MAP_FAILED) {
                                if (p->base) {
                                    r7_range_del(p->base, p->size); /* R7 */
                                    munmap(p->base, p->size);
                                }
                                p->base = nm;
                                p->size = want;
                                r7_range_add(nm, want, ci); /* R7 */
                            }
                        }
                    }
                }
            }
            break;

        case OBJ_DMABUF:
            if (op == 1 && nwords >= 1) { /* create_params */
                int idx = -1;
                for (int i = 0; i < WL_MAX_DMABUF_P; i++) if (!c->dmabuf_params[i].in_use) { idx = i; break; }
                if (idx >= 0) {
                    c->dmabuf_params[idx].in_use = true;
                    c->dmabuf_params[idx].obj_id = args[0];
                    c->dmabuf_params[idx].fd = -1;
                    c->dmabuf_params[idx].offset = 0;
                    c->dmabuf_params[idx].stride = 0;
                    /* D4: roll the slot back if the object table is full (buffer paths already did) */
                    if (!wl_add_obj(c, args[0], OBJ_DMABUF_PARAMS, idx)) c->dmabuf_params[idx].in_use = false;
                }
            } else if (op == 0) wl_del_obj(g, ci, obj_id);
            break;

        case OBJ_DMABUF_PARAMS:
            if (op == 1) { /* add(plane, off, stride, mod_hi, mod_lo) + fd */
                int fd = wl_pop_fd(c); /* A2: pop even on truncated payloads — this request always carries an fd */
                if (nwords >= 5) {
                    if (o->aux >= 0 && o->aux < WL_MAX_DMABUF_P && args[0] == 0) {
                        /* R14 (audit F-3/CW-2): only DRM_FORMAT_MOD_LINEAR/0 is advertised;
                         * remember the modifier so create() can refuse a non-linear buffer
                         * instead of importing it as linear (skewed scanout). */
                        c->dmabuf_params[o->aux].mod_hi = args[3];
                        c->dmabuf_params[o->aux].mod_lo = args[4];
                        if (c->dmabuf_params[o->aux].fd >= 0) close(c->dmabuf_params[o->aux].fd);
                        c->dmabuf_params[o->aux].fd = fd;
                        c->dmabuf_params[o->aux].offset = (int32_t)args[1];
                        c->dmabuf_params[o->aux].stride = (int32_t)args[2];
                    } else if (fd >= 0) close(fd);
                } else if (fd >= 0) {
                    close(fd); /* A2: truncated params.add — drop its fd instead of stranding it in the queue */
                }
            } else if (op == 2 && nwords >= 4) { /* create */
                int bidx = -1;
                for (int i = 0; i < WL_MAX_BUFFERS; i++) if (!c->buffers[i].in_use) { bidx = i; break; }
                if (bidx >= 0 && o->aux >= 0 && o->aux < WL_MAX_DMABUF_P && c->dmabuf_params[o->aux].fd >= 0 &&
                    dmabuf_plane_span_ok(c->dmabuf_params[o->aux].fd, &c->dmabuf_params[o->aux],
                                         args[0], args[1], args[2])) { /* R14 (audit F-3/CW-2) */
                    uint32_t nid = 0xFF000000u + (++c->next_srv_id);
                    WlBuffer *b = &c->buffers[bidx];
                    memset(b, 0, sizeof(*b));
                    b->in_use = true; b->obj_id = nid; b->is_dmabuf = true; b->pool_idx = -1;
                    b->dmabuf_fd = c->dmabuf_params[o->aux].fd; c->dmabuf_params[o->aux].fd = -1;
                    b->offset = (uint32_t)c->dmabuf_params[o->aux].offset;
                    b->stride = c->dmabuf_params[o->aux].stride;
                    b->width = (int32_t)args[0]; b->height = (int32_t)args[1]; b->format = args[2];
                    if (wl_add_obj_server(c, nid, OBJ_BUFFER, bidx)) {
                        uint32_t cp[1] = { nid };
                        wl_send_msg(g, ci, obj_id, 0 /* created */, cp, 1, -1);
                    } else {
                        close(b->dmabuf_fd); b->dmabuf_fd = -1; b->in_use = false;
                        wl_send_msg(g, ci, obj_id, 1 /* failed */, NULL, 0, -1);
                    }
                } else {
                    /* R14 (audit F-3/CW-2): rejected geometry or no slot — release the
                     * params fd instead of leaking it behind a "failed" reply. */
                    if (o->aux >= 0 && o->aux < WL_MAX_DMABUF_P && c->dmabuf_params[o->aux].fd >= 0) {
                        close(c->dmabuf_params[o->aux].fd);
                        c->dmabuf_params[o->aux].fd = -1;
                    }
                    wl_send_msg(g, ci, obj_id, 1 /* failed */, NULL, 0, -1);
                }
            } else if (op == 3 && nwords >= 5) { /* create_immed */
                int bidx = -1;
                for (int i = 0; i < WL_MAX_BUFFERS; i++) if (!c->buffers[i].in_use) { bidx = i; break; }
                if (bidx >= 0 && o->aux >= 0 && o->aux < WL_MAX_DMABUF_P && c->dmabuf_params[o->aux].fd >= 0 &&
                    dmabuf_plane_span_ok(c->dmabuf_params[o->aux].fd, &c->dmabuf_params[o->aux],
                                         args[1], args[2], args[3])) { /* R14 (audit F-3/CW-2) */
                    WlBuffer *b = &c->buffers[bidx];
                    memset(b, 0, sizeof(*b));
                    b->in_use = true; b->obj_id = args[0]; b->is_dmabuf = true; b->pool_idx = -1;
                    b->dmabuf_fd = c->dmabuf_params[o->aux].fd; c->dmabuf_params[o->aux].fd = -1;
                    b->offset = (uint32_t)c->dmabuf_params[o->aux].offset;
                    b->stride = c->dmabuf_params[o->aux].stride;
                    b->width = (int32_t)args[1]; b->height = (int32_t)args[2]; b->format = args[3];
                    if (!wl_add_obj(c, args[0], OBJ_BUFFER, bidx)) {
                        close(b->dmabuf_fd); b->dmabuf_fd = -1; b->in_use = false;
                    }
                }
            } else if (op == 0) {
                if (o->aux >= 0 && o->aux < WL_MAX_DMABUF_P) {
                    if (c->dmabuf_params[o->aux].fd >= 0) close(c->dmabuf_params[o->aux].fd);
                    c->dmabuf_params[o->aux].in_use = false;
                }
                wl_del_obj(g, ci, obj_id);
            }
            break;

        case OBJ_BUFFER:
            if (op == 0) {
                if (o->aux >= 0 && o->aux < WL_MAX_BUFFERS) {
                    if (c->buffers[o->aux].dmabuf_fd >= 0) close(c->buffers[o->aux].dmabuf_fd);
                    c->buffers[o->aux].in_use = false;
                    c->buffers[o->aux].dmabuf_fd = -1;
                }
                wl_del_obj(g, ci, obj_id);
            }
            break;

        case OBJ_SURFACE:
            if (o->aux < 0 || o->aux >= WL_MAX_SURFACES) break;
            {
                int si = o->aux;
                WlSurface *s = &c->surfaces[si];
                if (op == 0) { /* destroy */
                    bool was_mapped = s->mapped;
                    bool was_active = (g->active_win_ci == ci && g->active_win_si == si);
                    /* R15 (audit F-36): the role objects (xdg_surface, toplevel,
                     * popup, deco, layer_surface, subsurface) all carry aux == si.
                     * Leaving them in the table after the surface slot frees lets a
                     * recycled slot inherit ghost roles — a late set_title/destroy on
                     * a stale toplevel id mutated or unmapped the NEW surface, and
                     * ghost subsurface children composited onto whatever now owns
                     * the slot. Sweep the table for every role object bound to this
                     * slot and drop it along with the surface's role fields. */
                    for (int oi = 0; oi < WL_MAX_OBJECTS; oi++) {
                        if (c->objs[oi].kind == OBJ_NONE || c->objs[oi].aux != si) continue;
                        if (c->objs[oi].kind == OBJ_XDG_SURFACE || c->objs[oi].kind == OBJ_XDG_TOPLEVEL ||
                            c->objs[oi].kind == OBJ_XDG_POPUP || c->objs[oi].kind == OBJ_XDG_DECO ||
                            c->objs[oi].kind == OBJ_LAYER_SURFACE || c->objs[oi].kind == OBJ_SUBSURFACE) {
                            /* wl_del_obj clears the slot (kind/id/aux) and emits
                             * wl_display.delete_id for client-minted ids — exactly
                             * the retirement both sides need. Safe to call while
                             * iterating: it only touches entry oi (ids are unique
                             * among live objects). */
                            wl_del_obj(g, ci, c->objs[oi].id);
                        }
                    }
                    s->in_use = false; s->mapped = false;
                    s->pending_buf_idx = -1; s->committed_buf_idx = -1;
                    s->xdg_surf_id = 0; s->xdg_toplevel_id = 0; s->xdg_popup_id = 0;
                    s->xdg_deco_id = 0; s->layer_surf_id = 0; s->subsurf_id = 0;
                    if (g->drag_mode != DRAG_NONE && g->drag_ci == ci && g->drag_si == si) {
                        g->drag_mode = DRAG_NONE;
                    }
                    if (c->cursor_surf_idx == si) {
                        c->cursor_surf_idx = -1;
                        load_default_cursor_sprite(g, true);
                    }
                    if (c->ptr_surf_id == obj_id) {
                        c->pointer_entered = false;
                        c->ptr_surf_id = 0;
                        if (g->ptr_ci == ci) g->ptr_ci = -1;
                    }
                    if (c->focused_surf_id == obj_id) {
                        c->kbd_entered = false;
                        c->focused_surf_id = 0;
                    }
                    if (was_active) {
                        g->active_win_ci = -1; g->active_win_si = -1;
                        wl_focus_next_topmost(g);
                    }
                    wl_del_obj(g, ci, obj_id);
                    if (was_mapped) mark_dirty_full(g);
                } else if (op == 1 && nwords >= 2) { /* attach(serial, buffer): exactly 2 payload words */
                    s->has_pending_attach = true;
                    if (args[0] == 0) {
                        s->pending_buf_idx = -1;
                    } else {
                        WlObj *bo = wl_find_obj(c, args[0]);
                        if (bo && bo->kind == OBJ_BUFFER) s->pending_buf_idx = bo->aux;
                        else s->pending_buf_idx = -1; /* A5: unknown/destroyed id must not resurrect a stale buffer */
                    }
                } else if (op == 2 && nwords >= 4) { /* damage */
                    if (!s->is_cursor_role) {
                        mark_dirty_rect(g, s->x + (int32_t)args[0], s->y + (int32_t)args[1], (int32_t)args[2], (int32_t)args[3]);
                    }
                } else if (op == 3 && nwords >= 1) { /* frame */
                    s->pending_cb_id = args[0];
                    wl_add_obj(c, args[0], OBJ_CALLBACK, si);
                } else if (op == 8 && nwords >= 1) { /* set_buffer_scale */
                    s->buf_scale = (int32_t)args[0] > 0 ? (int32_t)args[0] : 1;
                } else if (op == 9 && nwords >= 4) { /* damage_buffer */
                    if (!s->is_cursor_role) {
                        mark_dirty_rect(g, s->x + (int32_t)args[0], s->y + (int32_t)args[1], (int32_t)args[2], (int32_t)args[3]);
                    }
                } else if (op == 6) { /* commit */
                    if (s->sub_pos_dirty) {
                        s->sub_x = s->pending_sub_x;
                        s->sub_y = s->pending_sub_y;
                        s->sub_pos_dirty = false;
                    }
                    if (s->xdg_toplevel_id != 0 && !s->configured) {
                        int32_t iw = 960, ih = 540;
                        place_new_toplevel(g, s, &iw, &ih);
                        g->active_win_ci = ci;
                        g->active_win_si = si;
                        wl_configure_toplevel(g, ci, si, iw, ih);
                        wl_set_keyboard_focus(g, ci, si);
                    }
                    if (s->layer_surf_id != 0 && !s->configured) {
                        DatumMetrics lm;
                        datum_compute_metrics(g, &lm);
                        uint32_t lw = (s->layer_req_w > 0) ? (uint32_t)s->layer_req_w : (uint32_t)lm.field_w;
                        uint32_t lh = (s->layer_req_h > 0) ? (uint32_t)s->layer_req_h : 32u;
                        if (s->layer_anchor & 2u /* bottom */) s->y = lm.field_y + lm.field_h - (int32_t)lh;
                        else s->y = lm.spine_bottom;
                        if ((s->layer_anchor & 4u) && !(s->layer_anchor & 8u)) s->x = lm.field_x;
                        else if ((s->layer_anchor & 8u) && !(s->layer_anchor & 4u)) s->x = lm.field_x + lm.field_w - (int32_t)lw;
                        else s->x = lm.field_x + (lm.field_w - (int32_t)lw) / 2;
                        if (s->x < lm.field_x) s->x = lm.field_x;
                        uint32_t cfg[3] = { ++c->next_serial, lw, lh };
                        wl_send_msg(g, ci, s->layer_surf_id, 0 /* configure */, cfg, 3, -1);
                        s->configured = true;
                    }
                    if (s->has_pending_attach) {
                        s->has_pending_attach = false;
                        /* R15 (audit F-35): attach resolves the buffer id immediately;
                         * if the client destroyed the wl_buffer between attach and
                         * commit, the slot's in_use is false and obj_id is stale (or
                         * the slot already reused by a newer buffer) — and its
                         * dmabuf_fd was closed at destroy. Committing it emitted
                         * wl_buffer.release to the stale id (a libwayland client
                         * aborts on an event for an unknown object). The composite
                         * path already checks in_use; commit now fails closed too:
                         * the request matches neither branch below, so the surface
                         * keeps its previous state (null-commit semantics). */
                        if (s->pending_buf_idx >= 0 && s->pending_buf_idx < WL_MAX_BUFFERS
                            && c->buffers[s->pending_buf_idx].in_use) {
                            WlBuffer *b = &c->buffers[s->pending_buf_idx];
                            s->committed_buf_idx = s->pending_buf_idx;
                            s->buf_released = false;
                            bool first_map = !s->mapped;
                            s->mapped = true;
                            s->w = b->width;
                            s->h = b->height;
                            if (!s->logged_first_frame) {
                                s->logged_first_frame = true;
                                wlog("SURFACE_COMMIT ci=%d si=%d role=%s %dx%d fmt=0x%x dmabuf=%d title='%s'",
                                     ci, si,
                                     s->is_cursor_role ? "cursor" : s->xdg_toplevel_id ? "toplevel" : s->xdg_popup_id ? "popup" : s->subsurf_id ? "subsurf" : "other",
                                     s->w, s->h, b->format, b->is_dmabuf ? 1 : 0, s->title);
                            }
                            if (s->is_cursor_role) {
                                upload_wl_cursor_surface(g, c, si, c->cursor_xhot, c->cursor_yhot);
                                if (!s->buf_released) {
                                    s->buf_released = true;
                                    wl_send_msg(g, ci, b->obj_id, 0, NULL, 0, -1);
                                }
                            } else if (s->is_minimized) {
                                /* Never starve a minimized client waiting for wl_buffer::release */
                                if (!s->buf_released) {
                                    s->buf_released = true;
                                    wl_send_msg(g, ci, b->obj_id, 0, NULL, 0, -1);
                                }
                            } else {
                                if (first_map && s->xdg_toplevel_id != 0) {
                                    if (s->workspace < 1) s->workspace = g->active_workspace;
                                    reconcile_workspaces(g);
                                    wl_set_keyboard_focus(g, ci, si);
                                    mark_dirty_full(g);
                                } else if (s->subsurf_id != 0 && s->parent_surf_idx >= 0) {
                                    WlSurface *ps = &c->surfaces[s->parent_surf_idx];
                                    mark_dirty_rect(g, ps->x + s->sub_x, ps->y + s->sub_y, s->w, s->h);
                                } else {
                                    DatumMetrics dm;
                                    datum_compute_metrics(g, &dm);
                                    mark_dirty_rect(g, s->x - 2, s->y - dm.titlebar_h - 2, s->w + 4, s->h + dm.titlebar_h + 4);
                                }
                            }
                        } else if (s->pending_buf_idx == -1 && s->mapped) {
                            s->mapped = false;
                            s->committed_buf_idx = -1;
                            reconcile_workspaces(g);
                            mark_dirty_full(g);
                        }
                    } else if (s->mapped && !s->is_cursor_role) {
                        mark_dirty_rect(g, s->x, s->y, s->w, s->h);
                    }
                    if (s->pending_cb_id != 0) {
                        if (s->active_cb_id != 0) {
                            uint32_t ts_p[1] = { now_ms() };
                            wl_send_msg(g, ci, s->active_cb_id, 0, ts_p, 1, -1);
                            wl_del_obj(g, ci, s->active_cb_id);
                        }
                        s->active_cb_id = s->pending_cb_id;
                        s->pending_cb_id = 0;
                    }
                }
            }
            break;

        case OBJ_XDG_WM_BASE:
            if (op == 0) wl_del_obj(g, ci, obj_id);
            else if (op == 1 && nwords >= 1) { /* create_positioner */
                int idx = -1;
                for (int i = 0; i < WL_MAX_POSITIONERS; i++) if (!c->positioners[i].in_use) { idx = i; break; }
                if (idx >= 0) {
                    memset(&c->positioners[idx], 0, sizeof(c->positioners[idx]));
                    c->positioners[idx].in_use = true;
                    c->positioners[idx].obj_id = args[0];
                    wl_add_obj(c, args[0], OBJ_XDG_POSITIONER, idx);
                }
            } else if (op == 2 && nwords >= 2) { /* get_xdg_surface */
                WlObj *so = wl_find_obj(c, args[1]);
                if (so && so->kind == OBJ_SURFACE) {
                    c->surfaces[so->aux].xdg_surf_id = args[0];
                    wl_add_obj(c, args[0], OBJ_XDG_SURFACE, so->aux);
                }
            }
            break;

        case OBJ_XDG_POSITIONER:
            if (o->aux >= 0 && o->aux < WL_MAX_POSITIONERS) {
                WlPositioner *pos = &c->positioners[o->aux];
                if (op == 0) { pos->in_use = false; wl_del_obj(g, ci, obj_id); }
                else if (op == 1 && nwords >= 2) { pos->w = (int32_t)args[0]; pos->h = (int32_t)args[1]; }
                else if (op == 2 && nwords >= 4) { pos->ax = (int32_t)args[0]; pos->ay = (int32_t)args[1]; pos->aw = (int32_t)args[2]; pos->ah = (int32_t)args[3]; }
                else if (op == 3 && nwords >= 1) { pos->anchor = args[0]; }
                else if (op == 4 && nwords >= 1) { pos->gravity = args[0]; }
                else if (op == 6 && nwords >= 2) { pos->ox = (int32_t)args[0]; pos->oy = (int32_t)args[1]; }
            }
            break;

        case OBJ_XDG_SURFACE:
            if (op == 0) wl_del_obj(g, ci, obj_id);
            else if (op == 1 && nwords >= 1 && o->aux >= 0 && o->aux < WL_MAX_SURFACES) { /* get_toplevel */
                c->surfaces[o->aux].xdg_toplevel_id = args[0];
                wl_add_obj(c, args[0], OBJ_XDG_TOPLEVEL, o->aux);
            } else if (op == 2 && nwords >= 3 && o->aux >= 0 && o->aux < WL_MAX_SURFACES) { /* get_popup(id, parent_xdg, pos) */
                WlSurface *ps = &c->surfaces[o->aux];
                ps->xdg_popup_id = args[0];
                wl_add_obj(c, args[0], OBJ_XDG_POPUP, o->aux);

                int32_t par_x = g->ptr_x, par_y = g->ptr_y;
                WlObj *paro = wl_find_obj(c, args[1]);
                if (paro && paro->kind == OBJ_XDG_SURFACE && paro->aux >= 0 && paro->aux < WL_MAX_SURFACES) {
                    ps->parent_surf_idx = paro->aux;
                    par_x = c->surfaces[paro->aux].x;
                    par_y = c->surfaces[paro->aux].y;
                }
                int32_t rx = 0, ry = 0, rw = 240, rh = 200;
                WlObj *poso = wl_find_obj(c, args[2]);
                if (poso && poso->kind == OBJ_XDG_POSITIONER && poso->aux >= 0 && poso->aux < WL_MAX_POSITIONERS) {
                    WlPositioner *pos = &c->positioners[poso->aux];
                    if (pos->w > 0) rw = pos->w;
                    if (pos->h > 0) rh = pos->h;
                    rx = pos->ax + pos->ox;
                    ry = pos->ay + pos->ah + pos->oy;
                    if (pos->anchor == 1 || pos->anchor == 5 || pos->anchor == 7) ry = pos->ay + pos->oy; /* top */
                    if (pos->anchor == 4 || pos->anchor == 7 || pos->anchor == 8) rx = pos->ax + pos->aw + pos->ox; /* right */
                }
                int32_t gx, gy;
                DatumMetrics pm;
                datum_compute_metrics(g, &pm);
                /* D6: derive in 64-bit (client positioner offsets can overflow int32)
                 * and keep the configure position relative to the parent >= 0 so
                 * strict clients never see a wrapped-negative popup position */
                int64_t gx64 = (int64_t)par_x + (int64_t)rx;
                int64_t gy64 = (int64_t)par_y + (int64_t)ry;
                if (gx64 + rw > pm.field_x + pm.field_w) gx64 = pm.field_x + pm.field_w - rw - 4;
                if (gy64 + rh > pm.field_y + pm.field_h) gy64 = pm.field_y + pm.field_h - rh - 4;
                if (gx64 < pm.field_x) gx64 = pm.field_x;
                if (gy64 < pm.spine_bottom) gy64 = pm.spine_bottom;
                int32_t rel_x = (int32_t)(gx64 - (int64_t)par_x);
                int32_t rel_y = (int32_t)(gy64 - (int64_t)par_y);
                if (rel_x < 0) { rel_x = 0; gx64 = par_x; }
                if (rel_y < 0) { rel_y = 0; gy64 = par_y; }
                if (gx64 < pm.field_x) gx64 = pm.field_x;
                if (gy64 < pm.spine_bottom) gy64 = pm.spine_bottom;
                gx = (int32_t)gx64;
                gy = (int32_t)gy64;
                ps->x = gx; ps->y = gy;
                uint32_t pp[4] = { (uint32_t)rel_x, (uint32_t)rel_y, (uint32_t)rw, (uint32_t)rh };
                wl_send_msg(g, ci, args[0], 0 /* xdg_popup::configure */, pp, 4, -1);
                uint32_t sp[1] = { ++c->next_serial };
                wl_send_msg(g, ci, obj_id, 0 /* xdg_surface::configure */, sp, 1, -1);
            } else if (op == 3 && nwords >= 1 && o->aux >= 0 && o->aux < WL_MAX_SURFACES) {
                /* R14 (audit CW-3): the opcode table was off by one — op 3 is
                 * ack_configure(serial), set_window_geometry is op 4, and there was
                 * no ack handler at all (configure serials sent at get_popup/toplevel
                 * were never acknowledged). Track the acked serial; commit-before-ack
                 * stays tolerated (this shell's documented leniency) but the wire map
                 * is now correct. */
                c->surfaces[o->aux].xdg_acked_serial = args[0];
            } else if (op == 4 && nwords >= 4 && o->aux >= 0 && o->aux < WL_MAX_SURFACES) { /* set_window_geometry */
                c->surfaces[o->aux].geom_x = (int32_t)args[0];
                c->surfaces[o->aux].geom_y = (int32_t)args[1];
                c->surfaces[o->aux].geom_w = (int32_t)args[2];
                c->surfaces[o->aux].geom_h = (int32_t)args[3];
            }
            break;

        case OBJ_XDG_TOPLEVEL:
            if (o->aux < 0 || o->aux >= WL_MAX_SURFACES) break;
            {
                int si = o->aux;
                WlSurface *s = &c->surfaces[si];
                DatumMetrics m;
                datum_compute_metrics(g, &m);
                if (op == 0) {
                    bool was_active = (g->active_win_ci == ci && g->active_win_si == si);
                    s->xdg_toplevel_id = 0;
                    s->mapped = false;
                    if (g->drag_mode != DRAG_NONE && g->drag_ci == ci && g->drag_si == si) g->drag_mode = DRAG_NONE;
                    wl_del_obj(g, ci, obj_id);
                    reconcile_workspaces(g);
                    if (was_active) {
                        g->active_win_ci = -1; g->active_win_si = -1;
                        wl_focus_next_topmost(g);
                    }
                    mark_dirty_full(g);
                }
                else if (op == 2) { read_wl_str(args, nwords, s->title, sizeof(s->title)); mark_dirty_full(g); }
                else if (op == 3) { read_wl_str(args, nwords, s->app_id, sizeof(s->app_id)); mark_dirty_full(g); }
                else if (op == 5) { /* move (CSD drag!) */
                    /* R15 (audit F-34): per xdg-shell the serial must match an
                     * input event the compositor sent for an implicit grab on this
                     * surface. The old code ignored the serial entirely, so any
                     * background client could arm DRAG_MOVE and steal the user's
                     * next pointer interaction. Require the button to be currently
                     * held AND the serial to echo the press's serial. */
                    if (!s->is_maximized && !s->is_fullscreen &&
                        g->ptr_btn_down && nwords >= 2 && args[1] != 0u && args[1] == g->grab_serial) {
                        g->drag_mode = DRAG_MOVE;
                        g->drag_ci = ci; g->drag_si = si;
                        g->drag_start_px = g->ptr_x; g->drag_start_py = g->ptr_y;
                        g->drag_orig_x = s->x; g->drag_orig_y = s->y;
                    }
                } else if (op == 6) { /* resize (CSD resize!) */
                    /* R15 (audit F-34): same implicit-grab validation as move. */
                    if (!s->is_maximized && !s->is_fullscreen &&
                        g->ptr_btn_down && nwords >= 2 && args[1] != 0u && args[1] == g->grab_serial) {
                        g->drag_mode = DRAG_RESIZE;
                        g->drag_ci = ci; g->drag_si = si;
                        g->drag_start_px = g->ptr_x; g->drag_start_py = g->ptr_y;
                        g->drag_orig_w = s->w; g->drag_orig_h = s->h;
                    }
                } else if (op == 7) { /* R10-2: set_maximized is opcode 7 (not 9) — fills from spine to bottom edge */
                    s->saved_x = s->x; s->saved_y = s->y; s->saved_w = s->w; s->saved_h = s->h;
                    s->is_maximized = true;
                    s->snap_mode = SNAP_MAX;
                    s->x = m.field_x;
                    s->y = m.field_y + (s->has_ssd ? m.titlebar_h : 0);
                    wl_configure_toplevel(g, ci, si, m.field_w, m.field_y + m.field_h - s->y);
                } else if (op == 8) { /* R10-2: unset_maximized is opcode 8 */
                    s->is_maximized = false;
                    s->snap_mode = SNAP_NONE;
                    s->x = s->saved_x; s->y = s->saved_y;
                    wl_configure_toplevel(g, ci, si, s->saved_w > 200 ? s->saved_w : 960, s->saved_h > 150 ? s->saved_h : 540);
                } else if (op == 9) { /* R10-2: set_fullscreen is opcode 9 — spine never covered in DATUM shell */
                    s->saved_x = s->x; s->saved_y = s->y; s->saved_w = s->w; s->saved_h = s->h;
                    s->is_fullscreen = true;
                    s->x = m.field_x;
                    s->y = m.field_y;
                    wl_configure_toplevel(g, ci, si, m.field_w, m.field_h);
                } else if (op == 10) { /* R10-2: unset_fullscreen is opcode 10 */
                    s->is_fullscreen = false;
                    s->x = s->saved_x; s->y = s->saved_y;
                    wl_configure_toplevel(g, ci, si, s->saved_w > 200 ? s->saved_w : 960, s->saved_h > 150 ? s->saved_h : 540);
                } else if (op == 11) { /* R10-2: set_minimized is opcode 11 */
                    s->is_minimized = true;
                    mark_dirty_full(g);
                }
            }
            break;

        case OBJ_XDG_DECO_MGR:
            if (op == 0) wl_del_obj(g, ci, obj_id);
            else if (op == 1 && nwords >= 2) { /* get_toplevel_decoration(id, xdg_toplevel) */
                WlObj *to = wl_find_obj(c, args[1]);
                if (to && to->kind == OBJ_XDG_TOPLEVEL && to->aux >= 0 && to->aux < WL_MAX_SURFACES) {
                    c->surfaces[to->aux].xdg_deco_id = args[0];
                    c->surfaces[to->aux].has_ssd = true;
                    wl_add_obj(c, args[0], OBJ_XDG_DECO, to->aux);
                    uint32_t dm[1] = { 2u /* SERVER_SIDE */ };
                    wl_send_msg(g, ci, args[0], 0 /* configure */, dm, 1, -1);
                }
            }
            break;

        case OBJ_XDG_DECO:
            if (op == 0) {
                if (o->aux >= 0 && o->aux < WL_MAX_SURFACES) {
                    c->surfaces[o->aux].xdg_deco_id = 0;
                }
                wl_del_obj(g, ci, obj_id);
            } else if (op == 1 || op == 2) {
                uint32_t dm[1] = { 2u /* SERVER_SIDE */ };
                wl_send_msg(g, ci, obj_id, 0, dm, 1, -1);
            }
            break;

        case OBJ_SEAT:
            if (op == 0 && nwords >= 1) { /* get_pointer */
                c->pointer_id = args[0];
                wl_add_obj(c, args[0], OBJ_POINTER, 0);
            } else if (op == 1 && nwords >= 1) { /* get_keyboard */
                c->keyboard_id = args[0];
                wl_add_obj(c, args[0], OBJ_KEYBOARD, 0);
                void *km = NULL;
                char kpath[64];
                snprintf(kpath, sizeof(kpath), "/dev/shm/.entropic_xkb_%d_%u", (int)getpid(), ++c->next_serial);
                int kfd = create_shm_arena("entropic-xkb", kpath, sizeof(k_xkb_keymap), &km);
                unlink(kpath);
                if (kfd >= 0 && km) {
                    memcpy(km, k_xkb_keymap, sizeof(k_xkb_keymap));
                    munmap(km, sizeof(k_xkb_keymap));
                    uint32_t kp[2] = { 1u /* XKB_V1 */, (uint32_t)sizeof(k_xkb_keymap) };
                    wl_send_msg(g, ci, args[0], 0 /* keymap */, kp, 2, kfd);
                    /* kfd ownership passes to wl_send_raw (queued if socket is full) */
                }
                uint32_t ri[2] = { 25u, 400u };
                wl_send_msg(g, ci, args[0], 5 /* repeat_info */, ri, 2, -1);
            } else if (op == 2 && nwords >= 1) {
                c->touch_id = args[0];
                wl_add_obj(c, args[0], OBJ_TOUCH, 0);
            } else if (op == 3) { /* release */
                /* R10-12: releasing the seat left pointer_id/keyboard_id/touch_id
                 * live, so enter/leave/motion/key events kept targeting objects the
                 * client had already destroyed (client-side invalid-object kill).
                 * Zero them like the pointer/keyboard release handlers do. */
                c->pointer_id = 0;
                c->keyboard_id = 0;
                c->touch_id = 0;
                wl_del_obj(g, ci, obj_id);
            }
            break;

        case OBJ_POINTER:
            if (op == 0 && nwords >= 4) {
                /* CRITICAL FIX: wl_pointer opcode 0 is set_cursor(serial, surface, hotspot_x, hotspot_y), NOT destroy! */
                uint32_t sid = args[1];
                c->cursor_xhot = (int32_t)args[2];
                c->cursor_yhot = (int32_t)args[3];
                if (sid == 0) {
                    c->cursor_surf_idx = -1;
                    load_default_cursor_sprite(g, true);
                } else {
                    WlObj *so = wl_find_obj(c, sid);
                    if (so && so->kind == OBJ_SURFACE && so->aux >= 0 && so->aux < WL_MAX_SURFACES) {
                        c->cursor_surf_idx = so->aux;
                        c->surfaces[so->aux].is_cursor_role = true;
                        upload_wl_cursor_surface(g, c, so->aux, c->cursor_xhot, c->cursor_yhot);
                    }
                }
            } else if (op == 1) { /* release */
                if (c->pointer_id == obj_id) c->pointer_id = 0;
                wl_del_obj(g, ci, obj_id);
            }
            break;

        case OBJ_KEYBOARD:
            if (op == 0) { if (c->keyboard_id == obj_id) c->keyboard_id = 0; wl_del_obj(g, ci, obj_id); }
            break;

        case OBJ_TOUCH:
            if (op == 0) { if (c->touch_id == obj_id) c->touch_id = 0; wl_del_obj(g, ci, obj_id); }
            break;

        case OBJ_SUBCOMPOSITOR:
            if (op == 0) wl_del_obj(g, ci, obj_id);
            else if (op == 1 && nwords >= 3) { /* get_subsurface(id, surface, parent) */
                WlObj *so = wl_find_obj(c, args[1]);
                WlObj *po = wl_find_obj(c, args[2]);
                if (so && so->kind == OBJ_SURFACE && po && po->kind == OBJ_SURFACE) {
                    c->surfaces[so->aux].subsurf_id = args[0];
                    c->surfaces[so->aux].parent_surf_idx = po->aux;
                    wl_add_obj(c, args[0], OBJ_SUBSURFACE, so->aux);
                }
            }
            break;

        case OBJ_SUBSURFACE:
            if (o->aux >= 0 && o->aux < WL_MAX_SURFACES) {
                WlSurface *s = &c->surfaces[o->aux];
                if (op == 0) { s->subsurf_id = 0; s->parent_surf_idx = -1; wl_del_obj(g, ci, obj_id); }
                else if (op == 1 && nwords >= 2) { /* set_position(x, y) */
                    s->pending_sub_x = (int32_t)args[0];
                    s->pending_sub_y = (int32_t)args[1];
                    s->sub_pos_dirty = true;
                }
            }
            break;

        case OBJ_LAYER_SHELL:
            if (op == 1) wl_del_obj(g, ci, obj_id);
            else if (op == 0 && nwords >= 4) { /* get_layer_surface */
                WlObj *so = wl_find_obj(c, args[1]);
                if (so && so->kind == OBJ_SURFACE) {
                    WlSurface *s = &c->surfaces[so->aux];
                    s->layer_surf_id = args[0];
                    s->configured = false;
                    wl_add_obj(c, args[0], OBJ_LAYER_SURFACE, so->aux);
                }
            }
            break;

        case OBJ_LAYER_SURFACE:
            if (o->aux >= 0 && o->aux < WL_MAX_SURFACES) {
                WlSurface *s = &c->surfaces[o->aux];
                if (op == 0 && nwords >= 2) { s->layer_req_w = (int32_t)args[0]; s->layer_req_h = (int32_t)args[1]; }
                else if (op == 1 && nwords >= 1) {
                    DatumMetrics m;
                    datum_compute_metrics(g, &m);
                    s->layer_anchor = args[0];
                    if (s->layer_anchor & 2u /* bottom */) s->y = m.field_y + m.field_h - (s->layer_req_h > 0 ? s->layer_req_h : 36);
                    else s->y = m.spine_bottom;
                }
                else if (op == 2 && nwords >= 1) { s->layer_excl = (int32_t)args[0]; }
                /* R15 (audit F-31): per wlr-layer-shell-unstable-v1.xml the requests
                 * are set_size=0, set_anchor=1, set_exclusive_zone=2, set_margin=3,
                 * set_keyboard_interactivity=4, get_popup=5, ack_configure=6,
                 * destroy=7 (set_layer=8 since v2; we advertise v4). R10-2's comment
                 * asserted "destroy is opcode 5 (opcode 7 does not exist)" and mapped
                 * op 5 to the destroy path — so a real client's get_popup destroyed
                 * its layer surface (later use = invalid_object kill), and a real
                 * destroy (op 7) was unhandled, leaking the slot and object while
                 * the surface stayed mapped forever (ghost panel; cycles exhaust the
                 * 96-surface/768-object tables). */
                else if (op == 5 && nwords >= 1) { /* get_popup(popup) — track the popup object */
                    wl_add_obj(c, args[0], OBJ_XDG_POPUP, o->aux);
                } else if (op == 6) { /* ack_configure(serial) — mark configured */
                    s->configured = true;
                } else if (op == 7) { /* destroy */
                    s->layer_surf_id = 0;
                    s->mapped = false;
                    wl_del_obj(g, ci, obj_id);
                    mark_dirty_full(g);
                }
            }
            break;

        case OBJ_DATA_DEV_MGR:
            if (op == 0 && nwords >= 1) wl_add_obj(c, args[0], OBJ_DATA_SOURCE, 0);
            else if (op == 1 && nwords >= 2) {
                c->data_dev_id = args[0];
                wl_add_obj(c, args[0], OBJ_DATA_DEVICE, 0);
                if (g->host_clip_len > 0) send_host_clipboard_to_client(g, ci);
            }
            break;

        case OBJ_DATA_DEVICE:
            if (op == 1 && nwords >= 2) { /* set_selection(source, serial) */
                /* R15 (audit F-38): the source id was stored unvalidated — a later
                 * host-initiated clipboard sync emitted wl_data_source.send onto an
                 * id the client never created, and a libwayland client aborts on an
                 * event for an unknown object. Fail closed: only accept a live
                 * OBJ_DATA_SOURCE (0 = unset the selection). */
                if (args[0] == 0u) {
                    c->data_src_id = 0u;
                    g->sel_ci = -1;
                } else {
                    WlObj *src = wl_find_obj(c, args[0]);
                    if (src && src->kind == OBJ_DATA_SOURCE) {
                        c->data_src_id = args[0];
                        g->sel_ci = ci;
                    }
                }
            } else if (op == 2) { /* destroy */
                /* R14 (audit CW-5): same fix pattern as wl_seat.release (R10-12) —
                 * destroying the data device left c->data_dev_id dangling, so the
                 * next host->guest clipboard copy emitted data_offer/selection
                 * events to a destroyed object id and libwayland killed the client
                 * connection. */
                if (c->data_dev_id == obj_id) c->data_dev_id = 0;
                wl_del_obj(g, ci, obj_id);
            }
            break;

        case OBJ_DATA_SOURCE:
            if (op == 1) {
                if (c->data_src_id == obj_id) c->data_src_id = 0;
                wl_del_obj(g, ci, obj_id);
            }
            break;

        case OBJ_DATA_OFFER:
            /* R15 (audit F-29): R10-2's own "opcode fix" was inverted. Per
             * wayland.xml the wl_data_offer requests are: accept=0 (serial, mime —
             * NO fd), receive=1 (mime, fd — carries the SCM_RIGHTS fd), destroy=2,
             * finish=3, set_actions=4. R10-2 implemented receive=0/destroy=1, so a
             * normal GTK/Qt paste (receive, op 1) ran wl_del_obj and never popped
             * the fd — the pipe fd stranded in rx_fds until the client's next
             * create_pool popped it, fstat gave st_size == 0, and the fail-close
             * invalid_fd error KILLED the client. Meanwhile accept (op 0) popped a
             * stale fd and real destroy (op 2) leaked the offer. */
            if (op == 1) { /* receive(mime, fd) */
                int rfd = wl_pop_fd(c);
                if (rfd >= 0) {
                    if (g->host_clip_len > 0) {
                        ssize_t wr = write(rfd, g->host_clip, g->host_clip_len);
                        (void)wr;
                    }
                    close(rfd);
                }
            } else if (op == 2) wl_del_obj(g, ci, obj_id);
            /* op == 0 accept: no fd, no state to track.
             * op == 3 finish, op == 4 set_actions: accepted, no state to track. */
            break;

        case OBJ_XDG_POPUP:
            if (op == 0) {
                if (o->aux >= 0 && o->aux < WL_MAX_SURFACES) {
                    c->surfaces[o->aux].xdg_popup_id = 0;
                    c->surfaces[o->aux].mapped = false;
                }
                wl_del_obj(g, ci, obj_id);
                mark_dirty_full(g);
            }
            break;

        case OBJ_REGION:
        case OBJ_OUTPUT:
            if (op == 0) wl_del_obj(g, ci, obj_id);
            break;

        default:
            break;
    }
}

static void wl_process_rx(Comp *g, int ci) {
    WlClient *c = &g->clients[ci];
    while (c->active && c->rx_len >= 8u) {
        uint32_t obj_id, hdr;
        memcpy(&obj_id, c->rx, 4);
        memcpy(&hdr, c->rx + 4, 4);
        uint32_t size = (hdr >> 16) & 0xFFFFu;
        uint16_t op = (uint16_t)(hdr & 0xFFFFu);
        if (size < 8u || (size & 3u) != 0u || size > WL_RX_CAP) {
            wl_close_client(g, ci);
            return;
        }
        if (c->rx_len < size) break;
        uint32_t args[256];
        size_t nwords = (size - 8u) / 4u;
        if (nwords > 256u) {
            /* D2: an oversized (possibly fd-carrying) message must never be silently
             * dropped — that would strand its queued fds and desync every later
             * create_pool. Kill the client as a protocol error instead. */
            wl_post_error(g, ci, 1u, 3u /* wl_display.error.implementation */, "message too large");
            return;
        }
        if (nwords > 0) memcpy(args, c->rx + 8, nwords * 4u);
        wl_dispatch(g, ci, obj_id, op, args, nwords);
        if (!c->active) return;
        size_t rem = c->rx_len - size;
        if (rem > 0) memmove(c->rx, c->rx + size, rem);
        c->rx_len = rem;
    }
}

/* ==================== MAIN EVENT LOOP ==================== */
static int compute_idle_poll_timeout_ms(const Comp *g) {
    if (g->scene_dirty || g->sheet_anim_active) return 8;
    uint64_t now = now_ns();
    int best_ms = -1;
    if (g->toast_expire_ns > 0ull) {
        if (g->toast_expire_ns <= now) return 0;
        uint64_t rem_ms = (g->toast_expire_ns - now) / 1000000ull + 10ull;
        best_ms = (rem_ms > 60000ull) ? 60000 : (int)rem_ms;
    }
    struct timespec rt;
    clock_gettime(CLOCK_REALTIME, &rt);
    struct tm tm_now;
    localtime_r(&rt.tv_sec, &tm_now);
    int ms_to_min = (60 - tm_now.tm_sec) * 1000 - (int)(rt.tv_nsec / 1000000L) + 50;
    if (ms_to_min < 250) ms_to_min = 250;
    if (ms_to_min > 60500) ms_to_min = 60500;
    if (best_ms < 0 || ms_to_min < best_ms) best_ms = ms_to_min;
    return best_ms;
}

static void datum_tick_timers(Comp *g) {
    uint64_t now = now_ns();
    if (g->sheet_anim_active) {
        uint64_t elapsed_ms = (now >= g->sheet_anim_start_ns)
            ? ((now - g->sheet_anim_start_ns) / 1000000ull)
            : (uint64_t)DATUM_MOTION_SHEET_MS;
        if (elapsed_ms >= (uint64_t)DATUM_MOTION_SHEET_MS) {
            g->sheet_anim_active = false;
        }
        mark_dirty_full(g);
    }
    if (g->toast_expire_ns > 0ull && now >= g->toast_expire_ns) {
        g->toast_expire_ns = 0ull;
        mark_dirty_full(g);
    }
    time_t now_t = time(NULL);
    struct tm tm_now;
    localtime_r(&now_t, &tm_now);
    if (tm_now.tm_min != g->last_clock_min) {
        DatumMetrics m;
        datum_compute_metrics(g, &m);
        mark_dirty_rect(g, m.frame_x, m.frame_y, m.frame_w, m.spine_h);
    }
}

static int run_snapshot_mode(Comp *g, const char *ppm_path, const char *scene) {
    g->snapshot_mode = true;
    g->fb_px = (uint32_t *)calloc((size_t)g->fb_w * (size_t)g->fb_h, sizeof(uint32_t));
    if (!g->fb_px) return 1;

    DatumMetrics m;
    datum_compute_metrics(g, &m);

    /* Deterministic launcher catalog (including muted X11-only entries) for visual audit */
    g->app_count = 0;
    add_launcher_app_full(g, "Foot terminal", "foot", "System", "Wayland · foot", ICON_TERMINAL, true);
    add_launcher_app_full(g, "Files", "thunar", "Files", "GTK4 · Wayland", ICON_FILES, true);
    add_launcher_app_full(g, "System monitor", "htop", "Utilities", "Qt6 · Wayland", ICON_MONITOR, true);
    add_launcher_app_full(g, "Kdenlive", "kdenlive", "Media", "Qt6 · Wayland", ICON_MEDIA, true);
    add_launcher_app_full(g, "GIMP 2.10", "gimp", "Media", "Needs Thin or Fat", ICON_X11, false);
    add_launcher_app_full(g, "Legacy CAD viewer", "xterm", "Development", "Needs Thin or Fat", ICON_X11, false);
    datum_init_default_dock(g);

    g->wifi_online = true;
    snprintf(g->wifi_summary, sizeof(g->wifi_summary), "Host bridge · 5 GHz");
    snprintf(g->wifi_detail, sizeof(g->wifi_detail), "Wayland %s transport active", g->dmabuf_enabled ? "DMA-BUF" : "SHM");
    g->battery_pct = 84;
    g->battery_charging = false;
    snprintf(g->battery_status, sizeof(g->battery_status), "Discharging");
    g->volume_pct = 68;
    g->audio_muted = false;
    g->notif_count = 0;
    g->unread_notifs = 0;
    push_notification(g, "Overlay mounted", "/opt/entropic/datum active", false);
    push_notification(g, "Wayland lane active", "presentd Pantheon under DATUM", false);

    /* Representative floating windows with Pantheon SSD frames */
    g->demo_win_count = 2;
    g->demo_focused_idx = 0;
    g->active_workspace = 1;
    int32_t w1 = (m.field_w * 46) / 100;
    int32_t h1 = (m.field_h * 58) / 100;
    if (m.is_narrow) {
        w1 = m.field_w - dpx(g, 24);
        h1 = (m.field_h * 46) / 100;
    }
    if (w1 < dpx(g, 240)) w1 = dpx(g, 240);
    if (h1 < dpx(g, 180)) h1 = dpx(g, 180);

    DemoWin *dw0 = &g->demo_wins[0];
    memset(dw0, 0, sizeof(*dw0));
    dw0->active = true;
    dw0->workspace = 1;
    dw0->x = m.field_x + dpx(g, 28);
    dw0->y = m.field_y + m.titlebar_h + dpx(g, 24);
    dw0->w = w1;
    dw0->h = h1;
    snprintf(dw0->title, sizeof(dw0->title), "Foot terminal");
    snprintf(dw0->app_id, sizeof(dw0->app_id), "foot");
    dw0->icon = ICON_TERMINAL;
    dw0->kind = 0;

    DemoWin *dw1 = &g->demo_wins[1];
    memset(dw1, 0, sizeof(*dw1));
    dw1->active = true;
    dw1->workspace = 1;
    dw1->x = m.field_x + m.field_w - w1 - dpx(g, 28);
    dw1->y = m.field_y + m.titlebar_h + dpx(g, 64);
    if (m.is_narrow) {
        dw1->x = m.field_x + dpx(g, 12);
        dw1->y = dw0->y + dw0->h + m.titlebar_h + dpx(g, 16);
        dw1->h = m.field_h - (dw1->y - m.field_y) - m.dock_h - dpx(g, 16);
        if (dw1->h < dpx(g, 120)) dw1->active = false;
    }
    dw1->w = w1;
    if (!m.is_narrow) dw1->h = h1;
    snprintf(dw1->title, sizeof(dw1->title), "Files");
    snprintf(dw1->app_id, sizeof(dw1->app_id), "thunar");
    dw1->icon = ICON_FILES;
    dw1->kind = 1;

    reconcile_workspaces(g);

    if (scene && strcmp(scene, "apps") == 0) {
        g->active_sheet = SHEET_APPS;
        g->apps_tab = 0;
        g->apps_query[0] = '\0';
    } else if (scene && strcmp(scene, "multitasking") == 0) {
        g->active_sheet = SHEET_MULTITASKING;
    } else if (scene && strcmp(scene, "indicators") == 0) {
        g->active_sheet = SHEET_SOUND;
    } else if (scene && strcmp(scene, "session") == 0) {
        g->active_sheet = SHEET_SESSION;
    } else if (scene && strcmp(scene, "notifications") == 0) {
        g->active_sheet = SHEET_NOTIFICATIONS;
    } else {
        g->active_sheet = SHEET_NONE;
    }
    g->sheet_anim_active = false;

    compose_desktop_scene(g);

    FILE *fp = fopen(ppm_path, "wb");
    if (!fp) {
        free(g->fb_px);
        g->fb_px = NULL;
        return 1;
    }
    fprintf(fp, "P6\n%u %u\n255\n", g->fb_w, g->fb_h);
    for (size_t i = 0; i < (size_t)g->fb_w * (size_t)g->fb_h; i++) {
        uint32_t px = g->fb_px[i];
        uint8_t rgb[3] = {
            (uint8_t)((px >> 16) & 0xFFu),
            (uint8_t)((px >> 8) & 0xFFu),
            (uint8_t)(px & 0xFFu)
        };
        fwrite(rgb, 1, 3, fp);
    }
    fclose(fp);
    free(g->fb_px);
    g->fb_px = NULL;
    return 0;
}

int main(int argc, char **argv) {
    g_boot_ns = now_ns();
    if (argc >= 2 && strcmp(argv[1], "--version") == 0) {
        printf("entropic-wl-presentd-v2-datum-pantheon\n");
        return 0;
    }

    r7_install(); /* R7: registered-range SIGBUS recovery */

    Comp *g = (Comp *)calloc(1, sizeof(*g));
    if (!g) return 1;
    g->hwc_listen_fd = -1;
    g->hwc_fd = -1;
    g->wl_listen_fd = -1;
    g->fb_fd = -1;
    g->ctrl_fd = -1;
    g->fb_w = 1280;
    g->fb_h = 720;
    g->refresh_hz = 60;
    g->ptr_ci = -1;
    g->kbd_ci = -1;
    g->active_win_ci = -1;
    g->active_win_si = -1;
    g->sel_ci = -1;
    g->last_clock_min = -1;
    g->spine_hover = -1;
    g->dock_hover_idx = -1;
    g->dock_drag_idx = -1;
    g->apps_hover = -1;
    g->ctx_menu_hover = -1;
    g->ctx_target_ci = -1;
    g->ctx_target_si = -1;
    g->ctx_target_app = -1;
    g->mt_drag_ci = -1;
    g->mt_drag_si = -1;
    g->mt_hover_ws = -1;
    g->demo_focused_idx = -1;
    g->active_workspace = 1;
    g->workspace_count = 2;
    g->volume_pct = 68;
    g->power_profile_idx = 1;
    g->battery_pct = -1;
    snprintf(g->wifi_summary, sizeof(g->wifi_summary), "Host bridge");
    snprintf(g->battery_status, sizeof(g->battery_status), "Host power");
    for (int i = 0; i < WL_MAX_CLIENTS; i++) { g->clients[i].fd = -1; g->clients[i].cursor_surf_idx = -1; }
    snprintf(g->hwc_sock_path, sizeof(g->hwc_sock_path), "/tmp/entropic/entropic-display.sock");
    snprintf(g->wl_sock_path, sizeof(g->wl_sock_path), "/tmp/entropic/wayland-0");

    /* Load Part B2 / C6 environment defaults from SynthProcGenerator.kt */
    g->ui_density = 1.0f;
    const char *env_dens = getenv("ENTROPIC_UI_DENSITY");
    if (env_dens && env_dens[0]) {
        float d = (float)atof(env_dens);
        if (d >= 0.75f && d <= 4.0f) g->ui_density = d;
    }
    const char *env_tv = getenv("ENTROPIC_UI_TV");
    if (env_tv && strcmp(env_tv, "1") == 0) g->is_tv = true;
    const char *env_theme = getenv("ENTROPIC_DATUM_THEME");
    if (env_theme && strcasecmp(env_theme, "paper") == 0) g->is_paper = true;
    const char *env_inset = getenv("ENTROPIC_UI_SAFE_INSET");
    if (env_inset && strcmp(env_inset, "1") == 0) g->safe_inset = true;

    const char *snapshot_ppm = NULL;
    const char *snapshot_scene = "desktop";

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--width") == 0 && i + 1 < argc) g->fb_w = (uint32_t)atoi(argv[++i]);
        else if (strcmp(argv[i], "--height") == 0 && i + 1 < argc) g->fb_h = (uint32_t)atoi(argv[++i]);
        else if (strcmp(argv[i], "--hz") == 0 && i + 1 < argc) g->refresh_hz = atoi(argv[++i]);
        else if (strcmp(argv[i], "--sock") == 0 && i + 1 < argc) snprintf(g->hwc_sock_path, sizeof(g->hwc_sock_path), "%s", argv[++i]);
        else if (strcmp(argv[i], "--wl-sock") == 0 && i + 1 < argc) snprintf(g->wl_sock_path, sizeof(g->wl_sock_path), "%s", argv[++i]);
        else if (strcmp(argv[i], "--dmabuf") == 0) g->dmabuf_enabled = true;
        else if (strcmp(argv[i], "--shm") == 0) g->dmabuf_enabled = false;
        else if (strcmp(argv[i], "--density") == 0 && i + 1 < argc) {
            float d = (float)atof(argv[++i]);
            if (d >= 0.75f && d <= 4.0f) g->ui_density = d;
        }
        else if (strcmp(argv[i], "--tv") == 0) g->is_tv = true;
        else if (strcmp(argv[i], "--paper") == 0) g->is_paper = true;
        else if (strcmp(argv[i], "--graphite") == 0) g->is_paper = false;
        else if (strcmp(argv[i], "--safe-inset") == 0) g->safe_inset = true;
        else if (strcmp(argv[i], "--render-snapshot") == 0 && i + 1 < argc) snapshot_ppm = argv[++i];
        else if (strcmp(argv[i], "--snapshot-scene") == 0 && i + 1 < argc) snapshot_scene = argv[++i];
    }
    if (g->fb_w < 320 || g->fb_w > 4096) g->fb_w = 1280;
    if (g->fb_h < 240 || g->fb_h > 4096) g->fb_h = 720;
    if (g->refresh_hz < 30 || g->refresh_hz > 240) g->refresh_hz = 60;
    g->fb_stride = g->fb_w * 4u;
    g->fb_bytes = (size_t)g->fb_stride * (size_t)g->fb_h;
    g->ptr_x = (int32_t)(g->fb_w / 2u);
    g->ptr_y = (int32_t)(g->fb_h / 2u);

    if (snapshot_ppm) {
        int rc = run_snapshot_mode(g, snapshot_ppm, snapshot_scene);
        free(g);
        return rc;
    }

    /* R14 (audit CW-10): signal() implies SA_RESTART — a SIGTERM/SIGINT arriving
     * during the (up to 60s) idle poll restarted it, so shutdown lagged arbitrarily.
     * Install WITHOUT SA_RESTART: poll returns EINTR and the loop observes the flag. */
    {
        struct sigaction sa_term;
        memset(&sa_term, 0, sizeof(sa_term));
        sa_term.sa_handler = on_sig;
        sigaction(SIGINT, &sa_term, NULL);
        sigaction(SIGTERM, &sa_term, NULL);
    }
    signal(SIGPIPE, SIG_IGN);
    signal(SIGCHLD, SIG_IGN);

    void *fb_m = NULL, *ctrl_m = NULL;
    g->fb_fd = create_shm_arena("entropic-wl-fb", "/dev/shm/.entropic_wl_fb", g->fb_bytes, &fb_m);
    g->ctrl_fd = create_shm_arena("entropic-wl-ctrl", "/dev/shm/.entropic_ctrl_arena", CTRL_TOTAL_BYTES, &ctrl_m);
    if (g->fb_fd < 0 || g->ctrl_fd < 0 || !fb_m || !ctrl_m) {
        wlog("FATAL: failed allocating shm arenas (errno=%d)", errno);
        free(g);
        return 1;
    }
    g->fb_px = (uint32_t *)fb_m;
    g->ctrl_map = (uint8_t *)ctrl_m;

    CtrlHeader *hdr = (CtrlHeader *)g->ctrl_map;
    hdr->magic = CTRL_MAGIC;
    hdr->version = CTRL_VERSION;
    hdr->width = g->fb_w;
    hdr->height = g->fb_h;
    hdr->stride = g->fb_stride;
    hdr->format = FMT_BGRX8888;
    hdr->pixel_offset = 0u;
    hdr->map_bytes = (uint32_t)g->fb_bytes;
    hdr->host_refresh_hz = (uint32_t)g->refresh_hz;
    hdr->transport_mode = g->dmabuf_enabled ? MODE_DMABUF_GPU : MODE_SHM_DIRECT;
    load_default_cursor_sprite(g, false);
    write_state_hdr_snapshot(g);

    g->hwc_listen_fd = bind_unix_listener(g->hwc_sock_path);
    g->wl_listen_fd  = bind_unix_listener(g->wl_sock_path);
    if (g->hwc_listen_fd < 0 || g->wl_listen_fd < 0) {
        wlog("FATAL: socket bind failed (hwc=%d wl=%d errno=%d)", g->hwc_listen_fd, g->wl_listen_fd, errno);
        free(g);
        return 1;
    }

    populate_launcher_apps(g);
    datum_init_default_dock(g);
    push_notification(g, "Entropic Datum ready", "Wayland session active", false);
    g->unread_notifs = 0; /* Keep initial spine clean until new events arrive */
    g->dbus_fd = -1;
    dbus_connect(g);
    mark_dirty_full(g);
    wlog("READY %ux%u@%dHz density=%.2f tv=%d theme=%s mode=%s apps=%d hwc=%s wl=%s dbus=%d",
         g->fb_w, g->fb_h, g->refresh_hz, g->ui_density, g->is_tv ? 1 : 0,
         g->is_paper ? "paper" : "graphite",
         g->dmabuf_enabled ? "WAYLAND_DMABUF" : "WAYLAND_SHM",
         g->app_count, g->hwc_sock_path, g->wl_sock_path, g->dbus_fd >= 0 ? 1 : 0);

    while (g_running) {
        datum_tick_timers(g);
        spool_scan(g);
        present_frame_if_ready(g, false);
        if (g->dbus_fd < 0 && time(NULL) - g->dbus_retry >= 15) {
            g->dbus_retry = time(NULL);
            dbus_connect(g);
        }

        struct pollfd pfds[4 + WL_MAX_CLIENTS];
        int pmap[WL_MAX_CLIENTS];
        int nfds = 0;

        int hwc_acc_idx = nfds;
        pfds[nfds].fd = g->hwc_listen_fd; pfds[nfds].events = POLLIN; pfds[nfds].revents = 0; nfds++;

        int wl_acc_idx = nfds;
        pfds[nfds].fd = g->wl_listen_fd;  pfds[nfds].events = POLLIN; pfds[nfds].revents = 0; nfds++;

        int hwc_cli_idx = -1;
        const unsigned hwc_cli_gen = g->hwc_gen; /* R6-15: token beats fd-number comparison (reuse) */
        if (g->hwc_fd >= 0) {
            hwc_cli_idx = nfds;
            pfds[nfds].fd = g->hwc_fd; pfds[nfds].events = POLLIN; pfds[nfds].revents = 0; nfds++;
        }

        int dbus_idx = -1;
        if (g->dbus_fd >= 0) {
            dbus_idx = nfds;
            pfds[nfds].fd = g->dbus_fd; pfds[nfds].events = POLLIN; pfds[nfds].revents = 0; nfds++;
        }

        int wl_start = nfds;
        for (int i = 0; i < WL_MAX_CLIENTS; i++) {
            if (g->clients[i].active && g->clients[i].fd >= 0) {
                pmap[nfds - wl_start] = i;
                pfds[nfds].fd = g->clients[i].fd;
                pfds[nfds].events = POLLIN | (g->clients[i].tx_len > 0 ? POLLOUT : 0);
                pfds[nfds].revents = 0;
                nfds++;
            }
        }

        int timeout_ms = compute_idle_poll_timeout_ms(g);
        int pr = poll(pfds, (nfds_t)nfds, timeout_ms);
        if (pr <= 0) continue;

        if (dbus_idx >= 0 && (pfds[dbus_idx].revents & (POLLIN | POLLHUP | POLLERR))) {
            dbus_pump(g);
        }

        /* Accept Android libentropic_hwc.so display connection */
        if (pfds[hwc_acc_idx].revents & POLLIN) {
            /* D3: accepted sockets must be FD_CLOEXEC so spawned apps can't inherit them */
            int nfd = accept4(g->hwc_listen_fd, NULL, NULL, SOCK_CLOEXEC | SOCK_NONBLOCK);
            if (nfd >= 0) {
                if (g->hwc_fd >= 0) close(g->hwc_fd);
                g->hwc_fd = nfd;
                g->hwc_gen++; /* R6-15: invalidate revents snapshotted for the OLD connection */
                g->hwc_rx_len = 0;
                g->ack_seq = g->frame_seq;
                g->cursor_sent_seq = 0u; /* R14 (CW-12): new host connection has no shape yet */

                PresentPacket hello;
                memset(&hello, 0, sizeof(hello));
                hello.type = PKT_HELLO_FDS;
                hello.width = g->fb_w;
                hello.height = g->fb_h;
                hello.stride = g->fb_stride;
                hello.format = FMT_BGRX8888;
                int fds[2] = { g->fb_fd, g->ctrl_fd };
                if (send_hwc_packet(g->hwc_fd, &hello, fds, 2) == 0) {
                    wlog("HWC_CONNECTED fd=%d -> sent HELLO_FDS (%ux%u + cursor_sc)", nfd, g->fb_w, g->fb_h);
                    mark_dirty_full(g);
                    present_frame_if_ready(g, true);
                } else if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
                    /* R15 (audit F-30): a failed HELLO_FDS left the freshly accepted
                     * connection open with possibly N of the 96 bytes on the wire —
                     * the host's first frame commit then spliced onto the orphaned
                     * tail and desynced the exact-96-byte framing permanently. Drop
                     * the connection now; the host retries on its reconnect timer. */
                    wlog("HWC HELLO_FDS send failed (errno=%d); dropping connection", errno);
                    close(g->hwc_fd);
                    g->hwc_fd = -1;
                    g->hwc_rx_len = 0;
                }
            }
        }

        /* Accept new Wayland client */
        if (pfds[wl_acc_idx].revents & POLLIN) {
            /* D3: accepted sockets must be FD_CLOEXEC so spawned apps can't inherit them */
            int cfd = accept4(g->wl_listen_fd, NULL, NULL, SOCK_CLOEXEC | SOCK_NONBLOCK);
            if (cfd >= 0) {
                int slot = -1;
                for (int i = 0; i < WL_MAX_CLIENTS; i++) if (!g->clients[i].active) { slot = i; break; }
                if (slot >= 0) {
                    memset(&g->clients[slot], 0, sizeof(g->clients[slot]));
                    g->clients[slot].active = true;
                    g->clients[slot].fd = cfd;
                    g->clients[slot].cursor_surf_idx = -1;
                    wl_add_obj(&g->clients[slot], 1u, OBJ_DISPLAY, 0);
                } else {
                    close(cfd);
                }
            }
        }

        /* Read 24-byte InputMsg stream from Android libentropic_hwc.so (stream-safe ring) */
        /* A3/R6-15: only act on revents that belong to the CURRENT connection. The fd
         * NUMBER is not enough (accept4 typically reuses the just-closed number), so the
         * generation token captured at poll-build must also match — stale HUP/POLLIN from
         * the old connection must never close or recv on the freshly accepted one. */
        if (hwc_cli_idx >= 0 && pfds[hwc_cli_idx].revents && pfds[hwc_cli_idx].fd == g->hwc_fd && hwc_cli_gen == g->hwc_gen) {
            if ((pfds[hwc_cli_idx].revents & (POLLHUP | POLLERR)) && !(pfds[hwc_cli_idx].revents & POLLIN)) {
                close(g->hwc_fd);
                g->hwc_fd = -1;
                g->hwc_rx_len = 0;
            } else if (pfds[hwc_cli_idx].revents & POLLIN) {
                ssize_t n = recv(g->hwc_fd, g->hwc_rx + g->hwc_rx_len, sizeof(g->hwc_rx) - g->hwc_rx_len, MSG_DONTWAIT);
                if (n <= 0) {
                    if (n == 0 || (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR)) {
                        close(g->hwc_fd);
                        g->hwc_fd = -1;
                        g->hwc_rx_len = 0;
                    }
                } else {
                    g->hwc_rx_len += (size_t)n;
                    size_t off = 0;
                    while (off + sizeof(InputMsg) <= g->hwc_rx_len) {
                        InputMsg im;
                        memcpy(&im, g->hwc_rx + off, sizeof(InputMsg));
                        handle_hwc_input(g, &im);
                        off += sizeof(InputMsg);
                    }
                    if (off > 0) {
                        size_t rem = g->hwc_rx_len - off;
                        if (rem > 0) memmove(g->hwc_rx, g->hwc_rx + off, rem);
                        g->hwc_rx_len = rem;
                    }
                }
            }
        }

        /* Process Wayland clients RX / TX */
        for (int p = wl_start; p < nfds; p++) {
            if (!pfds[p].revents) continue;
            int ci = pmap[p - wl_start];
            WlClient *c = &g->clients[ci];
            if (!c->active) continue;
            if (pfds[p].revents & POLLOUT) {
                wl_flush_tx(g, ci);
                if (!c->active) continue;
            }
            if ((pfds[p].revents & (POLLHUP | POLLERR)) && !(pfds[p].revents & POLLIN)) {
                wl_close_client(g, ci);
                continue;
            }
            if (pfds[p].revents & POLLIN) {
                struct iovec iov = { c->rx + c->rx_len, WL_RX_CAP - c->rx_len };
                char cbuf[CMSG_SPACE(sizeof(int) * 8)];
                struct msghdr msg;
                memset(&msg, 0, sizeof(msg));
                msg.msg_iov = &iov;
                msg.msg_iovlen = 1;
                msg.msg_control = cbuf;
                msg.msg_controllen = sizeof(cbuf);
                ssize_t n = recvmsg(c->fd, &msg, MSG_CMSG_CLOEXEC | MSG_DONTWAIT);
                if (n <= 0) {
                    if (n == 0 || (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR)) wl_close_client(g, ci);
                } else if (msg.msg_flags & MSG_CTRUNC) {
                    /* R14 (audit CW-6): the ancillary buffer holds 8 fds; a client
                     * sending more got the surplus silently closed by the kernel and
                     * the survivors then paired with the WRONG subsequent requests
                     * (stale fd popped for a later create_pool etc.). The message
                     * framing is untrustworthy from here — close the connection
                     * (fails closed; the kernel already closed the truncated fds). */
                    /* R15 (audit F-33): the kernel still COPIES as many fds as fit
                     * (<= 8) into cbuf and closes only the surplus — those delivered
                     * fds were never queued into rx_fds, and wl_close_client drains
                     * only the rx ring, so they leaked (8 per cycle; ~120 malicious
                     * connect+9-fd cycles wedge the whole compositor at the fd
                     * limit). Close every delivered fd before dropping the client. */
                    for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm; cm = CMSG_NXTHDR(&msg, cm)) {
                        if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
                            int nfd = (int)((cm->cmsg_len - CMSG_LEN(0)) / sizeof(int));
                            const int *cfds = (const int *)CMSG_DATA(cm);
                            for (int fi = 0; fi < nfd; fi++) close(cfds[fi]);
                        }
                    }
                    wl_close_client(g, ci);
                } else {
                    c->rx_len += (size_t)n;
                    for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm; cm = CMSG_NXTHDR(&msg, cm)) {
                        if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
                            int nfd = (int)((cm->cmsg_len - CMSG_LEN(0)) / sizeof(int));
                            const int *fds = (const int *)CMSG_DATA(cm);
                            for (int fi = 0; fi < nfd; fi++) {
                                int nxt = (c->rx_fd_tail + 1) % WL_MAX_FDS_Q;
                                if (nxt != c->rx_fd_head) {
                                    c->rx_fds[c->rx_fd_tail] = fds[fi];
                                    c->rx_fd_tail = nxt;
                                } else close(fds[fi]);
                            }
                        }
                    }
                    wl_process_rx(g, ci);
                }
            }
        }
    }

    for (int i = 0; i < WL_MAX_CLIENTS; i++) wl_close_client(g, i);
    if (g->dbus_fd >= 0) close(g->dbus_fd);
    if (g->hwc_fd >= 0) close(g->hwc_fd);
    if (g->hwc_listen_fd >= 0) close(g->hwc_listen_fd);
    if (g->wl_listen_fd >= 0) close(g->wl_listen_fd);
    unlink(g->hwc_sock_path);
    unlink(g->wl_sock_path);
    if (g->fb_px) munmap(g->fb_px, g->fb_bytes);
    if (g->ctrl_map) munmap(g->ctrl_map, CTRL_TOTAL_BYTES);
    if (g->fb_fd >= 0) close(g->fb_fd);
    if (g->ctrl_fd >= 0) close(g->ctrl_fd);
    free(g);
    return 0;
}
