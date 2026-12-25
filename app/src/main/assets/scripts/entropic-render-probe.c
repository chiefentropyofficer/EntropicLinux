#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <X11/Xlib.h>
#include <X11/Xutil.h>

/* Minimal Khronos EGL / GL / GLX ABI — zero extra -dev headers required */
typedef void *EGLDisplay;
typedef void *EGLConfig;
typedef void *EGLSurface;
typedef void *EGLContext;
typedef unsigned int EGLBoolean;
typedef unsigned int EGLenum;
typedef int32_t EGLint;

#define EGL_FALSE                0
#define EGL_TRUE                 1
#define EGL_NO_DISPLAY           ((EGLDisplay)0)
#define EGL_NO_SURFACE           ((EGLSurface)0)
#define EGL_NO_CONTEXT           ((EGLContext)0)
#define EGL_NONE                 0x3038
#define EGL_RED_SIZE             0x3024
#define EGL_GREEN_SIZE           0x3023
#define EGL_BLUE_SIZE            0x3022
#define EGL_ALPHA_SIZE           0x3021
#define EGL_DEPTH_SIZE           0x3025
#define EGL_CONFIG_ID            0x3028
#define EGL_NATIVE_VISUAL_ID     0x302E
#define EGL_SURFACE_TYPE         0x3033
#define EGL_RENDERABLE_TYPE      0x3040
#define EGL_WINDOW_BIT           0x0004
#define EGL_OPENGL_ES2_BIT       0x0004
#define EGL_OPENGL_BIT           0x0008
#define EGL_OPENGL_ES_API        0x30A0
#define EGL_OPENGL_API           0x30A2
#define EGL_VENDOR               0x3053
#define EGL_VERSION              0x3054
#define EGL_CLIENT_APIS          0x308D
#define EGL_CONTEXT_CLIENT_VERSION 0x3098

#define GL_VENDOR                0x1F00
#define GL_RENDERER              0x1F01
#define GL_VERSION               0x1F02
#define GL_COLOR_BUFFER_BIT      0x00004000
#define GL_RGBA                  0x1908
#define GL_UNSIGNED_BYTE         0x1401

typedef EGLDisplay  (*PFN_eglGetDisplay)(void *);
typedef EGLBoolean  (*PFN_eglInitialize)(EGLDisplay, EGLint *, EGLint *);
typedef EGLBoolean  (*PFN_eglTerminate)(EGLDisplay);
typedef EGLBoolean  (*PFN_eglBindAPI)(EGLenum);
typedef EGLBoolean  (*PFN_eglChooseConfig)(EGLDisplay, const EGLint *, EGLConfig *, EGLint, EGLint *);
typedef EGLBoolean  (*PFN_eglGetConfigAttrib)(EGLDisplay, EGLConfig, EGLint, EGLint *);
typedef EGLSurface  (*PFN_eglCreateWindowSurface)(EGLDisplay, EGLConfig, uintptr_t, const EGLint *);
typedef EGLContext  (*PFN_eglCreateContext)(EGLDisplay, EGLConfig, EGLContext, const EGLint *);
typedef EGLBoolean  (*PFN_eglMakeCurrent)(EGLDisplay, EGLSurface, EGLSurface, EGLContext);
typedef EGLBoolean  (*PFN_eglSwapBuffers)(EGLDisplay, EGLSurface);
typedef EGLBoolean  (*PFN_eglDestroySurface)(EGLDisplay, EGLSurface);
typedef EGLBoolean  (*PFN_eglDestroyContext)(EGLDisplay, EGLContext);
typedef EGLint      (*PFN_eglGetError)(void);
typedef const char *(*PFN_eglQueryString)(EGLDisplay, EGLint);
typedef void *      (*PFN_eglGetProcAddress)(const char *);

typedef const unsigned char *(*PFN_glGetString)(unsigned int);
typedef unsigned int (*PFN_glGetError)(void);
typedef void (*PFN_glViewport)(int, int, int, int);
typedef void (*PFN_glClearColor)(float, float, float, float);
typedef void (*PFN_glClear)(unsigned int);
typedef void (*PFN_glFinish)(void);
typedef void (*PFN_glReadPixels)(int, int, int, int, unsigned int, unsigned int, void *);

