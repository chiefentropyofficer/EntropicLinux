#define _GNU_SOURCE
#define VK_USE_PLATFORM_ANDROID_KHR 1
#define VK_NO_PROTOTYPES 1

#include <arm_neon.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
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
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include <android/data_space.h>
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <android/rect.h>
#include <android/surface_control.h>
#include <vulkan/vulkan.h>

#define LOG_TAG "EntropicHWC"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* Wire protocol shared with guest entropic-presentd v2 */
#define CTRL_MAGIC          0x454E5432u
#define CURSOR_MAX_DIM      64u
#define CURSOR_OFFSET       128u
#define CTRL_TOTAL_BYTES    20480u

#define FMT_BGRX8888        1u
#define FMT_RGBX8888        2u

/* R7-2: the DMABUF lane's pkt->format carries a raw DRM fourcc (the D8 contract: wl-presentd
 * reports the committed wl_buffer's fourcc, presentd relays the EDMA fourcc), while the SHM and
 * HELLO lanes carry the internal FMT_* enum above. The r6 "minor" fix passed pkt->format
 * straight into neon_copy_tile_swizzle, whose src_format parameter is in the FMT_* domain —
 * a raw fourcc never equals 1 or 2, so every dmabuf NEON-fallback frame took the
 * identity-copy branch and displayed R/B-swapped on exactly the weak devices the
 * mmap+NEON fallback exists for (Vulkan driver lacking VK_EXT_external_memory_dma_buf).
 * Translate once, at the only raw-fourcc consumer: little-endian DRM XRGB8888/ARGB8888
 * buffers are laid out B,G,R,X in memory and need the swizzle (FMT_BGRX8888 — the pre-r6
 * hardcoded value was correct for these two); XBGR/ABGR are already R,G,B,X (identity,
 * FMT_RGBX8888); anything unknown keeps the conservative pre-r6 swizzle. */
static uint32_t hwc_drm_fourcc_to_fmt(uint32_t fourcc) {
    switch (fourcc) {
        case 0x34325258u: /* DRM_FORMAT_XRGB8888 */
        case 0x34325241u: /* DRM_FORMAT_ARGB8888 */
            return FMT_BGRX8888;
        case 0x34324258u: /* DRM_FORMAT_XBGR8888 */
        case 0x34324241u: /* DRM_FORMAT_ABGR8888 */
            return FMT_RGBX8888;
        default:
            return FMT_BGRX8888;
    }
}

#define MODE_SHM_DIRECT     1u
#define MODE_DMABUF_GPU     2u

#define PKT_HELLO_FDS       10u
#define PKT_FRAME_COMMIT    11u
#define PKT_DMABUF_COMMIT   12u
#define PKT_CURSOR_SHAPE    13u

#define MAX_DAMAGE_TILES    8u
#define DESKTOP_SLOTS       3u
#define CURSOR_SLOTS        2u
#define TILE_HISTORY_DEPTH  3u
#define INPUT_RING_CAP      256u

#define IN_MOUSE_MOVE       1u
#define IN_MOUSE_BUTTON     2u
#define IN_KEY_EVENT        3u
#define IN_FULL_REFRESH     4u
#define IN_HIDE_CURSOR      5u
#define IN_SET_REFRESH_HZ   6u
#define IN_FRAME_ACK        7u
#define IN_CLIPBOARD_SYNC   8u

#define HWC_MODE_DETACHED   0
#define HWC_MODE_ASURFACE   1
#define HWC_MODE_VK_DMABUF  2
#define HWC_MODE_ANW_DIRECT 3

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
} CtrlHeader;

typedef struct __attribute__((packed)) {
    uint16_t x1;
    uint16_t y1;
    uint16_t x2;
    uint16_t y2;
} TileRect;

typedef struct __attribute__((packed)) {
    uint32_t type;
    uint32_t rect_count;
    uint64_t seq;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t format;
    TileRect rects[MAX_DAMAGE_TILES];
} PresentPacket;

typedef struct __attribute__((packed)) {
    uint32_t type;
    int32_t  a;
    int32_t  b;
    int32_t  c;
    int32_t  d;
    int32_t  e;
} InputMsg;

typedef struct {
    uint32_t count;
    TileRect tiles[MAX_DAMAGE_TILES];
} TileSet;

/* Dynamic NDK symbols introduced after API 30 */
typedef ASurfaceControl *(*PFN_ASurfaceControl_fromJava_t)(JNIEnv *, jobject);
typedef void (*PFN_ASurfaceTransaction_setEnableBackPressure_t)(ASurfaceTransaction *, ASurfaceControl *, bool);
typedef void (*PFN_ASurfaceTransaction_setFrameRate_t)(ASurfaceTransaction *, ASurfaceControl *, float, int8_t);

static pthread_once_t g_dlsym_once = PTHREAD_ONCE_INIT;
static PFN_ASurfaceControl_fromJava_t g_pfn_sc_from_java = NULL;
static PFN_ASurfaceTransaction_setEnableBackPressure_t g_pfn_tx_backpressure = NULL;
static PFN_ASurfaceTransaction_setFrameRate_t g_pfn_tx_framerate = NULL;

static void init_optional_ndk_symbols(void) {
    g_pfn_sc_from_java = (PFN_ASurfaceControl_fromJava_t)dlsym(RTLD_DEFAULT, "ASurfaceControl_fromJava");
    g_pfn_tx_backpressure = (PFN_ASurfaceTransaction_setEnableBackPressure_t)dlsym(
        RTLD_DEFAULT, "ASurfaceTransaction_setEnableBackPressure");
    g_pfn_tx_framerate = (PFN_ASurfaceTransaction_setFrameRate_t)dlsym(
        RTLD_DEFAULT, "ASurfaceTransaction_setFrameRate");
}

/* Ref-counted shared callback block so SurfaceFlinger Binder callbacks can never UAF on teardown */
typedef struct HwcCallbackShared HwcCallbackShared;

typedef struct TxCompleteToken {
    HwcCallbackShared *shared;
    ASurfaceControl   *desktop_sc;
    uint32_t           valve_gen;
    uint64_t           seq;
    int                prev_slot;
    /* N9: in-flight tracking. Tokens are linked into shared->inflight_tx at
     * apply time. The SF completion callback unlinks and frees its token;
     * the sweep NEVER frees — an expired orphan is moved to
     * shared->graveyard_tx, keeping the token (and its cb_shared reference)
     * alive so a late completion callback can still safely read tok->shared
     * and observe itself unlinked. Graveyard tokens are reaped only at ctx
     * teardown (worker joined, surfaces released). orphan_deadline_ns is 0
     * while the owning surface is alive. */
    struct TxCompleteToken *next;
    uint64_t           orphan_deadline_ns;
} TxCompleteToken;

struct HwcCallbackShared {
    atomic_int      refs;
    atomic_bool     alive;
    int             ack_efd;
    pthread_mutex_t mtx;
    uint32_t        valve_gen;
    uint64_t        completed_seq;
    int             release_fences[DESKTOP_SLOTS];
    /* N9: in-flight list + pending flag for tx-complete tokens. Every token
     * on either list holds a cb_shared reference, so the block (and every
     * token) outlives all plausible SurfaceFlinger callbacks; the graveyard
     * (expired orphans whose callback was presumed lost) is freed only by
     * tx_token_reap_graveyard() at ctx teardown. */
    TxCompleteToken *inflight_tx;
    TxCompleteToken *graveyard_tx;
    atomic_bool     orphan_pending;
};

/* N9: SurfaceFlinger completion callbacks are normally vsync-scaled; a
 * surface destroyed with transactions still in flight may never get its
 * callbacks (NDK-behavior dependent). After this grace window an orphaned
 * token leaves the in-flight list (so accounting and iteration stay clean)
 * and moves to the graveyard — it is NOT freed, because the NDK gives no
 * bound on when (or whether) the callback fires; a late callback must
 * always find a live token. Only tx_token_reap_graveyard() at ctx teardown
 * (worker joined, all surface controls released) frees graveyard tokens. */
#define TX_ORPHAN_GRACE_NS 5000000000ull

/* Dynamically loaded Host Vulkan state for zero-CPU-copy PKT_DMABUF_COMMIT -> AHardwareBuffer */
typedef struct {
    bool            attempted;
    bool            ready;
    bool            has_sync_fd;
    void           *lib_handle;
    VkInstance      instance;
    VkPhysicalDevice phys_dev;
    VkDevice        device;
    uint32_t        queue_family;
    VkQueue         queue;
    VkCommandPool   cmd_pool;
    VkCommandBuffer cmd_buf;
    VkFence         fence;
    VkPhysicalDeviceMemoryProperties mem_props;

    /* Core & extension entry points */
    PFN_vkGetInstanceProcAddr                       GetInstanceProcAddr;
    PFN_vkGetDeviceProcAddr                         GetDeviceProcAddr;
    PFN_vkCreateInstance                            CreateInstance;
    PFN_vkDestroyInstance                           DestroyInstance;
    PFN_vkEnumeratePhysicalDevices                  EnumeratePhysicalDevices;
    PFN_vkGetPhysicalDeviceQueueFamilyProperties    GetPhysicalDeviceQueueFamilyProperties;
    PFN_vkGetPhysicalDeviceMemoryProperties         GetPhysicalDeviceMemoryProperties;
    PFN_vkEnumerateDeviceExtensionProperties        EnumerateDeviceExtensionProperties;
    PFN_vkCreateDevice                              CreateDevice;
    PFN_vkDestroyDevice                             DestroyDevice;
    PFN_vkGetDeviceQueue                            GetDeviceQueue;
    PFN_vkCreateCommandPool                         CreateCommandPool;
    PFN_vkDestroyCommandPool                        DestroyCommandPool;
    PFN_vkAllocateCommandBuffers                    AllocateCommandBuffers;
    PFN_vkBeginCommandBuffer                        BeginCommandBuffer;
    PFN_vkEndCommandBuffer                          EndCommandBuffer;
    PFN_vkResetCommandBuffer                        ResetCommandBuffer;
    PFN_vkCreateImage                               CreateImage;
    PFN_vkDestroyImage                              DestroyImage;
    PFN_vkGetImageMemoryRequirements                GetImageMemoryRequirements;
    PFN_vkAllocateMemory                            AllocateMemory;
    PFN_vkFreeMemory                                FreeMemory;
    PFN_vkBindImageMemory                           BindImageMemory;
    PFN_vkCmdPipelineBarrier                        CmdPipelineBarrier;
    PFN_vkCmdBlitImage                              CmdBlitImage;
    PFN_vkCreateFence                               CreateFence;
    PFN_vkDestroyFence                              DestroyFence;
    PFN_vkResetFences                               ResetFences;
    PFN_vkWaitForFences                             WaitForFences;
    PFN_vkQueueSubmit                               QueueSubmit;
    PFN_vkQueueWaitIdle                             QueueWaitIdle;
    PFN_vkGetAndroidHardwareBufferPropertiesANDROID GetAhbProps;
    PFN_vkGetFenceFdKHR                             GetFenceFdKHR;

    /* Cached per-slot AHardwareBuffer Vulkan imports */
    VkImage        slot_images[DESKTOP_SLOTS];
    VkDeviceMemory slot_mems[DESKTOP_SLOTS];
    uint32_t       bound_w;
    uint32_t       bound_h;
} VkDmabufBridge;

typedef struct {
    AHardwareBuffer *ahb;
    uint32_t         stride_pixels;
    uint32_t         format;
    uint64_t         usage;
    uint64_t         last_seq;
} DesktopAhbSlot;

typedef struct {
    char               sock_path[256];
    char               pending_sock_path[256];
    char               trace_path[280];
    char               shm_dir[280];
    uint64_t           boot_ns;
    int                last_conn_errno;
    int                wake_efd;
    atomic_bool        running;
    atomic_bool        paused;
    atomic_bool        socket_connected;
    atomic_bool        switch_requested;
    atomic_int         host_refresh_hz;
    atomic_int         transport_mode;
    atomic_int         hwc_mode;
    atomic_ullong      latest_seq;

    pthread_t          worker_thread;
    HwcCallbackShared *cb_shared;

    /* Leaf lock protecting sock_fd + outgoing InputMsg ring + pending_sock_path */
    pthread_mutex_t    io_mtx;
    int                sock_fd;
    InputMsg           in_ring[INPUT_RING_CAP];
    uint32_t           in_head;
    uint32_t           in_tail;
    /* N6: partial-send state for the 24-byte InputMsg framing. At most one
     * message may be mid-flight; its unwritten tail is parked here and MUST
     * be flushed before any further bytes go onto the stream, so the wire
     * framing can never shift. */
    InputMsg           send_part;
    uint32_t           send_part_off;

    /* Guest shared memory arenas mapped via SCM_RIGHTS or node shm fallback */
    uint8_t           *fb_map;
    size_t             fb_map_len;
    size_t             fb_pixel_off;
    uint8_t           *ctrl_map;
    size_t             ctrl_map_len;

    /* Surface / HWC lock */
    pthread_mutex_t    surf_mtx;
    ANativeWindow     *anw;
    ASurfaceControl   *root_sc;
    ASurfaceControl   *desktop_sc;
    ASurfaceControl   *cursor_sc;
    int32_t            surface_w;
    int32_t            surface_h;
    uint32_t           fb_w;
    uint32_t           fb_h;
    uint32_t           fb_stride;
    uint32_t           fb_format;

    int32_t            view_left;
    int32_t            view_top;
    int32_t            view_w;
    int32_t            view_h;

    DesktopAhbSlot     slots[DESKTOP_SLOTS];
    uint32_t           alloc_w;
    uint32_t           alloc_h;
    int                next_slot;
    int                active_slot;
    TileSet            tile_history[TILE_HISTORY_DEPTH];
    uint64_t           hist_seqs[TILE_HISTORY_DEPTH];
    uint32_t           hist_write_idx;

    /* Hardware cursor plane */
    AHardwareBuffer   *cursor_ahb[CURSOR_SLOTS];
    int                cursor_slot;
    uint32_t           cursor_seq;
    uint32_t           cursor_w;
    uint32_t           cursor_h;
    uint32_t           cursor_xhot;
    uint32_t           cursor_yhot;
    int32_t            pointer_x;
    int32_t            pointer_y;
    bool               cursor_visible;
    bool               cursor_buffer_valid;

    /* High-polling mouse motion coalescing (protected by io_mtx) */
    uint64_t           last_move_send_ns;
    bool               has_pending_move;
    int32_t            pending_move_x;
    int32_t            pending_move_y;

    VkDmabufBridge     vk;
} EntropicHwcCtx;

static uint64_t hwc_now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static void hwc_derive_paths(EntropicHwcCtx *ctx) {
    ctx->trace_path[0] = '\0';
    ctx->shm_dir[0] = '\0';
    const char *last_slash = strrchr(ctx->sock_path, '/');
    if (!last_slash) return;
    size_t dir_len = (size_t)(last_slash - ctx->sock_path);
    if (dir_len > 0 && dir_len + 16 < sizeof(ctx->trace_path)) {
        memcpy(ctx->trace_path, ctx->sock_path, dir_len);
        snprintf(ctx->trace_path + dir_len, sizeof(ctx->trace_path) - dir_len, "/hwc-trace.log");
    }
    /* Per-hydrant path: <filesDir>/nodes/<id>/tmp/entropic/entropic-display.sock -> .../nodes/<id>/shm
     * Legacy path:      <filesDir>/tmp/entropic/entropic-display.sock            -> .../runtime_shm */
    const char *marker = strstr(ctx->sock_path, "/tmp/entropic/");
    if (marker && (size_t)(marker - ctx->sock_path) + 16 < sizeof(ctx->shm_dir)) {
        size_t base_len = (size_t)(marker - ctx->sock_path);
        memcpy(ctx->shm_dir, ctx->sock_path, base_len);
        if (strstr(ctx->sock_path, "/nodes/") != NULL) {
            snprintf(ctx->shm_dir + base_len, sizeof(ctx->shm_dir) - base_len, "/shm");
        } else {
            snprintf(ctx->shm_dir + base_len, sizeof(ctx->shm_dir) - base_len, "/runtime_shm");
        }
    }
}

static void hwc_trace(const EntropicHwcCtx *ctx, const char *fmt, ...) {
    char msg[384];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof(msg), fmt, ap);
    va_end(ap);

    uint64_t ms = (ctx && ctx->boot_ns > 0ull) ? ((hwc_now_ns() - ctx->boot_ns) / 1000000ull) : 0ull;
    ALOGI("[+%llums] %s", (unsigned long long)ms, msg);

    if (!ctx || ctx->trace_path[0] == '\0') return;
    char line[448];
    int n = snprintf(line, sizeof(line), "[HWC +%llums] %s\n", (unsigned long long)ms, msg);
    if (n <= 0) return;
    size_t len = ((size_t)n < sizeof(line)) ? (size_t)n : (sizeof(line) - 1u);
    int fd = open(ctx->trace_path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
    if (fd >= 0) {
        ssize_t w = write(fd, line, len);
        (void)w;
        close(fd);
    }
}

static void cb_shared_retain(HwcCallbackShared *s) {
    atomic_fetch_add_explicit(&s->refs, 1, memory_order_relaxed);
}

static void cb_shared_release(HwcCallbackShared *s) {
    if (atomic_fetch_sub_explicit(&s->refs, 1, memory_order_acq_rel) == 1) {
        pthread_mutex_lock(&s->mtx);
        for (uint32_t i = 0; i < DESKTOP_SLOTS; i++) {
            if (s->release_fences[i] >= 0) {
                close(s->release_fences[i]);
                s->release_fences[i] = -1;
            }
        }
        pthread_mutex_unlock(&s->mtx);
        pthread_mutex_destroy(&s->mtx);
        if (s->ack_efd >= 0) close(s->ack_efd);
        free(s);
    }
}

static bool tx_token_unlink_locked(HwcCallbackShared *s, TxCompleteToken *tok);

