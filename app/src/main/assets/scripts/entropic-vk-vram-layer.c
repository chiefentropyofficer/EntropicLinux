/*
 * EntropicLinux Universal Vulkan Implicit Layer — libVkLayer_entropic_vram.so
 * Zero external Vulkan SDK headers required (pure Khronos C11 ABI).
 * Compiled per-hydrant against the guest's native libc (glibc OR musl) so it runs
 * across Adreno (Turnip), Mali (PanVK), Xclipse/PowerVR (Venus), and CPU lavapipe.
 *
 * NOTE (future surface): the Venus/VirGL (vtest) pipes are FUTURE bundle
 * surfaces — HardwareProbe gates them on libvirglserver.so being present in
 * jniLibs, which no current release ships. This layer neither activates nor
 * advertises them; it works unmodified should that daemon ever be bundled.
 *
 * Enforces:
 *   1. Discrete PCIe-BAR VRAM heap sizing (memoryHeaps[].size = ENTROPIC_VRAM_MB)
 *   2. Real-time VK_EXT_memory_budget reporting backed by /tmp/entropic/vram_ledger.shm
 *   3. Hard pre-driver VK_ERROR_OUT_OF_DEVICE_MEMORY wall before Android LMKD fires
 *   4. Thread-local dedup symbol (entropic_in_vk_alloc) preventing KGSL double-counting
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <sys/file.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>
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
#define VK_ERROR_OUT_OF_HOST_MEMORY            -1
#define VK_ERROR_OUT_OF_DEVICE_MEMORY          -2
#define VK_ERROR_DEVICE_LOST                   -4
#define VK_NULL_HANDLE                         0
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
typedef void*    VkQueue;
typedef VkResult (*PFN_vkQueueSubmit)(VkQueue, uint32_t, const void*, uint64_t);
typedef VkResult (*PFN_vkQueueWaitIdle)(VkQueue);
typedef VkResult (*PFN_vkDeviceWaitIdle)(VkDevice);

typedef struct VkLayerInstanceLink_ {
    struct VkLayerInstanceLink_ *pNext;
    PFN_vkGetInstanceProcAddr pfnNextGetInstanceProcAddr;
    PFN_vkGetInstanceProcAddr pfnNextGetPhysicalDeviceProcAddr;
} VkLayerInstanceLink;

typedef struct {
    int32_t sType; /* LAYER_NEGOTIATE_INTERFACE_STRUCT = 1 */
    const void *pNext;
    uint32_t loaderLayerInterfaceVersion;
    PFN_vkGetInstanceProcAddr pfnGetInstanceProcAddr;
    PFN_vkGetDeviceProcAddr   pfnGetDeviceProcAddr;
    PFN_vkGetInstanceProcAddr pfnGetPhysicalDeviceProcAddr;
} VkNegotiateLayerInterface;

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

#define EVR_MAX_PIDS 64

typedef struct {
    _Atomic int32_t  pid;
    uint32_t         pad;
    _Atomic uint64_t vk_bytes;
    _Atomic uint64_t raw_bytes;
} PidVramSlot;

typedef struct {
    uint32_t               magic;
    uint32_t               pressure_level;
    uint64_t               hard_cap_bytes;
    _Atomic uint64_t       vk_live_bytes;
    _Atomic uint64_t       raw_gpu_bytes;
    _Atomic uint64_t       host_shadow_bytes;
    _Atomic uint64_t       host_dynamic_budget;
    uint64_t               reserved;
    uint64_t               header_pad;
    PidVramSlot            pids[EVR_MAX_PIDS];
} EntropicVramLedger;

/* Call into global LD_PRELOAD libentropic_shm.so so KGSL ioctl() dedup works even under RTLD_LOCAL Vulkan layers */
static void vk_notify_shm_alloc_enter(void) {
    static int resolved = 0;
    static void (*fn)(void) = NULL;
    if (!resolved) {
        fn = (void (*)(void))dlsym(RTLD_DEFAULT, "entropic_shm_vk_alloc_enter");
        resolved = 1;
    }
    if (fn) fn();
}

static void vk_notify_shm_alloc_exit(void) {
    static int resolved = 0;
    static void (*fn)(void) = NULL;
    if (!resolved) {
        fn = (void (*)(void))dlsym(RTLD_DEFAULT, "entropic_shm_vk_alloc_exit");
        resolved = 1;
    }
    if (fn) fn();
}

#define MAX_DISPATCH_SLOTS 32
#define INITIAL_ALLOC_CAP  1024u
#define MAX_ALLOC_CAP      65536u

typedef struct {
    void *key; /* dispatch pointer (*(void**)handle) */
    PFN_vkGetInstanceProcAddr gipa;
    PFN_vkGetInstanceProcAddr gpdpa;
    PFN_vkDestroyInstance     destroy_inst;
    PFN_vkGetPhysicalDeviceMemoryProperties  mem_props;
    PFN_vkGetPhysicalDeviceMemoryProperties2 mem_props2;
    PFN_vkGetPhysicalDeviceMemoryProperties2 mem_props2_khr;
} InstDispatch;

typedef struct {
    void *key; /* dispatch pointer (*(void**)VkDevice) */
    VkDevice                  dev;
    PFN_vkGetDeviceProcAddr   gdpa;
    PFN_vkDestroyDevice       destroy_dev;
    PFN_vkAllocateMemory      alloc_mem;
    PFN_vkFreeMemory          free_mem;
    PFN_vkQueueSubmit         queue_submit;
    PFN_vkQueueWaitIdle       queue_wait_idle;
    PFN_vkDeviceWaitIdle      device_wait_idle;
} DevDispatch;

