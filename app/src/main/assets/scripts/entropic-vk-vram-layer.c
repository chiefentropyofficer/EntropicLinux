/*
 * EntropicLinux Universal Vulkan Implicit Layer — libVkLayer_entropic_vram.so
 * Zero external Vulkan SDK headers required (pure Khronos C11 ABI).
 * Compiled per-hydrant against the guest's native libc (glibc OR musl) so it runs
 * across Adreno (Turnip), Mali (PanVK), Xclipse/PowerVR (Venus), and CPU lavapipe.
 *
 * Enforces:
 *   1. Discrete PCIe-BAR VRAM heap sizing (memoryHeaps[].size = ENTROPIC_VRAM_MB)
 *   2. Real-time VK_EXT_memory_budget reporting backed by /tmp/entropic/vram_ledger.shm
 *   3. Hard pre-driver VK_ERROR_OUT_OF_DEVICE_MEMORY wall before Android LMKD fires
 *   4. Thread-local dedup symbol (entropic_in_vk_alloc) preventing KGSL double-counting
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#define LEDGER_PATH  "/tmp/entropic/vram_ledger.shm"
#define LEDGER_MAGIC 0x45565231u /* "EVR1" */
#define MAX_TRACKED  4096

/* Minimal Khronos Vulkan ABI definitions */
typedef int32_t  VkResult;
typedef uint32_t VkFlags;
typedef uint64_t VkDeviceSize;
typedef void*    VkInstance;
typedef void*    VkPhysicalDevice;
typedef void*    VkDevice;
typedef uint64_t VkDeviceMemory;
typedef void (*PFN_vkVoidFunction)(void);

#define VK_SUCCESS                              0
#define VK_ERROR_OUT_OF_DEVICE_MEMORY          -2
#define VK_MAX_MEMORY_TYPES                    32
#define VK_MAX_MEMORY_HEAPS                    16
#define VK_STRUCTURE_TYPE_LOADER_INSTANCE_CREATE_INFO 47
#define VK_STRUCTURE_TYPE_LOADER_DEVICE_CREATE_INFO   48
#define VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_BUDGET_PROPERTIES_EXT 1000237000

typedef struct VkBaseInStructure {
    int32_t sType;
    const struct VkBaseInStructure *pNext;
} VkBaseInStructure;

typedef struct VkBaseOutStructure {
    int32_t sType;
    struct VkBaseOutStructure *pNext;
} VkBaseOutStructure;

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
    VkMemoryType memoryTypes[VK_MAX_MEMORY_TYPES];
    uint32_t     memoryHeapCount;
    VkMemoryHeap memoryHeaps[VK_MAX_MEMORY_HEAPS];
} VkPhysicalDeviceMemoryProperties;

typedef struct {
    int32_t                          sType;
    void                            *pNext;
    VkPhysicalDeviceMemoryProperties memoryProperties;
} VkPhysicalDeviceMemoryProperties2;

typedef struct {
    int32_t      sType;
    void        *pNext;
    VkDeviceSize heapBudget[VK_MAX_MEMORY_HEAPS];
    VkDeviceSize heapUsage[VK_MAX_MEMORY_HEAPS];
} VkPhysicalDeviceMemoryBudgetPropertiesEXT;

typedef struct {
    int32_t      sType;
    const void  *pNext;
    VkDeviceSize allocationSize;
    uint32_t     memoryTypeIndex;
} VkMemoryAllocateInfo;

typedef PFN_vkVoidFunction (*PFN_vkGetInstanceProcAddr)(VkInstance, const char*);
typedef PFN_vkVoidFunction (*PFN_vkGetDeviceProcAddr)(VkDevice, const char*);
typedef VkResult (*PFN_vkCreateInstance)(const void*, const void*, VkInstance*);
typedef void     (*PFN_vkDestroyInstance)(VkInstance, const void*);
typedef VkResult (*PFN_vkCreateDevice)(VkPhysicalDevice, const void*, const void*, VkDevice*);
typedef void     (*PFN_vkDestroyDevice)(VkDevice, const void*);
typedef void     (*PFN_vkGetPhysicalDeviceMemoryProperties)(VkPhysicalDevice, VkPhysicalDeviceMemoryProperties*);
typedef void     (*PFN_vkGetPhysicalDeviceMemoryProperties2)(VkPhysicalDevice, VkPhysicalDeviceMemoryProperties2*);
typedef VkResult (*PFN_vkAllocateMemory)(VkDevice, const VkMemoryAllocateInfo*, const void*, VkDeviceMemory*);
typedef void     (*PFN_vkFreeMemory)(VkDevice, VkDeviceMemory, const void*);