/* Minimal GLX ABI */
typedef void *GLXFBConfig;
typedef void *GLXContext;
typedef XID   GLXDrawable;
#define GLX_RGBA_BIT         0x00000001
#define GLX_WINDOW_BIT       0x00000001
#define GLX_DRAWABLE_TYPE    0x8010
#define GLX_RENDER_TYPE      0x8011
#define GLX_RED_SIZE         8
#define GLX_GREEN_SIZE       9
#define GLX_BLUE_SIZE        10
#define GLX_DOUBLEBUFFER     5
#define GLX_RGBA_TYPE        0x8014

typedef GLXFBConfig *(*PFN_glXChooseFBConfig)(Display *, int, const int *, int *);
typedef XVisualInfo *(*PFN_glXGetVisualFromFBConfig)(Display *, GLXFBConfig);
typedef GLXContext   (*PFN_glXCreateNewContext)(Display *, GLXFBConfig, int, GLXContext, Bool);
typedef Bool         (*PFN_glXMakeCurrent)(Display *, GLXDrawable, GLXContext);
typedef void         (*PFN_glXSwapBuffers)(Display *, GLXDrawable);
typedef void         (*PFN_glXDestroyContext)(Display *, GLXContext);

static int g_xerr_count = 0;

static int on_x_error(Display *d, XErrorEvent *ev) {
    char msg[160] = {0};
    XGetErrorText(d, ev->error_code, msg, (int)sizeof(msg));
    g_xerr_count++;
    fprintf(stdout, "  [XERROR #%d] code=%u (%s) req=%u minor=%u res=0x%lx\n",
            g_xerr_count, (unsigned)ev->error_code, msg,
            (unsigned)ev->request_code, (unsigned)ev->minor_code, (unsigned long)ev->resourceid);
    fflush(stdout);
    return 0;
}

static unsigned long read_x11_pixel(Display *dpy, Drawable drw, int x, int y) {
    XSync(dpy, False);
    XImage *img = XGetImage(dpy, drw, x, y, 1, 1, AllPlanes, ZPixmap);
    if (!img) return 0xDEADBEEFul;
    unsigned long px = XGetPixel(img, 0, 0);
    XDestroyImage(img);
    return px;
}

static Window create_test_window(Display *dpy, int scr, Visual *vis, int depth, int x, int y, int w, int h) {
    Window root = RootWindow(dpy, scr);
    Colormap cmap = XCreateColormap(dpy, root, vis, AllocNone);
    XSetWindowAttributes swa;
    memset(&swa, 0, sizeof(swa));
    swa.colormap = cmap;
    swa.background_pixel = 0x00112233ul;
    swa.border_pixel = 0;
    swa.override_redirect = True; /* Bypass WM reparenting so coordinates & mapping are deterministic */
    Window win = XCreateWindow(dpy, root, x, y, (unsigned)w, (unsigned)h, 0, depth, InputOutput, vis,
                               CWColormap | CWBackPixel | CWBorderPixel | CWOverrideRedirect, &swa);
    XMapRaised(dpy, win);
    XSync(dpy, False);
    usleep(40000);
    return win;
}

