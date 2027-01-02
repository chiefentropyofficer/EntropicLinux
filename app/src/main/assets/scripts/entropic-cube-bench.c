#define _GNU_SOURCE
/*
 * EntropicLinux Reductionist Hardware Probe & Persistent Fork-Isolated Micro-Kernel Bench
 * Zero external Vulkan/EGL/GL/X11 -dev headers required (pure Khronos/POSIX ABI via dlopen).
 * Compiles cleanly on glibc and musl: gcc -O2 -Wall -Wextra -o entropic-cube-bench entropic-cube-bench.c -ldl -lm
 *
 * Modes:
 *   --probe-silicon               : Tier P2 (KGSL/Mali/auxval/dma_heap/memfd) + Tier P3 (Vulkan limits) JSON
 *   --server <preview_rgba_path>  : Persistent stdin/stdout server forking 1ms isolated children for K1..K5
 *
 * Protocol in --server mode (one line per command):
 *   RUN <KERNEL_ID> <SEQ> [SET:K=V ...] [UNSET:K ...]
 *   QUIT
 */

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/auxv.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#ifndef AT_HWCAP
#define AT_HWCAP 16
#endif
#ifndef AT_HWCAP2
#define AT_HWCAP2 26
#endif
#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001u
#endif

#define PREVIEW_W 320
#define PREVIEW_H 180
#define PREVIEW_BYTES (PREVIEW_W * PREVIEW_H * 4)

/* ==================== KGSL / MALI / DMA_HEAP KERNEL ABI ==================== */

struct bench_kgsl_devinfo {
    unsigned int  device_id;
    unsigned int  chip_id;
    unsigned int  mmu_enabled;
    unsigned long gmem_gpubaseaddr;
    unsigned int  gpu_id;
    size_t        gmem_sizebytes;
};

struct bench_kgsl_device_getproperty {
    unsigned int type;
    void        *value;
    size_t       sizebytes;
};

struct bench_kgsl_gpuobj_alloc {
    uint64_t     size;
    uint64_t     flags;
    uint64_t     va_len;
    uint64_t     mmapsize;
    unsigned int id;
    unsigned int metadata_len;
    uint64_t     metadata;
};

struct bench_kgsl_gpuobj_free {
    uint64_t     flags;
    uint64_t     priv;
    unsigned int id;
    unsigned int type;
    unsigned int len;
    unsigned int __pad;
};

struct bench_kgsl_gpumem_alloc_id {
    unsigned int id;
    unsigned int flags;
    size_t       size;
    size_t       mmapsize;
    unsigned long gpuaddr;
    unsigned long __pad[2];
};

struct bench_kgsl_gpumem_free_id {
    unsigned int id;
    unsigned int __pad;
};

struct bench_dma_heap_alloc {
    uint64_t len;
    uint32_t fd;
    uint32_t fd_flags;
    uint64_t heap_flags;
};

struct bench_mali_version_check {
    uint16_t major;
    uint16_t minor;
};

#define BENCH_KGSL_IOC_TYPE                 0x09
#define BENCH_KGSL_PROP_DEVICE_INFO         0x01u
#define BENCH_IOCTL_KGSL_GETPROPERTY        _IOWR(BENCH_KGSL_IOC_TYPE, 0x02, struct bench_kgsl_device_getproperty)
#define BENCH_IOCTL_KGSL_GPUMEM_ALLOC_ID    _IOWR(BENCH_KGSL_IOC_TYPE, 0x34, struct bench_kgsl_gpumem_alloc_id)
#define BENCH_IOCTL_KGSL_GPUMEM_FREE_ID     _IOWR(BENCH_KGSL_IOC_TYPE, 0x35, struct bench_kgsl_gpumem_free_id)
#define BENCH_IOCTL_KGSL_GPUOBJ_ALLOC       _IOWR(BENCH_KGSL_IOC_TYPE, 0x45, struct bench_kgsl_gpuobj_alloc)
#define BENCH_IOCTL_KGSL_GPUOBJ_FREE        _IOW(BENCH_KGSL_IOC_TYPE,  0x46, struct bench_kgsl_gpuobj_free)
#define BENCH_DMA_HEAP_IOCTL_ALLOC          _IOWR('H', 0x0, struct bench_dma_heap_alloc)
#define BENCH_MALI_IOCTL_VERSION_CHECK      _IOWR(0x80, 0x00, struct bench_mali_version_check)

/* ==================== MINIMAL VULKAN 1.1/1.2 ABI ==================== */

typedef int32_t  VkResult;
typedef uint32_t VkFlags;
typedef uint32_t VkBool32;
typedef uint64_t VkDeviceSize;
typedef void    *VkInstance;
typedef void    *VkPhysicalDevice;
typedef void    *VkDevice;
typedef uint64_t VkImage;
typedef uint64_t VkDeviceMemory;
typedef void   (*PFN_vkVoidFunction)(void);

#define VK_SUCCESS 0
#define VK_INCOMPLETE 5 /* B3: spec value — a cap-clamped enumeration legally returns this */
#define VK_ERROR_INITIALIZATION_FAILED -3 /* R6-2: spec value — used by the K5 enum fallback */
#define VK_MAKE_VERSION(maj, min, pat) (((uint32_t)(maj) << 22) | ((uint32_t)(min) << 12) | (uint32_t)(pat))
#define VK_STRUCTURE_TYPE_APPLICATION_INFO 0
#define VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO 1
#define VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO 2
#define VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO 3
#define VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO 5
#define VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO 14
#define VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2 1000059001
#define VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES 1000094000
#define VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES 1000196000
#define VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO 1000072001
#define VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO 1000072002
#define VK_STRUCTURE_TYPE_MEMORY_GET_FD_INFO_KHR 1000074002

#define VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT 0x00000200u
#define VK_IMAGE_TYPE_2D 1
#define VK_FORMAT_B8G8R8A8_UNORM 44
#define VK_IMAGE_TILING_LINEAR 1
#define VK_IMAGE_USAGE_TRANSFER_SRC_BIT 0x00000001u
#define VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT 0x00000010u
#define VK_IMAGE_ASPECT_COLOR_BIT 0x00000001u
#define VK_SHARING_MODE_EXCLUSIVE 0
#define VK_IMAGE_LAYOUT_UNDEFINED 0
#define VK_SAMPLE_COUNT_1_BIT 1

typedef struct {
    int32_t     sType;
    const void *pNext;
    const char *pApplicationName;
    uint32_t    applicationVersion;
    const char *pEngineName;
    uint32_t    engineVersion;
    uint32_t    apiVersion;
} VkApplicationInfo;

typedef struct {
    int32_t                  sType;
    const void              *pNext;
    VkFlags                  flags;
    const VkApplicationInfo *pApplicationInfo;
    uint32_t                 enabledLayerCount;
    const char *const       *ppEnabledLayerNames;
    uint32_t                 enabledExtensionCount;
    const char *const       *ppEnabledExtensionNames;
} VkInstanceCreateInfo;

typedef struct {
    uint32_t apiVersion;
    uint32_t driverVersion;
    uint32_t vendorID;
    uint32_t deviceID;
    uint32_t deviceType;
    char     deviceName[256];
    uint8_t  pipelineCacheUUID[16];
    /* First fields of VkPhysicalDeviceLimits (Khronos spec) + padded tail for safety */
    uint32_t maxImageDimension1D;
    uint32_t maxImageDimension2D;
    uint32_t maxImageDimension3D;
    uint32_t maxImageDimensionCube;
    uint32_t maxImageArrayLayers;
    uint32_t maxTexelBufferElements;
    uint32_t maxUniformBufferRange;
    uint32_t maxStorageBufferRange;
    uint32_t maxPushConstantsSize;
    uint32_t maxMemoryAllocationCount;
    uint32_t maxSamplerAllocationCount;
    uint32_t _pad_lim0;
    uint64_t bufferImageGranularity;
    uint64_t sparseAddressSpaceSize;
    uint32_t maxBoundDescriptorSets;
    uint32_t maxPerStageDescriptorSamplers;
    uint32_t maxPerStageDescriptorUniformBuffers;
    uint32_t maxPerStageDescriptorStorageBuffers;
    uint32_t maxPerStageDescriptorSampledImages;
    uint32_t maxPerStageDescriptorStorageImages;
    uint32_t maxPerStageDescriptorInputAttachments;
    uint32_t maxPerStageResources;
    uint32_t maxDescriptorSetSamplers;
    uint32_t maxDescriptorSetUniformBuffers;
    uint32_t maxDescriptorSetUniformBuffersDynamic;
    uint32_t maxDescriptorSetStorageBuffers;
    uint32_t maxDescriptorSetStorageBuffersDynamic;
    uint32_t maxDescriptorSetSampledImages;
    uint32_t maxDescriptorSetStorageImages;
    uint32_t maxDescriptorSetInputAttachments;
    uint32_t maxVertexInputAttributes;
    uint32_t maxVertexInputBindings;
    uint32_t maxVertexInputAttributeOffset;
    uint32_t maxVertexInputBindingStride;
    uint32_t maxVertexOutputComponents;
    uint32_t maxTessellationGenerationLevel;
    uint32_t maxTessellationPatchSize;
    uint32_t maxTessellationControlPerVertexInputComponents;
    uint32_t maxTessellationControlPerVertexOutputComponents;
    uint32_t maxTessellationControlPerPatchOutputComponents;
    uint32_t maxTessellationControlTotalOutputComponents;
    uint32_t maxTessellationEvaluationInputComponents;
    uint32_t maxTessellationEvaluationOutputComponents;
    uint32_t maxGeometryShaderInvocations;
    uint32_t maxGeometryInputComponents;
    uint32_t maxGeometryOutputComponents;
    uint32_t maxGeometryOutputVertices;
    uint32_t maxGeometryTotalOutputComponents;
    uint32_t maxFragmentInputComponents;
    uint32_t maxFragmentOutputAttachments;
    uint32_t maxFragmentDualSrcAttachments;
    uint32_t maxFragmentCombinedOutputResources;
    uint32_t maxComputeSharedMemorySize;
    uint8_t  _rest[640];
} VkPhysicalDevicePropertiesPadded;

typedef struct {
    int32_t                          sType;
    void                            *pNext;
    VkPhysicalDevicePropertiesPadded properties;
} VkPhysicalDeviceProperties2Padded;

typedef struct {
    int32_t  sType;
    void    *pNext;
    uint32_t subgroupSize;
    VkFlags  supportedStages;
    VkFlags  supportedOperations;
    VkBool32 quadOperationsInAllStages;
} VkPhysicalDeviceSubgroupProperties;

typedef struct {
    int32_t  sType;
    void    *pNext;
    uint32_t driverID;
    char     driverName[256];
    char     driverInfo[256];
    uint8_t  conformanceVersion[4];
} VkPhysicalDeviceDriverProperties;

typedef struct {
    VkFlags  propertyFlags;
    uint32_t heapIndex;
} VkMemoryType;

typedef struct {
    VkDeviceSize size;
    VkFlags      flags;
} VkMemoryHeap;

typedef struct {
    uint32_t     memoryTypeCount;
    VkMemoryType memoryTypes[32];
    uint32_t     memoryHeapCount;
    VkMemoryHeap memoryHeaps[16];
} VkPhysicalDeviceMemoryProperties;

typedef struct {
    char     extensionName[256];
    uint32_t specVersion;
} VkExtensionProperties;

typedef struct {
    VkFlags  queueFlags;
    uint32_t queueCount;
    uint32_t timestampValidBits;
    uint32_t minImageTransferGranularity[3];
} VkQueueFamilyProperties;

typedef struct {
    int32_t      sType;
    const void  *pNext;
    VkFlags      flags;
    uint32_t     queueFamilyIndex;
    uint32_t     queueCount;
    const float *pQueuePriorities;
} VkDeviceQueueCreateInfo;

typedef struct {
    int32_t                        sType;
    const void                    *pNext;
    VkFlags                        flags;
    uint32_t                       queueCreateInfoCount;
    const VkDeviceQueueCreateInfo *pQueueCreateInfos;
    uint32_t                       enabledLayerCount;
    const char *const             *ppEnabledLayerNames;
    uint32_t                       enabledExtensionCount;
    const char *const             *ppEnabledExtensionNames;
    const void                    *pEnabledFeatures;
} VkDeviceCreateInfo;

typedef struct {
    int32_t     sType;
    const void *pNext;
    VkFlags     handleTypes;
} VkExternalMemoryImageCreateInfo;

typedef struct {
    int32_t     sType;
    const void *pNext;
    VkFlags     handleTypes;
} VkExportMemoryAllocateInfo;

typedef struct {
    int32_t         sType;
    const void     *pNext;
    VkFlags         flags;
    int32_t         imageType;
    int32_t         format;
    uint32_t        extent[3];
    uint32_t        mipLevels;
    uint32_t        arrayLayers;
    uint32_t        samples;
    int32_t         tiling;
    VkFlags         usage;
    int32_t         sharingMode;
    uint32_t        queueFamilyIndexCount;
    const uint32_t *pQueueFamilyIndices;
    int32_t         initialLayout;
} VkImageCreateInfo;

typedef struct {
    VkDeviceSize size;
    VkDeviceSize alignment;
    uint32_t     memoryTypeBits;
} VkMemoryRequirements;

typedef struct {
    VkFlags  aspectMask;
    uint32_t mipLevel;
    uint32_t arrayLayer;
} VkImageSubresource;

typedef struct {
    VkDeviceSize offset;
    VkDeviceSize size;
    VkDeviceSize rowPitch;
    VkDeviceSize arrayPitch;
    VkDeviceSize depthPitch;
} VkSubresourceLayout;

typedef struct {
    int32_t      sType;
    const void  *pNext;
    VkDeviceSize allocationSize;
    uint32_t     memoryTypeIndex;
} VkMemoryAllocateInfo;

typedef struct {
    int32_t        sType;
    const void    *pNext;
    VkDeviceMemory memory;
    VkFlags        handleType;
} VkMemoryGetFdInfoKHR;

