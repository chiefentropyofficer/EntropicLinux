/*
 * EntropicLinux Native Host Wayland Compositor (libentropic_wl.so)
 * -------------------------------------------------------------------------------
 * Zero-dependency C11 direct Wayland wire-protocol compositor running natively inside
 * Android's :display process (outside PRoot -> zero ptrace syscall overhead).
 *
 * Implements directly over AF_UNIX SOCK_STREAM + SCM_RIGHTS:
 *   - wl_display (1), wl_registry, wl_compositor (v4), wl_region, wl_callback
 *   - wl_shm (v1) + wl_shm_pool + wl_buffer (ARGB8888 / XRGB8888 -> ARM64 NEON AHB blit)
 *   - zwp_linux_dmabuf_v1 (v3) + zwp_linux_buffer_params_v1 (Host Vulkan DMA-BUF -> AHB zero-CPU-copy)
 *   - xdg_wm_base (v2) + xdg_surface + xdg_toplevel (live resize + suspended state) + xdg_popup
 *   - wl_output (v3) + wl_seat (v5: wl_pointer, wl_keyboard w/ memfd XKB keymap, wl_touch)
 *   - wl_subcompositor (v1), wl_data_device_manager (v3), zwlr_layer_shell_v1 (v4)
 *
 * Direct Hardware Composer scanout:
 *   - Triple-buffered AHardwareBuffer (AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY)
 *   - ASurfaceControl + ASurfaceTransaction_setBuffer / setGeometry (zero Canvas/GLES wrapper)
 *   - Hardware-verified Vulkan DMA-BUF modifier negotiation (DRM_FORMAT_MOD_LINEAR)
 *   - Strict per-client FD/object quotas so misbehaving Linux clients never stall :display.
 */

#define _GNU_SOURCE
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <android/surface_control.h>
#include <arm_neon.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define LOG_TAG "EntropicWL"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* ==================== CONSTANTS & QUOTAS ==================== */
#define WL_MAX_CLIENTS        16
#define WL_MAX_OBJECTS        512
#define WL_MAX_SHM_POOLS      32
#define WL_MAX_BUFFERS        128
#define WL_MAX_SURFACES       64
#define WL_MAX_FDS_QUEUE      64
#define WL_RECV_BUF_CAP       65536
#define WL_SEND_BUF_CAP       65536
#define WL_AHB_SLOTS          3

/* DRM fourcc & linear modifier */
#define DRM_FORMAT_XRGB8888   0x34325258u
#define DRM_FORMAT_ARGB8888   0x34325241u
#define DRM_FORMAT_MOD_LINEAR 0ull

/* Wayland wl_shm formats */
#define WL_SHM_FMT_ARGB8888   0u
#define WL_SHM_FMT_XRGB8888   1u

/* Global numeric names advertised via wl_registry::global */
#define GLOB_COMPOSITOR       1u
#define GLOB_SHM              2u
#define GLOB_XDG_WM_BASE      3u
#define GLOB_SEAT             4u
#define GLOB_OUTPUT           5u
#define GLOB_DMABUF           6u
#define GLOB_SUBCOMPOSITOR    7u
#define GLOB_DATA_DEV_MGR     8u
#define GLOB_LAYER_SHELL      9u

/* Input packet types matching EntropicHwcNative */
#define IN_MOUSE_MOVE         1u
#define IN_MOUSE_BUTTON       2u
#define IN_KEY_EVENT          3u
#define IN_FULL_REFRESH       4u
#define IN_HIDE_CURSOR        5u
#define IN_SET_REFRESH_HZ     6u

/* HWC presentation mode constants */
#define HWC_MODE_DETACHED     0
#define HWC_MODE_ASURFACE     1
#define HWC_MODE_VK_DMABUF    2
#define HWC_MODE_ANW_DIRECT   3

/* Minimal valid US-QWERTY XKB keymap served via memfd to every Wayland client */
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
"  <UP> = 111; <LEFT> = 113; <RGHT> = 114; <DOWN> = 116; <DELE> = 119; <RCTL> = 105; <RALT> = 108;\n"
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
"  key <BKSP> { [ BackSpace ] }; key <TAB> { [ Tab ] };\n"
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
"  key <UP> { [ Up ] }; key <DOWN> { [ Down ] }; key <LEFT> { [ Left ] }; key <RGHT> { [ Right ] }; key <DELE> { [ Delete ] };\n"
"  modifier_map Shift { <LFSH>, <RTSH> }; modifier_map Lock { <CAPS> };\n"
"  modifier_map Control { <LCTL>, <RCTL> }; modifier_map Mod1 { <LALT>, <RALT> };\n"
"};\n"
"};\n";

/* ==================== HOST VULKAN PROBE (DYNAMIC dlopen) ==================== */
typedef uint32_t VkFlags;
typedef int32_t  VkResult;
typedef void    *VkInstance;
typedef void    *VkPhysicalDevice;
typedef void (*PFN_vkVoidFunction)(void);
typedef PFN_vkVoidFunction (*PFN_vkGetInstanceProcAddr)(VkInstance, const char *);
typedef struct { uint32_t sType; const void *pNext; const char *pApplicationName; uint32_t applicationVersion; const char *pEngineName; uint32_t engineVersion; uint32_t apiVersion; } WlVkAppInfo;
typedef struct { uint32_t sType; const void *pNext; VkFlags flags; const WlVkAppInfo *pApplicationInfo; uint32_t enabledLayerCount; const char *const *ppEnabledLayerNames; uint32_t enabledExtensionCount; const char *const *ppEnabledExtensionNames; } WlVkInstanceCreateInfo;
typedef struct { char extensionName[256]; uint32_t specVersion; } WlVkExtensionProperties;
typedef VkResult (*PFN_vkCreateInstance)(const WlVkInstanceCreateInfo *, const void *, VkInstance *);
typedef void (*PFN_vkDestroyInstance)(VkInstance, const void *);
typedef VkResult (*PFN_vkEnumeratePhysicalDevices)(VkInstance, uint32_t *, VkPhysicalDevice *);
typedef VkResult (*PFN_vkEnumerateDeviceExtensionProperties)(VkPhysicalDevice, const char *, uint32_t *, WlVkExtensionProperties *);

static int probe_host_vulkan_dmabuf_support(void) {
    void *lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) return 0;
    PFN_vkGetInstanceProcAddr gipa = (PFN_vkGetInstanceProcAddr)dlsym(lib, "vkGetInstanceProcAddr");
    if (!gipa) { dlclose(lib); return 0; }
    PFN_vkCreateInstance createInst = (PFN_vkCreateInstance)gipa(NULL, "vkCreateInstance");
    if (!createInst) { dlclose(lib); return 0; }

    WlVkAppInfo app = { 0, NULL, "EntropicWL", 1, "EntropicWL", 1, (1u << 22) | (1u << 12) };
    WlVkInstanceCreateInfo ici = { 1, NULL, 0, &app, 0, NULL, 0, NULL };
    VkInstance inst = NULL;
    if (createInst(&ici, NULL, &inst) != 0 || !inst) { dlclose(lib); return 0; }

    /* Instance-level procs MUST be resolved with valid inst (Android Vulkan loader rejects VK_NULL_HANDLE) */
    PFN_vkDestroyInstance destroyInst = (PFN_vkDestroyInstance)gipa(inst, "vkDestroyInstance");
    PFN_vkEnumeratePhysicalDevices enumDevs = (PFN_vkEnumeratePhysicalDevices)gipa(inst, "vkEnumeratePhysicalDevices");
    PFN_vkEnumerateDeviceExtensionProperties enumExts = (PFN_vkEnumerateDeviceExtensionProperties)gipa(inst, "vkEnumerateDeviceExtensionProperties");
    if (!destroyInst || !enumDevs || !enumExts) {
        if (destroyInst) destroyInst(inst, NULL);
        dlclose(lib);
        return 0;
    }

    uint32_t dev_cnt = 0;
    int flags = 1; /* bit 0: Vulkan present */
    if (enumDevs(inst, &dev_cnt, NULL) == 0 && dev_cnt > 0) {
        if (dev_cnt > 4) dev_cnt = 4;
        VkPhysicalDevice devs[4];
        if (enumDevs(inst, &dev_cnt, devs) == 0 && dev_cnt > 0) {
            uint32_t ext_cnt = 0;
            if (enumExts(devs[0], NULL, &ext_cnt, NULL) == 0 && ext_cnt > 0) {
                WlVkExtensionProperties *exts = (WlVkExtensionProperties *)calloc(ext_cnt, sizeof(*exts));
                if (exts && enumExts(devs[0], NULL, &ext_cnt, exts) == 0) {
                    bool has_fd = false, has_dmabuf = false, has_ahb = false, has_mod = false;
                    for (uint32_t i = 0; i < ext_cnt; i++) {
                        if (strcmp(exts[i].extensionName, "VK_KHR_external_memory_fd") == 0) has_fd = true;
                        else if (strcmp(exts[i].extensionName, "VK_EXT_external_memory_dma_buf") == 0) has_dmabuf = true;
                        else if (strcmp(exts[i].extensionName, "VK_ANDROID_external_memory_android_hardware_buffer") == 0) has_ahb = true;
                        else if (strcmp(exts[i].extensionName, "VK_EXT_image_drm_format_modifier") == 0) has_mod = true;
                    }
                    if (has_fd && has_dmabuf && has_ahb) flags |= 2; /* bit 1: DMA-BUF -> AHB ready */
                    if (has_mod) flags |= 4;                         /* bit 2: DRM format modifier ready */
                }
                free(exts);
            }
        }
    }
    destroyInst(inst, NULL);
    dlclose(lib);
    return flags;
}

/* ==================== OBJECT & PROTOCOL STATE ==================== */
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
    OBJ_SEAT,
    OBJ_POINTER,
    OBJ_KEYBOARD,
    OBJ_TOUCH,
    OBJ_OUTPUT,
    OBJ_DMABUF,
    OBJ_DMABUF_PARAMS,
    OBJ_SUBCOMPOSITOR,
    OBJ_SUBSURFACE,
    OBJ_DATA_DEV_MGR,
    OBJ_DATA_DEVICE,
    OBJ_DATA_SOURCE,
    OBJ_LAYER_SHELL,
    OBJ_LAYER_SURFACE
} WlObjKind;

typedef struct {
    uint32_t  id;
    WlObjKind kind;
    int32_t   aux; /* index into pools/buffers/surfaces/params */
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
} WlDmabufParams;

typedef struct {
    bool     in_use;
    uint32_t obj_id;
    uint32_t xdg_surf_id;
    uint32_t xdg_toplevel_id;
    uint32_t xdg_popup_id;
    uint32_t layer_surf_id;
    int32_t  pending_buf_idx;
    int32_t  committed_buf_idx;
    uint32_t pending_cb_id;
    bool     mapped;
    bool     configured;
    int32_t  x;
    int32_t  y;
    int32_t  w;
    int32_t  h;
} WlSurface;

typedef struct WlClient {
    bool           active;
    int            fd;
    uint8_t        rx[WL_RECV_BUF_CAP];
    size_t         rx_len;
    int            rx_fds[WL_MAX_FDS_QUEUE];
    int            rx_fd_head;
    int            rx_fd_tail;
    uint32_t       next_serial;
    uint32_t       next_server_id;

    WlObj          objs[WL_MAX_OBJECTS];
    WlShmPool      pools[WL_MAX_SHM_POOLS];
    WlBuffer       buffers[WL_MAX_BUFFERS];
    WlSurface      surfaces[WL_MAX_SURFACES];
    WlDmabufParams dmabuf_params[16];

    uint32_t       pointer_id;
    uint32_t       keyboard_id;
    uint32_t       touch_id;
    uint32_t       output_id;
    uint32_t       focused_surf_id;
    uint32_t       ptr_surf_id;
    bool           pointer_entered;
    bool           kbd_entered;
} WlClient;

