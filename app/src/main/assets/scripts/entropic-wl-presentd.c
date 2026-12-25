#define _GNU_SOURCE
/*
 * EntropicLinux Native Wayland Compositor, Stacking Desktop Shell & HWC Presenter (entropic-wl-presentd)
 * ------------------------------------------------------------------------------------------------------
 * Zero-dependency pure C11 Wayland compositor compiled on-device (glibc & musl):
 *   gcc -O2 -Wall -Wextra -o /usr/local/bin/entropic-wl-presentd entropic-wl-presentd.c -lm -lpthread
 *
 * Dissolves the frozen prebuilt libentropic_wl.so by speaking native Wayland (wayland-0) to Linux apps
 * and presenting directly to Android's proven libentropic_hwc.so over /tmp/entropic/entropic-display.sock:
 *   - Dual-plane ASurfaceControl: triple-buffered AHardwareBuffer desktop + 60/120/144Hz DPU cursor_sc
 *   - Zero-CPU-copy PKT_DMABUF_COMMIT fast-path to Host Vulkan when a fullscreen DMA-BUF surface is active
 *   - 8-tile NEON partial delta damage (PKT_FRAME_COMMIT) + IN_FRAME_ACK VSync pacing (0% idle CPU)
 *   - Proper wl_pointer::set_cursor (opcode 0) -> BGRA-to-RGBA swizzle -> hardware DPU cursor_sc
 *   - Guaranteed crisp 24x24 fallback hardware pointer (never disappears)
 *   - Complete stacking WM: xdg_wm_base v3, xdg_positioner, xdg_popup, zxdg_decoration_manager_v1 (SSD),
 *     wl_subcompositor/wl_subsurface (Qt6/Kdenlive OpenGL monitors), zwlr_layer_shell_v1, wl_data_device_manager
 *   - Built-in 32px Top Panel (dynamic .desktop Applications Launcher, Window Taskbar, Transport Badge, Clock)
 *     + clean desktop wallpaper + right-click desktop menu (NEVER auto-launches a fullscreen Terminal!)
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
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static sigjmp_buf g_shm_jmp;
static volatile sig_atomic_t g_shm_guard_active = 0;

static void on_sigbus(int sig) {
    (void)sig;
    if (g_shm_guard_active) {
        g_shm_guard_active = 0;
        siglongjmp(g_shm_jmp, 1);
    }
    _exit(135);
}

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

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
#define MAX_IN_FLIGHT       3u
#define ACK_WATCHDOG_NS     25000000ull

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

/* Desktop shell UI metrics */
#define PANEL_H             32
#define TITLEBAR_H          28
#define BORDER_W            1
#define MENU_W              248
#define MENU_ITEM_H         28
#define CTX_MENU_W          196
#define MAX_LAUNCHER_APPS   32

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

/* Compact crisp 5x7 ASCII bitmap font (32..126) rendered at 1x or 2x for panel/titlebars/menus */
static const uint8_t k_font5x7[95][5] = {
    {0x00,0x00,0x00,0x00,0x00},{0x00,0x00,0x5F,0x00,0x00},{0x00,0x07,0x00,0x07,0x00},{0x14,0x7F,0x14,0x7F,0x14},
    {0x24,0x2A,0x7F,0x2A,0x12},{0x23,0x13,0x08,0x64,0x62},{0x36,0x49,0x55,0x22,0x50},{0x00,0x05,0x03,0x00,0x00},
    {0x00,0x1C,0x22,0x41,0x00},{0x00,0x41,0x22,0x1C,0x00},{0x14,0x08,0x3E,0x08,0x14},{0x08,0x08,0x3E,0x08,0x08},
    {0x00,0x50,0x30,0x00,0x00},{0x08,0x08,0x08,0x08,0x08},{0x00,0x60,0x60,0x00,0x00},{0x20,0x10,0x08,0x04,0x02},
    {0x3E,0x51,0x49,0x45,0x3E},{0x00,0x42,0x7F,0x40,0x00},{0x42,0x61,0x51,0x49,0x46},{0x21,0x41,0x45,0x4B,0x31},
    {0x18,0x14,0x12,0x7F,0x10},{0x27,0x45,0x45,0x45,0x39},{0x3C,0x4A,0x49,0x49,0x30},{0x01,0x71,0x09,0x05,0x03},
    {0x36,0x49,0x49,0x49,0x36},{0x06,0x49,0x49,0x29,0x1E},{0x00,0x36,0x36,0x00,0x00},{0x00,0x56,0x36,0x00,0x00},
    {0x08,0x14,0x22,0x41,0x00},{0x14,0x14,0x14,0x14,0x14},{0x00,0x41,0x22,0x14,0x08},{0x02,0x01,0x51,0x09,0x06},
    {0x32,0x49,0x79,0x41,0x3E},{0x7E,0x11,0x11,0x11,0x7E},{0x7F,0x49,0x49,0x49,0x36},{0x3E,0x41,0x41,0x41,0x22},
    {0x7F,0x41,0x41,0x22,0x1C},{0x7F,0x49,0x49,0x49,0x41},{0x7F,0x09,0x09,0x09,0x01},{0x3E,0x41,0x49,0x49,0x7A},
    {0x7F,0x08,0x08,0x08,0x7F},{0x00,0x41,0x7F,0x41,0x00},{0x20,0x40,0x41,0x3F,0x01},{0x7F,0x08,0x14,0x22,0x41},
    {0x7F,0x40,0x40,0x40,0x40},{0x7F,0x02,0x0C,0x02,0x7F},{0x7F,0x04,0x08,0x10,0x7F},{0x3E,0x41,0x41,0x41,0x3E},
    {0x7F,0x09,0x09,0x09,0x06},{0x3E,0x41,0x51,0x21,0x5E},{0x7F,0x09,0x19,0x29,0x46},{0x46,0x49,0x49,0x49,0x31},
    {0x01,0x01,0x7F,0x01,0x01},{0x3F,0x40,0x40,0x40,0x3F},{0x1F,0x20,0x40,0x20,0x1F},{0x3F,0x40,0x38,0x40,0x3F},
    {0x63,0x14,0x08,0x14,0x63},{0x07,0x08,0x70,0x08,0x07},{0x61,0x51,0x49,0x45,0x43},{0x00,0x7F,0x41,0x41,0x00},
    {0x02,0x04,0x08,0x10,0x20},{0x00,0x41,0x41,0x7F,0x00},{0x04,0x02,0x01,0x02,0x04},{0x40,0x40,0x40,0x40,0x40},
    {0x00,0x01,0x02,0x04,0x00},{0x20,0x54,0x54,0x54,0x78},{0x7F,0x48,0x44,0x44,0x38},{0x38,0x44,0x44,0x44,0x20},
    {0x38,0x44,0x44,0x48,0x7F},{0x38,0x54,0x54,0x54,0x18},{0x08,0x7E,0x09,0x01,0x02},{0x0C,0x52,0x52,0x52,0x3E},
    {0x7F,0x08,0x04,0x04,0x78},{0x00,0x44,0x7D,0x40,0x00},{0x20,0x40,0x44,0x3D,0x00},{0x7F,0x10,0x28,0x44,0x00},
    {0x00,0x41,0x7F,0x40,0x00},{0x7C,0x04,0x18,0x04,0x78},{0x7C,0x08,0x04,0x04,0x78},{0x38,0x44,0x44,0x44,0x38},
    {0x7C,0x14,0x14,0x14,0x08},{0x08,0x14,0x14,0x18,0x7C},{0x7C,0x08,0x04,0x04,0x08},{0x48,0x54,0x54,0x54,0x20},
    {0x04,0x3F,0x44,0x40,0x20},{0x3C,0x40,0x40,0x20,0x7C},{0x1C,0x20,0x40,0x20,0x1C},{0x3C,0x40,0x30,0x40,0x3C},
    {0x44,0x28,0x10,0x28,0x44},{0x0C,0x50,0x50,0x50,0x3C},{0x44,0x64,0x54,0x4C,0x44},{0x00,0x08,0x36,0x41,0x00},
    {0x00,0x00,0x7F,0x00,0x00},{0x00,0x41,0x36,0x08,0x00},{0x08,0x04,0x08,0x10,0x08}
};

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
    bool     obj_alive;
    int      buf_refs;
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
    bool     invalid;
    uint32_t obj_id;
    int      fd;
    int32_t  offset;
    int32_t  stride;
    uint32_t plane_count;
    uint64_t modifier;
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
    char name[48];
    char exec_cmd[192];
    char category[24];
} LauncherApp;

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

    /* Built-in Desktop Shell & Launcher Menu state */
    bool        app_menu_open;
    int         app_menu_hover;
    bool        ctx_menu_open;
    int32_t     ctx_menu_x;
    int32_t     ctx_menu_y;
    int         ctx_menu_hover;
    LauncherApp apps[MAX_LAUNCHER_APPS];
    int         app_count;
    int         last_clock_min;

    /* Cursor sprite tracking */
    bool      cursor_is_default;
    uint32_t  cursor_seq;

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

