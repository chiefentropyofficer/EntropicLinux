/* Stub android/hardware_buffer.h for host unit-test compilation of entropic_hwc.c.
 * Declarations only (fields per the real NDK API used by entropic_hwc.c);
 * definitions live in hwc_stubs/stub_android.c and abort if ever reached. */
#ifndef _STUB_ANDROID_HARDWARE_BUFFER_H
#define _STUB_ANDROID_HARDWARE_BUFFER_H

#include <stdint.h>
#include <android/rect.h>

struct ANativeWindow;

typedef struct AHardwareBuffer AHardwareBuffer;

enum {
    AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM = 1,
    AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM = 2,
};

enum {
    AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE      = 1UL << 0,
    AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT       = 1UL << 1,
    AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN        = 1UL << 5,
    AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY       = 1UL << 11,
};

typedef struct AHardwareBuffer_Desc {
    uint32_t width;
    uint32_t height;
    uint32_t layers;
    uint32_t format;
    uint64_t usage;
    uint32_t stride;
    uint32_t rfu0;
    uint64_t rfu1;
} AHardwareBuffer_Desc;

typedef struct AHardwareBuffer_Plane {
    void    *data;
    uint32_t rowStride;
    uint32_t pixelStride;
} AHardwareBuffer_Plane;

typedef struct AHardwareBuffer_Planes {
    uint32_t planeCount;
    AHardwareBuffer_Plane planes[4];
} AHardwareBuffer_Planes;

int  AHardwareBuffer_allocate(const AHardwareBuffer_Desc *desc, AHardwareBuffer **outBuffer);
void AHardwareBuffer_acquire(AHardwareBuffer *buffer);
void AHardwareBuffer_release(AHardwareBuffer *buffer);
void AHardwareBuffer_describe(AHardwareBuffer *buffer, AHardwareBuffer_Desc *outDesc);
int  AHardwareBuffer_lock(AHardwareBuffer *buffer, uint64_t usage, int32_t fence,
                          const ARect *rect, void **outVirtualAddress);
int  AHardwareBuffer_lockPlanes(AHardwareBuffer *buffer, uint64_t usage, int32_t fence,
                                const ARect *rect, AHardwareBuffer_Planes *outPlanes);
int  AHardwareBuffer_unlock(AHardwareBuffer *buffer, int32_t *fence);
int  AHardwareBuffer_isSupported(const AHardwareBuffer_Desc *desc);

#endif /* _STUB_ANDROID_HARDWARE_BUFFER_H */