typedef struct {
    char               sock_path[256];
    pthread_t          worker;
    atomic_bool        running;
    atomic_bool        switch_requested;
    atomic_bool        paused;
    atomic_int         host_refresh_hz;
    atomic_int         hwc_mode;
    atomic_int         transport_mode;
    atomic_uint_fast64_t frame_seq;
    int                vk_caps;

    int                listen_fd;
    int                wake_efd;
    pthread_mutex_t    mtx;

    /* Android scanout surface */
    ANativeWindow     *anw;
    ASurfaceControl   *root_sc;
    ASurfaceControl   *desktop_sc;
    AHardwareBuffer   *ahb[WL_AHB_SLOTS];
    uint32_t           ahb_stride[WL_AHB_SLOTS];
    uint32_t           alloc_w;
    uint32_t           alloc_h;
    int                active_slot;
    int32_t            surface_w;
    int32_t            surface_h;
    uint32_t           fb_w;
    uint32_t           fb_h;

    /* Pending input ring from Android UI -> Wayland clients */
    struct {
        uint32_t type;
        int32_t  a;
        int32_t  b;
    } in_q[128];
    uint32_t           in_head;
    uint32_t           in_tail;
    int32_t            ptr_x;
    int32_t            ptr_y;
    uint32_t           kbd_mods;
    uint32_t           kbd_mods_locked;
    int                ptr_client;   /* clients[] index + 1; 0 = none */
    int                kbd_client;   /* clients[] index + 1; 0 = none */
    _Atomic size_t     vram_budget_bytes;
    bool               pending_resize_notify;
    bool               pending_pause_notify;

    WlClient           clients[WL_MAX_CLIENTS];
} EntropicWlCtx;

static uint32_t wl_now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint32_t)((uint64_t)ts.tv_sec * 1000ull + (uint64_t)ts.tv_nsec / 1000000ull);
}

static int wl_create_memfd(const char *name) {
#ifdef __NR_memfd_create
    int fd = (int)syscall(__NR_memfd_create, name, 1u /* MFD_CLOEXEC */);
    if (fd >= 0) return fd;
#endif
    (void)name;
    return -1;
}

/* ==================== WIRE SERIALIZATION HELPERS ==================== */
static void wl_send_raw(WlClient *c, const void *data, size_t len, int attach_fd) {
    if (!c->active || c->fd < 0) return;
    struct iovec iov = { (void *)data, len };
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;

    char cbuf[CMSG_SPACE(sizeof(int))];
    if (attach_fd >= 0) {
        memset(cbuf, 0, sizeof(cbuf));
        msg.msg_control = cbuf;
        msg.msg_controllen = sizeof(cbuf);
        struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
        cm->cmsg_level = SOL_SOCKET;
        cm->cmsg_type = SCM_RIGHTS;
        cm->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(cm), &attach_fd, sizeof(int));
    }
    ssize_t n = sendmsg(c->fd, &msg, MSG_NOSIGNAL | MSG_DONTWAIT);
    (void)n;
}

static size_t wl_put_str(uint32_t *w, const char *s) {
    uint32_t len = (uint32_t)strlen(s) + 1u;
    uint32_t words = (len + 3u) / 4u;
    w[0] = len;
    memset(&w[1], 0, words * 4u);
    memcpy(&w[1], s, len);
    return 1u + words;
}

static void wl_send_msg(WlClient *c, uint32_t obj_id, uint16_t opcode, const uint32_t *payload, size_t words, int attach_fd) {
    uint32_t buf[256];
    if (words + 2u > 256u) return;
    uint32_t bytes = (uint32_t)((words + 2u) * 4u);
    buf[0] = obj_id;
    buf[1] = (bytes << 16) | (uint32_t)opcode;
    if (words > 0 && payload) memcpy(&buf[2], payload, words * 4u);
    wl_send_raw(c, buf, bytes, attach_fd);
}

static void wl_send_global(WlClient *c, uint32_t reg_id, uint32_t name, const char *iface, uint32_t ver) {
    uint32_t p[64];
    size_t idx = 0;
    p[idx++] = name;
    idx += wl_put_str(&p[idx], iface);
    p[idx++] = ver;
    wl_send_msg(c, reg_id, 0 /* wl_registry::global */, p, idx, -1);
}

