#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ipc.h>
#include <sys/shm.h>
#include <time.h>
#include <unistd.h>

#include <X11/Xlib.h>
#include <X11/Xutil.h>
#include <X11/extensions/XShm.h>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

/*
 * EntropicLinux libglvnd EGL Vendor Proxy ICD (libEGL_entropic.so)
 * -------------------------------------------------------------------------------
 * Dissolves the DRI3=0 Xvfb WSI wall on Adreno KGSL (Turnip+Zink / Freedreno):
 *   - Loaded strictly by libglvnd via __EGL_VENDOR_LIBRARY_DIRS (zero LD_PRELOAD
 *     blast radius on bash/apt/ffmpeg/melt-7; intercepts 100% of EGL clients
 *     including dlopen("libEGL.so.1")+dlsym, Qt6/Kdenlive, GTK, SDL2, GLFW).
 *   - Zero DT_NEEDED on libX11/libXext (lazy dlopen only on first X11 window).
 *   - Auto-bypasses on non-X11 platforms (Wayland/Surfaceless/GBM), DRI3-capable
 *     X servers, software renderers (llvmpipe/softpipe/swrast), or
 *     ENTROPIC_EGL_PRESENT=0.
 *   - Preserves exact Qt6/QRhi GL state, handles multi-context PBO ownership,
 *     matches per-window 24/32-bit visuals, uses damage-rect cropping, double-
 *     buffered XShm[2] with immediate IPC_RMID (zero /dev/shm leaks, zero tear),
 *     chunked XPutImage fallback, and fork-safe private X11 connection.
 */

/* ==================== FROZEN KHRONOS EGL / GL / GLVND ABI ==================== */
typedef void *EGLDisplay;
typedef void *EGLConfig;
typedef void *EGLSurface;
typedef void *EGLContext;
typedef unsigned int EGLBoolean;
typedef unsigned int EGLenum;
typedef int32_t EGLint;
typedef intptr_t EGLAttrib;

typedef unsigned int GLenum;
typedef unsigned int GLbitfield;
typedef unsigned int GLuint;
typedef int GLint;
typedef int GLsizei;
typedef unsigned char GLboolean;
typedef intptr_t GLintptr;
typedef intptr_t GLsizeiptr;
typedef uint64_t GLuint64;
typedef void *GLsync;

#define EGL_FALSE                        0u
#define EGL_TRUE                         1u
#define EGL_NO_DISPLAY                   ((EGLDisplay)0)
#define EGL_NO_SURFACE                   ((EGLSurface)0)
#define EGL_NO_CONTEXT                   ((EGLContext)0)
#define EGL_NONE                         0x3038u
#define EGL_WIDTH                        0x3057u
#define EGL_HEIGHT                       0x3056u
#define EGL_DRAW                         0x3059u
#define EGL_RENDER_BUFFER                0x3086u
#define EGL_BACK_BUFFER                  0x3084u
#define EGL_SINGLE_BUFFER                0x3085u
#define EGL_CONTEXT_CLIENT_TYPE          0x3097u
#define EGL_CONTEXT_CLIENT_VERSION       0x3098u
#define EGL_OPENGL_ES_API                0x30A0u
#define EGL_OPENGL_API                   0x30A2u
#define EGL_PLATFORM_X11_KHR             0x31D5u
#define EGL_PLATFORM_XCB_EXT             0x31DCu

#define GL_RENDERER                      0x1F01u
#define GL_EXTENSIONS                    0x1F03u
#define GL_FRONT                         0x0404u
#define GL_BACK                          0x0405u
#define GL_RGBA                          0x1908u
#define GL_BGRA                          0x80E1u
#define GL_UNSIGNED_BYTE                 0x1401u
#define GL_READ_BUFFER                   0x0C02u
#define GL_PACK_ROW_LENGTH               0x0CF2u
#define GL_PACK_SKIP_ROWS                0x0CF3u
#define GL_PACK_SKIP_PIXELS              0x0CF4u
#define GL_PACK_ALIGNMENT                0x0D05u
#define GL_FRAMEBUFFER                   0x8D40u
#define GL_READ_FRAMEBUFFER              0x8CA8u
#define GL_FRAMEBUFFER_BINDING           0x8CA6u
#define GL_READ_FRAMEBUFFER_BINDING      0x8CAAu
#define GL_PIXEL_PACK_BUFFER             0x88EBu
#define GL_PIXEL_PACK_BUFFER_BINDING     0x88EDu
#define GL_STREAM_READ                   0x88E1u
#define GL_MAP_READ_BIT                  0x0001u
#define GL_SYNC_GPU_COMMANDS_COMPLETE    0x9117u
#define GL_SYNC_FLUSH_COMMANDS_BIT       0x00000001u
#define GL_ALREADY_SIGNALED              0x911Au
#define GL_TIMEOUT_EXPIRED               0x911Bu
#define GL_CONDITION_SATISFIED           0x911Cu

/* Verified against NVIDIA/libglvnd include/glvnd/libeglabi.h & src/EGL/libeglvendor.c */
typedef struct __EGLvendorInfoRec __EGLvendorInfo;
typedef struct __EGLapiExportsRec {
    void             (*threadInit)(void);
    EGLenum          (*getCurrentApi)(void);
    __EGLvendorInfo *(*getCurrentVendor)(void);
    EGLContext       (*getCurrentContext)(void);
    EGLDisplay       (*getCurrentDisplay)(void);
    EGLSurface       (*getCurrentSurface)(EGLint readdraw);
    void *           (*fetchDispatchEntry)(__EGLvendorInfo *vendor, int index);
    void             (*setEGLError)(EGLint error);
    void             (*setLastVendor)(__EGLvendorInfo *vendor);
    __EGLvendorInfo *(*getVendorFromDisplay)(EGLDisplay dpy);
    __EGLvendorInfo *(*getVendorFromDevice)(void *dev);
    EGLBoolean       (*setVendorForDevice)(void *dev, __EGLvendorInfo *vendor);
} __EGLapiExports;
typedef struct __EGLapiImportsRec {
    EGLDisplay   (*getPlatformDisplay)(EGLenum platform, void *nativeDisplay, const EGLAttrib *attrib_list);
    EGLBoolean   (*getSupportsAPI)(EGLenum api);
    const char * (*getVendorString)(int name);
    void *       (*getProcAddress)(const char *procName);
    void *       (*getDispatchAddress)(const char *procName);
    void         (*setDispatchIndex)(const char *procName, int index);
    GLboolean    (*isPatchSupported)(int type, int stubSize);
    GLboolean    (*initiatePatch)(int type, int stubSize, void *lookupStubOffset);
    void         (*releasePatch)(void);
    void         (*patchThreadAttach)(void);
    EGLenum      (*findNativeDisplayPlatform)(void *native_display);
} __EGLapiImports;

typedef EGLBoolean (*PFN_egl_Main)(uint32_t, const __EGLapiExports *, __EGLvendorInfo *, __EGLapiImports *);

/* EGL proc typedefs */
typedef EGLSurface (*PFN_eglCreateWindowSurface)(EGLDisplay, EGLConfig, uintptr_t, const EGLint *);
typedef EGLSurface (*PFN_eglCreatePlatformWindowSurface)(EGLDisplay, EGLConfig, void *, const EGLAttrib *);
typedef EGLSurface (*PFN_eglCreatePlatformWindowSurfaceEXT)(EGLDisplay, EGLConfig, void *, const EGLint *);
typedef EGLBoolean (*PFN_eglDestroySurface)(EGLDisplay, EGLSurface);
typedef EGLBoolean (*PFN_eglDestroyContext)(EGLDisplay, EGLContext);
typedef EGLBoolean (*PFN_eglTerminate)(EGLDisplay);
typedef EGLBoolean (*PFN_eglSwapBuffers)(EGLDisplay, EGLSurface);
typedef EGLBoolean (*PFN_eglSwapBuffersWithDamage)(EGLDisplay, EGLSurface, const EGLint *, EGLint);
typedef EGLBoolean (*PFN_eglQuerySurface)(EGLDisplay, EGLSurface, EGLint, EGLint *);
typedef EGLBoolean (*PFN_eglQueryContext)(EGLDisplay, EGLContext, EGLint, EGLint *);
typedef EGLSurface (*PFN_eglGetCurrentSurface)(EGLint);
typedef EGLContext (*PFN_eglGetCurrentContext)(void);

/* GL proc typedefs */
typedef const unsigned char *(*PFN_glGetString)(GLenum);
typedef void   (*PFN_glGetIntegerv)(GLenum, GLint *);
typedef void   (*PFN_glPixelStorei)(GLenum, GLint);
typedef void   (*PFN_glReadBuffer)(GLenum);
typedef void   (*PFN_glBindFramebuffer)(GLenum, GLuint);
typedef void   (*PFN_glReadPixels)(GLint, GLint, GLsizei, GLsizei, GLenum, GLenum, void *);
typedef void   (*PFN_glFlush)(void);
typedef void   (*PFN_glFinish)(void);
typedef void   (*PFN_glGenBuffers)(GLsizei, GLuint *);
typedef void   (*PFN_glDeleteBuffers)(GLsizei, const GLuint *);
typedef void   (*PFN_glBindBuffer)(GLenum, GLuint);
typedef void   (*PFN_glBufferData)(GLenum, GLsizeiptr, const void *, GLenum);
typedef void * (*PFN_glMapBufferRange)(GLenum, GLintptr, GLsizeiptr, GLbitfield);
typedef GLboolean (*PFN_glUnmapBuffer)(GLenum);
typedef GLsync (*PFN_glFenceSync)(GLenum, GLbitfield);
typedef GLenum (*PFN_glClientWaitSync)(GLsync, GLbitfield, GLuint64);
typedef void   (*PFN_glDeleteSync)(GLsync);

