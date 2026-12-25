#define _GNU_SOURCE
#include <dlfcn.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <X11/Xlib.h>
#include <X11/Xutil.h>

/*
 * EntropicLinux libglvnd GLX-to-EGL Hardware Bridge (libGLX_entropic.so.0)
 * -------------------------------------------------------------------------------
 * Makes EVERY Linux X11 3D application (Blender GHOST/X11, FreeCAD/Coin3D, Godot,
 * GLFW, GLUT, SDL2, GTK3 GtkGLArea, Wine/OpenGL, glxinfo, glxgears) run natively
 * on hardware Turnip+Zink / PanVK+Zink / Freedreno OpenGL 4.6 Core & Compatibility
 * over DRI3=0 Xvfb — with ZERO LD_PRELOAD, ZERO /usr/lib contamination, and ZERO
 * per-app or per-distro configuration.
 *
 * Architecture:
 *   App -> libGL.so.1 / libGLX.so.0 (libglvnd)
 *       -> __GLX_VENDOR_LIBRARY_NAME=entropic -> /usr/local/lib/libGLX_entropic.so.0
 *       -> entropic_egl_bridge_acquire() -> /usr/local/lib/libEGL_entropic.so
 *          (bypasses libEGL.so.1 so libGLX owns libGLdispatch TLS exclusively!)
 *       -> Mesa libEGL_mesa.so.0 (EGL_OPENGL_API -> Turnip+Zink OpenGL 4.6)
 *       -> libEGL_entropic.so async PBO + NEON + XShm[3] -> Xvfb -> HWC
 *
 * Build (zero GL/GLX -dev headers needed):
 *   gcc -O2 -shared -fPIC -Wall -Wextra entropic-glx-bridge.c \
 *       -o /usr/local/lib/libGLX_entropic.so.0 -ldl -lpthread
 */

/* ==================== FROZEN KHRONOS EGL / GLX / GLVND ABI ==================== */
typedef unsigned char  GLboolean;
typedef unsigned char  GLubyte;
typedef unsigned int   GLenum;
typedef int            GLint;
typedef unsigned int   GLuint;
typedef void          (*__GLXextFuncPtr)(void);
typedef XID            GLXDrawable;
typedef XID            GLXPixmap;
typedef XID            GLXWindow;
typedef XID            GLXPbuffer;
typedef XID            GLXContextID;
typedef struct __GLXcontextRec  *GLXContext;
typedef struct __GLXFBConfigRec *GLXFBConfig;

typedef void *EGLDisplay;
typedef void *EGLConfig;
typedef void *EGLSurface;
typedef void *EGLContext;
typedef unsigned int EGLBoolean;
typedef unsigned int EGLenum;
typedef int32_t      EGLint;
typedef intptr_t     EGLAttrib;

#define EGL_FALSE                             0u
#define EGL_TRUE                              1u
#define EGL_NO_DISPLAY                        ((EGLDisplay)0)
#define EGL_NO_SURFACE                        ((EGLSurface)0)
#define EGL_NO_CONTEXT                        ((EGLContext)0)
#define EGL_NONE                              0x3038
#define EGL_BUFFER_SIZE                       0x3020
#define EGL_ALPHA_SIZE                        0x3021
#define EGL_BLUE_SIZE                         0x3022
#define EGL_GREEN_SIZE                        0x3023
#define EGL_RED_SIZE                          0x3024
#define EGL_DEPTH_SIZE                        0x3025
#define EGL_STENCIL_SIZE                      0x3026
#define EGL_CONFIG_CAVEAT                     0x3027
#define EGL_CONFIG_ID                         0x3028
#define EGL_LEVEL                             0x3029
#define EGL_MAX_PBUFFER_HEIGHT                0x302A
#define EGL_MAX_PBUFFER_PIXELS                0x302B
#define EGL_MAX_PBUFFER_WIDTH                 0x302C
#define EGL_NATIVE_RENDERABLE                 0x302D
#define EGL_NATIVE_VISUAL_ID                  0x302E
#define EGL_NATIVE_VISUAL_TYPE                0x302F
#define EGL_SAMPLES                           0x3031
#define EGL_SAMPLE_BUFFERS                    0x3032
#define EGL_SURFACE_TYPE                      0x3033
#define EGL_TRANSPARENT_TYPE                  0x3034
#define EGL_RENDERABLE_TYPE                   0x3040
#define EGL_PBUFFER_BIT                       0x0001
#define EGL_PIXMAP_BIT                        0x0002
#define EGL_WINDOW_BIT                        0x0004
#define EGL_OPENGL_BIT                        0x0008
#define EGL_WIDTH                             0x3057
#define EGL_HEIGHT                            0x3056
#define EGL_LARGEST_PBUFFER                   0x3058
#define EGL_CONTEXT_MAJOR_VERSION             0x3098
#define EGL_CONTEXT_MINOR_VERSION             0x30FB
#define EGL_CONTEXT_OPENGL_PROFILE_MASK       0x30FD
#define EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT   0x00000001
#define EGL_CONTEXT_OPENGL_COMPATIBILITY_PROFILE_BIT 0x00000002
#define EGL_CONTEXT_OPENGL_DEBUG              0x31B0
#define EGL_CONTEXT_OPENGL_FORWARD_COMPATIBLE 0x31B1
#define EGL_CONTEXT_OPENGL_ROBUST_ACCESS      0x31B2
#define EGL_CONTEXT_OPENGL_RESET_NOTIFICATION_STRATEGY 0x31BD
#define EGL_NO_RESET_NOTIFICATION             0x31BE
#define EGL_LOSE_CONTEXT_ON_RESET             0x31BF
#define EGL_OPENGL_ES_API                     0x30A0u
#define EGL_OPENGL_API                        0x30A2u
#define EGL_PLATFORM_X11_KHR                  0x31D5u
#define EGL_SLOW_CONFIG                       0x3050

/* GLX constants (Khronos GL/glx.h & GL/glxext.h) */
#define GLX_USE_GL                            1
#define GLX_BUFFER_SIZE                       2
#define GLX_LEVEL                             3
#define GLX_RGBA                              4
#define GLX_DOUBLEBUFFER                      5
#define GLX_STEREO                            6
#define GLX_AUX_BUFFERS                       7
#define GLX_RED_SIZE                          8
#define GLX_GREEN_SIZE                        9
#define GLX_BLUE_SIZE                         10
#define GLX_ALPHA_SIZE                        11
#define GLX_DEPTH_SIZE                        12
#define GLX_STENCIL_SIZE                      13
#define GLX_ACCUM_RED_SIZE                    14
#define GLX_ACCUM_GREEN_SIZE                  15
#define GLX_ACCUM_BLUE_SIZE                   16
#define GLX_ACCUM_ALPHA_SIZE                  17

#define GLX_VENDOR                            1
#define GLX_VERSION                           2
#define GLX_EXTENSIONS                        3

#define GLX_BAD_SCREEN                        1
#define GLX_BAD_ATTRIBUTE                     2
#define GLX_NO_EXTENSION                      3
#define GLX_BAD_VISUAL                        4
#define GLX_BAD_CONTEXT                       5
#define GLX_BAD_VALUE                         6
#define GLX_BAD_ENUM                          7

#define GLX_WINDOW_BIT                        0x00000001
#define GLX_PIXMAP_BIT                        0x00000002
#define GLX_PBUFFER_BIT                       0x00000004
#define GLX_RGBA_BIT                          0x00000001
#define GLX_COLOR_INDEX_BIT                   0x00000002

#define GLX_CONFIG_CAVEAT                     0x20
#define GLX_X_VISUAL_TYPE                     0x22
#define GLX_TRANSPARENT_TYPE                  0x23
#define GLX_TRANSPARENT_INDEX_VALUE           0x24
#define GLX_TRANSPARENT_RED_VALUE             0x25
#define GLX_TRANSPARENT_GREEN_VALUE           0x26
#define GLX_TRANSPARENT_BLUE_VALUE            0x27
#define GLX_TRANSPARENT_ALPHA_VALUE           0x28
#define GLX_NONE                              0x8000
#define GLX_SLOW_CONFIG                       0x8001
#define GLX_TRUE_COLOR                        0x8002
#define GLX_DIRECT_COLOR                      0x8003
#define GLX_FBCONFIG_ID                       0x8013
#define GLX_VISUAL_ID                         0x800B
#define GLX_SCREEN                            0x800C
#define GLX_DRAWABLE_TYPE                     0x8010
#define GLX_RENDER_TYPE                       0x8011
#define GLX_X_RENDERABLE                      0x8012
#define GLX_RGBA_TYPE                         0x8014
#define GLX_MAX_PBUFFER_WIDTH                 0x8016
#define GLX_MAX_PBUFFER_HEIGHT                0x8017
#define GLX_MAX_PBUFFER_PIXELS                0x8018
#define GLX_PRESERVED_CONTENTS                0x801B
#define GLX_LARGEST_PBUFFER                   0x801C
#define GLX_WIDTH                             0x801D
#define GLX_HEIGHT                            0x801E
#define GLX_EVENT_MASK                        0x801F
#define GLX_PBUFFER_HEIGHT                    0x8040
#define GLX_PBUFFER_WIDTH                     0x8041
#define GLX_DONT_CARE                         0xFFFFFFFFu
#define GLX_SAMPLE_BUFFERS                    100000
#define GLX_SAMPLES                           100001
#define GLX_FRAMEBUFFER_SRGB_CAPABLE_ARB      0x20B2
#define GLX_FLOAT_COMPONENTS_NV               0x20B0
#define GLX_SWAP_INTERVAL_EXT                 0x20F1
#define GLX_MAX_SWAP_INTERVAL_EXT             0x20F2

#define GLX_CONTEXT_MAJOR_VERSION_ARB         0x2091
#define GLX_CONTEXT_MINOR_VERSION_ARB         0x2092
#define GLX_CONTEXT_FLAGS_ARB                 0x2094
#define GLX_CONTEXT_PROFILE_MASK_ARB          0x9126
#define GLX_CONTEXT_CORE_PROFILE_BIT_ARB      0x00000001
#define GLX_CONTEXT_COMPATIBILITY_PROFILE_BIT_ARB 0x00000002
#define GLX_CONTEXT_ES2_PROFILE_BIT_EXT       0x00000004
#define GLX_CONTEXT_DEBUG_BIT_ARB             0x00000001
#define GLX_CONTEXT_FORWARD_COMPATIBLE_BIT_ARB 0x00000002
#define GLX_CONTEXT_ROBUST_ACCESS_BIT_ARB     0x00000004
#define GLX_CONTEXT_RESET_NOTIFICATION_STRATEGY_ARB 0x8256
#define GLX_NO_RESET_NOTIFICATION_ARB         0x8261
#define GLX_LOSE_CONTEXT_ON_RESET_ARB         0x8252