typedef PFN_vkVoidFunction (*PFN_vkGetInstanceProcAddr)(VkInstance, const char *);
typedef PFN_vkVoidFunction (*PFN_vkGetDeviceProcAddr)(VkDevice, const char *);
typedef VkResult (*PFN_vkCreateInstance)(const VkInstanceCreateInfo *, const void *, VkInstance *);
typedef void     (*PFN_vkDestroyInstance)(VkInstance, const void *);
typedef VkResult (*PFN_vkEnumeratePhysicalDevices)(VkInstance, uint32_t *, VkPhysicalDevice *);
typedef void     (*PFN_vkGetPhysicalDeviceProperties)(VkPhysicalDevice, VkPhysicalDevicePropertiesPadded *);
typedef void     (*PFN_vkGetPhysicalDeviceProperties2)(VkPhysicalDevice, VkPhysicalDeviceProperties2Padded *);
typedef void     (*PFN_vkGetPhysicalDeviceMemoryProperties)(VkPhysicalDevice, VkPhysicalDeviceMemoryProperties *);
typedef void     (*PFN_vkGetPhysicalDeviceQueueFamilyProperties)(VkPhysicalDevice, uint32_t *, VkQueueFamilyProperties *);
typedef VkResult (*PFN_vkEnumerateDeviceExtensionProperties)(VkPhysicalDevice, const char *, uint32_t *, VkExtensionProperties *);
typedef VkResult (*PFN_vkCreateDevice)(VkPhysicalDevice, const VkDeviceCreateInfo *, const void *, VkDevice *);
typedef void     (*PFN_vkDestroyDevice)(VkDevice, const void *);
typedef VkResult (*PFN_vkCreateImage)(VkDevice, const VkImageCreateInfo *, const void *, VkImage *);
typedef void     (*PFN_vkDestroyImage)(VkDevice, VkImage, const void *);
typedef void     (*PFN_vkGetImageMemoryRequirements)(VkDevice, VkImage, VkMemoryRequirements *);
typedef void     (*PFN_vkGetImageSubresourceLayout)(VkDevice, VkImage, const VkImageSubresource *, VkSubresourceLayout *);
typedef VkResult (*PFN_vkAllocateMemory)(VkDevice, const VkMemoryAllocateInfo *, const void *, VkDeviceMemory *);
typedef void     (*PFN_vkFreeMemory)(VkDevice, VkDeviceMemory, const void *);
typedef VkResult (*PFN_vkBindImageMemory)(VkDevice, VkImage, VkDeviceMemory, VkDeviceSize);
typedef VkResult (*PFN_vkGetMemoryFdKHR)(VkDevice, const VkMemoryGetFdInfoKHR *, int *);

/* ==================== MINIMAL EGL / GLES 3.0 / X11 ABI ==================== */

typedef void        *EGLDisplay;
typedef void        *EGLConfig;
typedef void        *EGLSurface;
typedef void        *EGLContext;
typedef unsigned int EGLBoolean;
typedef unsigned int EGLenum;
typedef int32_t      EGLint;
typedef intptr_t     EGLAttrib;

#define EGL_FALSE                       0
#define EGL_TRUE                        1
#define EGL_NO_DISPLAY                  ((EGLDisplay)0)
#define EGL_NO_SURFACE                  ((EGLSurface)0)
#define EGL_NO_CONTEXT                  ((EGLContext)0)
#define EGL_DEFAULT_DISPLAY             ((void *)0)
#define EGL_NONE                        0x3038
#define EGL_RED_SIZE                    0x3024
#define EGL_GREEN_SIZE                  0x3023
#define EGL_BLUE_SIZE                   0x3022
#define EGL_ALPHA_SIZE                  0x3021
#define EGL_DEPTH_SIZE                  0x3025
#define EGL_SURFACE_TYPE                0x3033
#define EGL_RENDERABLE_TYPE             0x3040
#define EGL_PBUFFER_BIT                 0x0001
#define EGL_WINDOW_BIT                  0x0004
#define EGL_OPENGL_ES2_BIT              0x0004
#define EGL_OPENGL_ES3_BIT              0x0040
#define EGL_OPENGL_ES_API               0x30A0
#define EGL_WIDTH                       0x3057
#define EGL_HEIGHT                      0x3056
#define EGL_CONTEXT_CLIENT_VERSION      0x3098
#define EGL_PLATFORM_SURFACELESS_MESA   0x31DD

typedef uint32_t GLenum;
typedef uint32_t GLuint;
typedef int32_t  GLint;
typedef int32_t  GLsizei;
typedef uint8_t  GLboolean;
typedef uint32_t GLbitfield;
typedef intptr_t GLsizeiptr;
typedef intptr_t GLintptr;
typedef void    *GLsync;

#define GL_FALSE                        0
#define GL_TRUE                         1
#define GL_TRIANGLES                    0x0004
#define GL_TRIANGLE_STRIP               0x0005
#define GL_COLOR_BUFFER_BIT             0x00004000
#define GL_DEPTH_BUFFER_BIT             0x00000100
#define GL_STENCIL_BUFFER_BIT           0x00000400
#define GL_DEPTH_TEST                   0x0B71
#define GL_SCISSOR_TEST                 0x0C11
#define GL_BLEND                        0x0BE2
#define GL_SRC_ALPHA                    0x0302
#define GL_ONE_MINUS_SRC_ALPHA          0x0303
#define GL_VENDOR                       0x1F00
#define GL_RENDERER                     0x1F01
#define GL_VERSION                      0x1F02
#define GL_RGBA                         0x1908
#define GL_RGBA8                        0x8058
#define GL_DEPTH24_STENCIL8             0x88F0
#define GL_UNSIGNED_BYTE                0x1401
#define GL_FLOAT                        0x1406
#define GL_TEXTURE_2D                   0x0DE1
#define GL_TEXTURE0                     0x84C0
#define GL_TEXTURE_MIN_FILTER           0x2801
#define GL_TEXTURE_MAG_FILTER           0x2800
#define GL_TEXTURE_WRAP_S               0x2802
#define GL_TEXTURE_WRAP_T               0x2803
#define GL_NEAREST                      0x2600
#define GL_LINEAR                       0x2601
#define GL_CLAMP_TO_EDGE                0x812F
#define GL_FRAMEBUFFER                  0x8D40
#define GL_READ_FRAMEBUFFER             0x8CA8
#define GL_DRAW_FRAMEBUFFER             0x8CA9
#define GL_RENDERBUFFER                 0x8D41
#define GL_COLOR_ATTACHMENT0            0x8CE0
#define GL_COLOR_ATTACHMENT1            0x8CE1
#define GL_DEPTH_STENCIL_ATTACHMENT     0x821A
#define GL_FRAMEBUFFER_COMPLETE         0x8CD5
#define GL_ARRAY_BUFFER                 0x8892
#define GL_STATIC_DRAW                  0x88E4
#define GL_PIXEL_PACK_BUFFER            0x88EB
#define GL_STREAM_READ                  0x88E1
#define GL_MAP_READ_BIT                 0x0001
#define GL_PACK_ALIGNMENT               0x0D05
#define GL_VERTEX_SHADER                0x8B31
#define GL_FRAGMENT_SHADER              0x8B30
#define GL_COMPILE_STATUS               0x8B81
#define GL_LINK_STATUS                  0x8B82
#define GL_SYNC_GPU_COMMANDS_COMPLETE   0x9117
#define GL_SYNC_FLUSH_COMMANDS_BIT      0x00000001

typedef EGLDisplay  (*PFN_eglGetDisplay)(void *);
typedef EGLDisplay  (*PFN_eglGetPlatformDisplay)(EGLenum, void *, const EGLAttrib *);
typedef EGLBoolean  (*PFN_eglInitialize)(EGLDisplay, EGLint *, EGLint *);
typedef EGLBoolean  (*PFN_eglTerminate)(EGLDisplay);
typedef EGLBoolean  (*PFN_eglBindAPI)(EGLenum);
typedef EGLBoolean  (*PFN_eglChooseConfig)(EGLDisplay, const EGLint *, EGLConfig *, EGLint, EGLint *);
typedef EGLSurface  (*PFN_eglCreatePbufferSurface)(EGLDisplay, EGLConfig, const EGLint *);
typedef EGLSurface  (*PFN_eglCreateWindowSurface)(EGLDisplay, EGLConfig, uintptr_t, const EGLint *);
typedef EGLContext  (*PFN_eglCreateContext)(EGLDisplay, EGLConfig, EGLContext, const EGLint *);
typedef EGLBoolean  (*PFN_eglMakeCurrent)(EGLDisplay, EGLSurface, EGLSurface, EGLContext);
typedef EGLBoolean  (*PFN_eglSwapBuffers)(EGLDisplay, EGLSurface);
typedef EGLBoolean  (*PFN_eglDestroySurface)(EGLDisplay, EGLSurface);
typedef EGLBoolean  (*PFN_eglDestroyContext)(EGLDisplay, EGLContext);
typedef void       *(*PFN_eglGetProcAddress)(const char *);

/* Minimal X11 dlopen ABI (zero libx11-dev headers required) */
typedef void         XDisplay;
typedef unsigned long XWindow;
typedef unsigned long XColormap;
typedef unsigned long XVisualID;
typedef struct {
    void         *ext_data;
    XVisualID     visualid;
    int           c_class;
    unsigned long red_mask, green_mask, blue_mask;
    int           bits_per_rgb;
    int           map_entries;
} XVisualMin;
typedef struct {
    unsigned long background_pixmap;
    unsigned long background_pixel;
    unsigned long border_pixmap;
    unsigned long border_pixel;
    int           bit_gravity;
    int           win_gravity;
    int           backing_store;
    unsigned long backing_planes;
    unsigned long backing_pixel;
    int           save_under;
    long          event_mask;
    long          do_not_propagate_mask;
    int           override_redirect;
    XColormap     colormap;
    unsigned long cursor;
} XSetWindowAttributesMin;
typedef struct {
    int width, height;
    int xoffset;
    int format;
    char *data;
    int byte_order;
    int bitmap_unit;
    int bitmap_bit_order;
    int bitmap_pad;
    int depth;
    int bytes_per_line;
    int bits_per_pixel;
    unsigned long red_mask, green_mask, blue_mask;
    void *obdata;
    struct {
        void *create_image;
        int (*destroy_image)(void *);
        unsigned long (*get_pixel)(void *, int, int);
        int (*put_pixel)(void *, int, int, unsigned long);
        void *sub_image;
        void *add_pixel;
    } f;
} XImageMin;

typedef XDisplay *(*PFN_XOpenDisplay)(const char *);
typedef int       (*PFN_XCloseDisplay)(XDisplay *);
typedef int       (*PFN_XDefaultScreen)(XDisplay *);
typedef XWindow   (*PFN_XRootWindow)(XDisplay *, int);
typedef XVisualMin *(*PFN_XDefaultVisual)(XDisplay *, int);
typedef int       (*PFN_XDefaultDepth)(XDisplay *, int);
typedef XColormap (*PFN_XCreateColormap)(XDisplay *, XWindow, XVisualMin *, int);
typedef XWindow   (*PFN_XCreateWindow)(XDisplay *, XWindow, int, int, unsigned int, unsigned int,
                                       unsigned int, int, unsigned int, XVisualMin *,
                                       unsigned long, XSetWindowAttributesMin *);
typedef int       (*PFN_XMapRaised)(XDisplay *, XWindow);
typedef int       (*PFN_XDestroyWindow)(XDisplay *, XWindow);
typedef int       (*PFN_XFreeColormap)(XDisplay *, XColormap);
typedef int       (*PFN_XSync)(XDisplay *, int);
typedef XImageMin *(*PFN_XGetImage)(XDisplay *, XWindow, int, int, unsigned int, unsigned int,
                                    unsigned long, int);

/* ==================== HELPERS ==================== */

static uint64_t now_us(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000ull + (uint64_t)(ts.tv_nsec / 1000ull);
}

static uint32_t fnv1a_32(const uint8_t *data, size_t len) {
    uint32_t h = 2166136261u;
    for (size_t i = 0; i < len; i++) {
        h ^= (uint32_t)data[i];
        h *= 16777619u;
    }
    return h;
}

static void json_escape(const char *src, char *dst, size_t cap) {
    size_t j = 0;
    if (!src) { if (cap > 0) dst[0] = '\0'; return; }
    for (size_t i = 0; src[i] && j + 2 < cap; i++) {
        unsigned char c = (unsigned char)src[i];
        if (c == '"' || c == '\\') { dst[j++] = '\\'; dst[j++] = (char)c; }
        else if (c == '\n' || c == '\r' || c == '\t') { dst[j++] = ' '; }
        else if (c >= 32 && c < 127) { dst[j++] = (char)c; }
    }
    if (cap > 0) dst[j] = '\0';
}

static void read_small_sysfs(const char *path, char *out, size_t cap) {
    if (cap == 0) return;
    out[0] = '\0';
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return;
    ssize_t n = read(fd, out, cap - 1);
    close(fd);
    if (n <= 0) { out[0] = '\0'; return; }
    out[n] = '\0';
    while (n > 0 && (out[n - 1] == '\n' || out[n - 1] == '\r' || out[n - 1] == ' ')) {
        out[--n] = '\0';
    }
}

static int write_preview_rgba(const char *path, const uint8_t *rgba_bottom_up, int flip_y) {
    if (!path || !path[0] || !rgba_bottom_up) return 0;
    char tmp[320];
    snprintf(tmp, sizeof(tmp), "%s.tmp.%d", path, (int)getpid());
    int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return 0;
    const size_t row_bytes = PREVIEW_W * 4;
    int ok = 1;
    if (flip_y) {
        for (int y = PREVIEW_H - 1; y >= 0; y--) {
            ssize_t w = write(fd, rgba_bottom_up + (size_t)y * row_bytes, row_bytes);
            if (w != (ssize_t)row_bytes) { ok = 0; break; }
        }
    } else {
        size_t off = 0;
        while (off < PREVIEW_BYTES) {
            ssize_t w = write(fd, rgba_bottom_up + off, PREVIEW_BYTES - off);
            if (w <= 0) { ok = 0; break; }
            off += (size_t)w;
        }
    }
    close(fd);
    if (ok) {
        if (rename(tmp, path) != 0) { unlink(tmp); return 0; }
        chmod(path, 0644);
        return 1;
    }
    unlink(tmp);
    return 0;
}

static void draw_preview_fail_pattern(const char *path, uint8_t r, uint8_t g, uint8_t b) {
    uint8_t *buf = (uint8_t *)malloc(PREVIEW_BYTES);
    if (!buf) return;
    for (int y = 0; y < PREVIEW_H; y++) {
        for (int x = 0; x < PREVIEW_W; x++) {
            int diag = (((x + y) / 12) & 1);
            size_t o = ((size_t)y * PREVIEW_W + (size_t)x) * 4u;
            buf[o + 0] = diag ? r : 14u;
            buf[o + 1] = diag ? g : 18u;
            buf[o + 2] = diag ? b : 26u;
            buf[o + 3] = 255u;
        }
    }
    write_preview_rgba(path, buf, 0);
    free(buf);
}

