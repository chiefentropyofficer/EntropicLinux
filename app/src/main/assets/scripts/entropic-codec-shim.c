/*
 * EntropicLinux App-Agnostic libavcodec VA-API Interposer (libentropic_codec.so)
 *
 * Pure C, zero FFmpeg -dev headers required.
 * Intercepts avcodec_find_decoder() / avcodec_find_encoder() via dlsym(RTLD_NEXT)
 * and redirects H.264 / HEVC / VP9 lookups to *_vaapi when:
 *   1. ENTROPIC_CODEC_AUTO is not "0"
 *   2. /tmp/entropic/termux-va.sock exists
 *   3. /tmp/entropic/cube_glovebox.shm does not quarantine this comm (EGBX_BIT_NO_HW_CODEC)
 *   4. /tmp/entropic/codecs.json reports a "hardware": true codec for the matching MIME/direction
 *
 * Gracefully falls back to the original software codec pointer on any miss or error.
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

#define CODEC_SOCK_PATH "/tmp/entropic/termux-va.sock"
#define CODEC_CAPS_PATH "/tmp/entropic/codecs.json"

/* Exact Glovebox SHM layout shared with entropic-shm-shim.c */
#define EGBX_PATH            "/tmp/entropic/cube_glovebox.shm"
#define EGBX_MAGIC           0x45474258u
#define EGBX_VERSION         1u
#define EGBX_HASH_BUSY       0xFFFFFFFFu
#define EGBX_MAX_ENTRIES     64
#define EGBX_BIT_NO_HW_CODEC (1u << 5)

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

/* ABI-stable leading field of FFmpeg AVCodecDescriptor (FFmpeg 2.x - 7.x) */
typedef struct {
    int id;
} EntropicAvCodecDescHead;

typedef const void *(*PFN_avcodec_find_by_id)(int id);
typedef const void *(*PFN_avcodec_find_by_name)(const char *name);
typedef const EntropicAvCodecDescHead *(*PFN_avcodec_desc_by_name)(const char *name);

/* Canonical fallback AVCodecIDs (frozen since FFmpeg 4.0) */
#define FALLBACK_CODEC_ID_H264 27
#define FALLBACK_CODEC_ID_VP9  167
#define FALLBACK_CODEC_ID_HEVC 173

#define CAP_DEC_H264 (1u << 0)
#define CAP_DEC_HEVC (1u << 1)
#define CAP_DEC_VP9  (1u << 2)
#define CAP_ENC_H264 (1u << 3)
#define CAP_ENC_HEVC (1u << 4)
#define CAP_ENC_VP9  (1u << 5)

static pthread_mutex_t g_mtx = PTHREAD_MUTEX_INITIALIZER;
static pthread_once_t  g_atfork_once = PTHREAD_ONCE_INIT;
static int             g_syms_loaded = 0;

static PFN_avcodec_find_by_id   g_real_find_dec = NULL;
static PFN_avcodec_find_by_id   g_real_find_enc = NULL;
static PFN_avcodec_find_by_name g_real_find_dec_name = NULL;
static PFN_avcodec_find_by_name g_real_find_enc_name = NULL;
static PFN_avcodec_desc_by_name g_real_desc_by_name = NULL;

static int g_id_h264 = FALLBACK_CODEC_ID_H264;
static int g_id_hevc = FALLBACK_CODEC_ID_HEVC;
static int g_id_vp9  = FALLBACK_CODEC_ID_VP9;
static int g_ids_resolved = 0;

static time_t   g_caps_mtime = 0;
static off_t    g_caps_size  = -1;
static uint32_t g_caps_mask  = 0u;

static int g_gb_checked = 0;
static int g_gb_quarantined = 0;

static __thread int t_in_shim = 0;

static void atfork_child_reset(void) {
    pthread_mutex_init(&g_mtx, NULL);
    t_in_shim = 0;
}

static void register_atfork_once(void) {
    pthread_atfork(NULL, NULL, atfork_child_reset);
}

static uint32_t egbx_fnv1a(const char *s) {
    uint32_t h = 2166136261u;
    if (!s) return 0u;
    for (size_t i = 0; s[i]; i++) {
        h ^= (uint32_t)(unsigned char)s[i];
        h *= 16777619u;
    }
    return (h == 0u || h == EGBX_HASH_BUSY) ? 1u : h;
}