/* Verified verbatim against NVIDIA/libglvnd include/glvnd/libglxabi.h (v1.0) */
typedef struct __GLXvendorInfoRec __GLXvendorInfo;
typedef struct __GLXapiExportsRec {
    __GLXvendorInfo *(*getDynDispatch)(Display *dpy, const int screen);
    __GLXvendorInfo *(*getCurrentDynDispatch)(void);
    __GLXextFuncPtr  (*fetchDispatchEntry)(__GLXvendorInfo *dynDispatch, int index);
    GLXContext       (*getCurrentContext)(void);
    int              (*addVendorContextMapping)(Display *dpy, GLXContext context, __GLXvendorInfo *vendor);
    void             (*removeVendorContextMapping)(Display *dpy, GLXContext context);
    __GLXvendorInfo *(*vendorFromContext)(GLXContext context);
    int              (*addVendorFBConfigMapping)(Display *dpy, GLXFBConfig config, __GLXvendorInfo *vendor);
    void             (*removeVendorFBConfigMapping)(Display *dpy, GLXFBConfig config);
    __GLXvendorInfo *(*vendorFromFBConfig)(Display *dpy, GLXFBConfig config);
    int              (*addVendorDrawableMapping)(Display *dpy, GLXDrawable drawable, __GLXvendorInfo *vendor);
    void             (*removeVendorDrawableMapping)(Display *dpy, GLXDrawable drawable);
    __GLXvendorInfo *(*vendorFromDrawable)(Display *dpy, GLXDrawable drawable);
} __GLXapiExports;

typedef struct __GLXapiImportsRec {
    Bool      (*isScreenSupported)(Display *dpy, int screen);
    void *    (*getProcAddress)(const GLubyte *procName);
    void *    (*getDispatchAddress)(const GLubyte *procName);
    void      (*setDispatchIndex)(const GLubyte *procName, int index);
    Bool      (*notifyError)(Display *dpy, unsigned char error, XID resid, unsigned char opcode, Bool coreX11error);
    GLboolean (*isPatchSupported)(int type, int stubSize);
    GLboolean (*initiatePatch)(int type, int stubSize, void *lookupStubOffset);
    void      (*releasePatch)(void);
    void      (*patchThreadAttach)(void);
} __GLXapiImports;

/* Matches __EGLapiImportsRec in entropic-egl-present.c */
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

typedef int (*PFN_entropic_egl_bridge_acquire)(__EGLapiImports *out_imports);

/* EGL function pointer typedefs */
typedef EGLBoolean (*PFN_eglInitialize)(EGLDisplay, EGLint *, EGLint *);
typedef EGLBoolean (*PFN_eglBindAPI)(EGLenum);
typedef EGLBoolean (*PFN_eglGetConfigs)(EGLDisplay, EGLConfig *, EGLint, EGLint *);
typedef EGLBoolean (*PFN_eglGetConfigAttrib)(EGLDisplay, EGLConfig, EGLint, EGLint *);
typedef EGLSurface (*PFN_eglCreateWindowSurface)(EGLDisplay, EGLConfig, uintptr_t, const EGLint *);
typedef EGLSurface (*PFN_eglCreatePbufferSurface)(EGLDisplay, EGLConfig, const EGLint *);
typedef EGLBoolean (*PFN_eglDestroySurface)(EGLDisplay, EGLSurface);
typedef EGLContext (*PFN_eglCreateContext)(EGLDisplay, EGLConfig, EGLContext, const EGLint *);
typedef EGLBoolean (*PFN_eglDestroyContext)(EGLDisplay, EGLContext);
typedef EGLBoolean (*PFN_eglMakeCurrent)(EGLDisplay, EGLSurface, EGLSurface, EGLContext);
typedef EGLBoolean (*PFN_eglSwapBuffers)(EGLDisplay, EGLSurface);
typedef EGLBoolean (*PFN_eglSwapInterval)(EGLDisplay, EGLint);
typedef EGLBoolean (*PFN_eglQuerySurface)(EGLDisplay, EGLSurface, EGLint, EGLint *);
typedef EGLBoolean (*PFN_eglWaitGL)(void);
typedef EGLBoolean (*PFN_eglWaitNative)(EGLint);

/* Lazy X11 function pointers (zero DT_NEEDED) */
typedef Bool         (*PFN_XQueryExtension)(Display *, const char *, int *, int *, int *);
typedef XVisualInfo *(*PFN_XGetVisualInfo)(Display *, long, XVisualInfo *, int *);
typedef Status       (*PFN_XGetWindowAttributes)(Display *, Window, XWindowAttributes *);
typedef int          (*PFN_XFree)(void *);
typedef int          (*PFN_XSync)(Display *, Bool);

/* ==================== INTERNAL STATE TABLES ==================== */
#define MAX_GLX_DISPLAYS  16
#define MAX_GLX_CONFIGS   256
#define MAX_GLX_CONTEXTS  128
#define MAX_GLX_DRAWABLES 256

struct __GLXFBConfigRec {
    Display   *dpy;
    int        screen;
    EGLConfig  egl_cfg;
    EGLint     egl_id;
    VisualID   visual_id;
    int        depth;
    int        red_size;
    int        green_size;
    int        blue_size;
    int        alpha_size;
    int        buffer_size;
    int        depth_size;
    int        stencil_size;
    int        samples;
    int        sample_buffers;
    int        caveat;
    int        drawable_type;
    int        max_pb_w;
    int        max_pb_h;
    int        max_pb_px;
};

struct __GLXcontextRec {
    int                     in_use;
    Display                *dpy;
    int                     screen;
    EGLDisplay              edpy;
    EGLConfig               egl_cfg;
    EGLContext              egl_ctx;
    EGLenum                 client_api;
    struct __GLXFBConfigRec *fbcfg;
    int                     render_type;
};

typedef struct {
    int                     in_use;
    Display                *dpy;
    EGLDisplay              edpy;
    GLXDrawable             xid;       /* X11 Window, GLXWindow, GLXPbuffer, or GLXPixmap */
    Window                  real_win;  /* Underlying X11 Window (0 for Pbuffer) */
    int                     is_pbuffer;
    EGLConfig               egl_cfg;
    EGLSurface              egl_surf;
    EGLint                  fbcfg_id;
    unsigned int            width;
    unsigned int            height;
    unsigned long           event_mask;
    int                     swap_interval;
} GlxDrawableEntry;

typedef struct {
    int                      in_use;
    Display                 *dpy;
    int                      screen;
    EGLDisplay               edpy;
    struct __GLXFBConfigRec  configs[MAX_GLX_CONFIGS];
    int                      num_configs;
    int                      swap_interval;
} GlxDisplayState;

static pthread_mutex_t g_mtx;
static pthread_once_t  g_init_once = PTHREAD_ONCE_INIT;
static const __GLXapiExports *g_exports = NULL;
static __GLXvendorInfo       *g_vendor  = NULL;

static void           *g_x11_lib = NULL;
static PFN_XQueryExtension      p_XQueryExtension      = NULL;
static PFN_XGetVisualInfo       p_XGetVisualInfo       = NULL;
static PFN_XGetWindowAttributes p_XGetWindowAttributes = NULL;
static PFN_XFree                p_XFree                = NULL;
static PFN_XSync                p_XSync                = NULL;

static void           *g_egl_proxy_lib = NULL;
static int             g_egl_ready     = 0;
static __EGLapiImports g_egl_imp;

static PFN_eglInitialize           p_eglInitialize           = NULL;
static PFN_eglBindAPI              p_eglBindAPI              = NULL;
static PFN_eglGetConfigs           p_eglGetConfigs           = NULL;
static PFN_eglGetConfigAttrib      p_eglGetConfigAttrib      = NULL;
static PFN_eglCreateWindowSurface  p_eglCreateWindowSurface  = NULL;
static PFN_eglCreatePbufferSurface p_eglCreatePbufferSurface = NULL;
static PFN_eglDestroySurface       p_eglDestroySurface       = NULL;
static PFN_eglCreateContext        p_eglCreateContext        = NULL;
static PFN_eglDestroyContext       p_eglDestroyContext       = NULL;
static PFN_eglMakeCurrent          p_eglMakeCurrent          = NULL;
static PFN_eglSwapBuffers          p_eglSwapBuffers          = NULL;
static PFN_eglSwapInterval         p_eglSwapInterval         = NULL;
static PFN_eglQuerySurface         p_eglQuerySurface         = NULL;
static PFN_eglWaitGL               p_eglWaitGL               = NULL;
static PFN_eglWaitNative           p_eglWaitNative           = NULL;

static GlxDisplayState         g_displays[MAX_GLX_DISPLAYS];
static struct __GLXcontextRec  g_contexts[MAX_GLX_CONTEXTS];
static GlxDrawableEntry        g_drawables[MAX_GLX_DRAWABLES];
static XID                     g_next_fake_xid = 0x7E000001ul;

/* Dynamic GLX extension dispatch indices assigned by libGLX.so.0 */
static int g_idx_createContextAttribsARB   = -1;
static int g_idx_swapIntervalEXT           = -1;
static int g_idx_swapIntervalMESA          = -1;
static int g_idx_swapIntervalSGI           = -1;
static int g_idx_getSwapIntervalMESA       = -1;
static int g_idx_chooseFBConfigSGIX        = -1;
static int g_idx_getFBConfigAttribSGIX     = -1;
static int g_idx_getVisualFromFBConfigSGIX = -1;
static int g_idx_createCtxWithConfigSGIX   = -1;

static void on_fork_child(void) {
    pthread_mutexattr_t attr;
    pthread_mutexattr_init(&attr);
    pthread_mutexattr_settype(&attr, PTHREAD_MUTEX_RECURSIVE);
    pthread_mutex_init(&g_mtx, &attr);
    pthread_mutexattr_destroy(&attr);
    memset(g_displays, 0, sizeof(g_displays));
    memset(g_contexts, 0, sizeof(g_contexts));
    memset(g_drawables, 0, sizeof(g_drawables));
}

static void init_mutex_once(void) {
    pthread_mutexattr_t attr;
    pthread_mutexattr_init(&attr);
    pthread_mutexattr_settype(&attr, PTHREAD_MUTEX_RECURSIVE);
    pthread_mutex_init(&g_mtx, &attr);
    pthread_mutexattr_destroy(&attr);
    pthread_atfork(NULL, NULL, on_fork_child);
}

static int ensure_x11_locked(void) {
    if (p_XGetVisualInfo && p_XFree) return 1;
    g_x11_lib = dlopen("libX11.so.6", RTLD_LAZY | RTLD_LOCAL);
    if (!g_x11_lib) g_x11_lib = dlopen("libX11.so", RTLD_LAZY | RTLD_LOCAL);
    if (!g_x11_lib) return 0;
    p_XQueryExtension      = (PFN_XQueryExtension)dlsym(g_x11_lib, "XQueryExtension");
    p_XGetVisualInfo       = (PFN_XGetVisualInfo)dlsym(g_x11_lib, "XGetVisualInfo");
    p_XGetWindowAttributes = (PFN_XGetWindowAttributes)dlsym(g_x11_lib, "XGetWindowAttributes");
    p_XFree                = (PFN_XFree)dlsym(g_x11_lib, "XFree");
    p_XSync                = (PFN_XSync)dlsym(g_x11_lib, "XSync");
    return (p_XGetVisualInfo && p_XFree) ? 1 : 0;
}