static int wl_pop_fd(WlClient *c) {
    if (c->rx_fd_head == c->rx_fd_tail) return -1;
    int fd = c->rx_fds[c->rx_fd_head];
    c->rx_fd_head = (c->rx_fd_head + 1) % WL_MAX_FDS_QUEUE;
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

static void wl_del_obj(WlClient *c, uint32_t id) {
    for (int i = 0; i < WL_MAX_OBJECTS; i++) {
        if (c->objs[i].kind != OBJ_NONE && c->objs[i].id == id) {
            c->objs[i].kind = OBJ_NONE;
            c->objs[i].id = 0;
            c->objs[i].aux = -1;
            uint32_t p[1] = { id };
            wl_send_msg(c, 1u /* wl_display */, 1 /* delete_id */, p, 1, -1);
            return;
        }
    }
}

static void wl_send_output_state(EntropicWlCtx *ctx, WlClient *c, uint32_t out_id) {
    int32_t w = (ctx->surface_w > 0) ? ctx->surface_w : 1280;
    int32_t h = (ctx->surface_h > 0) ? ctx->surface_h : 720;
    int32_t hz = atomic_load_explicit(&ctx->host_refresh_hz, memory_order_relaxed);
    if (hz < 30 || hz > 240) hz = 60;

    /* wl_output::geometry (opcode 0) */
    uint32_t g[64];
    size_t idx = 0;
    g[idx++] = 0; g[idx++] = 0;
    g[idx++] = (uint32_t)(w / 5); g[idx++] = (uint32_t)(h / 5);
    g[idx++] = 0; /* subpixel unknown */
    idx += wl_put_str(&g[idx], "Entropic");
    idx += wl_put_str(&g[idx], "HWC-Display");
    g[idx++] = 0; /* transform normal */
    wl_send_msg(c, out_id, 0, g, idx, -1);

    /* wl_output::mode (opcode 1): flags=3 (current|preferred) */
    uint32_t m[4] = { 3u, (uint32_t)w, (uint32_t)h, (uint32_t)(hz * 1000) };
    wl_send_msg(c, out_id, 1, m, 4, -1);

    /* wl_output::scale (opcode 3) */
    uint32_t sc[1] = { 1u };
    wl_send_msg(c, out_id, 3, sc, 1, -1);

    /* wl_output::done (opcode 2) */
    wl_send_msg(c, out_id, 2, NULL, 0, -1);
}

static void wl_send_toplevel_configure(EntropicWlCtx *ctx, WlClient *c, WlSurface *s) {
    if (!s || s->xdg_toplevel_id == 0 || s->xdg_surf_id == 0) return;
    int32_t w = (ctx->surface_w > 0) ? ctx->surface_w : 1280;
    int32_t h = (ctx->surface_h > 0) ? ctx->surface_h : 720;
    bool paused = atomic_load_explicit(&ctx->paused, memory_order_relaxed);

    /* xdg_toplevel::configure (opcode 0): width, height, states array */
    uint32_t states[3];
    uint32_t nstates = 0;
    states[nstates++] = 1u; /* maximized */
    states[nstates++] = 4u; /* activated */
    if (paused) states[nstates++] = 9u; /* suspended (xdg-shell v6) */

    uint32_t p[8];
    p[0] = (uint32_t)w;
    p[1] = (uint32_t)h;
    p[2] = nstates * 4u;
    for (uint32_t i = 0; i < nstates; i++) p[3 + i] = states[i];
    wl_send_msg(c, s->xdg_toplevel_id, 0, p, 3u + nstates, -1);

    /* xdg_surface::configure (opcode 0): serial */
    uint32_t serial = ++c->next_serial;
    uint32_t sp[1] = { serial };
    wl_send_msg(c, s->xdg_surf_id, 0, sp, 1, -1);
    s->configured = true;
}

/* ==================== HWC AHardwareBuffer + NEON SCANOUT ==================== */
static void wl_free_ahb_locked(EntropicWlCtx *ctx) {
    for (int i = 0; i < WL_AHB_SLOTS; i++) {
        if (ctx->ahb[i]) {
            AHardwareBuffer_release(ctx->ahb[i]);
            ctx->ahb[i] = NULL;
            ctx->ahb_stride[i] = 0;
        }
    }
    ctx->alloc_w = 0;
    ctx->alloc_h = 0;
}

static bool wl_ensure_ahb_locked(EntropicWlCtx *ctx, uint32_t w, uint32_t h) {
    if (w == 0 || h == 0) return false;
    if (ctx->alloc_w == w && ctx->alloc_h == h && ctx->ahb[0]) return true;
    wl_free_ahb_locked(ctx);

    static const uint32_t fmts[2] = { AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM, AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM };
    static const uint64_t usages[2] = {
        AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN,
        AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN
    };
    uint32_t chosen_fmt = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    uint64_t chosen_usage = usages[1];
    bool found = false;
    for (int fi = 0; fi < 2 && !found; fi++) {
        for (int ui = 0; ui < 2 && !found; ui++) {
            AHardwareBuffer_Desc pr = { w, h, 1, fmts[fi], usages[ui], 0, 0, 0 };
            if (AHardwareBuffer_isSupported(&pr)) {
                chosen_fmt = fmts[fi];
                chosen_usage = usages[ui];
                found = true;
            }
        }
    }
    for (int i = 0; i < WL_AHB_SLOTS; i++) {
        AHardwareBuffer_Desc d = { w, h, 1, chosen_fmt, chosen_usage, 0, 0, 0 };
        if (AHardwareBuffer_allocate(&d, &ctx->ahb[i]) != 0 || !ctx->ahb[i]) {
            wl_free_ahb_locked(ctx);
            return false;
        }
        AHardwareBuffer_Desc actual;
        memset(&actual, 0, sizeof(actual));
        AHardwareBuffer_describe(ctx->ahb[i], &actual);
        ctx->ahb_stride[i] = (actual.stride > 0) ? actual.stride : w;
    }
    ctx->alloc_w = w;
    ctx->alloc_h = h;
    return true;
}

static void wl_neon_blit_rect(
    uint8_t *dst_base, uint32_t dst_stride, uint32_t dst_w, uint32_t dst_h,
    const uint8_t *src_base, uint32_t src_stride, uint32_t src_w, uint32_t src_h,
    int32_t dx, int32_t dy, bool alpha_blend
) {
    if (!dst_base || !src_base || src_w == 0 || src_h == 0 || dst_w == 0 || dst_h == 0) return;

    int32_t x0 = dx;
    int32_t y0 = dy;
    int32_t sx0 = 0;
    int32_t sy0 = 0;
    int32_t bw = (int32_t)src_w;
    int32_t bh = (int32_t)src_h;

    if (x0 < 0) { sx0 = -x0; bw += x0; x0 = 0; }
    if (y0 < 0) { sy0 = -y0; bh += y0; y0 = 0; }
    if (x0 + bw > (int32_t)dst_w) bw = (int32_t)dst_w - x0;
    if (y0 + bh > (int32_t)dst_h) bh = (int32_t)dst_h - y0;
    if (bw <= 0 || bh <= 0) return;

    uint32_t cw = (uint32_t)bw;
    uint32_t ch = (uint32_t)bh;

    if (!alpha_blend) {
        static const uint8_t k_swiz[16] = { 2, 1, 0, 3, 6, 5, 4, 7, 10, 9, 8, 11, 14, 13, 12, 15 };
        uint8x16_t tbl = vld1q_u8(k_swiz);
        uint8x16_t aff = vreinterpretq_u8_u32(vdupq_n_u32(0xFF000000u));
        for (uint32_t y = 0; y < ch; y++) {
            const uint8_t *s = src_base + (size_t)(sy0 + (int32_t)y) * src_stride + (size_t)sx0 * 4u;
            uint8_t *d = dst_base + (size_t)(y0 + (int32_t)y) * dst_stride + (size_t)x0 * 4u;
            uint32_t x = 0;
            for (; x + 16u <= cw; x += 16u) {
                uint8x16_t v0 = vld1q_u8(s);
                uint8x16_t v1 = vld1q_u8(s + 16);
                uint8x16_t v2 = vld1q_u8(s + 32);
                uint8x16_t v3 = vld1q_u8(s + 48);
                vst1q_u8(d,      vorrq_u8(vqtbl1q_u8(v0, tbl), aff));
                vst1q_u8(d + 16, vorrq_u8(vqtbl1q_u8(v1, tbl), aff));
                vst1q_u8(d + 32, vorrq_u8(vqtbl1q_u8(v2, tbl), aff));
                vst1q_u8(d + 48, vorrq_u8(vqtbl1q_u8(v3, tbl), aff));
                s += 64; d += 64;
            }
            for (; x < cw; x++) {
                d[0] = s[2]; d[1] = s[1]; d[2] = s[0]; d[3] = 0xFFu;
                s += 4; d += 4;
            }
        }
    } else {
        /* Premultiplied ARGB8888 (BGRA little-endian) SrcOver onto opaque RGBA destination */
        for (uint32_t y = 0; y < ch; y++) {
            const uint8_t *s = src_base + (size_t)(sy0 + (int32_t)y) * src_stride + (size_t)sx0 * 4u;
            uint8_t *d = dst_base + (size_t)(y0 + (int32_t)y) * dst_stride + (size_t)x0 * 4u;
            for (uint32_t x = 0; x < cw; x++) {
                uint32_t sa = s[3];
                if (sa == 255u) {
                    d[0] = s[2]; d[1] = s[1]; d[2] = s[0]; d[3] = 0xFFu;
                } else if (sa > 0u) {
                    uint32_t inv = 255u - sa;
                    uint32_t r = (uint32_t)s[2] + (((uint32_t)d[0] * inv + 127u) / 255u);
                    uint32_t g = (uint32_t)s[1] + (((uint32_t)d[1] * inv + 127u) / 255u);
                    uint32_t b = (uint32_t)s[0] + (((uint32_t)d[2] * inv + 127u) / 255u);
                    d[0] = (uint8_t)(r > 255u ? 255u : r);
                    d[1] = (uint8_t)(g > 255u ? 255u : g);
                    d[2] = (uint8_t)(b > 255u ? 255u : b);
                    d[3] = 0xFFu;
                }
                s += 4; d += 4;
            }
        }
    }
}

static void wl_fill_obsidian(uint8_t *dst_base, uint32_t dst_stride, uint32_t w, uint32_t h) {
    /* Flat matte-obsidian #0B0F14 -> R=0x0B, G=0x0F, B=0x14, A=0xFF */
    uint32x4_t px = vdupq_n_u32(0xFF140F0Bu);
    for (uint32_t y = 0; y < h; y++) {
        uint8_t *row = dst_base + (size_t)y * dst_stride;
        uint32_t x = 0;
        for (; x + 4u <= w; x += 4u) {
            vst1q_u32((uint32_t *)(row + x * 4u), px);
        }
        for (; x < w; x++) {
            row[x * 4u + 0] = 0x0Bu;
            row[x * 4u + 1] = 0x0Fu;
            row[x * 4u + 2] = 0x14u;
            row[x * 4u + 3] = 0xFFu;
        }
    }
}

static bool wl_composite_into_target_locked(
    EntropicWlCtx *ctx, uint8_t *dst_vaddr, uint32_t dst_stride, uint32_t dst_w, uint32_t dst_h,
    bool *out_used_dmabuf
) {
    *out_used_dmabuf = false;
    bool any_drawn = false;

    /* Count mapped surfaces to skip clear when a single full-canvas opaque surface covers everything */
    int mapped_count = 0;
    bool single_covers = false;
    for (int ci = 0; ci < WL_MAX_CLIENTS; ci++) {
        WlClient *c = &ctx->clients[ci];
        if (!c->active) continue;
        for (int si = 0; si < WL_MAX_SURFACES; si++) {
            WlSurface *s = &c->surfaces[si];
            if (!s->in_use || !s->mapped || s->committed_buf_idx < 0 || s->committed_buf_idx >= WL_MAX_BUFFERS) continue;
            WlBuffer *b = &c->buffers[s->committed_buf_idx];
            if (!b->in_use || b->width <= 0 || b->height <= 0) continue;
            mapped_count++;
            if (mapped_count == 1 && s->layer_surf_id == 0 && s->xdg_popup_id == 0 &&
                s->x == 0 && s->y == 0 && (uint32_t)b->width >= dst_w && (uint32_t)b->height >= dst_h) {
                single_covers = true;
            }
        }
    }
    if (mapped_count == 0) return false;
    if (!single_covers || mapped_count > 1) {
        wl_fill_obsidian(dst_vaddr, dst_stride, dst_w, dst_h);
    }

    /* Z-order passes: 0 = toplevel/base windows, 1 = layer-shell panels/bars, 2 = xdg_popup menus */
    for (int pass = 0; pass < 3; pass++) {
        for (int ci = 0; ci < WL_MAX_CLIENTS; ci++) {
            WlClient *c = &ctx->clients[ci];
            if (!c->active) continue;
            for (int si = 0; si < WL_MAX_SURFACES; si++) {
                WlSurface *s = &c->surfaces[si];
                if (!s->in_use || !s->mapped || s->committed_buf_idx < 0 || s->committed_buf_idx >= WL_MAX_BUFFERS) continue;
                int role_pass = (s->xdg_popup_id != 0) ? 2 : (s->layer_surf_id != 0) ? 1 : 0;
                if (role_pass != pass) continue;

                WlBuffer *buf = &c->buffers[s->committed_buf_idx];
                if (!buf->in_use || buf->width <= 0 || buf->height <= 0 || buf->stride <= 0) continue;

                const uint8_t *src_ptr = NULL;
                void *dmabuf_map = NULL;
                size_t dmabuf_map_len = 0;
                uint32_t src_stride = (uint32_t)buf->stride;

                if (!buf->is_dmabuf) {
                    if (buf->pool_idx < 0 || buf->pool_idx >= WL_MAX_SHM_POOLS) continue;
                    WlShmPool *pool = &c->pools[buf->pool_idx];
                    if (!pool->in_use || !pool->base) continue;
                    size_t need = (size_t)buf->offset + (size_t)src_stride * (size_t)buf->height;
                    if (need > pool->size) continue;
                    src_ptr = (const uint8_t *)pool->base + buf->offset;
                } else {
                    if (buf->dmabuf_fd < 0 || buf->offset < 0) continue;
                    size_t row_bytes = 0;
                    if (src_stride > 0 && (size_t)buf->height > SIZE_MAX / (size_t)src_stride) continue;
                    row_bytes = (size_t)src_stride * (size_t)buf->height;
                    if ((size_t)buf->offset > SIZE_MAX - row_bytes) continue;
                    dmabuf_map_len = (size_t)buf->offset + row_bytes;
                    if (dmabuf_map_len == 0) continue;
                    struct stat st;
                    if (fstat(buf->dmabuf_fd, &st) != 0 || st.st_size < 0 || (size_t)st.st_size < dmabuf_map_len) continue;
                    dmabuf_map = mmap(NULL, dmabuf_map_len, PROT_READ, MAP_SHARED, buf->dmabuf_fd, 0);
                    if (dmabuf_map == MAP_FAILED) continue;
                    src_ptr = (const uint8_t *)dmabuf_map + buf->offset;
                    *out_used_dmabuf = true;
                }

                bool has_alpha = (pass > 0) &&
                    (buf->format == WL_SHM_FMT_ARGB8888 || buf->format == DRM_FORMAT_ARGB8888);
                wl_neon_blit_rect(
                    dst_vaddr, dst_stride, dst_w, dst_h,
                    src_ptr, src_stride, (uint32_t)buf->width, (uint32_t)buf->height,
                    s->x, s->y, has_alpha
                );
                any_drawn = true;

                if (dmabuf_map && dmabuf_map != MAP_FAILED) {
                    munmap(dmabuf_map, dmabuf_map_len);
                }
            }
        }
    }
    return any_drawn;
}

static void wl_composite_scene_locked(EntropicWlCtx *ctx) {
    if (atomic_load_explicit(&ctx->paused, memory_order_relaxed)) return;
    if (!ctx->desktop_sc && !ctx->anw) return;

    /* Determine composite canvas size: use surface_w x surface_h when multi-surface, else match sole surface */
    uint32_t mapped_count = 0;
    uint32_t sole_w = 0, sole_h = 0;
    for (int ci = 0; ci < WL_MAX_CLIENTS; ci++) {
        WlClient *c = &ctx->clients[ci];
        if (!c->active) continue;
        for (int si = 0; si < WL_MAX_SURFACES; si++) {
            WlSurface *s = &c->surfaces[si];
            if (s->in_use && s->mapped && s->w > 0 && s->h > 0) {
                mapped_count++;
                if (mapped_count == 1) { sole_w = (uint32_t)s->w; sole_h = (uint32_t)s->h; }
            }
        }
    }
    if (mapped_count == 0) return;

    uint32_t w = (mapped_count == 1 && sole_w > 0 && sole_h > 0)
        ? sole_w
        : ((ctx->surface_w > 0) ? (uint32_t)ctx->surface_w : sole_w);
    uint32_t h = (mapped_count == 1 && sole_w > 0 && sole_h > 0)
        ? sole_h
        : ((ctx->surface_h > 0) ? (uint32_t)ctx->surface_h : sole_h);
    if (w == 0 || h == 0) return;

    ctx->fb_w = w;
    ctx->fb_h = h;

    bool used_dmabuf = false;
    if (ctx->desktop_sc && wl_ensure_ahb_locked(ctx, w, h)) {
        int slot = (ctx->active_slot + 1) % WL_AHB_SLOTS;
        AHardwareBuffer *ahb = ctx->ahb[slot];
        void *dst_vaddr = NULL;
        if (AHardwareBuffer_lock(ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, &dst_vaddr) == 0 && dst_vaddr) {
            bool ok = wl_composite_into_target_locked(ctx, (uint8_t *)dst_vaddr, ctx->ahb_stride[slot] * 4u, w, h, &used_dmabuf);
            int fence = -1;
            AHardwareBuffer_unlock(ahb, &fence);
            if (ok) {
                ARect src_rect = { 0, 0, (int32_t)w, (int32_t)h };
                int32_t sw = (ctx->surface_w > 0) ? ctx->surface_w : (int32_t)w;
                int32_t sh = (ctx->surface_h > 0) ? ctx->surface_h : (int32_t)h;
                ARect dst_rect = { 0, 0, sw, sh };

                ASurfaceTransaction *tx = ASurfaceTransaction_create();
                ASurfaceTransaction_setBuffer(tx, ctx->desktop_sc, ahb, fence);
                ASurfaceTransaction_setBufferTransparency(tx, ctx->desktop_sc, ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE);
                ASurfaceTransaction_setDamageRegion(tx, ctx->desktop_sc, NULL, 0);
                ASurfaceTransaction_setGeometry(tx, ctx->desktop_sc, &src_rect, &dst_rect, 0);
                ASurfaceTransaction_setVisibility(tx, ctx->desktop_sc, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
                ASurfaceTransaction_apply(tx);
                ASurfaceTransaction_delete(tx);

                ctx->active_slot = slot;
                atomic_store_explicit(&ctx->transport_mode, used_dmabuf ? 2 : 1, memory_order_relaxed);
                atomic_store_explicit(&ctx->hwc_mode, used_dmabuf ? HWC_MODE_VK_DMABUF : HWC_MODE_ASURFACE, memory_order_release);
                atomic_fetch_add_explicit(&ctx->frame_seq, 1ull, memory_order_release);
            } else if (fence >= 0) {
                close(fence);
            }
        }
    } else if (ctx->anw) {
        ANativeWindow_setBuffersGeometry(ctx->anw, (int32_t)w, (int32_t)h, AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM);
        ANativeWindow_Buffer nb;
        if (ANativeWindow_lock(ctx->anw, &nb, NULL) == 0 && nb.bits) {
            uint32_t cw = (w < (uint32_t)nb.width) ? w : (uint32_t)nb.width;
            uint32_t ch = (h < (uint32_t)nb.height) ? h : (uint32_t)nb.height;
            bool ok = wl_composite_into_target_locked(ctx, (uint8_t *)nb.bits, (uint32_t)nb.stride * 4u, cw, ch, &used_dmabuf);
            ANativeWindow_unlockAndPost(ctx->anw);
            if (ok) {
                atomic_store_explicit(&ctx->transport_mode, used_dmabuf ? 2 : 1, memory_order_relaxed);
                atomic_store_explicit(&ctx->hwc_mode, HWC_MODE_ANW_DIRECT, memory_order_release);
                atomic_fetch_add_explicit(&ctx->frame_seq, 1ull, memory_order_release);
            }
        }
    }
}

/* ==================== CLIENT CLEANUP & PROTOCOL DISPATCH ==================== */
static void wl_close_client(WlClient *c) {
    if (!c->active) return;
    if (c->fd >= 0) { close(c->fd); c->fd = -1; }
    while (c->rx_fd_head != c->rx_fd_tail) {
        int f = wl_pop_fd(c);
        if (f >= 0) close(f);
    }
    for (int i = 0; i < WL_MAX_SHM_POOLS; i++) {
        if (c->pools[i].in_use) {
            if (c->pools[i].base && c->pools[i].size > 0) munmap(c->pools[i].base, c->pools[i].size);
            if (c->pools[i].fd >= 0) close(c->pools[i].fd);
        }
    }
    for (int i = 0; i < WL_MAX_BUFFERS; i++) {
        if (c->buffers[i].in_use && c->buffers[i].dmabuf_fd >= 0) close(c->buffers[i].dmabuf_fd);
    }
    for (int i = 0; i < 16; i++) {
        if (c->dmabuf_params[i].in_use && c->dmabuf_params[i].fd >= 0) close(c->dmabuf_params[i].fd);
    }
    memset(c, 0, sizeof(*c));
    c->fd = -1;
}

static void wl_dispatch_packet(EntropicWlCtx *ctx, WlClient *c, uint32_t obj_id, uint16_t op, const uint32_t *args, size_t nwords) {
    WlObj *o = wl_find_obj(c, obj_id);
    if (!o) return;

    switch (o->kind) {
        case OBJ_DISPLAY:
            if (op == 0 && nwords >= 1) { /* sync(callback) */
                uint32_t cb = args[0];
                uint32_t p[1] = { ++c->next_serial };
                wl_send_msg(c, cb, 0 /* wl_callback::done */, p, 1, -1);
                uint32_t dp[1] = { cb };
                wl_send_msg(c, 1u, 1 /* delete_id */, dp, 1, -1);
            } else if (op == 1 && nwords >= 1) { /* get_registry(reg) */
                uint32_t reg = args[0];
                wl_add_obj(c, reg, OBJ_REGISTRY, 0);
                wl_send_global(c, reg, GLOB_COMPOSITOR,    "wl_compositor", 4);
                wl_send_global(c, reg, GLOB_SHM,           "wl_shm", 1);
                wl_send_global(c, reg, GLOB_XDG_WM_BASE,   "xdg_wm_base", 2);
                wl_send_global(c, reg, GLOB_SEAT,          "wl_seat", 5);
                wl_send_global(c, reg, GLOB_OUTPUT,        "wl_output", 3);
                wl_send_global(c, reg, GLOB_SUBCOMPOSITOR, "wl_subcompositor", 1);
                wl_send_global(c, reg, GLOB_DATA_DEV_MGR,  "wl_data_device_manager", 3);
                wl_send_global(c, reg, GLOB_LAYER_SHELL,   "zwlr_layer_shell_v1", 4);
                if (ctx->vk_caps & 2) {
                    wl_send_global(c, reg, GLOB_DMABUF, "zwp_linux_dmabuf_v1", 3);
                }
            }
            break;

        case OBJ_REGISTRY:
            if (op == 0 && nwords >= 4) { /* bind(name, iface_str, version, new_id) */
                uint32_t gname = args[0];
                uint32_t slen = args[1];
                size_t swords = (slen + 3u) / 4u;
                if (2u + swords + 2u > nwords) break;
                uint32_t new_id = args[2u + swords + 1u];
                switch (gname) {
                    case GLOB_COMPOSITOR:    wl_add_obj(c, new_id, OBJ_COMPOSITOR, 0); break;
                    case GLOB_SHM:
                        wl_add_obj(c, new_id, OBJ_SHM, 0);
                        {
                            uint32_t f0[1] = { WL_SHM_FMT_ARGB8888 };
                            uint32_t f1[1] = { WL_SHM_FMT_XRGB8888 };
                            wl_send_msg(c, new_id, 0 /* format */, f0, 1, -1);
                            wl_send_msg(c, new_id, 0 /* format */, f1, 1, -1);
                        }
                        break;
                    case GLOB_XDG_WM_BASE:   wl_add_obj(c, new_id, OBJ_XDG_WM_BASE, 0); break;
                    case GLOB_SEAT:
                        wl_add_obj(c, new_id, OBJ_SEAT, 0);
                        {
                            uint32_t caps[1] = { 7u /* pointer|keyboard|touch */ };
                            wl_send_msg(c, new_id, 0 /* capabilities */, caps, 1, -1);
                            uint32_t nm[8];
                            size_t nw = wl_put_str(nm, "seat0");
                            wl_send_msg(c, new_id, 1 /* name */, nm, nw, -1);
                        }
                        break;
                    case GLOB_OUTPUT:
                        wl_add_obj(c, new_id, OBJ_OUTPUT, 0);
                        c->output_id = new_id;
                        wl_send_output_state(ctx, c, new_id);
                        break;
                    case GLOB_DMABUF:
                        wl_add_obj(c, new_id, OBJ_DMABUF, 0);
                        {
                            /* format + linear modifier events (opcode 0=format, 1=modifier) */
                            uint32_t fmts[2] = { DRM_FORMAT_XRGB8888, DRM_FORMAT_ARGB8888 };
                            for (int i = 0; i < 2; i++) {
                                uint32_t fp[1] = { fmts[i] };
                                wl_send_msg(c, new_id, 0, fp, 1, -1);
                                uint32_t mp[3] = { fmts[i], 0u, 0u /* DRM_FORMAT_MOD_LINEAR */ };
                                wl_send_msg(c, new_id, 1, mp, 3, -1);
                            }
                        }
                        break;
                    case GLOB_SUBCOMPOSITOR: wl_add_obj(c, new_id, OBJ_SUBCOMPOSITOR, 0); break;
                    case GLOB_DATA_DEV_MGR:  wl_add_obj(c, new_id, OBJ_DATA_DEV_MGR, 0); break;
                    case GLOB_LAYER_SHELL:   wl_add_obj(c, new_id, OBJ_LAYER_SHELL, 0); break;
                    default: break;
                }
            }
            break;

        case OBJ_COMPOSITOR:
            if (op == 0 && nwords >= 1) { /* create_surface */
                int idx = -1;
                for (int i = 0; i < WL_MAX_SURFACES; i++) if (!c->surfaces[i].in_use) { idx = i; break; }
                if (idx >= 0) {
                    memset(&c->surfaces[idx], 0, sizeof(c->surfaces[idx]));
                    c->surfaces[idx].in_use = true;
                    c->surfaces[idx].obj_id = args[0];
                    c->surfaces[idx].pending_buf_idx = -1;
                    c->surfaces[idx].committed_buf_idx = -1;
                    wl_add_obj(c, args[0], OBJ_SURFACE, idx);
                    c->focused_surf_id = args[0];
                    c->pointer_entered = false;
                    c->kbd_entered = false;
                }
            } else if (op == 1 && nwords >= 1) { /* create_region */
                wl_add_obj(c, args[0], OBJ_REGION, 0);
            }
            break;

        case OBJ_SHM:
            if (op == 0 && nwords >= 2) { /* create_pool(id, size) + fd */
                int fd = wl_pop_fd(c);
                uint32_t pid = args[0];
                size_t sz = (size_t)args[1];
                size_t max_pool = atomic_load_explicit(&ctx->vram_budget_bytes, memory_order_acquire) / 2u;
                if (max_pool < 64u * 1024u * 1024u) max_pool = 64u * 1024u * 1024u;
                if (max_pool > 1024u * 1024u * 1024u) max_pool = 1024u * 1024u * 1024u;
                int idx = -1;
                for (int i = 0; i < WL_MAX_SHM_POOLS; i++) if (!c->pools[i].in_use) { idx = i; break; }
                if (idx >= 0 && fd >= 0 && sz > 0 && sz <= max_pool) {
                    void *m = mmap(NULL, sz, PROT_READ, MAP_SHARED, fd, 0);
                    if (m != MAP_FAILED) {
                        c->pools[idx].in_use = true;
                        c->pools[idx].obj_id = pid;
                        c->pools[idx].fd = fd;
                        c->pools[idx].base = m;
                        c->pools[idx].size = sz;
                        if (!wl_add_obj(c, pid, OBJ_SHM_POOL, idx)) {
                            munmap(m, sz);
                            close(fd);
                            memset(&c->pools[idx], 0, sizeof(c->pools[idx]));
                            c->pools[idx].fd = -1;
                        }
                    } else {
                        close(fd);
                    }
                } else if (fd >= 0) {
                    close(fd);
                }
            }
            break;

        case OBJ_SHM_POOL:
            if (op == 0 && nwords >= 6) { /* create_buffer(id, off, w, h, stride, fmt) */
                int bidx = -1;
                for (int i = 0; i < WL_MAX_BUFFERS; i++) if (!c->buffers[i].in_use) { bidx = i; break; }
                if (bidx >= 0) {
                    WlBuffer *b = &c->buffers[bidx];
                    memset(b, 0, sizeof(*b));
                    b->in_use = true;
                    b->obj_id = args[0];
                    b->is_dmabuf = false;
                    b->pool_idx = o->aux;
                    b->dmabuf_fd = -1;
                    b->offset = args[1];
                    b->width = (int32_t)args[2];
                    b->height = (int32_t)args[3];
                    b->stride = (int32_t)args[4];
                    b->format = args[5];
                    if (!wl_add_obj(c, args[0], OBJ_BUFFER, bidx)) {
                        b->in_use = false;
                    }
                }
            } else if (op == 1) { /* destroy */
                if (o->aux >= 0 && o->aux < WL_MAX_SHM_POOLS) {
                    WlShmPool *p = &c->pools[o->aux];
                    if (p->base && p->size > 0) munmap(p->base, p->size);
                    if (p->fd >= 0) close(p->fd);
                    memset(p, 0, sizeof(*p));
                    p->fd = -1;
                }
                wl_del_obj(c, obj_id);
            } else if (op == 2 && nwords >= 1) { /* resize */
                if (o->aux >= 0 && o->aux < WL_MAX_SHM_POOLS) {
                    WlShmPool *p = &c->pools[o->aux];
                    size_t nsz = (size_t)args[0];
                    size_t max_pool = atomic_load_explicit(&ctx->vram_budget_bytes, memory_order_acquire) / 2u;
                    if (max_pool < 64u * 1024u * 1024u) max_pool = 64u * 1024u * 1024u;
                    if (max_pool > 1024u * 1024u * 1024u) max_pool = 1024u * 1024u * 1024u;
                    if (p->in_use && p->fd >= 0 && nsz > p->size && nsz <= max_pool) {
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
            if (op == 1 && nwords >= 1) { /* create_params(id) */
                int idx = -1;
                for (int i = 0; i < 16; i++) if (!c->dmabuf_params[i].in_use) { idx = i; break; }
                if (idx >= 0) {
                    c->dmabuf_params[idx].in_use = true;
                    c->dmabuf_params[idx].obj_id = args[0];
                    c->dmabuf_params[idx].fd = -1;
                    c->dmabuf_params[idx].offset = 0;
                    c->dmabuf_params[idx].stride = 0;
                    wl_add_obj(c, args[0], OBJ_DMABUF_PARAMS, idx);
                }
            } else if (op == 0) {
                wl_del_obj(c, obj_id);
            }
            break;

        case OBJ_DMABUF_PARAMS:
            if (op == 1 && nwords >= 5) { /* add(plane_idx, offset, stride, mod_hi, mod_lo) + fd */
                int fd = wl_pop_fd(c);
                if (o->aux >= 0 && o->aux < 16 && args[0] == 0) {
                    if (c->dmabuf_params[o->aux].fd >= 0) close(c->dmabuf_params[o->aux].fd);
                    c->dmabuf_params[o->aux].fd = fd;
                    c->dmabuf_params[o->aux].offset = (int32_t)args[1];
                    c->dmabuf_params[o->aux].stride = (int32_t)args[2];
                } else if (fd >= 0) {
                    close(fd);
                }
            } else if (op == 2 && nwords >= 4) { /* create(w, h, fmt, flags) -> created(new_id) or failed */
                int bidx = -1;
                for (int i = 0; i < WL_MAX_BUFFERS; i++) if (!c->buffers[i].in_use) { bidx = i; break; }
                if (bidx >= 0 && o->aux >= 0 && o->aux < 16 && c->dmabuf_params[o->aux].fd >= 0) {
                    uint32_t new_id = 0xFF000000u + (++c->next_server_id);
                    WlBuffer *b = &c->buffers[bidx];
                    memset(b, 0, sizeof(*b));
                    b->in_use = true;
                    b->obj_id = new_id;
                    b->is_dmabuf = true;
                    b->pool_idx = -1;
                    b->dmabuf_fd = c->dmabuf_params[o->aux].fd;
                    c->dmabuf_params[o->aux].fd = -1;
                    b->offset = (uint32_t)c->dmabuf_params[o->aux].offset;
                    b->stride = c->dmabuf_params[o->aux].stride;
                    b->width = (int32_t)args[0];
                    b->height = (int32_t)args[1];
                    b->format = args[2];
                    if (wl_add_obj(c, new_id, OBJ_BUFFER, bidx)) {
                        uint32_t cp[1] = { new_id };
                        wl_send_msg(c, obj_id, 0 /* created */, cp, 1, -1);
                    } else {
                        if (b->dmabuf_fd >= 0) close(b->dmabuf_fd);
                        b->in_use = false;
                        b->dmabuf_fd = -1;
                        wl_send_msg(c, obj_id, 1 /* failed */, NULL, 0, -1);
                    }
                } else {
                    wl_send_msg(c, obj_id, 1 /* failed */, NULL, 0, -1);
                }
            } else if (op == 3 && nwords >= 5) { /* create_immed(buf_id, w, h, fmt, flags) */
                int bidx = -1;
                for (int i = 0; i < WL_MAX_BUFFERS; i++) if (!c->buffers[i].in_use) { bidx = i; break; }
                if (bidx >= 0 && o->aux >= 0 && o->aux < 16 && c->dmabuf_params[o->aux].fd >= 0) {
                    WlBuffer *b = &c->buffers[bidx];
                    memset(b, 0, sizeof(*b));
                    b->in_use = true;
                    b->obj_id = args[0];
                    b->is_dmabuf = true;
                    b->pool_idx = -1;
                    b->dmabuf_fd = c->dmabuf_params[o->aux].fd;
                    c->dmabuf_params[o->aux].fd = -1;
                    b->offset = (uint32_t)c->dmabuf_params[o->aux].offset;
                    b->stride = c->dmabuf_params[o->aux].stride;
                    b->width = (int32_t)args[1];
                    b->height = (int32_t)args[2];
                    b->format = args[3];
                    if (!wl_add_obj(c, args[0], OBJ_BUFFER, bidx)) {
                        if (b->dmabuf_fd >= 0) close(b->dmabuf_fd);
                        b->dmabuf_fd = -1;
                        b->in_use = false;
                    }
                }
            } else if (op == 0) { /* destroy */
                if (o->aux >= 0 && o->aux < 16) {
                    if (c->dmabuf_params[o->aux].fd >= 0) close(c->dmabuf_params[o->aux].fd);
                    c->dmabuf_params[o->aux].in_use = false;
                }
                wl_del_obj(c, obj_id);
            }
            break;

        case OBJ_BUFFER:
            if (op == 0) { /* destroy */
                if (o->aux >= 0 && o->aux < WL_MAX_BUFFERS) {
                    if (c->buffers[o->aux].dmabuf_fd >= 0) close(c->buffers[o->aux].dmabuf_fd);
                    c->buffers[o->aux].in_use = false;
                    c->buffers[o->aux].dmabuf_fd = -1;
                }
                wl_del_obj(c, obj_id);
            }
            break;

        case OBJ_SURFACE:
            if (o->aux < 0 || o->aux >= WL_MAX_SURFACES) break;
            {
                WlSurface *s = &c->surfaces[o->aux];
                if (op == 0) { /* destroy */
                    bool was_mapped = s->mapped;
                    s->in_use = false;
                    s->mapped = false;
                    s->pending_buf_idx = -1;
                    s->committed_buf_idx = -1;
                    if (c->focused_surf_id == obj_id) {
                        c->focused_surf_id = 0;
                        c->pointer_entered = false;
                        c->kbd_entered = false;
                        for (int si = 0; si < WL_MAX_SURFACES; si++) {
                            if (c->surfaces[si].in_use && c->surfaces[si].mapped) {
                                c->focused_surf_id = c->surfaces[si].obj_id;
                                break;
                            }
                        }
                    }
                    wl_del_obj(c, obj_id);
                    if (was_mapped) wl_composite_scene_locked(ctx);
                } else if (op == 1 && nwords >= 3) { /* attach(buf_id, x, y) */
                    uint32_t bid = args[0];
                    if (bid == 0) {
                        s->pending_buf_idx = -1;
                    } else {
                        WlObj *bo = wl_find_obj(c, bid);
                        if (bo && bo->kind == OBJ_BUFFER) {
                            s->pending_buf_idx = bo->aux;
                            if (s->xdg_popup_id != 0 || s->layer_surf_id != 0) {
                                s->x += (int32_t)args[1];
                                s->y += (int32_t)args[2];
                            }
                        }
                    }
                } else if (op == 3 && nwords >= 1) { /* frame(callback_id) */
                    s->pending_cb_id = args[0];
                    wl_add_obj(c, args[0], OBJ_CALLBACK, o->aux);
                } else if (op == 6) { /* commit */
                    if (s->xdg_toplevel_id != 0 && !s->configured) {
                        wl_send_toplevel_configure(ctx, c, s);
                    }
                    if (s->pending_buf_idx >= 0 && s->pending_buf_idx < WL_MAX_BUFFERS) {
                        WlBuffer *b = &c->buffers[s->pending_buf_idx];
                        s->committed_buf_idx = s->pending_buf_idx;
                        s->mapped = true;
                        s->w = b->width;
                        s->h = b->height;
                        wl_composite_scene_locked(ctx);
                        wl_send_msg(c, b->obj_id, 0 /* wl_buffer::release */, NULL, 0, -1);
                    } else if (s->pending_buf_idx == -1 && s->mapped) {
                        s->mapped = false;
                        s->committed_buf_idx = -1;
                        wl_composite_scene_locked(ctx);
                    }
                    if (s->pending_cb_id != 0) {
                        uint32_t cb = s->pending_cb_id;
                        s->pending_cb_id = 0;
                        uint32_t ts[1] = { wl_now_ms() };
                        wl_send_msg(c, cb, 0 /* wl_callback::done */, ts, 1, -1);
                        wl_del_obj(c, cb);
                    }
                }
            }
            break;

        case OBJ_XDG_WM_BASE:
            if (op == 0) wl_del_obj(c, obj_id);
            else if (op == 1 && nwords >= 1) { /* create_positioner(id) */
                wl_add_obj(c, args[0], OBJ_XDG_POSITIONER, 0);
            } else if (op == 2 && nwords >= 2) { /* get_xdg_surface(id, wl_surface_id) */
                WlObj *so = wl_find_obj(c, args[1]);
                if (so && so->kind == OBJ_SURFACE) {
                    c->surfaces[so->aux].xdg_surf_id = args[0];
                    wl_add_obj(c, args[0], OBJ_XDG_SURFACE, so->aux);
                }
            }
            break;

        case OBJ_XDG_SURFACE:
            if (op == 0) wl_del_obj(c, obj_id);
            else if (op == 1 && nwords >= 1) { /* get_toplevel(id) */
                if (o->aux >= 0 && o->aux < WL_MAX_SURFACES) {
                    c->surfaces[o->aux].xdg_toplevel_id = args[0];
                    wl_add_obj(c, args[0], OBJ_XDG_TOPLEVEL, o->aux);
                    wl_send_toplevel_configure(ctx, c, &c->surfaces[o->aux]);
                }
            } else if (op == 2 && nwords >= 1) { /* get_popup(id, parent, positioner) */
                if (o->aux >= 0 && o->aux < WL_MAX_SURFACES) {
                    c->surfaces[o->aux].xdg_popup_id = args[0];
                    c->surfaces[o->aux].x = ctx->ptr_x;
                    c->surfaces[o->aux].y = ctx->ptr_y;
                    wl_add_obj(c, args[0], OBJ_XDG_POPUP, o->aux);
                    uint32_t pp[4] = { (uint32_t)ctx->ptr_x, (uint32_t)ctx->ptr_y, 240u, 200u };
                    wl_send_msg(c, args[0], 0 /* xdg_popup::configure */, pp, 4, -1);
                    uint32_t sp[1] = { ++c->next_serial };
                    wl_send_msg(c, obj_id, 0 /* xdg_surface::configure */, sp, 1, -1);
                } else {
                    wl_add_obj(c, args[0], OBJ_XDG_POPUP, o->aux);
                }
            }
            break;

        case OBJ_XDG_TOPLEVEL:
            if (op == 0) wl_del_obj(c, obj_id);
            break;

        case OBJ_SEAT:
            if (op == 0 && nwords >= 1) { /* get_pointer */
                c->pointer_id = args[0];
                wl_add_obj(c, args[0], OBJ_POINTER, 0);
            } else if (op == 1 && nwords >= 1) { /* get_keyboard */
                c->keyboard_id = args[0];
                wl_add_obj(c, args[0], OBJ_KEYBOARD, 0);
                int kfd = wl_create_memfd("entropic-xkb");
                if (kfd >= 0) {
                    size_t klen = sizeof(k_xkb_keymap);
                    ssize_t wr = write(kfd, k_xkb_keymap, klen);
                    if (wr == (ssize_t)klen) {
                        uint32_t kp[2] = { 1u /* xkb_v1 */, (uint32_t)klen };
                        wl_send_msg(c, args[0], 0 /* keymap */, kp, 2, kfd);
                    }
                    close(kfd);
                }
                uint32_t ri[2] = { 25u /* rate */, 400u /* delay */ };
                wl_send_msg(c, args[0], 5 /* repeat_info */, ri, 2, -1);
            } else if (op == 2 && nwords >= 1) { /* get_touch */
                c->touch_id = args[0];
                wl_add_obj(c, args[0], OBJ_TOUCH, 0);
            }
            break;

        case OBJ_LAYER_SHELL:
            if (op == 0 && nwords >= 2) { /* get_layer_surface(id, surface, ...) */
                WlObj *so = wl_find_obj(c, args[1]);
                if (so && so->kind == OBJ_SURFACE) {
                    c->surfaces[so->aux].layer_surf_id = args[0];
                    wl_add_obj(c, args[0], OBJ_LAYER_SURFACE, so->aux);
                    int32_t w = (ctx->surface_w > 0) ? ctx->surface_w : 1280;
                    uint32_t cfg[3] = { ++c->next_serial, (uint32_t)w, 32u };
                    wl_send_msg(c, args[0], 0 /* configure */, cfg, 3, -1);
                }
            }
            break;

        case OBJ_SUBCOMPOSITOR:
            if (op == 1 && nwords >= 1) wl_add_obj(c, args[0], OBJ_SUBSURFACE, 0);
            else if (op == 0) wl_del_obj(c, obj_id);
            break;

        case OBJ_DATA_DEV_MGR:
            if (op == 0 && nwords >= 1) wl_add_obj(c, args[0], OBJ_DATA_SOURCE, 0);
            else if (op == 1 && nwords >= 1) wl_add_obj(c, args[0], OBJ_DATA_DEVICE, 0);
            break;

        case OBJ_XDG_POSITIONER:
        case OBJ_REGION:
        case OBJ_POINTER:
        case OBJ_KEYBOARD:
        case OBJ_TOUCH:
        case OBJ_XDG_POPUP:
        case OBJ_SUBSURFACE:
        case OBJ_DATA_DEVICE:
        case OBJ_DATA_SOURCE:
        case OBJ_LAYER_SURFACE:
            if (op == 0) wl_del_obj(c, obj_id);
            break;

        default:
            break;
    }
}

static bool wl_pick_surface_locked(EntropicWlCtx *ctx, int32_t x, int32_t y, int *out_ci, int *out_si) {
    for (int pass = 2; pass >= 0; pass--) {
        for (int ci = WL_MAX_CLIENTS - 1; ci >= 0; ci--) {
            WlClient *c = &ctx->clients[ci];
            if (!c->active) continue;
            for (int si = WL_MAX_SURFACES - 1; si >= 0; si--) {
                WlSurface *s = &c->surfaces[si];
                if (!s->in_use || !s->mapped || s->w <= 0 || s->h <= 0) continue;
                int rp = (s->xdg_popup_id != 0) ? 2 : (s->layer_surf_id != 0) ? 1 : 0;
                if (rp != pass) continue;
                if (x >= s->x && y >= s->y && x < s->x + s->w && y < s->y + s->h) {
                    *out_ci = ci;
                    *out_si = si;
                    return true;
                }
            }
        }
    }
    return false;
}

static void wl_flush_inputs_to_clients_locked(EntropicWlCtx *ctx) {
    if (ctx->pending_resize_notify || ctx->pending_pause_notify) {
        for (int i = 0; i < WL_MAX_CLIENTS; i++) {
            WlClient *c = &ctx->clients[i];
            if (!c->active) continue;
            if (ctx->pending_resize_notify && c->output_id != 0) {
                wl_send_output_state(ctx, c, c->output_id);
            }
            for (int si = 0; si < WL_MAX_SURFACES; si++) {
                if (c->surfaces[si].in_use && c->surfaces[si].xdg_toplevel_id != 0) {
                    wl_send_toplevel_configure(ctx, c, &c->surfaces[si]);
                }
            }
        }
        ctx->pending_resize_notify = false;
        ctx->pending_pause_notify = false;
    }

    while (ctx->in_head != ctx->in_tail) {
        uint32_t type = ctx->in_q[ctx->in_head].type;
        int32_t a = ctx->in_q[ctx->in_head].a;
        int32_t b = ctx->in_q[ctx->in_head].b;
        ctx->in_head = (ctx->in_head + 1u) % 128u;

        uint32_t ts = wl_now_ms();
        uint32_t evdev = 0u;
        bool mods_changed = false;
        if (type == IN_KEY_EVENT) {
            evdev = (a >= 8) ? (uint32_t)(a - 8) : (uint32_t)a;
            uint32_t old_dep = ctx->kbd_mods;
            uint32_t old_lck = ctx->kbd_mods_locked;
            uint32_t bit = 0u;
            if (evdev == 42u || evdev == 54u) bit = 0x01u;       /* Shift */
            else if (evdev == 29u || evdev == 97u) bit = 0x04u;  /* Control */
            else if (evdev == 56u || evdev == 100u) bit = 0x08u; /* Alt / Mod1 */
            else if (evdev == 125u || evdev == 126u) bit = 0x40u;/* Super / Mod4 */
            if (bit != 0u) {
                if (b != 0) ctx->kbd_mods |= bit;
                else ctx->kbd_mods &= ~bit;
            } else if (evdev == 58u && b != 0) {
                ctx->kbd_mods_locked ^= 0x02u; /* CapsLock */
            }
            mods_changed = (ctx->kbd_mods != old_dep) || (ctx->kbd_mods_locked != old_lck);
        }

        if (type == IN_MOUSE_MOVE || type == IN_MOUSE_BUTTON) {
            if (type == IN_MOUSE_MOVE) { ctx->ptr_x = a; ctx->ptr_y = b; }
            int pci = -1, psi = -1;
            if (!wl_pick_surface_locked(ctx, ctx->ptr_x, ctx->ptr_y, &pci, &psi)) {
                for (int i = 0; i < WL_MAX_CLIENTS; i++) {
                    WlClient *fc = &ctx->clients[i];
                    if (fc->active && fc->pointer_id != 0 && fc->focused_surf_id != 0) { pci = i; break; }
                }
            }
            WlSurface *ps = (pci >= 0 && psi >= 0) ? &ctx->clients[pci].surfaces[psi] : NULL;
            uint32_t psid = ps ? ps->obj_id : (pci >= 0 ? ctx->clients[pci].focused_surf_id : 0u);
            int32_t sx = ps ? ps->x : 0;
            int32_t sy = ps ? ps->y : 0;

            int old = ctx->ptr_client - 1;
            if (old >= 0 && old < WL_MAX_CLIENTS && (old != pci || ctx->clients[old].ptr_surf_id != psid)) {
                WlClient *oc = &ctx->clients[old];
                if (oc->active && oc->pointer_entered && oc->pointer_id != 0 && oc->ptr_surf_id != 0) {
                    uint32_t lp[2] = { ++oc->next_serial, oc->ptr_surf_id };
                    wl_send_msg(oc, oc->pointer_id, 1 /* leave */, lp, 2, -1);
                    wl_send_msg(oc, oc->pointer_id, 5 /* frame */, NULL, 0, -1);
                }
                oc->pointer_entered = false;
                oc->ptr_surf_id = 0;
            }
            ctx->ptr_client = (pci >= 0) ? pci + 1 : 0;
            if (pci < 0 || psid == 0u) continue;
            WlClient *c = &ctx->clients[pci];

            if (type == IN_MOUSE_BUTTON && b != 0 && a >= 1 && a <= 3) {
                int oldk = ctx->kbd_client - 1;
                if (oldk != pci || c->focused_surf_id != psid) {
                    if (oldk >= 0 && oldk < WL_MAX_CLIENTS) {
                        WlClient *ok = &ctx->clients[oldk];
                        if (ok->active && ok->kbd_entered && ok->keyboard_id != 0 && ok->focused_surf_id != 0) {
                            uint32_t lp[2] = { ++ok->next_serial, ok->focused_surf_id };
                            wl_send_msg(ok, ok->keyboard_id, 2 /* leave */, lp, 2, -1);
                        }
                        if (ok->active) ok->kbd_entered = false;
                    }
                    c->kbd_entered = false;
                }
                ctx->kbd_client = pci + 1;
                c->focused_surf_id = psid;
            }

            if (c->pointer_id == 0) continue;
            int32_t lx = a, ly = b;
            if (type == IN_MOUSE_BUTTON) { lx = ctx->ptr_x; ly = ctx->ptr_y; }
            lx -= sx; ly -= sy;
            uint32_t fx = (uint32_t)(lx * 256), fy = (uint32_t)(ly * 256);
            if (!c->pointer_entered) {
                uint32_t ep[4] = { ++c->next_serial, psid, fx, fy };
                wl_send_msg(c, c->pointer_id, 0 /* enter */, ep, 4, -1);
                c->pointer_entered = true;
                c->ptr_surf_id = psid;
            }
            if (type == IN_MOUSE_MOVE) {
                uint32_t mp[3] = { ts, fx, fy };
                wl_send_msg(c, c->pointer_id, 2 /* motion */, mp, 3, -1);
                wl_send_msg(c, c->pointer_id, 5 /* frame */, NULL, 0, -1);
            } else if (a == 4 || a == 5) {
                if (b != 0) {
                    int32_t val = (a == 4) ? -(15 << 8) : (15 << 8);
                    uint32_t ap[3] = { ts, 0u /* vertical */, (uint32_t)val };
                    wl_send_msg(c, c->pointer_id, 4 /* axis */, ap, 3, -1);
                    wl_send_msg(c, c->pointer_id, 5 /* frame */, NULL, 0, -1);
                }
            } else {
                uint32_t btn = (a == 3) ? 0x111u /* BTN_RIGHT */ : (a == 2) ? 0x112u /* BTN_MIDDLE */ : 0x110u /* BTN_LEFT */;
                uint32_t bp[4] = { ++c->next_serial, ts, btn, (uint32_t)(b ? 1u : 0u) };
                wl_send_msg(c, c->pointer_id, 3 /* button */, bp, 4, -1);
                wl_send_msg(c, c->pointer_id, 5 /* frame */, NULL, 0, -1);
            }
        } else if (type == IN_KEY_EVENT) {
            int kci = ctx->kbd_client - 1;
            if (kci < 0 || kci >= WL_MAX_CLIENTS || !ctx->clients[kci].active ||
                ctx->clients[kci].keyboard_id == 0 || ctx->clients[kci].focused_surf_id == 0) {
                kci = -1;
                for (int i = 0; i < WL_MAX_CLIENTS; i++) {
                    WlClient *fc = &ctx->clients[i];
                    if (fc->active && fc->keyboard_id != 0 && fc->focused_surf_id != 0) { kci = i; break; }
                }
                ctx->kbd_client = (kci >= 0) ? kci + 1 : 0;
            }
            if (kci < 0) continue;
            WlClient *c = &ctx->clients[kci];
            if (!c->kbd_entered) {
                uint32_t ep[3] = { ++c->next_serial, c->focused_surf_id, 0u };
                wl_send_msg(c, c->keyboard_id, 1 /* enter */, ep, 3, -1);
                uint32_t modp[5] = { ++c->next_serial, ctx->kbd_mods, 0u, ctx->kbd_mods_locked, 0u };
                wl_send_msg(c, c->keyboard_id, 4 /* modifiers */, modp, 5, -1);
                c->kbd_entered = true;
            }
            uint32_t kp[4] = { ++c->next_serial, ts, evdev, (uint32_t)(b ? 1u : 0u) };
            wl_send_msg(c, c->keyboard_id, 3 /* key */, kp, 4, -1);
            if (mods_changed) {
                uint32_t modp[5] = { ++c->next_serial, ctx->kbd_mods, 0u, ctx->kbd_mods_locked, 0u };
                wl_send_msg(c, c->keyboard_id, 4 /* modifiers */, modp, 5, -1);
            }
        }
    }
}

static void wl_process_client_rx(EntropicWlCtx *ctx, WlClient *c) {
    while (c->rx_len >= 8u) {
        uint32_t obj_id, hdr;
        memcpy(&obj_id, c->rx, 4);
        memcpy(&hdr, c->rx + 4, 4);
        uint32_t size = (hdr >> 16) & 0xFFFFu;
        uint16_t op = (uint16_t)(hdr & 0xFFFFu);
        if (size < 8u || (size & 3u) != 0u || size > WL_RECV_BUF_CAP) {
            wl_close_client(c);
            return;
        }
        if (c->rx_len < size) break;

        uint32_t args[256];
        size_t nwords = (size - 8u) / 4u;
        if (nwords <= 256u) {
            if (nwords > 0) memcpy(args, c->rx + 8, nwords * 4u);
            wl_dispatch_packet(ctx, c, obj_id, op, args, nwords);
        }
        size_t rem = c->rx_len - size;
        if (rem > 0) memmove(c->rx, c->rx + size, rem);
        c->rx_len = rem;
        if (!c->active) return;
    }
}

static int wl_bind_socket(const char *path) {
    unlink(path);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un sun;
    memset(&sun, 0, sizeof(sun));
    sun.sun_family = AF_UNIX;
    snprintf(sun.sun_path, sizeof(sun.sun_path), "%s", path);
    if (bind(fd, (struct sockaddr *)&sun, sizeof(sun)) != 0 || listen(fd, 8) != 0) {
        close(fd);
        return -1;
    }
    chmod(path, 0666);
    return fd;
}

static void *wl_worker_main(void *arg) {
    EntropicWlCtx *ctx = (EntropicWlCtx *)arg;
    while (atomic_load_explicit(&ctx->running, memory_order_acquire)) {
        pthread_mutex_lock(&ctx->mtx);
        if (atomic_exchange_explicit(&ctx->switch_requested, false, memory_order_acq_rel) || ctx->listen_fd < 0) {
            for (int i = 0; i < WL_MAX_CLIENTS; i++) wl_close_client(&ctx->clients[i]);
            ctx->ptr_client = 0;
            ctx->kbd_client = 0;
            if (ctx->listen_fd >= 0) { close(ctx->listen_fd); ctx->listen_fd = -1; }
            if (ctx->sock_path[0] != '\0') {
                ctx->listen_fd = wl_bind_socket(ctx->sock_path);
                if (ctx->listen_fd >= 0) ALOGI("Listening on native Wayland socket %s", ctx->sock_path);
            }
        }
        wl_flush_inputs_to_clients_locked(ctx);

        struct pollfd pfds[2 + WL_MAX_CLIENTS];
        int pmap[WL_MAX_CLIENTS];
        int nfds = 0;
        pfds[nfds].fd = ctx->wake_efd;
        pfds[nfds].events = POLLIN;
        pfds[nfds].revents = 0;
        nfds++;
        int listen_slot = -1;
        if (ctx->listen_fd >= 0) {
            listen_slot = nfds;
            pfds[nfds].fd = ctx->listen_fd;
            pfds[nfds].events = POLLIN;
            pfds[nfds].revents = 0;
            nfds++;
        }
        int cstart = nfds;
        for (int i = 0; i < WL_MAX_CLIENTS; i++) {
            if (ctx->clients[i].active && ctx->clients[i].fd >= 0) {
                pmap[nfds - cstart] = i;
                pfds[nfds].fd = ctx->clients[i].fd;
                pfds[nfds].events = POLLIN;
                pfds[nfds].revents = 0;
                nfds++;
            }
        }
        pthread_mutex_unlock(&ctx->mtx);

        int pr = poll(pfds, (nfds_t)nfds, 250);
        if (pr <= 0) continue;

        if (pfds[0].revents & POLLIN) {
            uint64_t v = 0;
            ssize_t r = read(ctx->wake_efd, &v, sizeof(v));
            (void)r;
        }

        pthread_mutex_lock(&ctx->mtx);
        if (listen_slot >= 0 && (pfds[listen_slot].revents & POLLIN)) {
            int cfd = accept(ctx->listen_fd, NULL, NULL);
            if (cfd >= 0) {
                int fl = fcntl(cfd, F_GETFL, 0);
                if (fl >= 0) fcntl(cfd, F_SETFL, fl | O_NONBLOCK);
                int slot = -1;
                for (int i = 0; i < WL_MAX_CLIENTS; i++) if (!ctx->clients[i].active) { slot = i; break; }
                if (slot >= 0) {
                    memset(&ctx->clients[slot], 0, sizeof(ctx->clients[slot]));
                    ctx->clients[slot].active = true;
                    ctx->clients[slot].fd = cfd;
                    wl_add_obj(&ctx->clients[slot], 1u, OBJ_DISPLAY, 0);
                } else {
                    close(cfd);
                }
            }
        }
        bool closed_any = false;
        for (int p = cstart; p < nfds; p++) {
            if (!pfds[p].revents) continue;
            WlClient *c = &ctx->clients[pmap[p - cstart]];
            if (!c->active) continue;
            if ((pfds[p].revents & (POLLHUP | POLLERR)) && !(pfds[p].revents & POLLIN)) {
                wl_close_client(c);
                closed_any = true;
                continue;
            }
            if ((pfds[p].revents & POLLIN) && c->rx_len < WL_RECV_BUF_CAP) {
                struct iovec iov = { c->rx + c->rx_len, WL_RECV_BUF_CAP - c->rx_len };
                char cbuf[CMSG_SPACE(sizeof(int) * 8)];
                struct msghdr msg;
                memset(&msg, 0, sizeof(msg));
                msg.msg_iov = &iov;
                msg.msg_iovlen = 1;
                msg.msg_control = cbuf;
                msg.msg_controllen = sizeof(cbuf);
                ssize_t n = recvmsg(c->fd, &msg, MSG_CMSG_CLOEXEC | MSG_DONTWAIT);
                if (n <= 0) {
                    if (n == 0 || (errno != EAGAIN && errno != EWOULDBLOCK)) wl_close_client(c);
                } else {
                    c->rx_len += (size_t)n;
                    for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm; cm = CMSG_NXTHDR(&msg, cm)) {
                        if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
                            int nfd = (int)((cm->cmsg_len - CMSG_LEN(0)) / sizeof(int));
                            const int *fds = (const int *)CMSG_DATA(cm);
                            for (int fi = 0; fi < nfd; fi++) {
                                int nxt = (c->rx_fd_tail + 1) % WL_MAX_FDS_QUEUE;
                                if (nxt != c->rx_fd_head) {
                                    c->rx_fds[c->rx_fd_tail] = fds[fi];
                                    c->rx_fd_tail = nxt;
                                } else {
                                    close(fds[fi]);
                                }
                            }
                        }
                    }
                    wl_process_client_rx(ctx, c);
                }
                if (!c->active) closed_any = true;
            }
        }
        if (closed_any) wl_composite_scene_locked(ctx);
        pthread_mutex_unlock(&ctx->mtx);
    }

    pthread_mutex_lock(&ctx->mtx);
    for (int i = 0; i < WL_MAX_CLIENTS; i++) wl_close_client(&ctx->clients[i]);
    if (ctx->listen_fd >= 0) { close(ctx->listen_fd); ctx->listen_fd = -1; }
    if (ctx->sock_path[0] != '\0') unlink(ctx->sock_path);
    pthread_mutex_unlock(&ctx->mtx);
    return NULL;
}

static void wl_wake(EntropicWlCtx *ctx) {
    if (ctx && ctx->wake_efd >= 0) {
        uint64_t one = 1ull;
        ssize_t w = write(ctx->wake_efd, &one, sizeof(one));
        (void)w;
    }
}

/* ==================== JNI EXPORTS (EntropicWlNative) ==================== */
static jint jni_wlProbeCapabilities(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jint)probe_host_vulkan_dmabuf_support();
}

static jlong jni_wlCreate(JNIEnv *env, jclass clazz, jstring jSockPath, jint initialHz) {
    (void)clazz;
    EntropicWlCtx *ctx = (EntropicWlCtx *)calloc(1, sizeof(*ctx));
    if (!ctx) return 0;
    pthread_mutex_init(&ctx->mtx, NULL);
    ctx->listen_fd = -1;
    ctx->wake_efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    for (int i = 0; i < WL_MAX_CLIENTS; i++) ctx->clients[i].fd = -1;
    ctx->vk_caps = probe_host_vulkan_dmabuf_support();
    atomic_store_explicit(&ctx->vram_budget_bytes, 512ull * 1024ull * 1024ull, memory_order_release);
    atomic_store_explicit(&ctx->running, true, memory_order_release);
    atomic_store_explicit(&ctx->host_refresh_hz, (initialHz >= 30 && initialHz <= 240) ? (int)initialHz : 60, memory_order_relaxed);

    if (jSockPath) {
        const char *sp = (*env)->GetStringUTFChars(env, jSockPath, NULL);
        if (sp) {
            snprintf(ctx->sock_path, sizeof(ctx->sock_path), "%s", sp);
            (*env)->ReleaseStringUTFChars(env, jSockPath, sp);
        }
    }
    if (pthread_create(&ctx->worker, NULL, wl_worker_main, ctx) != 0) {
        if (ctx->wake_efd >= 0) close(ctx->wake_efd);
        pthread_mutex_destroy(&ctx->mtx);
        free(ctx);
        return 0;
    }
    return (jlong)(uintptr_t)ctx;
}

static void jni_wlDestroy(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    EntropicWlCtx *ctx = (EntropicWlCtx *)(uintptr_t)handle;
    if (!ctx) return;
    atomic_store_explicit(&ctx->running, false, memory_order_release);
    wl_wake(ctx);
    pthread_join(ctx->worker, NULL);

    pthread_mutex_lock(&ctx->mtx);
    if (ctx->desktop_sc) { ASurfaceControl_release(ctx->desktop_sc); ctx->desktop_sc = NULL; }
    if (ctx->root_sc) { ASurfaceControl_release(ctx->root_sc); ctx->root_sc = NULL; }
    if (ctx->anw) { ANativeWindow_release(ctx->anw); ctx->anw = NULL; }
    wl_free_ahb_locked(ctx);
    pthread_mutex_unlock(&ctx->mtx);

    if (ctx->wake_efd >= 0) close(ctx->wake_efd);
    pthread_mutex_destroy(&ctx->mtx);
    free(ctx);
}

static void jni_wlSwitchSocket(JNIEnv *env, jclass clazz, jlong handle, jstring jNewPath) {
    (void)clazz;
    EntropicWlCtx *ctx = (EntropicWlCtx *)(uintptr_t)handle;
    if (!ctx || !jNewPath) return;
    const char *sp = (*env)->GetStringUTFChars(env, jNewPath, NULL);
    if (!sp) return;
    pthread_mutex_lock(&ctx->mtx);
    if (strcmp(ctx->sock_path, sp) != 0) {
        snprintf(ctx->sock_path, sizeof(ctx->sock_path), "%s", sp);
        atomic_store_explicit(&ctx->switch_requested, true, memory_order_release);
    }
    pthread_mutex_unlock(&ctx->mtx);
    (*env)->ReleaseStringUTFChars(env, jNewPath, sp);
    wl_wake(ctx);
}

static jint jni_wlAttachSurface(JNIEnv *env, jclass clazz, jlong handle, jobject jSurface, jobject jSc, jint width, jint height, jint hz) {
    (void)clazz; (void)jSc;
    EntropicWlCtx *ctx = (EntropicWlCtx *)(uintptr_t)handle;
    if (!ctx || !jSurface) return HWC_MODE_DETACHED;
    ANativeWindow *anw = ANativeWindow_fromSurface(env, jSurface);
    if (!anw) return HWC_MODE_DETACHED;

    pthread_mutex_lock(&ctx->mtx);
    if (ctx->desktop_sc) { ASurfaceControl_release(ctx->desktop_sc); ctx->desktop_sc = NULL; }
    if (ctx->root_sc) { ASurfaceControl_release(ctx->root_sc); ctx->root_sc = NULL; }
    if (ctx->anw) { ANativeWindow_release(ctx->anw); ctx->anw = NULL; }
    ctx->anw = anw;
    ctx->surface_w = (width > 0) ? (int32_t)width : 1280;
    ctx->surface_h = (height > 0) ? (int32_t)height : 720;
    if (hz >= 30 && hz <= 240) atomic_store_explicit(&ctx->host_refresh_hz, (int)hz, memory_order_relaxed);

    ctx->root_sc = ASurfaceControl_createFromWindow(anw, "EntropicWLRoot");
    if (ctx->root_sc) {
        ctx->desktop_sc = ASurfaceControl_create(ctx->root_sc, "EntropicWLDesktop");
    }
    int mode = ctx->desktop_sc ? HWC_MODE_ASURFACE : HWC_MODE_ANW_DIRECT;
    atomic_store_explicit(&ctx->hwc_mode, mode, memory_order_release);
    ctx->pending_resize_notify = true;
    pthread_mutex_unlock(&ctx->mtx);
    wl_wake(ctx);
    return (jint)mode;
}

static void jni_wlResizeSurface(JNIEnv *env, jclass clazz, jlong handle, jint width, jint height, jint hz) {
    (void)env; (void)clazz;
    EntropicWlCtx *ctx = (EntropicWlCtx *)(uintptr_t)handle;
    if (!ctx) return;
    pthread_mutex_lock(&ctx->mtx);
    ctx->surface_w = (width > 0) ? (int32_t)width : 1280;
    ctx->surface_h = (height > 0) ? (int32_t)height : 720;
    if (hz >= 30 && hz <= 240) atomic_store_explicit(&ctx->host_refresh_hz, (int)hz, memory_order_relaxed);
    ctx->pending_resize_notify = true;
    pthread_mutex_unlock(&ctx->mtx);
    wl_wake(ctx);
}

static void jni_wlDetachSurface(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    EntropicWlCtx *ctx = (EntropicWlCtx *)(uintptr_t)handle;
    if (!ctx) return;
    pthread_mutex_lock(&ctx->mtx);
    if (ctx->desktop_sc) { ASurfaceControl_release(ctx->desktop_sc); ctx->desktop_sc = NULL; }
    if (ctx->root_sc) { ASurfaceControl_release(ctx->root_sc); ctx->root_sc = NULL; }
    if (ctx->anw) { ANativeWindow_release(ctx->anw); ctx->anw = NULL; }
    wl_free_ahb_locked(ctx);
    atomic_store_explicit(&ctx->hwc_mode, HWC_MODE_DETACHED, memory_order_release);
    pthread_mutex_unlock(&ctx->mtx);
}

static void jni_wlSetPaused(JNIEnv *env, jclass clazz, jlong handle, jboolean paused) {
    (void)env; (void)clazz;
    EntropicWlCtx *ctx = (EntropicWlCtx *)(uintptr_t)handle;
    if (!ctx) return;
    atomic_store_explicit(&ctx->paused, paused ? true : false, memory_order_release);
    pthread_mutex_lock(&ctx->mtx);
    ctx->pending_pause_notify = true;
    if (paused) wl_free_ahb_locked(ctx);
    pthread_mutex_unlock(&ctx->mtx);
    wl_wake(ctx);
}

static void jni_wlSetVramBudget(JNIEnv *env, jclass clazz, jlong handle, jint vramMb) {
    (void)env; (void)clazz;
    EntropicWlCtx *ctx = (EntropicWlCtx *)(uintptr_t)handle;
    if (!ctx) return;
    int clamped = (vramMb < 64) ? 64 : (vramMb > 4096) ? 4096 : (int)vramMb;
    atomic_store_explicit(&ctx->vram_budget_bytes, (size_t)clamped * 1024ull * 1024ull, memory_order_release);
}

static void wl_enqueue_input(EntropicWlCtx *ctx, uint32_t type, int32_t a, int32_t b) {
    pthread_mutex_lock(&ctx->mtx);
    if (type == IN_MOUSE_MOVE && ctx->in_head != ctx->in_tail) {
        uint32_t prev = (ctx->in_tail + 127u) % 128u;
        if (ctx->in_q[prev].type == IN_MOUSE_MOVE) {
            ctx->in_q[prev].a = a;
            ctx->in_q[prev].b = b;
            pthread_mutex_unlock(&ctx->mtx);
            wl_wake(ctx);
            return;
        }
    }
    uint32_t nxt = (ctx->in_tail + 1u) % 128u;
    if (nxt == ctx->in_head) ctx->in_head = (ctx->in_head + 1u) % 128u;
    ctx->in_q[ctx->in_tail].type = type;
    ctx->in_q[ctx->in_tail].a = a;
    ctx->in_q[ctx->in_tail].b = b;
    ctx->in_tail = nxt;
    pthread_mutex_unlock(&ctx->mtx);
    wl_wake(ctx);
}

static void jni_wlMoveCursor(JNIEnv *env, jclass clazz, jlong handle, jint fx, jint fy) {
    (void)env; (void)clazz;
    EntropicWlCtx *ctx = (EntropicWlCtx *)(uintptr_t)handle;
    if (!ctx) return;
    wl_enqueue_input(ctx, IN_MOUSE_MOVE, (int32_t)fx, (int32_t)fy);
}

static void jni_wlSendInput(JNIEnv *env, jclass clazz, jlong handle, jint type, jint a, jint b) {
    (void)env; (void)clazz;
    EntropicWlCtx *ctx = (EntropicWlCtx *)(uintptr_t)handle;
    if (!ctx) return;
    if ((uint32_t)type == IN_SET_REFRESH_HZ && a >= 30 && a <= 240) {
        atomic_store_explicit(&ctx->host_refresh_hz, (int)a, memory_order_relaxed);
        return;
    }
    wl_enqueue_input(ctx, (uint32_t)type, (int32_t)a, (int32_t)b);
}

static void jni_wlPackStats(JNIEnv *env, jclass clazz, jlong handle, jlongArray outArr) {
    (void)clazz;
    EntropicWlCtx *ctx = (EntropicWlCtx *)(uintptr_t)handle;
    if (!ctx || !outArr) return;
    if ((*env)->GetArrayLength(env, outArr) < 12) return;
    jlong vals[12];
    memset(vals, 0, sizeof(vals));
    pthread_mutex_lock(&ctx->mtx);
    vals[0] = (jlong)atomic_load_explicit(&ctx->frame_seq, memory_order_acquire);
    vals[1] = (jlong)((ctx->fb_w > 0) ? ctx->fb_w : (uint32_t)ctx->surface_w);
    vals[2] = (jlong)((ctx->fb_h > 0) ? ctx->fb_h : (uint32_t)ctx->surface_h);
    vals[3] = (jlong)atomic_load_explicit(&ctx->host_refresh_hz, memory_order_relaxed);
    vals[4] = (jlong)atomic_load_explicit(&ctx->transport_mode, memory_order_relaxed);
    vals[5] = (jlong)atomic_load_explicit(&ctx->hwc_mode, memory_order_acquire);
    vals[6] = (jlong)ctx->vk_caps;
    pthread_mutex_unlock(&ctx->mtx);
    (*env)->SetLongArrayRegion(env, outArr, 0, 12, vals);
}

static const JNINativeMethod k_wl_methods[] = {
    { "nativeProbeCapabilities", "()I",                                             (void *)jni_wlProbeCapabilities },
    { "nativeCreate",            "(Ljava/lang/String;I)J",                          (void *)jni_wlCreate },
    { "nativeDestroy",           "(J)V",                                            (void *)jni_wlDestroy },
    { "nativeSwitchSocket",      "(JLjava/lang/String;)V",                          (void *)jni_wlSwitchSocket },
    { "nativeAttachSurface",     "(JLandroid/view/Surface;Ljava/lang/Object;III)I", (void *)jni_wlAttachSurface },
    { "nativeResizeSurface",     "(JIII)V",                                         (void *)jni_wlResizeSurface },
    { "nativeDetachSurface",     "(J)V",                                            (void *)jni_wlDetachSurface },
    { "nativeSetPaused",         "(JZ)V",                                           (void *)jni_wlSetPaused },
    { "nativeMoveCursor",        "(JII)V",                                          (void *)jni_wlMoveCursor },
    { "nativeSendInput",         "(JIII)V",                                         (void *)jni_wlSendInput },
    { "nativePackStats",         "(J[J)V",                                          (void *)jni_wlPackStats },
    { "nativeSetVramBudget",     "(JI)V",                                           (void *)jni_wlSetVramBudget }
};

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK || !env) return JNI_ERR;
    jclass cls = (*env)->FindClass(env, "com/entropic/linux/runtime/EntropicWlNative");
    if (!cls) return JNI_ERR;
    if ((*env)->RegisterNatives(env, cls, k_wl_methods, (jint)(sizeof(k_wl_methods) / sizeof(k_wl_methods[0]))) != 0) {
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}
