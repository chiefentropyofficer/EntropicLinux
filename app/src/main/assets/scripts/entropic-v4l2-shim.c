#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/videodev2.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>
#include <sys/resource.h>

#define CAM_RING_PATH  "/tmp/entropic/cam.ring"
#define CAM_SOCK_PATH  "/tmp/entropic/cam.sock"
#define CAM_RING_MAGIC 0x4543414Du
#define CAM_DATA_OFF   4096u
#define MAX_VFDS       1024
#define MAX_BUFS       4
#define CMD_START      1u
#define CMD_STOP       2u

typedef struct __attribute__((packed)) {
    uint32_t magic;
    uint32_t version;
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t format;
    uint32_t slot_count;
    uint32_t slot_bytes;
    uint32_t active_slot;
    uint32_t lens;
    uint64_t frame_seq;
    uint64_t timestamp_ns;
    uint32_t status;
    uint32_t reserved;
} CamRingHeader;

typedef struct __attribute__((packed)) {
    uint32_t cmd;
    uint32_t width;
    uint32_t height;
    uint32_t reserved;
} CamCtrlMsg;

typedef struct {
    int in_use;
    int nonblock;
    int streaming;
    int ctrl_fd;
    int ring_fd;
    uint8_t *ring_map;
    size_t ring_size;
    uint32_t width;
    uint32_t height;
    uint32_t frame_bytes;
    uint32_t slot_stride;
    uint32_t buf_count;
    void *buf_ptrs[MAX_BUFS];
    size_t buf_lens[MAX_BUFS];
    int queue[MAX_BUFS];
    int q_head;
    int q_tail;
    int q_len;
    uint64_t last_seq;
    uint64_t last_rearm_ms; /* R7-28: cooldown for the mid-stream CMD_START re-arm */
    /* R14 (audit F-13): session generation. close() memsets the slot and a later
     * open() of the same fd number re-inits it — in_use alone cannot tell a
     * "still my session" re-check from a "closed and reopened as someone else"
     * one. Every generation is unique, so a stale ioctl fails closed. */
    uint32_t session_gen;
} VirtualVideoFd;

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static _Atomic int g_vfd_active = 0;
static uint32_t g_session_gen = 0; /* only mutated under g_lock */
/* R10-34: apps that raise RLIMIT_NOFILE past 1024 (Chromium, Electron) could get a
 * camera fd numbered >= MAX_VFDS — init_vfd silently refused to register it and every
 * ioctl then passed through to the raw bind-mounted file (ENOTTY): the camera was
 * "unsupported" with no diagnostic anywhere. The table is now sized once at library
 * load from the process's fd limit (clamped; calloc'd pages are lazily mapped, so the
 * physical cost is only the touched slots). Pointer and cap are immutable after the
 * constructor, so the lock-free is_vfd() hot path stays race-free. */
static VirtualVideoFd *g_vfds = NULL;
static int g_vfds_cap = 0;
static VirtualVideoFd g_vfds_static[MAX_VFDS]; /* fallback if calloc fails */

__attribute__((constructor))
static void vfd_table_init(void) {
    struct rlimit rl;
    long cap = MAX_VFDS;
    /* R14 (audit F-14): size from the HARD limit, not the soft one. Apps raise the
     * soft limit early in main() — after this constructor already ran — so an
     * rlim_cur snapshot froze the cap at 1024 and every fd >= 1024 (the
     * Chromium/Electron class this very comment promises to cover) silently fell
     * back to the raw file again. The kernel never hands out an fd >= the hard
     * limit, so rlim_max bounds every fd number this process can ever obtain. */
    if (getrlimit(RLIMIT_NOFILE, &rl) == 0 && rl.rlim_max > (rlim_t)MAX_VFDS) {
        cap = (rl.rlim_max == RLIM_INFINITY || rl.rlim_max > (rlim_t)65536)
                  ? 65536 : (long)rl.rlim_max;
    }
    VirtualVideoFd *t = calloc((size_t)cap, sizeof(VirtualVideoFd));
    if (t != NULL) {
        g_vfds = t;
        g_vfds_cap = (int)cap;
    } else {
        g_vfds = g_vfds_static;
        g_vfds_cap = MAX_VFDS;
    }
}

static int (*real_open)(const char *, int, ...) = NULL;
#ifdef __GLIBC__
static int (*real_open64)(const char *, int, ...) = NULL;
static int (*real_openat64)(int, const char *, int, ...) = NULL;
static void *(*real_mmap64)(void *, size_t, int, int, int, off64_t) = NULL;
#endif
static int (*real_openat)(int, const char *, int, ...) = NULL;
static int (*real_close)(int) = NULL;
static int (*real_ioctl)(int, unsigned long, ...) = NULL;
static void *(*real_mmap)(void *, size_t, int, int, int, off_t) = NULL;
static int (*real_munmap)(void *, size_t) = NULL;
static ssize_t (*real_read)(int, void *, size_t) = NULL;
static int (*real_poll)(struct pollfd *, nfds_t, int) = NULL;
static int (*real_stat)(const char *, struct stat *) = NULL;
static int (*real_lstat)(const char *, struct stat *) = NULL;
static int (*real_fstat)(int, struct stat *) = NULL;
static int (*real_fstatat)(int, const char *, struct stat *, int) = NULL;
static int (*real_dup)(int) = NULL;
static int (*real_dup2)(int, int) = NULL;
static int (*real_fcntl)(int, int, ...) = NULL; /* R14 (audit M-33): F_DUPFD* interpose */

static pthread_once_t g_syms_once = PTHREAD_ONCE_INIT;

/* ==== N2: camera-readiness watcher ======================================
 * poll() must multiplex the caller's non-camera fds with virtual camera
 * readiness in ONE real_poll() call (the old loop never consulted real_poll
 * for the other fds, so X11/Wayland/ALSA starved while the camera was idle,
 * and timeout == -1 was silently capped at 2000 ms). There is no kernel
 * object that signals "a new frame landed in cam.ring", so a small detached
 * watcher thread re-checks the ring header and raises a CLOEXEC eventfd when
 * frame_seq advances. poll() adds that eventfd to the real_poll() set and
 * merges the camera fds' readiness from per-fd ring state afterwards.
 * State below is process-wide; fork() resets it (threads do not survive
 * fork, and an inherited eventfd would never be signalled in the child). */
static int g_cam_efd = -1;
static int g_cam_ring_fd = -1;
static uint8_t *g_cam_ring_map = NULL;
static size_t g_cam_ring_size = 0;
static pthread_once_t g_cam_watch_once = PTHREAD_ONCE_INIT;

static void v4l2_on_child_fork(void) {
    pthread_mutex_init(&g_lock, NULL);
    /* B10: release inherited per-vfd ring mappings and descriptors before clearing the
     * table — a surviving child (e.g. Chromium sandbox) held every cam.ring mapping
     * until exit when the memset silently dropped the pointers. */
    for (int i = 0; i < g_vfds_cap; i++) {
        VirtualVideoFd *v = &g_vfds[i];
        if (!v->in_use) continue;
        if (v->ring_map != NULL && v->ring_map != MAP_FAILED) real_munmap(v->ring_map, v->ring_size);
        if (v->ring_fd >= 0) real_close(v->ring_fd);
        if (v->ctrl_fd >= 0) real_close(v->ctrl_fd);
    }
    memset(g_vfds, 0, sizeof(VirtualVideoFd) * (size_t)g_vfds_cap);
    atomic_store_explicit(&g_vfd_active, 0, memory_order_relaxed);
    /* N2: the watcher thread did not survive fork; drop its eventfd and
     * ring mapping and force lazy re-init on the child's first poll(). */
    if (g_cam_efd >= 0) real_close(g_cam_efd);
    g_cam_efd = -1;
    if (g_cam_ring_map != NULL && g_cam_ring_map != MAP_FAILED) {
        real_munmap(g_cam_ring_map, g_cam_ring_size);
    }
    g_cam_ring_map = NULL;
    g_cam_ring_size = 0;
    if (g_cam_ring_fd >= 0) real_close(g_cam_ring_fd);
    g_cam_ring_fd = -1;
    pthread_once_t fresh_once = PTHREAD_ONCE_INIT;
    g_cam_watch_once = fresh_once;
}