typedef struct VkLayerInstanceLink_ {
    struct VkLayerInstanceLink_ *pNext;
    PFN_vkGetInstanceProcAddr pfnNextGetInstanceProcAddr;
    void *pfnNextGetPhysicalDeviceProcAddr;
} VkLayerInstanceLink;

typedef struct {
    int32_t sType;
    const void *pNext;
    int32_t function;
    union {
        VkLayerInstanceLink *pLayerInfo;
        void *other;
    } u;
} VkLayerInstanceCreateInfo;

typedef struct VkLayerDeviceLink_ {
    struct VkLayerDeviceLink_ *pNext;
    PFN_vkGetInstanceProcAddr pfnNextGetInstanceProcAddr;
    PFN_vkGetDeviceProcAddr pfnNextGetDeviceProcAddr;
} VkLayerDeviceLink;

typedef struct {
    int32_t sType;
    const void *pNext;
    int32_t function;
    union {
        VkLayerDeviceLink *pLayerInfo;
        void *other;
    } u;
} VkLayerDeviceCreateInfo;

typedef struct {
    uint32_t               magic;
    uint32_t               pressure_level;
    uint64_t               hard_cap_bytes;
    _Atomic uint64_t       vk_live_bytes;
    _Atomic uint64_t       raw_gpu_bytes;
    _Atomic uint64_t       host_shadow_bytes;
    _Atomic uint64_t       host_dynamic_budget;
    uint64_t               reserved;
} EntropicVramLedger;

/* Exported TLS guard + portable accessor read by entropic-shm-shim.so to prevent KGSL double-counting */
__attribute__((visibility("default"))) __thread int entropic_in_vk_alloc = 0;

__attribute__((visibility("default")))
int entropic_vk_is_in_alloc(void) {
    return entropic_in_vk_alloc;
}

static pthread_mutex_t g_mtx = PTHREAD_MUTEX_INITIALIZER;
static EntropicVramLedger *g_ledger = NULL;
static uint64_t g_fallback_cap_bytes = 512ull * 1024ull * 1024ull;
static int g_strict_wall = 1;

static PFN_vkGetInstanceProcAddr g_next_gipa = NULL;
static PFN_vkGetDeviceProcAddr   g_next_gdpa = NULL;
static PFN_vkGetPhysicalDeviceMemoryProperties  g_next_mem_props = NULL;
static PFN_vkGetPhysicalDeviceMemoryProperties2 g_next_mem_props2 = NULL;
static PFN_vkGetPhysicalDeviceMemoryProperties2 g_next_mem_props2_khr = NULL;
static PFN_vkAllocateMemory g_next_alloc = NULL;
static PFN_vkFreeMemory     g_next_free = NULL;

typedef struct {
    VkDeviceMemory handle;
    uint64_t       size;
} TrackedAlloc;

static TrackedAlloc g_allocs[MAX_TRACKED];