static void dump_x11_info(Display *dpy) {
    int scr = DefaultScreen(dpy);
    Visual *defv = DefaultVisual(dpy, scr);
    printf("X11: display=%s screen=%d size=%dx%d default_depth=%d default_visual=0x%lx max_req=%ld ext_max_req=%ld\n",
           DisplayString(dpy), scr, DisplayWidth(dpy, scr), DisplayHeight(dpy, scr),
           DefaultDepth(dpy, scr), (unsigned long)XVisualIDFromVisual(defv),
           XMaxRequestSize(dpy), XExtendedMaxRequestSize(dpy));

    const char *exts[] = { "MIT-SHM", "GLX", "DRI3", "DRI2", "Present", "Composite", "DAMAGE", "XFIXES", "BIG-REQUESTS", NULL };
    printf("X11_EXTS:");
    for (int i = 0; exts[i]; i++) {
        int op = 0, ev = 0, er = 0;
        Bool ok = XQueryExtension(dpy, exts[i], &op, &ev, &er);
        printf(" %s=%d", exts[i], ok ? 1 : 0);
    }
    printf("\n");

    int nvis = 0;
    XVisualInfo tmpl;
    memset(&tmpl, 0, sizeof(tmpl));
    tmpl.screen = scr;
    XVisualInfo *vi = XGetVisualInfo(dpy, VisualScreenMask, &tmpl, &nvis);
    printf("X11_VISUALS count=%d:", nvis);
    for (int i = 0; i < nvis && i < 12; i++) {
        printf(" [id=0x%lx(%lu) depth=%d class=%d r=0x%lx g=0x%lx b=0x%lx]",
               (unsigned long)vi[i].visualid, (unsigned long)vi[i].visualid,
               vi[i].depth, vi[i].class, vi[i].red_mask, vi[i].green_mask, vi[i].blue_mask);
    }
    printf("\n");
    if (vi) XFree(vi);

    /* Control test: CPU XFillRectangle #00FF00 */
    Window win = create_test_window(dpy, scr, defv, DefaultDepth(dpy, scr), 40, 40, 160, 120);
    GC gc = XCreateGC(dpy, win, 0, NULL);
    XSetForeground(dpy, gc, 0x0000FF00ul);
    XFillRectangle(dpy, win, gc, 0, 0, 160, 120);
    XSync(dpy, False);
    unsigned long win_px = read_x11_pixel(dpy, win, 80, 60);
    unsigned long root_px = read_x11_pixel(dpy, RootWindow(dpy, scr), 40 + 80, 40 + 60);
    printf("CPU_CTRL_TEST expected=0x00ff00 win_px=0x%06lx root_px=0x%06lx xerr=%d\n",
           win_px & 0xFFFFFFul, root_px & 0xFFFFFFul, g_xerr_count);
    XFreeGC(dpy, gc);
    XDestroyWindow(dpy, win);
    XSync(dpy, False);
}

