/* Stub android/native_window.h for host unit-test compilation of entropic_hwc.c. */
#ifndef _STUB_ANDROID_NATIVE_WINDOW_H
#define _STUB_ANDROID_NATIVE_WINDOW_H

#include <stdint.h>
#include <android/rect.h>

typedef struct ANativeWindow ANativeWindow;

typedef struct ANativeWindow_Buffer {
    int32_t  width;
    int32_t  height;
    int32_t  stride;
    int8_t   format;
    void    *bits;
    uint32_t reserved[6];
} ANativeWindow_Buffer;

void ANativeWindow_acquire(ANativeWindow *window);
void ANativeWindow_release(ANativeWindow *window);
int  ANativeWindow_setBuffersGeometry(ANativeWindow *window, int32_t width, int32_t height,
                                      int32_t format);
int  ANativeWindow_lock(ANativeWindow *window, ANativeWindow_Buffer *outBuffer,
                        ARect *inOutDirtyBounds);
int  ANativeWindow_unlockAndPost(ANativeWindow *window);

/* Frame-rate compatibility value passed to the (dlsym'd) frame-rate APIs. */
enum {
    ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_DEFAULT = 0,
};

#endif /* _STUB_ANDROID_NATIVE_WINDOW_H */