static int ensure_egl_backend_locked(void) {
    if (g_egl_ready) return 1;

    static const char *const candidates[] = {
        "/usr/local/lib/libEGL_entropic.so",
        "libEGL_entropic.so",
        NULL
    };
    const char *env_override = getenv("ENTROPIC_EGL_PROXY_PATH");
    if (env_override && env_override[0]) {
        g_egl_proxy_lib = dlopen(env_override, RTLD_LAZY | RTLD_LOCAL);
    }
    for (int i = 0; !g_egl_proxy_lib && candidates[i]; i++) {
        g_egl_proxy_lib = dlopen(candidates[i], RTLD_LAZY | RTLD_LOCAL);
    }
    if (!g_egl_proxy_lib) return 0;

    PFN_entropic_egl_bridge_acquire acq =
        (PFN_entropic_egl_bridge_acquire)dlsym(g_egl_proxy_lib, "entropic_egl_bridge_acquire");
    if (!acq) return 0;

    memset(&g_egl_imp, 0, sizeof(g_egl_imp));
    if (!acq(&g_egl_imp) || !g_egl_imp.getPlatformDisplay || !g_egl_imp.getProcAddress) {
        return 0;
    }

    p_eglInitialize           = (PFN_eglInitialize)g_egl_imp.getProcAddress("eglInitialize");
    p_eglBindAPI              = (PFN_eglBindAPI)g_egl_imp.getProcAddress("eglBindAPI");
    p_eglGetConfigs           = (PFN_eglGetConfigs)g_egl_imp.getProcAddress("eglGetConfigs");
    p_eglGetConfigAttrib      = (PFN_eglGetConfigAttrib)g_egl_imp.getProcAddress("eglGetConfigAttrib");
    p_eglCreateWindowSurface  = (PFN_eglCreateWindowSurface)g_egl_imp.getProcAddress("eglCreateWindowSurface");
    p_eglCreatePbufferSurface = (PFN_eglCreatePbufferSurface)g_egl_imp.getProcAddress("eglCreatePbufferSurface");
    p_eglDestroySurface       = (PFN_eglDestroySurface)g_egl_imp.getProcAddress("eglDestroySurface");
    p_eglCreateContext        = (PFN_eglCreateContext)g_egl_imp.getProcAddress("eglCreateContext");
    p_eglDestroyContext       = (PFN_eglDestroyContext)g_egl_imp.getProcAddress("eglDestroyContext");
    p_eglMakeCurrent          = (PFN_eglMakeCurrent)g_egl_imp.getProcAddress("eglMakeCurrent");
    p_eglSwapBuffers          = (PFN_eglSwapBuffers)g_egl_imp.getProcAddress("eglSwapBuffers");
    p_eglSwapInterval         = (PFN_eglSwapInterval)g_egl_imp.getProcAddress("eglSwapInterval");
    p_eglQuerySurface         = (PFN_eglQuerySurface)g_egl_imp.getProcAddress("eglQuerySurface");
    p_eglWaitGL               = (PFN_eglWaitGL)g_egl_imp.getProcAddress("eglWaitGL");
    p_eglWaitNative           = (PFN_eglWaitNative)g_egl_imp.getProcAddress("eglWaitNative");

    if (!p_eglInitialize || !p_eglBindAPI || !p_eglGetConfigs || !p_eglGetConfigAttrib ||
        !p_eglCreateWindowSurface || !p_eglCreateContext || !p_eglMakeCurrent || !p_eglSwapBuffers) {
        return 0;
    }

    g_egl_ready = 1;
    return 1;
}

static VisualID pick_x11_visual_locked(Display *dpy, int screen, VisualID wanted_vid,
                                       int want_alpha, int *out_depth) {
    XVisualInfo tmpl;
    int n = 0;

    if (wanted_vid != 0) {
        memset(&tmpl, 0, sizeof(tmpl));
        tmpl.visualid = wanted_vid;
        tmpl.screen   = screen;
        XVisualInfo *vi = p_XGetVisualInfo(dpy, VisualIDMask | VisualScreenMask, &tmpl, &n);
        if (vi && n > 0) {
            int d = vi[0].depth;
            VisualID v = vi[0].visualid;
            p_XFree(vi);
            if (out_depth) *out_depth = d;
            return v;
        }
        if (vi) p_XFree(vi);
    }

    int target_depth = want_alpha ? 32 : DefaultDepth(dpy, screen);
    memset(&tmpl, 0, sizeof(tmpl));
    tmpl.screen = screen;
    tmpl.depth  = target_depth;
    tmpl.class  = TrueColor;
    XVisualInfo *vi = p_XGetVisualInfo(dpy, VisualScreenMask | VisualDepthMask | VisualClassMask, &tmpl, &n);
    if (vi && n > 0) {
        int d = vi[0].depth;
        VisualID v = vi[0].visualid;
        p_XFree(vi);
        if (out_depth) *out_depth = d;
        return v;
    }
    if (vi) p_XFree(vi);

    /* Fall back to screen's default visual */
    Visual *defv = DefaultVisual(dpy, screen);
    if (out_depth) *out_depth = DefaultDepth(dpy, screen);
    return defv ? XVisualIDFromVisual(defv) : 0;
}

static GlxDisplayState *get_or_init_display_locked(Display *dpy, int screen) {
    if (!dpy) return NULL;
    if (screen < 0) screen = DefaultScreen(dpy);

    for (int i = 0; i < MAX_GLX_DISPLAYS; i++) {
        if (g_displays[i].in_use && g_displays[i].dpy == dpy && g_displays[i].screen == screen) {
            return &g_displays[i];
        }
    }

    if (!ensure_x11_locked() || !ensure_egl_backend_locked()) return NULL;

    EGLDisplay edpy = g_egl_imp.getPlatformDisplay(EGL_PLATFORM_X11_KHR, dpy, NULL);
    if (edpy == EGL_NO_DISPLAY) return NULL;

    EGLint maj = 0, min = 0;
    if (!p_eglInitialize(edpy, &maj, &min)) return NULL;
    if (!p_eglBindAPI(EGL_OPENGL_API)) return NULL;

    GlxDisplayState *ds = NULL;
    for (int i = 0; i < MAX_GLX_DISPLAYS; i++) {
        if (!g_displays[i].in_use) { ds = &g_displays[i]; break; }
    }
    if (!ds) ds = &g_displays[0];
    memset(ds, 0, sizeof(*ds));
    ds->in_use        = 1;
    ds->dpy           = dpy;
    ds->screen        = screen;
    ds->edpy          = edpy;
    ds->swap_interval = 1;

    EGLint total = 0;
    if (!p_eglGetConfigs(edpy, NULL, 0, &total) || total <= 0) return ds;
    if (total > MAX_GLX_CONFIGS) total = MAX_GLX_CONFIGS;

    EGLConfig raw[MAX_GLX_CONFIGS];
    EGLint got = 0;
    if (!p_eglGetConfigs(edpy, raw, total, &got) || got <= 0) return ds;

    int out_n = 0;
    for (EGLint i = 0; i < got && out_n < MAX_GLX_CONFIGS; i++) {
        EGLint rend = 0, stype = 0, r = 0, g = 0, b = 0, a = 0;
        p_eglGetConfigAttrib(edpy, raw[i], EGL_RENDERABLE_TYPE, &rend);
        p_eglGetConfigAttrib(edpy, raw[i], EGL_SURFACE_TYPE, &stype);
        if (!(rend & EGL_OPENGL_BIT)) continue;
        if (!(stype & (EGL_WINDOW_BIT | EGL_PBUFFER_BIT))) continue;

        p_eglGetConfigAttrib(edpy, raw[i], EGL_RED_SIZE, &r);
        p_eglGetConfigAttrib(edpy, raw[i], EGL_GREEN_SIZE, &g);
        p_eglGetConfigAttrib(edpy, raw[i], EGL_BLUE_SIZE, &b);
        p_eglGetConfigAttrib(edpy, raw[i], EGL_ALPHA_SIZE, &a);
        if (r < 5 || g < 5 || b < 5) continue;

        EGLint egl_id = i + 1, vid = 0, dsz = 0, ssz = 0, bsz = 0, smp = 0, sbuf = 0, cav = EGL_NONE;
        EGLint pbw = 4096, pbh = 4096, pbpx = 4096 * 4096;
        p_eglGetConfigAttrib(edpy, raw[i], EGL_CONFIG_ID, &egl_id);
        p_eglGetConfigAttrib(edpy, raw[i], EGL_NATIVE_VISUAL_ID, &vid);
        p_eglGetConfigAttrib(edpy, raw[i], EGL_DEPTH_SIZE, &dsz);
        p_eglGetConfigAttrib(edpy, raw[i], EGL_STENCIL_SIZE, &ssz);
        p_eglGetConfigAttrib(edpy, raw[i], EGL_BUFFER_SIZE, &bsz);
        p_eglGetConfigAttrib(edpy, raw[i], EGL_SAMPLES, &smp);
        p_eglGetConfigAttrib(edpy, raw[i], EGL_SAMPLE_BUFFERS, &sbuf);
        p_eglGetConfigAttrib(edpy, raw[i], EGL_CONFIG_CAVEAT, &cav);
        p_eglGetConfigAttrib(edpy, raw[i], EGL_MAX_PBUFFER_WIDTH, &pbw);
        p_eglGetConfigAttrib(edpy, raw[i], EGL_MAX_PBUFFER_HEIGHT, &pbh);
        p_eglGetConfigAttrib(edpy, raw[i], EGL_MAX_PBUFFER_PIXELS, &pbpx);

        int depth = 24;
        VisualID resolved_vid = pick_x11_visual_locked(dpy, screen, (VisualID)vid, a > 0, &depth);
        if (resolved_vid == 0) continue;

        struct __GLXFBConfigRec *c = &ds->configs[out_n++];
        c->dpy            = dpy;
        c->screen         = screen;
        c->egl_cfg        = raw[i];
        c->egl_id         = egl_id;
        c->visual_id      = resolved_vid;
        c->depth          = depth;
        c->red_size       = r;
        c->green_size     = g;
        c->blue_size      = b;
        c->alpha_size     = a;
        c->buffer_size    = (bsz > 0) ? bsz : (r + g + b + a);
        c->depth_size     = dsz;
        c->stencil_size   = ssz;
        c->samples        = smp;
        c->sample_buffers = sbuf;
        c->caveat         = (cav == EGL_SLOW_CONFIG) ? GLX_SLOW_CONFIG : GLX_NONE;
        c->drawable_type  = 0;
        if (stype & EGL_WINDOW_BIT)  c->drawable_type |= GLX_WINDOW_BIT;
        if (stype & EGL_PBUFFER_BIT) c->drawable_type |= GLX_PBUFFER_BIT;
        if (stype & EGL_PIXMAP_BIT)  c->drawable_type |= GLX_PIXMAP_BIT;
        c->max_pb_w       = pbw;
        c->max_pb_h       = pbh;
        c->max_pb_px      = pbpx;
    }
    ds->num_configs = out_n;
    return ds;
}

static GlxDrawableEntry *find_drawable_locked(Display *dpy, GLXDrawable xid) {
    if (xid == 0) return NULL;
    for (int i = 0; i < MAX_GLX_DRAWABLES; i++) {
        if (g_drawables[i].in_use && g_drawables[i].xid == xid &&
            (!dpy || g_drawables[i].dpy == dpy)) {
            return &g_drawables[i];
        }
    }
    return NULL;
}

static GlxDrawableEntry *alloc_drawable_locked(void) {
    for (int i = 0; i < MAX_GLX_DRAWABLES; i++) {
        if (!g_drawables[i].in_use) return &g_drawables[i];
    }
    return NULL;
}