/* ==================== TIER P2 + P3 SILICON PROBE ==================== */

static int cmd_probe_silicon(void) {
    unsigned long hwcap  = getauxval(AT_HWCAP);
    unsigned long hwcap2 = getauxval(AT_HWCAP2);
    long page_size = sysconf(_SC_PAGESIZE);
    if (page_size <= 0) page_size = 4096;

    /* Live memfd_create test */
    int memfd_ok = 0;
#ifdef __NR_memfd_create
    int mfd = (int)syscall(__NR_memfd_create, "entropic_probe", MFD_CLOEXEC);
    if (mfd >= 0) { memfd_ok = 1; close(mfd); }
#endif

    /* Live /dev/dma_heap/system test */
    int dma_heap_ok = 0;
    int dhfd = open("/dev/dma_heap/system", O_RDWR | O_CLOEXEC);
    if (dhfd >= 0) {
        struct bench_dma_heap_alloc dha;
        memset(&dha, 0, sizeof(dha));
        dha.len = 4096u;
        dha.fd_flags = O_RDWR | O_CLOEXEC;
        if (ioctl(dhfd, BENCH_DMA_HEAP_IOCTL_ALLOC, &dha) == 0 && (int)dha.fd >= 0) {
            dma_heap_ok = 1;
            close((int)dha.fd);
        }
        close(dhfd);
    }

    /* Direct /dev/kgsl-3d0 ABI probe */
    const char *kmd_bus = "none";
    int kmd_alloc_ok = 0;
    int kmd_alloc_errno = 0;
    int kmd_legacy_only = 0;
    uint32_t chip_id = 0, gpu_id = 0, mmu_enabled = 0;
    uint64_t gmem_bytes = 0;
    char sysfs_model[96] = {0};
    char sysfs_maxclk[32] = {0};
    uint32_t mali_major = 0, mali_minor = 0;

    int kfd = open("/dev/kgsl-3d0", O_RDWR | O_CLOEXEC);
    if (kfd >= 0) {
        kmd_bus = "kgsl";
        struct bench_kgsl_devinfo di;
        memset(&di, 0, sizeof(di));
        struct bench_kgsl_device_getproperty prop;
        memset(&prop, 0, sizeof(prop));
        prop.type = BENCH_KGSL_PROP_DEVICE_INFO;
        prop.value = &di;
        prop.sizebytes = sizeof(di);
        if (ioctl(kfd, BENCH_IOCTL_KGSL_GETPROPERTY, &prop) == 0) {
            chip_id = di.chip_id;
            gpu_id = di.gpu_id;
            mmu_enabled = di.mmu_enabled;
            gmem_bytes = (uint64_t)di.gmem_sizebytes;
        }
        struct bench_kgsl_gpuobj_alloc ga;
        memset(&ga, 0, sizeof(ga));
        ga.size = 4096u;
        if (ioctl(kfd, BENCH_IOCTL_KGSL_GPUOBJ_ALLOC, &ga) == 0 && ga.id != 0) {
            kmd_alloc_ok = 1;
            struct bench_kgsl_gpuobj_free gf;
            memset(&gf, 0, sizeof(gf));
            gf.id = ga.id;
            ioctl(kfd, BENCH_IOCTL_KGSL_GPUOBJ_FREE, &gf);
        } else {
            kmd_alloc_errno = errno;
            struct bench_kgsl_gpumem_alloc_id la;
            memset(&la, 0, sizeof(la));
            la.size = 4096u;
            if (ioctl(kfd, BENCH_IOCTL_KGSL_GPUMEM_ALLOC_ID, &la) == 0 && la.id != 0) {
                kmd_alloc_ok = 1;
                kmd_legacy_only = 1;
                struct bench_kgsl_gpumem_free_id lf;
                memset(&lf, 0, sizeof(lf));
                lf.id = la.id;
                ioctl(kfd, BENCH_IOCTL_KGSL_GPUMEM_FREE_ID, &lf);
            }
        }
        close(kfd);
        read_small_sysfs("/sys/class/kgsl/kgsl-3d0/gpu_model", sysfs_model, sizeof(sysfs_model));
        read_small_sysfs("/sys/class/kgsl/kgsl-3d0/max_gpuclk", sysfs_maxclk, sizeof(sysfs_maxclk));
    } else {
        int malfd = open("/dev/mali0", O_RDWR | O_CLOEXEC);
        if (malfd >= 0) {
            kmd_bus = "mali_kbase";
            struct bench_mali_version_check mv = { 11, 0 };
            if (ioctl(malfd, BENCH_MALI_IOCTL_VERSION_CHECK, &mv) == 0) {
                mali_major = mv.major;
                mali_minor = mv.minor;
                kmd_alloc_ok = 1;
            } else {
                kmd_alloc_errno = errno;
            }
            close(malfd);
        } else if (access("/dev/dri/renderD128", R_OK | W_OK) == 0) {
            kmd_bus = "drm_render";
            kmd_alloc_ok = 1;
        }
    }

    /* Tier P3: Direct Vulkan Physical Device Vector via dlopen (zero headers) */
    uint32_t vk_api = 0, vk_vendor = 0, vk_device = 0, vk_driver_id = 0;
    uint32_t vk_max_dim2d = 0, vk_max_shared = 0, vk_subgroup = 0;
    uint64_t vk_ext_mask = 0;
    int vk_uma_coherent = 0;
    char vk_name[256] = {0};
    char vk_driver_info[256] = {0};

    void *vklib = dlopen("libvulkan.so.1", RTLD_NOW | RTLD_LOCAL);
    if (!vklib) vklib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (vklib) {
        PFN_vkGetInstanceProcAddr gipa = (PFN_vkGetInstanceProcAddr)dlsym(vklib, "vkGetInstanceProcAddr");
        PFN_vkCreateInstance pCreateInst = gipa ? (PFN_vkCreateInstance)gipa(NULL, "vkCreateInstance") : NULL;
        if (pCreateInst) {
            VkApplicationInfo app;
            memset(&app, 0, sizeof(app));
            app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
            app.pApplicationName = "entropic-cube-probe";
            app.apiVersion = VK_MAKE_VERSION(1, 1, 0);
            VkInstanceCreateInfo ici;
            memset(&ici, 0, sizeof(ici));
            ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
            ici.pApplicationInfo = &app;
            VkInstance inst = NULL;
            if (pCreateInst(&ici, NULL, &inst) == VK_SUCCESS && inst) {
                PFN_vkDestroyInstance pDestroyInst = (PFN_vkDestroyInstance)gipa(inst, "vkDestroyInstance");
                PFN_vkEnumeratePhysicalDevices pEnumDevs = (PFN_vkEnumeratePhysicalDevices)gipa(inst, "vkEnumeratePhysicalDevices");
                PFN_vkGetPhysicalDeviceProperties pGetProps = (PFN_vkGetPhysicalDeviceProperties)gipa(inst, "vkGetPhysicalDeviceProperties");
                PFN_vkGetPhysicalDeviceProperties2 pGetProps2 = (PFN_vkGetPhysicalDeviceProperties2)gipa(inst, "vkGetPhysicalDeviceProperties2");
                PFN_vkGetPhysicalDeviceMemoryProperties pGetMem = (PFN_vkGetPhysicalDeviceMemoryProperties)gipa(inst, "vkGetPhysicalDeviceMemoryProperties");
                PFN_vkEnumerateDeviceExtensionProperties pEnumExt = (PFN_vkEnumerateDeviceExtensionProperties)gipa(inst, "vkEnumerateDeviceExtensionProperties");

                uint32_t gcnt = 0;
                if (pEnumDevs && pEnumDevs(inst, &gcnt, NULL) == VK_SUCCESS && gcnt > 0) {
                    VkPhysicalDevice gpus[4];
                    if (gcnt > 4) gcnt = 4;
                    /* B3: cap-clamped enumerations legally return VK_INCOMPLETE with valid devices */
                    VkResult erc2 = pEnumDevs(inst, &gcnt, gpus);
                    if ((erc2 == VK_SUCCESS || erc2 == VK_INCOMPLETE) && gcnt > 0) {
                        VkPhysicalDevice pd = gpus[0];
                        VkPhysicalDeviceProperties2Padded p2;
                        VkPhysicalDeviceSubgroupProperties sg;
                        VkPhysicalDeviceDriverProperties dp;
                        memset(&p2, 0, sizeof(p2));
                        memset(&sg, 0, sizeof(sg));
                        memset(&dp, 0, sizeof(dp));
                        dp.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES;
                        sg.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES;
                        sg.pNext = &dp;
                        p2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2;
                        p2.pNext = &sg;

                        if (pGetProps2) {
                            pGetProps2(pd, &p2);
                            vk_subgroup = sg.subgroupSize;
                            vk_driver_id = dp.driverID;
                            snprintf(vk_driver_info, sizeof(vk_driver_info), "%s", dp.driverInfo);
                        } else if (pGetProps) {
                            pGetProps(pd, &p2.properties);
                        }
                        vk_api = p2.properties.apiVersion;
                        vk_vendor = p2.properties.vendorID;
                        vk_device = p2.properties.deviceID;
                        vk_max_dim2d = p2.properties.maxImageDimension2D;
                        vk_max_shared = p2.properties.maxComputeSharedMemorySize;
                        snprintf(vk_name, sizeof(vk_name), "%s", p2.properties.deviceName);

                        if (pGetMem) {
                            VkPhysicalDeviceMemoryProperties mp;
                            memset(&mp, 0, sizeof(mp));
                            pGetMem(pd, &mp);
                            for (uint32_t i = 0; i < mp.memoryTypeCount && i < 32; i++) {
                                if ((mp.memoryTypes[i].propertyFlags & 0x7u) == 0x7u) {
                                    vk_uma_coherent = 1;
                                    break;
                                }
                            }
                        }
                        if (pEnumExt) {
                            uint32_t ecnt = 0;
                            if (pEnumExt(pd, NULL, &ecnt, NULL) == VK_SUCCESS && ecnt > 0 && ecnt < 2048) {
                                VkExtensionProperties *exts = (VkExtensionProperties *)calloc(ecnt, sizeof(VkExtensionProperties));
                                if (exts && pEnumExt(pd, NULL, &ecnt, exts) == VK_SUCCESS) {
                                    for (uint32_t i = 0; i < ecnt; i++) {
                                        const char *n = exts[i].extensionName;
                                        if (strcmp(n, "VK_KHR_external_memory_fd") == 0)         vk_ext_mask |= (1ull << 0);
                                        else if (strcmp(n, "VK_EXT_external_memory_dma_buf") == 0) vk_ext_mask |= (1ull << 1);
                                        else if (strcmp(n, "VK_EXT_image_drm_format_modifier") == 0) vk_ext_mask |= (1ull << 2);
                                        else if (strcmp(n, "VK_KHR_dynamic_rendering") == 0)      vk_ext_mask |= (1ull << 3);
                                        else if (strcmp(n, "VK_KHR_timeline_semaphore") == 0)     vk_ext_mask |= (1ull << 4);
                                        else if (strcmp(n, "VK_KHR_push_descriptor") == 0)        vk_ext_mask |= (1ull << 5);
                                        else if (strcmp(n, "VK_EXT_extended_dynamic_state") == 0) vk_ext_mask |= (1ull << 6);
                                    }
                                }
                                free(exts);
                            }
                        }
                    }
                }
                if (pDestroyInst) pDestroyInst(inst, NULL);
            }
        }
        dlclose(vklib);
    }

    char esc_model[128], esc_vk_name[300], esc_vk_drv[300];
    json_escape(sysfs_model, esc_model, sizeof(esc_model));
    json_escape(vk_name, esc_vk_name, sizeof(esc_vk_name));
    json_escape(vk_driver_info, esc_vk_drv, sizeof(esc_vk_drv));

    printf(
        "{\"type\":\"silicon\",\"kmd_bus\":\"%s\",\"kmd_alloc_ok\":%d,\"kmd_alloc_errno\":%d,"
        "\"kmd_legacy_only\":%d,\"chip_id\":\"0x%08x\",\"gpu_id\":%u,\"mmu_enabled\":%u,"
        "\"gmem_bytes\":%llu,\"sysfs_model\":\"%s\",\"sysfs_maxclk\":\"%s\","
        "\"mali_major\":%u,\"mali_minor\":%u,\"page_size\":%ld,"
        "\"hwcap\":\"0x%lx\",\"hwcap2\":\"0x%lx\",\"memfd_ok\":%d,\"dma_heap_ok\":%d,"
        "\"vk_api\":\"0x%x\",\"vk_vendor\":\"0x%x\",\"vk_device\":\"0x%x\",\"vk_driver_id\":%u,"
        "\"vk_max_dim2d\":%u,\"vk_max_shared\":%u,\"vk_subgroup\":%u,\"vk_uma_coherent\":%d,"
        "\"vk_ext_mask\":\"0x%llx\",\"vk_name\":\"%s\",\"vk_driver_info\":\"%s\"}\n",
        kmd_bus, kmd_alloc_ok, kmd_alloc_errno, kmd_legacy_only,
        chip_id, gpu_id, mmu_enabled, (unsigned long long)gmem_bytes,
        esc_model, sysfs_maxclk, mali_major, mali_minor, page_size,
        hwcap, hwcap2, memfd_ok, dma_heap_ok,
        vk_api, vk_vendor, vk_device, vk_driver_id,
        vk_max_dim2d, vk_max_shared, vk_subgroup, vk_uma_coherent,
        (unsigned long long)vk_ext_mask, esc_vk_name, esc_vk_drv
    );
    fflush(stdout);
    return 0;
}

/* ==================== GLES 3.0 DYNAMIC DISPATCH TABLE ==================== */

