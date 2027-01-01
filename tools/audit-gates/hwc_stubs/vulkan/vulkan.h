/* Minimal Vulkan compile stub for host unit-test compilation of entropic_hwc.c.
 *
 * entropic_hwc.c is built with VK_NO_PROTOTYPES and dlsym()s every function
 * through the PFN typedefs below, so this header only needs the TYPES,
 * STRUCTS, CONSTANTS and PFN signatures the production TU references — no
 * implementations. Enum values marked "placeholder" are compile-only: the
 * unit tests never execute any Vulkan code path. Production builds use the
 * real Khronos <vulkan/vulkan.h> from the NDK. */
#ifndef _STUB_VULKAN_H
#define _STUB_VULKAN_H

#include <stdint.h>
#include <stddef.h>

#ifndef VK_NO_PROTOTYPES
#define VK_NO_PROTOTYPES
#endif
#define VK_MAKE_VERSION(major, minor, patch) \
    (((uint32_t)(major) << 22) | ((uint32_t)(minor) << 12) | (uint32_t)(patch))
#define VK_API_VERSION_1_1 VK_MAKE_VERSION(1, 1, 0)
#define VK_NULL_HANDLE 0
#define VK_TRUE 1

struct AHardwareBuffer;

#define VK_DEFINE_HANDLE(obj) typedef struct obj##_T *obj;

VK_DEFINE_HANDLE(VkInstance)
VK_DEFINE_HANDLE(VkPhysicalDevice)
VK_DEFINE_HANDLE(VkDevice)
VK_DEFINE_HANDLE(VkQueue)
VK_DEFINE_HANDLE(VkCommandPool)
VK_DEFINE_HANDLE(VkCommandBuffer)
VK_DEFINE_HANDLE(VkImage)
VK_DEFINE_HANDLE(VkBuffer)
VK_DEFINE_HANDLE(VkDeviceMemory)
VK_DEFINE_HANDLE(VkFence)
VK_DEFINE_HANDLE(VkSemaphore)

typedef uint64_t    VkDeviceSize;
typedef uint32_t    VkFlags;
typedef uint32_t    VkBool32;

typedef enum VkResult {
    VK_SUCCESS = 0,
    VK_ERROR_INITIALIZATION_FAILED = -3, /* placeholder value */
    VK_ERROR_OUT_OF_HOST_MEMORY = -1,
} VkResult;

typedef enum VkFormat {
    VK_FORMAT_UNDEFINED = 0,
    VK_FORMAT_R8G8B8A8_UNORM = 37,
    VK_FORMAT_B8G8R8A8_UNORM = 44,
} VkFormat;

typedef enum VkImageLayout {
    VK_IMAGE_LAYOUT_UNDEFINED = 0,
    VK_IMAGE_LAYOUT_GENERAL = 1,
    VK_IMAGE_LAYOUT_PREINITIALIZED = 2,
    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL = 3,
    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL = 4,
} VkImageLayout;

typedef enum VkImageType     { VK_IMAGE_TYPE_2D = 1 } VkImageType;
typedef enum VkImageTiling   { VK_IMAGE_TILING_LINEAR = 1, VK_IMAGE_TILING_OPTIMAL = 2 } VkImageTiling;
typedef enum VkSharingMode   { VK_SHARING_MODE_EXCLUSIVE = 0 } VkSharingMode;
typedef enum VkFilter        { VK_FILTER_LINEAR = 1 } VkFilter;
typedef enum VkCommandBufferLevel { VK_COMMAND_BUFFER_LEVEL_PRIMARY = 0 } VkCommandBufferLevel;

typedef VkFlags VkImageUsageFlags;
typedef VkFlags VkImageCreateFlags;
typedef VkFlags VkImageAspectFlags;
typedef VkFlags VkAccessFlags;
typedef VkFlags VkCommandPoolCreateFlags;
typedef VkFlags VkCommandBufferUsageFlags;
typedef VkFlags VkFenceCreateFlags;
typedef VkFlags VkQueueFlags;
typedef VkFlags VkMemoryPropertyFlags;
typedef VkFlags VkMemoryHeapFlags;
typedef VkFlags VkPipelineStageFlags;
typedef VkFlags VkDependencyFlags;
typedef VkFlags VkExternalMemoryHandleTypeFlags;
typedef VkFlags VkExternalFenceHandleTypeFlags;