typedef struct {
    VkDevice       dev;
    VkDeviceMemory handle;
    uint64_t       size;
} TrackedAlloc;

static pthread_mutex_t g_mtx = PTHREAD_MUTEX_INITIALIZER;
static EntropicVramLedger *g_ledger = NULL;
static uint64_t g_fallback_cap_bytes = 512ull * 1024ull * 1024ull;
static int g_strict_wall = 0;

static InstDispatch g_inst_tbl[MAX_DISPATCH_SLOTS];
static DevDispatch  g_dev_tbl[MAX_DISPATCH_SLOTS];
static TrackedAlloc *g_allocs = NULL;
static size_t        g_alloc_cap = 0;
static pthread_once_t g_vk_fork_once = PTHREAD_ONCE_INIT;

static void vk_layer_on_child_fork(void) {
    /* Child process does NOT own parent Vulkan allocations; clear tables without touching ledger */
    pthread_mutex_init(&g_mtx, NULL);
    memset(g_inst_tbl, 0, sizeof(g_inst_tbl));
    memset(g_dev_tbl, 0, sizeof(g_dev_tbl));
    g_allocs = NULL;
    g_alloc_cap = 0;
}

static void vk_layer_register_atfork(void) {
    pthread_atfork(NULL, NULL, vk_layer_on_child_fork);
}

/* ==== N8: dispatch-key resolution ========================================
 * Every dispatchable Vulkan handle (VkInstance, VkPhysicalDevice, VkDevice,
 * VkQueue, VkCommandBuffer) carries the loader-installed dispatch pointer
 * in its first 8 bytes — the standard Khronos getDispatchKey pattern. The
 * loader installs the SAME device-level dispatch table for a VkDevice, its
 * VkQueues, and its VkCommandBuffers, so keying by *(void**)handle makes
 * all three resolve to the same logical device across multi-device
 * workloads. */
static void *vk_dispatch_key(void *obj) {
    return obj ? *(void **)obj : NULL;
}

static InstDispatch *find_inst_dispatch_locked(void *obj) {
    void *k = vk_dispatch_key(obj);
    if (k) {
        for (int i = 0; i < MAX_DISPATCH_SLOTS; i++) {
            if (g_inst_tbl[i].key == k) return &g_inst_tbl[i];
        }
    }
    /* N8: a key miss with more than one live instance must NOT silently
     * fall back to the first instance's pointers (cross-instance UB).
     * Only a single-entry table may safely serve a miss. */
    InstDispatch *only = NULL;
    int live = 0;
    for (int i = 0; i < MAX_DISPATCH_SLOTS && live <= 1; i++) {
        if (g_inst_tbl[i].key != NULL) {
            only = &g_inst_tbl[i];
            live++;
        }
    }
    return (live == 1) ? only : NULL;
}

/* Accepts any dispatchable device-level handle: VkDevice, VkQueue, or
 * VkCommandBuffer (N8). */
static DevDispatch *find_dev_dispatch_locked(void *handle) {
    void *k = vk_dispatch_key(handle);
    if (k) {
        for (int i = 0; i < MAX_DISPATCH_SLOTS; i++) {
            if (g_dev_tbl[i].key == k) return &g_dev_tbl[i];
        }
    }
    /* N8: a key miss with >1 live VkDevice used to return the first
     * device's pointers — dispatching another device's entry points (UB).
     * Only a single-device table may safely serve a miss; otherwise the
     * hooks fail closed (they already handle a NULL dispatch). */
    DevDispatch *only = NULL;
    int live = 0;
    for (int i = 0; i < MAX_DISPATCH_SLOTS && live <= 1; i++) {
        if (g_dev_tbl[i].key != NULL) {
            only = &g_dev_tbl[i];
            live++;
        }
    }
    return (live == 1) ? only : NULL;
}

static int vk_pid_alive(int32_t pid) {
    if (pid <= 1) return 0;
    if (kill((pid_t)pid, 0) != 0) return errno != ESRCH;
    /* N14: zombies still answer kill(pid, 0) — read the state field from
     * /proc/<pid>/stat and reject 'Z'/'X' so defunct processes stop being
     * counted as live VRAM consumers by the budget estimator. */
    char sp[64];
    snprintf(sp, sizeof(sp), "/proc/%d/stat", (int)pid);
    int fd = open(sp, O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        char buf[256];
        ssize_t n = read(fd, buf, sizeof(buf) - 1);
        close(fd);
        if (n > 0) {
            buf[n] = '\0';
            char *rp = strrchr(buf, ')');
            if (rp && rp[1] == ' ' && (rp[2] == 'Z' || rp[2] == 'X')) return 0;
        }
    }
    return 1;
}

static int vk_find_or_claim_pid_slot(EntropicVramLedger *l) {
    if (!l) return -1;
    int32_t me = (int32_t)getpid();
    for (int i = 0; i < EVR_MAX_PIDS; i++) {
        if (atomic_load_explicit(&l->pids[i].pid, memory_order_relaxed) == me) {
            /* R14 (audit GX-6): zero a recycled pid's stale counters on claim — the
             * reaper only cleans slots whose pid scans dead, so a live claimant made
             * the dead owner's bytes permanent (premature strict-mode OOM). */
            atomic_store_explicit(&l->pids[i].vk_bytes, 0ull, memory_order_relaxed);
            atomic_store_explicit(&l->pids[i].raw_bytes, 0ull, memory_order_relaxed);
            return i;
        }
    }
    for (int i = 0; i < EVR_MAX_PIDS; i++) {
        int32_t expected = 0;
        if (atomic_compare_exchange_strong_explicit(&l->pids[i].pid, &expected, me, memory_order_acq_rel, memory_order_relaxed)) {
            atomic_store_explicit(&l->pids[i].vk_bytes, 0ull, memory_order_relaxed);
            atomic_store_explicit(&l->pids[i].raw_bytes, 0ull, memory_order_relaxed);
            return i;
        }
    }
    for (int i = 0; i < EVR_MAX_PIDS; i++) {
        int32_t owner = atomic_load_explicit(&l->pids[i].pid, memory_order_relaxed);
        if (owner > 1 && !vk_pid_alive(owner)) {
            if (atomic_compare_exchange_strong_explicit(&l->pids[i].pid, &owner, me, memory_order_acq_rel, memory_order_relaxed)) {
                atomic_store_explicit(&l->pids[i].vk_bytes, 0ull, memory_order_relaxed);
                atomic_store_explicit(&l->pids[i].raw_bytes, 0ull, memory_order_relaxed);
                return i;
            }
        }
    }
    return -1;
}