static EGLSurface ensure_egl_surface_for_drawable_locked(Display *dpy, GLXDrawable draw,
                                                         struct __GLXcontextRec *ctx) {
    if (draw == 0 || !ctx) return EGL_NO_SURFACE;
    GlxDrawableEntry *de = find_drawable_locked(dpy, draw);
    if (de) {
        if (de->egl_surf == EGL_NO_SURFACE && !de->is_pbuffer && de->real_win != 0) {
            de->egl_surf = p_eglCreateWindowSurface(ctx->edpy, de->egl_cfg ? de->egl_cfg : ctx->egl_cfg,
                                                    (uintptr_t)de->real_win, NULL);
        }
        return de->egl_surf;
    }

    /* Raw X11 Window passed directly to glXMakeCurrent/glXSwapBuffers (Blender, GLFW, SDL2, glxgears) */
    EGLSurface surf = p_eglCreateWindowSurface(ctx->edpy, ctx->egl_cfg, (uintptr_t)draw, NULL);
    if (surf == EGL_NO_SURFACE) return EGL_NO_SURFACE;

    de = alloc_drawable_locked();
    if (de) {
        memset(de, 0, sizeof(*de));
        de->in_use        = 1;
        de->dpy           = dpy;
        de->edpy          = ctx->edpy;
        de->xid           = draw;
        de->real_win      = (Window)draw;
        de->is_pbuffer    = 0;
        de->egl_cfg       = ctx->egl_cfg;
        de->egl_surf      = surf;
        de->fbcfg_id      = ctx->fbcfg ? ctx->fbcfg->egl_id : 1;
        de->swap_interval = 1;
    }
    return surf;
}

/* ==================== GLX 1.4 CORE IMPLEMENTATIONS ==================== */
static const char k_glx_extensions[] =
    "GLX_ARB_create_context "
    "GLX_ARB_create_context_no_error "
    "GLX_ARB_create_context_profile "
    "GLX_ARB_create_context_robustness "
    "GLX_ARB_fbconfig_float "
    "GLX_ARB_framebuffer_sRGB "
    "GLX_ARB_get_proc_address "
    "GLX_ARB_multisample "
    "GLX_EXT_create_context_es2_profile "
    "GLX_EXT_framebuffer_sRGB "
    "GLX_EXT_swap_control "
    "GLX_EXT_swap_control_tear "
    "GLX_EXT_visual_info "
    "GLX_EXT_visual_rating "
    "GLX_MESA_swap_control "
    "GLX_SGI_swap_control "
    "GLX_SGIX_fbconfig "
    "GLX_SGIX_pbuffer";

static Bool impl_isScreenSupported(Display *dpy, int screen) {
    pthread_once(&g_init_once, init_mutex_once);
    const char *safe = getenv("ENTROPIC_SAFE_GRAPHICS");
    if (safe && strcmp(safe, "1") == 0) return False;

    const char *force = getenv("ENTROPIC_GLX_BRIDGE");
    if (force && strcmp(force, "0") == 0) return False;
    int forced_on = (force && strcmp(force, "1") == 0);

    pthread_mutex_lock(&g_mtx);
    if (!ensure_x11_locked()) {
        pthread_mutex_unlock(&g_mtx);
        return False;
    }
    /* Auto-bypass on real DRI3 X servers unless explicitly forced */
    if (!forced_on && p_XQueryExtension && dpy) {
        int op = 0, ev = 0, er = 0;
        if (p_XQueryExtension(dpy, "DRI3", &op, &ev, &er)) {
            pthread_mutex_unlock(&g_mtx);
            return False;
        }
    }
    GlxDisplayState *ds = get_or_init_display_locked(dpy, screen);
    Bool ok = (ds && ds->num_configs > 0) ? True : False;
    pthread_mutex_unlock(&g_mtx);
    return ok;
}

static GLXFBConfig *impl_glXGetFBConfigs(Display *dpy, int screen, int *nelements) {
    if (nelements) *nelements = 0;
    pthread_mutex_lock(&g_mtx);
    GlxDisplayState *ds = get_or_init_display_locked(dpy, screen);
    if (!ds || ds->num_configs <= 0) {
        pthread_mutex_unlock(&g_mtx);
        return NULL;
    }
    GLXFBConfig *list = (GLXFBConfig *)calloc((size_t)ds->num_configs, sizeof(GLXFBConfig));
    if (!list) {
        pthread_mutex_unlock(&g_mtx);
        return NULL;
    }
    for (int i = 0; i < ds->num_configs; i++) {
        list[i] = &ds->configs[i];
    }
    if (nelements) *nelements = ds->num_configs;
    pthread_mutex_unlock(&g_mtx);
    return list;
}

typedef struct {
    struct __GLXFBConfigRec *cfg;
    int                      score;
} RankedCfg;

static int cmp_ranked_cfg(const void *a, const void *b) {
    const RankedCfg *ra = (const RankedCfg *)a;
    const RankedCfg *rb = (const RankedCfg *)b;
    return ra->score - rb->score;
}

static GLXFBConfig *impl_glXChooseFBConfig(Display *dpy, int screen, const int *attrib_list, int *nelements) {
    if (nelements) *nelements = 0;
    pthread_mutex_lock(&g_mtx);
    GlxDisplayState *ds = get_or_init_display_locked(dpy, screen);
    if (!ds || ds->num_configs <= 0) {
        pthread_mutex_unlock(&g_mtx);
        return NULL;
    }

    int min_r = 0, min_g = 0, min_b = 0, min_a = 0;
    int min_depth = 0, min_stencil = 0, min_buf = 0;
    int min_samples = 0, min_sbuf = 0;
    int req_drawable = GLX_WINDOW_BIT;
    int req_render   = GLX_RGBA_BIT;
    int req_fbid     = -1;
    int req_vid      = -1;
    int req_stereo   = 0;

    if (attrib_list) {
        for (int i = 0; attrib_list[i] != 0; i += 2) {
            int attr = attrib_list[i];
            int val  = attrib_list[i + 1];
            if ((unsigned int)val == GLX_DONT_CARE) continue;
            switch (attr) {
                case GLX_RED_SIZE:       min_r = val; break;
                case GLX_GREEN_SIZE:     min_g = val; break;
                case GLX_BLUE_SIZE:      min_b = val; break;
                case GLX_ALPHA_SIZE:     min_a = val; break;
                case GLX_BUFFER_SIZE:    min_buf = val; break;
                case GLX_DEPTH_SIZE:     min_depth = val; break;
                case GLX_STENCIL_SIZE:   min_stencil = val; break;
                case GLX_SAMPLES:        min_samples = val; break;
                case GLX_SAMPLE_BUFFERS: min_sbuf = val; break;
                case GLX_DRAWABLE_TYPE:  req_drawable = val; break;
                case GLX_RENDER_TYPE:    req_render = val; break;
                case GLX_FBCONFIG_ID:    req_fbid = val; break;
                case GLX_VISUAL_ID:      req_vid = val; break;
                case GLX_STEREO:         req_stereo = val; break;
                default: break;
            }
        }
    }

    if (req_stereo || !(req_render & GLX_RGBA_BIT)) {
        pthread_mutex_unlock(&g_mtx);
        return NULL;
    }

    RankedCfg ranked[MAX_GLX_CONFIGS];
    int count = 0;
    int def_depth = DefaultDepth(dpy, screen);
    VisualID def_vid = DefaultVisual(dpy, screen) ? XVisualIDFromVisual(DefaultVisual(dpy, screen)) : 0;

    for (int i = 0; i < ds->num_configs; i++) {
        struct __GLXFBConfigRec *c = &ds->configs[i];
        if (req_fbid >= 0 && c->egl_id != req_fbid) continue;
        if (req_vid >= 0 && (int)c->visual_id != req_vid) continue;
        if ((c->drawable_type & req_drawable) != req_drawable) continue;
        if (c->red_size < min_r || c->green_size < min_g ||
            c->blue_size < min_b || c->alpha_size < min_a) continue;
        if (c->buffer_size < min_buf) continue;
        if (c->depth_size < min_depth || c->stencil_size < min_stencil) continue;
        if (c->samples < min_samples || c->sample_buffers < min_sbuf) continue;

        /* Lower score = better match (prefer default visual / non-MSAA when 0 requested / exact color) */
        int score = 0;
        if (c->caveat != GLX_NONE) score += 10000;
        if (min_samples == 0) score += c->samples * 100;
        else score += (c->samples - min_samples) * 50;
        if (min_a == 0) {
            if (c->visual_id != def_vid) score += 20;
            if (c->depth != def_depth) score += 15;
        } else {
            if (c->depth != 32) score += 25;
        }
        if (min_depth == 0) score += c->depth_size;
        else score += (c->depth_size - min_depth);
        if (min_stencil == 0) score += c->stencil_size;
        else score += (c->stencil_size - min_stencil);

        ranked[count].cfg   = c;
        ranked[count].score = score;
        count++;
    }

    if (count == 0) {
        pthread_mutex_unlock(&g_mtx);
        return NULL;
    }

    qsort(ranked, (size_t)count, sizeof(RankedCfg), cmp_ranked_cfg);
    GLXFBConfig *out = (GLXFBConfig *)calloc((size_t)count, sizeof(GLXFBConfig));
    if (!out) {
        pthread_mutex_unlock(&g_mtx);
        return NULL;
    }
    for (int i = 0; i < count; i++) out[i] = ranked[i].cfg;
    if (nelements) *nelements = count;
    pthread_mutex_unlock(&g_mtx);
    return out;
}

static int impl_glXGetFBConfigAttrib(Display *dpy, GLXFBConfig config, int attribute, int *value) {
    (void)dpy;
    if (!config || !value) return GLX_BAD_ATTRIBUTE;
    struct __GLXFBConfigRec *c = (struct __GLXFBConfigRec *)config;
    switch (attribute) {
        case GLX_FBCONFIG_ID:           *value = c->egl_id; return 0;
        case GLX_VISUAL_ID:             *value = (int)c->visual_id; return 0;
        case GLX_BUFFER_SIZE:           *value = c->buffer_size; return 0;
        case GLX_LEVEL:                 *value = 0; return 0;
        case GLX_DOUBLEBUFFER:          *value = True; return 0;
        case GLX_STEREO:                *value = False; return 0;
        case GLX_AUX_BUFFERS:           *value = 0; return 0;
        case GLX_RED_SIZE:              *value = c->red_size; return 0;
        case GLX_GREEN_SIZE:            *value = c->green_size; return 0;
        case GLX_BLUE_SIZE:             *value = c->blue_size; return 0;
        case GLX_ALPHA_SIZE:            *value = c->alpha_size; return 0;
        case GLX_DEPTH_SIZE:            *value = c->depth_size; return 0;
        case GLX_STENCIL_SIZE:          *value = c->stencil_size; return 0;
        case GLX_ACCUM_RED_SIZE:
        case GLX_ACCUM_GREEN_SIZE:
        case GLX_ACCUM_BLUE_SIZE:
        case GLX_ACCUM_ALPHA_SIZE:      *value = 0; return 0;
        case GLX_RENDER_TYPE:           *value = GLX_RGBA_BIT; return 0;
        case GLX_DRAWABLE_TYPE:         *value = c->drawable_type; return 0;
        case GLX_X_RENDERABLE:          *value = True; return 0;
        case GLX_X_VISUAL_TYPE:         *value = GLX_TRUE_COLOR; return 0;
        case GLX_CONFIG_CAVEAT:         *value = c->caveat; return 0;
        case GLX_TRANSPARENT_TYPE:      *value = GLX_NONE; return 0;
        case GLX_TRANSPARENT_INDEX_VALUE:
        case GLX_TRANSPARENT_RED_VALUE:
        case GLX_TRANSPARENT_GREEN_VALUE:
        case GLX_TRANSPARENT_BLUE_VALUE:
        case GLX_TRANSPARENT_ALPHA_VALUE: *value = 0; return 0;
        case GLX_MAX_PBUFFER_WIDTH:     *value = c->max_pb_w; return 0;
        case GLX_MAX_PBUFFER_HEIGHT:    *value = c->max_pb_h; return 0;
        case GLX_MAX_PBUFFER_PIXELS:    *value = c->max_pb_px; return 0;
        case GLX_SAMPLE_BUFFERS:        *value = c->sample_buffers; return 0;
        case GLX_SAMPLES:               *value = c->samples; return 0;
        case GLX_FRAMEBUFFER_SRGB_CAPABLE_ARB: *value = True; return 0;
        case GLX_FLOAT_COMPONENTS_NV:   *value = False; return 0;
        case GLX_RGBA:                  *value = True; return 0;
        case GLX_USE_GL:                *value = True; return 0;
        default:                        return GLX_BAD_ATTRIBUTE;
    }
}