typedef struct {
    void *egl_lib;
    void *gles_lib;
    PFN_eglGetDisplay           eglGetDisplay;
    PFN_eglGetPlatformDisplay   eglGetPlatformDisplay;
    PFN_eglInitialize           eglInitialize;
    PFN_eglTerminate            eglTerminate;
    PFN_eglBindAPI              eglBindAPI;
    PFN_eglChooseConfig         eglChooseConfig;
    PFN_eglCreatePbufferSurface eglCreatePbufferSurface;
    PFN_eglCreateWindowSurface  eglCreateWindowSurface;
    PFN_eglCreateContext        eglCreateContext;
    PFN_eglMakeCurrent          eglMakeCurrent;
    PFN_eglSwapBuffers          eglSwapBuffers;
    PFN_eglDestroySurface       eglDestroySurface;
    PFN_eglDestroyContext       eglDestroyContext;
    PFN_eglGetProcAddress       eglGetProcAddress;

    const unsigned char *(*glGetString)(GLenum);
    GLenum  (*glGetError)(void);
    void    (*glViewport)(GLint, GLint, GLsizei, GLsizei);
    void    (*glScissor)(GLint, GLint, GLsizei, GLsizei);
    void    (*glEnable)(GLenum);
    void    (*glDisable)(GLenum);
    void    (*glBlendFunc)(GLenum, GLenum);
    void    (*glClearColor)(float, float, float, float);
    void    (*glClear)(GLbitfield);
    void    (*glFinish)(void);
    void    (*glFlush)(void);
    void    (*glPixelStorei)(GLenum, GLint);
    void    (*glReadPixels)(GLint, GLint, GLsizei, GLsizei, GLenum, GLenum, void *);
    GLuint  (*glCreateShader)(GLenum);
    void    (*glShaderSource)(GLuint, GLsizei, const char *const *, const GLint *);
    void    (*glCompileShader)(GLuint);
    void    (*glGetShaderiv)(GLuint, GLenum, GLint *);
    void    (*glDeleteShader)(GLuint);
    GLuint  (*glCreateProgram)(void);
    void    (*glAttachShader)(GLuint, GLuint);
    void    (*glLinkProgram)(GLuint);
    void    (*glGetProgramiv)(GLuint, GLenum, GLint *);
    void    (*glUseProgram)(GLuint);
    void    (*glDeleteProgram)(GLuint);
    GLint   (*glGetAttribLocation)(GLuint, const char *);
    GLint   (*glGetUniformLocation)(GLuint, const char *);
    void    (*glUniform1i)(GLint, GLint);
    void    (*glUniform1f)(GLint, float);
    void    (*glUniform4f)(GLint, float, float, float, float);
    void    (*glGenBuffers)(GLsizei, GLuint *);
    void    (*glBindBuffer)(GLenum, GLuint);
    void    (*glBufferData)(GLenum, GLsizeiptr, const void *, GLenum);
    void    (*glDeleteBuffers)(GLsizei, const GLuint *);
    void    (*glEnableVertexAttribArray)(GLuint);
    void    (*glVertexAttribPointer)(GLuint, GLint, GLenum, GLboolean, GLsizei, const void *);
    void    (*glDrawArrays)(GLenum, GLint, GLsizei);
    void    (*glGenFramebuffers)(GLsizei, GLuint *);
    void    (*glBindFramebuffer)(GLenum, GLuint);
    void    (*glDeleteFramebuffers)(GLsizei, const GLuint *);
    void    (*glFramebufferTexture2D)(GLenum, GLenum, GLenum, GLuint, GLint);
    void    (*glFramebufferRenderbuffer)(GLenum, GLenum, GLenum, GLuint);
    GLenum  (*glCheckFramebufferStatus)(GLenum);
    void    (*glDrawBuffers)(GLsizei, const GLenum *);
    void    (*glBlitFramebuffer)(GLint, GLint, GLint, GLint, GLint, GLint, GLint, GLint, GLbitfield, GLenum);
    void    (*glGenRenderbuffers)(GLsizei, GLuint *);
    void    (*glBindRenderbuffer)(GLenum, GLuint);
    void    (*glDeleteRenderbuffers)(GLsizei, const GLuint *);
    void    (*glRenderbufferStorage)(GLenum, GLenum, GLsizei, GLsizei);
    void    (*glRenderbufferStorageMultisample)(GLenum, GLsizei, GLenum, GLsizei, GLsizei);
    void    (*glGenTextures)(GLsizei, GLuint *);
    void    (*glActiveTexture)(GLenum);
    void    (*glBindTexture)(GLenum, GLuint);
    void    (*glDeleteTextures)(GLsizei, const GLuint *);
    void    (*glTexParameteri)(GLenum, GLenum, GLint);
    void    (*glTexImage2D)(GLenum, GLint, GLint, GLsizei, GLsizei, GLint, GLenum, GLenum, const void *);
    void   *(*glMapBufferRange)(GLenum, GLintptr, GLsizeiptr, GLbitfield);
    GLboolean (*glUnmapBuffer)(GLenum);
    GLsync  (*glFenceSync)(GLenum, GLbitfield);
    GLenum  (*glClientWaitSync)(GLsync, GLbitfield, uint64_t);
    void    (*glDeleteSync)(GLsync);
} GlApi;

static void *gl_sym(GlApi *g, const char *name) {
    void *p = g->eglGetProcAddress ? g->eglGetProcAddress(name) : NULL;
    if (!p && g->gles_lib) p = dlsym(g->gles_lib, name);
    if (!p && g->egl_lib) p = dlsym(g->egl_lib, name);
    return p;
}

static int load_gl_api(GlApi *g) {
    memset(g, 0, sizeof(*g));
    g->egl_lib = dlopen("libEGL.so.1", RTLD_NOW | RTLD_LOCAL);
    if (!g->egl_lib) g->egl_lib = dlopen("libEGL.so", RTLD_NOW | RTLD_LOCAL);
    if (!g->egl_lib) return 0;
    g->gles_lib = dlopen("libGLESv2.so.2", RTLD_NOW | RTLD_LOCAL);
    if (!g->gles_lib) g->gles_lib = dlopen("libGLESv2.so", RTLD_NOW | RTLD_LOCAL);

    g->eglGetDisplay           = (PFN_eglGetDisplay)dlsym(g->egl_lib, "eglGetDisplay");
    g->eglGetPlatformDisplay   = (PFN_eglGetPlatformDisplay)dlsym(g->egl_lib, "eglGetPlatformDisplay");
    g->eglInitialize           = (PFN_eglInitialize)dlsym(g->egl_lib, "eglInitialize");
    g->eglTerminate            = (PFN_eglTerminate)dlsym(g->egl_lib, "eglTerminate");
    g->eglBindAPI              = (PFN_eglBindAPI)dlsym(g->egl_lib, "eglBindAPI");
    g->eglChooseConfig         = (PFN_eglChooseConfig)dlsym(g->egl_lib, "eglChooseConfig");
    g->eglCreatePbufferSurface = (PFN_eglCreatePbufferSurface)dlsym(g->egl_lib, "eglCreatePbufferSurface");
    g->eglCreateWindowSurface  = (PFN_eglCreateWindowSurface)dlsym(g->egl_lib, "eglCreateWindowSurface");
    g->eglCreateContext        = (PFN_eglCreateContext)dlsym(g->egl_lib, "eglCreateContext");
    g->eglMakeCurrent          = (PFN_eglMakeCurrent)dlsym(g->egl_lib, "eglMakeCurrent");
    g->eglSwapBuffers          = (PFN_eglSwapBuffers)dlsym(g->egl_lib, "eglSwapBuffers");
    g->eglDestroySurface       = (PFN_eglDestroySurface)dlsym(g->egl_lib, "eglDestroySurface");
    g->eglDestroyContext       = (PFN_eglDestroyContext)dlsym(g->egl_lib, "eglDestroyContext");
    g->eglGetProcAddress       = (PFN_eglGetProcAddress)dlsym(g->egl_lib, "eglGetProcAddress");

    if (!g->eglInitialize || !g->eglBindAPI || !g->eglChooseConfig || !g->eglCreateContext || !g->eglMakeCurrent) {
        return 0;
    }

#define LOAD_GL(fn) *(void **)(&g->fn) = gl_sym(g, #fn)
    LOAD_GL(glGetString); LOAD_GL(glGetError); LOAD_GL(glViewport); LOAD_GL(glScissor);
    LOAD_GL(glEnable); LOAD_GL(glDisable); LOAD_GL(glBlendFunc);
    LOAD_GL(glClearColor); LOAD_GL(glClear); LOAD_GL(glFinish); LOAD_GL(glFlush);
    LOAD_GL(glPixelStorei); LOAD_GL(glReadPixels);
    LOAD_GL(glCreateShader); LOAD_GL(glShaderSource); LOAD_GL(glCompileShader);
    LOAD_GL(glGetShaderiv); LOAD_GL(glDeleteShader);
    LOAD_GL(glCreateProgram); LOAD_GL(glAttachShader); LOAD_GL(glLinkProgram);
    LOAD_GL(glGetProgramiv); LOAD_GL(glUseProgram); LOAD_GL(glDeleteProgram);
    LOAD_GL(glGetAttribLocation); LOAD_GL(glGetUniformLocation);
    LOAD_GL(glUniform1i); LOAD_GL(glUniform1f); LOAD_GL(glUniform4f);
    LOAD_GL(glGenBuffers); LOAD_GL(glBindBuffer); LOAD_GL(glBufferData); LOAD_GL(glDeleteBuffers);
    LOAD_GL(glEnableVertexAttribArray); LOAD_GL(glVertexAttribPointer); LOAD_GL(glDrawArrays);
    LOAD_GL(glGenFramebuffers); LOAD_GL(glBindFramebuffer); LOAD_GL(glDeleteFramebuffers);
    LOAD_GL(glFramebufferTexture2D); LOAD_GL(glFramebufferRenderbuffer);
    LOAD_GL(glCheckFramebufferStatus); LOAD_GL(glDrawBuffers); LOAD_GL(glBlitFramebuffer);
    LOAD_GL(glGenRenderbuffers); LOAD_GL(glBindRenderbuffer); LOAD_GL(glDeleteRenderbuffers);
    LOAD_GL(glRenderbufferStorage); LOAD_GL(glRenderbufferStorageMultisample);
    LOAD_GL(glGenTextures); LOAD_GL(glActiveTexture); LOAD_GL(glBindTexture); LOAD_GL(glDeleteTextures);
    LOAD_GL(glTexParameteri); LOAD_GL(glTexImage2D);
    LOAD_GL(glMapBufferRange); LOAD_GL(glUnmapBuffer);
    LOAD_GL(glFenceSync); LOAD_GL(glClientWaitSync); LOAD_GL(glDeleteSync);
#undef LOAD_GL

    return (g->glGetString && g->glClear && g->glReadPixels && g->glCreateShader && g->glDrawArrays) ? 1 : 0;
}

static GLuint compile_program(GlApi *g, const char *vsrc, const char *fsrc) {
    GLuint vs = g->glCreateShader(GL_VERTEX_SHADER);
    GLuint fs = g->glCreateShader(GL_FRAGMENT_SHADER);
    if (!vs || !fs) return 0;
    g->glShaderSource(vs, 1, &vsrc, NULL);
    g->glCompileShader(vs);
    GLint ok = 0;
    g->glGetShaderiv(vs, GL_COMPILE_STATUS, &ok);
    if (!ok) { g->glDeleteShader(vs); g->glDeleteShader(fs); return 0; }

    g->glShaderSource(fs, 1, &fsrc, NULL);
    g->glCompileShader(fs);
    ok = 0;
    g->glGetShaderiv(fs, GL_COMPILE_STATUS, &ok);
    if (!ok) { g->glDeleteShader(vs); g->glDeleteShader(fs); return 0; }

    GLuint prog = g->glCreateProgram();
    g->glAttachShader(prog, vs);
    g->glAttachShader(prog, fs);
    g->glLinkProgram(prog);
    ok = 0;
    g->glGetProgramiv(prog, GL_LINK_STATUS, &ok);
    g->glDeleteShader(vs);
    g->glDeleteShader(fs);
    if (!ok) { g->glDeleteProgram(prog); return 0; }
    return prog;
}