/* Lazy X11 / XShm proc typedefs (zero DT_NEEDED) */
typedef Display *(*PFN_XOpenDisplay)(const char *);
typedef int      (*PFN_XCloseDisplay)(Display *);
typedef Bool     (*PFN_XQueryExtension)(Display *, const char *, int *, int *, int *);
typedef Status   (*PFN_XGetWindowAttributes)(Display *, Window, XWindowAttributes *);
typedef GC       (*PFN_XCreateGC)(Display *, Drawable, unsigned long, XGCValues *);
typedef int      (*PFN_XFreeGC)(Display *, GC);
typedef XImage * (*PFN_XCreateImage)(Display *, Visual *, unsigned int, int, int, char *, unsigned int, unsigned int, int, int);
typedef int      (*PFN_XPutImage)(Display *, Drawable, GC, XImage *, int, int, int, int, unsigned int, unsigned int);
typedef int      (*PFN_XFlush)(Display *);
typedef int      (*PFN_XSync)(Display *, Bool);
typedef int      (*PFN_XEventsQueued)(Display *, int);
typedef int      (*PFN_XNextEvent)(Display *, XEvent *);
typedef long     (*PFN_XMaxRequestSize)(Display *);
typedef XErrorHandler (*PFN_XSetErrorHandler)(XErrorHandler);

typedef Bool     (*PFN_XShmQueryExtension)(Display *);
typedef int      (*PFN_XShmGetEventBase)(Display *);
typedef XImage * (*PFN_XShmCreateImage)(Display *, Visual *, unsigned int, int, char *, XShmSegmentInfo *, unsigned int, unsigned int);
typedef Bool     (*PFN_XShmAttach)(Display *, XShmSegmentInfo *);
typedef Bool     (*PFN_XShmDetach)(Display *, XShmSegmentInfo *);
typedef Bool     (*PFN_XShmPutImage)(Display *, Drawable, GC, XImage *, int, int, int, int, unsigned int, unsigned int, Bool);

/* ==================== STATE TABLES & CONFIGURATION ==================== */
#define MAX_DISPLAYS  16
#define MAX_SURFACES  64
#define SHM_SLOTS     3
#define PBO_CTX_SLOTS 4
#define PBO_RING      3

typedef struct {
    EGLContext ctx;
    GLuint     id[PBO_RING];
    size_t     bytes[PBO_RING];
    GLsync     fence[PBO_RING];
    int        pending[PBO_RING];
    int        rx[PBO_RING];
    int        ry_x11[PBO_RING];
    int        rw[PBO_RING];
    int        rh[PBO_RING];
    int        rb_swap[PBO_RING];
    int        surf_w[PBO_RING];
    int        surf_h[PBO_RING];
    int        write_idx;
} CtxPboSlot;

typedef struct {
    int        in_use;
    EGLDisplay edpy;
    int        is_x11;
} TrackedDisplay;

typedef struct {
    int             ready;
    int             in_flight;
    XImage         *img;
    XShmSegmentInfo info;
    size_t          bytes;
} ShmSlot;

typedef struct {
    int        in_use;
    EGLDisplay edpy;
    EGLSurface surf;
    Window     win;
    int        bypass;          /* 1 = software renderer or non-drawable -> skip */
    int        renderer_checked;
    int        use_bgra;        /* 1 = GL_BGRA direct; 0 = GL_RGBA + NEON RB swap */
    int        has_pbo;
    int        has_read_fbo;
    int        is_desktop_gl;

    /* Context-keyed GL PBO ring (prevents multi-context ID corruption & overlaps GPU readback) */
    CtxPboSlot pbo_cache[PBO_CTX_SLOTS];
    uint8_t   *scratch_buf;     /* GLES 2.0 / non-PBO fallback */
    size_t     scratch_bytes;

    /* Private X11 presentation state (protected by g_mtx) */
    Visual    *visual;
    int        depth;
    int        win_w;
    int        win_h;
    int        buf_w;
    int        buf_h;
    int        need_attr_refresh;
    GC         gc;
    int        shm_disabled;
    ShmSlot    shm[SHM_SLOTS];
    int        shm_idx;
    uint8_t   *xput_buf;        /* Chunked XPutImage fallback if MIT-SHM unavailable */
    size_t     xput_bytes;
    XImage    *xput_img;
    uint64_t   frame_seq;
    uint64_t   last_swap_ns;
} TrackedSurface;

static pthread_mutex_t g_mtx = PTHREAD_MUTEX_INITIALIZER;
static pthread_once_t  g_atfork_once = PTHREAD_ONCE_INIT;

static void *g_mesa_handle = NULL;
static EGLDisplay (*g_mesa_getPlatformDisplay)(EGLenum, void *, const EGLAttrib *) = NULL;
static void *     (*g_mesa_getProcAddress)(const char *) = NULL;

/* Cached Mesa EGL procs */
static PFN_eglCreateWindowSurface            g_real_createWinSurf = NULL;
static PFN_eglCreatePlatformWindowSurface    g_real_createPlatWinSurf = NULL;
static PFN_eglCreatePlatformWindowSurfaceEXT g_real_createPlatWinSurfEXT = NULL;
static PFN_eglDestroySurface                 g_real_destroySurf = NULL;
static PFN_eglDestroyContext                 g_real_destroyCtx = NULL;
static PFN_eglTerminate                      g_real_terminate = NULL;
static PFN_eglSwapBuffers                    g_real_swapBuffers = NULL;
static PFN_eglSwapBuffersWithDamage          g_real_swapDamageKHR = NULL;
static PFN_eglSwapBuffersWithDamage          g_real_swapDamageEXT = NULL;
static PFN_eglQuerySurface                   g_real_querySurf = NULL;
static PFN_eglQueryContext                   g_real_queryCtx = NULL;
static PFN_eglGetCurrentSurface              g_real_getCurSurf = NULL;
static PFN_eglGetCurrentContext              g_real_getCurCtx = NULL;

/* Cached GL procs (resolved once via Mesa getProcAddress) */
static int                 g_gl_resolved = 0;
static PFN_glGetString     g_glGetString = NULL;
static PFN_glGetIntegerv   g_glGetIntegerv = NULL;
static PFN_glPixelStorei   g_glPixelStorei = NULL;
static PFN_glReadBuffer    g_glReadBuffer = NULL;
static PFN_glBindFramebuffer g_glBindFramebuffer = NULL;
static PFN_glReadPixels    g_glReadPixels = NULL;
static PFN_glFlush         g_glFlush = NULL;
static PFN_glFinish        g_glFinish = NULL;
static PFN_glGenBuffers    g_glGenBuffers = NULL;
static PFN_glDeleteBuffers g_glDeleteBuffers = NULL;
static PFN_glBindBuffer    g_glBindBuffer = NULL;
static PFN_glBufferData    g_glBufferData = NULL;
static PFN_glMapBufferRange g_glMapBufferRange = NULL;
static PFN_glUnmapBuffer   g_glUnmapBuffer = NULL;
static PFN_glFenceSync     g_glFenceSync = NULL;
static PFN_glClientWaitSync g_glClientWaitSync = NULL;
static PFN_glDeleteSync    g_glDeleteSync = NULL;

/* Lazy X11/Xext library & private connection */
static int                      g_x11_init_done = 0;
static int                      g_x11_active = 0; /* 1 = DRI3=0 X11 server ready */
static void                    *g_libx11 = NULL;
static void                    *g_libxext = NULL;
static Display                 *g_xdpy = NULL;
static int                      g_has_xshm = 0;
static int                      g_shm_ev_base = -1;
static long                     g_max_req_bytes = 65536;
static PFN_XOpenDisplay         p_XOpenDisplay = NULL;
static PFN_XCloseDisplay        p_XCloseDisplay = NULL;
static PFN_XQueryExtension      p_XQueryExtension = NULL;
static PFN_XGetWindowAttributes p_XGetWindowAttributes = NULL;
static PFN_XCreateGC            p_XCreateGC = NULL;
static PFN_XFreeGC              p_XFreeGC = NULL;
static PFN_XCreateImage         p_XCreateImage = NULL;
static PFN_XPutImage            p_XPutImage = NULL;
static PFN_XFlush               p_XFlush = NULL;
static PFN_XSync                p_XSync = NULL;
static PFN_XEventsQueued        p_XEventsQueued = NULL;
static PFN_XNextEvent           p_XNextEvent = NULL;
static PFN_XMaxRequestSize      p_XMaxRequestSize = NULL;
static PFN_XSetErrorHandler     p_XSetErrorHandler = NULL;
static PFN_XShmQueryExtension   p_XShmQueryExtension = NULL;
static PFN_XShmGetEventBase     p_XShmGetEventBase = NULL;
static PFN_XShmCreateImage      p_XShmCreateImage = NULL;
static PFN_XShmAttach           p_XShmAttach = NULL;
static PFN_XShmDetach           p_XShmDetach = NULL;
static PFN_XShmPutImage         p_XShmPutImage = NULL;

static TrackedDisplay g_displays[MAX_DISPLAYS];
static TrackedSurface g_surfaces[MAX_SURFACES];

/* Scoped XError trap (strictly filters for g_xdpy and chains to previous handler) */
static XErrorHandler g_prev_xerr = NULL;
static volatile int  g_xerr_hit = 0;

static int entropic_x_error_handler(Display *d, XErrorEvent *ev) {
    if (d == g_xdpy) {
        g_xerr_hit = 1;
        return 0;
    }
    if (g_prev_xerr) return g_prev_xerr(d, ev);
    return 0;
}

static void xerr_trap_begin_locked(void) {
    g_xerr_hit = 0;
    if (p_XSetErrorHandler) {
        g_prev_xerr = p_XSetErrorHandler(entropic_x_error_handler);
    }
}

static int xerr_trap_end_locked(int do_sync) {
    if (do_sync && g_xdpy && p_XSync) {
        p_XSync(g_xdpy, False);
    }
    int hit = g_xerr_hit;
    if (p_XSetErrorHandler) {
        p_XSetErrorHandler(g_prev_xerr);
        g_prev_xerr = NULL;
    }
    return hit;
}

/* ==================== FORK SAFETY ==================== */
static void atfork_prepare(void) {
    pthread_mutex_lock(&g_mtx);
}

static void atfork_parent(void) {
    pthread_mutex_unlock(&g_mtx);
}

