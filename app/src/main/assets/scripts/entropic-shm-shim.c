#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/ipc.h>
#include <sys/mman.h>
#include <sys/shm.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

/*
 * Rootless Android SysV SHM -> POSIX /dev/shm Direct-Arena Shim.
 * Unlocks zero-socket-copy X11 MIT-SHM presentation across Xvfb, Mesa Turnip/Zink,
 * Freedreno, PanVK, VirGL, llvmpipe, Qt6, GTK, Firefox, and Chromium without
 * invoking Android-blocked SYS_shmget / SYS_shmat / SYS_shmctl syscalls.
 *
 * NOTE (future surface): the VirGL/Venus (vtest) pipes named above are FUTURE
 * bundle surfaces — they require libvirglserver.so to be shipped in jniLibs
 * (HardwareProbe gates them on its presence), which no current release does.
 * Nothing in this shim activates or advertises them; it merely works
 * unmodified should that daemon ever be bundled.
 */

#define REG_PATH       "/dev/shm/.entropic_sysv_v3"
#define SEG_FMT        "/dev/shm/entropic_seg_%d"
#define REG_MAGIC      0x45534833u /* "ESH3" */
#define MAX_SEGS       512
#define MAX_LOCAL_MAPS 512
#define MAX_ATTACH_PIDS 8
#define BASE_SHMID     0x10000

typedef struct {
    uint32_t in_use;
    uint32_t marked_rmid;
    int32_t  shmid;
    int32_t  key;
    uint64_t size;
    uint32_t mode;
    uint32_t uid;
    uint32_t gid;
    int32_t  cpid;
    int32_t  lpid;
    int32_t  nattch;
    int32_t  attach_pids[MAX_ATTACH_PIDS];
    int64_t  atime_sec;
    int64_t  dtime_sec;
    int64_t  ctime_sec;
} ShmSlot;

typedef struct {
    uint32_t magic;
    int32_t  next_id;
    ShmSlot  slots[MAX_SEGS];
} ShmRegistry;

typedef struct {
    int      in_use;
    void    *addr;
    size_t   map_len;
    int      shmid;
    int      inherited; /* N7: mapping inherited via fork(), not counted in
                        * this process's registry nattch — shmdt() must not
                        * decrement it either. */
} LocalAttach;

#include <dlfcn.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <sys/ioctl.h>
#include <sys/sysinfo.h>

static pthread_mutex_t g_local_mtx = PTHREAD_MUTEX_INITIALIZER;
static int             g_reg_fd    = -1;
static ShmRegistry    *g_reg       = NULL;
static LocalAttach     g_maps[MAX_LOCAL_MAPS];
static pthread_once_t  g_fork_once = PTHREAD_ONCE_INIT;

static pthread_once_t  g_syms_once = PTHREAD_ONCE_INIT;
static int (*g_real_close)(int) = NULL;
static int (*g_real_ioctl)(int, unsigned long, ...) = NULL;
static int (*g_real_sysinfo)(struct sysinfo *) = NULL;

static void resolve_shim_syms(void) {
    g_real_close   = (int (*)(int))dlsym(RTLD_NEXT, "close");
    g_real_ioctl   = (int (*)(int, unsigned long, ...))dlsym(RTLD_NEXT, "ioctl");
    g_real_sysinfo = (int (*)(struct sysinfo *))dlsym(RTLD_NEXT, "sysinfo");
}

static int shim_raw_close(int fd) {
    pthread_once(&g_syms_once, resolve_shim_syms);
    if (g_real_close) return g_real_close(fd);
    errno = ENOSYS;
    return -1;
}

static void shim_reset_child_gpu_and_balloon(void);
static void shim_ensure_balloon_worker(void);

static void on_child_fork(void) {
    pthread_mutex_init(&g_local_mtx, NULL);
    /* N7: the child INHERITS the parent's mmap'd segments (fork preserves
     * MAP_SHARED mappings), so the local addr -> mapping records must stay
     * valid — zeroing them made every shmdt() in forked children (X
     * clients, Chromium-style sandboxers, Xvfb) return EINVAL and leak the
     * mappings. Records are re-flagged as inherited: this process never
     * incremented the shared registry's nattch for them, so its shmdt()
     * must not decrement it either (prevents premature IPC_RMID cleanup
     * while the parent still holds the segment). The child does NOT own
     * the parent's registry mapping / flock() open file description, so
     * those are dropped and re-opened lazily. */
    for (int i = 0; i < MAX_LOCAL_MAPS; i++) {
        if (g_maps[i].in_use) g_maps[i].inherited = 1;
    }
    if (g_reg != NULL && g_reg != MAP_FAILED) {
        munmap(g_reg, sizeof(ShmRegistry));
    }
    if (g_reg_fd >= 0) {
        shim_raw_close(g_reg_fd);
    }
    g_reg = NULL;
    g_reg_fd = -1;
    shim_reset_child_gpu_and_balloon();
}

static size_t align_page(size_t sz) {
    long ps = sysconf(_SC_PAGESIZE);
    size_t p = (ps > 0) ? (size_t)ps : 4096u;
    if (sz > SIZE_MAX - (p - 1u)) return 0; /* B10: near-SIZE_MAX sizes used to wrap to a tiny/0 allocation */
    return (sz + p - 1u) & ~(p - 1u);
}

static void register_atfork(void) {
    pthread_atfork(NULL, NULL, on_child_fork);
}