static void add_vk_live_bytes(EntropicVramLedger *l, uint64_t added) {
    if (!l || added == 0) return;
    int slot = vk_find_or_claim_pid_slot(l);
    if (slot >= 0) {
        atomic_fetch_add_explicit(&l->pids[slot].vk_bytes, added, memory_order_relaxed);
    }
}

static void sub_vk_live_bytes(EntropicVramLedger *l, uint64_t freed) {
    if (!l || freed == 0) return;
    int slot = vk_find_or_claim_pid_slot(l);
    if (slot < 0) return;
    uint64_t cur = atomic_load_explicit(&l->pids[slot].vk_bytes, memory_order_relaxed);
    while (cur > 0) {
        uint64_t nxt = (freed >= cur) ? 0ull : (cur - freed);
        if (atomic_compare_exchange_weak_explicit(&l->pids[slot].vk_bytes, &cur, nxt, memory_order_relaxed, memory_order_relaxed)) {
            break;
        }
    }
}

static EntropicVramLedger *get_ledger(void) {
    pthread_once(&g_vk_fork_once, vk_layer_register_atfork);
    if (g_ledger) return g_ledger;
    const char *env_mb = getenv("ENTROPIC_VRAM_MB");
    if (env_mb && env_mb[0]) {
        unsigned long mb = strtoul(env_mb, NULL, 10);
        if (mb >= 64 && mb <= 4096) g_fallback_cap_bytes = (uint64_t)mb * 1024ull * 1024ull;
    }
    const char *enf = getenv("ENTROPIC_VRAM_ENFORCEMENT");
    g_strict_wall = (enf && strcmp(enf, "strict") == 0) ? 1 : 0;

    int fd = open(LEDGER_PATH, O_RDWR | O_CREAT | O_CLOEXEC, 0666);
    if (fd < 0) return NULL;
    struct stat st;
    if (fstat(fd, &st) != 0 || (size_t)st.st_size < sizeof(EntropicVramLedger)) {
        if (ftruncate(fd, (off_t)sizeof(EntropicVramLedger)) != 0) { close(fd); return NULL; }
    }
    /* B7: serialize the first-open init across processes — two racing first openers
     * could each see magic==0 and memset over the other's pid-slot accounting,
     * under-counting usage and weakening the strict VRAM wall (fail-open). */
    flock(fd, LOCK_EX);
    void *m = mmap(NULL, sizeof(EntropicVramLedger), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (m == MAP_FAILED) { flock(fd, LOCK_UN); close(fd); return NULL; }
    EntropicVramLedger *l = (EntropicVramLedger *)m;
    if (l->magic != LEDGER_MAGIC) {
        memset(l, 0, sizeof(*l));
        l->magic = LEDGER_MAGIC;
        l->hard_cap_bytes = g_fallback_cap_bytes;
        atomic_store(&l->host_dynamic_budget, g_fallback_cap_bytes);
    }
    flock(fd, LOCK_UN);
    close(fd);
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
    uint64_t total_vk = 0ull, total_raw = 0ull;
    for (int i = 0; i < EVR_MAX_PIDS; i++) {
        int32_t owner = atomic_load_explicit(&l->pids[i].pid, memory_order_relaxed);
        if (owner <= 0) continue;
        if (!vk_pid_alive(owner)) {
            if (atomic_compare_exchange_strong_explicit(&l->pids[i].pid, &owner, 0, memory_order_acq_rel, memory_order_relaxed)) {
                atomic_store_explicit(&l->pids[i].vk_bytes, 0ull, memory_order_relaxed);
                atomic_store_explicit(&l->pids[i].raw_bytes, 0ull, memory_order_relaxed);
            }
            continue;
        }
        total_vk  += atomic_load_explicit(&l->pids[i].vk_bytes, memory_order_relaxed);
        total_raw += atomic_load_explicit(&l->pids[i].raw_bytes, memory_order_relaxed);
    }
    atomic_store_explicit(&l->vk_live_bytes, total_vk, memory_order_relaxed);
    atomic_store_explicit(&l->raw_gpu_bytes, total_raw, memory_order_relaxed);
    return total_vk + total_raw + atomic_load_explicit(&l->host_shadow_bytes, memory_order_relaxed);
}

static void clamp_mem_props(VkPhysicalDeviceMemoryProperties *props) {
    if (!props) return;
    EntropicVramLedger *l = get_ledger();
    uint64_t cap = l && l->hard_cap_bytes ? l->hard_cap_bytes : g_fallback_cap_bytes;
    for (uint32_t i = 0; i < props->memoryHeapCount && i < VK_MAX_MEMORY_HEAPS; i++) {
        /* N14: a 0-size heap is a non-usable placeholder — do NOT inflate it
         * to the cap (that advertised nonexistent memory to the app); leave
         * it at 0 and only clamp oversized real heaps. */
        if (props->memoryHeaps[i].size == 0) continue;
        if (props->memoryHeaps[i].size > cap) {
            props->memoryHeaps[i].size = cap;
        }
    }
}

static void hook_vkGetPhysicalDeviceMemoryProperties(
    VkPhysicalDevice pd, VkPhysicalDeviceMemoryProperties *pProps
) {
    pthread_mutex_lock(&g_mtx);
    InstDispatch *id = find_inst_dispatch_locked(pd);
    PFN_vkGetPhysicalDeviceMemoryProperties fn = id ? id->mem_props : NULL;
    pthread_mutex_unlock(&g_mtx);
    if (fn) fn(pd, pProps);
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
                /* N14: per-heap budget bounded by that heap's (already
                 * clamped) size — the ledger budget is an aggregate cap
                 * across heaps, not a per-heap entitlement handed to every
                 * heap index. */
                VkDeviceSize heap_sz = pProps2->memoryProperties.memoryHeaps[i].size;
                VkDeviceSize hb = (heap_sz < bud) ? heap_sz : bud;
                b->heapBudget[i] = hb;
                b->heapUsage[i] = (use < hb) ? use : hb;
            }
        }
    }
}