static void resolve_syms_once(void) {
    pthread_atfork(NULL, NULL, v4l2_on_child_fork);
    real_open     = dlsym(RTLD_NEXT, "open");
#ifdef __GLIBC__
    real_open64   = dlsym(RTLD_NEXT, "open64");
    real_openat64 = dlsym(RTLD_NEXT, "openat64");
    real_mmap64   = dlsym(RTLD_NEXT, "mmap64");
#endif
    real_openat   = dlsym(RTLD_NEXT, "openat");
    real_close    = dlsym(RTLD_NEXT, "close");
    real_ioctl    = dlsym(RTLD_NEXT, "ioctl");
    real_mmap     = dlsym(RTLD_NEXT, "mmap");
    real_munmap   = dlsym(RTLD_NEXT, "munmap");
    real_read     = dlsym(RTLD_NEXT, "read");
    real_poll     = dlsym(RTLD_NEXT, "poll");
    real_stat     = dlsym(RTLD_NEXT, "stat");
    real_lstat    = dlsym(RTLD_NEXT, "lstat");
    real_fstat    = dlsym(RTLD_NEXT, "fstat");
    real_fstatat  = dlsym(RTLD_NEXT, "fstatat");
    real_dup      = dlsym(RTLD_NEXT, "dup");
    real_dup2     = dlsym(RTLD_NEXT, "dup2");
    real_fcntl    = dlsym(RTLD_NEXT, "fcntl");
}

static void resolve_syms(void) {
    pthread_once(&g_syms_once, resolve_syms_once);
}

static inline int is_video0_path(const char *p) {
    if (!p || p[0] != '/' || p[1] != 'd') return 0;
    return strcmp(p, "/dev/video0") == 0;
}

static inline int is_vfd(int fd) {
    if (atomic_load_explicit(&g_vfd_active, memory_order_relaxed) <= 0) return 0;
    return fd >= 0 && fd < g_vfds_cap && g_vfds[fd].in_use;
}

static uint32_t align4k(uint32_t n) { return (n + 4095u) & ~4095u; }

static int connect_ctrl_sock(void) {
    /* R10-38: connect() on a BLOCKING socket ran under g_lock — a wedged
     * CameraBridgeServer with a full accept backlog froze every camera op AND
     * the whole poll loop forever. Non-blocking connect with a bounded poll
     * (the caller holds g_lock; it must never block unbounded), restored to
     * blocking mode on success so send() semantics stay as before. */
    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (s < 0) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, CAM_SOCK_PATH, sizeof(addr.sun_path) - 1);
    if (connect(s, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        if (errno != EINPROGRESS) {
            real_close(s);
            return -1;
        }
        struct pollfd pfd = { s, POLLOUT, 0 };
        if (poll(&pfd, 1, 100) <= 0) {
            real_close(s);
            return -1;
        }
        int soerr = 0;
        socklen_t sol = sizeof(soerr);
        if (getsockopt(s, SOL_SOCKET, SO_ERROR, &soerr, &sol) != 0 || soerr != 0) {
            real_close(s);
            return -1;
        }
    }
    int fl = fcntl(s, F_GETFL, 0);
    if (fl >= 0) fcntl(s, F_SETFL, fl & ~O_NONBLOCK);
    return s;
}

/* R7-28: re-arm cooldown clock, defined below read(); forward-declared here. */
static uint64_t poll_now_ms(void);

static void send_ctrl(VirtualVideoFd *v, uint32_t cmd) {
    if (v->ctrl_fd < 0) v->ctrl_fd = connect_ctrl_sock();
    if (v->ctrl_fd < 0) return;
    CamCtrlMsg m = { cmd, v->width, v->height, 0u };
    if (send(v->ctrl_fd, &m, sizeof(m), MSG_NOSIGNAL) != (ssize_t)sizeof(m)) {
        real_close(v->ctrl_fd);
        v->ctrl_fd = connect_ctrl_sock();
        if (v->ctrl_fd >= 0) {
            ssize_t r = send(v->ctrl_fd, &m, sizeof(m), MSG_NOSIGNAL);
            (void)r;
        }
    }
}

static void remap_ring_if_needed(VirtualVideoFd *v) {
    struct stat st;
    if (real_stat(CAM_RING_PATH, &st) != 0 || (size_t)st.st_size < CAM_DATA_OFF + 4096u) return;
    if (v->ring_map && v->ring_size == (size_t)st.st_size) return;
    if (v->ring_map) { real_munmap(v->ring_map, v->ring_size); v->ring_map = NULL; v->ring_size = 0; }
    if (v->ring_fd >= 0) { real_close(v->ring_fd); v->ring_fd = -1; }
    int rfd = real_open(CAM_RING_PATH, O_RDONLY | O_CLOEXEC, 0);
    if (rfd < 0) return;
    void *m = real_mmap(NULL, (size_t)st.st_size, PROT_READ, MAP_SHARED, rfd, 0);
    if (m == MAP_FAILED) { real_close(rfd); return; }
    v->ring_fd = rfd;
    v->ring_map = (uint8_t *)m;
    v->ring_size = (size_t)st.st_size;
}

static void init_vfd(int fd, int flags) {
    if (fd < 0 || fd >= g_vfds_cap) return;
    VirtualVideoFd *v = &g_vfds[fd];
    int was_in_use = v->in_use;
    memset(v, 0, sizeof(*v));
    v->in_use = 1;
    v->session_gen = ++g_session_gen; /* R14 (audit F-13): unique per init */
    if (!was_in_use) {
        atomic_fetch_add_explicit(&g_vfd_active, 1, memory_order_relaxed);
    }
    v->nonblock = (flags & O_NONBLOCK) ? 1 : 0;
    v->ctrl_fd = -1;
    v->ring_fd = -1;
    v->width = 640u;
    v->height = 480u;
    v->frame_bytes = 640u * 480u * 2u;
    v->slot_stride = align4k(v->frame_bytes);
    remap_ring_if_needed(v);
    if (v->ring_map) {
        CamRingHeader *h = (CamRingHeader *)v->ring_map;
        if (h->magic == CAM_RING_MAGIC && h->width >= 320u && h->height >= 240u) {
            v->width = h->width;
            v->height = h->height;
            v->frame_bytes = h->width * h->height * 2u;
            v->slot_stride = align4k(v->frame_bytes);
        }
    }
}

static void spoof_stat(struct stat *st) {
    if (!st) return;
    st->st_mode = (st->st_mode & ~S_IFMT) | S_IFCHR | 0666;
    st->st_rdev = makedev(81, 0);
}