enum {
    VK_IMAGE_USAGE_SAMPLED_BIT = 0x00000004,
    VK_IMAGE_USAGE_TRANSFER_SRC_BIT = 0x00000001,
    VK_IMAGE_USAGE_TRANSFER_DST_BIT = 0x00000002,
};
enum {
    VK_IMAGE_ASPECT_COLOR_BIT = 0x00000001,
};
enum {
    VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT = 0x00000002,
};
enum {
    VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT = 0x00000001,
};
enum {
    VK_ACCESS_TRANSFER_READ_BIT = 0x00000800,
    VK_ACCESS_TRANSFER_WRITE_BIT = 0x00001000,
    VK_ACCESS_MEMORY_READ_BIT = 0x00008000,
    VK_ACCESS_MEMORY_WRITE_BIT = 0x00010000,
};
enum {
    VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT = 0x00000001,
    VK_PIPELINE_STAGE_TRANSFER_BIT = 0x00001000,
    VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT = 0x00002000,
};
enum {
    VK_QUEUE_GRAPHICS_BIT = 0x00000001,
};
enum {
    VK_SAMPLE_COUNT_1_BIT = 0x00000001,
};
enum {
    VK_QUEUE_FAMILY_IGNORED = 0xFFFFFFFFU,
};

#define VK_MAX_MEMORY_TYPES 32
#define VK_MAX_MEMORY_HEAPS 16
#define VK_MAX_EXTENSION_NAME_SIZE 256

typedef enum VkStructureType {
    VK_STRUCTURE_TYPE_APPLICATION_INFO = 0,                       /* placeholder values */
    VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO = 1,
    VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO = 2,
    VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO = 3,
    VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO = 5,
    VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO = 8,
    VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO = 12,
    VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO = 13,
    VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO = 14,
    VK_STRUCTURE_TYPE_FENCE_CREATE_INFO = 15,
    VK_STRUCTURE_TYPE_SUBMIT_INFO = 16,
    VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO = 17,
    VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO = 18,
    VK_STRUCTURE_TYPE_EXPORT_FENCE_CREATE_INFO = 19,
    VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR = 20,
    VK_STRUCTURE_TYPE_FENCE_GET_FD_INFO_KHR = 21,
    VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER = 22,
    VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID = 1000129000,
    VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID = 1000129001,
} VkStructureType;

typedef enum VkExternalMemoryHandleTypeFlagBits {
    VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT = 0x00000001,
    VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT = 0x00000200,
    VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID = 0x00000400,
} VkExternalMemoryHandleTypeFlagBits;

typedef enum VkExternalFenceHandleTypeFlagBits {
    VK_EXTERNAL_FENCE_HANDLE_TYPE_SYNC_FD_BIT = 0x00000002,
} VkExternalFenceHandleTypeFlagBits;

typedef struct VkExtent3D {
    uint32_t width;
    uint32_t height;
    uint32_t depth;
} VkExtent3D;

typedef struct VkOffset3D {
    int32_t x;
    int32_t y;
    int32_t z;
} VkOffset3D;

typedef struct VkApplicationInfo {
    VkStructureType sType;
    const void     *pNext;
    const char     *pApplicationName;
    uint32_t        applicationVersion;
    const char     *pEngineName;
    uint32_t        engineVersion;
    uint32_t        apiVersion;
} VkApplicationInfo;

typedef struct VkInstanceCreateInfo {
    VkStructureType          sType;
    const void              *pNext;
    VkFlags                  flags;
    const VkApplicationInfo *pApplicationInfo;
    uint32_t                 enabledLayerCount;
    const char *const       *ppEnabledLayerNames;
    uint32_t                 enabledExtensionCount;
    const char *const       *ppEnabledExtensionNames;
} VkInstanceCreateInfo;

typedef struct VkDeviceQueueCreateInfo {
    VkStructureType  sType;
    const void      *pNext;
    VkFlags          flags;
    uint32_t         queueFamilyIndex;
    uint32_t         queueCount;
    const float     *pQueuePriorities;
} VkDeviceQueueCreateInfo;

typedef struct VkDeviceCreateInfo {
    VkStructureType                  sType;
    const void                      *pNext;
    VkFlags                          flags;
    uint32_t                         queueCreateInfoCount;
    const VkDeviceQueueCreateInfo   *pQueueCreateInfos;
    uint32_t                         enabledLayerCount;
    const char *const               *ppEnabledLayerNames;
    uint32_t                         enabledExtensionCount;
    const char *const               *ppEnabledExtensionNames;
    const void                      *pEnabledFeatures;
} VkDeviceCreateInfo;

typedef struct VkMemoryAllocateInfo {
    VkStructureType sType;
    const void     *pNext;
    VkDeviceSize    allocationSize;
    uint32_t        memoryTypeIndex;
} VkMemoryAllocateInfo;