static int init_offscreen_egl(GlApi *g, EGLDisplay *out_dpy, EGLSurface *out_surf, EGLContext *out_ctx) {
    EGLDisplay dpy = EGL_NO_DISPLAY;
    if (g->eglGetPlatformDisplay) {
        dpy = g->eglGetPlatformDisplay(EGL_PLATFORM_SURFACELESS_MESA, EGL_DEFAULT_DISPLAY, NULL);
    }
    if (dpy == EGL_NO_DISPLAY && g->eglGetDisplay) {
        dpy = g->eglGetDisplay(EGL_DEFAULT_DISPLAY);
    }
    if (dpy == EGL_NO_DISPLAY) return 0;
    EGLint maj = 0, min = 0;
    if (!g->eglInitialize(dpy, &maj, &min)) return 0;
    g->eglBindAPI(EGL_OPENGL_ES_API);

    static const EGLint attribs3[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
        EGL_NONE
    };
    static const EGLint attribs2[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8,
        EGL_NONE
    };
    EGLConfig cfg = NULL;
    EGLint ncfg = 0;
    if (!g->eglChooseConfig(dpy, attribs3, &cfg, 1, &ncfg) || ncfg == 0) {
        if (!g->eglChooseConfig(dpy, attribs2, &cfg, 1, &ncfg) || ncfg == 0) {
            g->eglTerminate(dpy);
            return 0;
        }
    }
    static const EGLint pb_attr[] = { EGL_WIDTH, PREVIEW_W, EGL_HEIGHT, PREVIEW_H, EGL_NONE };
    EGLSurface surf = g->eglCreatePbufferSurface ? g->eglCreatePbufferSurface(dpy, cfg, pb_attr) : EGL_NO_SURFACE;
    static const EGLint c3[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
    static const EGLint c2[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
    EGLContext ctx = g->eglCreateContext(dpy, cfg, EGL_NO_CONTEXT, c3);
    if (ctx == EGL_NO_CONTEXT) ctx = g->eglCreateContext(dpy, cfg, EGL_NO_CONTEXT, c2);
    if (ctx == EGL_NO_CONTEXT) {
        if (surf != EGL_NO_SURFACE && g->eglDestroySurface) g->eglDestroySurface(dpy, surf);
        g->eglTerminate(dpy);
        return 0;
    }
    if (!g->eglMakeCurrent(dpy, surf, surf, ctx)) {
        g->eglDestroyContext(dpy, ctx);
        if (surf != EGL_NO_SURFACE && g->eglDestroySurface) g->eglDestroySurface(dpy, surf);
        g->eglTerminate(dpy);
        return 0;
    }
    *out_dpy = dpy;
    *out_surf = surf;
    *out_ctx = ctx;
    return 1;
}

static void shutdown_egl(GlApi *g, EGLDisplay dpy, EGLSurface surf, EGLContext ctx) {
    if (dpy != EGL_NO_DISPLAY) {
        g->eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (ctx != EGL_NO_CONTEXT && g->eglDestroyContext) g->eglDestroyContext(dpy, ctx);
        if (surf != EGL_NO_SURFACE && g->eglDestroySurface) g->eglDestroySurface(dpy, surf);
        if (g->eglTerminate) g->eglTerminate(dpy);
    }
}

/* ==================== FIVE ISOLATED MICRO-KERNELS (K1..K5) ==================== */

typedef struct {
    int      pass;
    uint32_t crc;
    int      msaa4_ok;
    int      dmabuf_export_ok;
    int      pitch_256;
    int      pitch_320;
    int      pitch_align;
    int      preview_written;
    char     renderer[192];
    char     version[128];
    char     reason[192];
} KernelOutcome;

static void run_k1_shader_core(const char *preview_path, int seq, KernelOutcome *out) {
    GlApi g;
    if (!load_gl_api(&g)) { snprintf(out->reason, sizeof(out->reason), "libEGL load failed"); return; }
    EGLDisplay dpy = EGL_NO_DISPLAY; EGLSurface surf = EGL_NO_SURFACE; EGLContext ctx = EGL_NO_CONTEXT;
    if (!init_offscreen_egl(&g, &dpy, &surf, &ctx)) {
        snprintf(out->reason, sizeof(out->reason), "EGL offscreen init failed");
        return;
    }
    const char *ren = (const char *)g.glGetString(GL_RENDERER);
    const char *ver = (const char *)g.glGetString(GL_VERSION);
    snprintf(out->renderer, sizeof(out->renderer), "%s", ren ? ren : "unknown");
    snprintf(out->version, sizeof(out->version), "%s", ver ? ver : "unknown");

    static const char *VS =
        "#version 300 es\n"
        "in vec2 aPos; in vec3 aCol; out vec3 vCol;\n"
        "void main(){ vCol = aCol; gl_Position = vec4(aPos, 0.0, 1.0); }\n";
    static const char *FS =
        "#version 300 es\n"
        "precision mediump float; in vec3 vCol; out vec4 oCol;\n"
        "void main(){ oCol = vec4(vCol, 1.0); }\n";
    GLuint prog = compile_program(&g, VS, FS);
    if (!prog) {
        snprintf(out->reason, sizeof(out->reason), "GLSL 300es compile/link failed");
        shutdown_egl(&g, dpy, surf, ctx);
        return;
    }

    GLuint fbo = 0, tex = 0;
    g.glGenTextures(1, &tex);
    g.glBindTexture(GL_TEXTURE_2D, tex);
    g.glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, PREVIEW_W, PREVIEW_H, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
    g.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    g.glGenFramebuffers(1, &fbo);
    g.glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    g.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);

    float phase = (float)(seq % 12) * 0.12f;
    float cx = 0.06f * cosf(phase), cy = 0.05f * sinf(phase);
    const float verts[] = {
         0.0f + cx,  0.72f + cy,  0.0f, 0.90f, 1.0f,
        -0.72f,     -0.65f,       1.0f, 0.20f, 0.55f,
         0.72f,     -0.65f,       0.12f, 0.95f, 0.45f
    };

    g.glViewport(0, 0, PREVIEW_W, PREVIEW_H);
    g.glClearColor(0.043f, 0.059f, 0.078f, 1.0f);
    g.glClear(GL_COLOR_BUFFER_BIT);
    g.glUseProgram(prog);
    GLuint vbo = 0;
    g.glGenBuffers(1, &vbo);
    g.glBindBuffer(GL_ARRAY_BUFFER, vbo);
    g.glBufferData(GL_ARRAY_BUFFER, (GLsizeiptr)sizeof(verts), verts, GL_STATIC_DRAW);
    GLint locP = g.glGetAttribLocation(prog, "aPos");
    GLint locC = g.glGetAttribLocation(prog, "aCol");
    if (locP >= 0) { g.glEnableVertexAttribArray((GLuint)locP); g.glVertexAttribPointer((GLuint)locP, 2, GL_FLOAT, GL_FALSE, 5 * sizeof(float), (const void *)0); }
    if (locC >= 0) { g.glEnableVertexAttribArray((GLuint)locC); g.glVertexAttribPointer((GLuint)locC, 3, GL_FLOAT, GL_FALSE, 5 * sizeof(float), (const void *)(2 * sizeof(float))); }
    g.glDrawArrays(GL_TRIANGLES, 0, 3);
    g.glFinish();

    uint8_t *px = (uint8_t *)malloc(PREVIEW_BYTES);
    GLenum err = g.glGetError();
    if (px) {
        g.glPixelStorei(GL_PACK_ALIGNMENT, 4);
        g.glReadPixels(0, 0, PREVIEW_W, PREVIEW_H, GL_RGBA, GL_UNSIGNED_BYTE, px);
        out->crc = fnv1a_32(px, PREVIEW_BYTES);
        out->preview_written = write_preview_rgba(preview_path, px, 1);

        /* Verify center pixel is vibrant interpolated RGB (not clear color) and corner is clear color */
        const uint8_t *ctr = px + ((size_t)(PREVIEW_H / 2) * PREVIEW_W + (size_t)(PREVIEW_W / 2)) * 4u;
        const uint8_t *crn = px + ((size_t)4 * PREVIEW_W + (size_t)4) * 4u;
        int ctr_sum = (int)ctr[0] + (int)ctr[1] + (int)ctr[2];
        int crn_ok = (crn[0] < 32 && crn[1] < 36 && crn[2] < 44);
        if (err == 0 && ctr_sum > 180 && crn_ok) {
            out->pass = 1;
        } else {
            snprintf(out->reason, sizeof(out->reason), "K1 pixel verify failed (glErr=0x%x ctr=%u,%u,%u crn=%u,%u,%u)",
                     err, ctr[0], ctr[1], ctr[2], crn[0], crn[1], crn[2]);
        }
        free(px);
    }

    g.glDeleteBuffers(1, &vbo);
    g.glDeleteProgram(prog);
    g.glDeleteFramebuffers(1, &fbo);
    g.glDeleteTextures(1, &tex);
    shutdown_egl(&g, dpy, surf, ctx);
}

static void run_k2_tile_binning(const char *preview_path, KernelOutcome *out) {
    GlApi g;
    if (!load_gl_api(&g)) { snprintf(out->reason, sizeof(out->reason), "libEGL load failed"); return; }
    EGLDisplay dpy = EGL_NO_DISPLAY; EGLSurface surf = EGL_NO_SURFACE; EGLContext ctx = EGL_NO_CONTEXT;
    if (!init_offscreen_egl(&g, &dpy, &surf, &ctx)) {
        snprintf(out->reason, sizeof(out->reason), "EGL offscreen init failed");
        return;
    }
    const char *ren = (const char *)g.glGetString(GL_RENDERER);
    snprintf(out->renderer, sizeof(out->renderer), "%s", ren ? ren : "unknown");

    static const char *VS =
        "#version 300 es\n"
        "in vec2 aPos; void main(){ gl_Position = vec4(aPos, 0.2, 1.0); }\n";
    static const char *FS =
        "#version 300 es\n"
        "precision mediump float; uniform vec4 uCol;\n"
        "layout(location=0) out vec4 o0; layout(location=1) out vec4 o1;\n"
        "void main(){ o0 = uCol; o1 = vec4(1.0 - uCol.rgb, 1.0); }\n";
    GLuint prog = compile_program(&g, VS, FS);
    if (!prog) { snprintf(out->reason, sizeof(out->reason), "K2 MRT shader failed"); shutdown_egl(&g, dpy, surf, ctx); return; }

    /* Resolve FBO (single-sample Color0) */
    GLuint res_fbo = 0, res_tex = 0;
    g.glGenTextures(1, &res_tex);
    g.glBindTexture(GL_TEXTURE_2D, res_tex);
    g.glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, PREVIEW_W, PREVIEW_H, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
    g.glGenFramebuffers(1, &res_fbo);
    g.glBindFramebuffer(GL_FRAMEBUFFER, res_fbo);
    g.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, res_tex, 0);

    /* GMEM Binning Stress FBO: 2 MRT color targets + Depth24Stencil8 (+ MSAA 4x if supported) */
    GLuint ms_fbo = 0, rb0 = 0, rb1 = 0, rb_ds = 0;
    g.glGenFramebuffers(1, &ms_fbo);
    g.glGenRenderbuffers(1, &rb0);
    g.glGenRenderbuffers(1, &rb1);
    g.glGenRenderbuffers(1, &rb_ds);
    g.glBindFramebuffer(GL_FRAMEBUFFER, ms_fbo);

    int use_msaa = 0;
    if (g.glRenderbufferStorageMultisample && g.glBlitFramebuffer) {
        g.glBindRenderbuffer(GL_RENDERBUFFER, rb0);
        g.glRenderbufferStorageMultisample(GL_RENDERBUFFER, 4, GL_RGBA8, PREVIEW_W, PREVIEW_H);
        g.glBindRenderbuffer(GL_RENDERBUFFER, rb1);
        g.glRenderbufferStorageMultisample(GL_RENDERBUFFER, 4, GL_RGBA8, PREVIEW_W, PREVIEW_H);
        g.glBindRenderbuffer(GL_RENDERBUFFER, rb_ds);
        g.glRenderbufferStorageMultisample(GL_RENDERBUFFER, 4, GL_DEPTH24_STENCIL8, PREVIEW_W, PREVIEW_H);
        g.glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, rb0);
        g.glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, GL_RENDERBUFFER, rb1);
        g.glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_RENDERBUFFER, rb_ds);
        if (g.glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) {
            use_msaa = 1;
            out->msaa4_ok = 1;
        }
    }
    if (!use_msaa) {
        g.glBindRenderbuffer(GL_RENDERBUFFER, rb0);
        g.glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, PREVIEW_W, PREVIEW_H);
        g.glBindRenderbuffer(GL_RENDERBUFFER, rb1);
        g.glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, PREVIEW_W, PREVIEW_H);
        g.glBindRenderbuffer(GL_RENDERBUFFER, rb_ds);
        g.glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH24_STENCIL8, PREVIEW_W, PREVIEW_H);
        g.glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, rb0);
        g.glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, GL_RENDERBUFFER, rb1);
        g.glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_RENDERBUFFER, rb_ds);
    }

    if (g.glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
        snprintf(out->reason, sizeof(out->reason), "K2 GMEM MRT FBO incomplete");
        goto cleanup;
    }

    static const GLenum bufs[2] = { GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1 };
    if (g.glDrawBuffers) g.glDrawBuffers(2, bufs);

    const float quad[] = { -1.f, -1.f,  1.f, -1.f,  -1.f, 1.f,  1.f, 1.f };
    GLuint vbo = 0;
    g.glGenBuffers(1, &vbo);
    g.glBindBuffer(GL_ARRAY_BUFFER, vbo);
    g.glBufferData(GL_ARRAY_BUFFER, (GLsizeiptr)sizeof(quad), quad, GL_STATIC_DRAW);
    GLint locP = g.glGetAttribLocation(prog, "aPos");
    GLint locU = g.glGetUniformLocation(prog, "uCol");
    g.glUseProgram(prog);
    if (locP >= 0) { g.glEnableVertexAttribArray((GLuint)locP); g.glVertexAttribPointer((GLuint)locP, 2, GL_FLOAT, GL_FALSE, 0, (const void *)0); }

    g.glViewport(0, 0, PREVIEW_W, PREVIEW_H);
    g.glEnable(GL_DEPTH_TEST);
    g.glClearColor(0.05f, 0.07f, 0.10f, 1.0f);
    g.glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT | GL_STENCIL_BUFFER_BIT);

    /* 3 incremental scissor passes crossing 32x32 GMEM tile boundaries (forces GMEM STORE + LOAD_OP_LOAD!) */
    g.glEnable(GL_SCISSOR_TEST);
    for (int pass = 0; pass < 3; pass++) {
        for (int ty = 0; ty < 6; ty++) {
            for (int tx = 0; tx < 10; tx++) {
                if (((tx + ty) % 3) != pass) continue;
                g.glScissor(tx * 32 + 2, ty * 30 + 2, 28, 26);
                if (((tx + ty) & 1) == 0) g.glUniform4f(locU, 0.0f, 0.90f, 1.0f, 1.0f);
                else                      g.glUniform4f(locU, 0.96f, 0.62f, 0.04f, 1.0f);
                g.glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
            }
        }
        g.glFlush(); /* Force mid-frame GMEM flush & reload on next pass */
    }
    g.glDisable(GL_SCISSOR_TEST);
    g.glDisable(GL_DEPTH_TEST);

    if (g.glBlitFramebuffer) {
        g.glBindFramebuffer(GL_READ_FRAMEBUFFER, ms_fbo);
        g.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, res_fbo);
        g.glBlitFramebuffer(0, 0, PREVIEW_W, PREVIEW_H, 0, 0, PREVIEW_W, PREVIEW_H, GL_COLOR_BUFFER_BIT, GL_NEAREST);
        g.glBindFramebuffer(GL_FRAMEBUFFER, res_fbo);
    } else {
        g.glBindFramebuffer(GL_FRAMEBUFFER, ms_fbo);
    }
    g.glFinish();

    GLenum err = g.glGetError();
    uint8_t *px = (uint8_t *)malloc(PREVIEW_BYTES);
    if (px) {
        g.glPixelStorei(GL_PACK_ALIGNMENT, 4);
        g.glReadPixels(0, 0, PREVIEW_W, PREVIEW_H, GL_RGBA, GL_UNSIGNED_BYTE, px);
        out->crc = fnv1a_32(px, PREVIEW_BYTES);
        out->preview_written = write_preview_rgba(preview_path, px, 1);

        int mismatches = 0;
        for (int ty = 0; ty < 6; ty++) {
            for (int tx = 0; tx < 10; tx++) {
                int sx = tx * 32 + 16;
                int sy = ty * 30 + 15;
                const uint8_t *p = px + ((size_t)sy * PREVIEW_W + (size_t)sx) * 4u;
                if (((tx + ty) & 1) == 0) {
                    if (!(p[0] < 40 && p[1] > 180 && p[2] > 200)) mismatches++;
                } else {
                    if (!(p[0] > 200 && p[1] > 120 && p[2] < 50)) mismatches++;
                }
            }
        }
        if (err == 0 && mismatches == 0) {
            out->pass = 1;
        } else {
            snprintf(out->reason, sizeof(out->reason), "K2 GMEM tile fault: %d/60 tiles corrupted (glErr=0x%x msaa4=%d)",
                     mismatches, err, use_msaa);
        }
        free(px);
    }
    g.glDeleteBuffers(1, &vbo);