static XVisualInfo *impl_glXGetVisualFromFBConfig(Display *dpy, GLXFBConfig config) {
    if (!dpy || !config) return NULL;
    pthread_mutex_lock(&g_mtx);
    if (!ensure_x11_locked()) {
        pthread_mutex_unlock(&g_mtx);
        return NULL;
    }
    struct __GLXFBConfigRec *c = (struct __GLXFBConfigRec *)config;
    XVisualInfo tmpl;
    memset(&tmpl, 0, sizeof(tmpl));
    tmpl.visualid = c->visual_id;
    tmpl.screen   = c->screen;
    int n = 0;
    XVisualInfo *vi = p_XGetVisualInfo(dpy, VisualIDMask | VisualScreenMask, &tmpl, &n);
    pthread_mutex_unlock(&g_mtx);
    return (n > 0) ? vi : NULL;
}

static XVisualInfo *impl_glXChooseVisual(Display *dpy, int screen, int *attrib_list) {
    int fb_attrs[64];
    int k = 0;
    fb_attrs[k++] = GLX_DRAWABLE_TYPE; fb_attrs[k++] = GLX_WINDOW_BIT;
    fb_attrs[k++] = GLX_RENDER_TYPE;   fb_attrs[k++] = GLX_RGBA_BIT;

    if (attrib_list) {
        for (int i = 0; attrib_list[i] != 0 && k < 58; ) {
            int a = attrib_list[i++];
            switch (a) {
                case GLX_USE_GL:
                case GLX_RGBA:
                case GLX_DOUBLEBUFFER:
                    break; /* Boolean presence flags (no value arg in glXChooseVisual) */
                case GLX_STEREO:
                    fb_attrs[k++] = GLX_STEREO; fb_attrs[k++] = True;
                    break;
                case GLX_BUFFER_SIZE:
                case GLX_LEVEL:
                case GLX_AUX_BUFFERS:
                case GLX_RED_SIZE:
                case GLX_GREEN_SIZE:
                case GLX_BLUE_SIZE:
                case GLX_ALPHA_SIZE:
                case GLX_DEPTH_SIZE:
                case GLX_STENCIL_SIZE:
                case GLX_ACCUM_RED_SIZE:
                case GLX_ACCUM_GREEN_SIZE:
                case GLX_ACCUM_BLUE_SIZE:
                case GLX_ACCUM_ALPHA_SIZE:
                case GLX_SAMPLE_BUFFERS:
                case GLX_SAMPLES:
                    fb_attrs[k++] = a;
                    fb_attrs[k++] = attrib_list[i++];
                    break;
                default:
                    break;
            }
        }
    }
    fb_attrs[k] = 0;

    int n = 0;
    GLXFBConfig *cfgs = impl_glXChooseFBConfig(dpy, screen, fb_attrs, &n);
    if (!cfgs || n <= 0) {
        free(cfgs);
        return NULL;
    }
    XVisualInfo *vi = impl_glXGetVisualFromFBConfig(dpy, cfgs[0]);
    free(cfgs);
    return vi;
}

static int impl_glXGetConfig(Display *dpy, XVisualInfo *vis, int attrib, int *value) {
    if (!dpy || !vis || !value) return GLX_BAD_VISUAL;
    pthread_mutex_lock(&g_mtx);
    GlxDisplayState *ds = get_or_init_display_locked(dpy, vis->screen);
    if (!ds || ds->num_configs <= 0) {
        pthread_mutex_unlock(&g_mtx);
        return GLX_BAD_VISUAL;
    }
    struct __GLXFBConfigRec *best = &ds->configs[0];
    for (int i = 0; i < ds->num_configs; i++) {
        if (ds->configs[i].visual_id == vis->visualid && ds->configs[i].samples == 0) {
            best = &ds->configs[i];
            break;
        }
    }
    int rc = impl_glXGetFBConfigAttrib(dpy, best, attrib, value);
    pthread_mutex_unlock(&g_mtx);
    return rc;
}

static GLXContext create_ctx_common_locked(Display *dpy, struct __GLXFBConfigRec *fbcfg,
                                           GLXContext share_list, const int *glx_attribs) {
    if (!dpy || !fbcfg) return NULL;
    GlxDisplayState *ds = get_or_init_display_locked(dpy, fbcfg->screen);
    if (!ds || ds->num_configs <= 0) return NULL;

    /* Per libglxabi.h, an app may look up an FBConfig on one Display* and use it on another */
    struct __GLXFBConfigRec *eff_cfg = fbcfg;
    if (fbcfg->dpy != dpy) {
        eff_cfg = &ds->configs[0];
        for (int i = 0; i < ds->num_configs; i++) {
            if (ds->configs[i].egl_id == fbcfg->egl_id) {
                eff_cfg = &ds->configs[i];
                break;
            }
        }
    }

    EGLContext share_egl = EGL_NO_CONTEXT;
    if (share_list) {
        share_egl = ((struct __GLXcontextRec *)share_list)->egl_ctx;
    }

    EGLint egl_attrs[32];
    int k = 0;
    int major = 0, minor = 0, profile = 0, cflags = 0, reset_strat = 0;
    if (glx_attribs) {
        for (int i = 0; glx_attribs[i] != 0; i += 2) {
            int a = glx_attribs[i];
            int v = glx_attribs[i + 1];
            switch (a) {
                case GLX_CONTEXT_MAJOR_VERSION_ARB: major = v; break;
                case GLX_CONTEXT_MINOR_VERSION_ARB: minor = v; break;
                case GLX_CONTEXT_PROFILE_MASK_ARB:  profile = v; break;
                case GLX_CONTEXT_FLAGS_ARB:         cflags = v; break;
                case GLX_CONTEXT_RESET_NOTIFICATION_STRATEGY_ARB: reset_strat = v; break;
                default: break;
            }
        }
    }

    EGLenum target_api = (profile & GLX_CONTEXT_ES2_PROFILE_BIT_EXT) ? EGL_OPENGL_ES_API : EGL_OPENGL_API;
    p_eglBindAPI(target_api);

    if (major > 0) {
        egl_attrs[k++] = EGL_CONTEXT_MAJOR_VERSION; egl_attrs[k++] = major;
        egl_attrs[k++] = EGL_CONTEXT_MINOR_VERSION; egl_attrs[k++] = minor;
    }
    if (target_api == EGL_OPENGL_API) {
        if (profile & GLX_CONTEXT_CORE_PROFILE_BIT_ARB) {
            egl_attrs[k++] = EGL_CONTEXT_OPENGL_PROFILE_MASK;
            egl_attrs[k++] = EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT;
        } else if (profile & GLX_CONTEXT_COMPATIBILITY_PROFILE_BIT_ARB) {
            egl_attrs[k++] = EGL_CONTEXT_OPENGL_PROFILE_MASK;
            egl_attrs[k++] = EGL_CONTEXT_OPENGL_COMPATIBILITY_PROFILE_BIT;
        }
    }
    if (cflags & GLX_CONTEXT_DEBUG_BIT_ARB) {
        egl_attrs[k++] = EGL_CONTEXT_OPENGL_DEBUG; egl_attrs[k++] = EGL_TRUE;
    }
    if (cflags & GLX_CONTEXT_FORWARD_COMPATIBLE_BIT_ARB) {
        egl_attrs[k++] = EGL_CONTEXT_OPENGL_FORWARD_COMPATIBLE; egl_attrs[k++] = EGL_TRUE;
    }
    if (cflags & GLX_CONTEXT_ROBUST_ACCESS_BIT_ARB) {
        egl_attrs[k++] = EGL_CONTEXT_OPENGL_ROBUST_ACCESS; egl_attrs[k++] = EGL_TRUE;
    }
    if (reset_strat == GLX_LOSE_CONTEXT_ON_RESET_ARB) {
        egl_attrs[k++] = EGL_CONTEXT_OPENGL_RESET_NOTIFICATION_STRATEGY;
        egl_attrs[k++] = EGL_LOSE_CONTEXT_ON_RESET;
    } else if (reset_strat == GLX_NO_RESET_NOTIFICATION_ARB) {
        egl_attrs[k++] = EGL_CONTEXT_OPENGL_RESET_NOTIFICATION_STRATEGY;
        egl_attrs[k++] = EGL_NO_RESET_NOTIFICATION;
    }
    egl_attrs[k] = EGL_NONE;

    EGLContext ectx = p_eglCreateContext(ds->edpy, eff_cfg->egl_cfg, share_egl, (k > 0) ? egl_attrs : NULL);
    if (ectx == EGL_NO_CONTEXT && (cflags != 0 || reset_strat != 0)) {
        /* Clean retry without optional debug/forward-compat/robust flags */
        int k2 = 0;
        if (major > 0) {
            egl_attrs[k2++] = EGL_CONTEXT_MAJOR_VERSION; egl_attrs[k2++] = major;
            egl_attrs[k2++] = EGL_CONTEXT_MINOR_VERSION; egl_attrs[k2++] = minor;
        }
        if (target_api == EGL_OPENGL_API) {
            if (profile & GLX_CONTEXT_CORE_PROFILE_BIT_ARB) {
                egl_attrs[k2++] = EGL_CONTEXT_OPENGL_PROFILE_MASK;
                egl_attrs[k2++] = EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT;
            } else if (profile & GLX_CONTEXT_COMPATIBILITY_PROFILE_BIT_ARB) {
                egl_attrs[k2++] = EGL_CONTEXT_OPENGL_PROFILE_MASK;
                egl_attrs[k2++] = EGL_CONTEXT_OPENGL_COMPATIBILITY_PROFILE_BIT;
            }
        }
        egl_attrs[k2] = EGL_NONE;
        ectx = p_eglCreateContext(ds->edpy, eff_cfg->egl_cfg, share_egl, (k2 > 0) ? egl_attrs : NULL);
    }
    if (ectx == EGL_NO_CONTEXT) return NULL;

    struct __GLXcontextRec *slot = NULL;
    for (int i = 0; i < MAX_GLX_CONTEXTS; i++) {
        if (!g_contexts[i].in_use) { slot = &g_contexts[i]; break; }
    }
    if (!slot) {
        p_eglDestroyContext(ds->edpy, ectx);
        return NULL;
    }
    memset(slot, 0, sizeof(*slot));
    slot->in_use      = 1;
    slot->dpy         = dpy;
    slot->screen      = eff_cfg->screen;
    slot->edpy        = ds->edpy;
    slot->egl_cfg     = eff_cfg->egl_cfg;
    slot->egl_ctx     = ectx;
    slot->client_api  = target_api;
    slot->fbcfg       = eff_cfg;
    slot->render_type = GLX_RGBA_TYPE;
    return slot;
}