int open(const char *pathname, int flags, ...) {
    resolve_syms();
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap; va_start(ap, flags); mode = va_arg(ap, mode_t); va_end(ap);
    }
    int fd = real_open(pathname, flags, mode);
    if (fd >= 0 && is_video0_path(pathname)) {
        pthread_mutex_lock(&g_lock);
        init_vfd(fd, flags);
        pthread_mutex_unlock(&g_lock);
    }
    return fd;
}

#ifdef __GLIBC__
int open64(const char *pathname, int flags, ...) {
    resolve_syms();
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap; va_start(ap, flags); mode = va_arg(ap, mode_t); va_end(ap);
    }
    int (*fn)(const char *, int, ...) = real_open64 ? real_open64 : real_open;
    int fd = fn(pathname, flags, mode);
    if (fd >= 0 && is_video0_path(pathname)) {
        pthread_mutex_lock(&g_lock);
        init_vfd(fd, flags);
        pthread_mutex_unlock(&g_lock);
    }
    return fd;
}
#endif

int openat(int dirfd, const char *pathname, int flags, ...) {
    resolve_syms();
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap; va_start(ap, flags); mode = va_arg(ap, mode_t); va_end(ap);
    }
    int fd = real_openat(dirfd, pathname, flags, mode);
    if (fd >= 0 && is_video0_path(pathname)) {
        pthread_mutex_lock(&g_lock);
        init_vfd(fd, flags);
        pthread_mutex_unlock(&g_lock);
    }
    return fd;
}

#ifdef __GLIBC__
int openat64(int dirfd, const char *pathname, int flags, ...) {
    resolve_syms();
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap; va_start(ap, flags); mode = va_arg(ap, mode_t); va_end(ap);
    }
    int (*fn)(int, const char *, int, ...) = real_openat64 ? real_openat64 : real_openat;
    int fd = fn(dirfd, pathname, flags, mode);
    if (fd >= 0 && is_video0_path(pathname)) {
        pthread_mutex_lock(&g_lock);
        init_vfd(fd, flags);
        pthread_mutex_unlock(&g_lock);
    }
    return fd;
}
#endif

int stat(const char *p, struct stat *st) {
    resolve_syms();
    int r = real_stat(p, st);
    if (r == 0 && is_video0_path(p)) spoof_stat(st);
    return r;
}

int lstat(const char *p, struct stat *st) {
    resolve_syms();
    int r = real_lstat(p, st);
    if (r == 0 && is_video0_path(p)) spoof_stat(st);
    return r;
}

int fstat(int fd, struct stat *st) {
    resolve_syms();
    int r = real_fstat(fd, st);
    if (r == 0 && is_vfd(fd)) spoof_stat(st);
    return r;
}

int fstatat(int dirfd, const char *p, struct stat *st, int flags) {
    resolve_syms();
    int r = real_fstatat(dirfd, p, st, flags);
    if (r == 0 && is_video0_path(p)) spoof_stat(st);
    return r;
}

int close(int fd) {
    resolve_syms();
    if (is_vfd(fd)) {
        pthread_mutex_lock(&g_lock);
        VirtualVideoFd *v = &g_vfds[fd];
        if (v->in_use) {
            if (v->streaming) send_ctrl(v, CMD_STOP);
            if (v->ctrl_fd >= 0) real_close(v->ctrl_fd);
            if (v->ring_map) real_munmap(v->ring_map, v->ring_size);
            if (v->ring_fd >= 0) real_close(v->ring_fd);
            memset(v, 0, sizeof(*v));
            int cur = atomic_load_explicit(&g_vfd_active, memory_order_relaxed);
            while (cur > 0) {
                if (atomic_compare_exchange_weak_explicit(&g_vfd_active, &cur, cur - 1, memory_order_relaxed, memory_order_relaxed)) break;
            }
        }
        pthread_mutex_unlock(&g_lock);
    }
    return real_close(fd);
}

int dup(int oldfd) {
    resolve_syms();
    int nfd = real_dup(oldfd);
    if (nfd >= 0 && is_vfd(oldfd)) {
        pthread_mutex_lock(&g_lock);
        init_vfd(nfd, g_vfds[oldfd].nonblock ? O_NONBLOCK : 0);
        pthread_mutex_unlock(&g_lock);
    }
    return nfd;
}

int dup2(int oldfd, int newfd) {
    resolve_syms();
    if (oldfd == newfd) return real_dup2(oldfd, newfd); /* no-op per POSIX */
    /* N13: real_dup2() silently closes whatever owned newfd — if that was a
     * virtual camera fd, its ring mapping / ctrl socket / active count must
     * be released here or they leak and g_vfd_active drifts. */
    if (is_vfd(newfd)) {
        pthread_mutex_lock(&g_lock);
        VirtualVideoFd *ov = &g_vfds[newfd];
        if (ov->in_use) {
            if (ov->streaming) send_ctrl(ov, CMD_STOP);
            if (ov->ctrl_fd >= 0) real_close(ov->ctrl_fd);
            if (ov->ring_map) real_munmap(ov->ring_map, ov->ring_size);
            if (ov->ring_fd >= 0) real_close(ov->ring_fd);
            memset(ov, 0, sizeof(*ov));
            int cur = atomic_load_explicit(&g_vfd_active, memory_order_relaxed);
            while (cur > 0) {
                if (atomic_compare_exchange_weak_explicit(&g_vfd_active, &cur, cur - 1, memory_order_relaxed, memory_order_relaxed)) break;
            }
        }
        pthread_mutex_unlock(&g_lock);
    }
    int nfd = real_dup2(oldfd, newfd);
    if (nfd >= 0 && is_vfd(oldfd)) {
        pthread_mutex_lock(&g_lock);
        init_vfd(nfd, g_vfds[oldfd].nonblock ? O_NONBLOCK : 0);
        pthread_mutex_unlock(&g_lock);
    }
    return nfd;
}

/* R14 (audit M-33): F_DUPFD / F_DUPFD_CLOEXEC are a standard libc dup idiom (daemons,
 * some frameworks) the shim did not interpose — the new fd came back unregistered:
 * every ioctl passed through to the bind-mounted file (ENOTTY) and close() skipped
 * slot cleanup, leaking the ctrl socket and ring mapping. Only the dup cmds are
 * intercepted; everything else forwards verbatim. */
int fcntl(int fd, int cmd, ...) {
    resolve_syms();
    long arg = 0;
    /* Only consume the variadic argument for cmds that take one — reading a
     * vararg the caller never passed is garbage (harmless for no-arg cmds, but
     * do not tempt fate). */
#ifdef F_GETLEASE
    int takes_arg = (cmd != F_GETFD && cmd != F_GETFL && cmd != F_GETOWN &&
                     cmd != F_GETSIG && cmd != F_GETLEASE);
#else
    int takes_arg = (cmd != F_GETFD && cmd != F_GETFL && cmd != F_GETOWN &&
                     cmd != F_GETSIG);
#endif
#ifdef F_GETPIPE_SZ
    if (cmd == F_GETPIPE_SZ) takes_arg = 0;
#endif
    if (takes_arg) {
        va_list ap; va_start(ap, cmd); arg = va_arg(ap, long); va_end(ap);
    }
    if ((cmd == F_DUPFD
#ifdef F_DUPFD_CLOEXEC
         || cmd == F_DUPFD_CLOEXEC
#endif
         ) && is_vfd(fd)) {
        int nfd = real_fcntl(fd, cmd, (int)arg);
        if (nfd >= 0) {
            pthread_mutex_lock(&g_lock);
            init_vfd(nfd, g_vfds[fd].nonblock ? O_NONBLOCK : 0);
            pthread_mutex_unlock(&g_lock);
        }
        return nfd;
    }
    return real_fcntl(fd, cmd, arg);
}