static void hook_vkGetPhysicalDeviceMemoryProperties2(
    VkPhysicalDevice pd, VkPhysicalDeviceMemoryProperties2 *pProps2
) {
    pthread_mutex_lock(&g_mtx);
    InstDispatch *id = find_inst_dispatch_locked(pd);
    PFN_vkGetPhysicalDeviceMemoryProperties2 fn = id ? id->mem_props2 : NULL;
    pthread_mutex_unlock(&g_mtx);
    if (fn) fn(pd, pProps2);
    patch_mem_props2(pProps2);
}

static void hook_vkGetPhysicalDeviceMemoryProperties2KHR(
    VkPhysicalDevice pd, VkPhysicalDeviceMemoryProperties2 *pProps2
) {
    pthread_mutex_lock(&g_mtx);
    InstDispatch *id = find_inst_dispatch_locked(pd);
    PFN_vkGetPhysicalDeviceMemoryProperties2 fn = id ? (id->mem_props2_khr ? id->mem_props2_khr : id->mem_props2) : NULL;
    pthread_mutex_unlock(&g_mtx);
    if (fn) fn(pd, pProps2);
    patch_mem_props2(pProps2);
}

static int track_alloc_locked(VkDevice dev, VkDeviceMemory handle, uint64_t req) {
    if (!g_allocs) {
        g_allocs = (TrackedAlloc *)calloc(INITIAL_ALLOC_CAP, sizeof(TrackedAlloc));
        if (!g_allocs) return 0;
        g_alloc_cap = INITIAL_ALLOC_CAP;
    }
    for (size_t i = 0; i < g_alloc_cap; i++) {
        if (g_allocs[i].handle == 0) {
            g_allocs[i].dev = dev;
            g_allocs[i].handle = handle;
            g_allocs[i].size = req;
            return 1;
        }
    }
    if (g_alloc_cap < MAX_ALLOC_CAP) {
        size_t new_cap = g_alloc_cap * 2u;
        if (new_cap > MAX_ALLOC_CAP) new_cap = MAX_ALLOC_CAP;
        TrackedAlloc *grown = (TrackedAlloc *)realloc(g_allocs, new_cap * sizeof(TrackedAlloc));
        if (grown) {
            memset(grown + g_alloc_cap, 0, (new_cap - g_alloc_cap) * sizeof(TrackedAlloc));
            size_t slot = g_alloc_cap;
            g_allocs = grown;
            g_alloc_cap = new_cap;
            g_allocs[slot].dev = dev;
            g_allocs[slot].handle = handle;
            g_allocs[slot].size = req;
            return 1;
        }
    }
    return 0;
}

static VkResult hook_vkAllocateMemory(
    VkDevice dev, const VkMemoryAllocateInfo *pInfo, const void *pAlloc, VkDeviceMemory *pMem
) {
    pthread_mutex_lock(&g_mtx);
    DevDispatch *dd = find_dev_dispatch_locked(dev);
    PFN_vkAllocateMemory fn = dd ? dd->alloc_mem : NULL;
    pthread_mutex_unlock(&g_mtx);
    if (!fn) return VK_ERROR_OUT_OF_DEVICE_MEMORY;

    uint64_t req = pInfo ? (uint64_t)pInfo->allocationSize : 0ull;
    EntropicVramLedger *l = get_ledger();
    /* R10-35: the strict wall used to be check-then-account with no serialization —
     * N racing vkAllocateMemory calls each read a stale usage and collectively
     * over-committed past hard_cap_bytes, defeating the wall's whole purpose. Reserve
     * the bytes on the (atomic, shared) ledger BEFORE the driver call and hand the
     * reservation back only when the allocation fails: in-flight reservations are
     * visible to every other contender's wall check, in-process and cross-process. */
    bool reserved = false;
    if (g_strict_wall && l && req > 0) {
        uint64_t hard = l->hard_cap_bytes ? l->hard_cap_bytes : g_fallback_cap_bytes;
        add_vk_live_bytes(l, req);
        reserved = true;
        uint64_t used = current_usage(l);
        if (used > hard) {
            sub_vk_live_bytes(l, req);
            static _Atomic int wall_logs = 0;
            if (atomic_fetch_add_explicit(&wall_logs, 1, memory_order_relaxed) < 3) {
                fprintf(stderr, "[ENTROPIC:VRAM] Strict wall blocked %lluB (used=%lluMB / cap=%lluMB)\n",
                        (unsigned long long)req,
                        (unsigned long long)(used / (1024ull * 1024ull)),
                        (unsigned long long)(hard / (1024ull * 1024ull)));
            }
            return VK_ERROR_OUT_OF_DEVICE_MEMORY;
        }
    }

    vk_notify_shm_alloc_enter();
    VkResult res = fn(dev, pInfo, pAlloc, pMem);
    vk_notify_shm_alloc_exit();

    if (res == VK_SUCCESS && pMem && *pMem && req > 0) {
        pthread_mutex_lock(&g_mtx);
        int tracked = track_alloc_locked(dev, *pMem, req);
        pthread_mutex_unlock(&g_mtx);
        if (tracked && l && !reserved) {
            add_vk_live_bytes(l, req);
        }
        /* reserved && tracked: bytes were pre-added above. !tracked: the reservation
         * stays (conservative overcount of a rare bookkeeping failure) so the wall
         * never undercounts. */
    } else if (reserved) {
        sub_vk_live_bytes(l, req);
    }
    return res;
}