static GLXContext impl_glXCreateContext(Display *dpy, XVisualInfo *vis, GLXContext share_list, Bool direct) {
    (void)direct;
    if (!dpy || !vis) return NULL;
    pthread_mutex_lock(&g_mtx);
    GlxDisplayState *ds = get_or_init_display_locked(dpy, vis->screen);
    if (!ds || ds->num_configs <= 0) {
        pthread_mutex_unlock(&g_mtx);
        return NULL;
    }
    struct __GLXFBConfigRec *best = &ds->configs[0];
    for (int i = 0; i < ds->num_configs; i++) {
        if (ds->configs[i].visual_id == vis->visualid && ds->configs[i].samples == 0) {
            best = &ds->configs[i];
            break;
        }
    }
    GLXContext ctx = create_ctx_common_locked(dpy, best, share_list, NULL);
    pthread_mutex_unlock(&g_mtx);
    return ctx;
}

static GLXContext impl_glXCreateNewContext(Display *dpy, GLXFBConfig config, int render_type,
                                           GLXContext share_list, Bool direct) {
    (void)direct;
    if (!dpy || !config || render_type != GLX_RGBA_TYPE) return NULL;
    pthread_mutex_lock(&g_mtx);
    GLXContext ctx = create_ctx_common_locked(dpy, (struct __GLXFBConfigRec *)config, share_list, NULL);
    pthread_mutex_unlock(&g_mtx);
    return ctx;
}

static GLXContext impl_glXCreateContextAttribsARB(Display *dpy, GLXFBConfig config,
                                                  GLXContext share_context, Bool direct,
                                                  const int *attrib_list) {
    (void)direct;
    if (!dpy || !config) return NULL;
    pthread_mutex_lock(&g_mtx);
    GLXContext ctx = create_ctx_common_locked(dpy, (struct __GLXFBConfigRec *)config, share_context, attrib_list);
    pthread_mutex_unlock(&g_mtx);
    return ctx;
}

static void impl_glXDestroyContext(Display *dpy, GLXContext ctx) {
    (void)dpy;
    if (!ctx) return;
    pthread_mutex_lock(&g_mtx);
    struct __GLXcontextRec *c = (struct __GLXcontextRec *)ctx;
    if (c->in_use) {
        if (c->egl_ctx != EGL_NO_CONTEXT && p_eglDestroyContext) {
            p_eglDestroyContext(c->edpy, c->egl_ctx);
        }
        memset(c, 0, sizeof(*c));
    }
    pthread_mutex_unlock(&g_mtx);
}

static void impl_glXCopyContext(Display *dpy, GLXContext src, GLXContext dst, unsigned long mask) {
    (void)dpy; (void)src; (void)dst; (void)mask;
}

static Bool impl_glXIsDirect(Display *dpy, GLXContext ctx) {
    (void)dpy;
    return ctx ? True : False;
}

static int impl_glXQueryContext(Display *dpy, GLXContext ctx, int attribute, int *value) {
    (void)dpy;
    if (!ctx || !value) return GLX_BAD_CONTEXT;
    struct __GLXcontextRec *c = (struct __GLXcontextRec *)ctx;
    switch (attribute) {
        case GLX_FBCONFIG_ID: *value = c->fbcfg ? c->fbcfg->egl_id : 1; return 0;
        case GLX_RENDER_TYPE: *value = c->render_type; return 0;
        case GLX_SCREEN:      *value = c->screen; return 0;
        default:              return GLX_BAD_ATTRIBUTE;
    }
}