static uint64_t monotonic_ns(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0ull;
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static void drain_shm_completions_locked(void) {
    if (!g_xdpy || g_shm_ev_base < 0 || !p_XEventsQueued || !p_XNextEvent) return;
    int comp_type = g_shm_ev_base + ShmCompletion;
    while (p_XEventsQueued(g_xdpy, QueuedAfterReading) > 0) {
        XEvent ev;
        p_XNextEvent(g_xdpy, &ev);
        if (ev.type == comp_type) {
            XShmCompletionEvent *cev = (XShmCompletionEvent *)&ev;
            for (int i = 0; i < MAX_SURFACES; i++) {
                if (!g_surfaces[i].in_use) continue;
                for (int s = 0; s < SHM_SLOTS; s++) {
                    if (g_surfaces[i].shm[s].ready && g_surfaces[i].shm[s].info.shmseg == cev->shmseg) {
                        g_surfaces[i].shm[s].in_flight = 0;
                    }
                }
            }
        }
    }
}

static void clear_pbo_slot_locked(CtxPboSlot *ps, int same_ctx) {
    for (int k = 0; k < PBO_RING; k++) {
        if (ps->fence[k] && same_ctx && g_glDeleteSync) {
            g_glDeleteSync(ps->fence[k]);
        }
        ps->fence[k] = NULL;
        ps->pending[k] = 0;
        if (ps->id[k] != 0 && same_ctx && g_glDeleteBuffers) {
            g_glDeleteBuffers(1, &ps->id[k]);
        }
        ps->id[k] = 0;
        ps->bytes[k] = 0;
    }
    ps->ctx = EGL_NO_CONTEXT;
    ps->write_idx = 0;
}

static void atfork_child(void) {
    /* Child must never send X11 disconnect over parent socket or hold stale mutex/table */
    if (g_xdpy) {
        int fd = ConnectionNumber(g_xdpy);
        if (fd >= 0) close(fd);
        g_xdpy = NULL;
    }
    g_x11_init_done = 0;
    g_x11_active = 0;
    g_shm_ev_base = -1;
    memset(g_displays, 0, sizeof(g_displays));
    memset(g_surfaces, 0, sizeof(g_surfaces));
    pthread_mutex_init(&g_mtx, NULL);
}

static void register_atfork_once(void) {
    pthread_atfork(atfork_prepare, atfork_parent, atfork_child);
}

/* ==================== LAZY X11 & GL RESOLUTION ==================== */
static int env_force_mode(void) {
    const char *v = getenv("ENTROPIC_EGL_PRESENT");
    if (!v || !v[0]) return 1; /* default: auto (active when DRI3=0) */
    if (strcmp(v, "0") == 0 || strcmp(v, "off") == 0 || strcmp(v, "false") == 0) return 0;
    if (strcmp(v, "force") == 0 || strcmp(v, "2") == 0) return 2;
    return 1;
}

static int ensure_x11_locked(void) {
    if (g_x11_init_done) return g_x11_active;
    g_x11_init_done = 1;
    g_x11_active = 0;

    int mode = env_force_mode();
    if (mode == 0) return 0;

    const char *disp_env = getenv("DISPLAY");
    if (!disp_env || !disp_env[0]) return 0;

    g_libx11 = dlopen("libX11.so.6", RTLD_LAZY | RTLD_LOCAL);
    if (!g_libx11) g_libx11 = dlopen("libX11.so", RTLD_LAZY | RTLD_LOCAL);
    if (!g_libx11) return 0;

    p_XOpenDisplay         = (PFN_XOpenDisplay)dlsym(g_libx11, "XOpenDisplay");
    p_XCloseDisplay        = (PFN_XCloseDisplay)dlsym(g_libx11, "XCloseDisplay");
    p_XQueryExtension      = (PFN_XQueryExtension)dlsym(g_libx11, "XQueryExtension");
    p_XGetWindowAttributes = (PFN_XGetWindowAttributes)dlsym(g_libx11, "XGetWindowAttributes");
    p_XCreateGC            = (PFN_XCreateGC)dlsym(g_libx11, "XCreateGC");
    p_XFreeGC              = (PFN_XFreeGC)dlsym(g_libx11, "XFreeGC");
    p_XCreateImage         = (PFN_XCreateImage)dlsym(g_libx11, "XCreateImage");
    p_XPutImage            = (PFN_XPutImage)dlsym(g_libx11, "XPutImage");
    p_XFlush               = (PFN_XFlush)dlsym(g_libx11, "XFlush");
    p_XSync                = (PFN_XSync)dlsym(g_libx11, "XSync");
    p_XEventsQueued        = (PFN_XEventsQueued)dlsym(g_libx11, "XEventsQueued");
    p_XNextEvent           = (PFN_XNextEvent)dlsym(g_libx11, "XNextEvent");
    p_XMaxRequestSize      = (PFN_XMaxRequestSize)dlsym(g_libx11, "XMaxRequestSize");
    p_XSetErrorHandler     = (PFN_XSetErrorHandler)dlsym(g_libx11, "XSetErrorHandler");

    if (!p_XOpenDisplay || !p_XQueryExtension || !p_XGetWindowAttributes ||
        !p_XCreateGC || !p_XFreeGC || !p_XCreateImage || !p_XPutImage ||
        !p_XFlush || !p_XSync) {
        return 0;
    }

    g_xdpy = p_XOpenDisplay(NULL);
    if (!g_xdpy) return 0;

    /* Prevent ffmpeg/melt-7/render children from inheriting our private X11 socket */
    int xfd = ConnectionNumber(g_xdpy);
    if (xfd >= 0) {
        int fl = fcntl(xfd, F_GETFD);
        if (fl >= 0) fcntl(xfd, F_SETFD, fl | FD_CLOEXEC);
    }

    /* Auto-bypass on genuine DRI3 X servers unless explicitly forced */
    int op = 0, ev = 0, er = 0;
    Bool has_dri3 = p_XQueryExtension(g_xdpy, "DRI3", &op, &ev, &er);
    if (has_dri3 && mode != 2) {
        if (p_XCloseDisplay) p_XCloseDisplay(g_xdpy);
        g_xdpy = NULL;
        return 0;
    }

    long max_req = p_XMaxRequestSize ? p_XMaxRequestSize(g_xdpy) : 16384L;
    if (max_req > 256L) g_max_req_bytes = (max_req - 64L) * 4L;

    g_libxext = dlopen("libXext.so.6", RTLD_LAZY | RTLD_LOCAL);
    if (!g_libxext) g_libxext = dlopen("libXext.so", RTLD_LAZY | RTLD_LOCAL);
    if (g_libxext) {
        p_XShmQueryExtension = (PFN_XShmQueryExtension)dlsym(g_libxext, "XShmQueryExtension");
        p_XShmGetEventBase   = (PFN_XShmGetEventBase)dlsym(g_libxext, "XShmGetEventBase");
        p_XShmCreateImage    = (PFN_XShmCreateImage)dlsym(g_libxext, "XShmCreateImage");
        p_XShmAttach         = (PFN_XShmAttach)dlsym(g_libxext, "XShmAttach");
        p_XShmDetach         = (PFN_XShmDetach)dlsym(g_libxext, "XShmDetach");
        p_XShmPutImage       = (PFN_XShmPutImage)dlsym(g_libxext, "XShmPutImage");
        if (p_XShmQueryExtension && p_XShmCreateImage && p_XShmAttach &&
            p_XShmDetach && p_XShmPutImage && p_XShmQueryExtension(g_xdpy)) {
            g_has_xshm = 1;
            if (p_XShmGetEventBase && p_XEventsQueued && p_XNextEvent) {
                g_shm_ev_base = p_XShmGetEventBase(g_xdpy);
            }
        }
    }

    g_x11_active = 1;
    return 1;
}

static void *resolve_gl_proc(const char *name) {
    void *fn = g_mesa_getProcAddress ? g_mesa_getProcAddress(name) : NULL;
    if (!fn) fn = dlsym(RTLD_DEFAULT, name);
    return fn;
}

static void ensure_gl_procs_locked(void) {
    if (g_gl_resolved) return;
    g_gl_resolved = 1;
    g_glGetString       = (PFN_glGetString)resolve_gl_proc("glGetString");
    g_glGetIntegerv     = (PFN_glGetIntegerv)resolve_gl_proc("glGetIntegerv");
    g_glPixelStorei     = (PFN_glPixelStorei)resolve_gl_proc("glPixelStorei");
    g_glReadBuffer      = (PFN_glReadBuffer)resolve_gl_proc("glReadBuffer");
    g_glBindFramebuffer = (PFN_glBindFramebuffer)resolve_gl_proc("glBindFramebuffer");
    g_glReadPixels      = (PFN_glReadPixels)resolve_gl_proc("glReadPixels");
    g_glFlush           = (PFN_glFlush)resolve_gl_proc("glFlush");
    g_glFinish          = (PFN_glFinish)resolve_gl_proc("glFinish");
    g_glGenBuffers      = (PFN_glGenBuffers)resolve_gl_proc("glGenBuffers");
    g_glDeleteBuffers   = (PFN_glDeleteBuffers)resolve_gl_proc("glDeleteBuffers");
    g_glBindBuffer      = (PFN_glBindBuffer)resolve_gl_proc("glBindBuffer");
    g_glBufferData      = (PFN_glBufferData)resolve_gl_proc("glBufferData");
    g_glMapBufferRange  = (PFN_glMapBufferRange)resolve_gl_proc("glMapBufferRange");
    g_glUnmapBuffer     = (PFN_glUnmapBuffer)resolve_gl_proc("glUnmapBuffer");
    g_glFenceSync       = (PFN_glFenceSync)resolve_gl_proc("glFenceSync");
    g_glClientWaitSync  = (PFN_glClientWaitSync)resolve_gl_proc("glClientWaitSync");
    g_glDeleteSync      = (PFN_glDeleteSync)resolve_gl_proc("glDeleteSync");
}

/* ==================== SURFACE & SHM LIFECYCLE ==================== */
static TrackedDisplay *find_display_locked(EGLDisplay edpy) {
    for (int i = 0; i < MAX_DISPLAYS; i++) {
        if (g_displays[i].in_use && g_displays[i].edpy == edpy) return &g_displays[i];
    }
    return NULL;
}

static TrackedSurface *find_surface_locked(EGLDisplay edpy, EGLSurface surf) {
    for (int i = 0; i < MAX_SURFACES; i++) {
        if (g_surfaces[i].in_use && g_surfaces[i].edpy == edpy && g_surfaces[i].surf == surf) {
            return &g_surfaces[i];
        }
    }
    return NULL;
}

static void destroy_x11_buffers_locked(TrackedSurface *ts) {
    if (g_xdpy) {
        xerr_trap_begin_locked();
        for (int i = 0; i < SHM_SLOTS; i++) {
            if (ts->shm[i].ready) {
                if (p_XShmDetach) p_XShmDetach(g_xdpy, &ts->shm[i].info);
                if (ts->shm[i].img) {
                    ts->shm[i].img->data = NULL;
                    XDestroyImage(ts->shm[i].img);
                }
                if (ts->shm[i].info.shmaddr && ts->shm[i].info.shmaddr != (char *)-1) {
                    shmdt(ts->shm[i].info.shmaddr);
                }
                if (ts->shm[i].info.shmid >= 0) {
                    shmctl(ts->shm[i].info.shmid, IPC_RMID, NULL);
                }
                memset(&ts->shm[i], 0, sizeof(ts->shm[i]));
                ts->shm[i].info.shmid = -1;
            }
        }
        xerr_trap_end_locked(1);
        drain_shm_completions_locked();
    }
    if (ts->xput_img) {
        ts->xput_img->data = NULL;
        XDestroyImage(ts->xput_img);
        ts->xput_img = NULL;
    }
    free(ts->xput_buf);
    ts->xput_buf = NULL;
    ts->xput_bytes = 0;
    ts->buf_w = 0;
    ts->buf_h = 0;
}

static void destroy_surface_entry_locked(TrackedSurface *ts, EGLContext cur_ctx) {
    /* Only delete GL PBOs/fences whose owning context is currently bound on this thread */
    for (int i = 0; i < PBO_CTX_SLOTS; i++) {
        if (ts->pbo_cache[i].ctx != EGL_NO_CONTEXT) {
            int same_ctx = (cur_ctx != EGL_NO_CONTEXT && cur_ctx == ts->pbo_cache[i].ctx);
            clear_pbo_slot_locked(&ts->pbo_cache[i], same_ctx);
        }
    }

    free(ts->scratch_buf);
    ts->scratch_buf = NULL;
    ts->scratch_bytes = 0;

    destroy_x11_buffers_locked(ts);
    if (g_xdpy && ts->gc && p_XFreeGC) {
        xerr_trap_begin_locked();
        p_XFreeGC(g_xdpy, ts->gc);
        xerr_trap_end_locked(0);
    }
    ts->gc = NULL;
    memset(ts, 0, sizeof(*ts));
}

static int ensure_x11_surface_buffers_locked(TrackedSurface *ts, int w, int h) {
    if (!g_xdpy || w <= 0 || h <= 0) return 0;

    /* Fast path: steady-state video/UI playback skips synchronous XGetWindowAttributes round-trip */
    int buffers_ready = (ts->gc != NULL && ts->buf_w == w && ts->buf_h == h &&
                         ((!ts->shm_disabled && ts->shm[0].ready) ||
                          (ts->shm_disabled && ts->xput_img != NULL)));
    if (buffers_ready && !ts->need_attr_refresh && ts->win_w == w && ts->win_h == h) {
        return 1;
    }

    XWindowAttributes attr;
    memset(&attr, 0, sizeof(attr));
    xerr_trap_begin_locked();
    Status ok = p_XGetWindowAttributes(g_xdpy, ts->win, &attr);
    int xerr = xerr_trap_end_locked(0);
    if (!ok || xerr || !attr.visual || (attr.depth != 24 && attr.depth != 32)) {
        return 0;
    }
    ts->win_w = attr.width;
    ts->win_h = attr.height;
    ts->need_attr_refresh = 0;

    if (!ts->gc || ts->visual != attr.visual || ts->depth != attr.depth) {
        destroy_x11_buffers_locked(ts);
        if (ts->gc && p_XFreeGC) {
            xerr_trap_begin_locked();
            p_XFreeGC(g_xdpy, ts->gc);
            xerr_trap_end_locked(0);
            ts->gc = NULL;
        }
        ts->visual = attr.visual;
        ts->depth  = attr.depth;
        XGCValues gcv;
        memset(&gcv, 0, sizeof(gcv));
        gcv.graphics_exposures = False;
        xerr_trap_begin_locked();
        ts->gc = p_XCreateGC(g_xdpy, ts->win, GCGraphicsExposures, &gcv);
        if (xerr_trap_end_locked(0) || !ts->gc) {
            ts->gc = NULL;
            return 0;
        }
    }

    if (ts->buf_w == w && ts->buf_h == h &&
        ((!ts->shm_disabled && ts->shm[0].ready) || (ts->shm_disabled && ts->xput_img != NULL))) {
        return 1;
    }

    destroy_x11_buffers_locked(ts);

    /* Prefer triple-buffered MIT-SHM backed by libentropic_shm.so (/dev/shm) */
    if (g_has_xshm && !ts->shm_disabled) {
        int all_ok = 1;
        for (int i = 0; i < SHM_SLOTS; i++) {
            ShmSlot *s = &ts->shm[i];
            memset(s, 0, sizeof(*s));
            s->info.shmid = -1;
            s->img = p_XShmCreateImage(g_xdpy, ts->visual, (unsigned int)ts->depth,
                                       ZPixmap, NULL, &s->info, (unsigned int)w, (unsigned int)h);
            if (!s->img || s->img->bits_per_pixel != 32) {
                all_ok = 0;
                break;
            }
            size_t bytes = (size_t)s->img->bytes_per_line * (size_t)s->img->height;
            s->info.shmid = shmget(IPC_PRIVATE, bytes, IPC_CREAT | 0666);
            if (s->info.shmid < 0) {
                all_ok = 0;
                break;
            }
            s->info.shmaddr = (char *)shmat(s->info.shmid, NULL, 0);
            if (s->info.shmaddr == (char *)-1) {
                shmctl(s->info.shmid, IPC_RMID, NULL);
                s->info.shmid = -1;
                all_ok = 0;
                break;
            }
            s->img->data = s->info.shmaddr;
            s->info.readOnly = False;
            xerr_trap_begin_locked();
            Bool att = p_XShmAttach(g_xdpy, &s->info);
            int att_err = xerr_trap_end_locked(1);
            /* Mark IPC_RMID immediately after XSync so /dev/shm auto-reaps even on SIGKILL */
            shmctl(s->info.shmid, IPC_RMID, NULL);
            if (!att || att_err) {
                shmdt(s->info.shmaddr);
                s->info.shmaddr = NULL;
                s->info.shmid = -1;
                s->img->data = NULL;
                XDestroyImage(s->img);
                s->img = NULL;
                all_ok = 0;
                break;
            }
            s->bytes = bytes;
            s->ready = 1;
            s->in_flight = 0;
        }
        if (all_ok) {
            ts->buf_w = w;
            ts->buf_h = h;
            ts->shm_idx = 0;
            return 1;
        }
        destroy_x11_buffers_locked(ts);
        ts->shm_disabled = 1;
    }

    /* Fallback: regular client buffer + chunked XPutImage (works even without LD_PRELOAD) */
    size_t bytes = (size_t)w * (size_t)h * 4u;
    ts->xput_buf = (uint8_t *)malloc(bytes);
    if (!ts->xput_buf) return 0;
    ts->xput_img = p_XCreateImage(g_xdpy, ts->visual, (unsigned int)ts->depth,
                                  ZPixmap, 0, (char *)ts->xput_buf,
                                  (unsigned int)w, (unsigned int)h, 32, w * 4);
    if (!ts->xput_img || ts->xput_img->bits_per_pixel != 32) {
        if (ts->xput_img) { ts->xput_img->data = NULL; XDestroyImage(ts->xput_img); ts->xput_img = NULL; }
        free(ts->xput_buf);
        ts->xput_buf = NULL;
        return 0;
    }
    ts->xput_bytes = bytes;
    ts->buf_w = w;
    ts->buf_h = h;
    return 1;
}

/* ==================== SINGLE-PASS Y-FLIP + OPTIONAL NEON R<->B SWAP ==================== */
static void copy_row_rb_swap(uint8_t *dst, const uint8_t *src, int pixels) {
    int x = 0;
#if defined(__aarch64__)
    static const uint8_t k_swiz_tbl[16] = {
        2, 1, 0, 3,
        6, 5, 4, 7,
        10, 9, 8, 11,
        14, 13, 12, 15
    };
    const uint8x16_t tbl = vld1q_u8(k_swiz_tbl);
    for (; x + 16 <= pixels; x += 16) {
        const uint8_t *s = src + (size_t)x * 4u;
        uint8_t *d = dst + (size_t)x * 4u;
        __builtin_prefetch(s + 256, 0, 1);
        vst1q_u8(d,      vqtbl1q_u8(vld1q_u8(s),      tbl));
        vst1q_u8(d + 16, vqtbl1q_u8(vld1q_u8(s + 16), tbl));
        vst1q_u8(d + 32, vqtbl1q_u8(vld1q_u8(s + 32), tbl));
        vst1q_u8(d + 48, vqtbl1q_u8(vld1q_u8(s + 48), tbl));
    }
    for (; x + 4 <= pixels; x += 4) {
        const uint8_t *s = src + (size_t)x * 4u;
        uint8_t *d = dst + (size_t)x * 4u;
        vst1q_u8(d, vqtbl1q_u8(vld1q_u8(s), tbl));
    }
#endif
    for (; x < pixels; x++) {
        const uint8_t *s = src + (size_t)x * 4u;
        uint8_t *d = dst + (size_t)x * 4u;
        d[0] = s[2];
        d[1] = s[1];
        d[2] = s[0];
        d[3] = s[3];
    }
}

static void yflip_copy_rect(uint8_t *dst_base, int dst_stride,
                            const uint8_t *src_tight, int rx, int ry_x11,
                            int rw, int rh, int rb_swap) {
    size_t row_bytes = (size_t)rw * 4u;
    for (int row = 0; row < rh; row++) {
        const uint8_t *src_row = src_tight + (size_t)(rh - 1 - row) * row_bytes;
        uint8_t *dst_row = dst_base + (size_t)(ry_x11 + row) * (size_t)dst_stride + (size_t)rx * 4u;
        if (!rb_swap) {
            memcpy(dst_row, src_row, row_bytes);
        } else {
            copy_row_rb_swap(dst_row, src_row, rw);
        }
    }
}

/* ==================== CORE PRESENT PIPELINE (CALLED BEFORE REAL SWAP) ==================== */
static void present_surface_before_swap(EGLDisplay edpy, EGLSurface surf,
                                        const EGLint *rects, EGLint n_rects) {
    if (!g_real_querySurf || !g_real_getCurCtx || !g_real_getCurSurf) return;

    EGLContext cur_ctx = g_real_getCurCtx();
    if (cur_ctx == EGL_NO_CONTEXT) return;
    if (g_real_getCurSurf(EGL_DRAW) != surf) return;

    pthread_mutex_lock(&g_mtx);
    TrackedSurface *ts = find_surface_locked(edpy, surf);
    if (!ts || ts->bypass || ts->win == 0) {
        pthread_mutex_unlock(&g_mtx);
        return;
    }

    if (!ensure_x11_locked()) {
        ts->bypass = 1;
        pthread_mutex_unlock(&g_mtx);
        return;
    }
    ensure_gl_procs_locked();
    if (!g_glReadPixels || !g_glGetIntegerv || !g_glPixelStorei) {
        ts->bypass = 1;
        pthread_mutex_unlock(&g_mtx);
        return;
    }

    /* One-time per-surface renderer & API capability probe (auto-bypass on llvmpipe) */
    if (!ts->renderer_checked) {
        ts->renderer_checked = 1;
        const char *rend = g_glGetString ? (const char *)g_glGetString(GL_RENDERER) : NULL;
        if (rend && (strstr(rend, "llvmpipe") || strstr(rend, "softpipe") || strstr(rend, "swrast"))) {
            ts->bypass = 1;
            pthread_mutex_unlock(&g_mtx);
            return;
        }
        EGLint api = EGL_OPENGL_ES_API;
        EGLint major = 2;
        if (g_real_queryCtx) {
            g_real_queryCtx(edpy, cur_ctx, EGL_CONTEXT_CLIENT_TYPE, &api);
            g_real_queryCtx(edpy, cur_ctx, EGL_CONTEXT_CLIENT_VERSION, &major);
        }
        ts->is_desktop_gl = (api == EGL_OPENGL_API) ? 1 : 0;
        ts->has_read_fbo  = (ts->is_desktop_gl || major >= 3) && (g_glBindFramebuffer != NULL);
        ts->has_pbo       = (ts->is_desktop_gl || major >= 3) &&
                            g_glGenBuffers && g_glBindBuffer && g_glBufferData &&
                            g_glMapBufferRange && g_glUnmapBuffer;
        if (ts->is_desktop_gl) {
            /* GL_BGRA + GL_UNSIGNED_BYTE is Core since OpenGL 1.2 (zero GL_INVALID_ENUM on Core Profile) */
            ts->use_bgra = 1;
        } else {
            const char *exts = g_glGetString ? (const char *)g_glGetString(GL_EXTENSIONS) : NULL;
            ts->use_bgra = (exts && strstr(exts, "GL_EXT_read_format_bgra") != NULL) ? 1 : 0;
        }
    }

    EGLint surf_w = 0, surf_h = 0;
    if (!g_real_querySurf(edpy, surf, EGL_WIDTH, &surf_w) ||
        !g_real_querySurf(edpy, surf, EGL_HEIGHT, &surf_h) ||
        surf_w <= 0 || surf_h <= 0 || surf_w > 8192 || surf_h > 8192) {
        pthread_mutex_unlock(&g_mtx);
        return;
    }

    /* Compute clamped dirty rect in OpenGL bottom-left coordinates */
    int rx = 0, ry_gl = 0, rw = surf_w, rh = surf_h;
    if (rects && n_rects > 0) {
        int x0 = surf_w, y0 = surf_h, x1 = 0, y1 = 0;
        for (EGLint i = 0; i < n_rects; i++) {
            int bx0 = rects[i * 4 + 0];
            int by0 = rects[i * 4 + 1];
            int bx1 = bx0 + rects[i * 4 + 2];
            int by1 = by0 + rects[i * 4 + 3];
            if (bx0 < 0) bx0 = 0;
            if (by0 < 0) by0 = 0;
            if (bx1 > surf_w) bx1 = surf_w;
            if (by1 > surf_h) by1 = surf_h;
            if (bx1 > bx0 && by1 > by0) {
                if (bx0 < x0) x0 = bx0;
                if (by0 < y0) y0 = by0;
                if (bx1 > x1) x1 = bx1;
                if (by1 > y1) y1 = by1;
            }
        }
        if (x1 <= x0 || y1 <= y0) {
            /* Empty damage region (e.g. Qt6 QRegion(null)): skip work cleanly */
            pthread_mutex_unlock(&g_mtx);
            return;
        }
        rx = x0; ry_gl = y0; rw = x1 - x0; rh = y1 - y0;
    }

    if (!ensure_x11_surface_buffers_locked(ts, surf_w, surf_h)) {
        pthread_mutex_unlock(&g_mtx);
        return;
    }

    /* If X11 window geometry disagrees with EGL surface (mid-resize/layout), force a full-frame
     * readback so partial damage rects from a different height can never land at the wrong Y. */
    if ((rects && n_rects > 0) && (surf_w != ts->win_w || surf_h != ts->win_h)) {
        rx = 0; ry_gl = 0; rw = surf_w; rh = surf_h;
    }

    /* Clamp damage rect to live X11 window geometry to prevent resize BadMatch */
    int ry_x11 = surf_h - (ry_gl + rh);
    if (ry_x11 < 0) { rh += ry_x11; ry_x11 = 0; }
    if (rx >= ts->win_w || ry_x11 >= ts->win_h) {
        pthread_mutex_unlock(&g_mtx);
        return;
    }
    if (rx + rw > ts->win_w) rw = ts->win_w - rx;
    if (ry_x11 + rh > ts->win_h) {
        int trim = (ry_x11 + rh) - ts->win_h;
        rh -= trim;
        ry_gl += trim;
    }
    if (rw <= 0 || rh <= 0) {
        pthread_mutex_unlock(&g_mtx);
        return;
    }

    /* Select destination buffer (triple-buffered XShm[3] with non-blocking completion tracking) */
    uint8_t *dst_base = NULL;
    int dst_stride = 0;
    int use_shm = (!ts->shm_disabled && ts->shm[0].ready);
    int cur_slot = ts->shm_idx;
    if (use_shm) {
        if (g_shm_ev_base >= 0) {
            drain_shm_completions_locked();
            if (ts->shm[cur_slot].in_flight) {
                /* All 3 slots still busy (or X error dropped an event): single bounded sync */
                xerr_trap_begin_locked();
                p_XSync(g_xdpy, False);
                xerr_trap_end_locked(0);
                drain_shm_completions_locked();
                for (int s = 0; s < SHM_SLOTS; s++) ts->shm[s].in_flight = 0;
            }
        } else if (ts->frame_seq >= (uint64_t)SHM_SLOTS) {
            xerr_trap_begin_locked();
            p_XSync(g_xdpy, False);
            xerr_trap_end_locked(0);
        }
        dst_base   = (uint8_t *)ts->shm[cur_slot].info.shmaddr;
        dst_stride = ts->shm[cur_slot].img->bytes_per_line;
    } else if (ts->xput_img && ts->xput_buf) {
        dst_base   = ts->xput_buf;
        dst_stride = ts->xput_img->bytes_per_line;
    } else {
        pthread_mutex_unlock(&g_mtx);
        return;
    }

    /* Save ALL GL readback & pixel-store state so Qt6/QRhi state cache stays pristine.
     * Note: GL_READ_BUFFER is per-FBO state; bind default FBO 0 BEFORE reading/setting it
     * so we never invoke glReadBuffer(GL_COLOR_ATTACHMENT0) on default FBO 0. */
    GLint prev_read_fbo = 0, prev_fbo0_read_buf = GL_BACK, prev_pbo = 0;
    GLint prev_pack_align = 4, prev_pack_rowlen = 0, prev_pack_skip_rows = 0, prev_pack_skip_pix = 0;
    int changed_fbo0_read_buf = 0;

    if (ts->has_read_fbo) {
        g_glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &prev_read_fbo);
        if (prev_read_fbo != 0) g_glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
        if (g_glReadBuffer) {
            g_glGetIntegerv(GL_READ_BUFFER, &prev_fbo0_read_buf);
            EGLint rb = EGL_BACK_BUFFER;
            g_real_querySurf(edpy, surf, EGL_RENDER_BUFFER, &rb);
            GLenum target_buf = (ts->is_desktop_gl && rb == EGL_SINGLE_BUFFER) ? GL_FRONT : GL_BACK;
            if ((GLenum)prev_fbo0_read_buf != target_buf) {
                g_glReadBuffer(target_buf);
                changed_fbo0_read_buf = 1;
            }
        }
    } else if (g_glBindFramebuffer) {
        g_glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prev_read_fbo);
        if (prev_read_fbo != 0) g_glBindFramebuffer(GL_FRAMEBUFFER, 0);
    }

    g_glGetIntegerv(GL_PACK_ALIGNMENT, &prev_pack_align);
    if (ts->has_pbo) {
        g_glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &prev_pbo);
        g_glGetIntegerv(GL_PACK_ROW_LENGTH, &prev_pack_rowlen);
        g_glGetIntegerv(GL_PACK_SKIP_ROWS, &prev_pack_skip_rows);
        g_glGetIntegerv(GL_PACK_SKIP_PIXELS, &prev_pack_skip_pix);
    }

    if (prev_pack_align != 4) g_glPixelStorei(GL_PACK_ALIGNMENT, 4);
    if (ts->has_pbo) {
        if (prev_pack_rowlen != 0)    g_glPixelStorei(GL_PACK_ROW_LENGTH, 0);
        if (prev_pack_skip_rows != 0) g_glPixelStorei(GL_PACK_SKIP_ROWS, 0);
        if (prev_pack_skip_pix != 0)  g_glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
    }

    GLenum read_fmt = ts->use_bgra ? GL_BGRA : GL_RGBA;
    int rb_swap = ts->use_bgra ? 0 : 1;
    size_t tight_bytes = (size_t)rw * (size_t)rh * 4u;
    int copied = 0;
    int pbo_handled = 0;
    int out_rx = rx, out_ry_x11 = ry_x11, out_rw = rw, out_rh = rh;

    uint64_t now_ns = monotonic_ns();
    uint64_t dt_ns = (ts->last_swap_ns > 0ull && now_ns >= ts->last_swap_ns)
                         ? (now_ns - ts->last_swap_ns)
                         : 1000000000ull;
    ts->last_swap_ns = now_ns;

    /* Context-keyed adaptive PBO ring (bypassed cleanly if Glovebox sets ENTROPIC_EGL_SYNC_READBACK=1) */
    const char *force_sync = getenv("ENTROPIC_EGL_SYNC_READBACK");
    const char *async_env  = getenv("ENTROPIC_EGL_ASYNC_PBO");
    int allow_pbo   = !(force_sync && force_sync[0] == '1');
    int allow_async = !(async_env && async_env[0] == '0');
    int stream_mode = (allow_async && ts->frame_seq >= 4ull && dt_ns <= 75000000ull &&
                       surf_w == ts->win_w && surf_h == ts->win_h &&
                       (int64_t)rw * (int64_t)rh >= ((int64_t)surf_w * (int64_t)surf_h) / 16 &&
                       g_glFlush != NULL && g_glFenceSync != NULL &&
                       g_glClientWaitSync != NULL && g_glDeleteSync != NULL);

    if (allow_pbo && ts->has_pbo) {
        CtxPboSlot *ps = NULL;
        for (int i = 0; i < PBO_CTX_SLOTS; i++) {
            if (ts->pbo_cache[i].ctx == cur_ctx) {
                ps = &ts->pbo_cache[i];
                break;
            }
        }
        if (!ps) {
            for (int i = 0; i < PBO_CTX_SLOTS; i++) {
                if (ts->pbo_cache[i].ctx == EGL_NO_CONTEXT) {
                    ps = &ts->pbo_cache[i];
                    memset(ps, 0, sizeof(*ps));
                    ps->ctx = cur_ctx;
                    break;
                }
            }
        }
        if (ps) {
            size_t full_bytes = (size_t)surf_w * (size_t)surf_h * 4u;
            int w_i = ps->write_idx % PBO_RING;
            if (ps->id[w_i] == 0) {
                g_glGenBuffers(1, &ps->id[w_i]);
                ps->bytes[w_i] = 0;
            }
            if (ps->id[w_i] != 0) {
                if (stream_mode) {
                    /* 1. Drain oldest ready frame first with zero-stall non-blocking fence poll */
                    for (int step = 1; step < PBO_RING; step++) {
                        int cand = (w_i + step) % PBO_RING;
                        if (!ps->pending[cand] || ps->id[cand] == 0) continue;
                        if (ps->surf_w[cand] != surf_w || ps->surf_h[cand] != surf_h) {
                            if (ps->fence[cand]) {
                                g_glDeleteSync(ps->fence[cand]);
                                ps->fence[cand] = NULL;
                            }
                            ps->pending[cand] = 0;
                            continue;
                        }
                        int ready = 1;
                        if (ps->fence[cand]) {
                            GLenum wr = g_glClientWaitSync(ps->fence[cand], 0, 0ull);
                            if (wr == GL_ALREADY_SIGNALED || wr == GL_CONDITION_SATISFIED) {
                                g_glDeleteSync(ps->fence[cand]);
                                ps->fence[cand] = NULL;
                                ready = 1;
                            } else if (wr == GL_TIMEOUT_EXPIRED) {
                                ready = 0;
                            } else {
                                g_glDeleteSync(ps->fence[cand]);
                                ps->fence[cand] = NULL;
                                ps->pending[cand] = 0;
                                ready = 0;
                            }
                        }
                        if (!ready) continue;
                        ps->pending[cand] = 0;
                        size_t r_tight = (size_t)ps->rw[cand] * (size_t)ps->rh[cand] * 4u;
                        if (ps->bytes[cand] >= r_tight && r_tight > 0u) {
                            g_glBindBuffer(GL_PIXEL_PACK_BUFFER, ps->id[cand]);
                            const uint8_t *mapped = (const uint8_t *)g_glMapBufferRange(
                                GL_PIXEL_PACK_BUFFER, 0, (GLsizeiptr)r_tight, GL_MAP_READ_BIT);
                            if (mapped) {
                                out_rx     = ps->rx[cand];
                                out_ry_x11 = ps->ry_x11[cand];
                                out_rw     = ps->rw[cand];
                                out_rh     = ps->rh[cand];
                                yflip_copy_rect(dst_base, dst_stride, mapped,
                                                out_rx, out_ry_x11, out_rw, out_rh, ps->rb_swap[cand]);
                                g_glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
                                copied = 1;
                                break;
                            }
                        }
                    }

                    /* 2. Reclaim w_i only if already finished (or within a short 8ms budget, never 250ms/glFinish) */
                    int can_issue = 1;
                    if (ps->pending[w_i] && ps->fence[w_i]) {
                        GLenum wr = g_glClientWaitSync(ps->fence[w_i], GL_SYNC_FLUSH_COMMANDS_BIT, 8000000ull);
                        if (wr == GL_ALREADY_SIGNALED || wr == GL_CONDITION_SATISFIED) {
                            g_glDeleteSync(ps->fence[w_i]);
                            ps->fence[w_i] = NULL;
                            if (!copied && ps->surf_w[w_i] == surf_w && ps->surf_h[w_i] == surf_h) {
                                size_t r_tight = (size_t)ps->rw[w_i] * (size_t)ps->rh[w_i] * 4u;
                                if (ps->bytes[w_i] >= r_tight && r_tight > 0u) {
                                    g_glBindBuffer(GL_PIXEL_PACK_BUFFER, ps->id[w_i]);
                                    const uint8_t *mapped = (const uint8_t *)g_glMapBufferRange(
                                        GL_PIXEL_PACK_BUFFER, 0, (GLsizeiptr)r_tight, GL_MAP_READ_BIT);
                                    if (mapped) {
                                        out_rx     = ps->rx[w_i];
                                        out_ry_x11 = ps->ry_x11[w_i];
                                        out_rw     = ps->rw[w_i];
                                        out_rh     = ps->rh[w_i];
                                        yflip_copy_rect(dst_base, dst_stride, mapped,
                                                        out_rx, out_ry_x11, out_rw, out_rh, ps->rb_swap[w_i]);
                                        g_glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
                                        copied = 1;
                                    }
                                }
                            }
                            ps->pending[w_i] = 0;
                        } else if (wr == GL_TIMEOUT_EXPIRED) {
                            /* GPU still draining 3 frames back; skip overwriting w_i to keep UI/app stall-free */
                            can_issue = 0;
                            pbo_handled = 1;
                        } else {
                            g_glDeleteSync(ps->fence[w_i]);
                            ps->fence[w_i] = NULL;
                            ps->pending[w_i] = 0;
                        }
                    }

                    /* 3. Issue frame N async readback into w_i without waiting on it */
                    if (can_issue) {
                        g_glBindBuffer(GL_PIXEL_PACK_BUFFER, ps->id[w_i]);
                        if (ps->bytes[w_i] != full_bytes) {
                            g_glBufferData(GL_PIXEL_PACK_BUFFER, (GLsizeiptr)full_bytes, NULL, GL_STREAM_READ);
                            ps->bytes[w_i] = full_bytes;
                        }
                        g_glReadPixels(rx, ry_gl, rw, rh, read_fmt, GL_UNSIGNED_BYTE, (void *)0);
                        ps->fence[w_i] = g_glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
                        if (ps->fence[w_i] != NULL) {
                            g_glFlush();
                            ps->pending[w_i] = 1;
                            ps->rx[w_i]      = rx;
                            ps->ry_x11[w_i]  = ry_x11;
                            ps->rw[w_i]      = rw;
                            ps->rh[w_i]      = rh;
                            ps->rb_swap[w_i] = rb_swap;
                            ps->surf_w[w_i]  = surf_w;
                            ps->surf_h[w_i]  = surf_h;
                            ps->write_idx    = (w_i + 1) % PBO_RING;
                            pbo_handled      = 1;
                        }
                    }
                } else {
                    /* Idle / single-frame UI / resize / first 4 frames: zero-latency synchronous readback */
                    for (int k = 0; k < PBO_RING; k++) {
                        if (ps->fence[k] && g_glDeleteSync) {
                            g_glDeleteSync(ps->fence[k]);
                        }
                        ps->fence[k] = NULL;
                        ps->pending[k] = 0;
                    }
                    g_glBindBuffer(GL_PIXEL_PACK_BUFFER, ps->id[w_i]);
                    if (ps->bytes[w_i] != full_bytes) {
                        g_glBufferData(GL_PIXEL_PACK_BUFFER, (GLsizeiptr)full_bytes, NULL, GL_STREAM_READ);
                        ps->bytes[w_i] = full_bytes;
                    }
                    g_glReadPixels(rx, ry_gl, rw, rh, read_fmt, GL_UNSIGNED_BYTE, (void *)0);
                    int fence_ready = 0;
                    if (g_glFenceSync && g_glClientWaitSync && g_glDeleteSync) {
                        GLsync fence = g_glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
                        if (fence) {
                            GLenum wr = g_glClientWaitSync(fence, GL_SYNC_FLUSH_COMMANDS_BIT, 250000000ull);
                            g_glDeleteSync(fence);
                            if (wr == GL_ALREADY_SIGNALED || wr == GL_CONDITION_SATISFIED) {
                                fence_ready = 1;
                            }
                        }
                    }
                    if (!fence_ready && g_glFinish) {
                        g_glFinish();
                        fence_ready = 1;
                    }
                    if (fence_ready) {
                        const uint8_t *mapped = (const uint8_t *)g_glMapBufferRange(
                            GL_PIXEL_PACK_BUFFER, 0, (GLsizeiptr)tight_bytes, GL_MAP_READ_BIT);
                        if (mapped) {
                            yflip_copy_rect(dst_base, dst_stride, mapped, rx, ry_x11, rw, rh, rb_swap);
                            g_glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
                            copied = 1;
                            pbo_handled = 1;
                        }
                    }
                }
            }
        }
    }

    if (!copied && !pbo_handled) {
        if (ts->has_pbo) g_glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        if (ts->scratch_bytes < tight_bytes) {
            uint8_t *nb = (uint8_t *)realloc(ts->scratch_buf, tight_bytes);
            if (nb) {
                ts->scratch_buf = nb;
                ts->scratch_bytes = tight_bytes;
            }
        }
        if (ts->scratch_buf && ts->scratch_bytes >= tight_bytes) {
            if (g_glFinish) g_glFinish();
            g_glReadPixels(rx, ry_gl, rw, rh, read_fmt, GL_UNSIGNED_BYTE, ts->scratch_buf);
            yflip_copy_rect(dst_base, dst_stride, ts->scratch_buf, rx, ry_x11, rw, rh, rb_swap);
            copied = 1;
        }
    }

    /* Restore ALL saved GL state unconditionally (default FBO 0 read buffer BEFORE rebinding app FBO) */
    if (ts->has_pbo) {
        g_glBindBuffer(GL_PIXEL_PACK_BUFFER, (GLuint)prev_pbo);
        if (prev_pack_rowlen != 0)    g_glPixelStorei(GL_PACK_ROW_LENGTH, prev_pack_rowlen);
        if (prev_pack_skip_rows != 0) g_glPixelStorei(GL_PACK_SKIP_ROWS, prev_pack_skip_rows);
        if (prev_pack_skip_pix != 0)  g_glPixelStorei(GL_PACK_SKIP_PIXELS, prev_pack_skip_pix);
    }
    if (prev_pack_align != 4) g_glPixelStorei(GL_PACK_ALIGNMENT, prev_pack_align);
    if (ts->has_read_fbo) {
        if (changed_fbo0_read_buf && g_glReadBuffer) {
            g_glReadBuffer((GLenum)prev_fbo0_read_buf);
        }
        if (prev_read_fbo != 0) g_glBindFramebuffer(GL_READ_FRAMEBUFFER, (GLuint)prev_read_fbo);
    } else if (g_glBindFramebuffer && prev_read_fbo != 0) {
        g_glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)prev_read_fbo);
    }

    /* Commit to Xvfb over isolated private Display*:
     *   - First 4 frames: XSync so render-probes and initial paint land synchronously.
     *   - Steady-state: XFlush + XShmCompletionEvent so Xvfb blits concurrently with next frame. */
    if (copied) {
        xerr_trap_begin_locked();
        if (use_shm) {
            Bool want_ev = (g_shm_ev_base >= 0) ? True : False;
            p_XShmPutImage(g_xdpy, ts->win, ts->gc, ts->shm[cur_slot].img,
                           out_rx, out_ry_x11, out_rx, out_ry_x11,
                           (unsigned int)out_rw, (unsigned int)out_rh, want_ev);
            if (want_ev) ts->shm[cur_slot].in_flight = 1;
            ts->shm_idx = (cur_slot + 1) % SHM_SLOTS;
        } else {
            long row_b = (long)dst_stride;
            int max_rows = (row_b > 0) ? (int)(g_max_req_bytes / row_b) : out_rh;
            if (max_rows < 1) max_rows = 1;
            for (int off = 0; off < out_rh; off += max_rows) {
                int chunk = out_rh - off;
                if (chunk > max_rows) chunk = max_rows;
                p_XPutImage(g_xdpy, ts->win, ts->gc, ts->xput_img,
                            out_rx, out_ry_x11 + off, out_rx, out_ry_x11 + off,
                            (unsigned int)out_rw, (unsigned int)chunk);
            }
        }
        int need_sync = (ts->frame_seq < 4ull) ? 1 : 0;
        if (!need_sync) p_XFlush(g_xdpy);
        if (xerr_trap_end_locked(need_sync)) {
            ts->need_attr_refresh = 1;
        }
        if (need_sync && use_shm) {
            drain_shm_completions_locked();
            ts->shm[cur_slot].in_flight = 0;
        }
        ts->frame_seq++;
    } else if (pbo_handled) {
        ts->frame_seq++;
    }

    pthread_mutex_unlock(&g_mtx);
}