static void run_egl_test(Display *dpy, int use_gles) {
    g_xerr_count = 0;
    const char *mode = use_gles ? "EGL_GLES" : "EGL_GL";
    void *libegl = dlopen("libEGL.so.1", RTLD_NOW | RTLD_LOCAL);
    if (!libegl) libegl = dlopen("libEGL.so", RTLD_NOW | RTLD_LOCAL);
    if (!libegl) { printf("%s: FAIL dlopen(libEGL)=%s\n", mode, dlerror()); return; }

    PFN_eglGetDisplay          p_eglGetDisplay          = dlsym(libegl, "eglGetDisplay");
    PFN_eglInitialize          p_eglInitialize          = dlsym(libegl, "eglInitialize");
    PFN_eglTerminate           p_eglTerminate           = dlsym(libegl, "eglTerminate");
    PFN_eglBindAPI             p_eglBindAPI             = dlsym(libegl, "eglBindAPI");
    PFN_eglChooseConfig        p_eglChooseConfig        = dlsym(libegl, "eglChooseConfig");
    PFN_eglGetConfigAttrib     p_eglGetConfigAttrib     = dlsym(libegl, "eglGetConfigAttrib");
    PFN_eglCreateWindowSurface p_eglCreateWindowSurface = dlsym(libegl, "eglCreateWindowSurface");
    PFN_eglCreateContext       p_eglCreateContext       = dlsym(libegl, "eglCreateContext");
    PFN_eglMakeCurrent         p_eglMakeCurrent         = dlsym(libegl, "eglMakeCurrent");
    PFN_eglSwapBuffers         p_eglSwapBuffers         = dlsym(libegl, "eglSwapBuffers");
    PFN_eglDestroySurface      p_eglDestroySurface      = dlsym(libegl, "eglDestroySurface");
    PFN_eglDestroyContext      p_eglDestroyContext      = dlsym(libegl, "eglDestroyContext");
    PFN_eglGetError            p_eglGetError            = dlsym(libegl, "eglGetError");
    PFN_eglQueryString         p_eglQueryString         = dlsym(libegl, "eglQueryString");
    PFN_eglGetProcAddress      p_eglGetProcAddress      = dlsym(libegl, "eglGetProcAddress");

    EGLDisplay edpy = p_eglGetDisplay((void *)dpy);
    EGLint maj = 0, min = 0;
    if (edpy == EGL_NO_DISPLAY || !p_eglInitialize(edpy, &maj, &min)) {
        printf("%s: FAIL eglInitialize err=0x%x\n", mode, p_eglGetError());
        dlclose(libegl);
        return;
    }
    printf("%s: EGL %d.%d vendor=[%s] apis=[%s]\n", mode, maj, min,
           p_eglQueryString(edpy, EGL_VENDOR) ?: "?",
           p_eglQueryString(edpy, EGL_CLIENT_APIS) ?: "?");

    if (!p_eglBindAPI(use_gles ? EGL_OPENGL_ES_API : EGL_OPENGL_API)) {
        printf("%s: FAIL eglBindAPI err=0x%x\n", mode, p_eglGetError());
        p_eglTerminate(edpy); dlclose(libegl); return;
    }

    EGLint cfg_attrs[] = {
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RENDERABLE_TYPE, use_gles ? EGL_OPENGL_ES2_BIT : EGL_OPENGL_BIT,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_NONE
    };
    EGLConfig cfg = NULL;
    EGLint ncfg = 0;
    if (!p_eglChooseConfig(edpy, cfg_attrs, &cfg, 1, &ncfg) || ncfg < 1) {
        printf("%s: FAIL eglChooseConfig n=%d err=0x%x\n", mode, ncfg, p_eglGetError());
        p_eglTerminate(edpy); dlclose(libegl); return;
    }

    EGLint cid = 0, nvid = 0, rs = 0, gs = 0, bs = 0, as = 0;
    p_eglGetConfigAttrib(edpy, cfg, EGL_CONFIG_ID, &cid);
    p_eglGetConfigAttrib(edpy, cfg, EGL_NATIVE_VISUAL_ID, &nvid);
    p_eglGetConfigAttrib(edpy, cfg, EGL_RED_SIZE, &rs);
    p_eglGetConfigAttrib(edpy, cfg, EGL_GREEN_SIZE, &gs);
    p_eglGetConfigAttrib(edpy, cfg, EGL_BLUE_SIZE, &bs);
    p_eglGetConfigAttrib(edpy, cfg, EGL_ALPHA_SIZE, &as);

    int scr = DefaultScreen(dpy);
    Visual *vis = DefaultVisual(dpy, scr);
    int depth = DefaultDepth(dpy, scr);
    if (nvid != 0) {
        XVisualInfo tmpl;
        memset(&tmpl, 0, sizeof(tmpl));
        tmpl.visualid = (VisualID)nvid;
        int cnt = 0;
        XVisualInfo *vi = XGetVisualInfo(dpy, VisualIDMask, &tmpl, &cnt);
        if (vi && cnt > 0) { vis = vi[0].visual; depth = vi[0].depth; }
        if (vi) XFree(vi);
    }
    printf("%s: config=%d visual=0x%x(%d) depth=%d rgba=%d%d%d%d\n",
           mode, cid, nvid, nvid, depth, rs, gs, bs, as);

    Window win = create_test_window(dpy, scr, vis, depth, 60, 60, 320, 240);
    EGLSurface surf = p_eglCreateWindowSurface(edpy, cfg, (uintptr_t)win, NULL);
    if (surf == EGL_NO_SURFACE) {
        printf("%s: FAIL eglCreateWindowSurface err=0x%x xerr=%d\n", mode, p_eglGetError(), g_xerr_count);
        XDestroyWindow(dpy, win); p_eglTerminate(edpy); dlclose(libegl); return;
    }

    EGLint ctx_gles[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
    EGLContext ctx = p_eglCreateContext(edpy, cfg, EGL_NO_CONTEXT, use_gles ? ctx_gles : NULL);
    if (ctx == EGL_NO_CONTEXT || !p_eglMakeCurrent(edpy, surf, surf, ctx)) {
        printf("%s: FAIL eglCreateContext/MakeCurrent err=0x%x xerr=%d\n", mode, p_eglGetError(), g_xerr_count);
        p_eglDestroySurface(edpy, surf); XDestroyWindow(dpy, win); p_eglTerminate(edpy); dlclose(libegl); return;
    }

    void *libgl = dlopen(use_gles ? "libGLESv2.so.2" : "libGL.so.1", RTLD_NOW | RTLD_LOCAL);
    PFN_glGetString  p_glGetString  = (PFN_glGetString)(p_eglGetProcAddress("glGetString") ?: (libgl ? dlsym(libgl, "glGetString") : NULL));
    PFN_glGetError   p_glGetError   = (PFN_glGetError)(p_eglGetProcAddress("glGetError") ?: (libgl ? dlsym(libgl, "glGetError") : NULL));
    PFN_glViewport   p_glViewport   = (PFN_glViewport)(p_eglGetProcAddress("glViewport") ?: (libgl ? dlsym(libgl, "glViewport") : NULL));
    PFN_glClearColor p_glClearColor = (PFN_glClearColor)(p_eglGetProcAddress("glClearColor") ?: (libgl ? dlsym(libgl, "glClearColor") : NULL));
    PFN_glClear      p_glClear      = (PFN_glClear)(p_eglGetProcAddress("glClear") ?: (libgl ? dlsym(libgl, "glClear") : NULL));
    PFN_glFinish     p_glFinish     = (PFN_glFinish)(p_eglGetProcAddress("glFinish") ?: (libgl ? dlsym(libgl, "glFinish") : NULL));
    PFN_glReadPixels p_glReadPixels = (PFN_glReadPixels)(p_eglGetProcAddress("glReadPixels") ?: (libgl ? dlsym(libgl, "glReadPixels") : NULL));

    if (!p_glClearColor || !p_glClear || !p_glReadPixels) {
        printf("%s: FAIL missing GL procs\n", mode);
    } else {
        printf("%s: GL_RENDERER=[%s] GL_VERSION=[%s]\n", mode,
               p_glGetString ? (const char *)p_glGetString(GL_RENDERER) : "?",
               p_glGetString ? (const char *)p_glGetString(GL_VERSION) : "?");

        static const uint32_t egl_colors[3] = { 0xFF00FFul, 0x00FF00ul, 0xFF8000ul };
        for (int f = 1; f <= 3; f++) {
            uint32_t target = egl_colors[(f - 1) % 3];
            float cr = (float)((target >> 16) & 0xFFu) / 255.0f;
            float cg = (float)((target >> 8) & 0xFFu) / 255.0f;
            float cb = (float)(target & 0xFFu) / 255.0f;
            if (p_glViewport) p_glViewport(0, 0, 320, 240);
            p_glClearColor(cr, cg, cb, 1.0f);
            p_glClear(GL_COLOR_BUFFER_BIT);
            if (p_glFinish) p_glFinish();

            uint8_t gpu_px[4] = {0, 0, 0, 0};
            p_glReadPixels(160, 120, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, gpu_px);
            unsigned int gl_err = p_glGetError ? p_glGetError() : 0u;

            EGLBoolean sw_ok = p_eglSwapBuffers(edpy, surf);
            EGLint egl_err = p_eglGetError();
            XSync(dpy, False);
            usleep(50000);

            unsigned long win_px  = read_x11_pixel(dpy, win, 160, 120);
            unsigned long root_px = read_x11_pixel(dpy, RootWindow(dpy, scr), 60 + 160, 60 + 120);
            int gpu_ok = (abs((int)gpu_px[0] - (int)((target >> 16) & 0xFFu)) <= 2 &&
                          abs((int)gpu_px[1] - (int)((target >> 8) & 0xFFu)) <= 2 &&
                          abs((int)gpu_px[2] - (int)(target & 0xFFu)) <= 2);
            int x11_ok = ((win_px & 0xFFFFFFul) == target);
            const char *verdict = x11_ok ? "PASS_PIXEL_VISIBLE"
                                : (gpu_ok ? "FAIL_WSI_PRESENT_DROPPED" : "FAIL_GPU_RENDER");
            printf("%s: FRAME %d target=0x%06x swap=%u(eglErr=0x%x glErr=0x%x xerr=%d) GPU_RGBA=%02x%02x%02x%02x X11_WIN=0x%06lx X11_ROOT=0x%06lx %s\n",
                   mode, f, target, sw_ok, egl_err, gl_err, g_xerr_count,
                   gpu_px[0], gpu_px[1], gpu_px[2], gpu_px[3],
                   win_px & 0xFFFFFFul, root_px & 0xFFFFFFul, verdict);
        }
    }

    p_eglMakeCurrent(edpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    p_eglDestroyContext(edpy, ctx);
    p_eglDestroySurface(edpy, surf);
    XDestroyWindow(dpy, win);
    p_eglTerminate(edpy);
    if (libgl) dlclose(libgl);
    dlclose(libegl);
}

static void run_glx_test(Display *dpy) {
    g_xerr_count = 0;
    void *libglx = dlopen("libGLX.so.0", RTLD_NOW | RTLD_LOCAL);
    if (!libglx) libglx = dlopen("libGL.so.1", RTLD_NOW | RTLD_LOCAL);
    if (!libglx) { printf("GLX: FAIL dlopen=%s\n", dlerror()); return; }

    PFN_glXChooseFBConfig       p_choose = dlsym(libglx, "glXChooseFBConfig");
    PFN_glXGetVisualFromFBConfig p_vis   = dlsym(libglx, "glXGetVisualFromFBConfig");
    PFN_glXCreateNewContext     p_ctx    = dlsym(libglx, "glXCreateNewContext");
    PFN_glXMakeCurrent          p_make   = dlsym(libglx, "glXMakeCurrent");
    PFN_glXSwapBuffers          p_swap   = dlsym(libglx, "glXSwapBuffers");
    PFN_glXDestroyContext       p_dest   = dlsym(libglx, "glXDestroyContext");
    if (!p_choose || !p_vis || !p_ctx || !p_make || !p_swap) {
        printf("GLX: FAIL missing symbols\n"); dlclose(libglx); return;
    }

    int scr = DefaultScreen(dpy);
    int attrs[] = {
        GLX_DRAWABLE_TYPE, GLX_WINDOW_BIT,
        GLX_RENDER_TYPE, GLX_RGBA_BIT,
        GLX_RED_SIZE, 8, GLX_GREEN_SIZE, 8, GLX_BLUE_SIZE, 8,
        GLX_DOUBLEBUFFER, 1,
        None
    };
    int nfb = 0;
    GLXFBConfig *fbs = p_choose(dpy, scr, attrs, &nfb);
    if (!fbs || nfb < 1) {
        printf("GLX: FAIL glXChooseFBConfig returned n=%d xerr=%d\n", nfb, g_xerr_count);
        dlclose(libglx); return;
    }
    XVisualInfo *vi = p_vis(dpy, fbs[0]);
    if (!vi) {
        printf("GLX: FAIL glXGetVisualFromFBConfig=NULL (nfb=%d)\n", nfb);
        XFree(fbs); dlclose(libglx); return;
    }
    Window win = create_test_window(dpy, scr, vi->visual, vi->depth, 60, 60, 320, 240);
    GLXContext ctx = p_ctx(dpy, fbs[0], GLX_RGBA_TYPE, NULL, True);
    if (!ctx || !p_make(dpy, win, ctx)) {
        printf("GLX: FAIL CreateContext/MakeCurrent xerr=%d\n", g_xerr_count);
        XDestroyWindow(dpy, win); XFree(vi); XFree(fbs); dlclose(libglx); return;
    }

    void *libgl = dlopen("libGL.so.1", RTLD_NOW | RTLD_LOCAL);
    PFN_glGetString  p_glGetString  = libgl ? dlsym(libgl, "glGetString") : NULL;
    PFN_glClearColor p_glClearColor = libgl ? dlsym(libgl, "glClearColor") : NULL;
    PFN_glClear      p_glClear      = libgl ? dlsym(libgl, "glClear") : NULL;
    PFN_glFinish     p_glFinish     = libgl ? dlsym(libgl, "glFinish") : NULL;
    PFN_glReadPixels p_glReadPixels = libgl ? dlsym(libgl, "glReadPixels") : NULL;
    printf("GLX: nfb=%d visual=0x%lx depth=%d GL_RENDERER=[%s]\n",
           nfb, (unsigned long)vi->visualid, vi->depth,
           p_glGetString ? (const char *)p_glGetString(GL_RENDERER) : "?");

    if (p_glClearColor && p_glClear && p_glReadPixels) {
        static const uint32_t glx_colors[2] = { 0x00FFFFul, 0xFFFF00ul };
        for (int f = 1; f <= 2; f++) {
            uint32_t target = glx_colors[(f - 1) % 2];
            float cr = (float)((target >> 16) & 0xFFu) / 255.0f;
            float cg = (float)((target >> 8) & 0xFFu) / 255.0f;
            float cb = (float)(target & 0xFFu) / 255.0f;
            p_glClearColor(cr, cg, cb, 1.0f);
            p_glClear(GL_COLOR_BUFFER_BIT);
            if (p_glFinish) p_glFinish();
            uint8_t gpu_px[4] = {0, 0, 0, 0};
            p_glReadPixels(160, 120, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, gpu_px);
            p_swap(dpy, win);
            XSync(dpy, False);
            usleep(50000);
            unsigned long win_px = read_x11_pixel(dpy, win, 160, 120);
            int gpu_ok = (abs((int)gpu_px[0] - (int)((target >> 16) & 0xFFu)) <= 2 &&
                          abs((int)gpu_px[1] - (int)((target >> 8) & 0xFFu)) <= 2 &&
                          abs((int)gpu_px[2] - (int)(target & 0xFFu)) <= 2);
            int x11_ok = ((win_px & 0xFFFFFFul) == target);
            const char *verdict = x11_ok ? "PASS_PIXEL_VISIBLE"
                                : (gpu_ok ? "FAIL_WSI_PRESENT_DROPPED" : "FAIL_GPU_RENDER");
            printf("GLX: FRAME %d target=0x%06x xerr=%d GPU_RGBA=%02x%02x%02x%02x X11_WIN=0x%06lx %s\n",
                   f, target, g_xerr_count, gpu_px[0], gpu_px[1], gpu_px[2], gpu_px[3],
                   win_px & 0xFFFFFFul, verdict);
        }
    }
    p_make(dpy, None, NULL);
    p_dest(dpy, ctx);
    XDestroyWindow(dpy, win);
    XFree(vi);
    XFree(fbs);
    if (libgl) dlclose(libgl);
    dlclose(libglx);
}

int main(int argc, char **argv) {
    /* Hard kernel watchdog so a wedged GPU driver can never hang the host probe thread */
    alarm(15);
    const char *mode = (argc >= 2) ? argv[1] : "--all";
    XSetErrorHandler(on_x_error);
    Display *dpy = XOpenDisplay(NULL);
    if (!dpy) {
        printf("PROBE_ERR: XOpenDisplay(%s) failed\n", getenv("DISPLAY") ?: "(null)");
        return 1;
    }
    if (strcmp(mode, "--info") == 0 || strcmp(mode, "--all") == 0) dump_x11_info(dpy);
    if (strcmp(mode, "--egl") == 0 || strcmp(mode, "--all") == 0) run_egl_test(dpy, 0);
    if (strcmp(mode, "--egl-gles") == 0 || strcmp(mode, "--all") == 0) run_egl_test(dpy, 1);
    if (strcmp(mode, "--glx") == 0 || strcmp(mode, "--all") == 0) run_glx_test(dpy);
    XCloseDisplay(dpy);
    return 0;
}