static Bool impl_glXMakeContextCurrent(Display *dpy, GLXDrawable draw, GLXDrawable read, GLXContext ctx) {
    pthread_mutex_lock(&g_mtx);
    if (!ctx) {
        if (dpy) {
            GlxDisplayState *ds = get_or_init_display_locked(dpy, DefaultScreen(dpy));
            if (ds && p_eglMakeCurrent) {
                p_eglBindAPI(EGL_OPENGL_API);
                p_eglMakeCurrent(ds->edpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            }
        }
        pthread_mutex_unlock(&g_mtx);
        return True;
    }

    struct __GLXcontextRec *c = (struct __GLXcontextRec *)ctx;
    p_eglBindAPI(c->client_api ? c->client_api : EGL_OPENGL_API);
    EGLSurface draw_surf = ensure_egl_surface_for_drawable_locked(dpy, draw, c);
    EGLSurface read_surf = (read == draw) ? draw_surf : ensure_egl_surface_for_drawable_locked(dpy, read, c);
    if ((draw != 0 && draw_surf == EGL_NO_SURFACE) || (read != 0 && read_surf == EGL_NO_SURFACE)) {
        pthread_mutex_unlock(&g_mtx);
        return False;
    }

    EGLBoolean ok = p_eglMakeCurrent(c->edpy, draw_surf, read_surf, c->egl_ctx);
    if (!ok && draw != 0) {
        /* Handle recreated X11 window reusing an old XID */
        GlxDrawableEntry *de = find_drawable_locked(dpy, draw);
        if (de && !de->is_pbuffer && de->real_win != 0) {
            if (de->egl_surf != EGL_NO_SURFACE && p_eglDestroySurface) {
                p_eglDestroySurface(de->edpy, de->egl_surf);
            }
            de->egl_surf = p_eglCreateWindowSurface(c->edpy, c->egl_cfg, (uintptr_t)de->real_win, NULL);
            if (de->egl_surf != EGL_NO_SURFACE) {
                draw_surf = de->egl_surf;
                if (read == draw) read_surf = draw_surf;
                ok = p_eglMakeCurrent(c->edpy, draw_surf, read_surf, c->egl_ctx);
            }
        }
    }
    pthread_mutex_unlock(&g_mtx);
    return ok ? True : False;
}

static Bool impl_glXMakeCurrent(Display *dpy, GLXDrawable drawable, GLXContext ctx) {
    return impl_glXMakeContextCurrent(dpy, drawable, drawable, ctx);
}

static void impl_glXSwapBuffers(Display *dpy, GLXDrawable drawable) {
    pthread_mutex_lock(&g_mtx);
    GlxDrawableEntry *de = find_drawable_locked(dpy, drawable);
    if (de && de->egl_surf != EGL_NO_SURFACE && p_eglSwapBuffers) {
        p_eglSwapBuffers(de->edpy, de->egl_surf);
    }
    pthread_mutex_unlock(&g_mtx);
}

static GLXWindow impl_glXCreateWindow(Display *dpy, GLXFBConfig config, Window win, const int *attrib_list) {
    (void)attrib_list;
    if (!dpy || !config || win == 0) return 0;
    pthread_mutex_lock(&g_mtx);
    struct __GLXFBConfigRec *c = (struct __GLXFBConfigRec *)config;
    GlxDisplayState *ds = get_or_init_display_locked(dpy, c->screen);
    if (!ds) { pthread_mutex_unlock(&g_mtx); return 0; }

    EGLSurface surf = p_eglCreateWindowSurface(ds->edpy, c->egl_cfg, (uintptr_t)win, NULL);
    if (surf == EGL_NO_SURFACE) { pthread_mutex_unlock(&g_mtx); return 0; }

    GlxDrawableEntry *de = find_drawable_locked(dpy, (GLXDrawable)win);
    if (!de) de = alloc_drawable_locked();
    if (!de) {
        if (p_eglDestroySurface) p_eglDestroySurface(ds->edpy, surf);
        pthread_mutex_unlock(&g_mtx);
        return 0;
    }
    memset(de, 0, sizeof(*de));
    de->in_use        = 1;
    de->dpy           = dpy;
    de->edpy          = ds->edpy;
    de->xid           = (GLXDrawable)win;
    de->real_win      = win;
    de->is_pbuffer    = 0;
    de->egl_cfg       = c->egl_cfg;
    de->egl_surf      = surf;
    de->fbcfg_id      = c->egl_id;
    de->swap_interval = ds->swap_interval;
    pthread_mutex_unlock(&g_mtx);
    return (GLXWindow)win;
}

static void impl_glXDestroyWindow(Display *dpy, GLXWindow win) {
    pthread_mutex_lock(&g_mtx);
    GlxDrawableEntry *de = find_drawable_locked(dpy, (GLXDrawable)win);
    if (de) {
        if (de->egl_surf != EGL_NO_SURFACE && p_eglDestroySurface) {
            p_eglDestroySurface(de->edpy, de->egl_surf);
        }
        memset(de, 0, sizeof(*de));
    }
    pthread_mutex_unlock(&g_mtx);
}

static GLXPbuffer impl_glXCreatePbuffer(Display *dpy, GLXFBConfig config, const int *attrib_list) {
    if (!dpy || !config || !p_eglCreatePbufferSurface) return 0;
    pthread_mutex_lock(&g_mtx);
    struct __GLXFBConfigRec *c = (struct __GLXFBConfigRec *)config;
    GlxDisplayState *ds = get_or_init_display_locked(dpy, c->screen);
    if (!ds) { pthread_mutex_unlock(&g_mtx); return 0; }

    int w = 1, h = 1, largest = 0;
    if (attrib_list) {
        for (int i = 0; attrib_list[i] != 0; i += 2) {
            if (attrib_list[i] == GLX_PBUFFER_WIDTH)       w = attrib_list[i + 1];
            else if (attrib_list[i] == GLX_PBUFFER_HEIGHT) h = attrib_list[i + 1];
            else if (attrib_list[i] == GLX_LARGEST_PBUFFER) largest = attrib_list[i + 1];
        }
    }
    if (w < 1) w = 1;
    if (h < 1) h = 1;
    EGLint eattrs[] = { EGL_WIDTH, w, EGL_HEIGHT, h, EGL_LARGEST_PBUFFER, largest ? EGL_TRUE : EGL_FALSE, EGL_NONE };
    EGLSurface surf = p_eglCreatePbufferSurface(ds->edpy, c->egl_cfg, eattrs);
    if (surf == EGL_NO_SURFACE) { pthread_mutex_unlock(&g_mtx); return 0; }

    GlxDrawableEntry *de = alloc_drawable_locked();
    if (!de) {
        if (p_eglDestroySurface) p_eglDestroySurface(ds->edpy, surf);
        pthread_mutex_unlock(&g_mtx);
        return 0;
    }
    XID xid = g_next_fake_xid++;
    memset(de, 0, sizeof(*de));
    de->in_use     = 1;
    de->dpy        = dpy;
    de->edpy       = ds->edpy;
    de->xid        = xid;
    de->real_win   = 0;
    de->is_pbuffer = 1;
    de->egl_cfg    = c->egl_cfg;
    de->egl_surf   = surf;
    de->fbcfg_id   = c->egl_id;
    de->width      = (unsigned int)w;
    de->height     = (unsigned int)h;
    pthread_mutex_unlock(&g_mtx);
    return (GLXPbuffer)xid;
}

static void impl_glXDestroyPbuffer(Display *dpy, GLXPbuffer pbuf) {
    impl_glXDestroyWindow(dpy, (GLXWindow)pbuf);
}

static GLXPixmap impl_glXCreatePixmap(Display *dpy, GLXFBConfig config, Pixmap pixmap, const int *attrib_list) {
    (void)pixmap; (void)attrib_list;
    const int pb_attrs[] = { GLX_PBUFFER_WIDTH, 256, GLX_PBUFFER_HEIGHT, 256, 0 };
    return (GLXPixmap)impl_glXCreatePbuffer(dpy, config, pb_attrs);
}

static void impl_glXDestroyPixmap(Display *dpy, GLXPixmap pixmap) {
    impl_glXDestroyWindow(dpy, (GLXWindow)pixmap);
}

static GLXPixmap impl_glXCreateGLXPixmap(Display *dpy, XVisualInfo *vis, Pixmap pixmap) {
    if (!dpy || !vis) return 0;
    pthread_mutex_lock(&g_mtx);
    GlxDisplayState *ds = get_or_init_display_locked(dpy, vis->screen);
    struct __GLXFBConfigRec *cfg = (ds && ds->num_configs > 0) ? &ds->configs[0] : NULL;
    pthread_mutex_unlock(&g_mtx);
    return cfg ? impl_glXCreatePixmap(dpy, cfg, pixmap, NULL) : 0;
}

static void impl_glXDestroyGLXPixmap(Display *dpy, GLXPixmap pix) {
    impl_glXDestroyWindow(dpy, (GLXWindow)pix);
}

static void impl_glXQueryDrawable(Display *dpy, GLXDrawable draw, int attribute, unsigned int *value) {
    if (!value) return;
    *value = 0;
    pthread_mutex_lock(&g_mtx);
    GlxDrawableEntry *de = find_drawable_locked(dpy, draw);
    if (attribute == GLX_WIDTH || attribute == GLX_HEIGHT) {
        if (de && de->egl_surf != EGL_NO_SURFACE && p_eglQuerySurface) {
            EGLint v = 0;
            if (p_eglQuerySurface(de->edpy, de->egl_surf,
                                  (attribute == GLX_WIDTH) ? EGL_WIDTH : EGL_HEIGHT, &v) && v > 0) {
                *value = (unsigned int)v;
                pthread_mutex_unlock(&g_mtx);
                return;
            }
        }
        if (dpy && draw != 0 && p_XGetWindowAttributes) {
            XWindowAttributes attr;
            if (p_XGetWindowAttributes(dpy, (Window)draw, &attr)) {
                *value = (unsigned int)((attribute == GLX_WIDTH) ? attr.width : attr.height);
            }
        }
    } else if (attribute == GLX_PRESERVED_CONTENTS) {
        *value = 1u;
    } else if (attribute == GLX_FBCONFIG_ID) {
        *value = de ? (unsigned int)de->fbcfg_id : 1u;
    } else if (attribute == GLX_EVENT_MASK) {
        *value = de ? (unsigned int)de->event_mask : 0u;
    } else if (attribute == GLX_SWAP_INTERVAL_EXT) {
        *value = de ? (unsigned int)de->swap_interval : 1u;
    } else if (attribute == GLX_MAX_SWAP_INTERVAL_EXT) {
        *value = 1u;
    }
    pthread_mutex_unlock(&g_mtx);
}

static void impl_glXSelectEvent(Display *dpy, GLXDrawable draw, unsigned long event_mask) {
    pthread_mutex_lock(&g_mtx);
    GlxDrawableEntry *de = find_drawable_locked(dpy, draw);
    if (de) de->event_mask = event_mask;
    pthread_mutex_unlock(&g_mtx);
}

static void impl_glXGetSelectedEvent(Display *dpy, GLXDrawable draw, unsigned long *event_mask) {
    if (!event_mask) return;
    pthread_mutex_lock(&g_mtx);
    GlxDrawableEntry *de = find_drawable_locked(dpy, draw);
    *event_mask = de ? de->event_mask : 0ul;
    pthread_mutex_unlock(&g_mtx);
}

static void impl_glXWaitGL(void) {
    if (p_eglWaitGL) p_eglWaitGL();
}

static void impl_glXWaitX(void) {
    if (p_eglWaitNative) p_eglWaitNative(0x305B /* EGL_CORE_NATIVE_ENGINE */);
}

static void impl_glXUseXFont(Font font, int first, int count, int list_base) {
    (void)font; (void)first; (void)count; (void)list_base;
}

static const char *impl_glXQueryServerString(Display *dpy, int screen, int name) {
    (void)dpy; (void)screen;
    switch (name) {
        case GLX_VENDOR:     return "EntropicLinux GLX-EGL Bridge (Mesa)";
        case GLX_VERSION:    return "1.4";
        case GLX_EXTENSIONS: return k_glx_extensions;
        default:             return NULL;
    }
}

static const char *impl_glXGetClientString(Display *dpy, int name) {
    return impl_glXQueryServerString(dpy, 0, name);
}

static const char *impl_glXQueryExtensionsString(Display *dpy, int screen) {
    (void)dpy; (void)screen;
    return k_glx_extensions;
}

static GLXContext impl_glXImportContextEXT(Display *dpy, GLXContextID contextID) {
    (void)dpy; (void)contextID;
    return NULL;
}

static void impl_glXFreeContextEXT(Display *dpy, GLXContext ctx) {
    (void)dpy; (void)ctx;
}

static void impl_glXSwapIntervalEXT(Display *dpy, GLXDrawable drawable, int interval) {
    pthread_mutex_lock(&g_mtx);
    GlxDrawableEntry *de = find_drawable_locked(dpy, drawable);
    if (de) {
        de->swap_interval = interval;
        if (p_eglSwapInterval) p_eglSwapInterval(de->edpy, interval);
    } else if (dpy) {
        GlxDisplayState *ds = get_or_init_display_locked(dpy, DefaultScreen(dpy));
        if (ds) {
            ds->swap_interval = interval;
            if (p_eglSwapInterval) p_eglSwapInterval(ds->edpy, interval);
        }
    }
    pthread_mutex_unlock(&g_mtx);
}

static int impl_glXSwapIntervalMESA(unsigned int interval) {
    pthread_mutex_lock(&g_mtx);
    for (int i = 0; i < MAX_GLX_DISPLAYS; i++) {
        if (g_displays[i].in_use) {
            g_displays[i].swap_interval = (int)interval;
            if (p_eglSwapInterval) p_eglSwapInterval(g_displays[i].edpy, (EGLint)interval);
        }
    }
    pthread_mutex_unlock(&g_mtx);
    return 0;
}

static int impl_glXSwapIntervalSGI(int interval) {
    if (interval <= 0) return GLX_BAD_VALUE;
    return impl_glXSwapIntervalMESA((unsigned int)interval);
}

static int impl_glXGetSwapIntervalMESA(void) {
    pthread_mutex_lock(&g_mtx);
    int v = (g_displays[0].in_use) ? g_displays[0].swap_interval : 1;
    pthread_mutex_unlock(&g_mtx);
    return v;
}

/* ==================== LIBGLVND DYNAMIC DISPATCHERS ==================== */
typedef GLXContext   (*PFN_createCtxAttribsARB)(Display *, GLXFBConfig, GLXContext, Bool, const int *);
typedef void         (*PFN_swapIntervalEXT)(Display *, GLXDrawable, int);
typedef int          (*PFN_swapIntervalMESA)(unsigned int);
typedef int          (*PFN_swapIntervalSGI)(int);
typedef int          (*PFN_getSwapIntervalMESA)(void);
typedef GLXFBConfig *(*PFN_chooseFBConfigSGIX)(Display *, int, int *, int *);
typedef int          (*PFN_getFBConfigAttribSGIX)(Display *, GLXFBConfig, int, int *);
typedef XVisualInfo *(*PFN_getVisualFromFBConfigSGIX)(Display *, GLXFBConfig);
typedef GLXContext   (*PFN_createCtxWithConfigSGIX)(Display *, GLXFBConfig, int, GLXContext, Bool);

static GLXContext disp_glXCreateContextAttribsARB(Display *dpy, GLXFBConfig config,
                                                  GLXContext share_context, Bool direct,
                                                  const int *attrib_list) {
    if (!g_exports || !dpy) return NULL;
    __GLXvendorInfo *dd = g_exports->vendorFromFBConfig(dpy, config);
    if (!dd) dd = g_exports->getDynDispatch(dpy, DefaultScreen(dpy));
    if (!dd) return NULL;
    PFN_createCtxAttribsARB fn = (PFN_createCtxAttribsARB)g_exports->fetchDispatchEntry(dd, g_idx_createContextAttribsARB);
    if (!fn) return NULL;
    GLXContext ret = fn(dpy, config, share_context, direct, attrib_list);
    if (ret) g_exports->addVendorContextMapping(dpy, ret, dd);
    return ret;
}

static void disp_glXSwapIntervalEXT(Display *dpy, GLXDrawable drawable, int interval) {
    if (!g_exports || !dpy) return;
    __GLXvendorInfo *dd = g_exports->vendorFromDrawable(dpy, drawable);
    if (!dd) dd = g_exports->getDynDispatch(dpy, DefaultScreen(dpy));
    if (!dd) return;
    PFN_swapIntervalEXT fn = (PFN_swapIntervalEXT)g_exports->fetchDispatchEntry(dd, g_idx_swapIntervalEXT);
    if (fn) fn(dpy, drawable, interval);
}

static int disp_glXSwapIntervalMESA(unsigned int interval) {
    if (!g_exports) return 0;
    __GLXvendorInfo *dd = g_exports->getCurrentDynDispatch();
    if (!dd) return 0;
    PFN_swapIntervalMESA fn = (PFN_swapIntervalMESA)g_exports->fetchDispatchEntry(dd, g_idx_swapIntervalMESA);
    return fn ? fn(interval) : 0;
}

static int disp_glXSwapIntervalSGI(int interval) {
    if (!g_exports) return 0;
    __GLXvendorInfo *dd = g_exports->getCurrentDynDispatch();
    if (!dd) return 0;
    PFN_swapIntervalSGI fn = (PFN_swapIntervalSGI)g_exports->fetchDispatchEntry(dd, g_idx_swapIntervalSGI);
    return fn ? fn(interval) : 0;
}

static int disp_glXGetSwapIntervalMESA(void) {
    if (!g_exports) return 1;
    __GLXvendorInfo *dd = g_exports->getCurrentDynDispatch();
    if (!dd) return 1;
    PFN_getSwapIntervalMESA fn = (PFN_getSwapIntervalMESA)g_exports->fetchDispatchEntry(dd, g_idx_getSwapIntervalMESA);
    return fn ? fn() : 1;
}

static GLXFBConfig *disp_glXChooseFBConfigSGIX(Display *dpy, int screen, int *attrib_list, int *nelements) {
    if (!g_exports || !dpy) return NULL;
    __GLXvendorInfo *dd = g_exports->getDynDispatch(dpy, screen);
    if (!dd) return NULL;
    PFN_chooseFBConfigSGIX fn = (PFN_chooseFBConfigSGIX)g_exports->fetchDispatchEntry(dd, g_idx_chooseFBConfigSGIX);
    if (!fn) return NULL;
    GLXFBConfig *ret = fn(dpy, screen, attrib_list, nelements);
    if (ret && nelements) {
        for (int i = 0; i < *nelements; i++) g_exports->addVendorFBConfigMapping(dpy, ret[i], dd);
    }
    return ret;
}

static int disp_glXGetFBConfigAttribSGIX(Display *dpy, GLXFBConfig config, int attribute, int *value) {
    if (!g_exports || !dpy) return GLX_BAD_ATTRIBUTE;
    __GLXvendorInfo *dd = g_exports->vendorFromFBConfig(dpy, config);
    if (!dd) return GLX_BAD_ATTRIBUTE;
    PFN_getFBConfigAttribSGIX fn = (PFN_getFBConfigAttribSGIX)g_exports->fetchDispatchEntry(dd, g_idx_getFBConfigAttribSGIX);
    return fn ? fn(dpy, config, attribute, value) : GLX_BAD_ATTRIBUTE;
}

static XVisualInfo *disp_glXGetVisualFromFBConfigSGIX(Display *dpy, GLXFBConfig config) {
    if (!g_exports || !dpy) return NULL;
    __GLXvendorInfo *dd = g_exports->vendorFromFBConfig(dpy, config);
    if (!dd) return NULL;
    PFN_getVisualFromFBConfigSGIX fn = (PFN_getVisualFromFBConfigSGIX)g_exports->fetchDispatchEntry(dd, g_idx_getVisualFromFBConfigSGIX);
    return fn ? fn(dpy, config) : NULL;
}

static GLXContext disp_glXCreateContextWithConfigSGIX(Display *dpy, GLXFBConfig config,
                                                      int render_type, GLXContext share_list, Bool direct) {
    if (!g_exports || !dpy) return NULL;
    __GLXvendorInfo *dd = g_exports->vendorFromFBConfig(dpy, config);
    if (!dd) return NULL;
    PFN_createCtxWithConfigSGIX fn = (PFN_createCtxWithConfigSGIX)g_exports->fetchDispatchEntry(dd, g_idx_createCtxWithConfigSGIX);
    if (!fn) return NULL;
    GLXContext ret = fn(dpy, config, render_type, share_list, direct);
    if (ret) g_exports->addVendorContextMapping(dpy, ret, dd);
    return ret;
}

/* ==================== LIBGLVND PROC / DISPATCH TABLES ==================== */
static void *impl_getProcAddress(const GLubyte *procName) {
    if (!procName) return NULL;
    const char *n = (const char *)procName;

    if (strncmp(n, "glX", 3) == 0) {
        if (strcmp(n, "glXChooseVisual") == 0)              return (void *)impl_glXChooseVisual;
        if (strcmp(n, "glXCopyContext") == 0)               return (void *)impl_glXCopyContext;
        if (strcmp(n, "glXCreateContext") == 0)             return (void *)impl_glXCreateContext;
        if (strcmp(n, "glXCreateGLXPixmap") == 0)           return (void *)impl_glXCreateGLXPixmap;
        if (strcmp(n, "glXDestroyContext") == 0)            return (void *)impl_glXDestroyContext;
        if (strcmp(n, "glXDestroyGLXPixmap") == 0)          return (void *)impl_glXDestroyGLXPixmap;
        if (strcmp(n, "glXGetConfig") == 0)                 return (void *)impl_glXGetConfig;
        if (strcmp(n, "glXIsDirect") == 0)                  return (void *)impl_glXIsDirect;
        if (strcmp(n, "glXMakeCurrent") == 0)               return (void *)impl_glXMakeCurrent;
        if (strcmp(n, "glXSwapBuffers") == 0)               return (void *)impl_glXSwapBuffers;
        if (strcmp(n, "glXUseXFont") == 0)                  return (void *)impl_glXUseXFont;
        if (strcmp(n, "glXWaitGL") == 0)                    return (void *)impl_glXWaitGL;
        if (strcmp(n, "glXWaitX") == 0)                     return (void *)impl_glXWaitX;
        if (strcmp(n, "glXQueryServerString") == 0)         return (void *)impl_glXQueryServerString;
        if (strcmp(n, "glXGetClientString") == 0)           return (void *)impl_glXGetClientString;
        if (strcmp(n, "glXQueryExtensionsString") == 0)     return (void *)impl_glXQueryExtensionsString;
        if (strcmp(n, "glXChooseFBConfig") == 0)            return (void *)impl_glXChooseFBConfig;
        if (strcmp(n, "glXCreateNewContext") == 0)          return (void *)impl_glXCreateNewContext;
        if (strcmp(n, "glXCreatePbuffer") == 0)             return (void *)impl_glXCreatePbuffer;
        if (strcmp(n, "glXCreatePixmap") == 0)              return (void *)impl_glXCreatePixmap;
        if (strcmp(n, "glXCreateWindow") == 0)              return (void *)impl_glXCreateWindow;
        if (strcmp(n, "glXDestroyPbuffer") == 0)            return (void *)impl_glXDestroyPbuffer;
        if (strcmp(n, "glXDestroyPixmap") == 0)             return (void *)impl_glXDestroyPixmap;
        if (strcmp(n, "glXDestroyWindow") == 0)             return (void *)impl_glXDestroyWindow;
        if (strcmp(n, "glXGetFBConfigAttrib") == 0)         return (void *)impl_glXGetFBConfigAttrib;
        if (strcmp(n, "glXGetFBConfigs") == 0)              return (void *)impl_glXGetFBConfigs;
        if (strcmp(n, "glXGetSelectedEvent") == 0)          return (void *)impl_glXGetSelectedEvent;
        if (strcmp(n, "glXGetVisualFromFBConfig") == 0)     return (void *)impl_glXGetVisualFromFBConfig;
        if (strcmp(n, "glXMakeContextCurrent") == 0)        return (void *)impl_glXMakeContextCurrent;
        if (strcmp(n, "glXQueryContext") == 0)              return (void *)impl_glXQueryContext;
        if (strcmp(n, "glXQueryDrawable") == 0)             return (void *)impl_glXQueryDrawable;
        if (strcmp(n, "glXSelectEvent") == 0)               return (void *)impl_glXSelectEvent;
        if (strcmp(n, "glXImportContextEXT") == 0)          return (void *)impl_glXImportContextEXT;
        if (strcmp(n, "glXFreeContextEXT") == 0)            return (void *)impl_glXFreeContextEXT;
        if (strcmp(n, "glXCreateContextAttribsARB") == 0)   return (void *)impl_glXCreateContextAttribsARB;
        if (strcmp(n, "glXSwapIntervalEXT") == 0)           return (void *)impl_glXSwapIntervalEXT;
        if (strcmp(n, "glXSwapIntervalMESA") == 0)          return (void *)impl_glXSwapIntervalMESA;
        if (strcmp(n, "glXSwapIntervalSGI") == 0)           return (void *)impl_glXSwapIntervalSGI;
        if (strcmp(n, "glXGetSwapIntervalMESA") == 0)       return (void *)impl_glXGetSwapIntervalMESA;
        if (strcmp(n, "glXChooseFBConfigSGIX") == 0)        return (void *)impl_glXChooseFBConfig;
        if (strcmp(n, "glXGetFBConfigAttribSGIX") == 0)     return (void *)impl_glXGetFBConfigAttrib;
        if (strcmp(n, "glXGetVisualFromFBConfigSGIX") == 0) return (void *)impl_glXGetVisualFromFBConfig;
        if (strcmp(n, "glXCreateContextWithConfigSGIX") == 0) return (void *)impl_glXCreateNewContext;
        return NULL;
    }

    /* Core & extension OpenGL 4.6 symbols: forward straight to Mesa Turnip+Zink EGL ICD */
    pthread_mutex_lock(&g_mtx);
    int ready = ensure_egl_backend_locked();
    void *sym = (ready && g_egl_imp.getProcAddress) ? g_egl_imp.getProcAddress(n) : NULL;
    pthread_mutex_unlock(&g_mtx);
    return sym;
}

static void *impl_getDispatchAddress(const GLubyte *procName) {
    if (!procName) return NULL;
    const char *n = (const char *)procName;
    if (strcmp(n, "glXCreateContextAttribsARB") == 0)   return (void *)disp_glXCreateContextAttribsARB;
    if (strcmp(n, "glXSwapIntervalEXT") == 0)           return (void *)disp_glXSwapIntervalEXT;
    if (strcmp(n, "glXSwapIntervalMESA") == 0)          return (void *)disp_glXSwapIntervalMESA;
    if (strcmp(n, "glXSwapIntervalSGI") == 0)           return (void *)disp_glXSwapIntervalSGI;
    if (strcmp(n, "glXGetSwapIntervalMESA") == 0)       return (void *)disp_glXGetSwapIntervalMESA;
    if (strcmp(n, "glXChooseFBConfigSGIX") == 0)        return (void *)disp_glXChooseFBConfigSGIX;
    if (strcmp(n, "glXGetFBConfigAttribSGIX") == 0)     return (void *)disp_glXGetFBConfigAttribSGIX;
    if (strcmp(n, "glXGetVisualFromFBConfigSGIX") == 0) return (void *)disp_glXGetVisualFromFBConfigSGIX;
    if (strcmp(n, "glXCreateContextWithConfigSGIX") == 0) return (void *)disp_glXCreateContextWithConfigSGIX;
    return NULL;
}

static void impl_setDispatchIndex(const GLubyte *procName, int index) {
    if (!procName) return;
    const char *n = (const char *)procName;
    if (strcmp(n, "glXCreateContextAttribsARB") == 0)        g_idx_createContextAttribsARB = index;
    else if (strcmp(n, "glXSwapIntervalEXT") == 0)           g_idx_swapIntervalEXT = index;
    else if (strcmp(n, "glXSwapIntervalMESA") == 0)          g_idx_swapIntervalMESA = index;
    else if (strcmp(n, "glXSwapIntervalSGI") == 0)           g_idx_swapIntervalSGI = index;
    else if (strcmp(n, "glXGetSwapIntervalMESA") == 0)       g_idx_getSwapIntervalMESA = index;
    else if (strcmp(n, "glXChooseFBConfigSGIX") == 0)        g_idx_chooseFBConfigSGIX = index;
    else if (strcmp(n, "glXGetFBConfigAttribSGIX") == 0)     g_idx_getFBConfigAttribSGIX = index;
    else if (strcmp(n, "glXGetVisualFromFBConfigSGIX") == 0) g_idx_getVisualFromFBConfigSGIX = index;
    else if (strcmp(n, "glXCreateContextWithConfigSGIX") == 0) g_idx_createCtxWithConfigSGIX = index;
}

/* ==================== GLVND GLX VENDOR ENTRYPOINT ==================== */
__attribute__((visibility("default")))
Bool __glx_Main(uint32_t version, const __GLXapiExports *exports,
                __GLXvendorInfo *vendor, __GLXapiImports *imports) {
    if ((version >> 16) != 1u || !exports || !imports) return False;
    pthread_once(&g_init_once, init_mutex_once);
    pthread_mutex_lock(&g_mtx);
    g_exports = exports;
    g_vendor  = vendor;
    imports->isScreenSupported  = impl_isScreenSupported;
    imports->getProcAddress     = impl_getProcAddress;
    imports->getDispatchAddress = impl_getDispatchAddress;
    imports->setDispatchIndex   = impl_setDispatchIndex;
    imports->notifyError        = NULL;
    imports->isPatchSupported   = NULL;
    imports->initiatePatch      = NULL;
    imports->releasePatch       = NULL;
    imports->patchThreadAttach  = NULL;
    pthread_mutex_unlock(&g_mtx);
    return True;
}