static void *vfd_mmap(void *addr, size_t length, int prot, int flags, int fd, int64_t offset) {
    (void)prot; (void)flags;
    pthread_mutex_lock(&g_lock);
    VirtualVideoFd *v = &g_vfds[fd];
    if (!v->in_use) { /* R10-36: same close-race guard as ioctl() */
        pthread_mutex_unlock(&g_lock);
        errno = EBADF;
        return MAP_FAILED;
    }
    uint32_t idx = (v->slot_stride > 0u) ? (uint32_t)(offset / (int64_t)v->slot_stride) : 0u;
    void *mem = real_mmap(addr, length, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (mem != MAP_FAILED && idx < MAX_BUFS) {
        v->buf_ptrs[idx] = mem;
        v->buf_lens[idx] = length;
    }
    pthread_mutex_unlock(&g_lock);
    return mem;
}

void *mmap(void *addr, size_t length, int prot, int flags, int fd, off_t offset) {
    resolve_syms();
    if (is_vfd(fd)) return vfd_mmap(addr, length, prot, flags, fd, (int64_t)offset);
    return real_mmap(addr, length, prot, flags, fd, offset);
}

#ifdef __GLIBC__
void *mmap64(void *addr, size_t length, int prot, int flags, int fd, off64_t offset) {
    resolve_syms();
    if (is_vfd(fd)) return vfd_mmap(addr, length, prot, flags, fd, (int64_t)offset);
    void *(*fn)(void *, size_t, int, int, int, off64_t) = real_mmap64 ? real_mmap64 : (void *(*)(void *, size_t, int, int, int, off64_t))real_mmap;
    return fn(addr, length, prot, flags, fd, offset);
}
#endif

int munmap(void *addr, size_t length) {
    resolve_syms();
    if (atomic_load_explicit(&g_vfd_active, memory_order_relaxed) > 0) {
        pthread_mutex_lock(&g_lock);
        for (int f = 0; f < g_vfds_cap; f++) {
            if (!g_vfds[f].in_use) continue;
            for (int i = 0; i < MAX_BUFS; i++) {
                if (g_vfds[f].buf_ptrs[i] == addr) {
                    g_vfds[f].buf_ptrs[i] = NULL;
                    g_vfds[f].buf_lens[i] = 0;
                }
            }
        }
        pthread_mutex_unlock(&g_lock);
    }
    return real_munmap(addr, length);
}

/* R6-16: one bounded attempt per call — the frame WAIT now sleeps with g_lock
 * RELEASED. The old 400x4ms in-copy wait loop held the lock for up to 1.6s per
 * blocking read, stalling every concurrent camera op (poll/close/dup2) — the
 * exact opposite of what a shim in a streaming app's event loop may do. */
static int copy_latest_frame_locked(VirtualVideoFd *v, void *dst, size_t dst_cap, uint32_t *out_bytes, uint64_t *out_seq) {
    remap_ring_if_needed(v);
    if (v->ring_map) {
        CamRingHeader *h = (CamRingHeader *)v->ring_map;
        if (h->magic == CAM_RING_MAGIC) {
            uint64_t seq = __atomic_load_n(&h->frame_seq, __ATOMIC_ACQUIRE);
            if (seq > v->last_seq && h->slot_count > 0u && h->slot_bytes > 0u) {
                uint32_t slot = h->active_slot % h->slot_count;
                size_t src_off = (size_t)CAM_DATA_OFF + (size_t)slot * (size_t)h->slot_bytes;
                uint32_t bytes = h->width * h->height * 2u;
                if (bytes > dst_cap) {
                    /* R10-37: the host re-published a LARGER geometry than the guest
                     * negotiated — the old clamp copied a truncated image and flagged
                     * it MAPPED|DONE (a garbled partial frame reported as complete).
                     * Fail with EOVERFLOW (the V4L2 "buffer too small" errno) so the
                     * app re-negotiates instead of rendering garbage. */
                    errno = EOVERFLOW;
                    return -1;
                }
                if (src_off + bytes <= v->ring_size) {
                    memcpy(dst, v->ring_map + src_off, bytes);
                    v->last_seq = seq;
                    *out_bytes = bytes;
                    *out_seq = seq;
                    return 0;
                }
            }
        }
    }
    errno = EAGAIN;
    return -1;
}

ssize_t read(int fd, void *buf, size_t count) {
    resolve_syms();
    if (!is_vfd(fd)) return real_read(fd, buf, count);
    /* B1 + R6-16: each copy attempt runs under g_lock (the ring mapping mutates and
     * is memcpy'd out of, racing the locked close()/dup2()), but the blocking frame
     * WAIT sleeps with the lock released — same 400x4ms budget as before, without
     * stalling every other camera op for the whole budget. */
    uint32_t got = 0; uint64_t seq = 0;
    for (int attempt = 0; attempt < 400; attempt++) {
        pthread_mutex_lock(&g_lock);
        VirtualVideoFd *v = &g_vfds[fd];
        if (!v->in_use) { pthread_mutex_unlock(&g_lock); errno = EBADF; return -1; }
        if (!v->streaming) {
            v->streaming = 1; send_ctrl(v, CMD_START);
        } else if (v->ring_map) {
            /* R7-28: mid-stream recovery. The host publishes its camera state into the ring
             * header (status 1 == STREAMING). If the host hardware was closed under us
             * (camera-service hiccup -> Kotlin onError/onDisconnected tears the device
             * down while this fd stays open), the latch below is stale: nothing would ever
             * re-send CMD_START, so the read loop returned EAGAIN forever — the feed froze
             * until the guest app fully reopened the device. Re-arm (at most once per
             * second) whenever the host reports a non-streaming ring, and zero last_seq so
             * the first post-recovery frame is always considered new (the host's frame_seq
             * may have restarted at zero with a fresh bridge instance). */
            CamRingHeader *rh = (CamRingHeader *)v->ring_map;
            if (rh->magic == CAM_RING_MAGIC && rh->status != 1u /* STATUS_STREAMING */) {
                uint64_t now = poll_now_ms();
                if (now >= v->last_rearm_ms + 1000u) {
                    v->last_rearm_ms = now;
                    v->streaming = 0;
                    v->last_seq = 0;
                }
            }
        }
        const int nonblock = v->nonblock;
        const int rc = copy_latest_frame_locked(v, buf, count, &got, &seq);
        pthread_mutex_unlock(&g_lock);
        if (rc == 0) return (ssize_t)got;
        if (nonblock) break;
        usleep(4000);
    }
    errno = EAGAIN;
    return -1;
}

/* Watcher: keep one private mapping of the ring and raise the eventfd on
 * every observed frame_seq advance. Runs until process exit/exec. */
static void cam_watch_remap(void) {
    struct stat st;
    if (real_stat(CAM_RING_PATH, &st) != 0 || (size_t)st.st_size < CAM_DATA_OFF + 4096u) return;
    if (g_cam_ring_map && g_cam_ring_size == (size_t)st.st_size) return;
    if (g_cam_ring_map) {
        real_munmap(g_cam_ring_map, g_cam_ring_size);
        g_cam_ring_map = NULL;
        g_cam_ring_size = 0;
    }
    if (g_cam_ring_fd >= 0) {
        real_close(g_cam_ring_fd);
        g_cam_ring_fd = -1;
    }
    int rfd = real_open(CAM_RING_PATH, O_RDONLY | O_CLOEXEC, 0);
    if (rfd < 0) return;
    void *m = real_mmap(NULL, (size_t)st.st_size, PROT_READ, MAP_SHARED, rfd, 0);
    if (m == MAP_FAILED) {
        real_close(rfd);
        return;
    }
    g_cam_ring_fd = rfd;
    g_cam_ring_map = (uint8_t *)m;
    g_cam_ring_size = (size_t)st.st_size;
}

static void *v4l2_cam_watch_thread(void *arg) {
    (void)arg;
    uint64_t last_seq = 0;
    int have_seq = 0;
    for (;;) {
        cam_watch_remap();
        int raise = 0;
        if (g_cam_ring_map) {
            CamRingHeader *h = (CamRingHeader *)g_cam_ring_map;
            if (h->magic == CAM_RING_MAGIC) {
                uint64_t seq = __atomic_load_n(&h->frame_seq, __ATOMIC_ACQUIRE);
                if (!have_seq) {
                    last_seq = seq;
                    have_seq = 1;
                } else if (seq != last_seq) {
                    last_seq = seq;
                    raise = 1;
                }
            } else {
                have_seq = 0;
            }
        } else {
            have_seq = 0;
        }
        if (raise && g_cam_efd >= 0) {
            uint64_t one = 1ull;
            ssize_t w = write(g_cam_efd, &one, sizeof(one));
            (void)w;
        }
        usleep(4000);
    }
    return NULL;
}

static void v4l2_cam_watch_init(void) {
    g_cam_efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (g_cam_efd < 0) {
        g_cam_efd = -1;
        return;
    }
    pthread_t th;
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_attr_setstacksize(&attr, 65536u);
    if (pthread_create(&th, &attr, v4l2_cam_watch_thread, NULL) != 0) {
        close(g_cam_efd);
        g_cam_efd = -1;
    }
    pthread_attr_destroy(&attr);
}

static uint64_t poll_now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ull + (uint64_t)(ts.tv_nsec / 1000000);
}