typedef struct VkMemoryDedicatedAllocateInfo {
    VkStructureType sType;
    const void     *pNext;
    VkImage         image;
    VkBuffer        buffer;
} VkMemoryDedicatedAllocateInfo;

typedef struct VkImportAndroidHardwareBufferInfoANDROID {
    VkStructureType           sType;
    const void               *pNext;
    struct AHardwareBuffer   *buffer;
} VkImportAndroidHardwareBufferInfoANDROID;

typedef struct VkAndroidHardwareBufferPropertiesANDROID {
    VkStructureType sType;
    const void     *pNext;
    VkDeviceSize    allocationSize;
    uint32_t        memoryTypeBits;
} VkAndroidHardwareBufferPropertiesANDROID;

typedef struct VkExternalMemoryImageCreateInfo {
    VkStructureType                    sType;
    const void                        *pNext;
    VkExternalMemoryHandleTypeFlags    handleTypes;
} VkExternalMemoryImageCreateInfo;

typedef struct VkImportMemoryFdInfoKHR {
    VkStructureType                       sType;
    const void                           *pNext;
    VkExternalMemoryHandleTypeFlagBits    handleType;
    int                                   fd;
} VkImportMemoryFdInfoKHR;

typedef struct VkImageCreateInfo {
    VkStructureType          sType;
    const void              *pNext;
    VkImageCreateFlags       flags;
    VkImageType              imageType;
    VkFormat                 format;
    VkExtent3D               extent;
    uint32_t                 mipLevels;
    uint32_t                 arrayLayers;
    VkFlags                  samples;
    VkImageTiling            tiling;
    VkImageUsageFlags        usage;
    VkSharingMode            sharingMode;
    uint32_t                 queueFamilyIndexCount;
    const uint32_t          *pQueueFamilyIndices;
    VkImageLayout            initialLayout;
} VkImageCreateInfo;

typedef struct VkMemoryRequirements {
    VkDeviceSize size;
    VkDeviceSize alignment;
    uint32_t     memoryTypeBits;
} VkMemoryRequirements;

typedef struct VkCommandPoolCreateInfo {
    VkStructureType            sType;
    const void                *pNext;
    VkCommandPoolCreateFlags   flags;
    uint32_t                   queueFamilyIndex;
} VkCommandPoolCreateInfo;

typedef struct VkCommandBufferAllocateInfo {
    VkStructureType         sType;
    const void             *pNext;
    VkCommandPool           commandPool;
    VkCommandBufferLevel    level;
    uint32_t                commandBufferCount;
} VkCommandBufferAllocateInfo;

typedef struct VkCommandBufferBeginInfo {
    VkStructureType               sType;
    const void                   *pNext;
    VkCommandBufferUsageFlags     flags;
    const void                   *pInheritanceInfo;
} VkCommandBufferBeginInfo;

typedef struct VkImageSubresourceLayers {
    VkImageAspectFlags aspectMask;
    uint32_t           mipLevel;
    uint32_t           baseArrayLayer;
    uint32_t           layerCount;
} VkImageSubresourceLayers;

typedef struct VkImageBlit {
    VkImageSubresourceLayers srcSubresource;
    VkOffset3D               srcOffsets[2];
    VkImageSubresourceLayers dstSubresource;
    VkOffset3D               dstOffsets[2];
} VkImageBlit;

typedef struct VkImageSubresourceRange {
    VkImageAspectFlags aspectMask;
    uint32_t           baseMipLevel;
    uint32_t           levelCount;
    uint32_t           baseArrayLayer;
    uint32_t           layerCount;
} VkImageSubresourceRange;

typedef struct VkImageMemoryBarrier {
    VkStructureType          sType;
    const void              *pNext;
    VkAccessFlags            srcAccessMask;
    VkAccessFlags            dstAccessMask;
    VkImageLayout            oldLayout;
    VkImageLayout            newLayout;
    uint32_t                 srcQueueFamilyIndex;
    uint32_t                 dstQueueFamilyIndex;
    VkImage                  image;
    VkImageSubresourceRange  subresourceRange;
} VkImageMemoryBarrier;

typedef struct VkSubmitInfo {
    VkStructureType                sType;
    const void                    *pNext;
    uint32_t                       waitSemaphoreCount;
    const VkSemaphore             *pWaitSemaphores;
    const VkPipelineStageFlags    *pWaitDstStageMask;
    uint32_t                       commandBufferCount;
    const VkCommandBuffer         *pCommandBuffers;
    uint32_t                       signalSemaphoreCount;
    const VkSemaphore             *pSignalSemaphores;
} VkSubmitInfo;

