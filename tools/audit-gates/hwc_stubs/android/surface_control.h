/* Stub android/surface_control.h for host unit-test compilation of entropic_hwc.c.
 * Declarations only; definitions abort in hwc_stubs/stub_android.c. Signatures
 * mirror the API-30 NDK surface actually used by the production code (the
 * post-30 entry points are dlsym'd by entropic_hwc.c itself). */
#ifndef _STUB_ANDROID_SURFACE_CONTROL_H
#define _STUB_ANDROID_SURFACE_CONTROL_H

#include <stdint.h>
#include <stddef.h>
#include <android/native_window.h>
#include <android/data_space.h>
#include <android/rect.h>

typedef struct ASurfaceControl ASurfaceControl;
typedef struct ASurfaceTransaction ASurfaceTransaction;
typedef struct ASurfaceTransactionStats ASurfaceTransactionStats;

enum {
    ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE = 0,
    ASURFACE_TRANSACTION_TRANSPARENCY_TRANSLUCENT = 2,
};

enum {
    ASURFACE_TRANSACTION_VISIBILITY_HIDE = 0,
    ASURFACE_TRANSACTION_VISIBILITY_SHOW = 1,
};

typedef void (*ASurfaceTransaction_OnComplete)(void *context,
                                               ASurfaceTransactionStats *stats);

ASurfaceControl     *ASurfaceControl_create(ASurfaceControl *parent, const char *debug_name);
ASurfaceControl     *ASurfaceControl_createFromWindow(ANativeWindow *parent, const char *debug_name);
void                 ASurfaceControl_release(ASurfaceControl *sc);

ASurfaceTransaction *ASurfaceTransaction_create(void);
void                 ASurfaceTransaction_delete(ASurfaceTransaction *transaction);
void                 ASurfaceTransaction_apply(ASurfaceTransaction *transaction);

void ASurfaceTransaction_reparent(ASurfaceTransaction *transaction, ASurfaceControl *sc,
                                  ASurfaceControl *newParent);
void ASurfaceTransaction_setBuffer(ASurfaceTransaction *transaction, ASurfaceControl *sc,
                                   AHardwareBuffer *buffer, int acquireFenceFd);
void ASurfaceTransaction_setBufferDataSpace(ASurfaceTransaction *transaction, ASurfaceControl *sc,
                                            ADataSpace dataSpace);
void ASurfaceTransaction_setBufferTransparency(ASurfaceTransaction *transaction, ASurfaceControl *sc,
                                               int8_t transparency);
void ASurfaceTransaction_setDamageRegion(ASurfaceTransaction *transaction, ASurfaceControl *sc,
                                         const ARect rects[], uint32_t rectCount);
void ASurfaceTransaction_setGeometry(ASurfaceTransaction *transaction, ASurfaceControl *sc,
                                     const ARect *src, const ARect *dst, int32_t transform);
void ASurfaceTransaction_setVisibility(ASurfaceTransaction *transaction, ASurfaceControl *sc,
                                       int8_t visibility);
void ASurfaceTransaction_setZOrder(ASurfaceTransaction *transaction, ASurfaceControl *sc,
                                   int32_t z);
void ASurfaceTransaction_setOnComplete(ASurfaceTransaction *transaction, void *context,
                                       ASurfaceTransaction_OnComplete func);

int ASurfaceTransactionStats_getPreviousReleaseFenceFd(ASurfaceTransactionStats *stats,
                                                       ASurfaceControl *sc);

#endif /* _STUB_ANDROID_SURFACE_CONTROL_H */