static inline uint32_t pack_bgrx(uint8_t r, uint8_t g, uint8_t b) {
    return 0xFF000000u | ((uint32_t)r << 16) | ((uint32_t)g << 8) | (uint32_t)b;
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
    ssize_t n = sendmsg(hwc_fd, &msg, MSG_NOSIGNAL);
    return (n == (ssize_t)sizeof(*pkt)) ? 0 : -1;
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
/* Crisp 20x20 white arrow with black outline (R,G,B,A premultiplied for libentropic_hwc.so) */
static void load_default_cursor_sprite(Comp *g, bool notify_hwc) {
    if (!g->ctrl_map) return;
    if (g->cursor_is_default && !notify_hwc) return;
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
    uint8_t *dst = g->ctrl_map + CURSOR_OFFSET;
    memset(dst, 0, 20u * 20u * 4u);
    for (int y = 0; y < 20; y++) {
        for (int x = 0; x < 20; x++) {
            uint8_t *p = dst + ((size_t)y * 20u + (size_t)x) * 4u;
            char ch = k_arrow[y][x];
            if (ch == 'X') {
                p[0] = 10; p[1] = 14; p[2] = 20; p[3] = 255;
            } else if (ch == 'O') {
                p[0] = 250; p[1] = 252; p[2] = 255; p[3] = 255;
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
    if (notify_hwc && g->hwc_fd >= 0) {
        PresentPacket pkt;
        memset(&pkt, 0, sizeof(pkt));
        pkt.type = PKT_CURSOR_SHAPE;
        pkt.seq = hdr->cursor_seq;
        send_hwc_packet(g->hwc_fd, &pkt, NULL, 0);
    }
}

static __attribute__((noinline)) bool copy_cursor_pixels_guarded(
    uint8_t *dst, const uint8_t *src, uint32_t cw, uint32_t ch, uint32_t stride, uint32_t format, bool *out_any_visible
) {
    volatile bool any_vis = false;
    if (sigsetjmp(g_shm_jmp, 1) == 0) {
        g_shm_guard_active = 1;
        for (uint32_t y = 0; y < ch; y++) {
            const uint8_t *sr = src + (size_t)y * (size_t)stride;
            uint8_t *dr = dst + (size_t)y * cw * 4u;
            for (uint32_t x = 0; x < cw; x++) {
                uint8_t sb = sr[x * 4u + 0];
                uint8_t sg = sr[x * 4u + 1];
                uint8_t sr_c = sr[x * 4u + 2];
                uint8_t sa = (format == WL_SHM_XRGB8888) ? 255u : sr[x * 4u + 3];
                dr[x * 4u + 0] = sr_c; /* BGRA -> RGBA for cursor_sc */
                dr[x * 4u + 1] = sg;
                dr[x * 4u + 2] = sb;
                dr[x * 4u + 3] = sa;
                if (sa > 20u) any_vis = true;
            }
        }
        g_shm_guard_active = 0;
        *out_any_visible = any_vis;
        return true;
    }
    g_shm_guard_active = 0;
    *out_any_visible = false;
    return false;
}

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
    size_t need = (size_t)b->offset + (size_t)b->stride * (size_t)b->height;
    if (need > pool->size) {
        load_default_cursor_sprite(g, true);
        return;
    }
    uint32_t cw = (uint32_t)((b->width > (int32_t)CURSOR_MAX_DIM) ? (int32_t)CURSOR_MAX_DIM : b->width);
    uint32_t ch = (uint32_t)((b->height > (int32_t)CURSOR_MAX_DIM) ? (int32_t)CURSOR_MAX_DIM : b->height);
    const uint8_t *src = (const uint8_t *)pool->base + b->offset;
    uint8_t *dst = g->ctrl_map + CURSOR_OFFSET;
    bool any_visible_px = false;

    if (!copy_cursor_pixels_guarded(dst, src, cw, ch, (uint32_t)b->stride, b->format, &any_visible_px) ||
        !any_visible_px) {
        load_default_cursor_sprite(g, true);
        return;
    }
    if (xhot < 0) xhot = 0;
    if (yhot < 0) yhot = 0;
    if ((uint32_t)xhot >= cw) xhot = (int32_t)(cw - 1u);
    if ((uint32_t)yhot >= ch) yhot = (int32_t)(ch - 1u);

    CtrlHeader *hdr = (CtrlHeader *)g->ctrl_map;
    hdr->cursor_w = cw;
    hdr->cursor_h = ch;
    hdr->cursor_xhot = (uint32_t)xhot;
    hdr->cursor_yhot = (uint32_t)yhot;
    hdr->cursor_visible = 1u;
    hdr->cursor_seq = ++g->cursor_seq;
    g->cursor_is_default = false;

    if (g->hwc_fd >= 0) {
        PresentPacket pkt;
        memset(&pkt, 0, sizeof(pkt));
        pkt.type = PKT_CURSOR_SHAPE;
        pkt.seq = hdr->cursor_seq;
        send_hwc_packet(g->hwc_fd, &pkt, NULL, 0);
    }
}

/* ==================== APPLICATION LAUNCHER (.desktop PARSER) ==================== */
static void add_launcher_app(Comp *g, const char *name, const char *exec_cmd, const char *cat) {
    if (g->app_count >= MAX_LAUNCHER_APPS || !name[0] || !exec_cmd[0]) return;
    for (int i = 0; i < g->app_count; i++) {
        if (strcasecmp(g->apps[i].name, name) == 0) return;
    }
    LauncherApp *a = &g->apps[g->app_count++];
    snprintf(a->name, sizeof(a->name), "%s", name);
    snprintf(a->exec_cmd, sizeof(a->exec_cmd), "%s", exec_cmd);
    snprintf(a->category, sizeof(a->category), "%s", cat);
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
        bool in_entry = false, no_display = false, is_app = false, is_term = false;
        char name[64] = {0}, exec_raw[256] = {0}, cat[32] = "App";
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
            else if (strncmp(line, "Name=", 5) == 0 && !name[0]) snprintf(name, sizeof(name), "%.*s", (int)(sizeof(name) - 1u), line + 5);
            else if (strncmp(line, "Exec=", 5) == 0 && !exec_raw[0]) snprintf(exec_raw, sizeof(exec_raw), "%.*s", (int)(sizeof(exec_raw) - 1u), line + 5);
            else if (strncmp(line, "Categories=", 11) == 0) {
                if (strstr(line, "AudioVideo") || strstr(line, "Video")) snprintf(cat, sizeof(cat), "Video");
                else if (strstr(line, "Graphics")) snprintf(cat, sizeof(cat), "Graphics");
                else if (strstr(line, "Network") || strstr(line, "WebBrowser")) snprintf(cat, sizeof(cat), "Web");
                else if (strstr(line, "Development")) snprintf(cat, sizeof(cat), "Dev");
                else if (strstr(line, "System") || strstr(line, "Terminal")) snprintf(cat, sizeof(cat), "System");
            }
        }
        fclose(f);
        if (is_app && !no_display && !is_term && name[0] && exec_raw[0]) {
            char clean[192];
            strip_desktop_exec_codes(exec_raw, clean, sizeof(clean));
            /* Check first binary token exists */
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
                add_launcher_app(g, name, clean, cat);
            }
        }
    }
    closedir(d);
}

static void populate_launcher_apps(Comp *g) {
    g->app_count = 0;
    /* Priority pinned items first (only if installed!) */
    if (bin_exists("kdenlive"))       add_launcher_app(g, "Kdenlive Video Editor", "kdenlive", "Video");
    if (bin_exists("foot"))           add_launcher_app(g, "Terminal (Foot)", "foot", "System");
    else if (bin_exists("xfce4-terminal")) add_launcher_app(g, "Terminal", "xfce4-terminal", "System");
    else if (bin_exists("mate-terminal"))  add_launcher_app(g, "Terminal", "mate-terminal", "System");
    else if (bin_exists("qterminal"))      add_launcher_app(g, "Terminal", "qterminal", "System");
    else if (bin_exists("lxterminal"))     add_launcher_app(g, "Terminal", "lxterminal", "System");
    else if (bin_exists("xterm"))          add_launcher_app(g, "Terminal", "xterm", "System");

    if (bin_exists("thunar"))         add_launcher_app(g, "File Manager (Thunar)", "thunar", "Files");
    else if (bin_exists("caja"))      add_launcher_app(g, "File Manager (Caja)", "caja", "Files");
    else if (bin_exists("pcmanfm-qt"))add_launcher_app(g, "File Manager", "pcmanfm-qt", "Files");
    else if (bin_exists("pcmanfm"))   add_launcher_app(g, "File Manager", "pcmanfm", "Files");
    else if (bin_exists("dolphin"))   add_launcher_app(g, "File Manager (Dolphin)", "dolphin", "Files");

    if (bin_exists("firefox-esr"))    add_launcher_app(g, "Firefox Browser", "firefox-esr", "Web");
    else if (bin_exists("firefox"))   add_launcher_app(g, "Firefox Browser", "firefox", "Web");
    else if (bin_exists("chromium"))  add_launcher_app(g, "Chromium", "chromium --ozone-platform=wayland --no-sandbox", "Web");

    if (bin_exists("mousepad"))       add_launcher_app(g, "Mousepad Editor", "mousepad", "Edit");
    else if (bin_exists("pluma"))     add_launcher_app(g, "Pluma Editor", "pluma", "Edit");
    else if (bin_exists("kate"))      add_launcher_app(g, "Kate Editor", "kate", "Edit");

    if (bin_exists("gimp"))           add_launcher_app(g, "GIMP Image Editor", "gimp", "Graphics");
    if (bin_exists("blender"))        add_launcher_app(g, "Blender 3D", "blender", "Graphics");
    if (bin_exists("vlc"))            add_launcher_app(g, "VLC Media Player", "vlc", "Video");
    if (bin_exists("mpv"))            add_launcher_app(g, "MPV Player", "mpv --player-operation-mode=pseudo-gui", "Video");

    scan_desktop_dir(g, "/usr/share/applications");
    scan_desktop_dir(g, "/usr/local/share/applications");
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
    ssize_t n = send(c->fd, c->tx, c->tx_len, MSG_NOSIGNAL | MSG_DONTWAIT);
    if (n > 0) {
        size_t rem = c->tx_len - (size_t)n;
        if (rem > 0) memmove(c->tx, c->tx + n, rem);
        c->tx_len = rem;
    } else if (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
        wl_close_client(g, ci);
    }
}

static void wl_send_raw(Comp *g, int ci, const void *data, size_t len, int attach_fd) {
    WlClient *c = &g->clients[ci];
    if (!c->active || c->fd < 0 || len == 0) return;

    if (attach_fd >= 0) {
        /* Drain queued bytes completely first so ancillary FD stays aligned on exact message boundary */
        uint64_t drain_end = now_ns() + 20000000ull;
        while (c->active && c->tx_len > 0 && now_ns() < drain_end) {
            wl_flush_tx(g, ci);
            if (!c->active || c->tx_len == 0) break;
            struct pollfd pf = { c->fd, POLLOUT, 0 };
            if (poll(&pf, 1, 4) <= 0) break;
        }
        if (!c->active || c->tx_len > 0) return;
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
        for (int tries = 0; tries < 4; tries++) {
            ssize_t n = sendmsg(c->fd, &msg, MSG_NOSIGNAL | MSG_DONTWAIT);
            if (n >= 0) break;
            if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) break;
            struct pollfd pf = { c->fd, POLLOUT, 0 };
            (void)poll(&pf, 1, 5);
        }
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

static WlObj *wl_find_obj(WlClient *c, uint32_t id) {
    for (int i = 0; i < WL_MAX_OBJECTS; i++) {
        if (c->objs[i].kind != OBJ_NONE && c->objs[i].id == id) return &c->objs[i];
    }
    return NULL;
}

static bool wl_add_obj(WlClient *c, uint32_t id, WlObjKind kind, int32_t aux) {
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
        if (ns->xdg_toplevel_id != 0 && ns->configured) {
            wl_configure_toplevel(g, new_ci, new_si, ns->w, ns->h);
        }
    }
    mark_dirty_full(g);
}