/* Camera-readiness snapshot for the fds the caller asked about. Sets
 * revents for every virtual camera fd and returns how many are ready.
 * Never blocks; caller must NOT hold g_lock. */
static int poll_snapshot_cameras(struct pollfd *fds, nfds_t nfds) {
    int ready = 0;
    pthread_mutex_lock(&g_lock);
    for (nfds_t i = 0; i < nfds; i++) {
        if (!is_vfd(fds[i].fd)) continue;
        VirtualVideoFd *v = &g_vfds[fds[i].fd];
        fds[i].revents = 0;
        remap_ring_if_needed(v);
        if (v->ring_map) {
            CamRingHeader *h = (CamRingHeader *)v->ring_map;
            uint64_t seq = __atomic_load_n(&h->frame_seq, __ATOMIC_ACQUIRE);
            if (h->magic == CAM_RING_MAGIC && seq > v->last_seq) {
                fds[i].revents = (short)(fds[i].events & POLLIN);
                if (fds[i].revents) ready++;
            }
        }
    }
    pthread_mutex_unlock(&g_lock);
    return ready;
}

int poll(struct pollfd *fds, nfds_t nfds, int timeout) {
    resolve_syms();
    nfds_t cam_cnt = 0;
    for (nfds_t i = 0; i < nfds; i++) {
        if (is_vfd(fds[i].fd)) cam_cnt++;
    }
    if (cam_cnt == 0) return real_poll(fds, nfds, timeout);

    /* ---- N2: single real_poll() multiplexing the caller's non-camera fds
     * (verbatim) with an internal camera-readiness source, honoring the
     * caller's EXACT timeout semantics (including timeout == -1 infinite
     * wait and the camera-only-fds case). ---- */

    /* R-native + V6: classify every caller fd ONCE, BEFORE any sizing, and
     * derive every count downstream (scratch capacity, fill, eventfd slot,
     * merge) from that single snapshot. The previous shape sized the scratch
     * array from the pre-count above and took the camflag snapshot only
     * afterwards — a camera fd flipping cam->non-cam between the two passes
     * (a concurrent close()/dup2() from another thread clears the vfd slot)
     * made the fill loop copy more entries than the scratch array held: one
     * flip silently misattributed revents, two or more wrote past the end of
     * the heap buffer. Re-evaluating is_vfd() between the fill and merge
     * loops has the same problem, which is why the snapshot is authoritative
     * for the whole call. */
    unsigned char camflag_stack[256];
    unsigned char *camflag = camflag_stack;
    unsigned char camflag_heap = 0;
    if (nfds > (nfds_t)(sizeof(camflag_stack) / sizeof(camflag_stack[0]))) {
        camflag = (unsigned char *)malloc((size_t)nfds);
        if (camflag) {
            camflag_heap = 1;
        } else {
            camflag = camflag_stack; /* degraded: re-evaluate per loop below */
        }
    }
    const int camflag_snap = (camflag_heap || nfds <= (nfds_t)(sizeof(camflag_stack) / sizeof(camflag_stack[0])));
    if (camflag_snap) {
        cam_cnt = 0;
        for (nfds_t i = 0; i < nfds; i++) {
            camflag[i] = (unsigned char)(is_vfd(fds[i].fd) ? 1 : 0);
            cam_cnt += (nfds_t)camflag[i];
        }
        if (cam_cnt == 0) {
            /* Every fd the caller asked about is a plain kernel fd at
             * snapshot time — pass through verbatim. (The camflag buffer is
             * allocated by now and must not leak on this return.) */
            if (camflag_heap) free(camflag);
            return real_poll(fds, nfds, timeout);
        }
    }
#define ENTROPIC_FD_IS_CAM(i) (camflag_snap ? camflag[(i)] != 0 : is_vfd(fds[(i)].fd))

    /* Copy the caller's non-camera fds into a scratch set; camera fds are
     * excluded from real_poll() (they are real /dev/video0 descriptors whose
     * kernel readiness has nothing to do with our ring state) and get their
     * revents merged from the ring snapshot instead. */
    struct pollfd stack_scratch[64];
    struct pollfd *scratch = stack_scratch;
    /* V6: capacity from the SAME classification the fill loop uses — exact
     * fit in snapshot mode; worst case (every fd non-camera) in the degraded
     * re-evaluating mode, where any earlier count can go stale mid-call and
     * must never size the array smaller than the fill can write. */
    nfds_t scratch_cap = (camflag_snap ? (nfds - cam_cnt) : nfds) + 1; /* +1 for the camera eventfd */
    int heap_alloc = 0;
    if (scratch_cap > (nfds_t)(sizeof(stack_scratch) / sizeof(stack_scratch[0]))) {
        scratch = (struct pollfd *)malloc((size_t)scratch_cap * sizeof(struct pollfd));
        if (!scratch) scratch = stack_scratch; /* degraded: fall back below */
        else heap_alloc = 1;
    }
    if (!heap_alloc && scratch_cap > (nfds_t)(sizeof(stack_scratch) / sizeof(stack_scratch[0]))) {
        /* Scratch exhausted: degrade to camera-only snapshot semantics.
         * Zero every revents first so a mid-flip fd cannot leak an
         * uninitialized value back to the caller. (camflag is allocated
         * before scratch in the V6 ordering and must not leak here.) */
        for (nfds_t i = 0; i < nfds; i++) fds[i].revents = 0;
        if (camflag_heap) free(camflag);
        return poll_snapshot_cameras(fds, nfds);
    }

    nfds_t si = 0;
    for (nfds_t i = 0; i < nfds; i++) {
        if (ENTROPIC_FD_IS_CAM(i)) continue;
        scratch[si].fd = fds[i].fd;
        scratch[si].events = fds[i].events;
        scratch[si].revents = 0;
        si++;
    }
    /* V6: the eventfd append and the merge below index scratch by what the
     * fill actually wrote, never by a count that predates it. */
    const nfds_t filled = si;

    pthread_once(&g_cam_watch_once, v4l2_cam_watch_init);
    int cam_efd = g_cam_efd;
    int have_efd = (cam_efd >= 0);

    uint64_t deadline_ms = 0;
    if (timeout >= 0) deadline_ms = poll_now_ms() + (uint64_t)timeout;

    for (;;) {
        /* W2: poll() promises every revents is set on return. Zero them all
         * up front — the snapshot below and the merge rewrite live-camera
         * and non-camera entries, and a snapshot-camera fd whose vfd slot
         * was cleared mid-call (concurrent close()/dup2(); skipped by both
         * writers) keeps a deterministic 0 instead of leaking the caller's
         * stale/uninitialized revents back out. */
        for (nfds_t i = 0; i < nfds; i++) fds[i].revents = 0;
        /* Fresh camera snapshot on every pass. */
        int cam_ready = poll_snapshot_cameras(fds, nfds);

        int wait_ms;
        if (cam_ready > 0) {
            wait_ms = 0; /* report promptly, but still merge the other fds */
        } else if (timeout == 0) {
            wait_ms = 0;
        } else if (have_efd) {
            wait_ms = -1;
            if (timeout > 0) {
                int64_t remain = (int64_t)deadline_ms - (int64_t)poll_now_ms();
                if (remain <= 0) {
                    /* Timeout expired with nothing ready: every revents is
                     * deterministically zero (a mid-flip fd must not leak an
                     * uninitialized value back to the caller). */
                    for (nfds_t i = 0; i < nfds; i++) fds[i].revents = 0;
                    if (heap_alloc) free(scratch);
                    if (camflag_heap) free(camflag);
                    return 0;
                }
                wait_ms = (int)remain;
            }
        } else {
            /* Degraded (no eventfd): 4 ms real_poll slices on the caller's
             * real fds while re-checking the ring — the non-camera fds keep
             * working, unlike the old spin loop. */
            wait_ms = 4;
            if (timeout > 0) {
                int64_t remain = (int64_t)deadline_ms - (int64_t)poll_now_ms();
                if (remain <= 0) {
                    for (nfds_t i = 0; i < nfds; i++) fds[i].revents = 0;
                    if (heap_alloc) free(scratch);
                    if (camflag_heap) free(camflag);
                    return 0;
                }
                if (remain < 4) wait_ms = (int)remain;
            }
        }

        nfds_t pn = filled;
        int efd_appended = 0;
        if (have_efd && cam_ready == 0 && timeout != 0) {
            scratch[filled].fd = cam_efd;
            scratch[filled].events = POLLIN;
            scratch[filled].revents = 0;
            pn = filled + 1;
            efd_appended = 1;
        }

        int pr = real_poll(scratch, pn, wait_ms);
        if (pr < 0) {
            /* Preserve exact poll() semantics, including EINTR delivery. */
            if (heap_alloc) free(scratch);
            if (camflag_heap) free(camflag);
            return -1;
        }

        if (efd_appended && (scratch[filled].revents & POLLIN)) {
            uint64_t v = 0;
            ssize_t r = read(cam_efd, &v, sizeof(v));
            (void)r;
        }

        /* Merge: non-camera revents verbatim, camera revents re-snapshotted
         * (a frame may have landed while real_poll was blocked). */
        cam_ready = poll_snapshot_cameras(fds, nfds);
        int real_ready = 0;
        si = 0;
        for (nfds_t i = 0; i < nfds; i++) {
            if (ENTROPIC_FD_IS_CAM(i)) continue;
            fds[i].revents = scratch[si].revents;
            if (fds[i].revents) real_ready++;
            si++;
        }
        if (cam_ready > 0 || real_ready > 0 || (timeout == 0) ||
            (timeout > 0 && (int64_t)deadline_ms <= (int64_t)poll_now_ms())) {
            if (heap_alloc) free(scratch);
            if (camflag_heap) free(camflag);
            return cam_ready + real_ready;
        }
        /* Eventfd fired without any polled camera fd becoming ready (frame
         * consumed by another thread, or ring replaced): keep waiting with
         * the recomputed deadline. */
    }
}