static int glovebox_blocks_hw_codec_locked(void) {
    if (g_gb_checked) return g_gb_quarantined;
    g_gb_checked = 1;
    g_gb_quarantined = 0;

    const char *bypass = getenv("ENTROPIC_GLOVEBOX_BYPASS");
    if (bypass && bypass[0] == '1') return 0;

    int fd = open(EGBX_PATH, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    struct stat st;
    if (fstat(fd, &st) != 0 || (size_t)st.st_size < sizeof(EgbxShm)) {
        close(fd);
        return 0;
    }
    void *m = mmap(NULL, sizeof(EgbxShm), PROT_READ, MAP_SHARED, fd, 0);
    close(fd);
    if (m == MAP_FAILED) return 0;

    const EgbxShm *gb = (const EgbxShm *)m;
    if (gb->magic != EGBX_MAGIC || gb->version != EGBX_VERSION) {
        munmap(m, sizeof(EgbxShm));
        return 0;
    }

    char comm[32] = {0};
    int cfd = open("/proc/self/comm", O_RDONLY | O_CLOEXEC);
    if (cfd >= 0) {
        ssize_t n = read(cfd, comm, sizeof(comm) - 1);
        close(cfd);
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
            if (eh == EGBX_HASH_BUSY) continue;
            if (eh == my_hash) {
                eff_mask |= atomic_load_explicit(&gb->entries[i].policy_mask, memory_order_acquire);
                break;
            }
        }
    }
    munmap(m, sizeof(EgbxShm));

    if (eff_mask & EGBX_BIT_NO_HW_CODEC) {
        g_gb_quarantined = 1;
    }
    return g_gb_quarantined;
}

static uint32_t parse_codecs_json_mask(const char *buf) {
    uint32_t mask = 0u;
    const char *p = buf;
    while ((p = strchr(p, '{')) != NULL) {
        const char *end = strchr(p, '}');
        if (!end) break;
        size_t obj_len = (size_t)(end - p + 1);
        if (obj_len > 2048) {
            p = end + 1;
            continue;
        }
        char obj[2049];
        memcpy(obj, p, obj_len);
        obj[obj_len] = '\0';

        /* Check "hardware": true (handles optional spaces) */
        int is_hw = 0;
        const char *hw = strstr(obj, "\"hardware\"");
        if (hw) {
            const char *colon = strchr(hw + 10, ':');
            if (colon) {
                colon++;
                while (*colon == ' ' || *colon == '\t') colon++;
                if (strncmp(colon, "true", 4) == 0) is_hw = 1;
            }
        }
        if (is_hw) {
            int is_enc = -1;
            const char *en = strstr(obj, "\"encoder\"");
            if (en) {
                const char *colon = strchr(en + 9, ':');
                if (colon) {
                    colon++;
                    while (*colon == ' ' || *colon == '\t') colon++;
                    if (strncmp(colon, "true", 4) == 0) is_enc = 1;
                    else if (strncmp(colon, "false", 5) == 0) is_enc = 0;
                }
            }
            /* Match both raw "/" and Android JSONObject-escaped "\/" MIME strings */
            if (is_enc == 0 || is_enc == 1) {
                if (strstr(obj, "video/avc") || strstr(obj, "video\\/avc")) {
                    mask |= is_enc ? CAP_ENC_H264 : CAP_DEC_H264;
                } else if (strstr(obj, "video/hevc") || strstr(obj, "video\\/hevc")) {
                    mask |= is_enc ? CAP_ENC_HEVC : CAP_DEC_HEVC;
                } else if (strstr(obj, "video/x-vnd.on2.vp9") || strstr(obj, "video\\/x-vnd.on2.vp9")) {
                    mask |= is_enc ? CAP_ENC_VP9 : CAP_DEC_VP9;
                }
            }
        }
        p = end + 1;
    }
    return mask;
}