/* ==================== EGL HOOK WRAPPERS ==================== */
static void register_window_surface(EGLDisplay edpy, EGLSurface surf, Window win) {
    if (surf == EGL_NO_SURFACE || win == 0) return;
    pthread_mutex_lock(&g_mtx);
    TrackedDisplay *td = find_display_locked(edpy);
    if (!td || !td->is_x11) {
        pthread_mutex_unlock(&g_mtx);
        return;
    }
    TrackedSurface *slot = find_surface_locked(edpy, surf);
    if (!slot) {
        for (int i = 0; i < MAX_SURFACES; i++) {
            if (!g_surfaces[i].in_use) { slot = &g_surfaces[i]; break; }
        }
    }
    if (slot) {
        if (slot->in_use) {
            EGLContext cur_ctx = g_real_getCurCtx ? g_real_getCurCtx() : EGL_NO_CONTEXT;
            destroy_surface_entry_locked(slot, cur_ctx);
        }
        memset(slot, 0, sizeof(*slot));
        slot->in_use = 1;
        slot->edpy   = edpy;
        slot->surf   = surf;
        slot->win    = win;
        for (int i = 0; i < SHM_SLOTS; i++) slot->shm[i].info.shmid = -1;
    }
    pthread_mutex_unlock(&g_mtx);
}