cleanup:
    g.glDeleteProgram(prog);
    g.glDeleteRenderbuffers(1, &rb0);
    g.glDeleteRenderbuffers(1, &rb1);
    g.glDeleteRenderbuffers(1, &rb_ds);
    g.glDeleteFramebuffers(1, &ms_fbo);
    g.glDeleteFramebuffers(1, &res_fbo);
    g.glDeleteTextures(1, &res_tex);
    shutdown_egl(&g, dpy, surf, ctx);
}

static void run_k3_compression_ubwc(const char *preview_path, KernelOutcome *out) {
    GlApi g;
    if (!load_gl_api(&g)) { snprintf(out->reason, sizeof(out->reason), "libEGL load failed"); return; }
    EGLDisplay dpy = EGL_NO_DISPLAY; EGLSurface surf = EGL_NO_SURFACE; EGLContext ctx = EGL_NO_CONTEXT;
    if (!init_offscreen_egl(&g, &dpy, &surf, &ctx)) {
        snprintf(out->reason, sizeof(out->reason), "EGL offscreen init failed");
        return;
    }
    const char *ren = (const char *)g.glGetString(GL_RENDERER);
    snprintf(out->renderer, sizeof(out->renderer), "%s", ren ? ren : "unknown");

    static const char *VS =
        "#version 300 es\n"
        "in vec2 aPos; out vec2 vUv;\n"
        "void main(){ vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }\n";
    static const char *FS_GEN =
        "#version 300 es\n"
        "precision mediump float; in vec2 vUv; out vec4 oCol;\n"
        "void main(){ oCol = vec4(vUv.x, vUv.y, 0.5 * (1.0 - vUv.x) + 0.35, 1.0); }\n";
    static const char *FS_SAMPLE =
        "#version 300 es\n"
        "precision mediump float; in vec2 vUv; uniform sampler2D uTex; out vec4 oCol;\n"
        "void main(){ oCol = texture(uTex, vUv); }\n";

    GLuint pGen = compile_program(&g, VS, FS_GEN);
    GLuint pSmp = compile_program(&g, VS, FS_SAMPLE);
    if (!pGen || !pSmp) {
        snprintf(out->reason, sizeof(out->reason), "K3 shader compile failed");
        shutdown_egl(&g, dpy, surf, ctx);
        return;
    }

    /* Non-power-of-two 197x113 render target forces hardware UBWC/AFBC macrotile edge handling */
    const int NW = 197, NH = 113;
    GLuint fboA = 0, texA = 0, fboB = 0, texB = 0;
    g.glGenTextures(1, &texA);
    g.glBindTexture(GL_TEXTURE_2D, texA);
    g.glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, NW, NH, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
    g.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    g.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    g.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    g.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    g.glGenFramebuffers(1, &fboA);
    g.glBindFramebuffer(GL_FRAMEBUFFER, fboA);
    g.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texA, 0);

    g.glGenTextures(1, &texB);
    g.glBindTexture(GL_TEXTURE_2D, texB);
    g.glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, PREVIEW_W, PREVIEW_H, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
    g.glGenFramebuffers(1, &fboB);
    g.glBindFramebuffer(GL_FRAMEBUFFER, fboB);
    g.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texB, 0);

    const float quad[] = { -1.f, -1.f,  1.f, -1.f,  -1.f, 1.f,  1.f, 1.f };
    GLuint vbo = 0;
    g.glGenBuffers(1, &vbo);
    g.glBindBuffer(GL_ARRAY_BUFFER, vbo);
    g.glBufferData(GL_ARRAY_BUFFER, (GLsizeiptr)sizeof(quad), quad, GL_STATIC_DRAW);

    /* Pass 1: Render into compressed FBO A */
    g.glBindFramebuffer(GL_FRAMEBUFFER, fboA);
    g.glViewport(0, 0, NW, NH);
    g.glUseProgram(pGen);
    GLint locP = g.glGetAttribLocation(pGen, "aPos");
    if (locP >= 0) { g.glEnableVertexAttribArray((GLuint)locP); g.glVertexAttribPointer((GLuint)locP, 2, GL_FLOAT, GL_FALSE, 0, (const void *)0); }
    g.glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    g.glFlush();

    /* Pass 2: Sample FBO A via texture pipe (TP UBWC decompression) into FBO B */
    g.glBindFramebuffer(GL_FRAMEBUFFER, fboB);
    g.glViewport(0, 0, PREVIEW_W, PREVIEW_H);
    g.glUseProgram(pSmp);
    if (g.glActiveTexture) g.glActiveTexture(GL_TEXTURE0);
    g.glBindTexture(GL_TEXTURE_2D, texA);
    GLint locT = g.glGetUniformLocation(pSmp, "uTex");
    if (locT >= 0 && g.glUniform1i) g.glUniform1i(locT, 0);
    GLint locP2 = g.glGetAttribLocation(pSmp, "aPos");
    if (locP2 >= 0) { g.glEnableVertexAttribArray((GLuint)locP2); g.glVertexAttribPointer((GLuint)locP2, 2, GL_FLOAT, GL_FALSE, 0, (const void *)0); }
    g.glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    g.glFinish();

    GLenum err = g.glGetError();
    uint8_t *px = (uint8_t *)malloc(PREVIEW_BYTES);
    if (px) {
        g.glPixelStorei(GL_PACK_ALIGNMENT, 4);
        g.glReadPixels(0, 0, PREVIEW_W, PREVIEW_H, GL_RGBA, GL_UNSIGNED_BYTE, px);
        out->crc = fnv1a_32(px, PREVIEW_BYTES);
        out->preview_written = write_preview_rgba(preview_path, px, 1);

        int bad = 0;
        for (int y = 12; y < PREVIEW_H - 12; y += 24) {
            for (int x = 16; x < PREVIEW_W - 16; x += 32) {
                int exp_r = (int)((float)x / (float)PREVIEW_W * 255.0f);
                int exp_g = (int)((float)y / (float)PREVIEW_H * 255.0f);
                const uint8_t *p = px + ((size_t)y * PREVIEW_W + (size_t)x) * 4u;
                if (abs((int)p[0] - exp_r) > 14 || abs((int)p[1] - exp_g) > 14) bad++;
            }
        }
        if (err == 0 && bad == 0) {
            out->pass = 1;
        } else {
            snprintf(out->reason, sizeof(out->reason), "K3 UBWC decompression error: %d sample points corrupted (glErr=0x%x)", bad, err);
        }
        free(px);
    }

    g.glDeleteBuffers(1, &vbo);
    g.glDeleteProgram(pGen);
    g.glDeleteProgram(pSmp);
    g.glDeleteFramebuffers(1, &fboA);
    g.glDeleteFramebuffers(1, &fboB);
    g.glDeleteTextures(1, &texA);
    g.glDeleteTextures(1, &texB);
    shutdown_egl(&g, dpy, surf, ctx);
}

static void run_k4_gl_translator(const char *preview_path, KernelOutcome *out) {
    GlApi g;
    if (!load_gl_api(&g)) { snprintf(out->reason, sizeof(out->reason), "libEGL load failed"); return; }
    EGLDisplay dpy = EGL_NO_DISPLAY; EGLSurface surf = EGL_NO_SURFACE; EGLContext ctx = EGL_NO_CONTEXT;
    if (!init_offscreen_egl(&g, &dpy, &surf, &ctx)) {
        snprintf(out->reason, sizeof(out->reason), "EGL offscreen init failed");
        return;
    }
    const char *ren = (const char *)g.glGetString(GL_RENDERER);
    snprintf(out->renderer, sizeof(out->renderer), "%s", ren ? ren : "unknown");

    static const char *VS =
        "#version 300 es\n"
        "in vec2 aPos; uniform float uOff;\n"
        "void main(){ gl_Position = vec4(aPos.x + uOff, aPos.y, 0.0, 1.0); }\n";
    static const char *FS =
        "#version 300 es\n"
        "precision mediump float; uniform vec4 uCol; out vec4 oCol;\n"
        "void main(){ oCol = uCol; }\n";
    GLuint prog = compile_program(&g, VS, FS);
    if (!prog) { snprintf(out->reason, sizeof(out->reason), "K4 shader failed"); shutdown_egl(&g, dpy, surf, ctx); return; }

    GLuint fbo = 0, tex = 0, vbo = 0, pbo = 0;
    g.glGenTextures(1, &tex);
    g.glBindTexture(GL_TEXTURE_2D, tex);
    g.glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, PREVIEW_W, PREVIEW_H, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
    g.glGenFramebuffers(1, &fbo);
    g.glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    g.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);

    const float strip[] = { -0.98f, -0.82f,  -0.95f, -0.82f,  -0.98f, 0.82f,  -0.95f, 0.82f };
    g.glGenBuffers(1, &vbo);
    g.glBindBuffer(GL_ARRAY_BUFFER, vbo);
    g.glBufferData(GL_ARRAY_BUFFER, (GLsizeiptr)sizeof(strip), strip, GL_STATIC_DRAW);

    g.glViewport(0, 0, PREVIEW_W, PREVIEW_H);
    g.glClearColor(0.04f, 0.06f, 0.09f, 1.0f);
    g.glClear(GL_COLOR_BUFFER_BIT);
    g.glUseProgram(prog);
    GLint locP = g.glGetAttribLocation(prog, "aPos");
    GLint locO = g.glGetUniformLocation(prog, "uOff");
    GLint locC = g.glGetUniformLocation(prog, "uCol");
    if (locP >= 0) { g.glEnableVertexAttribArray((GLuint)locP); g.glVertexAttribPointer((GLuint)locP, 2, GL_FLOAT, GL_FALSE, 0, (const void *)0); }

    /* 64 rapid draw-call burst stressing glthread command ring + descriptor sets */
    for (int i = 0; i < 64; i++) {
        float t = (float)i / 63.0f;
        if (locO >= 0 && g.glUniform1f) g.glUniform1f(locO, t * 1.92f);
        if (locC >= 0 && g.glUniform4f) g.glUniform4f(locC, 0.1f + 0.85f * t, 0.9f - 0.55f * t, 0.95f, 1.0f);
        g.glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    }

    int pbo_ok = 0;
    g.glPixelStorei(GL_PACK_ALIGNMENT, 4);
    if (g.glMapBufferRange && g.glUnmapBuffer) {
        g.glGenBuffers(1, &pbo);
        g.glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
        g.glBufferData(GL_PIXEL_PACK_BUFFER, (GLsizeiptr)PREVIEW_BYTES, NULL, GL_STREAM_READ);
        g.glReadPixels(0, 0, PREVIEW_W, PREVIEW_H, GL_RGBA, GL_UNSIGNED_BYTE, (void *)0);
        if (g.glFenceSync && g.glClientWaitSync && g.glDeleteSync) {
            GLsync syn = g.glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            if (syn) { g.glClientWaitSync(syn, GL_SYNC_FLUSH_COMMANDS_BIT, 500000000ull); g.glDeleteSync(syn); }
        } else {
            g.glFinish();
        }
        const uint8_t *m = (const uint8_t *)g.glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, (GLsizeiptr)PREVIEW_BYTES, GL_MAP_READ_BIT);
        if (m) {
            out->crc = fnv1a_32(m, PREVIEW_BYTES);
            out->preview_written = write_preview_rgba(preview_path, m, 1);
            const uint8_t *mid = m + ((size_t)(PREVIEW_H / 2) * PREVIEW_W + (size_t)(PREVIEW_W / 2)) * 4u;
            if ((int)mid[0] + (int)mid[1] + (int)mid[2] > 200) pbo_ok = 1;
            g.glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
        }
        g.glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        g.glDeleteBuffers(1, &pbo);
    }
    GLenum err = g.glGetError();
    if (err == 0 && pbo_ok) {
        out->pass = 1;
    } else {
        snprintf(out->reason, sizeof(out->reason), "K4 glthread/PBO burst failed (glErr=0x%x pbo_ok=%d)", err, pbo_ok);
    }

    g.glDeleteBuffers(1, &vbo);
    g.glDeleteProgram(prog);
    g.glDeleteFramebuffers(1, &fbo);
    g.glDeleteTextures(1, &tex);
    shutdown_egl(&g, dpy, surf, ctx);
}