static uint32_t get_hw_caps_mask_locked(void) {
    struct stat st;
    if (stat(CODEC_CAPS_PATH, &st) != 0 || st.st_size <= 0 || st.st_size > 262144) {
        return 0u;
    }
    if (st.st_mtime == g_caps_mtime && st.st_size == g_caps_size) {
        return g_caps_mask;
    }
    int fd = open(CODEC_CAPS_PATH, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0u;
    char *buf = (char *)malloc((size_t)st.st_size + 1u);
    if (!buf) {
        close(fd);
        return 0u;
    }
    size_t got = 0u;
    while (got < (size_t)st.st_size) {
        ssize_t n = read(fd, buf + got, (size_t)st.st_size - got);
        if (n <= 0) break;
        got += (size_t)n;
    }
    close(fd);
    buf[got] = '\0';
    g_caps_mask = parse_codecs_json_mask(buf);
    g_caps_mtime = st.st_mtime;
    g_caps_size = st.st_size;
    free(buf);
    return g_caps_mask;
}

static void load_syms_locked(void) {
    if (g_syms_loaded) return;
    g_syms_loaded = 1;
    g_real_find_dec = (PFN_avcodec_find_by_id)dlsym(RTLD_NEXT, "avcodec_find_decoder");
    g_real_find_enc = (PFN_avcodec_find_by_id)dlsym(RTLD_NEXT, "avcodec_find_encoder");
    g_real_find_dec_name = (PFN_avcodec_find_by_name)dlsym(RTLD_NEXT, "avcodec_find_decoder_by_name");
    g_real_find_enc_name = (PFN_avcodec_find_by_name)dlsym(RTLD_NEXT, "avcodec_find_encoder_by_name");
    g_real_desc_by_name = (PFN_avcodec_desc_by_name)dlsym(RTLD_NEXT, "avcodec_descriptor_get_by_name");
}

static void resolve_ids_locked(void) {
    if (g_ids_resolved) return;
    g_ids_resolved = 1;
    if (g_real_desc_by_name) {
        const EntropicAvCodecDescHead *d;
        if ((d = g_real_desc_by_name("h264")) != NULL) g_id_h264 = d->id;
        if ((d = g_real_desc_by_name("hevc")) != NULL) g_id_hevc = d->id;
        if ((d = g_real_desc_by_name("vp9"))  != NULL) g_id_vp9  = d->id;
    }
}

static int sock_present(void) {
    struct stat st;
    return stat(CODEC_SOCK_PATH, &st) == 0;
}

__attribute__((visibility("default")))
const void *avcodec_find_decoder(int id) {
    pthread_once(&g_atfork_once, register_atfork_once);
    pthread_mutex_lock(&g_mtx);
    load_syms_locked();
    PFN_avcodec_find_by_id real_fn = g_real_find_dec;
    PFN_avcodec_find_by_name by_name = g_real_find_dec_name;
    if (!real_fn) {
        pthread_mutex_unlock(&g_mtx);
        return NULL;
    }
    const char *auto_env = getenv("ENTROPIC_CODEC_AUTO");
    if (t_in_shim || (auto_env && auto_env[0] == '0') || !by_name || !sock_present() ||
        glovebox_blocks_hw_codec_locked()) {
        pthread_mutex_unlock(&g_mtx);
        return real_fn(id);
    }
    resolve_ids_locked();
    uint32_t caps = get_hw_caps_mask_locked();
    const char *vaapi_name = NULL;
    if (id == g_id_h264 && (caps & CAP_DEC_H264))      vaapi_name = "h264_vaapi";
    else if (id == g_id_hevc && (caps & CAP_DEC_HEVC)) vaapi_name = "hevc_vaapi";
    else if (id == g_id_vp9  && (caps & CAP_DEC_VP9))  vaapi_name = "vp9_vaapi";
    pthread_mutex_unlock(&g_mtx);

    if (vaapi_name) {
        t_in_shim = 1;
        const void *hw = by_name(vaapi_name);
        t_in_shim = 0;
        if (hw) return hw;
    }
    return real_fn(id);
}

__attribute__((visibility("default")))
const void *avcodec_find_encoder(int id) {
    pthread_once(&g_atfork_once, register_atfork_once);
    pthread_mutex_lock(&g_mtx);
    load_syms_locked();
    PFN_avcodec_find_by_id real_fn = g_real_find_enc;
    PFN_avcodec_find_by_name by_name = g_real_find_enc_name;
    if (!real_fn) {
        pthread_mutex_unlock(&g_mtx);
        return NULL;
    }
    const char *auto_env = getenv("ENTROPIC_CODEC_AUTO");
    if (t_in_shim || (auto_env && auto_env[0] == '0') || !by_name || !sock_present() ||
        glovebox_blocks_hw_codec_locked()) {
        pthread_mutex_unlock(&g_mtx);
        return real_fn(id);
    }
    resolve_ids_locked();
    uint32_t caps = get_hw_caps_mask_locked();
    const char *vaapi_name = NULL;
    if (id == g_id_h264 && (caps & CAP_ENC_H264))      vaapi_name = "h264_vaapi";
    else if (id == g_id_hevc && (caps & CAP_ENC_HEVC)) vaapi_name = "hevc_vaapi";
    else if (id == g_id_vp9  && (caps & CAP_ENC_VP9))  vaapi_name = "vp9_vaapi";
    pthread_mutex_unlock(&g_mtx);

    if (vaapi_name) {
        t_in_shim = 1;
        const void *hw = by_name(vaapi_name);
        t_in_shim = 0;
        if (hw) return hw;
    }
    return real_fn(id);
}
