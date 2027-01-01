/* Link-time stubs for the Android NDK symbols referenced by entropic_hwc.c.
 * Host unit tests never execute any of these paths — every stub aborts loudly
 * if reached, so an accidental call fails the test instead of passing silently. */
#include <android/hardware_buffer.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <android/surface_control.h>
#include <android/log.h>

#include <stdio.h>
#include <stdlib.h>

static void stub_reached(const char *sym) {
    fprintf(stderr, "UNIT-TEST-STUB: unexpectedly reached Android symbol %s\n", sym);
    abort();
}

#define STUB(ret, name, params) \
    ret name params { stub_reached(#name); return (ret)0; }
#define STUBV(name, params) \
    void name params { stub_reached(#name); }

STUB(int, AHardwareBuffer_allocate, (const AHardwareBuffer_Desc *d, AHardwareBuffer **o))
STUBV(AHardwareBuffer_acquire, (AHardwareBuffer *b))
STUBV(AHardwareBuffer_release, (AHardwareBuffer *b))
STUBV(AHardwareBuffer_describe, (AHardwareBuffer *b, AHardwareBuffer_Desc *d))
STUB(int, AHardwareBuffer_lock, (AHardwareBuffer *b, uint64_t u, int32_t f, const ARect *r, void **a))
STUB(int, AHardwareBuffer_lockPlanes, (AHardwareBuffer *b, uint64_t u, int32_t f, const ARect *r, AHardwareBuffer_Planes *p))
STUB(int, AHardwareBuffer_unlock, (AHardwareBuffer *b, int32_t *f))
STUB(int, AHardwareBuffer_isSupported, (const AHardwareBuffer_Desc *d))

STUBV(ANativeWindow_acquire, (ANativeWindow *w))
STUBV(ANativeWindow_release, (ANativeWindow *w))
STUB(int, ANativeWindow_setBuffersGeometry, (ANativeWindow *w, int32_t wd, int32_t h, int32_t f))
STUB(int, ANativeWindow_lock, (ANativeWindow *w, ANativeWindow_Buffer *b, ARect *r))
STUB(int, ANativeWindow_unlockAndPost, (ANativeWindow *w))
STUB(ANativeWindow *, ANativeWindow_fromSurface, (JNIEnv *e, jobject s))

STUB(ASurfaceControl *, ASurfaceControl_create, (ASurfaceControl *parent, const char *name))
STUB(ASurfaceControl *, ASurfaceControl_createFromWindow, (ANativeWindow *p, const char *n))
STUBV(ASurfaceControl_release, (ASurfaceControl *sc))

STUB(ASurfaceTransaction *, ASurfaceTransaction_create, (void))
STUBV(ASurfaceTransaction_delete, (ASurfaceTransaction *t))
STUBV(ASurfaceTransaction_apply, (ASurfaceTransaction *t))
STUBV(ASurfaceTransaction_reparent, (ASurfaceTransaction *t, ASurfaceControl *sc, ASurfaceControl *np))
STUBV(ASurfaceTransaction_setBuffer, (ASurfaceTransaction *t, ASurfaceControl *sc, AHardwareBuffer *b, int fd))
STUBV(ASurfaceTransaction_setBufferDataSpace, (ASurfaceTransaction *t, ASurfaceControl *sc, ADataSpace ds))
STUBV(ASurfaceTransaction_setBufferTransparency, (ASurfaceTransaction *t, ASurfaceControl *sc, int8_t tr))
STUBV(ASurfaceTransaction_setDamageRegion, (ASurfaceTransaction *t, ASurfaceControl *sc, const ARect *r, uint32_t n))
STUBV(ASurfaceTransaction_setGeometry, (ASurfaceTransaction *t, ASurfaceControl *sc, const ARect *src, const ARect *dst, int32_t x))
STUBV(ASurfaceTransaction_setVisibility, (ASurfaceTransaction *t, ASurfaceControl *sc, int8_t v))
STUBV(ASurfaceTransaction_setZOrder, (ASurfaceTransaction *t, ASurfaceControl *sc, int32_t z))
STUBV(ASurfaceTransaction_setOnComplete, (ASurfaceTransaction *t, void *ctx, ASurfaceTransaction_OnComplete fn))

STUB(int, ASurfaceTransactionStats_getPreviousReleaseFenceFd, (ASurfaceTransactionStats *s, ASurfaceControl *sc))

STUB(int, __android_log_print, (int prio, const char *tag, const char *fmt, ...))