static EGLDisplay wrap_getPlatformDisplay(EGLenum platform, void *nativeDisplay,
                                          const EGLAttrib *attrib_list) {
    if (!g_mesa_getPlatformDisplay) return EGL_NO_DISPLAY;
    EGLDisplay edpy = g_mesa_getPlatformDisplay(platform, nativeDisplay, attrib_list);
    if (edpy != EGL_NO_DISPLAY) {
        int is_x11 = 0;
        if (platform == EGL_PLATFORM_X11_KHR || platform == EGL_PLATFORM_XCB_EXT) {
            is_x11 = 1;
        } else if (platform == EGL_NONE) {
            const char *d = getenv("DISPLAY");
            const char *w = getenv("WAYLAND_DISPLAY");
            if (d && d[0] && (!w || !w[0])) is_x11 = 1;
        }
        pthread_mutex_lock(&g_mtx);
        TrackedDisplay *slot = find_display_locked(edpy);
        if (!slot) {
            for (int i = 0; i < MAX_DISPLAYS; i++) {
                if (!g_displays[i].in_use) { slot = &g_displays[i]; break; }
            }
        }
        if (slot) {
            slot->in_use = 1;
            slot->edpy   = edpy;
            slot->is_x11 = is_x11;
        }
        pthread_mutex_unlock(&g_mtx);
    }
    return edpy;
}

