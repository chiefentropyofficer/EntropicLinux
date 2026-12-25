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
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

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
    dev_t ring_dev;
    ino_t ring_ino;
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
} VirtualVideoFd;

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static VirtualVideoFd g_vfds[MAX_VFDS];
static _Atomic int g_vfd_active = 0;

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

static pthread_once_t g_syms_once = PTHREAD_ONCE_INIT;

static void v4l2_on_child_fork(void) {
    pthread_mutex_init(&g_lock, NULL);
    memset(g_vfds, 0, sizeof(g_vfds));
    atomic_store_explicit(&g_vfd_active, 0, memory_order_relaxed);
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
    return fd >= 0 && fd < MAX_VFDS && g_vfds[fd].in_use;
}

static uint32_t align4k(uint32_t n) { return (n + 4095u) & ~4095u; }

static int connect_ctrl_sock(void) {
    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s < 0) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, CAM_SOCK_PATH, sizeof(addr.sun_path) - 1);
    if (connect(s, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        real_close(s);
        return -1;
    }
    return s;
}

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
    if (v->ring_map &&
        v->ring_size == (size_t)st.st_size &&
        v->ring_ino == st.st_ino &&
        v->ring_dev == st.st_dev) {
        return;
    }
    int rfd = real_open(CAM_RING_PATH, O_RDONLY | O_CLOEXEC, 0);
    if (rfd < 0) return;
    struct stat fst;
    if (real_fstat(rfd, &fst) != 0 || (size_t)fst.st_size < CAM_DATA_OFF + 4096u) {
        real_close(rfd);
        return;
    }
    void *m = real_mmap(NULL, (size_t)fst.st_size, PROT_READ, MAP_SHARED, rfd, 0);
    if (m == MAP_FAILED) { real_close(rfd); return; }
    if (v->ring_map) { real_munmap(v->ring_map, v->ring_size); }
    if (v->ring_fd >= 0) { real_close(v->ring_fd); }
    v->ring_fd = rfd;
    v->ring_map = (uint8_t *)m;
    v->ring_size = (size_t)fst.st_size;
    v->ring_dev = fst.st_dev;
    v->ring_ino = fst.st_ino;
    v->last_seq = 0;
}

static void init_vfd(int fd, int flags) {
    if (fd < 0 || fd >= MAX_VFDS) return;
    VirtualVideoFd *v = &g_vfds[fd];
    int was_in_use = v->in_use;
    memset(v, 0, sizeof(*v));
    v->in_use = 1;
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
    int nfd = real_dup2(oldfd, newfd);
    if (nfd >= 0 && is_vfd(oldfd)) {
        pthread_mutex_lock(&g_lock);
        init_vfd(nfd, g_vfds[oldfd].nonblock ? O_NONBLOCK : 0);
        pthread_mutex_unlock(&g_lock);
    }
    return nfd;
}