static EntropicVramLedger *get_ledger(void) {
    if (g_ledger) return g_ledger;
    const char *env_mb = getenv("ENTROPIC_VRAM_MB");
    if (env_mb && env_mb[0]) {
        unsigned long mb = strtoul(env_mb, NULL, 10);
        if (mb >= 64 && mb <= 4096) g_fallback_cap_bytes = (uint64_t)mb * 1024ull * 1024ull;
    }
    const char *enf = getenv("ENTROPIC_VRAM_ENFORCEMENT");
    if (enf && strcmp(enf, "advisory") == 0) g_strict_wall = 0;

    int fd = open(LEDGER_PATH, O_RDWR | O_CREAT | O_CLOEXEC, 0666);
    if (fd < 0) return NULL;
    struct stat st;
    if (fstat(fd, &st) != 0 || (size_t)st.st_size < sizeof(EntropicVramLedger)) {
        if (ftruncate(fd, (off_t)sizeof(EntropicVramLedger)) != 0) { close(fd); return NULL; }
    }
    void *m = mmap(NULL, sizeof(EntropicVramLedger), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    close(fd);
    if (m == MAP_FAILED) return NULL;
    EntropicVramLedger *l = (EntropicVramLedger *)m;
    if (l->magic != LEDGER_MAGIC) {
        memset(l, 0, sizeof(*l));
        l->magic = LEDGER_MAGIC;
        l->hard_cap_bytes = g_fallback_cap_bytes;
        atomic_store(&l->host_dynamic_budget, g_fallback_cap_bytes);
    }
    g_ledger = l;
    return l;
}

static uint64_t effective_budget(EntropicVramLedger *l) {
    if (!l) return g_fallback_cap_bytes;
    uint64_t hard = l->hard_cap_bytes ? l->hard_cap_bytes : g_fallback_cap_bytes;
    uint64_t dyn = atomic_load_explicit(&l->host_dynamic_budget, memory_order_relaxed);
    if (dyn > 0 && dyn < hard) return dyn;
    return hard;
}

static uint64_t current_usage(EntropicVramLedger *l) {
    if (!l) return 0;
    return atomic_load_explicit(&l->vk_live_bytes, memory_order_relaxed)
         + atomic_load_explicit(&l->raw_gpu_bytes, memory_order_relaxed)
         + atomic_load_explicit(&l->host_shadow_bytes, memory_order_relaxed);
}

static void clamp_mem_props(VkPhysicalDeviceMemoryProperties *props) {
    if (!props) return;
    EntropicVramLedger *l = get_ledger();
    uint64_t cap = l && l->hard_cap_bytes ? l->hard_cap_bytes : g_fallback_cap_bytes;
    for (uint32_t i = 0; i < props->memoryHeapCount && i < VK_MAX_MEMORY_HEAPS; i++) {
        if (props->memoryHeaps[i].size > cap || props->memoryHeaps[i].size == 0) {
            props->memoryHeaps[i].size = cap;
        }
    }
}

static void hook_vkGetPhysicalDeviceMemoryProperties(
    VkPhysicalDevice pd, VkPhysicalDeviceMemoryProperties *pProps
) {
    if (g_next_mem_props) g_next_mem_props(pd, pProps);
    clamp_mem_props(pProps);
}

static void patch_mem_props2(VkPhysicalDeviceMemoryProperties2 *pProps2) {
    if (!pProps2) return;
    clamp_mem_props(&pProps2->memoryProperties);
    EntropicVramLedger *l = get_ledger();
    uint64_t bud = effective_budget(l);
    uint64_t use = current_usage(l);
    for (VkBaseOutStructure *n = (VkBaseOutStructure *)pProps2->pNext; n; n = n->pNext) {
        if (n->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_BUDGET_PROPERTIES_EXT) {
            VkPhysicalDeviceMemoryBudgetPropertiesEXT *b = (VkPhysicalDeviceMemoryBudgetPropertiesEXT *)n;
            for (uint32_t i = 0; i < pProps2->memoryProperties.memoryHeapCount && i < VK_MAX_MEMORY_HEAPS; i++) {
                b->heapBudget[i] = bud;
                b->heapUsage[i] = (use < bud) ? use : bud;
            }
        }
    }
}

static void hook_vkGetPhysicalDeviceMemoryProperties2(
    VkPhysicalDevice pd, VkPhysicalDeviceMemoryProperties2 *pProps2
) {
    if (g_next_mem_props2) g_next_mem_props2(pd, pProps2);
    patch_mem_props2(pProps2);
}

static void hook_vkGetPhysicalDeviceMemoryProperties2KHR(
    VkPhysicalDevice pd, VkPhysicalDeviceMemoryProperties2 *pProps2
) {
    if (g_next_mem_props2_khr) g_next_mem_props2_khr(pd, pProps2);
    else if (g_next_mem_props2) g_next_mem_props2(pd, pProps2);
    patch_mem_props2(pProps2);
}

static VkResult hook_vkAllocateMemory(
    VkDevice dev, const VkMemoryAllocateInfo *pInfo, const void *pAlloc, VkDeviceMemory *pMem
) {
    if (!g_next_alloc) return VK_ERROR_OUT_OF_DEVICE_MEMORY;
    uint64_t req = pInfo ? (uint64_t)pInfo->allocationSize : 0ull;
    EntropicVramLedger *l = get_ledger();
    if (g_strict_wall && l && req > 0) {
        uint64_t hard = l->hard_cap_bytes ? l->hard_cap_bytes : g_fallback_cap_bytes;
        uint64_t used = current_usage(l);
        if (used + req > hard) {
            return VK_ERROR_OUT_OF_DEVICE_MEMORY;
        }
    }

    entropic_in_vk_alloc++;
    VkResult res = g_next_alloc(dev, pInfo, pAlloc, pMem);
    entropic_in_vk_alloc--;

    if (res == VK_SUCCESS && pMem && *pMem && req > 0) {
        if (l) atomic_fetch_add_explicit(&l->vk_live_bytes, req, memory_order_relaxed);
        pthread_mutex_lock(&g_mtx);
        for (int i = 0; i < MAX_TRACKED; i++) {
            if (g_allocs[i].handle == 0) {
                g_allocs[i].handle = *pMem;
                g_allocs[i].size = req;
                break;
            }
        }
        pthread_mutex_unlock(&g_mtx);
    }
    return res;
}

static void hook_vkFreeMemory(VkDevice dev, VkDeviceMemory mem, const void *pAlloc) {
    uint64_t freed = 0;
    if (mem) {
        pthread_mutex_lock(&g_mtx);
        for (int i = 0; i < MAX_TRACKED; i++) {
            if (g_allocs[i].handle == mem) {
                freed = g_allocs[i].size;
                g_allocs[i].handle = 0;
                g_allocs[i].size = 0;
                break;
            }
        }
        pthread_mutex_unlock(&g_mtx);
        EntropicVramLedger *l = get_ledger();
        if (l && freed > 0) {
            uint64_t cur = atomic_load_explicit(&l->vk_live_bytes, memory_order_relaxed);
            uint64_t sub = (freed > cur) ? cur : freed;
            atomic_fetch_sub_explicit(&l->vk_live_bytes, sub, memory_order_relaxed);
        }
    }
    if (g_next_free) {
        entropic_in_vk_alloc++;
        g_next_free(dev, mem, pAlloc);
        entropic_in_vk_alloc--;
    }
}

static VkResult hook_vkCreateInstance(const void *pCreateInfo, const void *pAllocator, VkInstance *pInstance) {
    VkLayerInstanceCreateInfo *ci = (VkLayerInstanceCreateInfo *)((const VkBaseInStructure *)pCreateInfo)->pNext;
    while (ci && !(ci->sType == VK_STRUCTURE_TYPE_LOADER_INSTANCE_CREATE_INFO && ci->function == 0)) {
        ci = (VkLayerInstanceCreateInfo *)ci->pNext;
    }
    if (!ci || !ci->u.pLayerInfo) return -7;
    PFN_vkGetInstanceProcAddr next_gipa = ci->u.pLayerInfo->pfnNextGetInstanceProcAddr;
    ci->u.pLayerInfo = ci->u.pLayerInfo->pNext;

    PFN_vkCreateInstance next_ci = (PFN_vkCreateInstance)next_gipa(NULL, "vkCreateInstance");
    if (!next_ci) return -7;
    VkResult res = next_ci(pCreateInfo, pAllocator, pInstance);
    if (res == VK_SUCCESS && pInstance && *pInstance) {
        g_next_gipa = next_gipa;
        g_next_mem_props = (PFN_vkGetPhysicalDeviceMemoryProperties)next_gipa(*pInstance, "vkGetPhysicalDeviceMemoryProperties");
        g_next_mem_props2 = (PFN_vkGetPhysicalDeviceMemoryProperties2)next_gipa(*pInstance, "vkGetPhysicalDeviceMemoryProperties2");
        g_next_mem_props2_khr = (PFN_vkGetPhysicalDeviceMemoryProperties2)next_gipa(*pInstance, "vkGetPhysicalDeviceMemoryProperties2KHR");
        get_ledger();
    }
    return res;
}

static VkResult hook_vkCreateDevice(VkPhysicalDevice pd, const void *pCreateInfo, const void *pAllocator, VkDevice *pDevice) {
    VkLayerDeviceCreateInfo *ci = (VkLayerDeviceCreateInfo *)((const VkBaseInStructure *)pCreateInfo)->pNext;
    while (ci && !(ci->sType == VK_STRUCTURE_TYPE_LOADER_DEVICE_CREATE_INFO && ci->function == 0)) {
        ci = (VkLayerDeviceCreateInfo *)ci->pNext;
    }
    if (!ci || !ci->u.pLayerInfo) return -7;
    PFN_vkGetInstanceProcAddr next_gipa = ci->u.pLayerInfo->pfnNextGetInstanceProcAddr;
    PFN_vkGetDeviceProcAddr next_gdpa = ci->u.pLayerInfo->pfnNextGetDeviceProcAddr;
    ci->u.pLayerInfo = ci->u.pLayerInfo->pNext;

    PFN_vkCreateDevice next_cd = (PFN_vkCreateDevice)next_gipa(NULL, "vkCreateDevice");
    if (!next_cd) return -7;
    VkResult res = next_cd(pd, pCreateInfo, pAllocator, pDevice);
    if (res == VK_SUCCESS && pDevice && *pDevice) {
        g_next_gdpa = next_gdpa;
        g_next_alloc = (PFN_vkAllocateMemory)next_gdpa(*pDevice, "vkAllocateMemory");
        g_next_free  = (PFN_vkFreeMemory)next_gdpa(*pDevice, "vkFreeMemory");
    }
    return res;
}

__attribute__((visibility("default")))
PFN_vkVoidFunction vkGetDeviceProcAddr(VkDevice dev, const char *pName) {
    if (!pName) return NULL;
    if (strcmp(pName, "vkGetDeviceProcAddr") == 0) return (PFN_vkVoidFunction)vkGetDeviceProcAddr;
    if (strcmp(pName, "vkAllocateMemory") == 0)    return (PFN_vkVoidFunction)hook_vkAllocateMemory;
    if (strcmp(pName, "vkFreeMemory") == 0)        return (PFN_vkVoidFunction)hook_vkFreeMemory;
    return g_next_gdpa ? g_next_gdpa(dev, pName) : NULL;
}

__attribute__((visibility("default")))
PFN_vkVoidFunction vkGetInstanceProcAddr(VkInstance inst, const char *pName) {
    if (!pName) return NULL;
    if (strcmp(pName, "vkGetInstanceProcAddr") == 0) return (PFN_vkVoidFunction)vkGetInstanceProcAddr;
    if (strcmp(pName, "vkCreateInstance") == 0)      return (PFN_vkVoidFunction)hook_vkCreateInstance;
    if (strcmp(pName, "vkCreateDevice") == 0)        return (PFN_vkVoidFunction)hook_vkCreateDevice;
    if (strcmp(pName, "vkGetDeviceProcAddr") == 0)   return (PFN_vkVoidFunction)vkGetDeviceProcAddr;
    if (strcmp(pName, "vkGetPhysicalDeviceMemoryProperties") == 0)     return (PFN_vkVoidFunction)hook_vkGetPhysicalDeviceMemoryProperties;
    if (strcmp(pName, "vkGetPhysicalDeviceMemoryProperties2") == 0)    return (PFN_vkVoidFunction)hook_vkGetPhysicalDeviceMemoryProperties2;
    if (strcmp(pName, "vkGetPhysicalDeviceMemoryProperties2KHR") == 0) return (PFN_vkVoidFunction)hook_vkGetPhysicalDeviceMemoryProperties2KHR;
    if (strcmp(pName, "vkAllocateMemory") == 0)      return (PFN_vkVoidFunction)hook_vkAllocateMemory;
    if (strcmp(pName, "vkFreeMemory") == 0)          return (PFN_vkVoidFunction)hook_vkFreeMemory;
    return g_next_gipa ? g_next_gipa(inst, pName) : NULL;
}