static EGLSurface wrap_eglCreateWindowSurface(EGLDisplay dpy, EGLConfig cfg,
                                              uintptr_t native_window, const EGLint *attribs) {
    if (!g_real_createWinSurf) return EGL_NO_SURFACE;
    EGLSurface surf = g_real_createWinSurf(dpy, cfg, native_window, attribs);
    register_window_surface(dpy, surf, (Window)native_window);
    return surf;
}

static EGLSurface wrap_eglCreatePlatformWindowSurface(EGLDisplay dpy, EGLConfig cfg,
                                                      void *native_window, const EGLAttrib *attribs) {
    if (!g_real_createPlatWinSurf) return EGL_NO_SURFACE;
    EGLSurface surf = g_real_createPlatWinSurf(dpy, cfg, native_window, attribs);
    Window win = native_window ? (Window)(*(const uint32_t *)native_window) : 0;
    register_window_surface(dpy, surf, win);
    return surf;
}

static EGLSurface wrap_eglCreatePlatformWindowSurfaceEXT(EGLDisplay dpy, EGLConfig cfg,
                                                         void *native_window, const EGLint *attribs) {
    if (!g_real_createPlatWinSurfEXT) return EGL_NO_SURFACE;
    EGLSurface surf = g_real_createPlatWinSurfEXT(dpy, cfg, native_window, attribs);
    Window win = native_window ? (Window)(*(const uint32_t *)native_window) : 0;
    register_window_surface(dpy, surf, win);
    return surf;
}