static void on_surface_tx_complete(void *userdata, ASurfaceTransactionStats *stats) {
    TxCompleteToken *tok = (TxCompleteToken *)userdata;
    if (!tok) return;
    HwcCallbackShared *s = tok->shared;
    /* N9: claim the token off the inflight list first — whoever unlinks it
     * exclusively owns and frees it (the orphan sweep may race with us). */
    pthread_mutex_lock(&s->mtx);
    bool claimed = tx_token_unlink_locked(s, tok);
    pthread_mutex_unlock(&s->mtx);
    if (!claimed) {
        /* Token was already moved to the N9 graveyard (its callback was
         * presumed lost after the grace window). The token itself is still
         * allocated with its cb_shared reference — this dereference is safe
         * by design — and teardown owns its final free. Nothing to do. */
        return;
    }
    int rf = -1;
    if (stats != NULL && tok->desktop_sc != NULL) {
        rf = ASurfaceTransactionStats_getPreviousReleaseFenceFd(stats, tok->desktop_sc);
    }
    if (atomic_load_explicit(&s->alive, memory_order_acquire)) {
        pthread_mutex_lock(&s->mtx);
        if (tok->prev_slot >= 0 && tok->prev_slot < (int)DESKTOP_SLOTS && rf >= 0) {
            if (s->release_fences[tok->prev_slot] >= 0) {
                close(s->release_fences[tok->prev_slot]);
            }
            s->release_fences[tok->prev_slot] = rf;
            rf = -1;
        }
        bool gen_ok = (tok->valve_gen == s->valve_gen);
        if (gen_ok && tok->seq > s->completed_seq) {
            s->completed_seq = tok->seq;
        }
        pthread_mutex_unlock(&s->mtx);

        if (gen_ok && s->ack_efd >= 0) {
            uint64_t one = 1ull;
            ssize_t w = write(s->ack_efd, &one, sizeof(one));
            (void)w;
        }
    }
    if (rf >= 0) close(rf);
    free(tok);
    cb_shared_release(s);
}

/* N9: unlink tok from the inflight list; returns true if it was still
 * linked (caller now exclusively owns the token). cb_shared->mtx held. */
static bool tx_token_unlink_locked(HwcCallbackShared *s, TxCompleteToken *tok) {
    TxCompleteToken **pp = &s->inflight_tx;
    while (*pp != NULL) {
        if (*pp == tok) {
            *pp = tok->next;
            tok->next = NULL;
            return true;
        }
        pp = &(*pp)->next;
    }
    return false;
}

/* N9: retire tokens whose owning surface was destroyed and whose grace
 * deadline has since passed: move them from the in-flight list to the
 * graveyard. Never frees — a late SF completion callback must always find
 * a live token (it reads tok->shared before it can lock the mutex, so no
 * grace window can make freeing safe). Live tokens are never touched. */
static void tx_token_sweep(HwcCallbackShared *s, uint64_t now_ns) {
    if (!s) return;
    pthread_mutex_lock(&s->mtx);
    TxCompleteToken **pp = &s->inflight_tx;
    while (*pp != NULL) {
        TxCompleteToken *tok = *pp;
        if (tok->orphan_deadline_ns != 0ull && now_ns >= tok->orphan_deadline_ns) {
            *pp = tok->next;
            tok->next = s->graveyard_tx;
            s->graveyard_tx = tok; /* token + its cb_shared reference stay alive */
        } else {
            pp = &tok->next;
        }
    }
    bool pending = false;
    for (TxCompleteToken *t = s->inflight_tx; t != NULL; t = t->next) {
        if (t->orphan_deadline_ns != 0ull) {
            pending = true;
            break;
        }
    }
    atomic_store_explicit(&s->orphan_pending, pending, memory_order_relaxed);
    pthread_mutex_unlock(&s->mtx);
}

/* N9: free all graveyard tokens and drop their cb_shared references.
 * Called ONLY from ctx teardown, after the worker thread was joined, alive
 * was cleared, and every surface control was released — the same barrier
 * the rest of the teardown already relies on. The caller must hold its own
 * cb_shared reference (the ctx does), so no release below can hit zero
 * while the graveyard is being freed. */
static void tx_token_reap_graveyard(HwcCallbackShared *s) {
    if (!s) return;
    pthread_mutex_lock(&s->mtx);
    TxCompleteToken *tok = s->graveyard_tx;
    s->graveyard_tx = NULL;
    pthread_mutex_unlock(&s->mtx);
    uint32_t reaped = 0;
    while (tok != NULL) {
        TxCompleteToken *next = tok->next;
        free(tok);
        reaped++;
        tok = next;
    }
    for (uint32_t i = 0; i < reaped; i++) {
        cb_shared_release(s); /* each token's reference, dropped after unlock */
    }
}

/* N9: a desktop surface is being destroyed — SurfaceFlinger may never
 * invoke the completion callbacks for its in-flight transactions, so mark
 * those tokens orphaned with a grace deadline for the sweep. Returns true
 * if any token was marked. */
static bool tx_token_orphan_surface(HwcCallbackShared *s, ASurfaceControl *dying_sc, uint64_t now_ns) {
    if (!s || !dying_sc) return false;
    bool any = false;
    pthread_mutex_lock(&s->mtx);
    for (TxCompleteToken *t = s->inflight_tx; t != NULL; t = t->next) {
        if (t->desktop_sc == dying_sc && t->orphan_deadline_ns == 0ull) {
            t->orphan_deadline_ns = now_ns + TX_ORPHAN_GRACE_NS;
            /* R10-5: NULL the handle the moment the surface is being torn down —
             * a completion callback arriving inside the grace window (the NORMAL
             * ~1-vsync case, not the presumed-lost case) claims its token and
             * dereferences tok->desktop_sc; leaving the raw pointer there passed
             * the freed wrapper into ASurfaceTransactionStats_getPreviousReleaseFenceFd
             * (use-after-free read). NULL skips the fence query cleanly. */
            t->desktop_sc = NULL;
            any = true;
        }
    }
    if (any) {
        atomic_store_explicit(&s->orphan_pending, true, memory_order_relaxed);
    }
    pthread_mutex_unlock(&s->mtx);
    return any;
}

static void wait_and_consume_slot_fence(HwcCallbackShared *s, int slot_idx) {
    if (!s || slot_idx < 0 || slot_idx >= (int)DESKTOP_SLOTS) return;
    int fd = -1;
    pthread_mutex_lock(&s->mtx);
    fd = s->release_fences[slot_idx];
    s->release_fences[slot_idx] = -1;
    pthread_mutex_unlock(&s->mtx);
    if (fd >= 0) {
        struct pollfd pfd;
        pfd.fd = fd;
        pfd.events = POLLIN;
        pfd.revents = 0;
        (void)poll(&pfd, 1, 24);
        close(fd);
    }
}

/* Tile merging helpers matching entropic-presentd v2 */
static uint64_t rect_area(TileRect r) {
    if (r.x2 <= r.x1 || r.y2 <= r.y1) return 0ull;
    return (uint64_t)(r.x2 - r.x1) * (uint64_t)(r.y2 - r.y1);
}

static TileRect rect_union(TileRect a, TileRect b) {
    TileRect u;
    u.x1 = (a.x1 < b.x1) ? a.x1 : b.x1;
    u.y1 = (a.y1 < b.y1) ? a.y1 : b.y1;
    u.x2 = (a.x2 > b.x2) ? a.x2 : b.x2;
    u.y2 = (a.y2 > b.y2) ? a.y2 : b.y2;
    return u;
}

static bool rects_touch(TileRect a, TileRect b) {
    return !(a.x2 + 8u < b.x1 || b.x2 + 8u < a.x1 || a.y2 + 8u < b.y1 || b.y2 + 8u < a.y1);
}

static void tileset_add(TileSet *ts, TileRect nr, uint32_t max_w, uint32_t max_h) {
    if (nr.x2 > max_w) nr.x2 = (uint16_t)max_w;
    if (nr.y2 > max_h) nr.y2 = (uint16_t)max_h;
    if (nr.x2 <= nr.x1 || nr.y2 <= nr.y1) return;

    for (uint32_t i = 0; i < ts->count; i++) {
        if (rects_touch(ts->tiles[i], nr)) {
            ts->tiles[i] = rect_union(ts->tiles[i], nr);
            return;
        }
    }
    if (ts->count < MAX_DAMAGE_TILES) {
        ts->tiles[ts->count++] = nr;
        return;
    }
    uint32_t best_i = 0u;
    uint64_t best_waste = UINT64_MAX;
    TileRect best_u = rect_union(ts->tiles[0], nr);
    for (uint32_t i = 0; i < ts->count; i++) {
        TileRect u = rect_union(ts->tiles[i], nr);
        uint64_t waste = rect_area(u) - rect_area(ts->tiles[i]);
        if (waste < best_waste) {
            best_waste = waste;
            best_i = i;
            best_u = u;
        }
    }
    ts->tiles[best_i] = best_u;
}

static void compute_viewport_locked(EntropicHwcCtx *ctx) {
    if (ctx->surface_w <= 0 || ctx->surface_h <= 0 || ctx->fb_w == 0 || ctx->fb_h == 0) {
        ctx->view_left = 0;
        ctx->view_top = 0;
        ctx->view_w = (ctx->surface_w > 0) ? ctx->surface_w : 1;
        ctx->view_h = (ctx->surface_h > 0) ? ctx->surface_h : 1;
        return;
    }
    float surf_aspect = (float)ctx->surface_w / (float)ctx->surface_h;
    float fb_aspect = (float)ctx->fb_w / (float)ctx->fb_h;
    if (surf_aspect > fb_aspect) {
        ctx->view_h = ctx->surface_h;
        ctx->view_w = (int32_t)((float)ctx->view_h * fb_aspect + 0.5f);
        if (ctx->view_w < 1) ctx->view_w = 1;
        ctx->view_left = (ctx->surface_w - ctx->view_w) / 2;
        ctx->view_top = 0;
    } else {
        ctx->view_w = ctx->surface_w;
        ctx->view_h = (int32_t)((float)ctx->view_w / fb_aspect + 0.5f);
        if (ctx->view_h < 1) ctx->view_h = 1;
        ctx->view_left = 0;
        ctx->view_top = (ctx->surface_h - ctx->view_h) / 2;
    }
}

/* ARM64 NEON 16-pixel vector BGRX8888/RGBX8888 -> RGBX8888 tile scanout copy */
static void neon_copy_tile_swizzle(
    uint8_t       *dst_base,
    uint32_t       dst_stride_bytes,
    const uint8_t *src_base,
    uint32_t       src_stride_bytes,
    TileRect       tile,
    uint32_t       src_format
) {
    if (tile.x2 <= tile.x1 || tile.y2 <= tile.y1) return;
    const uint32_t w = (uint32_t)(tile.x2 - tile.x1);
    const uint32_t h = (uint32_t)(tile.y2 - tile.y1);

    static const uint8_t k_swiz_tbl[16] = {
        2, 1, 0, 0x80,
        6, 5, 4, 0x80,
        10, 9, 8, 0x80,
        14, 13, 12, 0x80
    };
    const uint8x16_t tbl = vld1q_u8(k_swiz_tbl);
    const uint8x16_t alpha_ff = vreinterpretq_u8_u32(vdupq_n_u32(0xFF000000u));

    if (src_format == FMT_BGRX8888) {
        for (uint32_t row = 0; row < h; row++) {
            const uint8_t *s = src_base + (size_t)(tile.y1 + row) * src_stride_bytes + (size_t)tile.x1 * 4u;
            uint8_t *d = dst_base + (size_t)(tile.y1 + row) * dst_stride_bytes + (size_t)tile.x1 * 4u;
            uint32_t x = 0u;
            for (; x + 16u <= w; x += 16u) {
                __builtin_prefetch(s + 256, 0, 1);
                uint8x16_t v0 = vld1q_u8(s);
                uint8x16_t v1 = vld1q_u8(s + 16);
                uint8x16_t v2 = vld1q_u8(s + 32);
                uint8x16_t v3 = vld1q_u8(s + 48);
                vst1q_u8(d,      vorrq_u8(vqtbl1q_u8(v0, tbl), alpha_ff));
                vst1q_u8(d + 16, vorrq_u8(vqtbl1q_u8(v1, tbl), alpha_ff));
                vst1q_u8(d + 32, vorrq_u8(vqtbl1q_u8(v2, tbl), alpha_ff));
                vst1q_u8(d + 48, vorrq_u8(vqtbl1q_u8(v3, tbl), alpha_ff));
                s += 64;
                d += 64;
            }
            for (; x + 4u <= w; x += 4u) {
                uint8x16_t v0 = vld1q_u8(s);
                vst1q_u8(d, vorrq_u8(vqtbl1q_u8(v0, tbl), alpha_ff));
                s += 16;
                d += 16;
            }
            for (; x < w; x++) {
                d[0] = s[2];
                d[1] = s[1];
                d[2] = s[0];
                d[3] = 0xFFu;
                s += 4;
                d += 4;
            }
        }
    } else {
        for (uint32_t row = 0; row < h; row++) {
            const uint8_t *s = src_base + (size_t)(tile.y1 + row) * src_stride_bytes + (size_t)tile.x1 * 4u;
            uint8_t *d = dst_base + (size_t)(tile.y1 + row) * dst_stride_bytes + (size_t)tile.x1 * 4u;
            uint32_t x = 0u;
            for (; x + 16u <= w; x += 16u) {
                uint8x16_t v0 = vorrq_u8(vld1q_u8(s),      alpha_ff);
                uint8x16_t v1 = vorrq_u8(vld1q_u8(s + 16), alpha_ff);
                uint8x16_t v2 = vorrq_u8(vld1q_u8(s + 32), alpha_ff);
                uint8x16_t v3 = vorrq_u8(vld1q_u8(s + 48), alpha_ff);
                vst1q_u8(d,      v0);
                vst1q_u8(d + 16, v1);
                vst1q_u8(d + 32, v2);
                vst1q_u8(d + 48, v3);
                s += 64;
                d += 64;
            }
            for (; x < w; x++) {
                d[0] = s[0];
                d[1] = s[1];
                d[2] = s[2];
                d[3] = 0xFFu;
                s += 4;
                d += 4;
            }
        }
    }
}

/* ==== N6: partial-write-safe InputMsg transmit path =====================
 * send() on the non-blocking presentd socket can legally return short or
 * EAGAIN mid-message. Dropping the remainder and writing the next packet
 * would shift the 24-byte framing on the guest side (its recv ring then
 * decodes garbage until reconnect). Contract of the helpers below:
 *   - hwc_flush_part_locked() always finishes a parked tail first.
 *   - hwc_send_msg_locked() writes one message; a short write parks the
 *     remaining tail in ctx->send_part and the message counts as sent.
 *   - The worker polls POLLOUT while a tail is parked and the ring is only
 *     drained through this path, so stream ordering is preserved.
 * All callers hold ctx->io_mtx. */

/* Returns 1 when the parked tail is fully flushed, 0 when the socket would
 * block again, -1 on a fatal error (connection closed by this helper). */
static int hwc_flush_part_locked(EntropicHwcCtx *ctx) {
    while (ctx->send_part_off > 0) {
        if (ctx->sock_fd < 0) {
            ctx->send_part_off = 0;
            return -1;
        }
        const uint8_t *p = (const uint8_t *)&ctx->send_part;
        ssize_t n = send(ctx->sock_fd, p + ctx->send_part_off,
                         sizeof(ctx->send_part) - ctx->send_part_off,
                         MSG_DONTWAIT | MSG_NOSIGNAL);
        if (n > 0) {
            ctx->send_part_off += (uint32_t)n;
            if (ctx->send_part_off >= (uint32_t)sizeof(ctx->send_part)) {
                /* Tail fully flushed: reset the park slot. Without this the
                 * loop re-enters send() with length 0, which returns 0
                 * ("would block") forever on every POLLOUT wake — wedging the
                 * whole input/IN_FRAME_ACK stream. Caught by
                 * tools/audit-gates/test_n6_hwc_partial_send.c. */
                ctx->send_part_off = 0;
                break;
            }
            continue;
        }
        if (n == 0) return 0;
        if (errno == EINTR) continue;
        if (errno == EAGAIN || errno == EWOULDBLOCK) return 0;
        /* Fatal: drop the connection so the guest resyncs on a clean stream
         * instead of continuing on a shifted one. */
        close(ctx->sock_fd);
        ctx->sock_fd = -1;
        ctx->send_part_off = 0;
        return -1;
    }
    return 1;
}

/* Returns 1 when the message was fully written or its tail parked, 0 when
 * the socket was busy before this message started (caller should queue it),
 * -1 on a fatal error (connection closed by this helper). */
static int hwc_send_msg_locked(EntropicHwcCtx *ctx, const InputMsg *m) {
    if (hwc_flush_part_locked(ctx) == -1) return -1;
    if (ctx->send_part_off > 0) return 0; /* previous tail still parked */
    if (ctx->sock_fd < 0) return 0;

    uint32_t off = 0;
    while (off < (uint32_t)sizeof(*m)) {
        const uint8_t *p = (const uint8_t *)m;
        ssize_t n = send(ctx->sock_fd, p + off, sizeof(*m) - off,
                         MSG_DONTWAIT | MSG_NOSIGNAL);
        if (n > 0) {
            off += (uint32_t)n;
            continue;
        }
        if (n == 0) break;
        if (errno == EINTR) continue;
        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
        close(ctx->sock_fd);
        ctx->sock_fd = -1;
        return -1;
    }
    if (off == 0) return 0; /* nothing written: caller queues the message */
    if (off < (uint32_t)sizeof(*m)) {
        /* Partial write: park the remainder; it must be the next bytes on
         * the wire, before any other message. */
        memcpy(&ctx->send_part, m, sizeof(*m));
        ctx->send_part_off = off;
    }
    return 1;
}

/* Flush any coalesced IN_MOUSE_MOVE while holding ctx->io_mtx */
static void flush_pending_move_locked(EntropicHwcCtx *ctx) {
    if (!ctx->has_pending_move) return;
    InputMsg mv;
    mv.type = IN_MOUSE_MOVE;
    mv.a = ctx->pending_move_x;
    mv.b = ctx->pending_move_y;
    mv.c = 0;
    mv.d = 0;
    mv.e = 0;
    ctx->has_pending_move = false;
    ctx->last_move_send_ns = hwc_now_ns();

    if (ctx->sock_fd >= 0 && ctx->in_head == ctx->in_tail) {
        if (hwc_send_msg_locked(ctx, &mv) == 1) return;
    }
    if (ctx->in_head != ctx->in_tail) {
        uint32_t prev = (ctx->in_tail + INPUT_RING_CAP - 1u) % INPUT_RING_CAP;
        if (ctx->in_ring[prev].type == IN_MOUSE_MOVE) {
            ctx->in_ring[prev].a = mv.a;
            ctx->in_ring[prev].b = mv.b;
            return;
        }
    }
    uint32_t next_tail = (ctx->in_tail + 1u) % INPUT_RING_CAP;
    if (next_tail == ctx->in_head) {
        ctx->in_head = (ctx->in_head + 1u) % INPUT_RING_CAP;
    }
    ctx->in_ring[ctx->in_tail] = mv;
    ctx->in_tail = next_tail;
}