static void run_k5_wsi_pixel(const char *preview_path, KernelOutcome *out) {
    const char *disp_env = getenv("DISPLAY");
    if (!disp_env || !disp_env[0]) {
        /* R14 (audit CC-7): the builder exports ENTROPIC_K5_REQUIRE_X11 when it could
         * not start Xvfb. An X11 WSI recipe must FAIL with the true reason — the old
         * silent degradation to the offscreen K1 shader test sealed
         * "pixelGatePassed=true" for a lane that never presented to any server, and
         * the chamber contradicted the sealed adapter. (Without the flag — a
         * standalone bench invocation — the legacy K1 fallback stays.) */
        if (getenv("ENTROPIC_K5_REQUIRE_X11") != NULL) {
            snprintf(out->reason, sizeof(out->reason), "Xvfb unavailable: WSI present test needs an X server");
            out->pass = 0;
            return;
        }
        /* Fallback when no X11 server is active: verify offscreen K1 passes cleanly */
        run_k1_shader_core(preview_path, 3, out);
        return;
    }

    void *xlib = dlopen("libX11.so.6", RTLD_NOW | RTLD_LOCAL);
    if (!xlib) { snprintf(out->reason, sizeof(out->reason), "libX11.so.6 unavailable"); return; }
    PFN_XOpenDisplay    pOpen    = (PFN_XOpenDisplay)dlsym(xlib, "XOpenDisplay");
    PFN_XCloseDisplay   pClose   = (PFN_XCloseDisplay)dlsym(xlib, "XCloseDisplay");
    PFN_XDefaultScreen  pScr     = (PFN_XDefaultScreen)dlsym(xlib, "XDefaultScreen");
    PFN_XRootWindow     pRoot    = (PFN_XRootWindow)dlsym(xlib, "XRootWindow");
    PFN_XDefaultVisual  pVis     = (PFN_XDefaultVisual)dlsym(xlib, "XDefaultVisual");
    PFN_XDefaultDepth   pDepth   = (PFN_XDefaultDepth)dlsym(xlib, "XDefaultDepth");
    PFN_XCreateColormap pCmap    = (PFN_XCreateColormap)dlsym(xlib, "XCreateColormap");
    PFN_XCreateWindow   pWin     = (PFN_XCreateWindow)dlsym(xlib, "XCreateWindow");
    PFN_XMapRaised      pMap     = (PFN_XMapRaised)dlsym(xlib, "XMapRaised");
    PFN_XDestroyWindow  pDestWin = (PFN_XDestroyWindow)dlsym(xlib, "XDestroyWindow");
    PFN_XFreeColormap   pFreeCm  = (PFN_XFreeColormap)dlsym(xlib, "XFreeColormap");
    PFN_XSync           pSync    = (PFN_XSync)dlsym(xlib, "XSync");
    PFN_XGetImage       pGetImg  = (PFN_XGetImage)dlsym(xlib, "XGetImage");

    XDisplay *xdpy = (pOpen && pScr && pRoot && pVis && pDepth && pCmap && pWin && pMap && pSync && pGetImg)
        ? pOpen(disp_env) : NULL;
    if (!xdpy) {
        snprintf(out->reason, sizeof(out->reason), "XOpenDisplay(%s) failed", disp_env);
        dlclose(xlib);
        return;
    }

    int scr = pScr(xdpy);
    XWindow root = pRoot(xdpy, scr);
    XVisualMin *vis = pVis(xdpy, scr);
    int depth = pDepth(xdpy, scr);
    XColormap cmap = pCmap(xdpy, root, vis, 0);
    XSetWindowAttributesMin swa;
    memset(&swa, 0, sizeof(swa));
    swa.colormap = cmap;
    swa.background_pixel = 0x00112233ul;
    swa.override_redirect = 1;
    XWindow win = pWin(xdpy, root, 0, 0, PREVIEW_W, PREVIEW_H, 0, depth, 1 /*InputOutput*/, vis,
                       (1ul << 13) | (1ul << 1) | (1ul << 9) /* CWColormap|CWBackPixel|CWOverrideRedirect */, &swa);
    pMap(xdpy, win);
    pSync(xdpy, 0);
    usleep(30000);

    GlApi g;
    if (!load_gl_api(&g)) {
        snprintf(out->reason, sizeof(out->reason), "libEGL load failed for K5");
        pDestWin(xdpy, win); pFreeCm(xdpy, cmap); pClose(xdpy); dlclose(xlib);
        return;
    }
    EGLDisplay edpy = g.eglGetDisplay(xdpy);
    EGLint maj = 0, min = 0;
    if (edpy == EGL_NO_DISPLAY || !g.eglInitialize(edpy, &maj, &min)) {
        snprintf(out->reason, sizeof(out->reason), "eglInitialize(X11) failed");
        pDestWin(xdpy, win); pFreeCm(xdpy, cmap); pClose(xdpy); dlclose(xlib);
        return;
    }
    g.eglBindAPI(EGL_OPENGL_ES_API);
    static const EGLint cfgA[] = {
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8,
        EGL_NONE
    };
    EGLConfig cfg = NULL; EGLint nc = 0;
    if (!g.eglChooseConfig(edpy, cfgA, &cfg, 1, &nc) || nc == 0) {
        snprintf(out->reason, sizeof(out->reason), "eglChooseConfig(X11) returned 0");
        g.eglTerminate(edpy); pDestWin(xdpy, win); pFreeCm(xdpy, cmap); pClose(xdpy); dlclose(xlib);
        return;
    }
    EGLSurface esurf = g.eglCreateWindowSurface(edpy, cfg, (uintptr_t)win, NULL);
    static const EGLint c2[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
    EGLContext ectx = g.eglCreateContext(edpy, cfg, EGL_NO_CONTEXT, c2);
    if (esurf == EGL_NO_SURFACE || ectx == EGL_NO_CONTEXT || !g.eglMakeCurrent(edpy, esurf, esurf, ectx)) {
        snprintf(out->reason, sizeof(out->reason), "eglMakeCurrent(X11) failed");
        shutdown_egl(&g, edpy, esurf, ectx);
        pDestWin(xdpy, win); pFreeCm(xdpy, cmap); pClose(xdpy); dlclose(xlib);
        return;
    }

    const char *ren = (const char *)g.glGetString(GL_RENDERER);
    snprintf(out->renderer, sizeof(out->renderer), "%s", ren ? ren : "unknown");

    /* Draw 4 vivid quadrant blocks + center timeline bar across 3 swaps so proxy/DRI3 both present */
    g.glViewport(0, 0, PREVIEW_W, PREVIEW_H);
    g.glEnable(GL_SCISSOR_TEST);
    for (int f = 0; f < 3; f++) {
        g.glScissor(0, 0, PREVIEW_W, PREVIEW_H);
        g.glClearColor(0.05f, 0.08f, 0.12f, 1.0f); g.glClear(GL_COLOR_BUFFER_BIT);
        g.glScissor(8, PREVIEW_H / 2 + 4, PREVIEW_W / 2 - 12, PREVIEW_H / 2 - 12);
        g.glClearColor(0.0f, 0.90f, 1.0f, 1.0f);   g.glClear(GL_COLOR_BUFFER_BIT); /* Top-Left: Cyan */
        g.glScissor(PREVIEW_W / 2 + 4, PREVIEW_H / 2 + 4, PREVIEW_W / 2 - 12, PREVIEW_H / 2 - 12);
        g.glClearColor(0.06f, 0.78f, 0.48f, 1.0f); g.glClear(GL_COLOR_BUFFER_BIT); /* Top-Right: Emerald */
        g.glScissor(8, 8, PREVIEW_W / 2 - 12, PREVIEW_H / 2 - 12);
        g.glClearColor(0.96f, 0.62f, 0.04f, 1.0f); g.glClear(GL_COLOR_BUFFER_BIT); /* Bottom-Left: Amber */
        g.glScissor(PREVIEW_W / 2 + 4, 8, PREVIEW_W / 2 - 12, PREVIEW_H / 2 - 12);
        g.glClearColor(0.86f, 0.20f, 0.86f, 1.0f); g.glClear(GL_COLOR_BUFFER_BIT); /* Bottom-Right: Magenta */
        g.glFinish();
        g.eglSwapBuffers(edpy, esurf);
    }
    g.glDisable(GL_SCISSOR_TEST);
    pSync(xdpy, 0);
    usleep(20000);

    /* Read ACTUAL X11 window framebuffer via XGetImage (proves pixels crossed WSI/libEGL_entropic!) */
    XImageMin *ximg = pGetImg(xdpy, win, 0, 0, PREVIEW_W, PREVIEW_H, ~0ul, 2 /*ZPixmap*/);
    if (ximg && ximg->data) {
        uint8_t *rgba = (uint8_t *)malloc(PREVIEW_BYTES);
        if (rgba) {
            for (int y = 0; y < PREVIEW_H; y++) {
                const uint8_t *srow = (const uint8_t *)ximg->data + (size_t)y * (size_t)ximg->bytes_per_line;
                uint8_t *drow = rgba + (size_t)y * PREVIEW_W * 4u;
                if (ximg->bits_per_pixel == 32) {
                    for (int x = 0; x < PREVIEW_W; x++) {
                        /* X11 ZPixmap 32-bit is BGRX on little-endian ARM64 */
                        drow[x * 4 + 0] = srow[x * 4 + 2];
                        drow[x * 4 + 1] = srow[x * 4 + 1];
                        drow[x * 4 + 2] = srow[x * 4 + 0];
                        drow[x * 4 + 3] = 255u;
                    }
                } else if (ximg->f.get_pixel) {
                    for (int x = 0; x < PREVIEW_W; x++) {
                        unsigned long pv = ximg->f.get_pixel(ximg, x, y);
                        drow[x * 4 + 0] = (uint8_t)((pv >> 16) & 0xFFu);
                        drow[x * 4 + 1] = (uint8_t)((pv >> 8) & 0xFFu);
                        drow[x * 4 + 2] = (uint8_t)(pv & 0xFFu);
                        drow[x * 4 + 3] = 255u;
                    }
                }
            }
            out->crc = fnv1a_32(rgba, PREVIEW_BYTES);
            out->preview_written = write_preview_rgba(preview_path, rgba, 0);

            /* Top-left (x=80, y=45 in X11 top-down) must be Cyan (R<30, G>190, B>210)
             * Bottom-right (x=240, y=135 in X11 top-down) must be Magenta (R>180, G<80, B>180) */
            const uint8_t *tl = rgba + ((size_t)45 * PREVIEW_W + 80u) * 4u;
            const uint8_t *br = rgba + ((size_t)135 * PREVIEW_W + 240u) * 4u;
            int tl_ok = (tl[0] < 35 && tl[1] > 180 && tl[2] > 200);
            int br_ok = (br[0] > 170 && br[1] < 90 && br[2] > 170);
            if (tl_ok && br_ok) {
                out->pass = 1;
            } else {
                snprintf(out->reason, sizeof(out->reason), "K5 X11 pixel drop: TL=%u,%u,%u BR=%u,%u,%u (expected Cyan/Magenta)",
                         tl[0], tl[1], tl[2], br[0], br[1], br[2]);
            }
            free(rgba);
        }
        if (ximg->f.destroy_image) ximg->f.destroy_image(ximg);
    } else {
        snprintf(out->reason, sizeof(out->reason), "K5 XGetImage returned NULL");
    }

    shutdown_egl(&g, edpy, esurf, ectx);
    pDestWin(xdpy, win);
    pFreeCm(xdpy, cmap);
    pClose(xdpy);
    dlclose(xlib);
}

static void run_k5_dmabuf_stride(KernelOutcome *out) {
    void *vklib = dlopen("libvulkan.so.1", RTLD_NOW | RTLD_LOCAL);
    if (!vklib) vklib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!vklib) { snprintf(out->reason, sizeof(out->reason), "libvulkan load failed"); return; }

    PFN_vkGetInstanceProcAddr gipa = (PFN_vkGetInstanceProcAddr)dlsym(vklib, "vkGetInstanceProcAddr");
    PFN_vkCreateInstance pCreateInst = gipa ? (PFN_vkCreateInstance)gipa(NULL, "vkCreateInstance") : NULL;
    if (!pCreateInst) { snprintf(out->reason, sizeof(out->reason), "vkCreateInstance missing"); dlclose(vklib); return; }

    VkApplicationInfo app;
    memset(&app, 0, sizeof(app));
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.pApplicationName = "entropic-dmabuf-probe";
    app.apiVersion = VK_MAKE_VERSION(1, 1, 0);
    VkInstanceCreateInfo ici;
    memset(&ici, 0, sizeof(ici));
    ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    ici.pApplicationInfo = &app;
    VkInstance inst = NULL;
    if (pCreateInst(&ici, NULL, &inst) != VK_SUCCESS || !inst) {
        snprintf(out->reason, sizeof(out->reason), "vkCreateInstance failed");
        dlclose(vklib);
        return;
    }

    PFN_vkDestroyInstance pDestroyInst = (PFN_vkDestroyInstance)gipa(inst, "vkDestroyInstance");
    PFN_vkEnumeratePhysicalDevices pEnumDevs = (PFN_vkEnumeratePhysicalDevices)gipa(inst, "vkEnumeratePhysicalDevices");
    PFN_vkGetPhysicalDeviceProperties pGetProps = (PFN_vkGetPhysicalDeviceProperties)gipa(inst, "vkGetPhysicalDeviceProperties");
    PFN_vkGetPhysicalDeviceQueueFamilyProperties pGetQ = (PFN_vkGetPhysicalDeviceQueueFamilyProperties)gipa(inst, "vkGetPhysicalDeviceQueueFamilyProperties");
    PFN_vkGetPhysicalDeviceMemoryProperties pGetMem = (PFN_vkGetPhysicalDeviceMemoryProperties)gipa(inst, "vkGetPhysicalDeviceMemoryProperties");
    PFN_vkCreateDevice pCreateDev = (PFN_vkCreateDevice)gipa(inst, "vkCreateDevice");
    PFN_vkGetDeviceProcAddr gdpa = (PFN_vkGetDeviceProcAddr)gipa(inst, "vkGetDeviceProcAddr");

    uint32_t gcnt = 1;
    VkPhysicalDevice pd = NULL;
    VkResult erc = pEnumDevs ? pEnumDevs(inst, &gcnt, &pd) : VK_ERROR_INITIALIZATION_FAILED;
    /* B3: enumerating with gcnt=1 on a multi-device stack (Turnip + lavapipe) legally
     * returns VK_INCOMPLETE with a valid device in pd — treating it as failure made
     * the kernel report "no VkPhysicalDevice" on exactly the devices it targets. */
    if (!pEnumDevs || (erc != VK_SUCCESS && erc != VK_INCOMPLETE) || !pd) {
        snprintf(out->reason, sizeof(out->reason), "no VkPhysicalDevice");
        if (pDestroyInst) pDestroyInst(inst, NULL);
        dlclose(vklib);
        return;
    }
    if (pGetProps) {
        VkPhysicalDevicePropertiesPadded pp;
        memset(&pp, 0, sizeof(pp));
        pGetProps(pd, &pp);
        snprintf(out->renderer, sizeof(out->renderer), "%s", pp.deviceName);
    }

    uint32_t qcnt = 0;
    pGetQ(pd, &qcnt, NULL);
    VkQueueFamilyProperties qfs[8];
    if (qcnt > 8) qcnt = 8;
    pGetQ(pd, &qcnt, qfs);
    uint32_t qidx = 0;
    for (uint32_t i = 0; i < qcnt; i++) {
        if (qfs[i].queueFlags & 1u) { qidx = i; break; }
    }

    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci;
    memset(&qci, 0, sizeof(qci));
    qci.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    qci.queueFamilyIndex = qidx;
    qci.queueCount = 1;
    qci.pQueuePriorities = &prio;

    const char *exts[2] = { "VK_KHR_external_memory_fd", "VK_EXT_external_memory_dma_buf" };
    VkDeviceCreateInfo dci;
    memset(&dci, 0, sizeof(dci));
    dci.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    dci.queueCreateInfoCount = 1;
    dci.pQueueCreateInfos = &qci;
    dci.enabledExtensionCount = 2;
    dci.ppEnabledExtensionNames = exts;

    VkDevice dev = NULL;
    if (!pCreateDev || pCreateDev(pd, &dci, NULL, &dev) != VK_SUCCESS || !dev) {
        snprintf(out->reason, sizeof(out->reason), "VkDevice lacks VK_EXT_external_memory_dma_buf");
        if (pDestroyInst) pDestroyInst(inst, NULL);
        dlclose(vklib);
        return;
    }

    PFN_vkDestroyDevice pDestroyDev = (PFN_vkDestroyDevice)gdpa(dev, "vkDestroyDevice");
    PFN_vkCreateImage pCreateImg = (PFN_vkCreateImage)gdpa(dev, "vkCreateImage");
    PFN_vkDestroyImage pDestroyImg = (PFN_vkDestroyImage)gdpa(dev, "vkDestroyImage");
    PFN_vkGetImageMemoryRequirements pGetReq = (PFN_vkGetImageMemoryRequirements)gdpa(dev, "vkGetImageMemoryRequirements");
    PFN_vkGetImageSubresourceLayout pGetLayout = (PFN_vkGetImageSubresourceLayout)gdpa(dev, "vkGetImageSubresourceLayout");
    PFN_vkAllocateMemory pAllocMem = (PFN_vkAllocateMemory)gdpa(dev, "vkAllocateMemory");
    PFN_vkFreeMemory pFreeMem = (PFN_vkFreeMemory)gdpa(dev, "vkFreeMemory");
    PFN_vkBindImageMemory pBindMem = (PFN_vkBindImageMemory)gdpa(dev, "vkBindImageMemory");
    PFN_vkGetMemoryFdKHR pGetFd = (PFN_vkGetMemoryFdKHR)gdpa(dev, "vkGetMemoryFdKHR");

    VkPhysicalDeviceMemoryProperties mp;
    memset(&mp, 0, sizeof(mp));
    pGetMem(pd, &mp);

    const uint32_t widths[2] = { 256u, 320u };
    const uint32_t heights[2] = { 64u, 180u };
    int pitches[2] = { 0, 0 };
    int export_ok = 1;

    for (int t = 0; t < 2; t++) {
        VkExternalMemoryImageCreateInfo emi;
        memset(&emi, 0, sizeof(emi));
        emi.sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO;
        emi.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT;

        VkImageCreateInfo imci;
        memset(&imci, 0, sizeof(imci));
        imci.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
        imci.pNext = &emi;
        imci.imageType = VK_IMAGE_TYPE_2D;
        imci.format = VK_FORMAT_B8G8R8A8_UNORM;
        imci.extent[0] = widths[t];
        imci.extent[1] = heights[t];
        imci.extent[2] = 1u;
        imci.mipLevels = 1u;
        imci.arrayLayers = 1u;
        imci.samples = VK_SAMPLE_COUNT_1_BIT;
        imci.tiling = VK_IMAGE_TILING_LINEAR;
        imci.usage = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
        imci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        imci.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

        VkImage img = 0;
        if (!pCreateImg || pCreateImg(dev, &imci, NULL, &img) != VK_SUCCESS || !img) {
            export_ok = 0;
            snprintf(out->reason, sizeof(out->reason), "vkCreateImage(DMA_BUF_LINEAR %ux%u) failed", widths[t], heights[t]);
            break;
        }
        VkImageSubresource sub = { VK_IMAGE_ASPECT_COLOR_BIT, 0u, 0u };
        VkSubresourceLayout lay;
        memset(&lay, 0, sizeof(lay));
        if (pGetLayout) pGetLayout(dev, img, &sub, &lay);
        pitches[t] = (int)lay.rowPitch;

        VkMemoryRequirements req;
        memset(&req, 0, sizeof(req));
        pGetReq(dev, img, &req);
        int midx = -1;
        for (uint32_t m = 0; m < mp.memoryTypeCount && m < 32; m++) {
            if (req.memoryTypeBits & (1u << m)) { midx = (int)m; break; }
        }
        VkExportMemoryAllocateInfo emai;
        memset(&emai, 0, sizeof(emai));
        emai.sType = VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO;
        emai.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT;
        VkMemoryAllocateInfo mai;
        memset(&mai, 0, sizeof(mai));
        mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        mai.pNext = &emai;
        mai.allocationSize = req.size;
        mai.memoryTypeIndex = (uint32_t)(midx >= 0 ? midx : 0);

        VkDeviceMemory mem = 0;
        if (midx < 0 || !pAllocMem || pAllocMem(dev, &mai, NULL, &mem) != VK_SUCCESS || !mem) {
            export_ok = 0;
            snprintf(out->reason, sizeof(out->reason), "vkAllocateMemory(EXPORT_DMABUF) failed (kgsl stub?)");
            pDestroyImg(dev, img, NULL);
            break;
        }
        pBindMem(dev, img, mem, 0);
        int dfd = -1;
        VkMemoryGetFdInfoKHR fg;
        memset(&fg, 0, sizeof(fg));
        fg.sType = VK_STRUCTURE_TYPE_MEMORY_GET_FD_INFO_KHR;
        fg.memory = mem;
        fg.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT;
        VkResult fr = pGetFd ? pGetFd(dev, &fg, &dfd) : -1;
        if (fr != VK_SUCCESS || dfd < 0) {
            export_ok = 0;
            snprintf(out->reason, sizeof(out->reason), "vkGetMemoryFdKHR(DMA_BUF) returned %d (KGSL export stubbed)", fr);
        } else {
            close(dfd);
        }
        pDestroyImg(dev, img, NULL);
        pFreeMem(dev, mem, NULL);
        if (!export_ok) break;
    }

    out->pitch_256 = pitches[0];
    out->pitch_320 = pitches[1];
    out->pitch_align = (pitches[0] > 0 && (pitches[0] % 512) == 0 && (pitches[1] % 512) == 0) ? 512
                     : (pitches[0] > 0 && (pitches[0] % 256) == 0 && (pitches[1] % 256) == 0) ? 256 : 64;
    out->dmabuf_export_ok = export_ok;
    out->pass = export_ok;

    if (pDestroyDev) pDestroyDev(dev, NULL);
    if (pDestroyInst) pDestroyInst(inst, NULL);
    dlclose(vklib);
}