typedef struct VkFenceCreateInfo {
    VkStructureType    sType;
    const void        *pNext;
    VkFenceCreateFlags flags;
} VkFenceCreateInfo;

typedef struct VkExportFenceCreateInfo {
    VkStructureType                  sType;
    const void                      *pNext;
    VkExternalFenceHandleTypeFlags   handleTypes;
} VkExportFenceCreateInfo;

typedef struct VkFenceGetFdInfoKHR {
    VkStructureType                     sType;
    const void                         *pNext;
    VkFence                             fence;
    VkExternalFenceHandleTypeFlagBits   handleType;
} VkFenceGetFdInfoKHR;

typedef struct VkMemoryType {
    VkMemoryPropertyFlags propertyFlags;
    uint32_t              heapIndex;
} VkMemoryType;

typedef struct VkMemoryHeap {
    VkDeviceSize    size;
    VkMemoryHeapFlags flags;
} VkMemoryHeap;

typedef struct VkPhysicalDeviceMemoryProperties {
    uint32_t        memoryTypeCount;
    VkMemoryType    memoryTypes[VK_MAX_MEMORY_TYPES];
    uint32_t        memoryHeapCount;
    VkMemoryHeap    memoryHeaps[VK_MAX_MEMORY_HEAPS];
} VkPhysicalDeviceMemoryProperties;

typedef struct VkQueueFamilyProperties {
    VkQueueFlags queueFlags;
    uint32_t     queueCount;
    uint32_t     timestampValidBits;
    VkExtent3D   minImageTransferGranularity;
} VkQueueFamilyProperties;

typedef struct VkExtensionProperties {
    char     extensionName[VK_MAX_EXTENSION_NAME_SIZE];
    uint32_t specVersion;
} VkExtensionProperties;

typedef struct VkMemoryBarrier {
    VkStructureType sType;
    const void     *pNext;
    VkAccessFlags   srcAccessMask;
    VkAccessFlags   dstAccessMask;
} VkMemoryBarrier;

typedef struct VkBufferMemoryBarrier {
    VkStructureType sType;
    const void     *pNext;
    VkAccessFlags   srcAccessMask;
    VkAccessFlags   dstAccessMask;
} VkBufferMemoryBarrier;

typedef void *PFN_vkVoidFunction;
typedef PFN_vkVoidFunction (*PFN_vkGetInstanceProcAddr)(VkInstance instance, const char *pName);
typedef PFN_vkVoidFunction (*PFN_vkGetDeviceProcAddr)(VkDevice device, const char *pName);
typedef VkResult (*PFN_vkCreateInstance)(const VkInstanceCreateInfo *pCreateInfo,
                                         const void *pAllocator, VkInstance *pInstance);
typedef void (*PFN_vkDestroyInstance)(VkInstance instance, const void *pAllocator);
typedef VkResult (*PFN_vkEnumeratePhysicalDevices)(VkInstance instance, uint32_t *pPhysicalDeviceCount,
                                                   VkPhysicalDevice *pPhysicalDevices);
typedef VkResult (*PFN_vkEnumerateDeviceExtensionProperties)(
    VkPhysicalDevice physicalDevice, const char *pLayerName, uint32_t *pPropertyCount,
    VkExtensionProperties *pProperties);
typedef VkResult (*PFN_vkCreateDevice)(VkPhysicalDevice physicalDevice,
                                       const VkDeviceCreateInfo *pCreateInfo,
                                       const void *pAllocator, VkDevice *pDevice);
typedef void (*PFN_vkDestroyDevice)(VkDevice device, const void *pAllocator);
typedef void (*PFN_vkGetPhysicalDeviceQueueFamilyProperties)(
    VkPhysicalDevice physicalDevice, uint32_t *pQueueFamilyPropertyCount,
    VkQueueFamilyProperties *pQueueFamilyProperties);
typedef void (*PFN_vkGetPhysicalDeviceMemoryProperties)(
    VkPhysicalDevice physicalDevice, VkPhysicalDeviceMemoryProperties *pMemoryProperties);
typedef void (*PFN_vkGetDeviceQueue)(VkDevice device, uint32_t queueFamilyIndex,
                                     uint32_t queueIndex, VkQueue *pQueue);
typedef VkResult (*PFN_vkAllocateMemory)(VkDevice device, const VkMemoryAllocateInfo *pAllocateInfo,
                                         const void *pAllocator, VkDeviceMemory *pMemory);