/* Queue or transmit a 24-byte InputMsg to entropic-presentd */
static void send_or_queue_input(EntropicHwcCtx *ctx, uint32_t type, int32_t a, int32_t b, int32_t c) {
    InputMsg msg;
    msg.type = type;
    msg.a = a;
    msg.b = b;
    msg.c = c;
    msg.d = 0;
    msg.e = 0;

    bool should_wake = false;
    pthread_mutex_lock(&ctx->io_mtx);
    if (type == IN_MOUSE_MOVE) {
        uint64_t now = hwc_now_ns();
        if (ctx->sock_fd >= 0 && ctx->last_move_send_ns != 0ull && (now - ctx->last_move_send_ns) < 3500000ull) {
            bool was_pending = ctx->has_pending_move;
            ctx->has_pending_move = true;
            ctx->pending_move_x = a;
            ctx->pending_move_y = b;
            pthread_mutex_unlock(&ctx->io_mtx);
            if (!was_pending && ctx->wake_efd >= 0) {
                uint64_t one = 1ull;
                ssize_t w = write(ctx->wake_efd, &one, sizeof(one));
                (void)w;
            }
            return;
        }
        ctx->has_pending_move = false;
        ctx->last_move_send_ns = now;
    } else if (ctx->has_pending_move) {
        /* Guarantee exact cursor coordinate lands before any click/scroll/key */
        flush_pending_move_locked(ctx);
    }

    if (ctx->sock_fd >= 0 && ctx->in_head == ctx->in_tail) {
        if (hwc_send_msg_locked(ctx, &msg) == 1) {
            pthread_mutex_unlock(&ctx->io_mtx);
            return;
        }
    }
    /* Coalesce consecutive mouse moves if ring has queued items */
    if (type == IN_MOUSE_MOVE && ctx->in_head != ctx->in_tail) {
        uint32_t prev = (ctx->in_tail + INPUT_RING_CAP - 1u) % INPUT_RING_CAP;
        if (ctx->in_ring[prev].type == IN_MOUSE_MOVE) {
            ctx->in_ring[prev].a = a;
            ctx->in_ring[prev].b = b;
            pthread_mutex_unlock(&ctx->io_mtx);
            return;
        }
    }
    uint32_t next_tail = (ctx->in_tail + 1u) % INPUT_RING_CAP;
    if (next_tail == ctx->in_head) {
        ctx->in_head = (ctx->in_head + 1u) % INPUT_RING_CAP;
    }
    ctx->in_ring[ctx->in_tail] = msg;
    ctx->in_tail = next_tail;
    should_wake = true;
    pthread_mutex_unlock(&ctx->io_mtx);

    if (should_wake && ctx->wake_efd >= 0) {
        uint64_t one = 1ull;
        ssize_t w = write(ctx->wake_efd, &one, sizeof(one));
        (void)w;
    }
}

static void flush_queued_inputs(EntropicHwcCtx *ctx) {
    pthread_mutex_lock(&ctx->io_mtx);
    if (ctx->has_pending_move && (hwc_now_ns() - ctx->last_move_send_ns) >= 3500000ull) {
        flush_pending_move_locked(ctx);
    }
    /* N6: a parked partial tail is always drained before the ring, and a
     * ring entry is only consumed once its message is fully written or
     * parked — never half-sent and then re-sent from the start. */
    while (ctx->sock_fd >= 0 && (ctx->send_part_off > 0 || ctx->in_head != ctx->in_tail)) {
        if (ctx->send_part_off > 0) {
            int rc = hwc_flush_part_locked(ctx);
            if (rc != 1) break; /* 0 = socket would block again; -1 = fatal */
            continue;
        }
        const InputMsg *m = &ctx->in_ring[ctx->in_head];
        if (hwc_send_msg_locked(ctx, m) != 1) break;
        ctx->in_head = (ctx->in_head + 1u) % INPUT_RING_CAP;
    }
    pthread_mutex_unlock(&ctx->io_mtx);
}

/* ==================== VULKAN DMA-BUF -> AHB BRIDGE ==================== */

static void vk_clear_slot_imports_locked(EntropicHwcCtx *ctx) {
    VkDmabufBridge *v = &ctx->vk;
    if (!v->ready || v->device == VK_NULL_HANDLE) return;
    v->QueueWaitIdle(v->queue);
    for (uint32_t i = 0; i < DESKTOP_SLOTS; i++) {
        if (v->slot_images[i] != VK_NULL_HANDLE) {
            v->DestroyImage(v->device, v->slot_images[i], NULL);
            v->slot_images[i] = VK_NULL_HANDLE;
        }
        if (v->slot_mems[i] != VK_NULL_HANDLE) {
            v->FreeMemory(v->device, v->slot_mems[i], NULL);
            v->slot_mems[i] = VK_NULL_HANDLE;
        }
    }
    v->bound_w = 0;
    v->bound_h = 0;
}

static void vk_teardown_locked(EntropicHwcCtx *ctx) {
    VkDmabufBridge *v = &ctx->vk;
    vk_clear_slot_imports_locked(ctx);
    if (v->device != VK_NULL_HANDLE) {
        if (v->fence != VK_NULL_HANDLE) v->DestroyFence(v->device, v->fence, NULL);
        if (v->cmd_pool != VK_NULL_HANDLE) v->DestroyCommandPool(v->device, v->cmd_pool, NULL);
        v->DestroyDevice(v->device, NULL);
    }
    if (v->instance != VK_NULL_HANDLE && v->DestroyInstance) {
        v->DestroyInstance(v->instance, NULL);
    }
    if (v->lib_handle) {
        dlclose(v->lib_handle);
    }
    memset(v, 0, sizeof(*v));
}

static int vk_find_mem_type(const VkDmabufBridge *v, uint32_t type_bits) {
    for (uint32_t i = 0; i < v->mem_props.memoryTypeCount; i++) {
        if (type_bits & (1u << i)) return (int)i;
    }
    return -1;
}

static bool vk_init_if_needed_locked(EntropicHwcCtx *ctx) {
    VkDmabufBridge *v = &ctx->vk;
    if (v->attempted) return v->ready;
    v->attempted = true;

    v->lib_handle = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!v->lib_handle) return false;

    v->GetInstanceProcAddr = (PFN_vkGetInstanceProcAddr)dlsym(v->lib_handle, "vkGetInstanceProcAddr");
    if (!v->GetInstanceProcAddr) return false;
    v->CreateInstance = (PFN_vkCreateInstance)v->GetInstanceProcAddr(VK_NULL_HANDLE, "vkCreateInstance");
    if (!v->CreateInstance) return false;

    VkApplicationInfo app;
    memset(&app, 0, sizeof(app));
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.pApplicationName = "EntropicHWC";
    app.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo ici;
    memset(&ici, 0, sizeof(ici));
    ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    ici.pApplicationInfo = &app;
    if (v->CreateInstance(&ici, NULL, &v->instance) != VK_SUCCESS) return false;

#ifndef VK_INCOMPLETE
#define VK_INCOMPLETE 5
#endif
#define LOAD_INST(fn) v->fn = (PFN_vk##fn)v->GetInstanceProcAddr(v->instance, "vk" #fn)
    LOAD_INST(DestroyInstance);
    LOAD_INST(EnumeratePhysicalDevices);
    LOAD_INST(GetPhysicalDeviceQueueFamilyProperties);
    LOAD_INST(GetPhysicalDeviceMemoryProperties);
    LOAD_INST(EnumerateDeviceExtensionProperties);
    LOAD_INST(CreateDevice);
    LOAD_INST(GetDeviceProcAddr);
#undef LOAD_INST

    if (!v->EnumeratePhysicalDevices || !v->CreateDevice || !v->GetDeviceProcAddr) return false;

    uint32_t gpu_count = 0;
    if (v->EnumeratePhysicalDevices(v->instance, &gpu_count, NULL) != VK_SUCCESS || gpu_count == 0) return false;
    VkPhysicalDevice gpus[4];
    if (gpu_count > 4) gpu_count = 4;
    /* B4: the buffer call may fail even after the count call succeeded — unchecked it
     * left garbage stack data in gpus[0], feeding an invalid dispatchable handle to
     * every later driver entry point (UB inside the HWC process). */
    VkResult enum_rc = v->EnumeratePhysicalDevices(v->instance, &gpu_count, gpus);
    if ((enum_rc != VK_SUCCESS && enum_rc != VK_INCOMPLETE) || gpu_count == 0) return false;
    v->phys_dev = gpus[0];

    uint32_t ext_count = 0;
    v->EnumerateDeviceExtensionProperties(v->phys_dev, NULL, &ext_count, NULL);
    if (ext_count == 0 || ext_count > 1024) return false;
    VkExtensionProperties *exts = (VkExtensionProperties *)calloc(ext_count, sizeof(VkExtensionProperties));
    if (!exts) return false;
    v->EnumerateDeviceExtensionProperties(v->phys_dev, NULL, &ext_count, exts);

    bool has_ext_fd = false, has_dmabuf = false, has_ahb = false, has_fence_fd = false, has_q_foreign = false;
    for (uint32_t i = 0; i < ext_count; i++) {
        if (strcmp(exts[i].extensionName, VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME) == 0) has_ext_fd = true;
        else if (strcmp(exts[i].extensionName, VK_EXT_EXTERNAL_MEMORY_DMA_BUF_EXTENSION_NAME) == 0) has_dmabuf = true;
        else if (strcmp(exts[i].extensionName, VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME) == 0) has_ahb = true;
        else if (strcmp(exts[i].extensionName, VK_KHR_EXTERNAL_FENCE_FD_EXTENSION_NAME) == 0) has_fence_fd = true;
        else if (strcmp(exts[i].extensionName, VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME) == 0) has_q_foreign = true;
    }
    free(exts);

    if (!has_ext_fd || !has_dmabuf || !has_ahb) {
        ALOGI("Host Vulkan lacks VK_EXT_external_memory_dma_buf; DMA-BUF commits will use direct mmap+NEON");
        return false;
    }

    uint32_t qf_count = 0;
    v->GetPhysicalDeviceQueueFamilyProperties(v->phys_dev, &qf_count, NULL);
    VkQueueFamilyProperties qfs[8];
    if (qf_count > 8) qf_count = 8;
    v->GetPhysicalDeviceQueueFamilyProperties(v->phys_dev, &qf_count, qfs);
    int chosen_q = -1;
    for (uint32_t i = 0; i < qf_count; i++) {
        if (qfs[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) {
            chosen_q = (int)i;
            break;
        }
    }
    if (chosen_q < 0) return false;
    v->queue_family = (uint32_t)chosen_q;
    v->GetPhysicalDeviceMemoryProperties(v->phys_dev, &v->mem_props);

    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci;
    memset(&qci, 0, sizeof(qci));
    qci.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    qci.queueFamilyIndex = v->queue_family;
    qci.queueCount = 1;
    qci.pQueuePriorities = &prio;

    const char *enabled_exts[6];
    uint32_t n_enabled = 0;
    enabled_exts[n_enabled++] = VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME;
    enabled_exts[n_enabled++] = VK_EXT_EXTERNAL_MEMORY_DMA_BUF_EXTENSION_NAME;
    enabled_exts[n_enabled++] = VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME;
    if (has_q_foreign) enabled_exts[n_enabled++] = VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME;
    if (has_fence_fd) enabled_exts[n_enabled++] = VK_KHR_EXTERNAL_FENCE_FD_EXTENSION_NAME;

    VkDeviceCreateInfo dci;
    memset(&dci, 0, sizeof(dci));
    dci.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    dci.queueCreateInfoCount = 1;
    dci.pQueueCreateInfos = &qci;
    dci.enabledExtensionCount = n_enabled;
    dci.ppEnabledExtensionNames = enabled_exts;

    if (v->CreateDevice(v->phys_dev, &dci, NULL, &v->device) != VK_SUCCESS) return false;

#define LOAD_DEV(fn) v->fn = (PFN_vk##fn)v->GetDeviceProcAddr(v->device, "vk" #fn)
    LOAD_DEV(DestroyDevice);
    LOAD_DEV(GetDeviceQueue);
    LOAD_DEV(CreateCommandPool);
    LOAD_DEV(DestroyCommandPool);
    LOAD_DEV(AllocateCommandBuffers);
    LOAD_DEV(BeginCommandBuffer);
    LOAD_DEV(EndCommandBuffer);
    LOAD_DEV(ResetCommandBuffer);
    LOAD_DEV(CreateImage);
    LOAD_DEV(DestroyImage);
    LOAD_DEV(GetImageMemoryRequirements);
    LOAD_DEV(AllocateMemory);
    LOAD_DEV(FreeMemory);
    LOAD_DEV(BindImageMemory);
    LOAD_DEV(CmdPipelineBarrier);
    LOAD_DEV(CmdBlitImage);
    LOAD_DEV(CreateFence);
    LOAD_DEV(DestroyFence);
    LOAD_DEV(ResetFences);
    LOAD_DEV(WaitForFences);
    LOAD_DEV(QueueSubmit);
    LOAD_DEV(QueueWaitIdle);
#undef LOAD_DEV
    v->GetAhbProps = (PFN_vkGetAndroidHardwareBufferPropertiesANDROID)
        v->GetDeviceProcAddr(v->device, "vkGetAndroidHardwareBufferPropertiesANDROID");
    v->GetFenceFdKHR = has_fence_fd
        ? (PFN_vkGetFenceFdKHR)v->GetDeviceProcAddr(v->device, "vkGetFenceFdKHR")
        : NULL;
    v->has_sync_fd = (v->GetFenceFdKHR != NULL);

    if (!v->GetAhbProps || !v->CmdBlitImage || !v->QueueSubmit) return false;
    v->GetDeviceQueue(v->device, v->queue_family, 0, &v->queue);

    VkCommandPoolCreateInfo cpci;
    memset(&cpci, 0, sizeof(cpci));
    cpci.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
    cpci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    cpci.queueFamilyIndex = v->queue_family;
    if (v->CreateCommandPool(v->device, &cpci, NULL, &v->cmd_pool) != VK_SUCCESS) return false;

    VkCommandBufferAllocateInfo cbai;
    memset(&cbai, 0, sizeof(cbai));
    cbai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cbai.commandPool = v->cmd_pool;
    cbai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbai.commandBufferCount = 1;
    if (v->AllocateCommandBuffers(v->device, &cbai, &v->cmd_buf) != VK_SUCCESS) return false;

    VkExportFenceCreateInfo efci;
    memset(&efci, 0, sizeof(efci));
    efci.sType = VK_STRUCTURE_TYPE_EXPORT_FENCE_CREATE_INFO;
    efci.handleTypes = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT;

    VkFenceCreateInfo fci;
    memset(&fci, 0, sizeof(fci));
    fci.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    fci.pNext = v->has_sync_fd ? &efci : NULL;
    if (v->CreateFence(v->device, &fci, NULL, &v->fence) != VK_SUCCESS) {
        v->has_sync_fd = false;
        fci.pNext = NULL;
        if (v->CreateFence(v->device, &fci, NULL, &v->fence) != VK_SUCCESS) return false;
    }

    v->ready = true;
    ALOGI("Host Vulkan DMA-BUF -> AHardwareBuffer zero-CPU-copy engine READY (sync_fd=%d)", v->has_sync_fd);
    return true;
}

static bool vk_ensure_slot_ahb_imported_locked(EntropicHwcCtx *ctx, int slot_idx) {
    VkDmabufBridge *v = &ctx->vk;
    if (!v->ready) return false;
    if (v->bound_w != ctx->alloc_w || v->bound_h != ctx->alloc_h) {
        vk_clear_slot_imports_locked(ctx);
        v->bound_w = ctx->alloc_w;
        v->bound_h = ctx->alloc_h;
    }
    if (v->slot_images[slot_idx] != VK_NULL_HANDLE) return true;

    AHardwareBuffer *ahb = ctx->slots[slot_idx].ahb;
    if (!ahb) return false;

    VkAndroidHardwareBufferPropertiesANDROID ahb_props;
    memset(&ahb_props, 0, sizeof(ahb_props));
    ahb_props.sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID;
    if (v->GetAhbProps(v->device, ahb, &ahb_props) != VK_SUCCESS) return false;

    VkExternalMemoryImageCreateInfo ext_ici;
    memset(&ext_ici, 0, sizeof(ext_ici));
    ext_ici.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO;
    ext_ici.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;

    VkImageCreateInfo ici;
    memset(&ici, 0, sizeof(ici));
    ici.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    ici.pNext = &ext_ici;
    ici.imageType = VK_IMAGE_TYPE_2D;
    ici.format = VK_FORMAT_R8G8B8A8_UNORM;
    ici.extent.width = ctx->alloc_w;
    ici.extent.height = ctx->alloc_h;
    ici.extent.depth = 1;
    ici.mipLevels = 1;
    ici.arrayLayers = 1;
    ici.samples = VK_SAMPLE_COUNT_1_BIT;
    ici.tiling = VK_IMAGE_TILING_OPTIMAL;
    ici.usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
    ici.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    ici.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

    VkImage img = VK_NULL_HANDLE;
    if (v->CreateImage(v->device, &ici, NULL, &img) != VK_SUCCESS) return false;

    int mem_idx = vk_find_mem_type(v, ahb_props.memoryTypeBits);
    if (mem_idx < 0) {
        v->DestroyImage(v->device, img, NULL);
        return false;
    }

    VkMemoryDedicatedAllocateInfo ded;
    memset(&ded, 0, sizeof(ded));
    ded.sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO;
    ded.image = img;

    VkImportAndroidHardwareBufferInfoANDROID imp_ahb;
    memset(&imp_ahb, 0, sizeof(imp_ahb));
    imp_ahb.sType = VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID;
    imp_ahb.pNext = &ded;
    imp_ahb.buffer = ahb;

    VkMemoryAllocateInfo mai;
    memset(&mai, 0, sizeof(mai));
    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mai.pNext = &imp_ahb;
    mai.allocationSize = ahb_props.allocationSize;
    mai.memoryTypeIndex = (uint32_t)mem_idx;

    VkDeviceMemory mem = VK_NULL_HANDLE;
    if (v->AllocateMemory(v->device, &mai, NULL, &mem) != VK_SUCCESS) {
        v->DestroyImage(v->device, img, NULL);
        return false;
    }
    if (v->BindImageMemory(v->device, img, mem, 0) != VK_SUCCESS) {
        v->FreeMemory(v->device, mem, NULL);
        v->DestroyImage(v->device, img, NULL);
        return false;
    }
    v->slot_images[slot_idx] = img;
    v->slot_mems[slot_idx] = mem;
    return true;
}