static ShmRegistry *open_registry(void) {
    pthread_once(&g_fork_once, register_atfork);
    if (g_reg != NULL && g_reg != MAP_FAILED && g_reg_fd >= 0) {
        return g_reg;
    }
    mkdir("/dev/shm", 01777);
    int fd = open(REG_PATH, O_RDWR | O_CREAT | O_CLOEXEC, 0666);
    if (fd < 0) return NULL;
    chmod(REG_PATH, 0666);

    flock(fd, LOCK_EX);
    struct stat st;
    if (fstat(fd, &st) != 0 || (size_t)st.st_size < sizeof(ShmRegistry)) {
        if (ftruncate(fd, (off_t)sizeof(ShmRegistry)) != 0) {
            flock(fd, LOCK_UN);
            shim_raw_close(fd);
            return NULL;
        }
    }
    void *m = mmap(NULL, sizeof(ShmRegistry), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (m == MAP_FAILED) {
        flock(fd, LOCK_UN);
        shim_raw_close(fd);
        return NULL;
    }
    ShmRegistry *reg = (ShmRegistry *)m;
    if (reg->magic != REG_MAGIC) {
        memset(reg, 0, sizeof(*reg));
        reg->magic = REG_MAGIC;
        reg->next_id = BASE_SHMID;
    }
    flock(fd, LOCK_UN);
    g_reg_fd = fd;
    g_reg = reg;
    return g_reg;
}

static void seg_path(int shmid, char *buf, size_t cap) {
    snprintf(buf, cap, SEG_FMT, shmid);
}

static int pid_alive(int pid) {
    if (pid <= 1) return 0;
    if (kill(pid, 0) != 0) return errno != ESRCH;
    /* Reject Linux zombies ('Z'/'X') that still respond 0 to kill(pid, 0) */
    char sp[64];
    snprintf(sp, sizeof(sp), "/proc/%d/stat", pid);
    int fd = open(sp, O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        char buf[256];
        ssize_t n = read(fd, buf, sizeof(buf) - 1);
        shim_raw_close(fd);
        if (n > 0) {
            buf[n] = '\0';
            char *rp = strrchr(buf, ')');
            if (rp && rp[1] == ' ' && (rp[2] == 'Z' || rp[2] == 'X')) return 0;
        }
    }
    return 1;
}

static void slot_record_attach(ShmSlot *s, int32_t pid) {
    for (int i = 0; i < MAX_ATTACH_PIDS; i++) {
        if (s->attach_pids[i] <= 0) {
            s->attach_pids[i] = pid;
            return;
        }
    }
}

static void slot_record_detach(ShmSlot *s, int32_t pid) {
    for (int i = 0; i < MAX_ATTACH_PIDS; i++) {
        if (s->attach_pids[i] == pid) {
            s->attach_pids[i] = 0;
            return;
        }
    }
}

static void slot_prune_dead_attaches(ShmSlot *s) {
    int dead = 0;
    for (int i = 0; i < MAX_ATTACH_PIDS; i++) {
        if (s->attach_pids[i] > 0 && !pid_alive(s->attach_pids[i])) {
            s->attach_pids[i] = 0;
            dead++;
        }
    }
    if (dead > 0) {
        s->nattch -= dead;
        if (s->nattch < 0) s->nattch = 0;
    }
}

static void gc_dead_slots(ShmRegistry *reg) {
    for (int i = 0; i < MAX_SEGS; i++) {
        ShmSlot *s = &reg->slots[i];
        if (!s->in_use) continue;
        slot_prune_dead_attaches(s);
        if (s->nattch <= 0 && s->marked_rmid) {
            char path[128];
            seg_path(s->shmid, path, sizeof(path));
            unlink(path);
            memset(s, 0, sizeof(*s));
        } else if (s->marked_rmid && !pid_alive(s->cpid) && !pid_alive(s->lpid)) {
            char path[128];
            seg_path(s->shmid, path, sizeof(path));
            unlink(path);
            memset(s, 0, sizeof(*s));
        }
    }
}

static ShmSlot *find_by_id(ShmRegistry *reg, int shmid) {
    for (int i = 0; i < MAX_SEGS; i++) {
        if (reg->slots[i].in_use && reg->slots[i].shmid == shmid) {
            return &reg->slots[i];
        }
    }
    return NULL;
}

static ShmSlot *find_by_key(ShmRegistry *reg, key_t key) {
    if (key == IPC_PRIVATE) return NULL;
    for (int i = 0; i < MAX_SEGS; i++) {
        if (reg->slots[i].in_use && !reg->slots[i].marked_rmid && reg->slots[i].key == (int32_t)key) {
            return &reg->slots[i];
        }
    }
    return NULL;
}

int shmget(key_t key, size_t size, int shmflg) {
    pthread_mutex_lock(&g_local_mtx);
    ShmRegistry *reg = open_registry();
    if (!reg) {
        pthread_mutex_unlock(&g_local_mtx);
        errno = ENOSPC;
        return -1;
    }
    flock(g_reg_fd, LOCK_EX);

    ShmSlot *existing = find_by_key(reg, key);
    if (existing == NULL && key != IPC_PRIVATE && (shmflg & IPC_CREAT)) {
        /* R6 minor: kernel parity — an attached-but-IPC_RMID'd segment still occupies
         * its key until the last detacher releases it; CREAT|EXCL must fail EEXIST.
         * R14 (audit GX-12): and plain CREAT (without EXCL) must return the EXISTING
         * (marked) id — the old code fell through and created a SECOND live segment
         * under the same key, breaking single-key single-segment semantics. */
        for (int i = 0; i < MAX_SEGS; i++) {
            if (reg->slots[i].in_use && reg->slots[i].marked_rmid && reg->slots[i].key == (int32_t)key) {
                if (shmflg & IPC_EXCL) {
                    flock(g_reg_fd, LOCK_UN);
                    pthread_mutex_unlock(&g_local_mtx);
                    errno = EEXIST;
                    return -1;
                }
                int mid = reg->slots[i].shmid;
                flock(g_reg_fd, LOCK_UN);
                pthread_mutex_unlock(&g_local_mtx);
                return mid;
            }
        }
    }
    if (existing != NULL) {
        if ((shmflg & IPC_CREAT) && (shmflg & IPC_EXCL)) {
            flock(g_reg_fd, LOCK_UN);
            pthread_mutex_unlock(&g_local_mtx);
            errno = EEXIST;
            return -1;
        }
        if (size > (size_t)existing->size) {
            flock(g_reg_fd, LOCK_UN);
            pthread_mutex_unlock(&g_local_mtx);
            errno = EINVAL;
            return -1;
        }
        int id = existing->shmid;
        flock(g_reg_fd, LOCK_UN);
        pthread_mutex_unlock(&g_local_mtx);
        return id;
    }

    if (key != IPC_PRIVATE && !(shmflg & IPC_CREAT)) {
        flock(g_reg_fd, LOCK_UN);
        pthread_mutex_unlock(&g_local_mtx);
        errno = ENOENT;
        return -1;
    }

    /* Native SysV shmget returns EINVAL when CREATing a segment of size 0 (below
     * SHMMIN): keep that contract instead of silently fabricating a 4096-byte segment. */
    if (size == 0 && (shmflg & IPC_CREAT)) {
        flock(g_reg_fd, LOCK_UN);
        pthread_mutex_unlock(&g_local_mtx);
        errno = EINVAL;
        return -1;
    }
    if (size == 0) size = 4096u;
    size_t alloc_sz = align_page(size);
    if (alloc_sz == 0) { /* B10: align_page overflow-wrapped — reject instead of allocating ~0 bytes */
        flock(g_reg_fd, LOCK_UN);
        pthread_mutex_unlock(&g_local_mtx);
        errno = EINVAL;
        return -1;
    }

    /* Enforce per-hydrant ENTROPIC_SHM_MAX_MB aggregate SysV SHM quota (bounded UMA memory) */
    uint64_t shm_max_bytes = 0;
    const char *shm_cap_env = getenv("ENTROPIC_SHM_MAX_MB");
    if (shm_cap_env && shm_cap_env[0]) {
        unsigned long mb = strtoul(shm_cap_env, NULL, 10);
        if (mb >= 32 && mb <= 4096) shm_max_bytes = (uint64_t)mb * 1024ull * 1024ull;
    }

    int free_idx = -1;
    for (int pass = 0; pass < 2; pass++) {
        if (pass == 1) gc_dead_slots(reg);
        free_idx = -1;
        uint64_t total_live_bytes = 0;
        for (int i = 0; i < MAX_SEGS; i++) {
            if (reg->slots[i].in_use) {
                total_live_bytes += reg->slots[i].size;
            } else if (free_idx < 0) {
                free_idx = i;
            }
        }
        int over_quota = (shm_max_bytes > 0 && total_live_bytes + (uint64_t)alloc_sz > shm_max_bytes);
        if (free_idx >= 0 && !over_quota) break;
        if (pass == 1 && (free_idx < 0 || over_quota)) {
            flock(g_reg_fd, LOCK_UN);
            pthread_mutex_unlock(&g_local_mtx);
            errno = ENOSPC;
            return -1;
        }
    }
    if (free_idx < 0) {
        flock(g_reg_fd, LOCK_UN);
        pthread_mutex_unlock(&g_local_mtx);
        errno = ENOSPC;
        return -1;
    }

    if (reg->next_id < BASE_SHMID || reg->next_id > 0x7FFF0000) {
        reg->next_id = BASE_SHMID;
    }
    int shmid = reg->next_id++;

    /* tmpfs extends lazily: open()+ftruncate() succeed even when the filesystem has no
     * pages left, and the FIRST WRITE TOUCH then SIGBUSes the caller (real SysV would
     * have failed shmget with ENOMEM and let MIT-SHM/X11/Chromium degrade gracefully).
     * Pre-check free space with statvfs and refuse creation up front instead. */
    struct statvfs sv;
    /* R14 (audit GX-11): ENTROPIC_SHM_ARENA_DIR was read HERE but never set by any
     * producer — and segment files go to the hardcoded /dev/shm paths, so a future
     * setter would audit a different filesystem than the one receiving segments.
     * Audit exactly where the files land. */
    if (statvfs("/dev/shm", &sv) == 0) {
        uint64_t free_bytes = (uint64_t)sv.f_bavail * (uint64_t)sv.f_bsize;
        if (free_bytes < (uint64_t)alloc_sz + (64u * 1024u)) {
            flock(g_reg_fd, LOCK_UN);
            pthread_mutex_unlock(&g_local_mtx);
            errno = ENOMEM;
            return -1;
        }
    }

    char path[128];
    seg_path(shmid, path, sizeof(path));
    unlink(path);
    int sfd = open(path, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0666);
    if (sfd < 0 || ftruncate(sfd, (off_t)alloc_sz) != 0) {
        int saved = errno ? errno : ENOMEM;
        if (sfd >= 0) shim_raw_close(sfd);
        unlink(path);
        flock(g_reg_fd, LOCK_UN);
        pthread_mutex_unlock(&g_local_mtx);
        errno = saved;
        return -1;
    }
    chmod(path, 0666);
    shim_raw_close(sfd);

    time_t now = time(NULL);
    ShmSlot *slot = &reg->slots[free_idx];
    memset(slot, 0, sizeof(*slot));
    slot->in_use      = 1u;
    slot->marked_rmid = 0u;
    slot->shmid       = shmid;
    slot->key         = (int32_t)key;
    slot->size        = (uint64_t)size;
    slot->mode        = (uint32_t)(shmflg & 0777) | 0666u;
    slot->uid         = (uint32_t)geteuid();
    slot->gid         = (uint32_t)getegid();
    slot->cpid        = (int32_t)getpid();
    slot->lpid        = (int32_t)getpid();
    slot->nattch      = 0;
    slot->ctime_sec   = (int64_t)now;

    flock(g_reg_fd, LOCK_UN);
    pthread_mutex_unlock(&g_local_mtx);
    shim_ensure_balloon_worker();
    return shmid;
}

/* Intentional divergences from kernel SysV shmat() semantics (N10), kept as
 * deliberate simplifications with the guarantees they preserve:
 *
 *  - No SHM_RND: a non-NULL shmaddr is only an mmap() ALIGNMENT HINT (the
 *    kernel picks a nearby address); it is never rounded down to a page.
 *    Guarantee: shmat() still succeeds for unaligned shmaddr, and the
 *    returned address is always page-aligned. Every real consumer here
 *    (X11 MIT-SHM, Chromium, Xvfb) passes NULL anyway.
 *
 *  - MAP_FIXED is used ONLY for the Linux SHM_REMAP extension (replace an
 *    existing mapping at shmaddr), mirroring kernel behavior. Guarantee:
 *    a plain shmat(addr) request can never clobber an existing mapping.
 *
 *  - 8-pid attach tracking cap (MAX_ATTACH_PIDS): attach_pids[] feeds only
 *    the dead-attacher liveness prune (slot_prune_dead_attaches); nattch
 *    itself is incremented exactly once per shmat() regardless. Beyond 8
 *    concurrent distinct attachers the extra pids are simply not recorded.
 *    Guarantee: worst case a dead 9th attacher's count lingers until the
 *    gc_dead_slots() cpid/lpid liveness fallback reclaims the slot after
 *    IPC_RMID — segments are reclaimed later, never leaked permanently.
 */
void *shmat(int shmid, const void *shmaddr, int shmflg) {
    pthread_mutex_lock(&g_local_mtx);
    ShmRegistry *reg = open_registry();
    if (!reg) {
        pthread_mutex_unlock(&g_local_mtx);
        errno = EINVAL;
        return (void *)-1;
    }
    flock(g_reg_fd, LOCK_EX);

    ShmSlot *slot = find_by_id(reg, shmid);
    if (!slot || slot->marked_rmid) {
        /* B5: the kernel fails shmat() with EINVAL on a segment already IPC_RMID'd —
         * attaching anyway resurrected removed segments (and their /dev/shm files),
         * which then stayed un-GC-able for the late attacher's lifetime. */
        flock(g_reg_fd, LOCK_UN);
        pthread_mutex_unlock(&g_local_mtx);
        errno = EINVAL;
        return (void *)-1;
    }

    int local_idx = -1;
    for (int i = 0; i < MAX_LOCAL_MAPS; i++) {
        if (!g_maps[i].in_use) {
            local_idx = i;
            break;
        }
    }
    if (local_idx < 0) {
        flock(g_reg_fd, LOCK_UN);
        pthread_mutex_unlock(&g_local_mtx);
        errno = EMFILE;
        return (void *)-1;
    }

    char path[128];
    seg_path(shmid, path, sizeof(path));
    int ro = (shmflg & SHM_RDONLY) ? 1 : 0;
    int sfd = open(path, (ro ? O_RDONLY : O_RDWR) | O_CLOEXEC);
    if (sfd < 0) {
        flock(g_reg_fd, LOCK_UN);
        pthread_mutex_unlock(&g_local_mtx);
        errno = EINVAL;
        return (void *)-1;
    }

    size_t map_len = align_page((size_t)slot->size);
    int prot = ro ? PROT_READ : (PROT_READ | PROT_WRITE);
    int mflags = MAP_SHARED;
    void *target = (void *)shmaddr;
    if (target != NULL && (shmflg & SHM_REMAP)) {
        mflags |= MAP_FIXED;
    }
    void *addr = mmap(target, map_len, prot, mflags, sfd, 0);
    shim_raw_close(sfd);
    if (addr == MAP_FAILED) {
        int saved = errno ? errno : ENOMEM;
        flock(g_reg_fd, LOCK_UN);
        pthread_mutex_unlock(&g_local_mtx);
        errno = saved;
        return (void *)-1;
    }

    int32_t cur_pid = (int32_t)getpid();
    slot->nattch++;
    slot_record_attach(slot, cur_pid);
    slot->lpid = cur_pid;
    slot->atime_sec = (int64_t)time(NULL);

    g_maps[local_idx].in_use     = 1;
    g_maps[local_idx].addr       = addr;
    g_maps[local_idx].map_len    = map_len;
    g_maps[local_idx].shmid      = shmid;
    g_maps[local_idx].inherited  = 0; /* counted in this process's nattch */

    flock(g_reg_fd, LOCK_UN);
    pthread_mutex_unlock(&g_local_mtx);
    return addr;
}

int shmdt(const void *shmaddr) {
    if (!shmaddr) {
        errno = EINVAL;
        return -1;
    }
    pthread_mutex_lock(&g_local_mtx);
    int found = -1;
    for (int i = 0; i < MAX_LOCAL_MAPS; i++) {
        if (g_maps[i].in_use && g_maps[i].addr == shmaddr) {
            found = i;
            break;
        }
    }
    if (found < 0) {
        pthread_mutex_unlock(&g_local_mtx);
        errno = EINVAL;
        return -1;
    }

    void  *addr      = g_maps[found].addr;
    size_t map_len   = g_maps[found].map_len;
    int    shmid     = g_maps[found].shmid;
    int    inherited = g_maps[found].inherited;
    memset(&g_maps[found], 0, sizeof(g_maps[found]));

    munmap(addr, map_len);

    if (inherited) {
        /* N7: this mapping came with fork() — the shared registry's nattch
         * was never incremented on this process's behalf, so do not
         * decrement it here. The local record is cleared above, so the
         * child's address space is fully released. */
        pthread_mutex_unlock(&g_local_mtx);
        return 0;
    }

    ShmRegistry *reg = open_registry();
    if (reg) {
        flock(g_reg_fd, LOCK_EX);
        ShmSlot *slot = find_by_id(reg, shmid);
        if (slot) {
            int32_t cur_pid = (int32_t)getpid();
            if (slot->nattch > 0) slot->nattch--;
            slot_record_detach(slot, cur_pid);
            slot_prune_dead_attaches(slot);
            slot->lpid = cur_pid;
            slot->dtime_sec = (int64_t)time(NULL);
            if (slot->marked_rmid && slot->nattch <= 0) {
                char path[128];
                seg_path(shmid, path, sizeof(path));
                unlink(path);
                memset(slot, 0, sizeof(*slot));
            }
        }
        flock(g_reg_fd, LOCK_UN);
    }

    pthread_mutex_unlock(&g_local_mtx);
    return 0;
}

int shmctl(int shmid, int cmd, struct shmid_ds *buf) {
    pthread_mutex_lock(&g_local_mtx);
    ShmRegistry *reg = open_registry();
    if (!reg) {
        pthread_mutex_unlock(&g_local_mtx);
        errno = EINVAL;
        return -1;
    }
    flock(g_reg_fd, LOCK_EX);

    /* R10-41: IPC_INFO and SHM_INFO are id-LESS info commands — the kernel fills
     * the caller's shminfo/shm_info regardless of shmid and returns the highest
     * index in use. The old code ran them through the id lookup (EINVAL for any
     * non-id value) or fell into default: rc=0 with the caller's buffer entirely
     * untouched. Handle them BEFORE the id lookup so ipcs-style diagnostics see
     * real limits instead of garbage zeros. */
    if (cmd == IPC_INFO || cmd == SHM_INFO) {
        if (!buf) {
            flock(g_reg_fd, LOCK_UN);
            pthread_mutex_unlock(&g_local_mtx);
            errno = EFAULT;
            return -1;
        }
        if (cmd == IPC_INFO) {
            struct shminfo *si = (struct shminfo *)buf;
            memset(si, 0, sizeof(*si));
            si->shmmax = (size_t)4ull * 1024ull * 1024ull * 1024ull * 1024ull; /* arena cap (guest sees 4TB) */
            si->shmmin = 1u;
            si->shmmni = (unsigned long)MAX_SEGS;
            si->shmseg = (unsigned long)MAX_SEGS;
            si->shmall = (unsigned long)MAX_SEGS * 16u;
        } else { /* SHM_INFO */
            struct shm_info *inf = (struct shm_info *)buf;
            memset(inf, 0, sizeof(*inf));
            int used = 0, max_idx = 0;
            for (int i = 0; i < MAX_SEGS; i++) {
                if (reg->slots[i].in_use) {
                    used++;
                    if (i + 1 > max_idx) max_idx = i + 1;
                }
            }
            inf->used_ids = used;
            inf->shm_tot = used;
            inf->shm_rss = used;
        }
        /* R14 (audit M-40): per shmctl(2), a successful IPC_INFO or SHM_INFO returns
         * "the index of the highest used entry" — ipcs iterates 0..return-value to
         * enumerate segments. The r13 version returned a constant MAX_SEGS for IPC_INFO
         * (ipcs then walked empty slots) and 0 for SHM_INFO (ipcs listed NOTHING),
         * defeating the fix's own stated purpose. Both now return the real high index. */
        int hi = 0;
        for (int i = 0; i < MAX_SEGS; i++) {
            if (reg->slots[i].in_use && (i + 1) > hi) hi = i + 1;
        }
        flock(g_reg_fd, LOCK_UN);
        pthread_mutex_unlock(&g_local_mtx);
        return hi;
    }

    ShmSlot *slot;
    if (cmd == SHM_STAT) {
        /* R14 (audit GX-12): the kernel's SHM_STAT takes an INDEX into the id table
         * (how ipcs enumerates: iterate 0..SHM_INFO's return), not an id value; the
         * shim's find_by_id never matched, so ipcs-style enumeration listed nothing.
         * IPC_STAT keeps id semantics (a real shmid). */
        if (shmid < 0 || shmid >= MAX_SEGS || !reg->slots[shmid].in_use) {
            flock(g_reg_fd, LOCK_UN);
            pthread_mutex_unlock(&g_local_mtx);
            errno = EINVAL;
            return -1;
        }
        slot = &reg->slots[shmid];
    } else {
        slot = find_by_id(reg, shmid);
        if (!slot) {
            flock(g_reg_fd, LOCK_UN);
            pthread_mutex_unlock(&g_local_mtx);
            errno = EINVAL;
            return -1;
        }
    }

    int rc = 0;
    switch (cmd) {
        case IPC_RMID: {
            slot->marked_rmid = 1u;
            slot->ctime_sec = (int64_t)time(NULL);
            slot_prune_dead_attaches(slot);
            if (slot->nattch <= 0) {
                char path[128];
                seg_path(shmid, path, sizeof(path));
                unlink(path);
                memset(slot, 0, sizeof(*slot));
            }
            break;
        }
        case IPC_STAT:
        case SHM_STAT: {
            if (!buf) {
                rc = -1;
                errno = EFAULT;
                break;
            }
            memset(buf, 0, sizeof(*buf));
            buf->shm_perm.uid  = (uid_t)geteuid();
            buf->shm_perm.gid  = (gid_t)getegid();
            buf->shm_perm.cuid = (uid_t)geteuid();
            buf->shm_perm.cgid = (gid_t)getegid();
            buf->shm_perm.mode = (unsigned short)(slot->mode | 0666u);
            buf->shm_segsz     = (size_t)slot->size;
            buf->shm_atime     = (time_t)slot->atime_sec;
            buf->shm_dtime     = (time_t)slot->dtime_sec;
            buf->shm_ctime     = (time_t)slot->ctime_sec;
            buf->shm_cpid      = (pid_t)slot->cpid;
            buf->shm_lpid      = (pid_t)slot->lpid;
            buf->shm_nattch    = (shmatt_t)(slot->nattch > 0 ? slot->nattch : 0);
            if (cmd == SHM_STAT) rc = slot->shmid;
            break;
        }
        case IPC_SET: {
            /* R14 (audit GX-12): kernel returns EFAULT for a NULL buffer — the shim
             * silently succeeded, hiding caller bugs. */
            if (!buf) {
                rc = -1;
                errno = EFAULT;
                break;
            }
            slot->mode = (uint32_t)(buf->shm_perm.mode & 0777) | 0666u;
            slot->ctime_sec = (int64_t)time(NULL);
            break;
        }
        case SHM_LOCK:
        case SHM_UNLOCK:
            rc = 0;
            break;
        default:
            /* R14 (audit GX-12): unknown commands (incl. SHM_STAT_ANY) returned 0 with
             * the caller's buffer untouched — reported success with garbage data. The
             * kernel returns EINVAL. */
            rc = -1;
            errno = EINVAL;
            break;
    }

    flock(g_reg_fd, LOCK_UN);
    pthread_mutex_unlock(&g_local_mtx);
    return rc;
}

/* ==================== PLATO'S CAVE UMA sysinfo() SPLIT & LAZY zRAM SELF-BALLOON ==================== */
#ifndef MADV_PAGEOUT
#define MADV_PAGEOUT 21
#endif

static int g_balloon_pipe[2] = { -1, -1 };
static pthread_once_t g_balloon_once = PTHREAD_ONCE_INIT;

static void entropic_balloon_self_vmas(void) {
    int fd = open("/proc/self/maps", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return;
    char buf[4096];
    char line[512];
    size_t lpos = 0;
    ssize_t n;
    while ((n = read(fd, buf, sizeof(buf))) > 0) {
        for (ssize_t i = 0; i < n; i++) {
            char ch = buf[i];
            if (ch == '\n' || lpos >= sizeof(line) - 1) {
                line[lpos] = '\0';
                lpos = 0;
                unsigned long start = 0, end = 0;
                char perms[8] = {0};
                if (sscanf(line, "%lx-%lx %4s", &start, &end, perms) == 3) {
                    int rw = (perms[0] == 'r' && perms[1] == 'w');
                    int is_anon = (strchr(line, '/') == NULL && strstr(line, "[vvar]") == NULL && strstr(line, "[vdso]") == NULL);
                    int is_shm = (strstr(line, "/dev/shm") != NULL || strstr(line, "memfd:") != NULL);
                    if (rw && (is_anon || is_shm) && end > start) {
                        size_t len = (size_t)(end - start);
                        if (len >= 65536u && len <= 256u * 1024u * 1024u) {
                            madvise((void *)(uintptr_t)start, len, MADV_PAGEOUT);
                        }
                    }
                }
            } else {
                line[lpos++] = ch;
            }
        }
    }
    shim_raw_close(fd);
}

static void *entropic_balloon_thread(void *arg) {
    (void)arg;
    char b;
    for (;;) {
        int rfd = g_balloon_pipe[0];
        if (rfd < 0) break;
        /* N1: BLOCKING read with EINTR retry — the worker parks until the
         * SIGURG handler writes a wake byte instead of exiting on the
         * first EAGAIN (the old non-blocking read killed the thread
         * instantly, making the zRAM self-balloon a silent no-op). */
        ssize_t n = read(rfd, &b, 1);
        if (n == 1) {
            entropic_balloon_self_vmas();
            continue;
        }
        if (n < 0 && errno == EINTR) continue;
        break; /* pipe closed or hard error: worker exits */
    }
    return NULL;
}

static struct sigaction g_sigurg_prev;
static volatile int g_sigurg_chain = 0; /* R14 (audit GX-5) */

static void entropic_sigrt_handler(int sig) {
    (void)sig;
    if (g_balloon_pipe[1] >= 0) {
        char b = 1;
        ssize_t w = write(g_balloon_pipe[1], &b, 1);
        (void)w;
    }
    if (g_sigurg_chain) {
        /* R14 (audit GX-5): forward to the disposition that was installed before the
         * shim (e.g. the Go runtime's preemption handler). */
        struct sigaction *sa = &g_sigurg_prev;
        if (sa->sa_flags & SA_SIGINFO) {
            sa->sa_sigaction(sig, NULL, NULL);
        } else if (sa->sa_handler != NULL && sa->sa_handler != SIG_DFL && sa->sa_handler != SIG_IGN) {
            sa->sa_handler(sig);
        }
    }
}

static void entropic_init_balloon_worker(void) {
    if (!getenv("ENTROPIC_DISPLAY_NUM")) return;
    /* N1: O_NONBLOCK lives ONLY on the WRITE end — the SIGURG handler must
     * never block (a full pipe drops its wake byte, which is fine: the
     * balloon pass is idempotent). The read end stays BLOCKING with EINTR
     * retry in entropic_balloon_thread() so the worker stays alive waiting
     * for the next SIGURG. Both ends keep FD_CLOEXEC. */
    if (pipe2(g_balloon_pipe, O_CLOEXEC) != 0) return;
    int wfl = fcntl(g_balloon_pipe[1], F_GETFL, 0);
    if (wfl >= 0) (void)fcntl(g_balloon_pipe[1], F_SETFL, wfl | O_NONBLOCK);
    pthread_t th;
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_attr_setstacksize(&attr, 65536u);
    if (pthread_create(&th, &attr, entropic_balloon_thread, NULL) == 0) {
        struct sigaction sa;
        memset(&sa, 0, sizeof(sa));
        sa.sa_handler = entropic_sigrt_handler;
        sa.sa_flags = SA_RESTART;
        /* R14 (audit GX-5): save the previous SIGURG disposition and forward to it
         * after posting the wake byte. Go >=1.14 uses SIGURG for async goroutine
         * preemption: overwriting the runtime's handler (sigaction with NULL old)
         * stalled GC in tight loops of any cgo-linked Go app in the guest. A saved
         * SA_SIGINFO handler is forwarded with (sig, info, ctx) reconstructed as a
         * plain call — Go's runtime handler reads only the signal number on Linux. */
        struct sigaction old_sa;
        memset(&old_sa, 0, sizeof(old_sa));
        sigaction(SIGURG, &sa, &old_sa);
        if ((old_sa.sa_handler != NULL && old_sa.sa_handler != SIG_DFL && old_sa.sa_handler != SIG_IGN) ||
            (old_sa.sa_flags & SA_SIGINFO)) {
            g_sigurg_prev = old_sa;
            g_sigurg_chain = 1;
        }
    } else {
        shim_raw_close(g_balloon_pipe[0]);
        shim_raw_close(g_balloon_pipe[1]);
        g_balloon_pipe[0] = -1;
        g_balloon_pipe[1] = -1;
    }
    pthread_attr_destroy(&attr);
}

static void shim_ensure_balloon_worker(void) {
    pthread_once(&g_fork_once, register_atfork);
    pthread_once(&g_balloon_once, entropic_init_balloon_worker);
}

__attribute__((constructor))
static void entropic_shim_ctor(void) {
    /* Only register fork hook + resolve symbols; never spawn threads in short-lived shell utilities */
    pthread_once(&g_fork_once, register_atfork);
}

int sysinfo(struct sysinfo *info) {
    pthread_once(&g_syms_once, resolve_shim_syms);
    if (!g_real_sysinfo || !info) {
        errno = ENOSYS;
        return -1;
    }
    int rc = g_real_sysinfo(info);
    if (rc == 0) {
        const char *split = getenv("ENTROPIC_SPLIT_RAM_MB");
        if (split && split[0]) {
            unsigned long mb = strtoul(split, NULL, 10);
            if (mb >= 512 && mb <= 65536) {
                unsigned long unit = info->mem_unit ? info->mem_unit : 1ul;
                unsigned long target_units = (mb * 1024ul * 1024ul) / unit;
                if (target_units > 0 && target_units < info->totalram) {
                    info->totalram = target_units;
                    if (info->freeram > target_units) info->freeram = target_units / 2ul;
                }
            }
        }
    }
    return rc;
}

/* ==================== RAW KGSL / DMA-HEAP ioctl() VRAM TRACKING (DEDUPED, PER-PID) ==================== */
#define EVR_LEDGER_PATH  "/tmp/entropic/vram_ledger.shm"
#define EVR_LEDGER_MAGIC 0x45565231u
#define EVR_MAX_PIDS     64

typedef struct {
    _Atomic int32_t  pid;
    uint32_t         pad;
    _Atomic uint64_t vk_bytes;
    _Atomic uint64_t raw_bytes;
} ShimPidVramSlot;

typedef struct {
    uint32_t         magic;
    uint32_t         pressure_level;
    uint64_t         hard_cap_bytes;
    _Atomic uint64_t vk_live_bytes;
    _Atomic uint64_t raw_gpu_bytes;
    _Atomic uint64_t host_shadow_bytes;
    _Atomic uint64_t host_dynamic_budget;
    uint64_t         reserved;
    uint64_t         header_pad;
    ShimPidVramSlot  pids[EVR_MAX_PIDS];
} ShimVramLedger;

/* Exported global TLS hooks called by RTLD_LOCAL libVkLayer_entropic_vram.so to prevent KGSL double-counting */
static __thread int g_shim_in_vk_alloc = 0;

__attribute__((visibility("default")))
void entropic_shm_vk_alloc_enter(void) {
    g_shim_in_vk_alloc++;
}

__attribute__((visibility("default")))
void entropic_shm_vk_alloc_exit(void) {
    if (g_shim_in_vk_alloc > 0) g_shim_in_vk_alloc--;
}

/* Qualcomm KGSL & Linux DMA-Heap ABI layouts (64-bit aarch64) */
struct ent_kgsl_gpumem_alloc_id {
    unsigned int id;
    unsigned int flags;
    size_t       size;
    size_t       mmapsize;
    unsigned long gpuaddr;
    unsigned long __pad[2];
};
struct ent_kgsl_gpuobj_alloc {
    uint64_t size;
    uint64_t flags;
    uint64_t va_len;
    uint64_t mmapsize;
    unsigned int id;
    unsigned int metadata_len;
    uint64_t metadata;
};
struct ent_kgsl_gpumem_free_id {
    unsigned int id;
    unsigned int __pad;
};
struct ent_kgsl_gpuobj_free {
    uint64_t flags;
    uint64_t priv;
    unsigned int id;
    unsigned int type;
    unsigned int len;
    unsigned int __pad;
};
struct ent_dma_heap_alloc {
    uint64_t len;
    uint32_t fd;
    uint32_t fd_flags;
    uint64_t heap_flags;
};

#define ENT_KGSL_IOC_TYPE 0x09
#define ENT_IOCTL_KGSL_GPUMEM_ALLOC_ID _IOWR(ENT_KGSL_IOC_TYPE, 0x34, struct ent_kgsl_gpumem_alloc_id)
#define ENT_IOCTL_KGSL_GPUMEM_FREE_ID  _IOWR(ENT_KGSL_IOC_TYPE, 0x35, struct ent_kgsl_gpumem_free_id)
#define ENT_IOCTL_KGSL_GPUOBJ_ALLOC    _IOWR(ENT_KGSL_IOC_TYPE, 0x45, struct ent_kgsl_gpuobj_alloc)
#define ENT_IOCTL_KGSL_GPUOBJ_FREE     _IOW(ENT_KGSL_IOC_TYPE, 0x46, struct ent_kgsl_gpuobj_free)
#define ENT_DMA_HEAP_IOCTL_ALLOC       _IOWR('H', 0x0, struct ent_dma_heap_alloc)

#define MAX_RAW_GPU_TRACK 4096
typedef struct {
    unsigned int id;
    uint64_t     size;
} RawGpuRec;

typedef struct {
    int      fd;
    uint64_t size;
} DmaHeapFdRec;

static pthread_mutex_t g_gpu_mtx = PTHREAD_MUTEX_INITIALIZER;
static RawGpuRec       g_gpu_recs[MAX_RAW_GPU_TRACK];
static DmaHeapFdRec    g_dmabuf_fds[MAX_RAW_GPU_TRACK];
static _Atomic int     g_dmabuf_active = 0;
static ShimVramLedger *g_evr_ledger = NULL;

static void shim_reset_child_gpu_and_balloon(void) {
    /* Child after fork() must NOT inherit parent GPU allocations or parent balloon pipe FDs */
    pthread_mutex_init(&g_gpu_mtx, NULL);
    memset(g_gpu_recs, 0, sizeof(g_gpu_recs));
    memset(g_dmabuf_fds, 0, sizeof(g_dmabuf_fds));
    atomic_store_explicit(&g_dmabuf_active, 0, memory_order_relaxed);
    g_shim_in_vk_alloc = 0;
    if (g_balloon_pipe[0] >= 0) { shim_raw_close(g_balloon_pipe[0]); g_balloon_pipe[0] = -1; }
    if (g_balloon_pipe[1] >= 0) { shim_raw_close(g_balloon_pipe[1]); g_balloon_pipe[1] = -1; }
    pthread_once_t fresh = PTHREAD_ONCE_INIT;
    g_balloon_once = fresh;
}

static ShimVramLedger *shim_get_vram_ledger(void) {
    if (g_evr_ledger) return g_evr_ledger;
    int fd = open(EVR_LEDGER_PATH, O_RDWR | O_CLOEXEC);
    if (fd < 0) return NULL;
    struct stat st;
    if (fstat(fd, &st) != 0 || (size_t)st.st_size < sizeof(ShimVramLedger)) {
        if (ftruncate(fd, (off_t)sizeof(ShimVramLedger)) != 0) {
            shim_raw_close(fd);
            return NULL;
        }
    }
    void *m = mmap(NULL, sizeof(ShimVramLedger), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    shim_raw_close(fd);
    if (m == MAP_FAILED) return NULL;
    ShimVramLedger *l = (ShimVramLedger *)m;
    if (l->magic != EVR_LEDGER_MAGIC) {
        munmap(m, sizeof(ShimVramLedger));
        return NULL;
    }
    g_evr_ledger = l;
    return l;
}

static int shim_find_or_claim_pid_slot(ShimVramLedger *l) {
    if (!l) return -1;
    int32_t me = (int32_t)getpid();
    for (int i = 0; i < EVR_MAX_PIDS; i++) {
        if (atomic_load_explicit(&l->pids[i].pid, memory_order_relaxed) == me) {
            /* R14 (audit GX-6): a pid recycled into THIS process inherits the dead
             * owner's vk_bytes/raw_bytes, and the reaper only cleans slots whose pid
             * scans dead — a live claimant makes the stale bytes permanent and
             * over-counts the guest into premature strict-mode OOM. Zero them on
             * claim (only the very first allocation call of this process reaches
             * here, so no live accounting is lost). */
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
        if (owner > 1 && !pid_alive(owner)) {
            if (atomic_compare_exchange_strong_explicit(&l->pids[i].pid, &owner, me, memory_order_acq_rel, memory_order_relaxed)) {
                atomic_store_explicit(&l->pids[i].vk_bytes, 0ull, memory_order_relaxed);
                atomic_store_explicit(&l->pids[i].raw_bytes, 0ull, memory_order_relaxed);
                return i;
            }
        }
    }
    return -1;
}

static uint64_t shim_live_vram_usage(ShimVramLedger *l) {
    if (!l) return 0ull;
    uint64_t total_vk = 0ull, total_raw = 0ull;
    for (int i = 0; i < EVR_MAX_PIDS; i++) {
        int32_t owner = atomic_load_explicit(&l->pids[i].pid, memory_order_relaxed);
        if (owner <= 0) continue;
        if (!pid_alive(owner)) {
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

static void shim_add_raw_gpu(uint64_t sz) {
    if (sz == 0) return;
    ShimVramLedger *l = shim_get_vram_ledger();
    int slot = shim_find_or_claim_pid_slot(l);
    if (slot >= 0) {
        atomic_fetch_add_explicit(&l->pids[slot].raw_bytes, sz, memory_order_relaxed);
    }
}

static void shim_sub_raw_gpu(uint64_t sz) {
    if (sz == 0) return;
    ShimVramLedger *l = shim_get_vram_ledger();
    int slot = shim_find_or_claim_pid_slot(l);
    if (slot < 0) return;
    uint64_t cur = atomic_load_explicit(&l->pids[slot].raw_bytes, memory_order_relaxed);
    while (cur > 0) {
        uint64_t nxt = (sz >= cur) ? 0ull : (cur - sz);
        if (atomic_compare_exchange_weak_explicit(&l->pids[slot].raw_bytes, &cur, nxt, memory_order_relaxed, memory_order_relaxed)) {
            break;
        }
    }
}

static int shim_is_inside_vk_alloc(void) {
    return g_shim_in_vk_alloc > 0;
}

static void shim_gpu_record_alloc(unsigned int id, uint64_t sz) {
    if (sz == 0 || id == 0) return;
    shim_ensure_balloon_worker();
    ShimVramLedger *l = shim_get_vram_ledger();
    if (!l) return;
    int stored = 0;
    pthread_mutex_lock(&g_gpu_mtx);
    for (int i = 0; i < MAX_RAW_GPU_TRACK; i++) {
        if (g_gpu_recs[i].id == 0) {
            g_gpu_recs[i].id = id;
            g_gpu_recs[i].size = sz;
            stored = 1;
            break;
        }
    }
    pthread_mutex_unlock(&g_gpu_mtx);
    if (stored) {
        shim_add_raw_gpu(sz);
    }
}

static void shim_gpu_record_free(unsigned int id) {
    if (id == 0) return;
    uint64_t sz = 0;
    pthread_mutex_lock(&g_gpu_mtx);
    for (int i = 0; i < MAX_RAW_GPU_TRACK; i++) {
        if (g_gpu_recs[i].id == id) {
            sz = g_gpu_recs[i].size;
            g_gpu_recs[i].id = 0;
            g_gpu_recs[i].size = 0;
            break;
        }
    }
    pthread_mutex_unlock(&g_gpu_mtx);
    shim_sub_raw_gpu(sz);
}

static void shim_dmabuf_record_alloc(int fd, uint64_t sz) {
    if (fd < 0 || sz == 0) return;
    shim_ensure_balloon_worker();
    ShimVramLedger *l = shim_get_vram_ledger();
    if (!l) return;
    int stored = 0;
    pthread_mutex_lock(&g_gpu_mtx);
    for (int i = 0; i < MAX_RAW_GPU_TRACK; i++) {
        if (g_dmabuf_fds[i].size == 0) {
            g_dmabuf_fds[i].fd = fd;
            g_dmabuf_fds[i].size = sz;
            stored = 1;
            break;
        }
    }
    pthread_mutex_unlock(&g_gpu_mtx);
    if (stored) {
        atomic_fetch_add_explicit(&g_dmabuf_active, 1, memory_order_relaxed);
        shim_add_raw_gpu(sz);
    }
}

static void shim_dmabuf_record_close(int fd) {
    if (fd < 0) return;
    uint64_t sz = 0;
    int removed = 0;
    /* B8: close() may legitimately be called from a signal handler (SIGALRM/SIGIO
     * timeout/flush idioms). If the interrupted thread holds g_gpu_mtx mid-ioctl, a
     * blocking lock here deadlocks the whole process — trylock instead and skip the
     * tracking on contention; the real close below still proceeds. There is no sweep:
     * a skipped entry is reaped only when the same fd number closes again or at
     * process exit — until then the ledger over-reports, which is the conservative
     * direction for the strict VRAM wall. */
    if (pthread_mutex_trylock(&g_gpu_mtx) != 0) return;
    for (int i = 0; i < MAX_RAW_GPU_TRACK; i++) {
        if (g_dmabuf_fds[i].size > 0 && g_dmabuf_fds[i].fd == fd) {
            sz += g_dmabuf_fds[i].size;
            g_dmabuf_fds[i].fd = -1;
            g_dmabuf_fds[i].size = 0;
            removed++;
        }
    }
    pthread_mutex_unlock(&g_gpu_mtx);
    if (removed > 0) {
        int cur = atomic_load_explicit(&g_dmabuf_active, memory_order_relaxed);
        while (cur > 0) {
            int nxt = (removed >= cur) ? 0 : (cur - removed);
            if (atomic_compare_exchange_weak_explicit(&g_dmabuf_active, &cur, nxt, memory_order_relaxed, memory_order_relaxed)) break;
        }
    }
    shim_sub_raw_gpu(sz);
}

__attribute__((destructor))
static void entropic_shim_dtor(void) {
    uint64_t leaked = 0;
    pthread_mutex_lock(&g_gpu_mtx);
    for (int i = 0; i < MAX_RAW_GPU_TRACK; i++) {
        if (g_gpu_recs[i].id != 0) {
            leaked += g_gpu_recs[i].size;
            g_gpu_recs[i].id = 0;
            g_gpu_recs[i].size = 0;
        }
        if (g_dmabuf_fds[i].size > 0) {
            leaked += g_dmabuf_fds[i].size;
            g_dmabuf_fds[i].fd = -1;
            g_dmabuf_fds[i].size = 0;
        }
    }
    pthread_mutex_unlock(&g_gpu_mtx);
    shim_sub_raw_gpu(leaked);
}

/* ==================== BI-DIRECTIONAL GLOVEBOX PRE-MAIN SELECTIVE QUARANTINE ==================== */

#define EGBX_PATH        "/tmp/entropic/cube_glovebox.shm"
#define EGBX_MAGIC       0x45474258u /* "EGBX" */
#define EGBX_MAX_ENTRIES 64
#define EGBX_BIT_SYSMEM        (1u << 0)
#define EGBX_BIT_NOUBWC        (1u << 1)
#define EGBX_BIT_UBWC_HINT     (1u << 2)
#define EGBX_BIT_NO_GLTHREAD   (1u << 3)
#define EGBX_BIT_SYNC_READBACK (1u << 4)

typedef struct {
    _Atomic uint32_t comm_hash;
    _Atomic uint32_t policy_mask;
    _Atomic uint32_t fault_mask;
    _Atomic uint32_t fault_count;
    char             comm_name[16];
} EgbxEntry;

typedef struct {
    uint32_t         magic;
    uint32_t         version;
    _Atomic uint32_t global_mask;
    _Atomic uint32_t active_quarantines;
    _Atomic uint64_t last_fault_ns;
    uint8_t          reserved[40];
    EgbxEntry        entries[EGBX_MAX_ENTRIES];
} EgbxShm;

static uint32_t egbx_fnv1a(const char *s) {
    uint32_t h = 2166136261u;
    if (!s) return 0u;
    for (size_t i = 0; s[i]; i++) {
        h ^= (uint32_t)(unsigned char)s[i];
        h *= 16777619u;
    }
    return h ? h : 1u;
}

static void egbx_append_csv_env(const char *var, const char *token) {
    const char *cur = getenv(var);
    if (!cur || !cur[0]) {
        setenv(var, token, 1);
        return;
    }
    if (strstr(cur, token) != NULL) return;
    char buf[256];
    snprintf(buf, sizeof(buf), "%s,%s", cur, token);
    setenv(var, buf, 1);
}

__attribute__((constructor))
static void entropic_glovebox_apply_early(void) {
    /* Runs before main() & vkCreateInstance: scopes silicon quirks per-executable without global amputation */
    const char *bypass = getenv("ENTROPIC_GLOVEBOX_BYPASS");
    if (bypass && bypass[0] == '1') return;

    int fd = open(EGBX_PATH, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return;
    struct stat st;
    if (fstat(fd, &st) != 0 || (size_t)st.st_size < sizeof(EgbxShm)) {
        shim_raw_close(fd);
        return;
    }
    void *m = mmap(NULL, sizeof(EgbxShm), PROT_READ, MAP_SHARED, fd, 0);
    shim_raw_close(fd);
    if (m == MAP_FAILED) return;

    const EgbxShm *gb = (const EgbxShm *)m;
    if (gb->magic != EGBX_MAGIC) {
        munmap(m, sizeof(EgbxShm));
        return;
    }

    char comm[32] = {0};
    int cfd = open("/proc/self/comm", O_RDONLY | O_CLOEXEC);
    if (cfd >= 0) {
        ssize_t n = read(cfd, comm, sizeof(comm) - 1);
        shim_raw_close(cfd);
        if (n > 0) {
            comm[n] = '\0';
            while (n > 0 && (comm[n - 1] == '\n' || comm[n - 1] == '\r')) comm[--n] = '\0';
        }
    }
    uint32_t my_hash = comm[0] ? egbx_fnv1a(comm) : 0u;
    uint32_t eff_mask = atomic_load_explicit(&gb->global_mask, memory_order_acquire);

    if (my_hash != 0u) {
        for (int i = 0; i < EGBX_MAX_ENTRIES; i++) {
            uint32_t eh = atomic_load_explicit(&gb->entries[i].comm_hash, memory_order_acquire);
            if (eh == my_hash) {
                eff_mask |= atomic_load_explicit(&gb->entries[i].policy_mask, memory_order_acquire);
                break;
            }
        }
    }
    munmap(m, sizeof(EgbxShm));

    if (eff_mask & EGBX_BIT_SYSMEM)        egbx_append_csv_env("TU_DEBUG", "sysmem");
    if (eff_mask & EGBX_BIT_NOUBWC)        egbx_append_csv_env("TU_DEBUG", "noubwc");
    if (eff_mask & EGBX_BIT_UBWC_HINT)     egbx_append_csv_env("FD_DEV_FEATURES", "enable_tp_ubwc_flag_hint=1");
    if (eff_mask & EGBX_BIT_NO_GLTHREAD)   setenv("mesa_glthread", "false", 1);
    if (eff_mask & EGBX_BIT_SYNC_READBACK) setenv("ENTROPIC_EGL_SYNC_READBACK", "1", 1);
}

int close(int fd) {
    pthread_once(&g_syms_once, resolve_shim_syms);
    if (fd >= 0 && atomic_load_explicit(&g_dmabuf_active, memory_order_relaxed) > 0 && g_evr_ledger != NULL) {
        shim_dmabuf_record_close(fd);
    }
    if (!g_real_close) {
        errno = ENOSYS;
        return -1;
    }
    return g_real_close(fd);
}

#ifdef __GLIBC__
int ioctl(int fd, unsigned long request, ...) {
#else
int ioctl(int fd, int request, ...) {
#endif
    pthread_once(&g_syms_once, resolve_shim_syms);
    va_list ap;
    va_start(ap, request);
    void *arg = va_arg(ap, void *);
    va_end(ap);
    if (!g_real_ioctl) {
        errno = ENOSYS;
        return -1;
    }

    unsigned long req = (unsigned long)request;
    int is_gpu_ioc = (arg != NULL) && (
        req == ENT_IOCTL_KGSL_GPUMEM_ALLOC_ID ||
        req == ENT_IOCTL_KGSL_GPUOBJ_ALLOC ||
        req == ENT_IOCTL_KGSL_GPUMEM_FREE_ID ||
        req == ENT_IOCTL_KGSL_GPUOBJ_FREE ||
        req == ENT_DMA_HEAP_IOCTL_ALLOC
    );
    if (!is_gpu_ioc) {
        return g_real_ioctl(fd, req, arg);
    }

    int dedup = shim_is_inside_vk_alloc();
    if (!dedup &&
        (req == ENT_IOCTL_KGSL_GPUMEM_ALLOC_ID || req == ENT_IOCTL_KGSL_GPUOBJ_ALLOC || req == ENT_DMA_HEAP_IOCTL_ALLOC)) {
        uint64_t want = 0;
        if (req == ENT_IOCTL_KGSL_GPUMEM_ALLOC_ID) want = ((struct ent_kgsl_gpumem_alloc_id *)arg)->size;
        else if (req == ENT_IOCTL_KGSL_GPUOBJ_ALLOC) want = ((struct ent_kgsl_gpuobj_alloc *)arg)->size;
        else if (req == ENT_DMA_HEAP_IOCTL_ALLOC) want = ((struct ent_dma_heap_alloc *)arg)->len;

        const char *enf = getenv("ENTROPIC_VRAM_ENFORCEMENT");
        if (want > 0 && enf && strcmp(enf, "strict") == 0) {
            ShimVramLedger *l = shim_get_vram_ledger();
            if (l && l->hard_cap_bytes > 0) {
                uint64_t used = shim_live_vram_usage(l);
                if (used + want > l->hard_cap_bytes) {
                    errno = ENOMEM;
                    return -1;
                }
            }
        }
    }

    int rc = g_real_ioctl(fd, req, arg);
    if (rc == 0 && !dedup) {
        if (req == ENT_IOCTL_KGSL_GPUMEM_ALLOC_ID) {
            struct ent_kgsl_gpumem_alloc_id *a = (struct ent_kgsl_gpumem_alloc_id *)arg;
            shim_gpu_record_alloc(a->id, (uint64_t)a->size);
        } else if (req == ENT_IOCTL_KGSL_GPUOBJ_ALLOC) {
            struct ent_kgsl_gpuobj_alloc *a = (struct ent_kgsl_gpuobj_alloc *)arg;
            shim_gpu_record_alloc(a->id, a->size);
        } else if (req == ENT_IOCTL_KGSL_GPUMEM_FREE_ID) {
            struct ent_kgsl_gpumem_free_id *f = (struct ent_kgsl_gpumem_free_id *)arg;
            shim_gpu_record_free(f->id);
        } else if (req == ENT_IOCTL_KGSL_GPUOBJ_FREE) {
            struct ent_kgsl_gpuobj_free *f = (struct ent_kgsl_gpuobj_free *)arg;
            shim_gpu_record_free(f->id);
        } else if (req == ENT_DMA_HEAP_IOCTL_ALLOC) {
            struct ent_dma_heap_alloc *d = (struct ent_dma_heap_alloc *)arg;
            shim_dmabuf_record_alloc((int)d->fd, d->len);
        }
    }
    return rc;
}