typedef void (*PFN_vkFreeMemory)(VkDevice device, VkDeviceMemory memory, const void *pAllocator);
typedef VkResult (*PFN_vkGetAndroidHardwareBufferPropertiesANDROID)(
    VkDevice device, const struct AHardwareBuffer *buffer,
    VkAndroidHardwareBufferPropertiesANDROID *pProperties);
typedef VkResult (*PFN_vkCreateImage)(VkDevice device, const VkImageCreateInfo *pCreateInfo,
                                      const void *pAllocator, VkImage *pImage);
typedef void (*PFN_vkDestroyImage)(VkDevice device, VkImage image, const void *pAllocator);
typedef VkResult (*PFN_vkBindImageMemory)(VkDevice device, VkImage image, VkDeviceMemory memory,
                                          VkDeviceSize memoryOffset);
typedef void (*PFN_vkGetImageMemoryRequirements)(VkDevice device, VkImage image,
                                                 VkMemoryRequirements *pMemoryRequirements);
typedef VkResult (*PFN_vkCreateCommandPool)(VkDevice device,
                                            const VkCommandPoolCreateInfo *pCreateInfo,
                                            const void *pAllocator, VkCommandPool *pCommandPool);
typedef void (*PFN_vkDestroyCommandPool)(VkDevice device, VkCommandPool commandPool,
                                         const void *pAllocator);
typedef VkResult (*PFN_vkAllocateCommandBuffers)(
    VkDevice device, const VkCommandBufferAllocateInfo *pAllocateInfo,
    VkCommandBuffer *pCommandBuffers);
typedef VkResult (*PFN_vkBeginCommandBuffer)(VkCommandBuffer commandBuffer,
                                             const VkCommandBufferBeginInfo *pBeginInfo);
typedef void (*PFN_vkCmdPipelineBarrier)(
    VkCommandBuffer commandBuffer, VkPipelineStageFlags srcStageMask,
    VkPipelineStageFlags dstStageMask, VkDependencyFlags dependencyFlags,
    uint32_t memoryBarrierCount, const VkMemoryBarrier *pMemoryBarriers,
    uint32_t bufferMemoryBarrierCount, const VkBufferMemoryBarrier *pBufferMemoryBarriers,
    uint32_t imageMemoryBarrierCount, const VkImageMemoryBarrier *pImageMemoryBarriers);
typedef void (*PFN_vkCmdBlitImage)(VkCommandBuffer commandBuffer, VkImage srcImage,
                                   VkImageLayout srcImageLayout, VkImage dstImage,
                                   VkImageLayout dstImageLayout, uint32_t regionCount,
                                   const VkImageBlit *pRegions, VkFilter filter);
typedef VkResult (*PFN_vkEndCommandBuffer)(VkCommandBuffer commandBuffer);
typedef VkResult (*PFN_vkResetCommandBuffer)(VkCommandBuffer commandBuffer, VkFlags flags);
typedef VkResult (*PFN_vkQueueSubmit)(VkQueue queue, uint32_t submitCount,
                                      const VkSubmitInfo *pSubmits, VkFence fence);
typedef VkResult (*PFN_vkQueueWaitIdle)(VkQueue queue);
typedef VkResult (*PFN_vkCreateFence)(VkDevice device, const VkFenceCreateInfo *pCreateInfo,
                                      const void *pAllocator, VkFence *pFence);
typedef void (*PFN_vkDestroyFence)(VkDevice device, VkFence fence, const void *pAllocator);
typedef VkResult (*PFN_vkResetFences)(VkDevice device, uint32_t fenceCount, const VkFence *pFences);
typedef VkResult (*PFN_vkWaitForFences)(VkDevice device, uint32_t fenceCount,
                                        const VkFence *pFences, VkBool32 waitAll, uint64_t timeout);
typedef VkResult (*PFN_vkGetFenceFdKHR)(VkDevice device, const VkFenceGetFdInfoKHR *pGetFdInfo,
                                        int *pFd);

#define VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME "VK_KHR_external_memory_fd"
#define VK_EXT_EXTERNAL_MEMORY_DMA_BUF_EXTENSION_NAME "VK_EXT_external_memory_dma_buf"
#define VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME "VK_EXT_queue_family_foreign"
#define VK_KHR_EXTERNAL_FENCE_FD_EXTENSION_NAME "VK_KHR_external_fence_fd"
#define VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME \
    "VK_ANDROID_external_memory_android_hardware_buffer"

#endif /* _STUB_VULKAN_H */