/* Imports guest dmabuf_fd (dup'd so caller still owns original fd) and GPU-blits straight into slot AHB */
static bool vk_blit_dmabuf_to_slot_locked(
    EntropicHwcCtx *ctx,
    int             slot_idx,
    int             dmabuf_fd,
    uint32_t        src_w,
    uint32_t        src_h,
    int            *out_acquire_fence_fd
) {
    *out_acquire_fence_fd = -1;
    if (!vk_init_if_needed_locked(ctx)) return false;
    if (!vk_ensure_slot_ahb_imported_locked(ctx, slot_idx)) return false;

    VkDmabufBridge *v = &ctx->vk;
    int dup_fd = fcntl(dmabuf_fd, F_DUPFD_CLOEXEC, 0);
    if (dup_fd < 0) return false;

    VkExternalMemoryImageCreateInfo ext_ici;
    memset(&ext_ici, 0, sizeof(ext_ici));
    ext_ici.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO;
    ext_ici.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT;

    VkImageCreateInfo ici;
    memset(&ici, 0, sizeof(ici));
    ici.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    ici.pNext = &ext_ici;
    ici.imageType = VK_IMAGE_TYPE_2D;
    ici.format = VK_FORMAT_B8G8R8A8_UNORM;
    ici.extent.width = src_w;
    ici.extent.height = src_h;
    ici.extent.depth = 1;
    ici.mipLevels = 1;
    ici.arrayLayers = 1;
    ici.samples = VK_SAMPLE_COUNT_1_BIT;
    ici.tiling = VK_IMAGE_TILING_LINEAR;
    ici.usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
    ici.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    ici.initialLayout = VK_IMAGE_LAYOUT_PREINITIALIZED;

    VkImage src_img = VK_NULL_HANDLE;
    if (v->CreateImage(v->device, &ici, NULL, &src_img) != VK_SUCCESS) {
        close(dup_fd);
        return false;
    }

    VkMemoryRequirements req;
    v->GetImageMemoryRequirements(v->device, src_img, &req);
    int mem_idx = vk_find_mem_type(v, req.memoryTypeBits);
    if (mem_idx < 0) {
        v->DestroyImage(v->device, src_img, NULL);
        close(dup_fd);
        return false;
    }

    struct stat st;
    VkDeviceSize alloc_sz = req.size;
    if (fstat(dup_fd, &st) == 0 && (VkDeviceSize)st.st_size > alloc_sz) {
        alloc_sz = (VkDeviceSize)st.st_size;
    }

    VkImportMemoryFdInfoKHR imp_fd;
    memset(&imp_fd, 0, sizeof(imp_fd));
    imp_fd.sType = VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR;
    imp_fd.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT;
    imp_fd.fd = dup_fd;

    VkMemoryAllocateInfo mai;
    memset(&mai, 0, sizeof(mai));
    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mai.pNext = &imp_fd;
    mai.allocationSize = alloc_sz;
    mai.memoryTypeIndex = (uint32_t)mem_idx;

    VkDeviceMemory src_mem = VK_NULL_HANDLE;
    if (v->AllocateMemory(v->device, &mai, NULL, &src_mem) != VK_SUCCESS) {
        close(dup_fd); /* Only close on failure; VK_SUCCESS steals fd ownership */
        v->DestroyImage(v->device, src_img, NULL);
        return false;
    }
    if (v->BindImageMemory(v->device, src_img, src_mem, 0) != VK_SUCCESS) {
        v->FreeMemory(v->device, src_mem, NULL);
        v->DestroyImage(v->device, src_img, NULL);
        return false;
    }

    v->ResetFences(v->device, 1, &v->fence);
    v->ResetCommandBuffer(v->cmd_buf, 0);

    VkCommandBufferBeginInfo cbbi;
    memset(&cbbi, 0, sizeof(cbbi));
    cbbi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    cbbi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    v->BeginCommandBuffer(v->cmd_buf, &cbbi);

    VkImage dst_img = v->slot_images[slot_idx];
    VkImageMemoryBarrier pre[2];
    memset(pre, 0, sizeof(pre));
    pre[0].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    pre[0].srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT;
    pre[0].dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
    pre[0].oldLayout = VK_IMAGE_LAYOUT_PREINITIALIZED;
    pre[0].newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    pre[0].srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    pre[0].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    pre[0].image = src_img;
    pre[0].subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    pre[0].subresourceRange.levelCount = 1;
    pre[0].subresourceRange.layerCount = 1;

    pre[1].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    pre[1].srcAccessMask = 0;
    pre[1].dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    pre[1].oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    pre[1].newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    pre[1].srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    pre[1].dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    pre[1].image = dst_img;
    pre[1].subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    pre[1].subresourceRange.levelCount = 1;
    pre[1].subresourceRange.layerCount = 1;

    v->CmdPipelineBarrier(
        v->cmd_buf,
        VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
        VK_PIPELINE_STAGE_TRANSFER_BIT,
        0, 0, NULL, 0, NULL, 2, pre);

    VkImageBlit blit;
    memset(&blit, 0, sizeof(blit));
    blit.srcSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    blit.srcSubresource.layerCount = 1;
    blit.srcOffsets[1].x = (int32_t)src_w;
    blit.srcOffsets[1].y = (int32_t)src_h;
    blit.srcOffsets[1].z = 1;
    blit.dstSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    blit.dstSubresource.layerCount = 1;
    blit.dstOffsets[1].x = (int32_t)ctx->alloc_w;
    blit.dstOffsets[1].y = (int32_t)ctx->alloc_h;
    blit.dstOffsets[1].z = 1;

    v->CmdBlitImage(
        v->cmd_buf,
        src_img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        dst_img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        1, &blit, VK_FILTER_LINEAR);

    VkImageMemoryBarrier post;
    memset(&post, 0, sizeof(post));
    post.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    post.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    post.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT;
    post.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    post.newLayout = VK_IMAGE_LAYOUT_GENERAL;
    post.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    post.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    post.image = dst_img;
    post.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    post.subresourceRange.levelCount = 1;
    post.subresourceRange.layerCount = 1;

    v->CmdPipelineBarrier(
        v->cmd_buf,
        VK_PIPELINE_STAGE_TRANSFER_BIT,
        VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
        0, 0, NULL, 0, NULL, 1, &post);

    v->EndCommandBuffer(v->cmd_buf);

    VkSubmitInfo si;
    memset(&si, 0, sizeof(si));
    si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    si.commandBufferCount = 1;
    si.pCommandBuffers = &v->cmd_buf;

    bool ok = (v->QueueSubmit(v->queue, 1, &si, v->fence) == VK_SUCCESS);
    if (ok) {
        /* Wait for the blit to complete BEFORE exporting the SYNC_FD (VUID for
         * vkGetFenceFdKHR with SYNC_FD requires the fence to be signaled). Waiting
         * first also removes the old stall: the fence's payload was moved out by the
         * export, so the post-export WaitForFences could only ever run the full 32ms
         * timeout — capping this present path at ~31 fps. A frame blit normally
         * completes in well under a millisecond, so this bounded wait is cheap and the
         * exported sync fd is already complete for the buffer consumer. */
        VkResult waited = v->WaitForFences(v->device, 1, &v->fence, VK_TRUE, 32000000ull);
        if (waited != VK_SUCCESS) {
            /* Pathological GPU hang fallback: give the fence a final grace window so the
             * next ResetFences cannot be applied to a still-pending fence (UB), but never
             * block this thread unbounded. */
            waited = v->WaitForFences(v->device, 1, &v->fence, VK_TRUE, 128000000ull);
            if (waited != VK_SUCCESS) {
                ALOGW("vk_blit: fence did not signal within 160ms; skipping sync_fd export");
            }
        }
        if (v->has_sync_fd && v->GetFenceFdKHR && waited == VK_SUCCESS) {
            VkFenceGetFdInfoKHR fg;
            memset(&fg, 0, sizeof(fg));
            fg.sType = VK_STRUCTURE_TYPE_FENCE_GET_FD_INFO_KHR;
            fg.fence = v->fence;
            fg.handleType = VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT;
            int sfd = -1;
            if (v->GetFenceFdKHR(v->device, &fg, &sfd) == VK_SUCCESS && sfd >= 0) {
                /* Export moves the payload out: the fence is left unsignaled and is
                 * reusable by the next commit's ResetFences without a reset race. A
                 * signaled fence may legitimately export fd == -1 (no wait needed). */
                *out_acquire_fence_fd = sfd;
            }
        }
    }

    v->DestroyImage(v->device, src_img, NULL);
    v->FreeMemory(v->device, src_mem, NULL);
    return ok;
}

/* ==================== AHardwareBuffer & ASurfaceControl LIFECYCLE ==================== */

static void free_ahb_slots_locked(EntropicHwcCtx *ctx) {
    vk_clear_slot_imports_locked(ctx);
    for (uint32_t i = 0; i < DESKTOP_SLOTS; i++) {
        wait_and_consume_slot_fence(ctx->cb_shared, (int)i);
        if (ctx->slots[i].ahb) {
            AHardwareBuffer_release(ctx->slots[i].ahb);
            ctx->slots[i].ahb = NULL;
        }
        ctx->slots[i].last_seq = 0;
    }
    ctx->alloc_w = 0;
    ctx->alloc_h = 0;
    ctx->active_slot = -1;
    ctx->next_slot = 0;
}

static void free_cursor_ahb_locked(EntropicHwcCtx *ctx) {
    for (uint32_t i = 0; i < CURSOR_SLOTS; i++) {
        if (ctx->cursor_ahb[i]) {
            AHardwareBuffer_release(ctx->cursor_ahb[i]);
            ctx->cursor_ahb[i] = NULL;
        }
    }
    ctx->cursor_buffer_valid = false;
}

static bool ensure_ahb_slots_locked(EntropicHwcCtx *ctx, uint32_t w, uint32_t h) {
    if (w == 0 || h == 0) return false;
    if (ctx->alloc_w == w && ctx->alloc_h == h && ctx->slots[0].ahb != NULL) {
        return true;
    }
    free_ahb_slots_locked(ctx);

    static const uint32_t k_formats[2] = {
        AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM,
        AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM
    };
    static const uint64_t k_usages[3] = {
        AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
            AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
            AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN,
        AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
            AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN,
        AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
            AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
            AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
            AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN
    };

    uint32_t chosen_fmt = 0;
    uint64_t chosen_usage = 0;
    for (size_t fi = 0; fi < 2 && chosen_fmt == 0; fi++) {
        for (size_t ui = 0; ui < 3; ui++) {
            AHardwareBuffer_Desc probe;
            memset(&probe, 0, sizeof(probe));
            probe.width = w;
            probe.height = h;
            probe.layers = 1;
            probe.format = k_formats[fi];
            probe.usage = k_usages[ui];
            if (AHardwareBuffer_isSupported(&probe)) {
                chosen_fmt = k_formats[fi];
                chosen_usage = k_usages[ui];
                break;
            }
        }
    }
    if (chosen_fmt == 0) {
        chosen_fmt = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
        chosen_usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN;
    }

    for (uint32_t i = 0; i < DESKTOP_SLOTS; i++) {
        AHardwareBuffer_Desc desc;
        memset(&desc, 0, sizeof(desc));
        desc.width = w;
        desc.height = h;
        desc.layers = 1;
        desc.format = chosen_fmt;
        desc.usage = chosen_usage;

        AHardwareBuffer *ahb = NULL;
        int rc = AHardwareBuffer_allocate(&desc, &ahb);
        if (rc != 0 || ahb == NULL) {
            hwc_trace(ctx, "AHB_ALLOC_FAIL slot=%u %ux%u fmt=%u usage=0x%llx rc=%d",
                      i, w, h, chosen_fmt, (unsigned long long)chosen_usage, rc);
            free_ahb_slots_locked(ctx);
            return false;
        }
        AHardwareBuffer_Desc actual;
        memset(&actual, 0, sizeof(actual));
        AHardwareBuffer_describe(ahb, &actual);
        ctx->slots[i].ahb = ahb;
        ctx->slots[i].stride_pixels = (actual.stride > 0) ? actual.stride : w;
        ctx->slots[i].format = chosen_fmt;
        ctx->slots[i].usage = chosen_usage;
        ctx->slots[i].last_seq = 0;
    }

    ctx->alloc_w = w;
    ctx->alloc_h = h;
    hwc_trace(ctx, "AHB_ALLOC slots=%u %ux%u fmt=%u usage=0x%llx stride_px=%u overlay=%d",
              DESKTOP_SLOTS, w, h, chosen_fmt, (unsigned long long)chosen_usage,
              ctx->slots[0].stride_pixels,
              (chosen_usage & AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY) ? 1 : 0);
    return true;
}

static bool ensure_cursor_ahb_locked(EntropicHwcCtx *ctx) {
    if (ctx->cursor_ahb[0] != NULL && ctx->cursor_ahb[1] != NULL) return true;
    free_cursor_ahb_locked(ctx);

    uint64_t usage = AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY |
                     AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                     AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN;
    AHardwareBuffer_Desc desc;
    memset(&desc, 0, sizeof(desc));
    desc.width = CURSOR_MAX_DIM;
    desc.height = CURSOR_MAX_DIM;
    desc.layers = 1;
    desc.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
    desc.usage = usage;
    if (!AHardwareBuffer_isSupported(&desc)) {
        desc.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN;
    }

    for (uint32_t i = 0; i < CURSOR_SLOTS; i++) {
        if (AHardwareBuffer_allocate(&desc, &ctx->cursor_ahb[i]) != 0 || !ctx->cursor_ahb[i]) {
            free_cursor_ahb_locked(ctx);
            return false;
        }
    }
    return true;
}