/* ==================== PERSISTENT FORK-ISOLATED BENCH SERVER ==================== */

static int exec_single_kernel(const char *kernel, int seq, const char *preview_path, int out_fd) {
    alarm(3); /* Hard 3s GPU hang watchdog */
    KernelOutcome out;
    memset(&out, 0, sizeof(out));
    if (strcmp(kernel, "K1_SHADER_CORE") == 0)           run_k1_shader_core(preview_path, seq, &out);
    else if (strcmp(kernel, "K2_TILE_BINNING") == 0)     run_k2_tile_binning(preview_path, &out);
    else if (strcmp(kernel, "K3_COMPRESSION_UBWC") == 0) run_k3_compression_ubwc(preview_path, &out);
    else if (strcmp(kernel, "K4_GL_TRANSLATOR") == 0)    run_k4_gl_translator(preview_path, &out);
    else if (strcmp(kernel, "K5_WSI_PIXEL") == 0)        run_k5_wsi_pixel(preview_path, &out);
    else if (strcmp(kernel, "K5_DMABUF_STRIDE") == 0)    run_k5_dmabuf_stride(&out);
    else snprintf(out.reason, sizeof(out.reason), "unknown kernel %s", kernel);

    if (!out.pass && !out.preview_written) {
        draw_preview_fail_pattern(preview_path, 210u, 36u, 58u);
        out.preview_written = 1;
    }
    if (out_fd >= 0) {
        ssize_t wr = write(out_fd, &out, sizeof(out));
        (void)wr;
        close(out_fd);
    }
    return out.pass ? 0 : 1;
}

static int run_server_loop(const char *self_exe, const char *preview_path) {
    printf("{\"type\":\"ready\",\"pid\":%d,\"preview_w\":%d,\"preview_h\":%d}\n",
           (int)getpid(), PREVIEW_W, PREVIEW_H);
    fflush(stdout);

    /* R10-39: a RUN line longer than the old 4095-byte buffer was processed as a
     * complete command with the SET value cut mid-token and every trailing token
     * silently dropped — no guard, no diagnostic. Grow to 64KB and drain+skip (with a
     * loud stderr line) anything that still overflows. */
    static char line[65536];
    while (fgets(line, sizeof(line), stdin) != NULL) {
        size_t len = strlen(line);
        if (len == sizeof(line) - 1 && line[len - 1] != '\n') {
            int ch;
            while ((ch = getchar()) != EOF && ch != '\n') { /* drain */ }
            fprintf(stderr, "[BENCH] line over %zu bytes dropped\n", sizeof(line) - 1);
            continue;
        }
        while (len > 0 && (line[len - 1] == '\n' || line[len - 1] == '\r')) line[--len] = '\0';
        if (len == 0) continue;
        if (strcmp(line, "QUIT") == 0) break;
        if (strncmp(line, "RUN ", 4) != 0) continue;

        char *toks[96];
        int ntok = 0;
        char *savep = NULL;
        for (char *t = strtok_r(line + 4, " ", &savep); t && ntok < 96; t = strtok_r(NULL, " ", &savep)) {
            toks[ntok++] = t;
        }
        if (ntok < 2) continue;
        const char *kernel = toks[0];
        const char *seq_str = toks[1];
        int seq = atoi(seq_str);

        int pfd[2];
        if (pipe(pfd) != 0) continue;
        uint64_t t0 = now_us();
        pid_t pid = fork();
        if (pid == 0) {
            close(pfd[0]);
            for (int i = 2; i < ntok; i++) {
                if (strncmp(toks[i], "SET:", 4) == 0) {
                    char *eq = strchr(toks[i] + 4, '=');
                    if (eq) {
                        *eq = '\0';
                        setenv(toks[i] + 4, eq + 1, 1);
                    }
                } else if (strncmp(toks[i], "UNSET:", 6) == 0) {
                    unsetenv(toks[i] + 6);
                }
            }
            /* Re-exec self inside the same PRoot so ld-linux-aarch64.so.1 freshly parses LD_LIBRARY_PATH & LD_PRELOAD */
            char fd_str[24];
            snprintf(fd_str, sizeof(fd_str), "%d", pfd[1]);
            char *argv_child[7];
            argv_child[0] = (char *)(self_exe ? self_exe : "/usr/local/bin/entropic-cube-bench");
            argv_child[1] = (char *)"--exec-kernel";
            argv_child[2] = (char *)kernel;
            argv_child[3] = (char *)seq_str;
            argv_child[4] = (char *)preview_path;
            argv_child[5] = fd_str;
            argv_child[6] = NULL;
            execv(argv_child[0], argv_child);
            /* Fallback in-process if execv ever fails */
            _exit(exec_single_kernel(kernel, seq, preview_path, pfd[1]));
        }

        close(pfd[1]);
        KernelOutcome out;
        memset(&out, 0, sizeof(out));
        ssize_t got = 0;
        int hard_killed = 0;
        const uint64_t deadline_us = t0 + 4200000ull; /* 4.2s hard SIGKILL ceiling above child's 3s alarm() */
        while (got < (ssize_t)sizeof(out)) {
            uint64_t now = now_us();
            if (now >= deadline_us) {
                kill(pid, SIGKILL);
                hard_killed = 1;
                break;
            }
            int wait_ms = (int)((deadline_us - now) / 1000ull);
            if (wait_ms < 1) wait_ms = 1;
            if (wait_ms > 500) wait_ms = 500;
            struct pollfd pf;
            pf.fd = pfd[0];
            pf.events = POLLIN | POLLHUP | POLLERR;
            pf.revents = 0;
            int pr = poll(&pf, 1, wait_ms);
            if (pr < 0) {
                if (errno == EINTR) continue;
                break;
            }
            if (pr == 0) continue;
            ssize_t r = read(pfd[0], ((uint8_t *)&out) + got, sizeof(out) - (size_t)got);
            if (r < 0) {
                if (errno == EINTR) continue;
                break;
            }
            if (r == 0) break;
            got += r;
        }
        close(pfd[0]);

        int status = 0;
        waitpid(pid, &status, 0);
        uint64_t dt_ms = (now_us() - t0) / 1000ull;

        int sig = 0;
        if (hard_killed) {
            sig = SIGKILL;
            out.pass = 0;
            snprintf(out.reason, sizeof(out.reason), "Child hard-killed after %llums (GPU_HANG_HARDKILL)", (unsigned long long)dt_ms);
            draw_preview_fail_pattern(preview_path, 239u, 68u, 68u);
            out.preview_written = 1;
        } else if (WIFSIGNALED(status)) {
            sig = WTERMSIG(status);
            out.pass = 0;
            snprintf(out.reason, sizeof(out.reason), "Child terminated by signal %d (%s)",
                     sig, sig == 14 ? "GPU_HANG_TIMEOUT" : sig == 11 ? "SIGSEGV" : sig == 6 ? "SIGABRT" : "SIGNAL");
            draw_preview_fail_pattern(preview_path, 239u, 68u, 68u);
            out.preview_written = 1;
        } else if (got < (ssize_t)sizeof(out)) {
            out.pass = 0;
            snprintf(out.reason, sizeof(out.reason), "Child exited rc=%d without verdict", WEXITSTATUS(status));
            draw_preview_fail_pattern(preview_path, 239u, 68u, 68u);
            out.preview_written = 1;
        }

        char esc_ren[240], esc_ver[160], esc_rsn[240];
        json_escape(out.renderer, esc_ren, sizeof(esc_ren));
        json_escape(out.version, esc_ver, sizeof(esc_ver));
        json_escape(out.reason, esc_rsn, sizeof(esc_rsn));

        printf(
            "{\"type\":\"result\",\"kernel\":\"%s\",\"seq\":%d,\"pass\":%d,\"signal\":%d,"
            "\"ms\":%llu,\"crc\":\"0x%08x\",\"msaa4\":%d,\"dmabuf_ok\":%d,"
            "\"pitch_256\":%d,\"pitch_320\":%d,\"pitch_align\":%d,\"preview\":%d,"
            "\"renderer\":\"%s\",\"version\":\"%s\",\"reason\":\"%s\"}\n",
            kernel, seq, out.pass, sig, (unsigned long long)dt_ms,
            out.crc, out.msaa4_ok, out.dmabuf_export_ok,
            out.pitch_256, out.pitch_320, out.pitch_align, out.preview_written,
            esc_ren, esc_ver, esc_rsn
        );
        fflush(stdout);
    }
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--probe-silicon") == 0) {
        return cmd_probe_silicon();
    }
    if (argc >= 3 && strcmp(argv[1], "--server") == 0) {
        return run_server_loop(argv[0], argv[2]);
    }
    if (argc >= 6 && strcmp(argv[1], "--exec-kernel") == 0) {
        return exec_single_kernel(argv[2], atoi(argv[3]), argv[4], atoi(argv[5]));
    }
    fprintf(stderr, "Usage: %s --probe-silicon | --server <preview.rgba>\n", argv[0]);
    return 2;
}