#undef ENTROPIC_FD_IS_CAM
static void fill_v4l2_fmt(VirtualVideoFd *v, struct v4l2_format *fmt) {
    fmt->type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    fmt->fmt.pix.width = v->width;
    fmt->fmt.pix.height = v->height;
    fmt->fmt.pix.pixelformat = V4L2_PIX_FMT_YUYV;
    fmt->fmt.pix.field = V4L2_FIELD_NONE;
    fmt->fmt.pix.bytesperline = v->width * 2u;
    fmt->fmt.pix.sizeimage = v->width * v->height * 2u;
    fmt->fmt.pix.colorspace = V4L2_COLORSPACE_SRGB;
    fmt->fmt.pix.priv = 0;
}

/* B1: the whole vfd ioctl body runs under g_lock. It was previously completely
 * unlocked, racing the locked close()/dup2() paths: a DQBUF/read mid-close could
 * memcpy out of a ring being munmapped (use-after-munmap), a stale ring_map read
 * from before close's memset caused double-munmap of a reused address, and a
 * recycled ctrl_fd closed a foreign fd. */
#ifdef __GLIBC__
static int vfd_ioctl_locked(VirtualVideoFd *v, unsigned long req, void *arg) {
#else
static int vfd_ioctl_locked(VirtualVideoFd *v, unsigned long req, void *arg) {
#endif
    switch (req) {
        case VIDIOC_QUERYCAP: {
            struct v4l2_capability *cap = (struct v4l2_capability *)arg;
            memset(cap, 0, sizeof(*cap));
            strncpy((char *)cap->driver, "entropic_cam", sizeof(cap->driver) - 1);
            strncpy((char *)cap->card, "Entropic Android Webcam", sizeof(cap->card) - 1);
            strncpy((char *)cap->bus_info, "platform:entropic-cam0", sizeof(cap->bus_info) - 1);
            cap->version = 0x00010100u;
            cap->device_caps = V4L2_CAP_VIDEO_CAPTURE | V4L2_CAP_STREAMING | V4L2_CAP_READWRITE;
            cap->capabilities = cap->device_caps | V4L2_CAP_DEVICE_CAPS;
            return 0;
        }
        case VIDIOC_ENUM_FMT: {
            struct v4l2_fmtdesc *f = (struct v4l2_fmtdesc *)arg;
            if (f->type != V4L2_BUF_TYPE_VIDEO_CAPTURE || f->index > 0) { errno = EINVAL; return -1; }
            f->flags = 0;
            strncpy((char *)f->description, "YUYV 4:2:2", sizeof(f->description) - 1);
            f->pixelformat = V4L2_PIX_FMT_YUYV;
            return 0;
        }
        case VIDIOC_ENUM_FRAMESIZES: {
            struct v4l2_frmsizeenum *fs = (struct v4l2_frmsizeenum *)arg;
            if (fs->pixel_format != V4L2_PIX_FMT_YUYV) { errno = EINVAL; return -1; }
            /* R14 (audit M-31): S_FMT (R7-24) answers the geometry the ring ACTUALLY
             * delivers — the sensor's nearest supported size (e.g. 640x360) — but this
             * enumeration only ever advertised 640x480/1280x720, so well-behaved
             * clients (GStreamer v4l2src, Chromium) that validate the S_FMT result
             * against the enumerated set saw an unadvertised size and refused to
             * negotiate a stream that actually works. Advertise the live ring
             * geometry as one more discrete size. */
            uint32_t rw = 0, rh = 0;
            remap_ring_if_needed(v);
            if (v->ring_map) {
                CamRingHeader *h = (CamRingHeader *)v->ring_map;
                if (h->magic == CAM_RING_MAGIC && h->width >= 320u && h->height >= 240u) {
                    rw = h->width; rh = h->height;
                }
            }
            int extra = (rw != 0u && rw != 640u && rw != 1280u) ? 1 : 0;
            if (fs->index > (uint32_t)(1 + extra)) { errno = EINVAL; return -1; }
            fs->type = V4L2_FRMSIZE_TYPE_DISCRETE;
            if (fs->index == 0) { fs->discrete.width = 640u; fs->discrete.height = 480u; }
            else if (fs->index == 1) { fs->discrete.width = 1280u; fs->discrete.height = 720u; }
            else { fs->discrete.width = rw; fs->discrete.height = rh; }
            return 0;
        }
        case VIDIOC_ENUM_FRAMEINTERVALS: {
            struct v4l2_frmivalenum *fi = (struct v4l2_frmivalenum *)arg;
            if (fi->pixel_format != V4L2_PIX_FMT_YUYV || fi->index > 0) { errno = EINVAL; return -1; }
            fi->type = V4L2_FRMIVAL_TYPE_DISCRETE;
            fi->discrete.numerator = 1u;
            fi->discrete.denominator = 30u;
            return 0;
        }
        case VIDIOC_G_FMT: {
            struct v4l2_format *fmt = (struct v4l2_format *)arg;
            if (fmt->type != V4L2_BUF_TYPE_VIDEO_CAPTURE) { errno = EINVAL; return -1; }
            fill_v4l2_fmt(v, fmt);
            return 0;
        }
        case VIDIOC_TRY_FMT:
        case VIDIOC_S_FMT: {
            struct v4l2_format *fmt = (struct v4l2_format *)arg;
            if (fmt->type != V4L2_BUF_TYPE_VIDEO_CAPTURE) { errno = EINVAL; return -1; }
            /* R7-24: answer the geometry the ring ACTUALLY delivers. The host picks the
             * nearest camera-supported YUV_420_888 size to the guest's request (need not be
             * 640x480/1280x720 — e.g. a sensor that only has 640x360). The old hardcoded
             * answer lied about both sizeimage and bytesperline: a guest allocating by the
             * returned sizeimage (614400 for 640x480) then received 460800-byte frames —
             * short/garbage reads. Adopt the ring header's published geometry (the same
             * source init_vfd syncs from); fall back to the legacy pair only when no valid
             * ring header exists yet (camera not opened). */
            remap_ring_if_needed(v);
            uint32_t nw = (fmt->fmt.pix.width >= 1000u) ? 1280u : 640u;
            uint32_t nh = (nw == 1280u) ? 720u : 480u;
            if (v->ring_map) {
                CamRingHeader *h = (CamRingHeader *)v->ring_map;
                if (h->magic == CAM_RING_MAGIC && h->width >= 320u && h->height >= 240u) {
                    nw = h->width;
                    nh = h->height;
                }
            }
            if (req == VIDIOC_S_FMT) {
                v->width = nw; v->height = nh;
                v->frame_bytes = nw * nh * 2u;
                v->slot_stride = align4k(v->frame_bytes);
                /* N13: a format change shifts every buffer's size — drop the
                 * queued-buffer order (as STREAMOFF does) so a stale head can
                 * never serve frames under the old geometry; mapped buffers
                 * stay mapped, the app re-QBUFs. */
                v->q_head = v->q_tail = v->q_len = 0;
                v->last_seq = 0;
            }
            fmt->fmt.pix.width = nw; fmt->fmt.pix.height = nh;
            fmt->fmt.pix.pixelformat = V4L2_PIX_FMT_YUYV;
            fmt->fmt.pix.field = V4L2_FIELD_NONE;
            fmt->fmt.pix.bytesperline = nw * 2u;
            fmt->fmt.pix.sizeimage = nw * nh * 2u;
            fmt->fmt.pix.colorspace = V4L2_COLORSPACE_SRGB;
            return 0;
        }
        case VIDIOC_G_PARM:
        case VIDIOC_S_PARM: {
            struct v4l2_streamparm *sp = (struct v4l2_streamparm *)arg;
            if (sp->type != V4L2_BUF_TYPE_VIDEO_CAPTURE) { errno = EINVAL; return -1; }
            sp->parm.capture.capability = V4L2_CAP_TIMEPERFRAME;
            sp->parm.capture.timeperframe.numerator = 1u;
            sp->parm.capture.timeperframe.denominator = 30u;
            sp->parm.capture.readbuffers = 2u;
            return 0;
        }
        case VIDIOC_ENUMINPUT: {
            struct v4l2_input *inp = (struct v4l2_input *)arg;
            if (inp->index > 0) { errno = EINVAL; return -1; }
            memset(inp, 0, sizeof(*inp));
            strncpy((char *)inp->name, "Android Camera", sizeof(inp->name) - 1);
            inp->type = V4L2_INPUT_TYPE_CAMERA;
            return 0;
        }
        case VIDIOC_G_INPUT: *(int *)arg = 0; return 0;
        case VIDIOC_S_INPUT: return (*(int *)arg == 0) ? 0 : (errno = EINVAL, -1);
        case VIDIOC_REQBUFS: {
            struct v4l2_requestbuffers *rb = (struct v4l2_requestbuffers *)arg;
            if (rb->type != V4L2_BUF_TYPE_VIDEO_CAPTURE || rb->memory != V4L2_MEMORY_MMAP) { errno = EINVAL; return -1; }
            if (rb->count > MAX_BUFS) rb->count = MAX_BUFS;
            if (rb->count == 0) {
                /* N13: count == 0 is the documented "free all buffers" call —
                 * drop stale mmap pointers so a later DQBUF can never copy
                 * into unmapped memory. */
                for (int i = 0; i < MAX_BUFS; i++) {
                    v->buf_ptrs[i] = NULL;
                    v->buf_lens[i] = 0;
                }
            }
            v->buf_count = rb->count;
            v->q_head = v->q_tail = v->q_len = 0;
            return 0;
        }
        case VIDIOC_QUERYBUF: {
            struct v4l2_buffer *b = (struct v4l2_buffer *)arg;
            if (b->index >= v->buf_count) { errno = EINVAL; return -1; }
            b->type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
            b->memory = V4L2_MEMORY_MMAP;
            b->length = v->frame_bytes;
            b->m.offset = b->index * v->slot_stride;
            b->flags = v->buf_ptrs[b->index] ? V4L2_BUF_FLAG_MAPPED : 0u;
            return 0;
        }
        case VIDIOC_QBUF: {
            struct v4l2_buffer *b = (struct v4l2_buffer *)arg;
            if (b->index >= v->buf_count || v->q_len >= MAX_BUFS) { errno = EINVAL; return -1; }
            /* R14 (audit M-32): the kernel rejects re-queueing a buffer that is
             * already queued (the same index would be dequeued twice); the shim
             * silently accepted it, masking app bugs as duplicated frames. */
            for (int i = 0; i < v->q_len; i++) {
                int qi = (v->q_head + i) % MAX_BUFS;
                if (v->queue[qi] == (int)b->index) { errno = EINVAL; return -1; }
            }
            v->queue[v->q_tail] = (int)b->index;
            v->q_tail = (v->q_tail + 1) % MAX_BUFS;
            v->q_len++;
            b->flags |= V4L2_BUF_FLAG_QUEUED;
            return 0;
        }
        case VIDIOC_STREAMON: {
            v->streaming = 1;
            /* R10-38/R14 (audit F-1/F-13): the network send + settle sleep must not
             * run under g_lock (a wedged host froze the whole process loop), but the
             * r13 version had two defects: (a) the !in_use re-check path unlocked
             * g_lock and returned, while the ioctl() caller ALSO unlocks — a plain
             * double-unlock of a normal mutex (UB; glibc silently releases whatever
             * thread holds it), collapsing mutual exclusion process-wide; and (b)
             * it touched the shared vfd slot while unlocked: a racing close()
             * memsets the slot mid-send, send_ctrl re-reads ctrl_fd as 0 and can
             * real_close(0) / steal a recycled fd / store a fresh socket into a
             * reopened slot.
             *
             * This version never touches the slot while unlocked. It dups the ctrl
             * socket under the lock (a dup shares the same connection, so the
             * host's active-client accounting is unaffected — closing the dup is
             * refcount-only), builds the message from the consistent snapshot,
             * then re-validates in_use AND the session generation after
             * re-locking. On failure it returns with the lock STILL HELD so the
             * caller's single unlock stays balanced. */
            if (v->ctrl_fd < 0) v->ctrl_fd = connect_ctrl_sock();
            int cfd = (v->ctrl_fd >= 0) ? real_dup(v->ctrl_fd) : -1;
            uint32_t gen = v->session_gen;
            CamCtrlMsg m = { CMD_START, v->width, v->height, 0u };
            pthread_mutex_unlock(&g_lock);
            if (cfd >= 0) {
                (void)send(cfd, &m, sizeof(m), MSG_NOSIGNAL);
                real_close(cfd);
            }
            usleep(60000);
            pthread_mutex_lock(&g_lock);
            if (!v->in_use || v->session_gen != gen) {
                errno = EBADF; /* slot closed — or closed and REOPENED as a new session */
                return -1;    /* g_lock stays held: caller unlocks exactly once */
            }
            remap_ring_if_needed(v);
            return 0;
        }
        case VIDIOC_STREAMOFF: {
            v->streaming = 0;
            v->q_head = v->q_tail = v->q_len = 0;
            /* R10-38/R14: same dup-under-lock + generation re-check as STREAMON. */
            if (v->ctrl_fd < 0) v->ctrl_fd = connect_ctrl_sock();
            int cfd = (v->ctrl_fd >= 0) ? real_dup(v->ctrl_fd) : -1;
            uint32_t gen = v->session_gen;
            CamCtrlMsg m = { CMD_STOP, v->width, v->height, 0u };
            pthread_mutex_unlock(&g_lock);
            if (cfd >= 0) {
                (void)send(cfd, &m, sizeof(m), MSG_NOSIGNAL);
                real_close(cfd);
            }
            pthread_mutex_lock(&g_lock);
            if (!v->in_use || v->session_gen != gen) {
                errno = EBADF;
                return -1;
            }
            return 0;
        }
        case VIDIOC_DQBUF: {
            struct v4l2_buffer *b = (struct v4l2_buffer *)arg;
            if (v->q_len <= 0) { errno = EAGAIN; return -1; }
            int idx = v->queue[v->q_head];
            void *ptr = (idx >= 0 && idx < MAX_BUFS) ? v->buf_ptrs[idx] : NULL;
            if (!ptr) {
                /* N13: buffer never mmap'd (or already unmapped) — dequeue it
                 * empty instead of returning EINVAL forever. The old path
                 * never advanced q_head, so the entire capture queue stuck
                 * on a buffer that could never be filled. */
                v->q_head = (v->q_head + 1) % MAX_BUFS;
                v->q_len--;
                struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
                b->index = (uint32_t)idx;
                b->type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
                b->bytesused = 0;
                b->flags = V4L2_BUF_FLAG_DONE | V4L2_BUF_FLAG_TIMESTAMP_MONOTONIC; /* R14 (audit M-32) */
                b->field = V4L2_FIELD_NONE;
                b->timestamp.tv_sec = ts.tv_sec;
                b->timestamp.tv_usec = ts.tv_nsec / 1000L;
                b->sequence = (uint32_t)v->last_seq;
                b->memory = V4L2_MEMORY_MMAP;
                b->m.offset = (uint32_t)idx * v->slot_stride;
                b->length = v->frame_bytes;
                return 0;
            }
            uint32_t got = 0; uint64_t seq = 0;
            /* R6-16: bounded in-lock wait (~32ms) instead of the old 1.6s budget —
             * poll()-driven DQBUF callers retry on EAGAIN. */
            int dq_attempts = v->nonblock ? 1 : 8;
            int dq_rc = -1;
            while (dq_attempts-- > 0) {
                dq_rc = copy_latest_frame_locked(v, ptr, v->buf_lens[idx], &got, &seq);
                if (dq_rc == 0) break;
                if (dq_attempts > 0) usleep(4000);
            }
            if (dq_rc != 0) return -1;
            v->q_head = (v->q_head + 1) % MAX_BUFS;
            v->q_len--;
            struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
            b->index = (uint32_t)idx;
            b->type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
            b->bytesused = got;
            b->flags = V4L2_BUF_FLAG_MAPPED | V4L2_BUF_FLAG_DONE |
                       V4L2_BUF_FLAG_TIMESTAMP_MONOTONIC; /* R14 (audit M-32): DQBUF stamps
                                                             * CLOCK_MONOTONIC but never set the
                                                             * matching flag — GStreamer checks it
                                                             * to interpret timestamps. */
            b->field = V4L2_FIELD_NONE;
            b->timestamp.tv_sec = ts.tv_sec;
            b->timestamp.tv_usec = ts.tv_nsec / 1000L;
            b->sequence = (uint32_t)seq;
            b->memory = V4L2_MEMORY_MMAP;
            b->m.offset = (uint32_t)idx * v->slot_stride;
            b->length = v->frame_bytes;
            return 0;
        }
        case VIDIOC_QUERYCTRL: errno = EINVAL; return -1;
        default: errno = ENOTTY; return -1;
    }
}

#ifdef __GLIBC__
int ioctl(int fd, unsigned long request, ...) {
#else
int ioctl(int fd, int request, ...) {
#endif
    resolve_syms();
    va_list ap; va_start(ap, request); void *arg = va_arg(ap, void *); va_end(ap);
    unsigned long req = (unsigned long)request;
    if (!is_vfd(fd)) return real_ioctl(fd, req, arg);

    pthread_mutex_lock(&g_lock);
    VirtualVideoFd *v = &g_vfds[fd];
    /* R10-36: a concurrent close() can wipe the slot between the unlocked is_vfd()
     * read and the lock — read() already re-checks in_use under g_lock; ioctl/mmap
     * did not, operating on a zeroed (or fd-recycled) slot. */
    if (!v->in_use) {
        pthread_mutex_unlock(&g_lock);
        errno = EBADF;
        return -1;
    }
    int r = vfd_ioctl_locked(v, req, arg);
    pthread_mutex_unlock(&g_lock);
    return r;
}