/* Applies cursor_sc hardware overlay geometry at full touch rate (120/240 Hz) */
static void apply_cursor_geometry_tx_locked(EntropicHwcCtx *ctx, ASurfaceTransaction *tx, AHardwareBuffer *new_buf) {
    if (!ctx->cursor_sc) return;
    if (!ctx->cursor_visible || !ctx->cursor_buffer_valid || ctx->cursor_w == 0 || ctx->cursor_h == 0 ||
        ctx->fb_w == 0 || ctx->fb_h == 0 || ctx->surface_w <= 0 || ctx->surface_h <= 0) {
        ASurfaceTransaction_setVisibility(tx, ctx->cursor_sc, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
        return;
    }

    float sx = (float)ctx->view_w / (float)ctx->fb_w;
    float sy = (float)ctx->view_h / (float)ctx->fb_h;
    int32_t cw_px = (int32_t)((float)ctx->cursor_w * sx + 0.5f);
    int32_t ch_px = (int32_t)((float)ctx->cursor_h * sy + 0.5f);
    if (cw_px < 1) cw_px = 1;
    if (ch_px < 1) ch_px = 1;

    int32_t dst_l = ctx->view_left + (int32_t)(((float)ctx->pointer_x - (float)ctx->cursor_xhot) * sx);
    int32_t dst_t = ctx->view_top  + (int32_t)(((float)ctx->pointer_y - (float)ctx->cursor_yhot) * sy);
    int32_t dst_r = dst_l + cw_px;
    int32_t dst_b = dst_t + ch_px;

    int32_t src_l = 0, src_t = 0;
    int32_t src_r = (int32_t)ctx->cursor_w;
    int32_t src_b = (int32_t)ctx->cursor_h;

    /* Clip cleanly against [0, surface_w/h] so source & destination rects always remain > 0 */
    if (dst_l < 0) {
        int32_t cut = -dst_l;
        src_l += (cut * (int32_t)ctx->cursor_w) / cw_px;
        dst_l = 0;
    }
    if (dst_t < 0) {
        int32_t cut = -dst_t;
        src_t += (cut * (int32_t)ctx->cursor_h) / ch_px;
        dst_t = 0;
    }
    if (dst_r > ctx->surface_w) {
        int32_t cut = dst_r - ctx->surface_w;
        src_r -= (cut * (int32_t)ctx->cursor_w) / cw_px;
        dst_r = ctx->surface_w;
    }
    if (dst_b > ctx->surface_h) {
        int32_t cut = dst_b - ctx->surface_h;
        src_b -= (cut * (int32_t)ctx->cursor_h) / ch_px;
        dst_b = ctx->surface_h;
    }

    if (dst_r <= dst_l || dst_b <= dst_t || src_r <= src_l || src_b <= src_t) {
        ASurfaceTransaction_setVisibility(tx, ctx->cursor_sc, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
        return;
    }

    ARect src_rect = { src_l, src_t, src_r, src_b };
    ARect dst_rect = { dst_l, dst_t, dst_r, dst_b };
    if (new_buf != NULL) {
        ASurfaceTransaction_setBuffer(tx, ctx->cursor_sc, new_buf, -1);
    }
    ASurfaceTransaction_setBufferTransparency(tx, ctx->cursor_sc, ASURFACE_TRANSACTION_TRANSPARENCY_TRANSLUCENT);
    ASurfaceTransaction_setZOrder(tx, ctx->cursor_sc, 10);
    ASurfaceTransaction_setGeometry(tx, ctx->cursor_sc, &src_rect, &dst_rect, 0);
    ASurfaceTransaction_setVisibility(tx, ctx->cursor_sc, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
}

static void upload_cursor_sprite_locked(EntropicHwcCtx *ctx) {
    if (!ctx->cursor_sc || !ensure_cursor_ahb_locked(ctx)) return;

    uint32_t cw = 12u, ch = 12u, xhot = 0u, yhot = 0u;
    bool vis = true;
    const uint8_t *src_rgba = NULL;

    if (ctx->ctrl_map != NULL) {
        const CtrlHeader *hdr = (const CtrlHeader *)ctx->ctrl_map;
        if (hdr->magic == CTRL_MAGIC) {
            uint32_t hw = hdr->cursor_w;
            uint32_t hh = hdr->cursor_h;
            vis = (hdr->cursor_visible != 0u);
            /* N11: explicit bounds check. The ctrl arena can be a SHORT
             * hdr_fallback mapping (exactly sizeof(CtrlHeader), i.e. no
             * cursor-plane bytes at CURSOR_OFFSET). Reading the sprite from
             * such a mapping would run past ctrl_map_len (previously it
             * silently read a zero-filled tail → invisible cursor); fall
             * back to the built-in pointer instead. */
            if (vis && hw > 0u && hh > 0u && hw <= CURSOR_MAX_DIM && hh <= CURSOR_MAX_DIM &&
                (size_t)CURSOR_OFFSET + (size_t)hw * (size_t)hh * 4u <= ctx->ctrl_map_len) {
                cw = hw;
                ch = hh;
                xhot = hdr->cursor_xhot;
                yhot = hdr->cursor_yhot;
                src_rgba = ctx->ctrl_map + CURSOR_OFFSET;
            }
        }
    }

    int slot = (ctx->cursor_slot + 1) % (int)CURSOR_SLOTS;
    AHardwareBuffer *ahb = ctx->cursor_ahb[slot];
    AHardwareBuffer_Planes planes;
    memset(&planes, 0, sizeof(planes));
    uint8_t *dst_ptr = NULL;
    uint32_t dst_stride = CURSOR_MAX_DIM * 4u;

    if (AHardwareBuffer_lockPlanes(ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, &planes) == 0 &&
        planes.planeCount >= 1 && planes.planes[0].data != NULL) {
        dst_ptr = (uint8_t *)planes.planes[0].data;
        if (planes.planes[0].rowStride > 0) dst_stride = planes.planes[0].rowStride;
    } else {
        void *vaddr = NULL;
        AHardwareBuffer_Desc d;
        AHardwareBuffer_describe(ahb, &d);
        if (AHardwareBuffer_lock(ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, &vaddr) == 0 && vaddr != NULL) {
            dst_ptr = (uint8_t *)vaddr;
            dst_stride = ((d.stride > 0) ? d.stride : CURSOR_MAX_DIM) * 4u;
        }
    }
    if (!dst_ptr) return;

    for (uint32_t y = 0; y < CURSOR_MAX_DIM; y++) {
        memset(dst_ptr + (size_t)y * dst_stride, 0, CURSOR_MAX_DIM * 4u);
    }

    if (src_rgba != NULL) {
        for (uint32_t y = 0; y < ch; y++) {
            memcpy(dst_ptr + (size_t)y * dst_stride, src_rgba + (size_t)y * cw * 4u, (size_t)cw * 4u);
        }
    } else {
        /* Crisp high-contrast premultiplied hardware fallback pointer */
        for (uint32_t y = 0; y < 12u; y++) {
            uint8_t *row = dst_ptr + (size_t)y * dst_stride;
            for (uint32_t x = 0; x < 12u; x++) {
                bool inside = (x <= y && y < 10u && x < 8u);
                bool border = inside && (x == 0u || x == y || y == 9u);
                if (border) {
                    row[x * 4u + 0u] = 0u;
                    row[x * 4u + 1u] = 0u;
                    row[x * 4u + 2u] = 0u;
                    row[x * 4u + 3u] = 255u;
                } else if (inside) {
                    row[x * 4u + 0u] = 255u;
                    row[x * 4u + 1u] = 255u;
                    row[x * 4u + 2u] = 255u;
                    row[x * 4u + 3u] = 255u;
                }
            }
        }
    }

    int32_t fence = -1;
    AHardwareBuffer_unlock(ahb, &fence);
    if (fence >= 0) {
        struct pollfd p = { fence, POLLIN, 0 };
        (void)poll(&p, 1, 8);
        close(fence);
    }

    ctx->cursor_slot = slot;
    ctx->cursor_w = cw;
    ctx->cursor_h = ch;
    ctx->cursor_xhot = xhot;
    ctx->cursor_yhot = yhot;
    ctx->cursor_visible = vis;
    ctx->cursor_buffer_valid = true;

    ASurfaceTransaction *tx = ASurfaceTransaction_create();
    apply_cursor_geometry_tx_locked(ctx, tx, ahb);
    ASurfaceTransaction_apply(tx);
    ASurfaceTransaction_delete(tx);
}

static void release_surface_locked(EntropicHwcCtx *ctx) {
    if (ctx->desktop_sc || ctx->cursor_sc || ctx->root_sc) {
        ASurfaceTransaction *tx = ASurfaceTransaction_create();
        if (ctx->cursor_sc) {
            ASurfaceTransaction_setVisibility(tx, ctx->cursor_sc, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
            ASurfaceTransaction_reparent(tx, ctx->cursor_sc, NULL);
        }
        if (ctx->desktop_sc) {
            ASurfaceTransaction_setVisibility(tx, ctx->desktop_sc, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
            ASurfaceTransaction_reparent(tx, ctx->desktop_sc, NULL);
        }
        ASurfaceTransaction_apply(tx);
        ASurfaceTransaction_delete(tx);
    }
    if (ctx->cursor_sc) {
        ASurfaceControl_release(ctx->cursor_sc);
        ctx->cursor_sc = NULL;
    }
    if (ctx->desktop_sc) {
        ASurfaceControl *dying_sc = ctx->desktop_sc;
        ctx->desktop_sc = NULL;
        /* N9: SurfaceFlinger may never deliver the completion callbacks for
         * a released surface — mark its in-flight tokens orphaned so the
         * sweep can reclaim them, and wake the worker so it re-arms its
         * poll with the bounded sweep timeout.
         * R10-5: orphan-mark (which NULLs every token's desktop_sc) must run
         * BEFORE ASurfaceControl_release — between release() and the marking
         * a concurrently-claiming callback could still deref the wrapper. */
        if (tx_token_orphan_surface(ctx->cb_shared, dying_sc, hwc_now_ns()) &&
            ctx->wake_efd >= 0) {
            uint64_t one = 1ull;
            ssize_t w = write(ctx->wake_efd, &one, sizeof(one));
            (void)w;
        }
        ASurfaceControl_release(dying_sc);
    }
    if (ctx->root_sc) {
        ASurfaceControl_release(ctx->root_sc);
        ctx->root_sc = NULL;
    }
    free_ahb_slots_locked(ctx);
    free_cursor_ahb_locked(ctx);
    if (ctx->anw) {
        ANativeWindow_release(ctx->anw);
        ctx->anw = NULL;
    }
    atomic_store_explicit(&ctx->hwc_mode, HWC_MODE_DETACHED, memory_order_release);
}

/* ==================== FRAME PRESENTATION ENGINE ==================== */

static void record_tile_history_locked(EntropicHwcCtx *ctx, uint64_t seq, const PresentPacket *pkt) {
    uint32_t idx = ctx->hist_write_idx % TILE_HISTORY_DEPTH;
    ctx->hist_seqs[idx] = seq;
    TileSet *ts = &ctx->tile_history[idx];
    ts->count = 0;
    uint32_t cnt = (pkt->rect_count <= MAX_DAMAGE_TILES) ? pkt->rect_count : MAX_DAMAGE_TILES;
    if (cnt == 0) {
        TileRect full = { 0, 0, (uint16_t)pkt->width, (uint16_t)pkt->height };
        tileset_add(ts, full, pkt->width, pkt->height);
    } else {
        for (uint32_t i = 0; i < cnt; i++) {
            tileset_add(ts, pkt->rects[i], pkt->width, pkt->height);
        }
    }
    ctx->hist_write_idx++;
}

static void build_slot_damage_locked(EntropicHwcCtx *ctx, uint64_t target_seq, uint64_t slot_last_seq, TileSet *out) {
    out->count = 0;
    if (slot_last_seq == 0 || target_seq <= slot_last_seq || (target_seq - slot_last_seq) > TILE_HISTORY_DEPTH) {
        TileRect full = { 0, 0, (uint16_t)ctx->fb_w, (uint16_t)ctx->fb_h };
        tileset_add(out, full, ctx->fb_w, ctx->fb_h);
        return;
    }
    for (uint64_t s = slot_last_seq + 1ull; s <= target_seq; s++) {
        bool found = false;
        for (uint32_t h = 0; h < TILE_HISTORY_DEPTH; h++) {
            if (ctx->hist_seqs[h] == s) {
                const TileSet *src = &ctx->tile_history[h];
                for (uint32_t k = 0; k < src->count; k++) {
                    tileset_add(out, src->tiles[k], ctx->fb_w, ctx->fb_h);
                }
                found = true;
                break;
            }
        }
        if (!found) {
            out->count = 0;
            TileRect full = { 0, 0, (uint16_t)ctx->fb_w, (uint16_t)ctx->fb_h };
            tileset_add(out, full, ctx->fb_w, ctx->fb_h);
            return;
        }
    }
    if (out->count == 0) {
        TileRect full = { 0, 0, (uint16_t)ctx->fb_w, (uint16_t)ctx->fb_h };
        tileset_add(out, full, ctx->fb_w, ctx->fb_h);
    }
}

/* Fallback scanout via ANativeWindow_lock if OEM Android 11 gralloc rejects ASurfaceControl */
static bool present_via_anw_fallback_locked(
    EntropicHwcCtx *ctx,
    const uint8_t  *src_pixels,
    uint32_t        src_stride,
    uint32_t        src_fmt
) {
    if (!ctx->anw) return false;
    ANativeWindow_setBuffersGeometry(ctx->anw, (int32_t)ctx->fb_w, (int32_t)ctx->fb_h, AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM);
    ANativeWindow_Buffer buf;
    memset(&buf, 0, sizeof(buf));
    if (ANativeWindow_lock(ctx->anw, &buf, NULL) != 0 || buf.bits == NULL) return false;

    uint32_t w = ((uint32_t)buf.width < ctx->fb_w) ? (uint32_t)buf.width : ctx->fb_w;
    uint32_t h = ((uint32_t)buf.height < ctx->fb_h) ? (uint32_t)buf.height : ctx->fb_h;
    TileRect full = { 0, 0, (uint16_t)w, (uint16_t)h };
    neon_copy_tile_swizzle((uint8_t *)buf.bits, (uint32_t)buf.stride * 4u, src_pixels, src_stride, full, src_fmt);
    ANativeWindow_unlockAndPost(ctx->anw);
    atomic_store_explicit(&ctx->hwc_mode, HWC_MODE_ANW_DIRECT, memory_order_release);
    return true;
}

static void apply_desktop_slot_tx_locked(
    EntropicHwcCtx *ctx,
    int             slot_idx,
    uint64_t        seq,
    const TileSet  *damage,
    int             acquire_fence_fd,
    int             hwc_mode_tag
) {
    ASurfaceTransaction *tx = ASurfaceTransaction_create();
    ARect src_rect = { 0, 0, (int32_t)ctx->fb_w, (int32_t)ctx->fb_h };
    ARect dst_rect = {
        ctx->view_left,
        ctx->view_top,
        ctx->view_left + ctx->view_w,
        ctx->view_top + ctx->view_h
    };

    ASurfaceTransaction_setBuffer(tx, ctx->desktop_sc, ctx->slots[slot_idx].ahb, acquire_fence_fd);
    /* Pass full-buffer damage (NULL, 0) to SurfaceFlinger to avoid OEM HWC partial-damage
     * artifacts on scaled triple-buffered overlays while keeping partial NEON tile copies. */
    ASurfaceTransaction_setDamageRegion(tx, ctx->desktop_sc, NULL, 0);
    ASurfaceTransaction_setGeometry(tx, ctx->desktop_sc, &src_rect, &dst_rect, 0);
    ASurfaceTransaction_setBufferTransparency(tx, ctx->desktop_sc, ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE);
    ASurfaceTransaction_setBufferDataSpace(tx, ctx->desktop_sc, ADATASPACE_SRGB);
    ASurfaceTransaction_setZOrder(tx, ctx->desktop_sc, 0);
    ASurfaceTransaction_setVisibility(tx, ctx->desktop_sc, ASURFACE_TRANSACTION_VISIBILITY_SHOW);

    int hz = atomic_load_explicit(&ctx->host_refresh_hz, memory_order_relaxed);
    if (g_pfn_tx_framerate != NULL && hz >= 30 && hz <= 240) {
        g_pfn_tx_framerate(tx, ctx->desktop_sc, (float)hz, ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_DEFAULT);
    }
    if (g_pfn_tx_backpressure != NULL) {
        g_pfn_tx_backpressure(tx, ctx->desktop_sc, false);
    }

    TxCompleteToken *tok = (TxCompleteToken *)malloc(sizeof(TxCompleteToken));
    if (tok != NULL) {
        cb_shared_retain(ctx->cb_shared);
        tok->shared = ctx->cb_shared;
        tok->desktop_sc = ctx->desktop_sc;
        tok->seq = seq;
        tok->prev_slot = ctx->active_slot;
        tok->next = NULL;
        tok->orphan_deadline_ns = 0ull;
        /* N9: fully initialize before linking — the sweep can observe the
         * token the moment it enters the list. */
        pthread_mutex_lock(&ctx->cb_shared->mtx);
        tok->valve_gen = ctx->cb_shared->valve_gen;
        tok->next = ctx->cb_shared->inflight_tx;
        ctx->cb_shared->inflight_tx = tok;
        pthread_mutex_unlock(&ctx->cb_shared->mtx);
        ASurfaceTransaction_setOnComplete(tx, tok, on_surface_tx_complete);
    }

    ASurfaceTransaction_apply(tx);
    ASurfaceTransaction_delete(tx);

    ctx->slots[slot_idx].last_seq = seq;
    ctx->active_slot = slot_idx;
    ctx->next_slot = (slot_idx + 1) % (int)DESKTOP_SLOTS;
    atomic_store_explicit(&ctx->latest_seq, seq, memory_order_release);
    atomic_store_explicit(&ctx->hwc_mode, hwc_mode_tag, memory_order_release);

    if (seq == 1ull || seq == 5ull || seq == 30ull || (seq % 600ull) == 0ull) {
        hwc_trace(ctx, "FRAME_TX seq=%llu slot=%d tiles=%u mode=%d dst=%d,%d+%dx%d",
                  (unsigned long long)seq, slot_idx, damage ? damage->count : 0u, hwc_mode_tag,
                  ctx->view_left, ctx->view_top, ctx->view_w, ctx->view_h);
    }
}

static void handle_shm_frame_commit(EntropicHwcCtx *ctx, const PresentPacket *pkt) {
    if (atomic_load_explicit(&ctx->paused, memory_order_acquire)) return;
    if (!ctx->fb_map || pkt->width == 0 || pkt->height == 0 ||
        (uint64_t)pkt->stride < (uint64_t)pkt->width * 4u) return; /* CD-6: 64-bit compare —
        pkt->width*4u wraps u32 for width >= 2^30 and let any stride through */
    size_t needed = ctx->fb_pixel_off + (size_t)pkt->stride * (size_t)pkt->height;
    if (needed > ctx->fb_map_len) {
        if (pkt->seq <= 3ull) {
            hwc_trace(ctx, "SHM_BOUNDS_ERR seq=%llu needed=%zu map_len=%zu off=%zu",
                      (unsigned long long)pkt->seq, needed, ctx->fb_map_len, ctx->fb_pixel_off);
        }
        return;
    }
    const uint8_t *src_pixels = ctx->fb_map + ctx->fb_pixel_off;

    pthread_mutex_lock(&ctx->surf_mtx);
    if (ctx->fb_w != pkt->width || ctx->fb_h != pkt->height) {
        ctx->fb_w = pkt->width;
        ctx->fb_h = pkt->height;
        compute_viewport_locked(ctx);
    }
    ctx->fb_stride = pkt->stride;
    ctx->fb_format = pkt->format;
    record_tile_history_locked(ctx, pkt->seq, pkt);

    if (!ctx->desktop_sc || !ensure_ahb_slots_locked(ctx, pkt->width, pkt->height)) {
        if (present_via_anw_fallback_locked(ctx, src_pixels, pkt->stride, pkt->format)) {
            if (pkt->seq == 1ull || pkt->seq == 5ull || (pkt->seq % 600ull) == 0ull) {
                hwc_trace(ctx, "FRAME_ANW seq=%llu %ux%u", (unsigned long long)pkt->seq, pkt->width, pkt->height);
            }
            atomic_store_explicit(&ctx->latest_seq, pkt->seq, memory_order_release);
            pthread_mutex_unlock(&ctx->surf_mtx);
            send_or_queue_input(ctx, IN_FRAME_ACK, (int32_t)(pkt->seq & 0xFFFFFFFFull), (int32_t)(pkt->seq >> 32), 0);
            return;
        }
        pthread_mutex_unlock(&ctx->surf_mtx);
        return;
    }

    int slot = ctx->next_slot;
    wait_and_consume_slot_fence(ctx->cb_shared, slot);

    TileSet damage;
    build_slot_damage_locked(ctx, pkt->seq, ctx->slots[slot].last_seq, &damage);
    if (damage.count == 0) {
        /* R15 (audit F-47): defense in depth for the >= 65536 wrap (now rejected
         * at HELLO) — tiles[0] was read from an uninitialized stack TileSet,
         * feeding a garbage ARect into AHardwareBuffer_lock. Fall back to a
         * clamped full-damage rect so the copy covers the whole frame. */
        damage.count = 1;
        damage.tiles[0].x1 = 0;
        damage.tiles[0].y1 = 0;
        damage.tiles[0].x2 = (uint16_t)(ctx->fb_w > 65535u ? 65535u : ctx->fb_w);
        damage.tiles[0].y2 = (uint16_t)(ctx->fb_h > 65535u ? 65535u : ctx->fb_h);
    }

    TileRect lock_bounds = damage.tiles[0];
    for (uint32_t i = 1; i < damage.count; i++) {
        lock_bounds = rect_union(lock_bounds, damage.tiles[i]);
    }
    ARect lock_rect = {
        (int32_t)lock_bounds.x1,
        (int32_t)lock_bounds.y1,
        (int32_t)lock_bounds.x2,
        (int32_t)lock_bounds.y2
    };

    AHardwareBuffer *ahb = ctx->slots[slot].ahb;
    AHardwareBuffer_Planes planes;
    memset(&planes, 0, sizeof(planes));
    uint8_t *dst_base = NULL;
    uint32_t dst_stride = ctx->slots[slot].stride_pixels * 4u;

    if (AHardwareBuffer_lockPlanes(ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, &lock_rect, &planes) == 0 &&
        planes.planeCount >= 1 && planes.planes[0].data != NULL) {
        dst_base = (uint8_t *)planes.planes[0].data;
        if (planes.planes[0].rowStride > 0) dst_stride = planes.planes[0].rowStride;
    } else {
        void *vaddr = NULL;
        if (AHardwareBuffer_lock(ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, &lock_rect, &vaddr) == 0 && vaddr != NULL) {
            dst_base = (uint8_t *)vaddr;
        } else if (AHardwareBuffer_lock(ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, &vaddr) == 0 && vaddr != NULL) {
            dst_base = (uint8_t *)vaddr;
        }
    }

    if (!dst_base) {
        hwc_trace(ctx, "AHB_LOCK_FAIL seq=%llu slot=%d rect=%d,%d-%d,%d -> trying ANW fallback",
                  (unsigned long long)pkt->seq, slot,
                  lock_rect.left, lock_rect.top, lock_rect.right, lock_rect.bottom);
        if (present_via_anw_fallback_locked(ctx, src_pixels, pkt->stride, pkt->format)) {
            atomic_store_explicit(&ctx->latest_seq, pkt->seq, memory_order_release);
            pthread_mutex_unlock(&ctx->surf_mtx);
            send_or_queue_input(ctx, IN_FRAME_ACK, (int32_t)(pkt->seq & 0xFFFFFFFFull), (int32_t)(pkt->seq >> 32), 0);
            return;
        }
        pthread_mutex_unlock(&ctx->surf_mtx);
        return;
    }

    for (uint32_t i = 0; i < damage.count; i++) {
        neon_copy_tile_swizzle(dst_base, dst_stride, src_pixels, pkt->stride, damage.tiles[i], pkt->format);
    }

    int32_t unlock_fence = -1;
    AHardwareBuffer_unlock(ahb, &unlock_fence);

    atomic_store_explicit(&ctx->transport_mode, (int)MODE_SHM_DIRECT, memory_order_relaxed);
    apply_desktop_slot_tx_locked(ctx, slot, pkt->seq, &damage, unlock_fence, HWC_MODE_ASURFACE);
    pthread_mutex_unlock(&ctx->surf_mtx);
}

static void handle_dmabuf_frame_commit(EntropicHwcCtx *ctx, const PresentPacket *pkt, int dmabuf_fd) {
    if (dmabuf_fd < 0) return;
    if (atomic_load_explicit(&ctx->paused, memory_order_acquire) || pkt->width == 0 || pkt->height == 0) {
        close(dmabuf_fd);
        return;
    }

    pthread_mutex_lock(&ctx->surf_mtx);
    /* R15 (audit F-46): the packet's geometry/stride is GUEST-ATTACKER-CONTROLLED
     * (the display socket is 0666 in the guest namespace). This cheap validation
     * used to sit in the NEON fallback BELOW ensure_ahb_slots_locked and the Vulkan
     * import attempt — a hostile PKT_DMABUF_COMMIT with absurd geometry first tore
     * down the live desktop slots (transient black frames for the guest) and burned
     * a full AHB/Vulkan import before being rejected. Validate BEFORE touching any
     * state: bounds, stride sanity (CD-6: also guards the u32 wrap of width*4 in
     * the old check), and the F-3/CD-1 fstat span — never trust a stride or
     * geometry that does not fit inside the object we were handed (mmap past EOF
     * raises SIGBUS and kills the whole Android app). */
    if (pkt->width == 0u || pkt->height == 0u || pkt->width > 8192u || pkt->height > 8192u) {
        pthread_mutex_unlock(&ctx->surf_mtx);
        close(dmabuf_fd);
        return;
    }
    uint64_t min_stride = (uint64_t)pkt->width * 4u;
    if ((uint64_t)pkt->stride < min_stride || (uint64_t)pkt->stride > (uint64_t)pkt->width * 4u * 64u) {
        pthread_mutex_unlock(&ctx->surf_mtx);
        close(dmabuf_fd);
        return;
    }
    struct stat dma_st;
    if (fstat(dmabuf_fd, &dma_st) != 0 || dma_st.st_size <= 0 ||
        (uint64_t)dma_st.st_size < (uint64_t)pkt->stride * (uint64_t)pkt->height) {
        pthread_mutex_unlock(&ctx->surf_mtx);
        close(dmabuf_fd);
        return;
    }
    if (ctx->fb_w != pkt->width || ctx->fb_h != pkt->height) {
        ctx->fb_w = pkt->width;
        ctx->fb_h = pkt->height;
        compute_viewport_locked(ctx);
    }

    if (!ctx->desktop_sc || !ensure_ahb_slots_locked(ctx, pkt->width, pkt->height)) {
        pthread_mutex_unlock(&ctx->surf_mtx);
        close(dmabuf_fd);
        return;
    }

    int slot = ctx->next_slot;
    wait_and_consume_slot_fence(ctx->cb_shared, slot);

    TileSet full_dmg;
    full_dmg.count = 1;
    full_dmg.tiles[0].x1 = 0;
    full_dmg.tiles[0].y1 = 0;
    full_dmg.tiles[0].x2 = (uint16_t)pkt->width;
    full_dmg.tiles[0].y2 = (uint16_t)pkt->height;

    int acquire_fence = -1;
    if (vk_blit_dmabuf_to_slot_locked(ctx, slot, dmabuf_fd, pkt->width, pkt->height, &acquire_fence)) {
        atomic_store_explicit(&ctx->transport_mode, (int)MODE_DMABUF_GPU, memory_order_relaxed);
        apply_desktop_slot_tx_locked(ctx, slot, pkt->seq, &full_dmg, acquire_fence, HWC_MODE_VK_DMABUF);
        pthread_mutex_unlock(&ctx->surf_mtx);
        close(dmabuf_fd);
        return;
    }

    /* Fallback if OEM Vulkan driver lacks VK_EXT_external_memory_dma_buf: direct DMA-BUF mmap + NEON.
     * R15 (audit F-46): the geometry/stride/fstat validation this path used to own
     * (R14 audit F-3/CD-1 — the display socket is 0666 in the guest namespace, so
     * the packet is GUEST-ATTACKER-CONTROLLED; mmap past EOF raises SIGBUS and
     * kills the whole Android app) is now hoisted above all slot/AHB/Vulkan work
     * at the top of this handler, so both import paths share it. */
    uint32_t stride = pkt->stride;
    size_t map_sz = (size_t)stride * (size_t)pkt->height;
    void *dma_map = mmap(NULL, map_sz, PROT_READ, MAP_SHARED, dmabuf_fd, 0);
    if (dma_map != MAP_FAILED) {
        AHardwareBuffer *ahb = ctx->slots[slot].ahb;
        void *vaddr = NULL;
        if (AHardwareBuffer_lock(ahb, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN, -1, NULL, &vaddr) == 0 && vaddr != NULL) {
            neon_copy_tile_swizzle(
                (uint8_t *)vaddr,
                ctx->slots[slot].stride_pixels * 4u,
                (const uint8_t *)dma_map,
                stride,
                full_dmg.tiles[0],
                hwc_drm_fourcc_to_fmt(pkt->format)); /* R7-2: pkt->format here is a raw DRM
                                 fourcc (D8), not the FMT_* enum the swizzle takes — the r6
                                 version compared the domains directly, so XRGB/ARGB dmabuf
                                 fallback frames went R/B-swapped on no-VK-dmabuf devices */
            int32_t uf = -1;
            AHardwareBuffer_unlock(ahb, &uf);
            atomic_store_explicit(&ctx->transport_mode, (int)MODE_DMABUF_GPU, memory_order_relaxed);
            apply_desktop_slot_tx_locked(ctx, slot, pkt->seq, &full_dmg, uf, HWC_MODE_ASURFACE);
        }
        munmap(dma_map, map_sz);
    }

    pthread_mutex_unlock(&ctx->surf_mtx);
    close(dmabuf_fd);
}

/* ==================== SOCKET & SCM_RIGHTS WORKER THREAD ==================== */

static void unmap_guest_arenas(EntropicHwcCtx *ctx) {
    if (ctx->fb_map && ctx->fb_map != MAP_FAILED) {
        munmap(ctx->fb_map, ctx->fb_map_len);
    }
    ctx->fb_map = NULL;
    ctx->fb_map_len = 0;
    ctx->fb_pixel_off = 0;

    if (ctx->ctrl_map && ctx->ctrl_map != MAP_FAILED) {
        munmap(ctx->ctrl_map, ctx->ctrl_map_len);
    }
    ctx->ctrl_map = NULL;
    ctx->ctrl_map_len = 0;
}

static int recv_packet_and_fds(int sock_fd, PresentPacket *out_pkt, int out_fds[2], int *out_fd_cnt) {
    *out_fd_cnt = 0;
    uint8_t *dst = (uint8_t *)out_pkt;
    size_t got = 0;

    while (got < sizeof(*out_pkt)) {
        struct iovec iov;
        iov.iov_base = dst + got;
        iov.iov_len = sizeof(*out_pkt) - got;

        char cbuf[CMSG_SPACE(sizeof(int) * 2)];
        memset(cbuf, 0, sizeof(cbuf));

        struct msghdr msg;
        memset(&msg, 0, sizeof(msg));
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        if (got == 0) {
            msg.msg_control = cbuf;
            msg.msg_controllen = sizeof(cbuf);
        }

        ssize_t n = recvmsg(sock_fd, &msg, (got == 0 ? MSG_DONTWAIT : 0) | MSG_CMSG_CLOEXEC);
        if (n == 0) return 0; /* Peer closed */
        if (n < 0) {
            if (errno == EINTR) continue;
            if (got == 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) return -2;
            if (got > 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
                /* R14 (audit CD-3): the accepted socket is O_NONBLOCK, so a legally
                 * fragmented 96-byte packet (presentd's short sendmsg + poll before
                 * the tail) can hit EAGAIN mid-frame; the old code returned -1 =
                 * PEER_DROP and tore the connection down mid-frame. Wait (bounded)
                 * for the tail instead — a timeout still falls through as a real drop. */
                struct pollfd pfd = { .fd = sock_fd, .events = POLLIN };
                if (poll(&pfd, 1, 250) > 0) continue;
                return -1;
            }
            return -1;
        }
        if (got == 0) {
            if (msg.msg_flags & MSG_CTRUNC) {
                /* R15 (audit F-45): the ancillary buffer holds 2 fds; a guest
                 * attaching more got the surplus closed by the kernel, and the
                 * delivered count was silently smaller — the surviving fd then
                 * paired with the wrong request. The kernel still COPIES up to 2
                 * fds into cbuf, so close them before dropping (the host is the
                 * process that must not crash or leak). CW-6 fixed this class in
                 * wl-presentd; the host side never got the sibling check. */
                for (struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg); cmsg != NULL; cmsg = CMSG_NXTHDR(&msg, cmsg)) {
                    if (cmsg->cmsg_level == SOL_SOCKET && cmsg->cmsg_type == SCM_RIGHTS) {
                        int cnt = (int)((cmsg->cmsg_len - CMSG_LEN(0)) / sizeof(int));
                        const int *dfds = (const int *)CMSG_DATA(cmsg);
                        for (int i = 0; i < cnt; i++) close(dfds[i]);
                    }
                }
                return -1;
            }
            for (struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg); cmsg != NULL; cmsg = CMSG_NXTHDR(&msg, cmsg)) {
                if (cmsg->cmsg_level == SOL_SOCKET && cmsg->cmsg_type == SCM_RIGHTS) {
                    size_t payload = cmsg->cmsg_len - CMSG_LEN(0);
                    int cnt = (int)(payload / sizeof(int));
                    if (cnt > 2) cnt = 2;
                    memcpy(out_fds, CMSG_DATA(cmsg), (size_t)cnt * sizeof(int));
                    *out_fd_cnt = cnt;
                    break;
                }
            }
        }
        got += (size_t)n;
    }
    return 1;
}

static uint8_t *mmap_fd_readonly(int fd, size_t max_len, size_t *out_len, int *out_err) {
    *out_len = 0;
    *out_err = 0;
    if (fd < 0) {
        *out_err = EBADF;
        return NULL;
    }
    struct stat st;
    if (fstat(fd, &st) != 0) {
        *out_err = errno;
        return NULL;
    }
    if (st.st_size <= 0) {
        *out_err = ENODATA;
        return NULL;
    }
    size_t len = (size_t)st.st_size;
    if (max_len > 0 && len > max_len) len = max_len;
    void *p = mmap(NULL, len, PROT_READ, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) {
        *out_err = errno;
        return NULL;
    }
    *out_len = len;
    return (uint8_t *)p;
}

static bool map_hello_fds(EntropicHwcCtx *ctx, const PresentPacket *pkt, int fds[2], int fd_cnt) {
    /* R15 (audit F-47): fb_w/fb_h >= 65536 wrap the uint16 full-damage rect
     * ({0,0,(uint16_t)fb_w,(uint16_t)fb_h} collapses to empty; 65540 wraps to 4),
     * tileset_add then skips it, build_slot_damage_locked returns count == 0, and
     * handle_shm_frame_commit initialized lock_bounds from an uninitialized stack
     * TileSet — a garbage ARect into AHardwareBuffer_lock. The width/height are
     * guest-controlled (0666 socket); reject them at the door. */
    if (pkt->width == 0u || pkt->height == 0u || pkt->width >= 65536u || pkt->height >= 65536u) {
        hwc_trace(ctx, "HELLO_BAD_GEOMETRY %ux%u stride=%u", pkt->width, pkt->height, pkt->stride);
        for (int i = 0; i < fd_cnt; i++) if (fds[i] >= 0) close(fds[i]);
        return false;
    }
    /* W3: this head unmap is the remap path (a second HELLO_FDS on a live
     * connection — only a misbehaving presentd sends one). It must run under
     * surf_mtx exactly like the publish below and the teardown unmap: a JNI
     * thread can be reading ctrl_map under surf_mtx right now. */
    pthread_mutex_lock(&ctx->surf_mtx);
    unmap_guest_arenas(ctx);
    pthread_mutex_unlock(&ctx->surf_mtx);
    int fb_fd = (fd_cnt >= 1) ? fds[0] : -1;
    int ctrl_fd = (fd_cnt >= 2) ? fds[1] : -1;
    hwc_trace(ctx, "HELLO_FDS fd_cnt=%d fb_fd=%d ctrl_fd=%d %ux%u stride=%u fmt=%u",
              fd_cnt, fb_fd, ctrl_fd, pkt->width, pkt->height, pkt->stride, pkt->format);

    const char *ctrl_src = "scm_rights";
    const char *fb_src = "scm_rights";
    size_t clen = 0, flen = 0;
    int cerr = 0, ferr = 0;

    uint8_t *cmap = mmap_fd_readonly(ctrl_fd, CTRL_TOTAL_BYTES, &clen, &cerr);
    if (ctrl_fd >= 0) close(ctrl_fd);
    if (!cmap && ctx->shm_dir[0] != '\0') {
        char alt[320];
        snprintf(alt, sizeof(alt), "%s/.entropic_ctrl_arena", ctx->shm_dir);
        int afd = open(alt, O_RDONLY | O_CLOEXEC);
        if (afd >= 0) {
            cmap = mmap_fd_readonly(afd, CTRL_TOTAL_BYTES, &clen, &cerr);
            close(afd);
            if (cmap) ctrl_src = "shm_fallback";
        }
    }
    if (!cmap) {
        /* Fallback to static CtrlHeader snapshot written by entropic-presentd */
        const char *slash = strrchr(ctx->sock_path, '/');
        if (slash) {
            char hdr_path[320];
            size_t dlen = (size_t)(slash - ctx->sock_path);
            if (dlen + 24 < sizeof(hdr_path)) {
                memcpy(hdr_path, ctx->sock_path, dlen);
                snprintf(hdr_path + dlen, sizeof(hdr_path) - dlen, "/entropic-display.hdr");
                int hfd = open(hdr_path, O_RDONLY | O_CLOEXEC);
                if (hfd >= 0) {
                    cmap = mmap_fd_readonly(hfd, CTRL_TOTAL_BYTES, &clen, &cerr);
                    close(hfd);
                    if (cmap) ctrl_src = "hdr_fallback";
                }
            }
        }
    }
    if (!cmap || clen < sizeof(CtrlHeader)) {
        hwc_trace(ctx, "HELLO_CTRL_FAIL err=%d (%s) clen=%zu", cerr, strerror(cerr), clen);
        if (cmap) munmap(cmap, clen);
        if (fb_fd >= 0) close(fb_fd);
        return false;
    }

    const CtrlHeader *hdr = (const CtrlHeader *)cmap;
    if (hdr->magic != CTRL_MAGIC) {
        hwc_trace(ctx, "HELLO_BAD_MAGIC got=0x%08x expect=0x%08x src=%s", hdr->magic, CTRL_MAGIC, ctrl_src);
        munmap(cmap, clen);
        if (fb_fd >= 0) close(fb_fd);
        return false;
    }

    uint8_t *fmap = mmap_fd_readonly(fb_fd, 0, &flen, &ferr);
    if (fb_fd >= 0) close(fb_fd);
    if (!fmap && ctx->shm_dir[0] != '\0') {
        hwc_trace(ctx, "HELLO_FB_SCM_FAIL err=%d (%s) -> trying %s/Xvfb_screen0",
                  ferr, strerror(ferr), ctx->shm_dir);
        char alt[320];
        snprintf(alt, sizeof(alt), "%s/Xvfb_screen0", ctx->shm_dir);
        int afd = open(alt, O_RDONLY | O_CLOEXEC);
        if (afd >= 0) {
            fmap = mmap_fd_readonly(afd, 0, &flen, &ferr);
            close(afd);
            if (fmap) fb_src = "shm_fallback";
        } else {
            ferr = errno;
        }
    }
    if (!fmap) {
        hwc_trace(ctx, "HELLO_FB_FAIL err=%d (%s)", ferr, strerror(ferr));
        munmap(cmap, clen);
        return false;
    }

    /* V7: publish the arena pointers under surf_mtx, mirroring the teardown
     * unmap — the JNI attach path reads ctrl_map under this lock. */
    pthread_mutex_lock(&ctx->surf_mtx);
    ctx->ctrl_map = cmap;
    ctx->ctrl_map_len = clen;
    ctx->fb_map = fmap;
    ctx->fb_map_len = flen;
    ctx->fb_pixel_off = hdr->pixel_offset;
    ctx->fb_w = pkt->width;
    ctx->fb_h = pkt->height;
    ctx->fb_stride = pkt->stride;
    ctx->fb_format = pkt->format;
    compute_viewport_locked(ctx);
    upload_cursor_sprite_locked(ctx);
    pthread_mutex_unlock(&ctx->surf_mtx);

    hwc_trace(ctx, "HELLO_MAPPED %ux%u stride=%u fb_len=%zu pix_off=%zu ctrl_len=%zu fb_src=%s ctrl_src=%s",
              pkt->width, pkt->height, pkt->stride, flen, ctx->fb_pixel_off, clen, fb_src, ctrl_src);
    return true;
}

/* Forward completed tx sequences to the guest as IN_FRAME_ACK credits.
 * Shared by the ack-eventfd wake path and the N15 degraded no-eventfd
 * polling path. */
static void worker_check_tx_completions(EntropicHwcCtx *ctx, uint64_t *last_acked_seq) {
    uint64_t cseq = 0;
    pthread_mutex_lock(&ctx->cb_shared->mtx);
    cseq = ctx->cb_shared->completed_seq;
    pthread_mutex_unlock(&ctx->cb_shared->mtx);
    if (cseq > *last_acked_seq) {
        *last_acked_seq = cseq;
        if (cseq == 1ull || cseq == 5ull || cseq == 30ull || (cseq % 600ull) == 0ull) {
            hwc_trace(ctx, "TX_COMPLETE seq=%llu", (unsigned long long)cseq);
        }
        send_or_queue_input(
            ctx,
            IN_FRAME_ACK,
            (int32_t)(cseq & 0xFFFFFFFFull),
            (int32_t)(cseq >> 32),
            0);
        flush_queued_inputs(ctx);
    }
}

static void *hwc_worker_loop(void *arg) {
    EntropicHwcCtx *ctx = (EntropicHwcCtx *)arg;
    uint64_t last_acked_seq = 0ull;

    while (atomic_load_explicit(&ctx->running, memory_order_acquire)) {
        if (atomic_exchange_explicit(&ctx->switch_requested, false, memory_order_acq_rel)) {
            pthread_mutex_lock(&ctx->io_mtx);
            strncpy(ctx->sock_path, ctx->pending_sock_path, sizeof(ctx->sock_path) - 1);
            ctx->sock_path[sizeof(ctx->sock_path) - 1] = '\0';
            ctx->in_head = 0;
            ctx->in_tail = 0;
            ctx->send_part_off = 0; /* N6: valve switch restarts the stream */
            pthread_mutex_unlock(&ctx->io_mtx);

            ctx->last_conn_errno = 0;
            last_acked_seq = 0ull;
            pthread_mutex_lock(&ctx->cb_shared->mtx);
            ctx->cb_shared->valve_gen++;
            ctx->cb_shared->completed_seq = 0ull;
            pthread_mutex_unlock(&ctx->cb_shared->mtx);

            pthread_mutex_lock(&ctx->surf_mtx);
            for (uint32_t i = 0; i < DESKTOP_SLOTS; i++) {
                ctx->slots[i].last_seq = 0ull;
            }
            for (uint32_t i = 0; i < TILE_HISTORY_DEPTH; i++) {
                ctx->hist_seqs[i] = 0ull;
            }
            pthread_mutex_unlock(&ctx->surf_mtx);

            hwc_derive_paths(ctx);
            if (ctx->trace_path[0] != '\0') {
                int tfd = open(ctx->trace_path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
                if (tfd >= 0) close(tfd);
            }
            hwc_trace(ctx, "VALVE_SWITCH sock=%s shm=%s", ctx->sock_path, ctx->shm_dir);
        }

        int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
        if (fd < 0) {
            usleep(200000);
            continue;
        }
        struct sockaddr_un addr;
        memset(&addr, 0, sizeof(addr));
        addr.sun_family = AF_UNIX;
        if (strlen(ctx->sock_path) >= sizeof(addr.sun_path)) {
            /* R14 (audit CD-4): strncpy would silently truncate an over-long path and
             * connect to a nonexistent socket forever (presentd rejects with
             * ENAMETOOLONG on its side). Log once, close, and retry-wait — the path is
             * re-derived per valve switch, so a shorter path recovers automatically. */
            static bool s_pathwarn = false;
            if (!s_pathwarn) {
                s_pathwarn = true;
                hwc_trace(ctx, "SOCK_PATH_TOO_LONG len=%zu (cannot connect; will retry)",
                          strlen(ctx->sock_path));
            }
            close(fd);
            usleep(200000);
            continue;
        }
        strncpy(addr.sun_path, ctx->sock_path, sizeof(addr.sun_path) - 1);

        /* R10-6: connect() on a BLOCKING socket could never be interrupted by the
         * destroy path's wake_efd + pthread_join — a full accept backlog on the
         * guest listener wedged the worker inside connect() forever and deadlocked
         * every subsequent attach/resize/moveCursor call (handleLock held by stop).
         * Non-blocking connect: EINPROGRESS is polled together with wake_efd so
         * destroy interrupts it, and SO_ERROR decides the outcome. */
        int crc = connect(fd, (struct sockaddr *)&addr, sizeof(addr));
        if (crc != 0 && errno == EINPROGRESS) {
            struct pollfd cps[2] = {
                { fd, POLLOUT, 0 },
                { ctx->wake_efd, POLLIN, 0 },
            };
            int cpr = poll(cps, 2, 250);
            if (cpr > 0 && (cps[0].revents & POLLOUT)) {
                int soerr = 0;
                socklen_t sol = sizeof(soerr);
                if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &soerr, &sol) == 0) {
                    errno = soerr;
                    crc = (soerr == 0) ? 0 : -1;
                }
            } else {
                /* Timeout, wake-up (destroy/valve switch), or error: drop the
                 * attempt; the loop top re-checks running/switch_requested. */
                close(fd);
                if (cps[1].revents & POLLIN) {
                    uint64_t v = 0;
                    ssize_t r = read(ctx->wake_efd, &v, sizeof(v));
                    (void)r;
                } else {
                    struct pollfd wp = { ctx->wake_efd, POLLIN, 0 };
                    if (poll(&wp, 1, 150) > 0 && (wp.revents & POLLIN)) {
                        uint64_t v = 0;
                        ssize_t r = read(ctx->wake_efd, &v, sizeof(v));
                        (void)r;
                    }
                }
                continue;
            }
        }
        if (crc != 0) {
            int ce = errno;
            close(fd);
            if (ce != ctx->last_conn_errno) {
                ctx->last_conn_errno = ce;
                hwc_trace(ctx, "CONNECT_WAIT errno=%d (%s) path=%s", ce, strerror(ce), ctx->sock_path);
            }
            struct pollfd wp = { ctx->wake_efd, POLLIN, 0 };
            (void)poll(&wp, 1, 150);
            if (wp.revents & POLLIN) {
                uint64_t v = 0;
                ssize_t r = read(ctx->wake_efd, &v, sizeof(v));
                (void)r;
            }
            continue;
        }

        ctx->last_conn_errno = 0;
        last_acked_seq = 0ull;
        pthread_mutex_lock(&ctx->cb_shared->mtx);
        ctx->cb_shared->valve_gen++;
        ctx->cb_shared->completed_seq = 0ull;
        pthread_mutex_unlock(&ctx->cb_shared->mtx);
        pthread_mutex_lock(&ctx->surf_mtx);
        for (uint32_t i = 0; i < DESKTOP_SLOTS; i++) {
            ctx->slots[i].last_seq = 0ull;
        }
        for (uint32_t i = 0; i < TILE_HISTORY_DEPTH; i++) {
            ctx->hist_seqs[i] = 0ull;
        }
        pthread_mutex_unlock(&ctx->surf_mtx);
        atomic_store_explicit(&ctx->latest_seq, 0ull, memory_order_release);

        /* R10-6: fd is already O_NONBLOCK from creation. */

        pthread_mutex_lock(&ctx->io_mtx);
        ctx->sock_fd = fd;
        ctx->has_pending_move = false;
        ctx->last_move_send_ns = 0ull;
        ctx->send_part_off = 0; /* N6: no parked tail may survive a reconnect */
        pthread_mutex_unlock(&ctx->io_mtx);
        atomic_store_explicit(&ctx->socket_connected, true, memory_order_release);
        hwc_trace(ctx, "CONNECT_OK fd=%d path=%s", fd, ctx->sock_path);

        int hz = atomic_load_explicit(&ctx->host_refresh_hz, memory_order_relaxed);
        send_or_queue_input(ctx, IN_HIDE_CURSOR, 1, 0, 0);
        send_or_queue_input(ctx, IN_SET_REFRESH_HZ, hz, 0, 0);
        send_or_queue_input(ctx, IN_FULL_REFRESH, 0, 0, 0);
        flush_queued_inputs(ctx);

        while (atomic_load_explicit(&ctx->running, memory_order_acquire) &&
               !atomic_load_explicit(&ctx->switch_requested, memory_order_acquire)) {
            /* V8: a fatal send error in the N6 helpers closes ctx->sock_fd
             * (and sets it to -1) mid-iteration. If the fd number is then
             * immediately recycled by an unrelated open(), polling the stale
             * local fd would watch a foreign descriptor until it happens to
             * close — a stall instead of a reconnect. Re-verify ownership
             * under io_mtx every iteration and drop to the teardown path,
             * which already guards its close on ctx->sock_fd == fd. */
            pthread_mutex_lock(&ctx->io_mtx);
            bool sock_still_owned = (ctx->sock_fd == fd);
            pthread_mutex_unlock(&ctx->io_mtx);
            if (!sock_still_owned) break;

            struct pollfd pfds[3];
            pfds[0].fd = fd;
            pfds[0].events = POLLIN;
            pfds[0].revents = 0;
            pfds[1].fd = ctx->wake_efd;
            pfds[1].events = POLLIN;
            pfds[1].revents = 0;
            pfds[2].fd = ctx->cb_shared->ack_efd;
            pfds[2].events = POLLIN;
            pfds[2].revents = 0;

            int poll_timeout = -1;
            bool part_parked = false;
            pthread_mutex_lock(&ctx->io_mtx);
            part_parked = (ctx->send_part_off > 0);
            if (ctx->has_pending_move || part_parked) poll_timeout = 4;
            pthread_mutex_unlock(&ctx->io_mtx);
            if (part_parked) {
                /* N6: finish a parked partial InputMsg as soon as the
                 * presentd socket drains. */
                pfds[0].events = (short)(POLLIN | POLLOUT);
            }
            /* N15: if an eventfd() could not be created, keep the loop live
             * with a bounded timeout instead of blocking forever on a dead
             * fd (poll ignores the -1 entries). */
            if ((ctx->wake_efd < 0 || ctx->cb_shared->ack_efd < 0) && poll_timeout < 0) {
                poll_timeout = 16;
            }
            /* N9: sweep orphaned tx tokens promptly. */
            if (poll_timeout < 0 &&
                atomic_load_explicit(&ctx->cb_shared->orphan_pending, memory_order_relaxed)) {
                poll_timeout = 250;
            }

            int pr = poll(pfds, 3, poll_timeout);
            if (pr < 0) {
                if (errno == EINTR) continue;
                hwc_trace(ctx, "POLL_ERR errno=%d (%s)", errno, strerror(errno));
                break;
            }

            if (atomic_load_explicit(&ctx->cb_shared->orphan_pending, memory_order_relaxed)) {
                tx_token_sweep(ctx->cb_shared, hwc_now_ns()); /* N9 */
            }

            if (pr == 0) {
                flush_queued_inputs(ctx);
                /* N15: degraded mode — no ack eventfd; poll completed_seq. */
                if (ctx->cb_shared->ack_efd < 0) {
                    worker_check_tx_completions(ctx, &last_acked_seq);
                }
                continue;
            }

            if (pfds[1].revents & POLLIN) {
                uint64_t v = 0;
                ssize_t r = read(ctx->wake_efd, &v, sizeof(v));
                (void)r;
                if (!atomic_load_explicit(&ctx->running, memory_order_acquire)) break;
                if (atomic_load_explicit(&ctx->switch_requested, memory_order_acquire)) break;
                flush_queued_inputs(ctx);
            }

            if (pfds[2].revents & POLLIN) {
                uint64_t v = 0;
                ssize_t r = read(ctx->cb_shared->ack_efd, &v, sizeof(v));
                (void)r;
                worker_check_tx_completions(ctx, &last_acked_seq);
            }

            if (pfds[0].revents & POLLOUT) {
                /* N6: the socket drained — finish a parked partial tail. */
                flush_queued_inputs(ctx);
            }

            if (pfds[0].revents & POLLNVAL) {
                /* R-native: a fatal send error in the N6 helpers already closed
                 * ctx->sock_fd — polling the stale fd returns POLLNVAL
                 * immediately, which matches no handler below and would
                 * hot-spin this worker at 100% CPU forever. Break out so the
                 * teardown/reconnect path below (which guards on
                 * ctx->sock_fd == fd) runs and the outer loop reconnects. */
                hwc_trace(ctx, "PEER_FD_INVALID revents=0x%x", pfds[0].revents);
                break;
            }

            if (pfds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
                bool peer_dead = false;
                while (atomic_load_explicit(&ctx->running, memory_order_acquire)) {
                    PresentPacket pkt;
                    int fds[2] = { -1, -1 };
                    int fd_cnt = 0;
                    int rc = recv_packet_and_fds(fd, &pkt, fds, &fd_cnt);
                    if (rc == -2) break; /* EAGAIN */
                    if (rc <= 0) {
                        int re = errno;
                        for (int i = 0; i < fd_cnt; i++) if (fds[i] >= 0) close(fds[i]);
                        hwc_trace(ctx, "PEER_DROP rc=%d errno=%d (%s) revents=0x%x last_seq=%llu",
                                  rc, re, strerror(re), pfds[0].revents,
                                  (unsigned long long)atomic_load_explicit(&ctx->latest_seq, memory_order_relaxed));
                        peer_dead = true;
                        break;
                    }

                    if (pkt.type == PKT_HELLO_FDS) {
                        map_hello_fds(ctx, &pkt, fds, fd_cnt);
                    } else if (pkt.type == PKT_FRAME_COMMIT) {
                        for (int i = 0; i < fd_cnt; i++) if (fds[i] >= 0) close(fds[i]);
                        handle_shm_frame_commit(ctx, &pkt);
                    } else if (pkt.type == PKT_DMABUF_COMMIT) {
                        int dfd = (fd_cnt >= 1) ? fds[0] : -1;
                        for (int i = 1; i < fd_cnt; i++) if (fds[i] >= 0) close(fds[i]);
                        handle_dmabuf_frame_commit(ctx, &pkt, dfd);
                    } else if (pkt.type == PKT_CURSOR_SHAPE) {
                        for (int i = 0; i < fd_cnt; i++) if (fds[i] >= 0) close(fds[i]);
                        pthread_mutex_lock(&ctx->surf_mtx);
                        upload_cursor_sprite_locked(ctx);
                        pthread_mutex_unlock(&ctx->surf_mtx);
                    } else {
                        for (int i = 0; i < fd_cnt; i++) if (fds[i] >= 0) close(fds[i]);
                    }
                }
                if (peer_dead) break;
            }
        }

        atomic_store_explicit(&ctx->socket_connected, false, memory_order_release);
        pthread_mutex_lock(&ctx->io_mtx);
        /* The N6 send path may already have closed the socket on a fatal
         * send error (sock_fd < 0); only close it here if we still own it. */
        if (ctx->sock_fd == fd) {
            ctx->sock_fd = -1;
            close(fd);
        }
        pthread_mutex_unlock(&ctx->io_mtx);
        /* V7: the guest arenas are read by JNI threads (cursor upload on
         * surface attach) under surf_mtx — munmap() them under the same
         * lock or the teardown of a dropped connection can pull the mapping
         * out from under a concurrent ctrl_map reader (SIGSEGV / torn
         * cursor). The destroy-path unmap needs no lock: the worker is
         * joined and alive is false by then. */
        pthread_mutex_lock(&ctx->surf_mtx);
        unmap_guest_arenas(ctx);
        pthread_mutex_unlock(&ctx->surf_mtx);
    }
    return NULL;
}

/* ==================== JNI ENTRY POINTS ==================== */

static jlong jni_nativeCreate(JNIEnv *env, jclass clazz, jstring jSockPath, jint initialHz) {
    (void)clazz;
    pthread_once(&g_dlsym_once, init_optional_ndk_symbols);
    if (!jSockPath) return 0;

    const char *cpath = (*env)->GetStringUTFChars(env, jSockPath, NULL);
    if (!cpath) return 0;

    EntropicHwcCtx *ctx = (EntropicHwcCtx *)calloc(1, sizeof(EntropicHwcCtx));
    if (!ctx) {
        (*env)->ReleaseStringUTFChars(env, jSockPath, cpath);
        return 0;
    }

    strncpy(ctx->sock_path, cpath, sizeof(ctx->sock_path) - 1);
    (*env)->ReleaseStringUTFChars(env, jSockPath, cpath);
    ctx->boot_ns = hwc_now_ns();
    hwc_derive_paths(ctx);
    if (ctx->trace_path[0] != '\0') {
        int tfd = open(ctx->trace_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
        if (tfd >= 0) close(tfd);
    }

    ctx->cb_shared = (HwcCallbackShared *)calloc(1, sizeof(HwcCallbackShared));
    if (!ctx->cb_shared) {
        free(ctx);
        return 0;
    }
    atomic_init(&ctx->cb_shared->refs, 1);
    atomic_init(&ctx->cb_shared->alive, true);
    pthread_mutex_init(&ctx->cb_shared->mtx, NULL);
    for (uint32_t i = 0; i < DESKTOP_SLOTS; i++) ctx->cb_shared->release_fences[i] = -1;
    ctx->cb_shared->inflight_tx = NULL;
    atomic_init(&ctx->cb_shared->orphan_pending, false);
    ctx->cb_shared->ack_efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (ctx->cb_shared->ack_efd < 0) {
        /* N15: eventfd() can fail (EMFILE/ENFILE). Degrade to timed
         * completion polling instead of stalling the frame-credit valve. */
        ALOGE("eventfd(ack) failed errno=%d (%s); frame-ack valve degrades to timed polling",
              errno, strerror(errno));
        hwc_trace(ctx, "ACK_EFD_FAIL errno=%d (%s)", errno, strerror(errno));
    }

    ctx->wake_efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (ctx->wake_efd < 0) {
        /* N15: without a wake eventfd the worker falls back to a bounded
         * poll timeout so destroy/pause still make progress. */
        ALOGE("eventfd(wake) failed errno=%d (%s); worker falls back to timed wakeups",
              errno, strerror(errno));
        hwc_trace(ctx, "WAKE_EFD_FAIL errno=%d (%s)", errno, strerror(errno));
        ctx->wake_efd = -1;
    }
    ctx->sock_fd = -1;
    ctx->active_slot = -1;
    ctx->fb_w = 1280;
    ctx->fb_h = 720;
    ctx->view_w = 1280;
    ctx->view_h = 720;
    ctx->pointer_x = 640;
    ctx->pointer_y = 360;
    ctx->cursor_visible = true;

    int hz = (initialHz >= 30 && initialHz <= 240) ? (int)initialHz : 60;
    atomic_init(&ctx->running, true);
    atomic_init(&ctx->paused, false);
    atomic_init(&ctx->socket_connected, false);
    atomic_init(&ctx->host_refresh_hz, hz);
    atomic_init(&ctx->transport_mode, (int)MODE_SHM_DIRECT);
    atomic_init(&ctx->hwc_mode, HWC_MODE_DETACHED);
    atomic_init(&ctx->latest_seq, 0ull);

    pthread_mutex_init(&ctx->io_mtx, NULL);
    pthread_mutex_init(&ctx->surf_mtx, NULL);

    hwc_trace(ctx, "CREATE pid=%d hz=%d sock=%s shm=%s", (int)getpid(), hz, ctx->sock_path, ctx->shm_dir);

    if (pthread_create(&ctx->worker_thread, NULL, hwc_worker_loop, ctx) != 0) {
        hwc_trace(ctx, "CREATE_THREAD_FAIL errno=%d", errno);
        if (ctx->wake_efd >= 0) close(ctx->wake_efd);
        cb_shared_release(ctx->cb_shared);
        pthread_mutex_destroy(&ctx->io_mtx);
        pthread_mutex_destroy(&ctx->surf_mtx);
        free(ctx);
        return 0;
    }

    return (jlong)(uintptr_t)ctx;
}

static void jni_nativeDestroy(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    EntropicHwcCtx *ctx = (EntropicHwcCtx *)(uintptr_t)handle;
    if (!ctx) return;

    hwc_trace(ctx, "DESTROY last_seq=%llu",
              (unsigned long long)atomic_load_explicit(&ctx->latest_seq, memory_order_relaxed));

    atomic_store_explicit(&ctx->running, false, memory_order_release);
    atomic_store_explicit(&ctx->cb_shared->alive, false, memory_order_release);
    if (ctx->wake_efd >= 0) {
        uint64_t one = 1ull;
        ssize_t w = write(ctx->wake_efd, &one, sizeof(one));
        (void)w;
    }
    pthread_join(ctx->worker_thread, NULL);

    pthread_mutex_lock(&ctx->surf_mtx);
    release_surface_locked(ctx);
    vk_teardown_locked(ctx);
    pthread_mutex_unlock(&ctx->surf_mtx);

    /* N9: retire every remaining token (UINT64_MAX force-expires all
     * orphans) and reap the graveyard. Safe here and only here: the worker
     * thread is joined, alive is false, and every surface control has been
     * released — no plausible SF callback can still be in flight. */
    tx_token_sweep(ctx->cb_shared, UINT64_MAX);
    tx_token_reap_graveyard(ctx->cb_shared);

    /* W7: the join above only orders out the WORKER thread; a concurrent
     * jni_nativeAttachSurface on another JNI thread can still be reading
     * ctrl_map under surf_mtx — take the lock for the final unmap too. */
    pthread_mutex_lock(&ctx->surf_mtx);
    unmap_guest_arenas(ctx);
    pthread_mutex_unlock(&ctx->surf_mtx);
    if (ctx->wake_efd >= 0) close(ctx->wake_efd);
    cb_shared_release(ctx->cb_shared);
    pthread_mutex_destroy(&ctx->io_mtx);
    pthread_mutex_destroy(&ctx->surf_mtx);
    free(ctx);
}

static jint jni_nativeAttachSurface(
    JNIEnv *env,
    jclass  clazz,
    jlong   handle,
    jobject jSurface,
    jobject jSurfaceControl,
    jint    width,
    jint    height,
    jint    refreshHz
) {
    (void)clazz;
    EntropicHwcCtx *ctx = (EntropicHwcCtx *)(uintptr_t)handle;
    if (!ctx || !jSurface) return HWC_MODE_DETACHED;

    int hz = (refreshHz >= 30 && refreshHz <= 240) ? (int)refreshHz : 60;
    atomic_store_explicit(&ctx->host_refresh_hz, hz, memory_order_relaxed);

    ANativeWindow *anw = ANativeWindow_fromSurface(env, jSurface);
    ASurfaceControl *root_sc = NULL;
    if (g_pfn_sc_from_java != NULL && jSurfaceControl != NULL) {
        root_sc = g_pfn_sc_from_java(env, jSurfaceControl);
    }
    if (root_sc == NULL && anw != NULL) {
        root_sc = ASurfaceControl_createFromWindow(anw, "entropic_root");
    }

    pthread_mutex_lock(&ctx->surf_mtx);
    release_surface_locked(ctx);
    ctx->anw = anw;
    ctx->root_sc = root_sc;
    ctx->surface_w = (width > 0) ? width : 1;
    ctx->surface_h = (height > 0) ? height : 1;
    compute_viewport_locked(ctx);

    int mode = HWC_MODE_DETACHED;
    if (ctx->root_sc != NULL) {
        ctx->desktop_sc = ASurfaceControl_create(ctx->root_sc, "entropic_desktop");
        ctx->cursor_sc = ASurfaceControl_create(ctx->root_sc, "entropic_cursor");
        if (ctx->desktop_sc != NULL) {
            mode = HWC_MODE_ASURFACE;
            atomic_store_explicit(&ctx->hwc_mode, mode, memory_order_release);
            upload_cursor_sprite_locked(ctx);
        }
    }
    if (mode == HWC_MODE_DETACHED && ctx->anw != NULL) {
        mode = HWC_MODE_ANW_DIRECT;
        atomic_store_explicit(&ctx->hwc_mode, mode, memory_order_release);
    }
    bool has_root = (ctx->root_sc != NULL);
    bool has_desk = (ctx->desktop_sc != NULL);
    bool has_cur = (ctx->cursor_sc != NULL);
    pthread_mutex_unlock(&ctx->surf_mtx);

    send_or_queue_input(ctx, IN_SET_REFRESH_HZ, hz, 0, 0);
    send_or_queue_input(ctx, IN_FULL_REFRESH, 0, 0, 0);
    hwc_trace(ctx, "ATTACH %dx%d @ %dHz mode=%d root_sc=%d desktop_sc=%d cursor_sc=%d api34_sc=%d",
              (int)width, (int)height, hz, mode, has_root ? 1 : 0, has_desk ? 1 : 0, has_cur ? 1 : 0,
              (g_pfn_sc_from_java != NULL && jSurfaceControl != NULL) ? 1 : 0);
    return (jint)mode;
}

static void jni_nativeResizeSurface(JNIEnv *env, jclass clazz, jlong handle, jint width, jint height, jint refreshHz) {
    (void)env;
    (void)clazz;
    EntropicHwcCtx *ctx = (EntropicHwcCtx *)(uintptr_t)handle;
    if (!ctx) return;

    int hz = (refreshHz >= 30 && refreshHz <= 240) ? (int)refreshHz : 60;
    int prev_hz = atomic_exchange_explicit(&ctx->host_refresh_hz, hz, memory_order_relaxed);

    pthread_mutex_lock(&ctx->surf_mtx);
    ctx->surface_w = (width > 0) ? width : 1;
    ctx->surface_h = (height > 0) ? height : 1;
    compute_viewport_locked(ctx);
    if (ctx->desktop_sc && ctx->fb_w > 0 && ctx->fb_h > 0) {
        ASurfaceTransaction *tx = ASurfaceTransaction_create();
        ARect src_rect = { 0, 0, (int32_t)ctx->fb_w, (int32_t)ctx->fb_h };
        ARect dst_rect = {
            ctx->view_left,
            ctx->view_top,
            ctx->view_left + ctx->view_w,
            ctx->view_top + ctx->view_h
        };
        ASurfaceTransaction_setGeometry(tx, ctx->desktop_sc, &src_rect, &dst_rect, 0);
        apply_cursor_geometry_tx_locked(ctx, tx, NULL);
        ASurfaceTransaction_apply(tx);
        ASurfaceTransaction_delete(tx);
    }
    pthread_mutex_unlock(&ctx->surf_mtx);

    if (hz != prev_hz) {
        send_or_queue_input(ctx, IN_SET_REFRESH_HZ, hz, 0, 0);
    }
    send_or_queue_input(ctx, IN_FULL_REFRESH, 0, 0, 0);
}

static void jni_nativeDetachSurface(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    EntropicHwcCtx *ctx = (EntropicHwcCtx *)(uintptr_t)handle;
    if (!ctx) return;
    hwc_trace(ctx, "DETACH");
    pthread_mutex_lock(&ctx->surf_mtx);
    release_surface_locked(ctx);
    pthread_mutex_unlock(&ctx->surf_mtx);
}

static void jni_nativeSetPaused(JNIEnv *env, jclass clazz, jlong handle, jboolean paused) {
    (void)env;
    (void)clazz;
    EntropicHwcCtx *ctx = (EntropicHwcCtx *)(uintptr_t)handle;
    if (!ctx) return;
    bool was_paused = atomic_exchange_explicit(&ctx->paused, (bool)paused, memory_order_acq_rel);
    if (was_paused && !paused) {
        send_or_queue_input(ctx, IN_FULL_REFRESH, 0, 0, 0);
    }
}

static void jni_nativeMoveCursor(JNIEnv *env, jclass clazz, jlong handle, jint fx, jint fy) {
    (void)env;
    (void)clazz;
    EntropicHwcCtx *ctx = (EntropicHwcCtx *)(uintptr_t)handle;
    if (!ctx) return;

    pthread_mutex_lock(&ctx->surf_mtx);
    ctx->pointer_x = (int32_t)fx;
    ctx->pointer_y = (int32_t)fy;
    if (ctx->cursor_sc && !atomic_load_explicit(&ctx->paused, memory_order_relaxed)) {
        ASurfaceTransaction *tx = ASurfaceTransaction_create();
        apply_cursor_geometry_tx_locked(ctx, tx, NULL);
        ASurfaceTransaction_apply(tx);
        ASurfaceTransaction_delete(tx);
    }
    pthread_mutex_unlock(&ctx->surf_mtx);

    send_or_queue_input(ctx, IN_MOUSE_MOVE, (int32_t)fx, (int32_t)fy, 0);
}

static void jni_nativeSendInput(JNIEnv *env, jclass clazz, jlong handle, jint type, jint a, jint b) {
    (void)env;
    (void)clazz;
    EntropicHwcCtx *ctx = (EntropicHwcCtx *)(uintptr_t)handle;
    if (!ctx) return;
    if ((uint32_t)type == IN_SET_REFRESH_HZ && a >= 30 && a <= 240) {
        atomic_store_explicit(&ctx->host_refresh_hz, (int)a, memory_order_relaxed);
    }
    send_or_queue_input(ctx, (uint32_t)type, (int32_t)a, (int32_t)b, 0);
}

static void jni_nativePackStats(JNIEnv *env, jclass clazz, jlong handle, jlongArray outArr) {
    (void)clazz;
    EntropicHwcCtx *ctx = (EntropicHwcCtx *)(uintptr_t)handle;
    if (!ctx || !outArr) return;
    jsize len = (*env)->GetArrayLength(env, outArr);
    if (len < 12) return;

    jlong vals[12];
    pthread_mutex_lock(&ctx->surf_mtx);
    vals[0]  = (jlong)atomic_load_explicit(&ctx->latest_seq, memory_order_acquire);
    vals[1]  = (jlong)ctx->fb_w;
    vals[2]  = (jlong)ctx->fb_h;
    vals[3]  = (jlong)atomic_load_explicit(&ctx->host_refresh_hz, memory_order_relaxed);
    vals[4]  = (jlong)atomic_load_explicit(&ctx->transport_mode, memory_order_relaxed);
    vals[5]  = (jlong)atomic_load_explicit(&ctx->hwc_mode, memory_order_acquire);
    vals[6]  = atomic_load_explicit(&ctx->socket_connected, memory_order_acquire) ? 1 : 0;
    vals[7]  = (jlong)ctx->view_left;
    vals[8]  = (jlong)ctx->view_top;
    vals[9]  = (jlong)ctx->view_w;
    vals[10] = (jlong)ctx->view_h;
    vals[11] = ctx->cursor_visible ? 1 : 0;
    pthread_mutex_unlock(&ctx->surf_mtx);

    (*env)->SetLongArrayRegion(env, outArr, 0, 12, vals);
}

static void jni_nativeSwitchSocket(JNIEnv *env, jclass clazz, jlong handle, jstring jNewSockPath) {
    (void)clazz;
    EntropicHwcCtx *ctx = (EntropicHwcCtx *)(uintptr_t)handle;
    if (!ctx || !jNewSockPath) return;

    const char *cpath = (*env)->GetStringUTFChars(env, jNewSockPath, NULL);
    if (!cpath) return;

    bool changed = false;
    pthread_mutex_lock(&ctx->io_mtx);
    if (strncmp(ctx->sock_path, cpath, sizeof(ctx->sock_path) - 1) != 0 ||
        atomic_load_explicit(&ctx->switch_requested, memory_order_acquire)) {
        strncpy(ctx->pending_sock_path, cpath, sizeof(ctx->pending_sock_path) - 1);
        ctx->pending_sock_path[sizeof(ctx->pending_sock_path) - 1] = '\0';
        ctx->in_head = 0;
        ctx->in_tail = 0;
        ctx->send_part_off = 0; /* N6: next connection starts a clean stream */
        ctx->has_pending_move = false;
        ctx->last_move_send_ns = 0ull;
        atomic_store_explicit(&ctx->latest_seq, 0ull, memory_order_release);
        atomic_store_explicit(&ctx->switch_requested, true, memory_order_release);
        changed = true;
    }
    pthread_mutex_unlock(&ctx->io_mtx);
    (*env)->ReleaseStringUTFChars(env, jNewSockPath, cpath);

    if (changed && ctx->wake_efd >= 0) {
        uint64_t one = 1ull;
        ssize_t w = write(ctx->wake_efd, &one, sizeof(one));
        (void)w;
    }
}

#ifndef SYS_pidfd_open
#define SYS_pidfd_open 434
#endif
#ifndef SYS_process_madvise
#define SYS_process_madvise 440
#endif
#ifndef MADV_PAGEOUT
#define MADV_PAGEOUT 21
#endif

static jint jni_nativeBalloonPidsToZram(JNIEnv *env, jclass clazz, jintArray jPids) {
    (void)clazz;
    if (!jPids) return 0;
    jsize n = (*env)->GetArrayLength(env, jPids);
    if (n <= 0) return 0;
    jint *pids = (*env)->GetIntArrayElements(env, jPids, NULL);
    if (!pids) return 0;

    int total_kb = 0;
    bool seccomp_blocked = false;
    for (jsize i = 0; i < n && !seccomp_blocked; i++) {
        int pid = (int)pids[i];
        if (pid <= 1) continue;
        int pidfd = (int)syscall(SYS_pidfd_open, pid, 0u);
        if (pidfd < 0) {
            if (errno == ENOSYS || errno == EPERM) seccomp_blocked = true;
            continue;
        }
        char mpath[64];
        snprintf(mpath, sizeof(mpath), "/proc/%d/maps", pid);
        FILE *fp = fopen(mpath, "r");
        if (fp) {
            struct iovec iovs[64];
            size_t cnt = 0;
            char line[512];
            while (fgets(line, sizeof(line), fp)) {
                unsigned long start = 0, end = 0;
                char perms[8] = {0};
                if (sscanf(line, "%lx-%lx %4s", &start, &end, perms) == 3) {
                    bool rw = (perms[0] == 'r' && perms[1] == 'w');
                    bool is_anon = (strchr(line, '/') == NULL && strstr(line, "[vvar]") == NULL && strstr(line, "[vdso]") == NULL);
                    bool is_shm = (strstr(line, "/dev/shm") != NULL || strstr(line, "memfd:") != NULL);
                    if (rw && (is_anon || is_shm) && end > start) {
                        size_t len = (size_t)(end - start);
                        if (len >= 65536u && len <= 256u * 1024u * 1024u) {
                            iovs[cnt].iov_base = (void *)(uintptr_t)start;
                            iovs[cnt].iov_len = len;
                            cnt++;
                            if (cnt == 64u) {
                                ssize_t r = syscall(SYS_process_madvise, pidfd, iovs, cnt, MADV_PAGEOUT, 0u);
                                if (r > 0) total_kb += (int)(r / 1024);
                                else if (r < 0 && (errno == ENOSYS || errno == EPERM)) { seccomp_blocked = true; break; }
                                cnt = 0;
                            }
                        }
                    }
                }
            }
            if (cnt > 0 && !seccomp_blocked) {
                ssize_t r = syscall(SYS_process_madvise, pidfd, iovs, cnt, MADV_PAGEOUT, 0u);
                if (r > 0) total_kb += (int)(r / 1024);
                else if (r < 0 && (errno == ENOSYS || errno == EPERM)) seccomp_blocked = true;
            }
            fclose(fp);
        }
        close(pidfd);
    }
    (*env)->ReleaseIntArrayElements(env, jPids, pids, JNI_ABORT);
    return seccomp_blocked ? -1 : (jint)total_kb;
}

static const JNINativeMethod k_methods[] = {
    { "nativeCreate",            "(Ljava/lang/String;I)J",                          (void *)jni_nativeCreate },
    { "nativeDestroy",           "(J)V",                                            (void *)jni_nativeDestroy },
    { "nativeSwitchSocket",      "(JLjava/lang/String;)V",                          (void *)jni_nativeSwitchSocket },
    { "nativeAttachSurface",     "(JLandroid/view/Surface;Ljava/lang/Object;III)I", (void *)jni_nativeAttachSurface },
    { "nativeResizeSurface",     "(JIII)V",                                         (void *)jni_nativeResizeSurface },
    { "nativeDetachSurface",     "(J)V",                                            (void *)jni_nativeDetachSurface },
    { "nativeSetPaused",         "(JZ)V",                                           (void *)jni_nativeSetPaused },
    { "nativeMoveCursor",        "(JII)V",                                          (void *)jni_nativeMoveCursor },
    { "nativeSendInput",         "(JIII)V",                                         (void *)jni_nativeSendInput },
    { "nativePackStats",         "(J[J)V",                                          (void *)jni_nativePackStats },
    { "nativeBalloonPidsToZram", "([I)I",                                           (void *)jni_nativeBalloonPidsToZram },
};

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_ERR;
    }
    jclass cls = (*env)->FindClass(env, "com/entropic/linux/runtime/EntropicHwcNative");
    if (!cls) return JNI_ERR;
    if ((*env)->RegisterNatives(env, cls, k_methods, (jint)(sizeof(k_methods) / sizeof(k_methods[0]))) != 0) {
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}