/* ==================== 2D PRIMITIVES & NEON COMPOSITING ==================== */
static void fill_rect(Comp *g, int32_t x, int32_t y, int32_t w, int32_t h, uint32_t bgrx) {
    if (!g->fb_px || w <= 0 || h <= 0) return;
    int32_t x0 = (x < 0) ? 0 : x;
    int32_t y0 = (y < 0) ? 0 : y;
    int32_t x1 = (x + w > (int32_t)g->fb_w) ? (int32_t)g->fb_w : (x + w);
    int32_t y1 = (y + h > (int32_t)g->fb_h) ? (int32_t)g->fb_h : (y + h);
    if (x1 <= x0 || y1 <= y0) return;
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

static void draw_rect_outline(Comp *g, int32_t x, int32_t y, int32_t w, int32_t h, uint32_t col) {
    fill_rect(g, x, y, w, 1, col);
    fill_rect(g, x, y + h - 1, w, 1, col);
    fill_rect(g, x, y, 1, h, col);
    fill_rect(g, x + w - 1, y, 1, h, col);
}

static void draw_text_5x7(Comp *g, int32_t x, int32_t y, const char *txt, uint32_t col, int scale, int max_px) {
    if (!g->fb_px || !txt) return;
    int32_t cx = x;
    int step = 6 * scale;
    for (size_t i = 0; txt[i]; i++) {
        if (max_px > 0 && (cx - x) + 5 * scale > max_px) break;
        unsigned char ch = (unsigned char)txt[i];
        if (ch < 32 || ch > 126) ch = '?';
        const uint8_t *glyph = k_font5x7[ch - 32];
        for (int col_i = 0; col_i < 5; col_i++) {
            uint8_t bits = glyph[col_i];
            if (!bits) continue;
            for (int row_i = 0; row_i < 7; row_i++) {
                if (bits & (1u << row_i)) {
                    fill_rect(g, cx + col_i * scale, y + row_i * scale, scale, scale, col);
                }
            }
        }
        cx += step;
    }
}

static void draw_wallpaper(Comp *g) {
    if (!g->fb_px) return;
    /* Matte obsidian-slate gradient (#0B121D -> #111D2E) */
    for (uint32_t y = PANEL_H; y < g->fb_h; y++) {
        uint32_t t = ((y - PANEL_H) * 255u) / (g->fb_h > PANEL_H ? (g->fb_h - PANEL_H) : 1u);
        uint8_t r = (uint8_t)(11u + (t * 6u) / 255u);
        uint8_t gr = (uint8_t)(18u + (t * 11u) / 255u);
        uint8_t b = (uint8_t)(29u + (t * 17u) / 255u);
        uint32_t c = pack_bgrx(r, gr, b);
        uint32_t *row = g->fb_px + (size_t)y * g->fb_w;
        uint32_t x = 0;
#if defined(__aarch64__)
        uint32x4_t v = vdupq_n_u32(c);
        for (; x + 4u <= g->fb_w; x += 4u) vst1q_u32(row + x, v);
#endif
        for (; x < g->fb_w; x++) row[x] = c;
    }
    /* Subtle bottom-right watermark */
    const char *wm = g->dmabuf_enabled ? "ENTROPIC WAYLAND // DMA-BUF + HWC" : "ENTROPIC WAYLAND // SHM + HWC";
    int32_t wmw = (int32_t)strlen(wm) * 6;
    draw_text_5x7(g, (int32_t)g->fb_w - wmw - 16, (int32_t)g->fb_h - 18, wm, pack_bgrx(42, 62, 86), 1, 0);
}

static __attribute__((noinline)) void blit_bgra_surface(
    Comp *g, const uint8_t *src, uint32_t src_stride, int32_t sw, int32_t sh,
    int32_t dx, int32_t dy, bool alpha_blend
) {
    if (!g->fb_px || !src || sw <= 0 || sh <= 0) return;
    int32_t x0 = dx, y0 = dy, sx0 = 0, sy0 = 0, bw = sw, bh = sh;
    if (x0 < 0) { sx0 = -x0; bw += x0; x0 = 0; }
    if (y0 < 0) { sy0 = -y0; bh += y0; y0 = 0; }
    if (x0 + bw > (int32_t)g->fb_w) bw = (int32_t)g->fb_w - x0;
    if (y0 + bh > (int32_t)g->fb_h) bh = (int32_t)g->fb_h - y0;
    if (bw <= 0 || bh <= 0) return;

    if (!alpha_blend) {
        size_t row_bytes = (size_t)bw * 4u;
        for (int32_t y = 0; y < bh; y++) {
            const uint8_t *s = src + (size_t)(sy0 + y) * src_stride + (size_t)sx0 * 4u;
            uint8_t *d = (uint8_t *)(g->fb_px + (size_t)(y0 + y) * g->fb_w + x0);
            memcpy(d, s, row_bytes);
        }
    } else {
        /* Premultiplied BGRA SrcOver onto opaque BGRX fb */
        for (int32_t y = 0; y < bh; y++) {
            const uint8_t *s = src + (size_t)(sy0 + y) * src_stride + (size_t)sx0 * 4u;
            uint8_t *d = (uint8_t *)(g->fb_px + (size_t)(y0 + y) * g->fb_w + x0);
            for (int32_t x = 0; x < bw; x++) {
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

static __attribute__((noinline)) bool blit_bgra_surface_guarded(
    Comp *g, const uint8_t *src, uint32_t stride, int32_t w, int32_t h, int32_t dx, int32_t dy, bool alpha
) {
    if (sigsetjmp(g_shm_jmp, 1) == 0) {
        g_shm_guard_active = 1;
        blit_bgra_surface(g, src, stride, w, h, dx, dy, alpha);
        g_shm_guard_active = 0;
        return true;
    }
    g_shm_guard_active = 0;
    return false;
}

static void composite_surface_and_subsurfaces(Comp *g, int ci, int si, int32_t base_x, int32_t base_y, int depth) {
    if (depth > 4) return;
    WlClient *c = &g->clients[ci];
    WlSurface *s = &c->surfaces[si];
    if (!s->in_use || !s->mapped || s->committed_buf_idx < 0 || s->committed_buf_idx >= WL_MAX_BUFFERS) return;
    WlBuffer *b = &c->buffers[s->committed_buf_idx];
    if (!b->in_use || b->width <= 0 || b->height <= 0 || b->stride <= 0) return;

    const uint8_t *src = NULL;
    void *dma_map = NULL;
    size_t dma_len = 0;
    bool dma_synced = false;
    if (!b->is_dmabuf) {
        if (b->pool_idx < 0 || b->pool_idx >= WL_MAX_POOLS) return;
        WlShmPool *pool = &c->pools[b->pool_idx];
        if (!pool->in_use || !pool->base) return;
        size_t need = (size_t)b->offset + (size_t)b->stride * (size_t)b->height;
        if (need > pool->size) return;
        src = (const uint8_t *)pool->base + b->offset;
    } else {
        if (b->dmabuf_fd < 0) return;
        struct wl_dma_buf_sync sync_st = { WL_DMA_BUF_SYNC_START | WL_DMA_BUF_SYNC_READ };
        (void)ioctl(b->dmabuf_fd, WL_DMA_BUF_IOCTL_SYNC, &sync_st);
        dma_synced = true;
        dma_len = (size_t)b->offset + (size_t)b->stride * (size_t)b->height;
        struct stat dst;
        if (fstat(b->dmabuf_fd, &dst) == 0 && dst.st_size > 0 && (size_t)dst.st_size < dma_len) {
            static bool s_logged_short_dma = false;
            if (!s_logged_short_dma) {
                s_logged_short_dma = true;
                wlog("DMABUF_SHORT fd_size=%lld need=%zu", (long long)dst.st_size, dma_len);
            }
            struct wl_dma_buf_sync sync_end = { WL_DMA_BUF_SYNC_END | WL_DMA_BUF_SYNC_READ };
            (void)ioctl(b->dmabuf_fd, WL_DMA_BUF_IOCTL_SYNC, &sync_end);
            return;
        }
        dma_map = mmap(NULL, dma_len, PROT_READ, MAP_SHARED, b->dmabuf_fd, 0);
        if (dma_map == MAP_FAILED) {
            static bool s_logged_dma_err = false;
            if (!s_logged_dma_err) {
                s_logged_dma_err = true;
                wlog("DMABUF_MMAP_FAIL errno=%d len=%zu", errno, dma_len);
            }
            struct wl_dma_buf_sync sync_end = { WL_DMA_BUF_SYNC_END | WL_DMA_BUF_SYNC_READ };
            (void)ioctl(b->dmabuf_fd, WL_DMA_BUF_IOCTL_SYNC, &sync_end);
            return;
        }
        src = (const uint8_t *)dma_map + b->offset;
    }

    bool alpha = (b->format == WL_SHM_ARGB8888 || b->format == DRM_FORMAT_ARGB8888);
    /* Opaque top-level SSD windows don't need slow per-pixel SrcOver */
    if (s->xdg_toplevel_id != 0 && s->has_ssd && depth == 0) alpha = false;

    if (!blit_bgra_surface_guarded(g, src, (uint32_t)b->stride, b->width, b->height, base_x, base_y, alpha)) {
        wlog("SHM_SIGBUS client=%d surf=%u (backing buffer truncated/shrunk)", ci, s->obj_id);
    }

    if (dma_map && dma_map != MAP_FAILED) {
        munmap(dma_map, dma_len);
    }
    if (dma_synced) {
        struct wl_dma_buf_sync sync_end = { WL_DMA_BUF_SYNC_END | WL_DMA_BUF_SYNC_READ };
        (void)ioctl(b->dmabuf_fd, WL_DMA_BUF_IOCTL_SYNC, &sync_end);
    }

    /* Send wl_buffer::release exactly once after compositor finishes copying pixels */
    if (!s->buf_released) {
        s->buf_released = true;
        wl_send_msg(g, ci, b->obj_id, 0 /* release */, NULL, 0, -1);
    }

    /* Composite child wl_subsurfaces (Qt6/Kdenlive QQuickWidget / OpenGL monitors!) */
    for (int subi = 0; subi < WL_MAX_SURFACES; subi++) {
        WlSurface *sub = &c->surfaces[subi];
        if (sub->in_use && sub->subsurf_id != 0 && sub->parent_surf_idx == si && sub->mapped) {
            composite_surface_and_subsurfaces(g, ci, subi, base_x + sub->sub_x, base_y + sub->sub_y, depth + 1);
        }
    }
}

static void draw_ssd_frame(Comp *g, int ci, int si, const WlSurface *s) {
    bool active = (g->active_win_ci == ci && g->active_win_si == si);
    int32_t tx = s->x;
    int32_t ty = s->y - TITLEBAR_H;
    int32_t tw = s->w;
    if (tw < 120) tw = 120;

    uint32_t bar_bg = active ? pack_bgrx(22, 34, 52) : pack_bgrx(16, 23, 34);
    uint32_t border = active ? pack_bgrx(0, 196, 224) : pack_bgrx(38, 52, 72);
    fill_rect(g, tx - BORDER_W, ty - BORDER_W, tw + 2 * BORDER_W, TITLEBAR_H + BORDER_W, bar_bg);
    draw_rect_outline(g, tx - BORDER_W, ty - BORDER_W, tw + 2 * BORDER_W, s->h + TITLEBAR_H + 2 * BORDER_W, border);

    const char *title = s->title[0] ? s->title : (s->app_id[0] ? s->app_id : "Wayland Window");
    draw_text_5x7(g, tx + 10, ty + 10, title, active ? pack_bgrx(241, 245, 249) : pack_bgrx(148, 163, 184), 1, tw - 96);

    /* Buttons: _ (min), [] (max), X (close) on right of titlebar */
    int32_t bx_close = tx + tw - 26;
    int32_t bx_max   = tx + tw - 52;
    int32_t bx_min   = tx + tw - 78;
    int32_t by       = ty + 4;
    fill_rect(g, bx_min,   by, 22, 20, pack_bgrx(26, 38, 56));
    fill_rect(g, bx_max,   by, 22, 20, pack_bgrx(26, 38, 56));
    fill_rect(g, bx_close, by, 22, 20, pack_bgrx(90, 26, 36));
    draw_text_5x7(g, bx_min + 8,   by + 6, "_", pack_bgrx(203, 213, 225), 1, 0);
    draw_text_5x7(g, bx_max + 8,   by + 6, s->is_maximized ? "r" : "M", pack_bgrx(203, 213, 225), 1, 0);
    draw_text_5x7(g, bx_close + 8, by + 6, "X", pack_bgrx(254, 202, 202), 1, 0);
}

/* ==================== BUILT-IN TOP PANEL & LAUNCHER OVERLAYS ==================== */
typedef struct {
    int ci;
    int si;
    uint64_t z;
} WinRef;

static int collect_toplevels(Comp *g, WinRef *out, int cap, bool include_minimized) {
    int cnt = 0;
    for (int ci = 0; ci < WL_MAX_CLIENTS; ci++) {
        WlClient *c = &g->clients[ci];
        if (!c->active) continue;
        for (int si = 0; si < WL_MAX_SURFACES; si++) {
            WlSurface *s = &c->surfaces[si];
            if (!s->in_use || !s->mapped || s->xdg_toplevel_id == 0) continue;
            if (!include_minimized && s->is_minimized) continue;
            if (cnt < cap) {
                out[cnt].ci = ci;
                out[cnt].si = si;
                out[cnt].z = s->z_order;
                cnt++;
            }
        }
    }
    /* Insertion sort ascending by z_order */
    for (int i = 1; i < cnt; i++) {
        WinRef k = out[i];
        int j = i - 1;
        while (j >= 0 && out[j].z > k.z) { out[j + 1] = out[j]; j--; }
        out[j + 1] = k;
    }
    return cnt;
}

static void draw_top_panel(Comp *g) {
    fill_rect(g, 0, 0, (int32_t)g->fb_w, PANEL_H, pack_bgrx(15, 23, 35));
    fill_rect(g, 0, PANEL_H - 1, (int32_t)g->fb_w, 1, pack_bgrx(34, 49, 71));

    /* Left: Applications Button (x: 4..108) */
    uint32_t app_bg = g->app_menu_open ? pack_bgrx(0, 180, 210) : pack_bgrx(22, 34, 52);
    uint32_t app_fg = g->app_menu_open ? pack_bgrx(8, 14, 22)   : pack_bgrx(226, 232, 240);
    fill_rect(g, 4, 4, 104, PANEL_H - 8, app_bg);
    draw_rect_outline(g, 4, 4, 104, PANEL_H - 8, g->app_menu_open ? pack_bgrx(0, 229, 255) : pack_bgrx(42, 62, 88));
    draw_text_5x7(g, 16, 12, "Applications", app_fg, 1, 90);

    /* Center: Taskbar window tabs */
    WinRef wins[32];
    int nwin = collect_toplevels(g, wins, 32, true);
    int32_t tx = 116;
    int32_t right_reserved = 152;
    int32_t avail_w = (int32_t)g->fb_w - tx - right_reserved;
    int max_tabs = (nwin > 0 && avail_w > 80) ? nwin : 0;
    if (max_tabs > 6) max_tabs = 6;
    int32_t tab_w = (max_tabs > 0) ? (avail_w / max_tabs - 4) : 0;
    if (tab_w > 170) tab_w = 170;
    if (tab_w < 72) tab_w = 72;

    for (int i = 0; i < max_tabs; i++) {
        if (tx + tab_w > (int32_t)g->fb_w - right_reserved) break;
        WlSurface *s = &g->clients[wins[i].ci].surfaces[wins[i].si];
        bool is_act = (!s->is_minimized && g->active_win_ci == wins[i].ci && g->active_win_si == wins[i].si);
        uint32_t bg = is_act ? pack_bgrx(24, 44, 68) : pack_bgrx(18, 28, 42);
        fill_rect(g, tx, 4, tab_w, PANEL_H - 8, bg);
        if (is_act) fill_rect(g, tx, PANEL_H - 5, tab_w, 2, pack_bgrx(0, 229, 255));
        const char *lbl = s->title[0] ? s->title : (s->app_id[0] ? s->app_id : "Window");
        draw_text_5x7(g, tx + 8, 12, lbl, s->is_minimized ? pack_bgrx(110, 128, 150) : pack_bgrx(226, 232, 240), 1, tab_w - 14);
        tx += tab_w + 4;
    }

    /* Right: Transport pill + live Clock */
    const char *badge = g->dmabuf_enabled ? "WL-DMA" : "WL-SHM";
    int32_t bx = (int32_t)g->fb_w - 134;
    fill_rect(g, bx, 6, 54, PANEL_H - 12, pack_bgrx(14, 42, 56));
    draw_rect_outline(g, bx, 6, 54, PANEL_H - 12, pack_bgrx(0, 180, 210));
    draw_text_5x7(g, bx + 8, 12, badge, pack_bgrx(0, 229, 255), 1, 44);

    time_t now_t = time(NULL);
    struct tm tm_now;
    localtime_r(&now_t, &tm_now);
    g->last_clock_min = tm_now.tm_min;
    char clk[16];
    snprintf(clk, sizeof(clk), "%02d:%02d", tm_now.tm_hour, tm_now.tm_min);
    draw_text_5x7(g, (int32_t)g->fb_w - 64, 12, clk, pack_bgrx(226, 232, 240), 1, 56);
}

static void draw_app_menu(Comp *g) {
    if (!g->app_menu_open) return;
    int show = g->app_count;
    int max_fit = ((int)g->fb_h - PANEL_H - 24) / MENU_ITEM_H;
    if (show > max_fit) show = max_fit;
    if (show < 1) show = 1;
    int32_t mh = show * MENU_ITEM_H + 8;
    int32_t mx = 4, my = PANEL_H + 2;

    fill_rect(g, mx, my, MENU_W, mh, pack_bgrx(16, 24, 36));
    draw_rect_outline(g, mx, my, MENU_W, mh, pack_bgrx(0, 200, 230));
    for (int i = 0; i < show; i++) {
        int32_t iy = my + 4 + i * MENU_ITEM_H;
        if (i == g->app_menu_hover) {
            fill_rect(g, mx + 3, iy, MENU_W - 6, MENU_ITEM_H - 2, pack_bgrx(18, 54, 76));
        }
        draw_text_5x7(g, mx + 12, iy + 9, g->apps[i].name, pack_bgrx(241, 245, 249), 1, MENU_W - 66);
        draw_text_5x7(g, mx + MENU_W - 50, iy + 9, g->apps[i].category, pack_bgrx(100, 148, 178), 1, 44);
    }
}

static const char *k_ctx_labels[4] = {
    "Open Terminal",
    "Launch Kdenlive",
    "File Manager",
    "Applications Menu"
};

static void draw_ctx_menu(Comp *g) {
    if (!g->ctx_menu_open) return;
    int32_t mh = 4 * MENU_ITEM_H + 8;
    int32_t mx = g->ctx_menu_x, my = g->ctx_menu_y;
    if (mx + CTX_MENU_W > (int32_t)g->fb_w) mx = (int32_t)g->fb_w - CTX_MENU_W - 4;
    if (my + mh > (int32_t)g->fb_h) my = (int32_t)g->fb_h - mh - 4;
    if (my < PANEL_H + 2) my = PANEL_H + 2;
    g->ctx_menu_x = mx; g->ctx_menu_y = my;

    fill_rect(g, mx, my, CTX_MENU_W, mh, pack_bgrx(16, 24, 36));
    draw_rect_outline(g, mx, my, CTX_MENU_W, mh, pack_bgrx(0, 200, 230));
    for (int i = 0; i < 4; i++) {
        int32_t iy = my + 4 + i * MENU_ITEM_H;
        if (i == g->ctx_menu_hover) {
            fill_rect(g, mx + 3, iy, CTX_MENU_W - 6, MENU_ITEM_H - 2, pack_bgrx(18, 54, 76));
        }
        draw_text_5x7(g, mx + 12, iy + 9, k_ctx_labels[i], pack_bgrx(241, 245, 249), 1, CTX_MENU_W - 20);
    }
}

/* Check if a single fullscreen DMA-BUF surface qualifies for zero-CPU-copy Host Vulkan scanout */
static int find_direct_dmabuf_scanout(Comp *g, int *out_ci, int *out_si) {
    if (!g->dmabuf_enabled || g->app_menu_open || g->ctx_menu_open) return -1;
    /* Ensure no popups or layer surfaces overlay it */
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
        return; /* Paced smoothly to Android SurfaceControl VSync release credits */
    }

    /* Direct zero-CPU-copy Host Vulkan DMA-BUF scanout fast path for fullscreen DMA-BUF apps */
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
        pkt.format = FMT_BGRX8888;
        pkt.rects[0].x2 = (uint16_t)b->width;
        pkt.rects[0].y2 = (uint16_t)b->height;
        if (send_hwc_packet(g->hwc_fd, &pkt, &direct_fd, 1) == 0) {
            if (!s->buf_released) {
                s->buf_released = true;
                wl_send_msg(g, dci, b->obj_id, 0 /* release */, NULL, 0, -1);
            }
            CtrlHeader *hdr = (CtrlHeader *)g->ctrl_map;
            hdr->frame_seq = g->frame_seq;
            hdr->transport_mode = MODE_DMABUF_GPU;
            g->last_commit_ns = now;
            g->scene_dirty = false;
            tiles_reset(&g->dirty_tiles);
            fire_pending_frame_callbacks(g);
            return;
        }
    }

    /* Full multi-layer composited desktop path -> fb_map -> PKT_FRAME_COMMIT */
    draw_wallpaper(g);

    /* Layer 1: Stacked xdg_toplevel windows in ascending Z order */
    WinRef wins[32];
    int nwin = collect_toplevels(g, wins, 32, false);
    bool any_fullscreen = false;
    for (int i = 0; i < nwin; i++) {
        WlSurface *s = &g->clients[wins[i].ci].surfaces[wins[i].si];
        if (s->is_fullscreen) any_fullscreen = true;
        if (s->has_ssd && !s->is_fullscreen) {
            draw_ssd_frame(g, wins[i].ci, wins[i].si, s);
        }
        composite_surface_and_subsurfaces(g, wins[i].ci, wins[i].si, s->x, s->y, 0);
    }

    /* Layer 2: zwlr_layer_shell_v1 surfaces */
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

    /* Layer 3: Built-in Top Panel (unless a window is explicitly fullscreen) */
    if (!any_fullscreen) {
        draw_top_panel(g);
    }

    /* Layer 4: Wayland xdg_popup menus */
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

    /* Layer 5: Built-in Applications Launcher & Desktop Context Menus */
    draw_app_menu(g);
    draw_ctx_menu(g);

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
    hdr->frame_seq = g->frame_seq;
    hdr->transport_mode = MODE_SHM_DIRECT;

    if (send_hwc_packet(g->hwc_fd, &pkt, NULL, 0) != 0) {
        if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
            wlog("HWC send failed (errno=%d); waiting for reconnect", errno);
            close(g->hwc_fd);
            g->hwc_fd = -1;
            g->hwc_rx_len = 0;
        }
        /* Keep scene_dirty=true to retry on next poll */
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

    uint32_t oid = 0xFF100000u + (++c->next_srv_id);
    if (!wl_add_obj(c, oid, OBJ_DATA_OFFER, 0)) return;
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
        close(pfd[1]);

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

/* Pick topmost Wayland surface under (px, py) */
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
    /* 3. Toplevels in descending Z order (checking child subsurfaces first!) */
    WinRef wins[32];
    int nwin = collect_toplevels(g, wins, 32, false);
    for (int i = nwin - 1; i >= 0; i--) {
        int ci = wins[i].ci, si = wins[i].si;
        WlClient *c = &g->clients[ci];
        WlSurface *s = &c->surfaces[si];
        /* Check child subsurfaces on this toplevel */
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

static bool handle_shell_click(Comp *g, int32_t btn, bool down) {
    int32_t px = g->ptr_x, py = g->ptr_y;

    /* End active drag/resize on button release */
    if (!down && g->drag_mode != DRAG_NONE) {
        int dci = g->drag_ci, dsi = g->drag_si;
        g->drag_mode = DRAG_NONE;
        if (dci >= 0 && dsi >= 0 && g->clients[dci].active) {
            WlSurface *s = &g->clients[dci].surfaces[dsi];
            if (s->in_use && s->xdg_toplevel_id != 0) {
                wl_configure_toplevel(g, dci, dsi, s->w, s->h);
            }
        }
        mark_dirty_full(g);
        return true;
    }

    /* Applications menu click */
    if (g->app_menu_open) {
        if (!down) return true;
        int show = g->app_count;
        int max_fit = ((int)g->fb_h - PANEL_H - 24) / MENU_ITEM_H;
        if (show > max_fit) show = max_fit;
        int32_t mx = 4, my = PANEL_H + 2, mh = show * MENU_ITEM_H + 8;
        if (px >= mx && px < mx + MENU_W && py >= my && py < my + mh) {
            int idx = (py - (my + 4)) / MENU_ITEM_H;
            g->app_menu_open = false;
            mark_dirty_full(g);
            if (idx >= 0 && idx < show) spawn_detached_app(g->apps[idx].exec_cmd);
            return true;
        }
        g->app_menu_open = false;
        mark_dirty_full(g);
        /* Fall through if clicking Applications toggle button */
        if (py < PANEL_H && px >= 4 && px <= 108) return true;
    }

    /* Right-click desktop context menu */
    if (g->ctx_menu_open) {
        if (!down) return true;
        int32_t mx = g->ctx_menu_x, my = g->ctx_menu_y, mh = 4 * MENU_ITEM_H + 8;
        if (px >= mx && px < mx + CTX_MENU_W && py >= my && py < my + mh) {
            int idx = (py - (my + 4)) / MENU_ITEM_H;
            g->ctx_menu_open = false;
            mark_dirty_full(g);
            if (idx == 0) {
                const char *term = bin_exists("foot") ? "foot" : bin_exists("xfce4-terminal") ? "xfce4-terminal"
                                 : bin_exists("mate-terminal") ? "mate-terminal" : bin_exists("qterminal") ? "qterminal" : "xterm";
                spawn_detached_app(term);
            } else if (idx == 1) {
                if (bin_exists("kdenlive")) spawn_detached_app("kdenlive");
            } else if (idx == 2) {
                const char *fm = bin_exists("thunar") ? "thunar" : bin_exists("caja") ? "caja"
                               : bin_exists("pcmanfm-qt") ? "pcmanfm-qt" : "dolphin";
                spawn_detached_app(fm);
            } else if (idx == 3) {
                populate_launcher_apps(g);
                g->app_menu_open = true;
                g->app_menu_hover = -1;
                mark_dirty_full(g);
            }
            return true;
        }
        g->ctx_menu_open = false;
        mark_dirty_full(g);
    }

    /* Top Panel click */
    if (py < PANEL_H) {
        if (!down) return true;
        dismiss_all_popups(g);
        if (px >= 4 && px <= 108) {
            populate_launcher_apps(g);
            g->app_menu_open = !g->app_menu_open;
            g->app_menu_hover = -1;
            mark_dirty_full(g);
            return true;
        }
        /* Taskbar tab click */
        WinRef wins[32];
        int nwin = collect_toplevels(g, wins, 32, true);
        int32_t tx = 116;
        int32_t right_reserved = 152;
        int32_t avail_w = (int32_t)g->fb_w - tx - right_reserved;
        int max_tabs = (nwin > 6) ? 6 : nwin;
        int32_t tab_w = (max_tabs > 0) ? (avail_w / max_tabs - 4) : 0;
        if (tab_w > 170) tab_w = 170;
        if (tab_w < 72) tab_w = 72;
        for (int i = 0; i < max_tabs; i++) {
            if (px >= tx && px < tx + tab_w) {
                wl_set_keyboard_focus(g, wins[i].ci, wins[i].si);
                return true;
            }
            tx += tab_w + 4;
        }
        return true;
    }

    /* SSD Titlebar & Resize-corner hit-testing (topmost window first) */
    if (down && btn == 1) {
        WinRef wins[32];
        int nwin = collect_toplevels(g, wins, 32, false);
        for (int i = nwin - 1; i >= 0; i--) {
            int ci = wins[i].ci, si = wins[i].si;
            WlSurface *s = &g->clients[ci].surfaces[si];
            if (!s->has_ssd || s->is_fullscreen) continue;
            int32_t ty = s->y - TITLEBAR_H;
            int32_t tw = (s->w < 120) ? 120 : s->w;
            if (px >= s->x && px < s->x + tw && py >= ty && py < s->y) {
                dismiss_all_popups(g);
                wl_set_keyboard_focus(g, ci, si);
                /* Close button */
                if (px >= s->x + tw - 26 && px < s->x + tw - 4) {
                    wl_send_msg(g, ci, s->xdg_toplevel_id, 1 /* close */, NULL, 0, -1);
                    return true;
                }
                /* Maximize / Restore button */
                if (px >= s->x + tw - 52 && px < s->x + tw - 30) {
                    if (!s->is_maximized) {
                        s->saved_x = s->x; s->saved_y = s->y; s->saved_w = s->w; s->saved_h = s->h;
                        s->is_maximized = true;
                        s->x = 0; s->y = PANEL_H + TITLEBAR_H;
                        wl_configure_toplevel(g, ci, si, (int32_t)g->fb_w, (int32_t)g->fb_h - PANEL_H - TITLEBAR_H);
                    } else {
                        s->is_maximized = false;
                        s->x = s->saved_x; s->y = s->saved_y;
                        wl_configure_toplevel(g, ci, si, s->saved_w > 200 ? s->saved_w : 960, s->saved_h > 150 ? s->saved_h : 540);
                    }
                    mark_dirty_full(g);
                    return true;
                }
                /* Minimize button */
                if (px >= s->x + tw - 78 && px < s->x + tw - 56) {
                    s->is_minimized = true;
                    mark_dirty_full(g);
                    return true;
                }
                /* Drag titlebar to move */
                if (!s->is_maximized) {
                    g->drag_mode = DRAG_MOVE;
                    g->drag_ci = ci; g->drag_si = si;
                    g->drag_start_px = px; g->drag_start_py = py;
                    g->drag_orig_x = s->x; g->drag_orig_y = s->y;
                }
                return true;
            }
            /* Bottom-right 14x14 resize grip */
            if (!s->is_maximized && px >= s->x + s->w - 14 && px <= s->x + s->w + 4 &&
                py >= s->y + s->h - 14 && py <= s->y + s->h + 4) {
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
    int nwin = collect_toplevels(g, wins, 32, false);
    if (nwin > 0) {
        wl_set_keyboard_focus(g, wins[nwin - 1].ci, wins[nwin - 1].si);
    } else {
        g->kbd_ci = -1;
        g->active_win_ci = -1;
        g->active_win_si = -1;
    }
}

static void handle_hwc_input(Comp *g, const InputMsg *m) {
    uint32_t ts = now_ms();
    if (m->type == IN_FRAME_ACK) {
        uint64_t a = ((uint64_t)(uint32_t)m->b << 32) | (uint64_t)(uint32_t)m->a;
        if (a > g->ack_seq) g->ack_seq = a;
        if (g->ctrl_map) ((CtrlHeader *)g->ctrl_map)->ack_seq = g->ack_seq;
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

    if (m->type == IN_MOUSE_MOVE) {
        g->ptr_x = m->a;
        g->ptr_y = m->b;
        if (g->ptr_x < 0) g->ptr_x = 0;
        if (g->ptr_y < 0) g->ptr_y = 0;
        if (g->ptr_x >= (int32_t)g->fb_w) g->ptr_x = (int32_t)g->fb_w - 1;
        if (g->ptr_y >= (int32_t)g->fb_h) g->ptr_y = (int32_t)g->fb_h - 1;

        /* Active window drag or resize */
        if (g->drag_mode != DRAG_NONE && g->drag_ci >= 0 && g->drag_si >= 0 && g->clients[g->drag_ci].active) {
            WlSurface *s = &g->clients[g->drag_ci].surfaces[g->drag_si];
            if (s->in_use) {
                int32_t dx = g->ptr_x - g->drag_start_px;
                int32_t dy = g->ptr_y - g->drag_start_py;
                if (g->drag_mode == DRAG_MOVE) {
                    s->x = g->drag_orig_x + dx;
                    s->y = g->drag_orig_y + dy;
                    int32_t min_y = s->has_ssd ? (PANEL_H + TITLEBAR_H) : PANEL_H;
                    if (s->y < min_y) s->y = min_y;
                } else if (g->drag_mode == DRAG_RESIZE) {
                    int32_t nw = g->drag_orig_w + dx;
                    int32_t nh = g->drag_orig_h + dy;
                    if (nw < 320) nw = 320;
                    if (nh < 200) nh = 200;
                    wl_configure_toplevel(g, g->drag_ci, g->drag_si, nw, nh);
                }
                mark_dirty_full(g);
                return;
            }
            g->drag_mode = DRAG_NONE;
        }

        /* Menu hover highlights */
        if (g->app_menu_open) {
            wl_pointer_leave_current(g);
            int hov = -1;
            int show = g->app_count;
            int max_fit = ((int)g->fb_h - PANEL_H - 24) / MENU_ITEM_H;
            if (show > max_fit) show = max_fit;
            if (g->ptr_x >= 4 && g->ptr_x < 4 + MENU_W && g->ptr_y >= PANEL_H + 6 && g->ptr_y < PANEL_H + 6 + show * MENU_ITEM_H) {
                hov = (g->ptr_y - (PANEL_H + 6)) / MENU_ITEM_H;
            }
            if (hov != g->app_menu_hover) { g->app_menu_hover = hov; mark_dirty_rect(g, 0, PANEL_H, MENU_W + 12, show * MENU_ITEM_H + 16); }
            load_default_cursor_sprite(g, true);
            return;
        }
        if (g->ctx_menu_open) {
            wl_pointer_leave_current(g);
            int hov = -1;
            if (g->ptr_x >= g->ctx_menu_x && g->ptr_x < g->ctx_menu_x + CTX_MENU_W &&
                g->ptr_y >= g->ctx_menu_y + 4 && g->ptr_y < g->ctx_menu_y + 4 + 4 * MENU_ITEM_H) {
                hov = (g->ptr_y - (g->ctx_menu_y + 4)) / MENU_ITEM_H;
            }
            if (hov != g->ctx_menu_hover) { g->ctx_menu_hover = hov; mark_dirty_rect(g, g->ctx_menu_x, g->ctx_menu_y, CTX_MENU_W, 4 * MENU_ITEM_H + 8); }
            load_default_cursor_sprite(g, true);
            return;
        }

        if (g->ptr_y < PANEL_H) {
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
            /* Clicked empty desktop background */
            if (down) {
                dismiss_all_popups(g);
                if (btn == 3) {
                    g->ctx_menu_open = true;
                    g->ctx_menu_x = g->ptr_x;
                    g->ctx_menu_y = g->ptr_y;
                    g->ctx_menu_hover = -1;
                    mark_dirty_full(g);
                }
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
            uint32_t bp[4] = { ++c->next_serial, ts, evbtn, down ? 1u : 0u };
            wl_send_msg(g, pci, c->pointer_id, 3 /* button */, bp, 4, -1);
            wl_send_msg(g, pci, c->pointer_id, 5 /* frame */, NULL, 0, -1);
        }
        return;
    }

    if (m->type == IN_KEY_EVENT) {
        uint32_t evdev = (m->a >= 8) ? (uint32_t)(m->a - 8) : (uint32_t)m->a;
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

        /* Escape closes open shell menus */
        if (evdev == 1u && down && (g->app_menu_open || g->ctx_menu_open)) {
            g->app_menu_open = false; g->ctx_menu_open = false;
            mark_dirty_full(g);
            return;
        }

        int kci = g->kbd_ci;
        if (kci < 0 || kci >= WL_MAX_CLIENTS || !g->clients[kci].active || g->clients[kci].keyboard_id == 0) {
            /* Pick topmost active window */
            WinRef wins[8];
            int nwin = collect_toplevels(g, wins, 8, false);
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
        uint32_t kp[4] = { ++c->next_serial, ts, evdev, down ? 1u : 0u };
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
    while (c->rx_fd_head != c->rx_fd_tail) {
        int f = wl_pop_fd(c);
        if (f >= 0) close(f);
    }
    for (int i = 0; i < WL_MAX_POOLS; i++) {
        if (c->pools[i].in_use) {
            if (c->pools[i].base && c->pools[i].size > 0) munmap(c->pools[i].base, c->pools[i].size);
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
    if (g->sel_ci == ci) g->sel_ci = -1;
    mark_dirty_full(g);
}

static void place_new_toplevel(Comp *g, WlSurface *s, int32_t *out_w, int32_t *out_h) {
    int32_t work_h = (int32_t)g->fb_h - PANEL_H - TITLEBAR_H;
    int32_t w = ((int32_t)g->fb_w * 82) / 100;
    int32_t h = (work_h * 84) / 100;
    if (w < 640 && (int32_t)g->fb_w > 640) w = 640;
    if (h < 420 && work_h > 420) h = 420;
    if (w > (int32_t)g->fb_w - 24) w = (int32_t)g->fb_w - 24;
    if (h > work_h - 16) h = work_h - 16;

    int step = (g->cascade_idx++ % 5) * 26;
    int32_t x = ((int32_t)g->fb_w - w) / 2 + step - 40;
    int32_t y = PANEL_H + TITLEBAR_H + 12 + step;
    if (x < 8) x = 8;
    if (x + w > (int32_t)g->fb_w - 8) x = (int32_t)g->fb_w - w - 8;
    if (y + h > (int32_t)g->fb_h - 8) y = PANEL_H + TITLEBAR_H + 8;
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

static void wl_dispatch(Comp *g, int ci, uint32_t obj_id, uint16_t op, const uint32_t *args, size_t nwords) {
    WlClient *c = &g->clients[ci];
    WlObj *o = wl_find_obj(c, obj_id);
    if (!o) return;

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
                    wl_add_obj(c, args[0], OBJ_SURFACE, idx);
                }
            } else if (op == 1 && nwords >= 1) {
                wl_add_obj(c, args[0], OBJ_REGION, 0);
            }
            break;

        case OBJ_SHM:
            if (op == 0 && nwords >= 2) { /* create_pool(id, size) + fd */
                int fd = wl_pop_fd(c);
                uint32_t pid = args[0];
                size_t sz = (size_t)args[1];
                int idx = -1;
                for (int i = 0; i < WL_MAX_POOLS; i++) if (!c->pools[i].in_use) { idx = i; break; }
                struct stat pst;
                if (idx >= 0 && fd >= 0 && sz > 0 && sz <= (512u * 1024u * 1024u) &&
                    fstat(fd, &pst) == 0 && pst.st_size > 0 && (size_t)pst.st_size >= sz) {
                    void *m = mmap(NULL, sz, PROT_READ, MAP_SHARED, fd, 0);
                    if (m != MAP_FAILED) {
                        c->pools[idx].in_use = true;
                        c->pools[idx].obj_alive = true;
                        c->pools[idx].buf_refs = 0;
                        c->pools[idx].obj_id = pid;
                        c->pools[idx].fd = fd;
                        c->pools[idx].base = m;
                        c->pools[idx].size = sz;
                        if (!wl_add_obj(c, pid, OBJ_SHM_POOL, idx)) {
                            munmap(m, sz); close(fd);
                            memset(&c->pools[idx], 0, sizeof(c->pools[idx]));
                            c->pools[idx].fd = -1;
                        }
                    } else close(fd);
                } else if (fd >= 0) close(fd);
            }
            break;

        case OBJ_SHM_POOL:
            if (op == 0 && nwords >= 6) { /* create_buffer */
                int bidx = -1;
                for (int i = 0; i < WL_MAX_BUFFERS; i++) if (!c->buffers[i].in_use) { bidx = i; break; }
                if (bidx >= 0 && o->aux >= 0 && o->aux < WL_MAX_POOLS &&
                    c->pools[o->aux].in_use && c->pools[o->aux].obj_alive) {
                    uint32_t boff = args[1];
                    int32_t bw = (int32_t)args[2];
                    int32_t bh = (int32_t)args[3];
                    int32_t bstride = (int32_t)args[4];
                    uint64_t end_bytes = (bw > 0 && bh > 0 && bstride >= bw * 4)
                        ? ((uint64_t)boff + (uint64_t)(uint32_t)bstride * (uint64_t)(uint32_t)bh)
                        : UINT64_MAX;
                    if (end_bytes <= (uint64_t)c->pools[o->aux].size) {
                        WlBuffer *b = &c->buffers[bidx];
                        memset(b, 0, sizeof(*b));
                        b->in_use = true;
                        b->obj_id = args[0];
                        b->is_dmabuf = false;
                        b->pool_idx = o->aux;
                        b->dmabuf_fd = -1;
                        b->offset = boff;
                        b->width = bw;
                        b->height = bh;
                        b->stride = bstride;
                        b->format = args[5];
                        if (wl_add_obj(c, args[0], OBJ_BUFFER, bidx)) {
                            c->pools[o->aux].buf_refs++;
                        } else {
                            b->in_use = false;
                        }
                    }
                }
            } else if (op == 1) { /* destroy: defer munmap while live wl_buffers still reference this pool */
                if (o->aux >= 0 && o->aux < WL_MAX_POOLS) {
                    WlShmPool *p = &c->pools[o->aux];
                    p->obj_alive = false;
                    if (p->buf_refs <= 0) {
                        if (p->base && p->size > 0) munmap(p->base, p->size);
                        if (p->fd >= 0) close(p->fd);
                        memset(p, 0, sizeof(*p));
                        p->fd = -1;
                    }
                }
                wl_del_obj(g, ci, obj_id);
            } else if (op == 2 && nwords >= 1) { /* resize */
                if (o->aux >= 0 && o->aux < WL_MAX_POOLS) {
                    WlShmPool *p = &c->pools[o->aux];
                    size_t nsz = (size_t)args[0];
                    struct stat pst;
                    if (p->in_use && p->obj_alive && p->fd >= 0 && nsz > p->size &&
                        nsz <= (512u * 1024u * 1024u) &&
                        fstat(p->fd, &pst) == 0 && pst.st_size > 0 && (size_t)pst.st_size >= nsz) {
                        void *nm = mmap(NULL, nsz, PROT_READ, MAP_SHARED, p->fd, 0);
                        if (nm != MAP_FAILED) {
                            if (p->base) munmap(p->base, p->size);
                            p->base = nm;
                            p->size = nsz;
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
                    memset(&c->dmabuf_params[idx], 0, sizeof(c->dmabuf_params[idx]));
                    c->dmabuf_params[idx].in_use = true;
                    c->dmabuf_params[idx].obj_id = args[0];
                    c->dmabuf_params[idx].fd = -1;
                    wl_add_obj(c, args[0], OBJ_DMABUF_PARAMS, idx);
                }
            } else if (op == 0) wl_del_obj(g, ci, obj_id);
            break;

        case OBJ_DMABUF_PARAMS:
            if (op == 1 && nwords >= 5) { /* add(plane, off, stride, mod_hi, mod_lo) + fd */
                int fd = wl_pop_fd(c);
                if (o->aux >= 0 && o->aux < WL_MAX_DMABUF_P) {
                    WlDmabufParams *dp = &c->dmabuf_params[o->aux];
                    uint64_t mod = ((uint64_t)args[3] << 32) | (uint64_t)args[4];
                    bool mod_linear_ok = (mod == 0ull || mod == 0x00ffffffffffffffull);
                    dp->plane_count++;
                    if (args[0] == 0 && dp->plane_count == 1 && mod_linear_ok && fd >= 0) {
                        if (dp->fd >= 0) close(dp->fd);
                        dp->fd = fd;
                        dp->offset = (int32_t)args[1];
                        dp->stride = (int32_t)args[2];
                        dp->modifier = mod;
                    } else {
                        /* Reject multi-plane or tiled/UBWC modifiers rather than misinterpreting as linear */
                        dp->invalid = true;
                        if (fd >= 0) close(fd);
                    }
                } else if (fd >= 0) close(fd);
            } else if (op == 2 && nwords >= 4) { /* create */
                int bidx = -1;
                for (int i = 0; i < WL_MAX_BUFFERS; i++) if (!c->buffers[i].in_use) { bidx = i; break; }
                WlDmabufParams *dp = (o->aux >= 0 && o->aux < WL_MAX_DMABUF_P) ? &c->dmabuf_params[o->aux] : NULL;
                int32_t dw = (int32_t)args[0], dh = (int32_t)args[1];
                bool fmt_ok = (args[2] == DRM_FORMAT_XRGB8888 || args[2] == DRM_FORMAT_ARGB8888);
                if (bidx >= 0 && dp && !dp->invalid && dp->fd >= 0 && dp->plane_count == 1 &&
                    fmt_ok && dw > 0 && dh > 0 && dp->offset >= 0 && dp->stride >= dw * 4) {
                    uint32_t nid = 0xFF000000u + (++c->next_srv_id);
                    WlBuffer *b = &c->buffers[bidx];
                    memset(b, 0, sizeof(*b));
                    b->in_use = true; b->obj_id = nid; b->is_dmabuf = true; b->pool_idx = -1;
                    b->dmabuf_fd = dp->fd; dp->fd = -1;
                    b->offset = (uint32_t)dp->offset;
                    b->stride = dp->stride;
                    b->width = dw; b->height = dh; b->format = args[2];
                    if (wl_add_obj(c, nid, OBJ_BUFFER, bidx)) {
                        uint32_t cp[1] = { nid };
                        wl_send_msg(g, ci, obj_id, 0 /* created */, cp, 1, -1);
                    } else {
                        close(b->dmabuf_fd); b->dmabuf_fd = -1; b->in_use = false;
                        wl_send_msg(g, ci, obj_id, 1 /* failed */, NULL, 0, -1);
                    }
                } else {
                    if (dp && dp->fd >= 0) { close(dp->fd); dp->fd = -1; }
                    wl_send_msg(g, ci, obj_id, 1 /* failed */, NULL, 0, -1);
                }
            } else if (op == 3 && nwords >= 5) { /* create_immed */
                int bidx = -1;
                for (int i = 0; i < WL_MAX_BUFFERS; i++) if (!c->buffers[i].in_use) { bidx = i; break; }
                WlDmabufParams *dp = (o->aux >= 0 && o->aux < WL_MAX_DMABUF_P) ? &c->dmabuf_params[o->aux] : NULL;
                int32_t dw = (int32_t)args[1], dh = (int32_t)args[2];
                bool fmt_ok = (args[3] == DRM_FORMAT_XRGB8888 || args[3] == DRM_FORMAT_ARGB8888);
                if (bidx >= 0 && dp && !dp->invalid && dp->fd >= 0 && dp->plane_count == 1 &&
                    fmt_ok && dw > 0 && dh > 0 && dp->offset >= 0 && dp->stride >= dw * 4) {
                    WlBuffer *b = &c->buffers[bidx];
                    memset(b, 0, sizeof(*b));
                    b->in_use = true; b->obj_id = args[0]; b->is_dmabuf = true; b->pool_idx = -1;
                    b->dmabuf_fd = dp->fd; dp->fd = -1;
                    b->offset = (uint32_t)dp->offset;
                    b->stride = dp->stride;
                    b->width = dw; b->height = dh; b->format = args[3];
                    if (!wl_add_obj(c, args[0], OBJ_BUFFER, bidx)) {
                        close(b->dmabuf_fd); b->dmabuf_fd = -1; b->in_use = false;
                    }
                } else if (dp && dp->fd >= 0) {
                    close(dp->fd); dp->fd = -1;
                }
            } else if (op == 0) {
                if (o->aux >= 0 && o->aux < WL_MAX_DMABUF_P) {
                    if (c->dmabuf_params[o->aux].fd >= 0) close(c->dmabuf_params[o->aux].fd);
                    c->dmabuf_params[o->aux].fd = -1;
                    c->dmabuf_params[o->aux].in_use = false;
                }
                wl_del_obj(g, ci, obj_id);
            }
            break;

        case OBJ_BUFFER:
            if (op == 0) {
                if (o->aux >= 0 && o->aux < WL_MAX_BUFFERS) {
                    WlBuffer *b = &c->buffers[o->aux];
                    if (b->in_use && !b->is_dmabuf && b->pool_idx >= 0 && b->pool_idx < WL_MAX_POOLS) {
                        WlShmPool *p = &c->pools[b->pool_idx];
                        if (p->buf_refs > 0) p->buf_refs--;
                        if (!p->obj_alive && p->buf_refs <= 0) {
                            if (p->base && p->size > 0) munmap(p->base, p->size);
                            if (p->fd >= 0) close(p->fd);
                            memset(p, 0, sizeof(*p));
                            p->fd = -1;
                        }
                    }
                    if (b->dmabuf_fd >= 0) close(b->dmabuf_fd);
                    b->in_use = false;
                    b->pool_idx = -1;
                    b->dmabuf_fd = -1;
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
                    s->in_use = false; s->mapped = false;
                    s->pending_buf_idx = -1; s->committed_buf_idx = -1;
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
                } else if (op == 1 && nwords >= 3) { /* attach */
                    s->has_pending_attach = true;
                    if (args[0] == 0) {
                        s->pending_buf_idx = -1;
                    } else {
                        WlObj *bo = wl_find_obj(c, args[0]);
                        if (bo && bo->kind == OBJ_BUFFER) s->pending_buf_idx = bo->aux;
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
                        wl_set_keyboard_focus(g, ci, si);
                        wl_configure_toplevel(g, ci, si, iw, ih);
                    }
                    if (s->layer_surf_id != 0 && !s->configured) {
                        uint32_t lw = (s->layer_req_w > 0) ? (uint32_t)s->layer_req_w : g->fb_w;
                        uint32_t lh = (s->layer_req_h > 0) ? (uint32_t)s->layer_req_h : 32u;
                        if (s->layer_anchor & 2u /* bottom */) s->y = (int32_t)g->fb_h - (int32_t)lh;
                        else s->y = PANEL_H;
                        if ((s->layer_anchor & 4u) && !(s->layer_anchor & 8u)) s->x = 0;
                        else if ((s->layer_anchor & 8u) && !(s->layer_anchor & 4u)) s->x = (int32_t)g->fb_w - (int32_t)lw;
                        else s->x = ((int32_t)g->fb_w - (int32_t)lw) / 2;
                        if (s->x < 0) s->x = 0;
                        uint32_t cfg[3] = { ++c->next_serial, lw, lh };
                        wl_send_msg(g, ci, s->layer_surf_id, 0 /* configure */, cfg, 3, -1);
                        s->configured = true;
                    }
                    if (s->has_pending_attach) {
                        s->has_pending_attach = false;
                        if (s->pending_buf_idx >= 0 && s->pending_buf_idx < WL_MAX_BUFFERS) {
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
                                    wl_set_keyboard_focus(g, ci, si);
                                    mark_dirty_full(g);
                                } else if (s->subsurf_id != 0 && s->parent_surf_idx >= 0) {
                                    WlSurface *ps = &c->surfaces[s->parent_surf_idx];
                                    mark_dirty_rect(g, ps->x + s->sub_x, ps->y + s->sub_y, s->w, s->h);
                                } else {
                                    mark_dirty_rect(g, s->x - 2, s->y - TITLEBAR_H - 2, s->w + 4, s->h + TITLEBAR_H + 4);
                                }
                            }
                        } else if (s->pending_buf_idx == -1 && s->mapped) {
                            s->mapped = false;
                            s->committed_buf_idx = -1;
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
                int32_t gx = par_x + rx, gy = par_y + ry;
                if (gx + rw > (int32_t)g->fb_w) gx = (int32_t)g->fb_w - rw - 4;
                if (gy + rh > (int32_t)g->fb_h) gy = (int32_t)g->fb_h - rh - 4;
                if (gx < 0) gx = 0;
                if (gy < PANEL_H) gy = PANEL_H;
                ps->x = gx; ps->y = gy;
                uint32_t pp[4] = { (uint32_t)(gx - par_x), (uint32_t)(gy - par_y), (uint32_t)rw, (uint32_t)rh };
                wl_send_msg(g, ci, args[0], 0 /* xdg_popup::configure */, pp, 4, -1);
                uint32_t sp[1] = { ++c->next_serial };
                wl_send_msg(g, ci, obj_id, 0 /* xdg_surface::configure */, sp, 1, -1);
            } else if (op == 3 && nwords >= 4 && o->aux >= 0 && o->aux < WL_MAX_SURFACES) { /* set_window_geometry */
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
                if (op == 0) {
                    bool was_active = (g->active_win_ci == ci && g->active_win_si == si);
                    s->xdg_toplevel_id = 0;
                    s->mapped = false;
                    if (g->drag_mode != DRAG_NONE && g->drag_ci == ci && g->drag_si == si) g->drag_mode = DRAG_NONE;
                    wl_del_obj(g, ci, obj_id);
                    if (was_active) {
                        g->active_win_ci = -1; g->active_win_si = -1;
                        wl_focus_next_topmost(g);
                    }
                    mark_dirty_full(g);
                }
                else if (op == 2) { read_wl_str(args, nwords, s->title, sizeof(s->title)); mark_dirty_full(g); }
                else if (op == 3) { read_wl_str(args, nwords, s->app_id, sizeof(s->app_id)); }
                else if (op == 5) { /* move (CSD drag!) */
                    if (!s->is_maximized && !s->is_fullscreen) {
                        g->drag_mode = DRAG_MOVE;
                        g->drag_ci = ci; g->drag_si = si;
                        g->drag_start_px = g->ptr_x; g->drag_start_py = g->ptr_y;
                        g->drag_orig_x = s->x; g->drag_orig_y = s->y;
                    }
                } else if (op == 6) { /* resize (CSD resize!) */
                    if (!s->is_maximized && !s->is_fullscreen) {
                        g->drag_mode = DRAG_RESIZE;
                        g->drag_ci = ci; g->drag_si = si;
                        g->drag_start_px = g->ptr_x; g->drag_start_py = g->ptr_y;
                        g->drag_orig_w = s->w; g->drag_orig_h = s->h;
                    }
                } else if (op == 9) { /* set_maximized */
                    s->saved_x = s->x; s->saved_y = s->y; s->saved_w = s->w; s->saved_h = s->h;
                    s->is_maximized = true;
                    s->x = 0; s->y = PANEL_H + (s->has_ssd ? TITLEBAR_H : 0);
                    wl_configure_toplevel(g, ci, si, (int32_t)g->fb_w, (int32_t)g->fb_h - s->y);
                } else if (op == 10) { /* unset_maximized */
                    s->is_maximized = false;
                    s->x = s->saved_x; s->y = s->saved_y;
                    wl_configure_toplevel(g, ci, si, s->saved_w > 200 ? s->saved_w : 960, s->saved_h > 150 ? s->saved_h : 540);
                } else if (op == 11) { /* set_fullscreen */
                    s->saved_x = s->x; s->saved_y = s->y; s->saved_w = s->w; s->saved_h = s->h;
                    s->is_fullscreen = true;
                    s->x = 0; s->y = 0;
                    wl_configure_toplevel(g, ci, si, (int32_t)g->fb_w, (int32_t)g->fb_h);
                } else if (op == 12) { /* unset_fullscreen */
                    s->is_fullscreen = false;
                    s->x = s->saved_x; s->y = s->saved_y;
                    wl_configure_toplevel(g, ci, si, s->saved_w > 200 ? s->saved_w : 960, s->saved_h > 150 ? s->saved_h : 540);
                } else if (op == 13) { /* set_minimized */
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
                    close(kfd);
                }
                uint32_t ri[2] = { 25u, 400u };
                wl_send_msg(g, ci, args[0], 5 /* repeat_info */, ri, 2, -1);
            } else if (op == 2 && nwords >= 1) {
                c->touch_id = args[0];
                wl_add_obj(c, args[0], OBJ_TOUCH, 0);
            } else if (op == 3) wl_del_obj(g, ci, obj_id);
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
                    s->layer_anchor = args[0];
                    if (s->layer_anchor & 2u /* bottom */) s->y = (int32_t)g->fb_h - (s->layer_req_h > 0 ? s->layer_req_h : 36);
                    else s->y = PANEL_H;
                }
                else if (op == 2 && nwords >= 1) { s->layer_excl = (int32_t)args[0]; }
                else if (op == 7) {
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
                c->data_src_id = args[0];
                g->sel_ci = (args[0] != 0) ? ci : -1;
            } else if (op == 2) wl_del_obj(g, ci, obj_id);
            break;

        case OBJ_DATA_SOURCE:
            if (op == 1) {
                if (c->data_src_id == obj_id) c->data_src_id = 0;
                wl_del_obj(g, ci, obj_id);
            }
            break;

        case OBJ_DATA_OFFER:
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
        if (nwords <= 256u) {
            if (nwords > 0) memcpy(args, c->rx + 8, nwords * 4u);
            wl_dispatch(g, ci, obj_id, op, args, nwords);
        }
        if (!c->active) return;
        size_t rem = c->rx_len - size;
        if (rem > 0) memmove(c->rx, c->rx + size, rem);
        c->rx_len = rem;
    }
}

/* ==================== MAIN EVENT LOOP ==================== */
int main(int argc, char **argv) {
    g_boot_ns = now_ns();
    if (argc >= 2 && strcmp(argv[1], "--version") == 0) {
        printf("entropic-wl-presentd-v1\n");
        return 0;
    }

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
    for (int i = 0; i < WL_MAX_CLIENTS; i++) { g->clients[i].fd = -1; g->clients[i].cursor_surf_idx = -1; }
    snprintf(g->hwc_sock_path, sizeof(g->hwc_sock_path), "/tmp/entropic/entropic-display.sock");
    snprintf(g->wl_sock_path, sizeof(g->wl_sock_path), "/tmp/entropic/wayland-0");

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--width") == 0 && i + 1 < argc) g->fb_w = (uint32_t)atoi(argv[++i]);
        else if (strcmp(argv[i], "--height") == 0 && i + 1 < argc) g->fb_h = (uint32_t)atoi(argv[++i]);
        else if (strcmp(argv[i], "--hz") == 0 && i + 1 < argc) g->refresh_hz = atoi(argv[++i]);
        else if (strcmp(argv[i], "--sock") == 0 && i + 1 < argc) snprintf(g->hwc_sock_path, sizeof(g->hwc_sock_path), "%s", argv[++i]);
        else if (strcmp(argv[i], "--wl-sock") == 0 && i + 1 < argc) snprintf(g->wl_sock_path, sizeof(g->wl_sock_path), "%s", argv[++i]);
        else if (strcmp(argv[i], "--dmabuf") == 0) g->dmabuf_enabled = true;
        else if (strcmp(argv[i], "--shm") == 0) g->dmabuf_enabled = false;
    }
    if (g->fb_w < 320 || g->fb_w > 4096) g->fb_w = 1280;
    if (g->fb_h < 240 || g->fb_h > 4096) g->fb_h = 720;
    if (g->refresh_hz < 30 || g->refresh_hz > 240) g->refresh_hz = 60;
    g->fb_stride = g->fb_w * 4u;
    g->fb_bytes = (size_t)g->fb_stride * (size_t)g->fb_h;
    g->ptr_x = (int32_t)(g->fb_w / 2u);
    g->ptr_y = (int32_t)(g->fb_h / 2u);

    signal(SIGINT, on_sig);
    signal(SIGTERM, on_sig);
    signal(SIGPIPE, SIG_IGN);
    signal(SIGCHLD, SIG_IGN);
    {
        struct sigaction sa_bus;
        memset(&sa_bus, 0, sizeof(sa_bus));
        sa_bus.sa_handler = on_sigbus;
        sigemptyset(&sa_bus.sa_mask);
        sa_bus.sa_flags = 0;
        sigaction(SIGBUS, &sa_bus, NULL);
    }

    void *fb_m = NULL, *ctrl_m = NULL;
    g->fb_fd = create_shm_arena("entropic-wl-fb", "/dev/shm/.entropic_wl_fb", g->fb_bytes, &fb_m);
    g->ctrl_fd = create_shm_arena("entropic-wl-ctrl", "/dev/shm/.entropic_ctrl_arena", CTRL_TOTAL_BYTES, &ctrl_m);
    if (g->fb_fd < 0 || g->ctrl_fd < 0 || !fb_m || !ctrl_m) {
        wlog("FATAL: failed allocating shm arenas (errno=%d)", errno);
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
        return 1;
    }

    populate_launcher_apps(g);
    mark_dirty_full(g);
    wlog("READY %ux%u@%dHz mode=%s apps=%d hwc=%s wl=%s",
         g->fb_w, g->fb_h, g->refresh_hz, g->dmabuf_enabled ? "WAYLAND_DMABUF" : "WAYLAND_SHM",
         g->app_count, g->hwc_sock_path, g->wl_sock_path);

    while (g_running) {
        /* Update top-panel clock once per minute */
        time_t now_t = time(NULL);
        struct tm tm_now;
        localtime_r(&now_t, &tm_now);
        if (tm_now.tm_min != g->last_clock_min) {
            mark_dirty_rect(g, (int32_t)g->fb_w - 80, 0, 80, PANEL_H);
        }

        present_frame_if_ready(g, false);

        struct pollfd pfds[3 + WL_MAX_CLIENTS];
        int pmap[WL_MAX_CLIENTS];
        int nfds = 0;

        int hwc_acc_idx = nfds;
        pfds[nfds].fd = g->hwc_listen_fd; pfds[nfds].events = POLLIN; pfds[nfds].revents = 0; nfds++;

        int wl_acc_idx = nfds;
        pfds[nfds].fd = g->wl_listen_fd;  pfds[nfds].events = POLLIN; pfds[nfds].revents = 0; nfds++;

        int hwc_cli_idx = -1;
        if (g->hwc_fd >= 0) {
            hwc_cli_idx = nfds;
            pfds[nfds].fd = g->hwc_fd; pfds[nfds].events = POLLIN; pfds[nfds].revents = 0; nfds++;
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

        int timeout_ms = g->scene_dirty ? 8 : 500;
        int pr = poll(pfds, (nfds_t)nfds, timeout_ms);
        if (pr <= 0) continue;

        /* Accept Android libentropic_hwc.so display connection */
        if (pfds[hwc_acc_idx].revents & POLLIN) {
            int nfd = accept(g->hwc_listen_fd, NULL, NULL);
            if (nfd >= 0) {
                if (g->hwc_fd >= 0) close(g->hwc_fd);
                g->hwc_fd = nfd;
                g->hwc_rx_len = 0;
                int fl = fcntl(nfd, F_GETFL, 0);
                if (fl >= 0) fcntl(nfd, F_SETFL, fl | O_NONBLOCK);
                g->ack_seq = g->frame_seq;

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
                }
            }
        }

        /* Accept new Wayland client */
        if (pfds[wl_acc_idx].revents & POLLIN) {
            int cfd = accept(g->wl_listen_fd, NULL, NULL);
            if (cfd >= 0) {
                int fl = fcntl(cfd, F_GETFL, 0);
                if (fl >= 0) fcntl(cfd, F_SETFL, fl | O_NONBLOCK);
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
        if (hwc_cli_idx >= 0 && pfds[hwc_cli_idx].revents) {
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
                if (c->rx_len >= WL_RX_CAP) {
                    wl_process_rx(g, ci);
                    if (!c->active) continue;
                    if (c->rx_len >= WL_RX_CAP) {
                        wlog("WL_RX_OVERFLOW client=%d (message > %d bytes), closing", ci, WL_RX_CAP);
                        wl_close_client(g, ci);
                        continue;
                    }
                }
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
                    if (n == 0 || (errno != EAGAIN && errno != EWOULDBLOCK)) wl_close_client(g, ci);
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