static EGLBoolean wrap_eglDestroySurface(EGLDisplay dpy, EGLSurface surf) {
    EGLContext cur_ctx = g_real_getCurCtx ? g_real_getCurCtx() : EGL_NO_CONTEXT;
    pthread_mutex_lock(&g_mtx);
    TrackedSurface *ts = find_surface_locked(dpy, surf);
    if (ts) destroy_surface_entry_locked(ts, cur_ctx);
    pthread_mutex_unlock(&g_mtx);
    return g_real_destroySurf ? g_real_destroySurf(dpy, surf) : EGL_FALSE;
}

static EGLBoolean wrap_eglDestroyContext(EGLDisplay dpy, EGLContext ctx) {
    EGLContext cur_ctx = g_real_getCurCtx ? g_real_getCurCtx() : EGL_NO_CONTEXT;
    pthread_mutex_lock(&g_mtx);
    for (int i = 0; i < MAX_SURFACES; i++) {
        if (!g_surfaces[i].in_use) continue;
        for (int j = 0; j < PBO_CTX_SLOTS; j++) {
            if (g_surfaces[i].pbo_cache[j].ctx == ctx) {
                clear_pbo_slot_locked(&g_surfaces[i].pbo_cache[j], cur_ctx == ctx);
            }
        }
    }
    pthread_mutex_unlock(&g_mtx);
    return g_real_destroyCtx ? g_real_destroyCtx(dpy, ctx) : EGL_FALSE;
}

static EGLBoolean wrap_eglTerminate(EGLDisplay dpy) {
    EGLContext cur_ctx = g_real_getCurCtx ? g_real_getCurCtx() : EGL_NO_CONTEXT;
    pthread_mutex_lock(&g_mtx);
    for (int i = 0; i < MAX_SURFACES; i++) {
        if (g_surfaces[i].in_use && g_surfaces[i].edpy == dpy) {
            destroy_surface_entry_locked(&g_surfaces[i], cur_ctx);
        }
    }
    TrackedDisplay *td = find_display_locked(dpy);
    if (td) memset(td, 0, sizeof(*td));
    pthread_mutex_unlock(&g_mtx);
    return g_real_terminate ? g_real_terminate(dpy) : EGL_FALSE;
}

static EGLBoolean wrap_eglSwapBuffers(EGLDisplay dpy, EGLSurface surf) {
    present_surface_before_swap(dpy, surf, NULL, 0);
    return g_real_swapBuffers ? g_real_swapBuffers(dpy, surf) : EGL_FALSE;
}

static EGLBoolean wrap_eglSwapBuffersWithDamageKHR(EGLDisplay dpy, EGLSurface surf,
                                                   const EGLint *rects, EGLint n_rects) {
    present_surface_before_swap(dpy, surf, rects, n_rects);
    return g_real_swapDamageKHR ? g_real_swapDamageKHR(dpy, surf, rects, n_rects) : EGL_FALSE;
}

static EGLBoolean wrap_eglSwapBuffersWithDamageEXT(EGLDisplay dpy, EGLSurface surf,
                                                   const EGLint *rects, EGLint n_rects) {
    present_surface_before_swap(dpy, surf, rects, n_rects);
    return g_real_swapDamageEXT ? g_real_swapDamageEXT(dpy, surf, rects, n_rects) : EGL_FALSE;
}