static void *vfd_mmap(void *addr, size_t length, int prot, int flags, int fd, int64_t offset) {
    (void)prot; (void)flags;
    pthread_mutex_lock(&g_lock);
    VirtualVideoFd *v = &g_vfds[fd];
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
        for (int f = 0; f < MAX_VFDS; f++) {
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

static void rescale_yuyv_nearest(
    uint8_t *dst, uint32_t dw, uint32_t dh,
    const uint8_t *src, uint32_t sw, uint32_t sh
) {
    uint32_t d_pairs = dw / 2u;
    uint32_t s_pairs = sw / 2u;
    if (d_pairs == 0u || s_pairs == 0u || dh == 0u || sh == 0u) return;
    for (uint32_t y = 0; y < dh; y++) {
        uint32_t sy = (uint32_t)(((uint64_t)y * sh) / dh);
        const uint8_t *sr = src + (size_t)sy * (size_t)sw * 2u;
        uint8_t *dr = dst + (size_t)y * (size_t)dw * 2u;
        for (uint32_t px = 0; px < d_pairs; px++) {
            uint32_t sx = (uint32_t)(((uint64_t)px * s_pairs) / d_pairs);
            memcpy(dr + (size_t)px * 4u, sr + (size_t)sx * 4u, 4u);
        }
    }
}

static int copy_latest_frame(VirtualVideoFd *v, void *dst, size_t dst_cap, uint32_t *out_bytes, uint64_t *out_seq) {
    int waits = v->nonblock ? 1 : 400;
    for (int w = 0; w < waits; w++) {
        remap_ring_if_needed(v);
        if (v->ring_map) {
            CamRingHeader *h = (CamRingHeader *)v->ring_map;
            if (h->magic == CAM_RING_MAGIC) {
                uint64_t seq = __atomic_load_n(&h->frame_seq, __ATOMIC_ACQUIRE);
                if (seq > v->last_seq && h->slot_count > 0u && h->slot_bytes > 0u &&
                    h->width >= 16u && h->height >= 16u) {
                    uint32_t slot = h->active_slot % h->slot_count;
                    uint32_t sw = h->width;
                    uint32_t sh = h->height;
                    size_t src_off = (size_t)CAM_DATA_OFF + (size_t)slot * (size_t)h->slot_bytes;
                    size_t src_bytes = (size_t)sw * (size_t)sh * 2u;
                    size_t dst_bytes = (size_t)v->width * (size_t)v->height * 2u;
                    if (dst_bytes > dst_cap) dst_bytes = dst_cap;
                    if (src_off + src_bytes <= v->ring_size) {
                        if (sw == v->width && sh == v->height) {
                            memcpy(dst, v->ring_map + src_off, dst_bytes);
                        } else if (dst_bytes == (size_t)v->width * (size_t)v->height * 2u) {
                            rescale_yuyv_nearest((uint8_t *)dst, v->width, v->height,
                                                 v->ring_map + src_off, sw, sh);
                        } else {
                            size_t cp = (src_bytes < dst_bytes) ? src_bytes : dst_bytes;
                            memcpy(dst, v->ring_map + src_off, cp);
                            dst_bytes = cp;
                        }
                        /* Seqlock check: reject frame if producer lapped our slot mid-copy */
                        uint64_t seq_after = __atomic_load_n(&h->frame_seq, __ATOMIC_ACQUIRE);
                        if (seq_after - seq < (uint64_t)h->slot_count && h->width == sw && h->height == sh) {
                            v->last_seq = seq;
                            *out_bytes = (uint32_t)dst_bytes;
                            *out_seq = seq;
                            return 0;
                        }
                    }
                }
            }
        }
        if (v->nonblock) { errno = EAGAIN; return -1; }
        usleep(4000);
    }
    errno = EAGAIN;
    return -1;
}

ssize_t read(int fd, void *buf, size_t count) {
    resolve_syms();
    if (!is_vfd(fd)) return real_read(fd, buf, count);
    VirtualVideoFd *v = &g_vfds[fd];
    if (!v->streaming) { v->streaming = 1; send_ctrl(v, CMD_START); }
    uint32_t got = 0; uint64_t seq = 0;
    if (copy_latest_frame(v, buf, count, &got, &seq) != 0) return -1;
    return (ssize_t)got;
}

int poll(struct pollfd *fds, nfds_t nfds, int timeout) {
    resolve_syms();
    int has_cam = 0;
    int has_other = 0;
    for (nfds_t i = 0; i < nfds; i++) {
        if (is_vfd(fds[i].fd)) has_cam = 1;
        else if (fds[i].fd >= 0) has_other = 1;
    }
    if (!has_cam) return real_poll(fds, nfds, timeout);

    struct pollfd stack_other[64];
    struct pollfd *other = NULL;
    if (has_other) {
        other = (nfds <= 64) ? stack_other : (struct pollfd *)malloc(sizeof(struct pollfd) * nfds);
        if (!other) { errno = ENOMEM; return -1; }
    }

    int elapsed = 0;
    int rc = 0;
    while (1) {
        int ready = 0;
        for (nfds_t i = 0; i < nfds; i++) {
            fds[i].revents = 0;
            if (is_vfd(fds[i].fd)) {
                if (other) { other[i].fd = -1; other[i].events = 0; other[i].revents = 0; }
                VirtualVideoFd *v = &g_vfds[fds[i].fd];
                remap_ring_if_needed(v);
                if (v->ring_map) {
                    CamRingHeader *h = (CamRingHeader *)v->ring_map;
                    uint64_t seq = __atomic_load_n(&h->frame_seq, __ATOMIC_ACQUIRE);
                    if (h->magic == CAM_RING_MAGIC && seq > v->last_seq) {
                        fds[i].revents = (short)(fds[i].events & POLLIN);
                        if (fds[i].revents) ready++;
                    }
                }
            } else if (other) {
                other[i].fd = fds[i].fd;
                other[i].events = fds[i].events;
                other[i].revents = 0;
            }
        }

        if (other) {
            int slice = 0;
            if (ready == 0 && timeout != 0) {
                slice = (timeout < 0) ? 4 : ((timeout - elapsed < 4) ? (timeout - elapsed) : 4);
                if (slice < 0) slice = 0;
            }
            int orc = real_poll(other, nfds, slice);
            if (orc < 0) {
                int saved = errno;
                if (other != stack_other) free(other);
                errno = saved;
                return -1;
            }
            if (orc > 0) {
                for (nfds_t i = 0; i < nfds; i++) {
                    if (!is_vfd(fds[i].fd) && other[i].revents != 0) {
                        fds[i].revents = other[i].revents;
                        ready++;
                    }
                }
            }
            elapsed += slice;
            if (ready > 0 || (timeout >= 0 && elapsed >= timeout)) {
                rc = ready;
                break;
            }
        } else {
            if (ready > 0 || timeout == 0 || (timeout > 0 && elapsed >= timeout)) {
                rc = ready;
                break;
            }
            int step = (timeout > 0 && timeout - elapsed < 4) ? (timeout - elapsed) : 4;
            usleep((useconds_t)step * 1000u);
            elapsed += step;
        }
    }
    if (other && other != stack_other) free(other);
    return rc;
}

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

#ifdef __GLIBC__
int ioctl(int fd, unsigned long request, ...) {
#else
int ioctl(int fd, int request, ...) {
#endif
    resolve_syms();
    va_list ap; va_start(ap, request); void *arg = va_arg(ap, void *); va_end(ap);
    unsigned long req = (unsigned long)request;
    if (!is_vfd(fd)) return real_ioctl(fd, req, arg);

    VirtualVideoFd *v = &g_vfds[fd];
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
            if (fs->pixel_format != V4L2_PIX_FMT_YUYV || fs->index > 1) { errno = EINVAL; return -1; }
            fs->type = V4L2_FRMSIZE_TYPE_DISCRETE;
            fs->discrete.width = (fs->index == 0) ? 640u : 1280u;
            fs->discrete.height = (fs->index == 0) ? 480u : 720u;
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
            uint32_t nw = (fmt->fmt.pix.width >= 1000u) ? 1280u : 640u;
            uint32_t nh = (nw == 1280u) ? 720u : 480u;
            if (request == VIDIOC_S_FMT) {
                v->width = nw; v->height = nh;
                v->frame_bytes = nw * nh * 2u;
                v->slot_stride = align4k(v->frame_bytes);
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
            v->queue[v->q_tail] = (int)b->index;
            v->q_tail = (v->q_tail + 1) % MAX_BUFS;
            v->q_len++;
            b->flags |= V4L2_BUF_FLAG_QUEUED;
            return 0;
        }
        case VIDIOC_STREAMON: {
            v->streaming = 1;
            send_ctrl(v, CMD_START);
            usleep(60000);
            remap_ring_if_needed(v);
            return 0;
        }
        case VIDIOC_STREAMOFF: {
            v->streaming = 0;
            v->q_head = v->q_tail = v->q_len = 0;
            send_ctrl(v, CMD_STOP);
            return 0;
        }
        case VIDIOC_DQBUF: {
            struct v4l2_buffer *b = (struct v4l2_buffer *)arg;
            if (v->q_len <= 0) { errno = EAGAIN; return -1; }
            int idx = v->queue[v->q_head];
            void *ptr = (idx >= 0 && idx < MAX_BUFS) ? v->buf_ptrs[idx] : NULL;
            if (!ptr) { errno = EINVAL; return -1; }
            uint32_t got = 0; uint64_t seq = 0;
            if (copy_latest_frame(v, ptr, v->buf_lens[idx], &got, &seq) != 0) return -1;
            v->q_head = (v->q_head + 1) % MAX_BUFS;
            v->q_len--;
            struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts);
            b->index = (uint32_t)idx;
            b->type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
            b->bytesused = got;
            b->flags = V4L2_BUF_FLAG_MAPPED | V4L2_BUF_FLAG_DONE;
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