static void hook_vkFreeMemory(VkDevice dev, VkDeviceMemory mem, const void *pAlloc) {
    uint64_t freed = 0;
    pthread_mutex_lock(&g_mtx);
    DevDispatch *dd = find_dev_dispatch_locked(dev);
    PFN_vkFreeMemory fn = dd ? dd->free_mem : NULL;
    if (mem && g_allocs) {
        for (size_t i = 0; i < g_alloc_cap; i++) {
            if (g_allocs[i].handle == mem && (g_allocs[i].dev == dev || !dev)) {
                freed = g_allocs[i].size;
                g_allocs[i].dev = NULL;
                g_allocs[i].handle = 0;
                g_allocs[i].size = 0;
                break;
            }
        }
    }
    pthread_mutex_unlock(&g_mtx);

    if (freed > 0) {
        sub_vk_live_bytes(get_ledger(), freed);
    }
    if (fn) {
        vk_notify_shm_alloc_enter();
        fn(dev, mem, pAlloc);
        vk_notify_shm_alloc_exit();
    }
}

static void hook_vkDestroyDevice(VkDevice dev, const void *pAlloc) {
    uint64_t reclaimed = 0;
    PFN_vkDestroyDevice fn = NULL;
    void *k = vk_dispatch_key(dev);

    pthread_mutex_lock(&g_mtx);
    if (g_allocs && dev) {
        for (size_t i = 0; i < g_alloc_cap; i++) {
            if (g_allocs[i].handle != 0 && g_allocs[i].dev == dev) {
                reclaimed += g_allocs[i].size;
                g_allocs[i].dev = NULL;
                g_allocs[i].handle = 0;
                g_allocs[i].size = 0;
            }
        }
    }
    for (int i = 0; i < MAX_DISPATCH_SLOTS; i++) {
        if (g_dev_tbl[i].key == k && k != NULL) {
            fn = g_dev_tbl[i].destroy_dev;
            memset(&g_dev_tbl[i], 0, sizeof(g_dev_tbl[i]));
            break;
        }
    }
    pthread_mutex_unlock(&g_mtx);

    if (reclaimed > 0) {
        sub_vk_live_bytes(get_ledger(), reclaimed);
    }
    if (fn) fn(dev, pAlloc);
}

static void hook_vkDestroyInstance(VkInstance inst, const void *pAlloc) {
    PFN_vkDestroyInstance fn = NULL;
    void *k = vk_dispatch_key(inst);

    pthread_mutex_lock(&g_mtx);
    for (int i = 0; i < MAX_DISPATCH_SLOTS; i++) {
        if (g_inst_tbl[i].key == k && k != NULL) {
            fn = g_inst_tbl[i].destroy_inst;
            memset(&g_inst_tbl[i], 0, sizeof(g_inst_tbl[i]));
            break;
        }
    }
    pthread_mutex_unlock(&g_mtx);

    if (fn) fn(inst, pAlloc);
}

__attribute__((destructor))
static void entropic_vk_layer_dtor(void) {
    uint64_t leaked = 0;
    pthread_mutex_lock(&g_mtx);
    if (g_allocs) {
        for (size_t i = 0; i < g_alloc_cap; i++) {
            if (g_allocs[i].handle != 0) {
                leaked += g_allocs[i].size;
                g_allocs[i].handle = 0;
                g_allocs[i].size = 0;
            }
        }
        free(g_allocs);
        g_allocs = NULL;
        g_alloc_cap = 0;
    }
    pthread_mutex_unlock(&g_mtx);
    if (leaked > 0 && g_ledger) {
        sub_vk_live_bytes(g_ledger, leaked);
    }
}