static void *wrap_getProcAddress(const char *procName) {
    if (!g_mesa_getProcAddress || !procName) return NULL;
    void *real = g_mesa_getProcAddress(procName);
    if (!real) return NULL;

    if (strcmp(procName, "eglCreateWindowSurface") == 0) {
        g_real_createWinSurf = (PFN_eglCreateWindowSurface)real;
        return (void *)wrap_eglCreateWindowSurface;
    }
    if (strcmp(procName, "eglCreatePlatformWindowSurface") == 0) {
        g_real_createPlatWinSurf = (PFN_eglCreatePlatformWindowSurface)real;
        return (void *)wrap_eglCreatePlatformWindowSurface;
    }
    if (strcmp(procName, "eglCreatePlatformWindowSurfaceEXT") == 0) {
        g_real_createPlatWinSurfEXT = (PFN_eglCreatePlatformWindowSurfaceEXT)real;
        return (void *)wrap_eglCreatePlatformWindowSurfaceEXT;
    }
    if (strcmp(procName, "eglDestroySurface") == 0) {
        g_real_destroySurf = (PFN_eglDestroySurface)real;
        return (void *)wrap_eglDestroySurface;
    }
    if (strcmp(procName, "eglDestroyContext") == 0) {
        g_real_destroyCtx = (PFN_eglDestroyContext)real;
        return (void *)wrap_eglDestroyContext;
    }
    if (strcmp(procName, "eglTerminate") == 0) {
        g_real_terminate = (PFN_eglTerminate)real;
        return (void *)wrap_eglTerminate;
    }
    if (strcmp(procName, "eglSwapBuffers") == 0) {
        g_real_swapBuffers = (PFN_eglSwapBuffers)real;
        return (void *)wrap_eglSwapBuffers;
    }
    if (strcmp(procName, "eglSwapBuffersWithDamageKHR") == 0) {
        g_real_swapDamageKHR = (PFN_eglSwapBuffersWithDamage)real;
        return (void *)wrap_eglSwapBuffersWithDamageKHR;
    }
    if (strcmp(procName, "eglSwapBuffersWithDamageEXT") == 0) {
        g_real_swapDamageEXT = (PFN_eglSwapBuffersWithDamage)real;
        return (void *)wrap_eglSwapBuffersWithDamageEXT;
    }
    return real;
}

/* ==================== GLVND VENDOR ENTRYPOINT ==================== */
static void *open_real_mesa_egl(void) {
    if (g_mesa_handle) return g_mesa_handle;
    static const char *const candidates[] = {
        "libEGL_mesa.so.0",
        "/opt/entropic/gpu/usr/lib/aarch64-linux-gnu/libEGL_mesa.so.0",
        "/usr/lib/aarch64-linux-gnu/libEGL_mesa.so.0",
        "/usr/lib/libEGL_mesa.so.0",
        NULL
    };
    for (int i = 0; candidates[i]; i++) {
        void *h = dlopen(candidates[i], RTLD_LAZY | RTLD_LOCAL);
        if (h) {
            g_mesa_handle = h;
            return h;
        }
    }
    return NULL;
}

static const __EGLapiExports *g_real_libegl_exports = NULL;
static __EGLvendorInfo       *g_real_libegl_vendor  = NULL;
static int                    g_mesa_initialized    = 0;
static __EGLapiImports        g_cached_imports;
static __EGLvendorInfo *const g_stub_vendor_tag     = (__EGLvendorInfo *)(uintptr_t)0x454E5452u;

static void proxy_threadInit(void) {
    if (g_real_libegl_exports && g_real_libegl_exports->threadInit) g_real_libegl_exports->threadInit();
}
static EGLenum proxy_getCurrentApi(void) {
    if (g_real_libegl_exports && g_real_libegl_exports->getCurrentApi) return g_real_libegl_exports->getCurrentApi();
    return EGL_OPENGL_API;
}
static __EGLvendorInfo *proxy_getCurrentVendor(void) {
    if (g_real_libegl_exports && g_real_libegl_exports->getCurrentVendor) return g_real_libegl_exports->getCurrentVendor();
    return g_real_libegl_vendor ? g_real_libegl_vendor : g_stub_vendor_tag;
}
static EGLContext proxy_getCurrentContext(void) {
    if (g_real_libegl_exports && g_real_libegl_exports->getCurrentContext) return g_real_libegl_exports->getCurrentContext();
    return EGL_NO_CONTEXT;
}
static EGLDisplay proxy_getCurrentDisplay(void) {
    if (g_real_libegl_exports && g_real_libegl_exports->getCurrentDisplay) return g_real_libegl_exports->getCurrentDisplay();
    return EGL_NO_DISPLAY;
}
static EGLSurface proxy_getCurrentSurface(EGLint readdraw) {
    if (g_real_libegl_exports && g_real_libegl_exports->getCurrentSurface) return g_real_libegl_exports->getCurrentSurface(readdraw);
    return EGL_NO_SURFACE;
}
static void *proxy_fetchDispatchEntry(__EGLvendorInfo *vendor, int index) {
    if (g_real_libegl_exports && g_real_libegl_exports->fetchDispatchEntry) {
        return g_real_libegl_exports->fetchDispatchEntry(g_real_libegl_vendor ? g_real_libegl_vendor : vendor, index);
    }
    return NULL;
}
static void proxy_setEGLError(EGLint error) {
    if (g_real_libegl_exports && g_real_libegl_exports->setEGLError) g_real_libegl_exports->setEGLError(error);
}
static void proxy_setLastVendor(__EGLvendorInfo *vendor) {
    if (g_real_libegl_exports && g_real_libegl_exports->setLastVendor) {
        g_real_libegl_exports->setLastVendor(g_real_libegl_vendor ? g_real_libegl_vendor : vendor);
    }
}
static __EGLvendorInfo *proxy_getVendorFromDisplay(EGLDisplay dpy) {
    if (g_real_libegl_exports && g_real_libegl_exports->getVendorFromDisplay) {
        return g_real_libegl_exports->getVendorFromDisplay(dpy);
    }
    return g_real_libegl_vendor ? g_real_libegl_vendor : g_stub_vendor_tag;
}
static __EGLvendorInfo *proxy_getVendorFromDevice(void *dev) {
    if (g_real_libegl_exports && g_real_libegl_exports->getVendorFromDevice) {
        return g_real_libegl_exports->getVendorFromDevice(dev);
    }
    return g_real_libegl_vendor ? g_real_libegl_vendor : g_stub_vendor_tag;
}
static EGLBoolean proxy_setVendorForDevice(void *dev, __EGLvendorInfo *vendor) {
    if (g_real_libegl_exports && g_real_libegl_exports->setVendorForDevice) {
        return g_real_libegl_exports->setVendorForDevice(dev, g_real_libegl_vendor ? g_real_libegl_vendor : vendor);
    }
    return EGL_TRUE;
}

static const __EGLapiExports g_proxy_egl_exports = {
    proxy_threadInit,
    proxy_getCurrentApi,
    proxy_getCurrentVendor,
    proxy_getCurrentContext,
    proxy_getCurrentDisplay,
    proxy_getCurrentSurface,
    proxy_fetchDispatchEntry,
    proxy_setEGLError,
    proxy_setLastVendor,
    proxy_getVendorFromDisplay,
    proxy_getVendorFromDevice,
    proxy_setVendorForDevice
};

static EGLBoolean init_mesa_egl_locked(uint32_t version, __EGLvendorInfo *vendor) {
    if (g_mesa_initialized) return EGL_TRUE;

    void *h = open_real_mesa_egl();
    if (!h) return EGL_FALSE;

    PFN_egl_Main real_main = (PFN_egl_Main)dlsym(h, "__egl_Main");
    if (!real_main) return EGL_FALSE;

    memset(&g_cached_imports, 0, sizeof(g_cached_imports));
    if (!real_main(version, &g_proxy_egl_exports, vendor, &g_cached_imports)) {
        return EGL_FALSE;
    }

    if (env_force_mode() != 0) {
        g_mesa_getPlatformDisplay = g_cached_imports.getPlatformDisplay;
        g_mesa_getProcAddress     = g_cached_imports.getProcAddress;

        if (g_mesa_getProcAddress) {
            g_real_querySurf  = (PFN_eglQuerySurface)g_mesa_getProcAddress("eglQuerySurface");
            g_real_queryCtx   = (PFN_eglQueryContext)g_mesa_getProcAddress("eglQueryContext");
            g_real_getCurSurf = (PFN_eglGetCurrentSurface)g_mesa_getProcAddress("eglGetCurrentSurface");
            g_real_getCurCtx  = (PFN_eglGetCurrentContext)g_mesa_getProcAddress("eglGetCurrentContext");
        }

        g_cached_imports.getPlatformDisplay = wrap_getPlatformDisplay;
        g_cached_imports.getProcAddress     = wrap_getProcAddress;
    }

    g_mesa_initialized = 1;
    return EGL_TRUE;
}

__attribute__((visibility("default")))
EGLBoolean __egl_Main(uint32_t version, const __EGLapiExports *exports,
                      __EGLvendorInfo *vendor, __EGLapiImports *imports) {
    pthread_once(&g_atfork_once, register_atfork_once);
    pthread_mutex_lock(&g_mtx);

    g_real_libegl_exports = exports;
    g_real_libegl_vendor  = vendor;

    if (!init_mesa_egl_locked(version, vendor)) {
        pthread_mutex_unlock(&g_mtx);
        return EGL_FALSE;
    }

    *imports = g_cached_imports;
    pthread_mutex_unlock(&g_mtx);
    return EGL_TRUE;
}

/* Direct vendor acquisition for libGLX_entropic.so.0 (bypasses libEGL.so.1 to prevent libGLdispatch TLS collision) */
__attribute__((visibility("default")))
int entropic_egl_bridge_acquire(__EGLapiImports *out_imports) {
    if (!out_imports) return 0;
    pthread_once(&g_atfork_once, register_atfork_once);
    pthread_mutex_lock(&g_mtx);

    /* EGL vendor ABI v0.1 (0x00000001u) is accepted by all Mesa 19..27 libEGL_mesa builds */
    if (!init_mesa_egl_locked(0x00000001u, g_real_libegl_vendor ? g_real_libegl_vendor : g_stub_vendor_tag)) {
        pthread_mutex_unlock(&g_mtx);
        return 0;
    }

    *out_imports = g_cached_imports;
    pthread_mutex_unlock(&g_mtx);
    return 1;
}