static VkResult hook_vkCreateInstance(const void *pCreateInfo, const void *pAllocator, VkInstance *pInstance) {
    VkLayerInstanceCreateInfo *ci = (VkLayerInstanceCreateInfo *)((const VkBaseInStructure *)pCreateInfo)->pNext;
    while (ci && !(ci->sType == VK_STRUCTURE_TYPE_LOADER_INSTANCE_CREATE_INFO && ci->function == 0)) {
        ci = (VkLayerInstanceCreateInfo *)ci->pNext;
    }
    if (!ci || !ci->u.pLayerInfo) return -7;
    PFN_vkGetInstanceProcAddr next_gipa = ci->u.pLayerInfo->pfnNextGetInstanceProcAddr;
    PFN_vkGetInstanceProcAddr next_gpdpa = ci->u.pLayerInfo->pfnNextGetPhysicalDeviceProcAddr;
    ci->u.pLayerInfo = ci->u.pLayerInfo->pNext;

    PFN_vkCreateInstance next_ci = (PFN_vkCreateInstance)next_gipa(NULL, "vkCreateInstance");
    if (!next_ci) return -7;
    VkResult res = next_ci(pCreateInfo, pAllocator, pInstance);
    if (res == VK_SUCCESS && pInstance && *pInstance) {
        void *k = vk_dispatch_key(*pInstance);
        pthread_mutex_lock(&g_mtx);
        int slot = -1;
        for (int i = 0; i < MAX_DISPATCH_SLOTS; i++) {
            if (g_inst_tbl[i].key == k || g_inst_tbl[i].key == NULL) { slot = i; break; }
        }
        if (slot < 0) {
            /* B6: every slot holds a live instance — fail closed (destroy the just-created
             * instance) instead of overwriting the last entry: the displaced instance would
             * key-miss and every later hook on it failed closed anyway. */
            pthread_mutex_unlock(&g_mtx);
            PFN_vkDestroyInstance next_di = (PFN_vkDestroyInstance)next_gipa(*pInstance, "vkDestroyInstance");
            if (next_di) next_di(*pInstance, NULL);
            *pInstance = VK_NULL_HANDLE;
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        g_inst_tbl[slot].key = k;
        g_inst_tbl[slot].gipa = next_gipa;
        g_inst_tbl[slot].gpdpa = next_gpdpa;
        g_inst_tbl[slot].destroy_inst = (PFN_vkDestroyInstance)next_gipa(*pInstance, "vkDestroyInstance");
        g_inst_tbl[slot].mem_props = (PFN_vkGetPhysicalDeviceMemoryProperties)next_gipa(*pInstance, "vkGetPhysicalDeviceMemoryProperties");
        g_inst_tbl[slot].mem_props2 = (PFN_vkGetPhysicalDeviceMemoryProperties2)next_gipa(*pInstance, "vkGetPhysicalDeviceMemoryProperties2");
        g_inst_tbl[slot].mem_props2_khr = (PFN_vkGetPhysicalDeviceMemoryProperties2)next_gipa(*pInstance, "vkGetPhysicalDeviceMemoryProperties2KHR");
        pthread_mutex_unlock(&g_mtx);
        get_ledger();
    }
    return res;
}

/* ==================== BI-DIRECTIONAL GLOVEBOX OUTBOUND FAULT TRAP ==================== */
#define VK_EGBX_PATH        "/tmp/entropic/cube_glovebox.shm"
#define VK_EGBX_MAGIC       0x45474258u
#define VK_EGBX_MAX_ENTRIES 64
#define VK_EGBX_BIT_SYSMEM  (1u << 0)

typedef struct {
    _Atomic uint32_t comm_hash;
    _Atomic uint32_t policy_mask;
    _Atomic uint32_t fault_mask;
    _Atomic uint32_t fault_count;
    char             comm_name[16];
} VkEgbxEntry;

typedef struct {
    uint32_t         magic;
    uint32_t         version;
    _Atomic uint32_t global_mask;
    _Atomic uint32_t active_quarantines;
    _Atomic uint64_t last_fault_ns;
    uint8_t          reserved[40];
    VkEgbxEntry      entries[VK_EGBX_MAX_ENTRIES];
} VkEgbxShm;

static void vk_glovebox_report_fault(uint32_t fault_bit, uint32_t escalate_policy) {
    const char *bypass = getenv("ENTROPIC_GLOVEBOX_BYPASS");
    if (bypass && bypass[0] == '1') return;
    int fd = open(VK_EGBX_PATH, O_RDWR | O_CLOEXEC);
    if (fd < 0) return;
    struct stat st;
    if (fstat(fd, &st) != 0 || (size_t)st.st_size < sizeof(VkEgbxShm)) { close(fd); return; }
    void *m = mmap(NULL, sizeof(VkEgbxShm), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    close(fd);
    if (m == MAP_FAILED) return;
    VkEgbxShm *gb = (VkEgbxShm *)m;
    if (gb->magic != VK_EGBX_MAGIC) { munmap(m, sizeof(VkEgbxShm)); return; }

    char comm[16] = {0};
    int cfd = open("/proc/self/comm", O_RDONLY | O_CLOEXEC);
    if (cfd >= 0) {
        ssize_t n = read(cfd, comm, sizeof(comm) - 1);
        close(cfd);
        if (n > 0) {
            comm[n] = '\0';
            while (n > 0 && (comm[n - 1] == '\n' || comm[n - 1] == '\r')) comm[--n] = '\0';
        }
    }
    if (!comm[0]) snprintf(comm, sizeof(comm), "pid_%d", (int)getpid());
    uint32_t h = 2166136261u;
    for (size_t i = 0; comm[i]; i++) { h ^= (uint32_t)(unsigned char)comm[i]; h *= 16777619u; }
    if (h == 0u) h = 1u;

    int slot = -1;
    for (int i = 0; i < VK_EGBX_MAX_ENTRIES; i++) {
        if (atomic_load_explicit(&gb->entries[i].comm_hash, memory_order_acquire) == h) { slot = i; break; }
    }
    if (slot < 0) {
        for (int i = 0; i < VK_EGBX_MAX_ENTRIES; i++) {
            uint32_t expected = 0u;
            if (atomic_compare_exchange_strong_explicit(&gb->entries[i].comm_hash, &expected, h,
                                                        memory_order_acq_rel, memory_order_relaxed)) {
                memcpy(gb->entries[i].comm_name, comm, sizeof(gb->entries[i].comm_name));
                atomic_fetch_add_explicit(&gb->active_quarantines, 1u, memory_order_relaxed);
                slot = i;
                break;
            }
        }
    }
    if (slot >= 0) {
        atomic_fetch_or_explicit(&gb->entries[slot].fault_mask, fault_bit, memory_order_acq_rel);
        atomic_fetch_or_explicit(&gb->entries[slot].policy_mask, escalate_policy, memory_order_acq_rel);
        atomic_fetch_add_explicit(&gb->entries[slot].fault_count, 1u, memory_order_relaxed);
        struct timespec ts;
        clock_gettime(CLOCK_REALTIME, &ts);
        uint64_t now_ns = (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
        atomic_store_explicit(&gb->last_fault_ns, now_ns, memory_order_release);
    }
    munmap(m, sizeof(VkEgbxShm));
}

static VkResult hook_vkQueueSubmit(VkQueue queue, uint32_t submitCount, const void *pSubmits, uint64_t fence) {
    pthread_mutex_lock(&g_mtx);
    DevDispatch *dd = find_dev_dispatch_locked((void *)queue); /* N8: queue's dispatch key == its device's */
    PFN_vkQueueSubmit fn = dd ? dd->queue_submit : NULL;
    pthread_mutex_unlock(&g_mtx);
    if (!fn) return VK_ERROR_DEVICE_LOST;
    VkResult res = fn(queue, submitCount, pSubmits, fence);
    if (__builtin_expect(res == VK_ERROR_DEVICE_LOST, 0)) {
        vk_glovebox_report_fault(VK_EGBX_BIT_SYSMEM, VK_EGBX_BIT_SYSMEM);
    }
    return res;
}

static VkResult hook_vkQueueWaitIdle(VkQueue queue) {
    pthread_mutex_lock(&g_mtx);
    DevDispatch *dd = find_dev_dispatch_locked((void *)queue); /* N8 */
    PFN_vkQueueWaitIdle fn = dd ? dd->queue_wait_idle : NULL;
    pthread_mutex_unlock(&g_mtx);
    if (!fn) return VK_ERROR_DEVICE_LOST;
    VkResult res = fn(queue);
    if (__builtin_expect(res == VK_ERROR_DEVICE_LOST, 0)) {
        vk_glovebox_report_fault(VK_EGBX_BIT_SYSMEM, VK_EGBX_BIT_SYSMEM);
    }
    return res;
}

static VkResult hook_vkDeviceWaitIdle(VkDevice dev) {
    pthread_mutex_lock(&g_mtx);
    DevDispatch *dd = find_dev_dispatch_locked(dev);
    PFN_vkDeviceWaitIdle fn = dd ? dd->device_wait_idle : NULL;
    pthread_mutex_unlock(&g_mtx);
    if (!fn) return VK_ERROR_DEVICE_LOST;
    VkResult res = fn(dev);
    if (__builtin_expect(res == VK_ERROR_DEVICE_LOST, 0)) {
        vk_glovebox_report_fault(VK_EGBX_BIT_SYSMEM, VK_EGBX_BIT_SYSMEM);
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
        void *k = vk_dispatch_key(*pDevice);
        pthread_mutex_lock(&g_mtx);
        int slot = -1;
        for (int i = 0; i < MAX_DISPATCH_SLOTS; i++) {
            if (g_dev_tbl[i].key == k || g_dev_tbl[i].key == NULL) { slot = i; break; }
        }
        if (slot < 0) {
            /* B6: every slot holds a live device — fail closed instead of clobbering
             * entry 0 and silently displacing a live device's dispatch pointers. */
            pthread_mutex_unlock(&g_mtx);
            PFN_vkDestroyDevice next_dd = (PFN_vkDestroyDevice)next_gdpa(*pDevice, "vkDestroyDevice");
            if (next_dd) next_dd(*pDevice, NULL);
            *pDevice = VK_NULL_HANDLE;
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        g_dev_tbl[slot].key = k;
        g_dev_tbl[slot].dev = *pDevice;
        g_dev_tbl[slot].gdpa = next_gdpa;
        g_dev_tbl[slot].destroy_dev = (PFN_vkDestroyDevice)next_gdpa(*pDevice, "vkDestroyDevice");
        g_dev_tbl[slot].alloc_mem = (PFN_vkAllocateMemory)next_gdpa(*pDevice, "vkAllocateMemory");
        g_dev_tbl[slot].free_mem = (PFN_vkFreeMemory)next_gdpa(*pDevice, "vkFreeMemory");
        g_dev_tbl[slot].queue_submit = (PFN_vkQueueSubmit)next_gdpa(*pDevice, "vkQueueSubmit");
        g_dev_tbl[slot].queue_wait_idle = (PFN_vkQueueWaitIdle)next_gdpa(*pDevice, "vkQueueWaitIdle");
        g_dev_tbl[slot].device_wait_idle = (PFN_vkDeviceWaitIdle)next_gdpa(*pDevice, "vkDeviceWaitIdle");
        pthread_mutex_unlock(&g_mtx);
    }
    return res;
}

__attribute__((visibility("default")))
PFN_vkVoidFunction vkGetDeviceProcAddr(VkDevice dev, const char *pName) {
    if (!pName) return NULL;
    if (strcmp(pName, "vkGetDeviceProcAddr") == 0) return (PFN_vkVoidFunction)vkGetDeviceProcAddr;
    if (strcmp(pName, "vkDestroyDevice") == 0)     return (PFN_vkVoidFunction)hook_vkDestroyDevice;
    if (strcmp(pName, "vkAllocateMemory") == 0)    return (PFN_vkVoidFunction)hook_vkAllocateMemory;
    if (strcmp(pName, "vkFreeMemory") == 0)        return (PFN_vkVoidFunction)hook_vkFreeMemory;
    if (strcmp(pName, "vkQueueSubmit") == 0)       return (PFN_vkVoidFunction)hook_vkQueueSubmit;
    if (strcmp(pName, "vkQueueWaitIdle") == 0)     return (PFN_vkVoidFunction)hook_vkQueueWaitIdle;
    if (strcmp(pName, "vkDeviceWaitIdle") == 0)    return (PFN_vkVoidFunction)hook_vkDeviceWaitIdle;
    pthread_mutex_lock(&g_mtx);
    DevDispatch *dd = find_dev_dispatch_locked(dev);
    PFN_vkGetDeviceProcAddr gdpa = dd ? dd->gdpa : NULL;
    pthread_mutex_unlock(&g_mtx);
    return gdpa ? gdpa(dev, pName) : NULL;
}

__attribute__((visibility("default")))
PFN_vkVoidFunction vk_layerGetPhysicalDeviceProcAddr(VkInstance inst, const char *pName) {
    if (!pName) return NULL;
    if (strcmp(pName, "vkGetPhysicalDeviceMemoryProperties") == 0)     return (PFN_vkVoidFunction)hook_vkGetPhysicalDeviceMemoryProperties;
    if (strcmp(pName, "vkGetPhysicalDeviceMemoryProperties2") == 0)    return (PFN_vkVoidFunction)hook_vkGetPhysicalDeviceMemoryProperties2;
    if (strcmp(pName, "vkGetPhysicalDeviceMemoryProperties2KHR") == 0) return (PFN_vkVoidFunction)hook_vkGetPhysicalDeviceMemoryProperties2KHR;
    pthread_mutex_lock(&g_mtx);
    InstDispatch *id = find_inst_dispatch_locked(inst);
    PFN_vkGetInstanceProcAddr gpdpa = id ? id->gpdpa : NULL;
    pthread_mutex_unlock(&g_mtx);
    return gpdpa ? gpdpa(inst, pName) : NULL;
}

__attribute__((visibility("default")))
PFN_vkVoidFunction vkGetInstanceProcAddr(VkInstance inst, const char *pName) {
    if (!pName) return NULL;
    if (strcmp(pName, "vkGetInstanceProcAddr") == 0) return (PFN_vkVoidFunction)vkGetInstanceProcAddr;
    if (strcmp(pName, "vkCreateInstance") == 0)      return (PFN_vkVoidFunction)hook_vkCreateInstance;
    if (strcmp(pName, "vkDestroyInstance") == 0)     return (PFN_vkVoidFunction)hook_vkDestroyInstance;
    if (strcmp(pName, "vkCreateDevice") == 0)        return (PFN_vkVoidFunction)hook_vkCreateDevice;
    if (strcmp(pName, "vkDestroyDevice") == 0)       return (PFN_vkVoidFunction)hook_vkDestroyDevice;
    if (strcmp(pName, "vkGetDeviceProcAddr") == 0)   return (PFN_vkVoidFunction)vkGetDeviceProcAddr;
    if (strcmp(pName, "vkGetPhysicalDeviceMemoryProperties") == 0)     return (PFN_vkVoidFunction)hook_vkGetPhysicalDeviceMemoryProperties;
    if (strcmp(pName, "vkGetPhysicalDeviceMemoryProperties2") == 0)    return (PFN_vkVoidFunction)hook_vkGetPhysicalDeviceMemoryProperties2;
    if (strcmp(pName, "vkGetPhysicalDeviceMemoryProperties2KHR") == 0) return (PFN_vkVoidFunction)hook_vkGetPhysicalDeviceMemoryProperties2KHR;
    if (strcmp(pName, "vkAllocateMemory") == 0)      return (PFN_vkVoidFunction)hook_vkAllocateMemory;
    if (strcmp(pName, "vkFreeMemory") == 0)          return (PFN_vkVoidFunction)hook_vkFreeMemory;
    if (strcmp(pName, "vkQueueSubmit") == 0)         return (PFN_vkVoidFunction)hook_vkQueueSubmit;
    if (strcmp(pName, "vkQueueWaitIdle") == 0)       return (PFN_vkVoidFunction)hook_vkQueueWaitIdle;
    if (strcmp(pName, "vkDeviceWaitIdle") == 0)      return (PFN_vkVoidFunction)hook_vkDeviceWaitIdle;
    pthread_mutex_lock(&g_mtx);
    InstDispatch *id = find_inst_dispatch_locked(inst);
    if (!id && inst == NULL) {
        /* B6: global commands (e.g. vkEnumerateInstanceVersion) arrive with a NULL
         * instance — with 2+ live entries the N8 fallback returned NULL and apps
         * treated the command as unavailable; any live entry resolves global
         * commands equally well. */
        for (int i = 0; i < MAX_DISPATCH_SLOTS; i++) {
            if (g_inst_tbl[i].key != NULL) { id = &g_inst_tbl[i]; break; }
        }
    }
    PFN_vkGetInstanceProcAddr gipa = id ? id->gipa : NULL;
    pthread_mutex_unlock(&g_mtx);
    return gipa ? gipa(inst, pName) : NULL;
}

__attribute__((visibility("default")))
VkResult vkNegotiateLoaderLayerInterfaceVersion(VkNegotiateLayerInterface *pVersionStruct) {
    if (!pVersionStruct) return -7;
    if (pVersionStruct->loaderLayerInterfaceVersion > 2u) {
        pVersionStruct->loaderLayerInterfaceVersion = 2u;
    }
    pVersionStruct->pfnGetInstanceProcAddr = vkGetInstanceProcAddr;
    pVersionStruct->pfnGetDeviceProcAddr = vkGetDeviceProcAddr;
    pVersionStruct->pfnGetPhysicalDeviceProcAddr = vk_layerGetPhysicalDeviceProcAddr;
    return VK_SUCCESS;
}
