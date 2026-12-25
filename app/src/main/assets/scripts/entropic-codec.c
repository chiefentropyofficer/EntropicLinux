#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

/*
 * entropic-codec — Universal Guest Client for Android MediaCodecVaServer v4 ("EVA4")
 * ----------------------------------------------------------------------------------
 * Zero external library dependencies (pure C / libc) so it compiles identically on
 * every Linux distro (Debian, Devuan, Ubuntu, Alpine/musl, Arch, Void, Fedora, NixOS).
 *
 * Uses zero-copy /tmp/entropic/va-shm-<id>.ring shared memory for raw video/audio frames
 * and 32-byte control packets over /tmp/entropic/termux-va.sock.
 *
 * Commands:
 *   entropic-codec caps
 *   entropic-codec transcode -i <in> -o <out> [--codec hevc|h264|vp9|av1|...] [--size WxH] [--bitrate 8M] [--fps 30] [--cbr] [--no-audio]
 *   entropic-codec encode    --codec <name|mime> --size WxH [--fps 30] [--bitrate 8M] [--in-fmt nv12|i420] [--cbr] [--gop 2]
 *   entropic-codec decode    --codec <name|mime> --size WxH [--out-fmt nv12|i420] [--in-fmt annexb|framed] [--low-latency]
 */

#define DEFAULT_SOCK_PATH "/tmp/entropic/termux-va.sock"
#define DEFAULT_CAPS_PATH "/tmp/entropic/codecs.json"
#define RUNTIME_DIR_PREFIX "/tmp/entropic/"

#define EVA4_MAGIC_LE      0x34415645u /* "EVA4" in memory: 'E','V','A','4' */
#define EVA4_VERSION       4u

#define MODE_DECODE        0u
#define MODE_ENCODE        1u
#define MODE_TRANSCODE     2u
#define MODE_CAPS          3u

#define STATUS_OK          0u

#define FLAG_LOW_LATENCY   (1u << 0)
#define FLAG_MAX_SPEED     (1u << 1)
#define FLAG_OUT_I420      (1u << 2)
#define FLAG_IN_I420       (1u << 3)
#define FLAG_CBR           (1u << 4)
#define FLAG_COPY_AUDIO    (1u << 5)

#define CMD_SUBMIT         1u
#define CMD_POLL_OUT       2u
#define CMD_FLUSH          3u
#define CMD_EOS            4u
#define CMD_RECONFIG       5u
#define CMD_CLOSE          6u

#define CMD_FLAG_CODEC_CONFIG (1u << 0)
#define CMD_FLAG_KEYFRAME     (1u << 1)
#define CMD_FLAG_WAIT_OUTPUT  (1u << 2)
#define CMD_FLAG_REQUEST_IDR  (1u << 3)

#define RESP_FRAME_READY   0u
#define RESP_NEED_MORE     1u
#define RESP_EOS           2u
#define RESP_ACK           4u
#define RESP_PROGRESS      5u
#define RESP_ERROR         0xFFu

#define RESP_FLAG_CSD            (1u << 0)
#define RESP_FLAG_KEYFRAME       (1u << 1)
#define RESP_FLAG_INPUT_CONSUMED (1u << 3)
#define RESP_FLAG_EOS_TRAILING   (1u << 4)

#define CODEC_BY_MIME      255u

typedef struct __attribute__((packed)) {
    uint8_t  magic[4]; /* 'E','V','A','4' */
    uint32_t version;
    uint32_t mode;
    uint32_t codec_id;
    uint32_t width;
    uint32_t height;
    uint32_t fps;
    uint32_t bitrate;
    uint32_t flags;
    uint32_t sample_rate;
    uint32_t channels;
    uint32_t i_frame_interval;
    uint32_t mime_len;
    uint32_t csd_len;
    uint32_t src_path_len;
    uint32_t dst_path_len;
    uint32_t reserved;
} Eva4OpenReq;

typedef struct __attribute__((packed)) {
    uint32_t magic;
    uint32_t status;
    uint32_t in_slots;
    uint32_t out_slots;
    uint32_t in_slot_bytes;
    uint32_t out_slot_bytes;
    uint32_t in_base_offset;
    uint32_t out_base_offset;
    uint32_t is_hardware;
    uint32_t actual_width;
    uint32_t actual_height;
    uint32_t ring_name_len;
    uint32_t codec_name_len;
    uint32_t reserved;
} Eva4OpenResp;

typedef struct __attribute__((packed)) {
    uint32_t cmd;
    uint32_t in_slot;
    uint32_t out_slot;
    uint32_t byte_len;
    uint32_t flags;
    uint32_t timeout_us;
    int64_t  pts_us;
} Eva4Cmd;

typedef struct __attribute__((packed)) {
    uint32_t status;
    uint32_t out_slot;
    uint32_t byte_len;
    uint32_t flags;
    uint32_t width;
    uint32_t height;
    int64_t  pts_us;
} Eva4Resp;

typedef struct {
    int          sock_fd;
    int          ring_fd;
    uint8_t     *ring_map;
    size_t       ring_size;
    Eva4OpenResp info;
    char         codec_name[128];
} Eva4Session;

static int write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    while (len > 0) {
        ssize_t n = write(fd, p, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return -1;
        p += (size_t)n;
        len -= (size_t)n;
    }
    return 0;
}

static int read_all(int fd, void *buf, size_t len) {
    uint8_t *p = (uint8_t *)buf;
    while (len > 0) {
        ssize_t n = read(fd, p, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return -1;
        p += (size_t)n;
        len -= (size_t)n;
    }
    return 0;
}

/* Returns bytes read (0 on clean EOF before any byte, <len on partial EOF, -1 on error) */
static ssize_t read_exact_or_eof(int fd, void *buf, size_t len) {
    uint8_t *p = (uint8_t *)buf;
    size_t got = 0;
    while (got < len) {
        ssize_t n = read(fd, p + got, len - got);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) break;
        got += (size_t)n;
    }
    return (ssize_t)got;
}

static const char *get_sock_path(void) {
    const char *e = getenv("ENTROPIC_CODEC_SOCKET");
    if (e && e[0]) return e;
    e = getenv("TERMUX_VA_SOCKET");
    if (e && e[0]) return e;
    return DEFAULT_SOCK_PATH;
}

static int connect_va_socket(void) {
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    const char *path = get_sock_path();
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", path);
    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        int saved = errno;
        close(fd);
        errno = saved;
        return -1;
    }
    return fd;
}

static uint32_t parse_bitrate(const char *s) {
    if (!s || !s[0]) return 0;
    char *end = NULL;
    double v = strtod(s, &end);
    if (v <= 0.0) return 0;
    if (end && (*end == 'k' || *end == 'K')) v *= 1000.0;
    else if (end && (*end == 'm' || *end == 'M')) v *= 1000000.0;
    if (v > 120000000.0) v = 120000000.0;
    return (uint32_t)v;
}

static int parse_size(const char *s, uint32_t *w, uint32_t *h) {
    if (!s) return -1;
    unsigned int pw = 0, ph = 0;
    if (sscanf(s, "%ux%u", &pw, &ph) != 2 && sscanf(s, "%uX%u", &pw, &ph) != 2) return -1;
    if (pw < 64 || ph < 64 || pw > 4096 || ph > 4096) return -1;
    *w = pw;
    *h = ph;
    return 0;
}

static int is_audio_codec_name(const char *name) {
    if (!name) return 0;
    if (strncasecmp(name, "audio/", 6) == 0) return 1;
    static const char *const k_audio[] = {
        "aac", "opus", "flac", "mp3", "vorbis", "amr", "amrnb", "amr-nb",
        "amrwb", "amr-wb", "ac3", "ac-3", "eac3", "e-ac-3", "mp4a", "m4a", NULL
    };
    for (int i = 0; k_audio[i]; i++) {
        if (strcasecmp(name, k_audio[i]) == 0) return 1;
    }
    return 0;
}

static int open_eva4_session(
    Eva4Session *sess,
    uint32_t mode,
    const char *codec_name,
    uint32_t width,
    uint32_t height,
    uint32_t fps,
    uint32_t bitrate,
    uint32_t flags,
    uint32_t sample_rate,
    uint32_t channels,
    uint32_t gop,
    const char *src_path,
    const char *dst_path
) {
    memset(sess, 0, sizeof(*sess));
    sess->sock_fd = -1;
    sess->ring_fd = -1;

    int fd = connect_va_socket();
    if (fd < 0) {
        fprintf(stderr, "[entropic-codec] Cannot connect to %s: %s\n", get_sock_path(), strerror(errno));
        return -1;
    }
    sess->sock_fd = fd;

    Eva4OpenReq req;
    memset(&req, 0, sizeof(req));
    req.magic[0] = 'E'; req.magic[1] = 'V'; req.magic[2] = 'A'; req.magic[3] = '4';
    req.version          = EVA4_VERSION;
    req.mode             = mode;
    req.codec_id         = CODEC_BY_MIME;
    req.width            = width;
    req.height           = height;
    req.fps              = fps;
    req.bitrate          = bitrate;
    req.flags            = flags;
    req.sample_rate      = sample_rate;
    req.channels         = channels;
    req.i_frame_interval = gop;
    req.mime_len         = codec_name ? (uint32_t)strlen(codec_name) : 0u;
    req.src_path_len     = src_path ? (uint32_t)strlen(src_path) : 0u;
    req.dst_path_len     = dst_path ? (uint32_t)strlen(dst_path) : 0u;

    if (write_all(fd, &req, sizeof(req)) != 0 ||
        (req.mime_len > 0 && write_all(fd, codec_name, req.mime_len) != 0) ||
        (req.src_path_len > 0 && write_all(fd, src_path, req.src_path_len) != 0) ||
        (req.dst_path_len > 0 && write_all(fd, dst_path, req.dst_path_len) != 0)) {
        fprintf(stderr, "[entropic-codec] Handshake write failed\n");
        close(fd);
        sess->sock_fd = -1;
        return -1;
    }

    if (read_all(fd, &sess->info, sizeof(sess->info)) != 0 || sess->info.magic != EVA4_MAGIC_LE) {
        fprintf(stderr, "[entropic-codec] Handshake reply failed or invalid magic\n");
        close(fd);
        sess->sock_fd = -1;
        return -1;
    }

    char ring_name[256] = {0};
    if (sess->info.ring_name_len > 0) {
        size_t rn = sess->info.ring_name_len;
        if (rn >= sizeof(ring_name)) rn = sizeof(ring_name) - 1;
        if (read_all(fd, ring_name, rn) != 0) { close(fd); sess->sock_fd = -1; return -1; }
        for (size_t skip = rn; skip < sess->info.ring_name_len; skip++) {
            char d;
            if (read_all(fd, &d, 1) != 0) { close(fd); sess->sock_fd = -1; return -1; }
        }
    }
    if (sess->info.codec_name_len > 0) {
        size_t cn = sess->info.codec_name_len;
        if (cn >= sizeof(sess->codec_name)) cn = sizeof(sess->codec_name) - 1;
        if (read_all(fd, sess->codec_name, cn) != 0) { close(fd); sess->sock_fd = -1; return -1; }
        for (size_t skip = cn; skip < sess->info.codec_name_len; skip++) {
            char d;
            if (read_all(fd, &d, 1) != 0) { close(fd); sess->sock_fd = -1; return -1; }
        }
    }

    if (sess->info.status != STATUS_OK) {
        fprintf(stderr, "[entropic-codec] Host rejected session (status=%u) for codec=%s\n",
                sess->info.status, codec_name ? codec_name : "(none)");
        close(fd);
        sess->sock_fd = -1;
        return -1;
    }

    if (ring_name[0] && (mode == MODE_DECODE || mode == MODE_ENCODE)) {
        char ring_path[384];
        snprintf(ring_path, sizeof(ring_path), "%s%s", RUNTIME_DIR_PREFIX, ring_name);
        int rfd = open(ring_path, O_RDWR);
        if (rfd < 0) {
            fprintf(stderr, "[entropic-codec] Cannot open SHM ring %s: %s\n", ring_path, strerror(errno));
            close(fd);
            sess->sock_fd = -1;
            return -1;
        }
        size_t total = (size_t)sess->info.out_base_offset +
                       (size_t)sess->info.out_slots * (size_t)sess->info.out_slot_bytes;
        void *map = mmap(NULL, total, PROT_READ | PROT_WRITE, MAP_SHARED, rfd, 0);
        if (map == MAP_FAILED) {
            fprintf(stderr, "[entropic-codec] mmap(%zu) failed: %s\n", total, strerror(errno));
            close(rfd);
            close(fd);
            sess->sock_fd = -1;
            return -1;
        }
        sess->ring_fd = rfd;
        sess->ring_map = (uint8_t *)map;
        sess->ring_size = total;
    }
    return 0;
}

static void close_eva4_session(Eva4Session *sess, int send_close) {
    if (sess->sock_fd >= 0 && send_close) {
        Eva4Cmd cmd;
        Eva4Resp resp;
        memset(&cmd, 0, sizeof(cmd));
        cmd.cmd = CMD_CLOSE;
        if (write_all(sess->sock_fd, &cmd, sizeof(cmd)) == 0) {
            (void)read_all(sess->sock_fd, &resp, sizeof(resp));
        }
    }
    if (sess->ring_map && sess->ring_size > 0) munmap(sess->ring_map, sess->ring_size);
    if (sess->ring_fd >= 0) close(sess->ring_fd);
    if (sess->sock_fd >= 0) close(sess->sock_fd);
    sess->ring_map = NULL;
    sess->ring_fd = -1;
    sess->sock_fd = -1;
}

static uint8_t *in_slot_ptr(const Eva4Session *s, uint32_t slot) {
    return s->ring_map + (size_t)s->info.in_base_offset + (size_t)slot * (size_t)s->info.in_slot_bytes;
}

static const uint8_t *out_slot_ptr(const Eva4Session *s, uint32_t slot) {
    return s->ring_map + (size_t)s->info.out_base_offset + (size_t)slot * (size_t)s->info.out_slot_bytes;
}

/* ==================== SUBCOMMAND: CAPS ==================== */
static int cmd_caps(void) {
    const char *path = getenv("ENTROPIC_CODEC_CAPS");
    if (!path || !path[0]) path = DEFAULT_CAPS_PATH;
    FILE *fp = fopen(path, "rb");
    if (!fp) {
        fprintf(stderr, "[entropic-codec] Codec manifest not found at %s (is Android VA bridge enabled?)\n", path);
        return 1;
    }
    char buf[4096];
    size_t n;
    while ((n = fread(buf, 1, sizeof(buf), fp)) > 0) {
        (void)fwrite(buf, 1, n, stdout);
    }
    fclose(fp);
    return 0;
}

/* ==================== SUBCOMMAND: TRANSCODE ==================== */
static int cmd_transcode(int argc, char **argv) {
    const char *in_path = NULL;
    const char *out_path = NULL;
    const char *codec = "h264";
    uint32_t width = 0, height = 0, fps = 0, bitrate = 0, gop = 2;
    uint32_t flags = FLAG_MAX_SPEED | FLAG_COPY_AUDIO;

    for (int i = 0; i < argc; i++) {
        if ((strcmp(argv[i], "-i") == 0 || strcmp(argv[i], "--in") == 0) && i + 1 < argc) {
            in_path = argv[++i];
        } else if ((strcmp(argv[i], "-o") == 0 || strcmp(argv[i], "--out") == 0) && i + 1 < argc) {
            out_path = argv[++i];
        } else if ((strcmp(argv[i], "-c") == 0 || strcmp(argv[i], "--codec") == 0) && i + 1 < argc) {
            codec = argv[++i];
        } else if ((strcmp(argv[i], "-s") == 0 || strcmp(argv[i], "--size") == 0) && i + 1 < argc) {
            if (parse_size(argv[++i], &width, &height) != 0) {
                fprintf(stderr, "[entropic-codec] Invalid --size (use WxH, e.g. 1280x720)\n");
                return 2;
            }
        } else if ((strcmp(argv[i], "-b") == 0 || strcmp(argv[i], "--bitrate") == 0) && i + 1 < argc) {
            bitrate = parse_bitrate(argv[++i]);
        } else if (strcmp(argv[i], "--fps") == 0 && i + 1 < argc) {
            fps = (uint32_t)atoi(argv[++i]);
        } else if (strcmp(argv[i], "--gop") == 0 && i + 1 < argc) {
            gop = (uint32_t)atoi(argv[++i]);
        } else if (strcmp(argv[i], "--cbr") == 0) {
            flags |= FLAG_CBR;
        } else if (strcmp(argv[i], "--no-audio") == 0) {
            flags &= ~FLAG_COPY_AUDIO;
        }
    }

    if (!in_path || !out_path) {
        fprintf(stderr, "Usage: entropic-codec transcode -i <input> -o <output> [--codec h264|hevc|vp9|av1] [--size WxH] [--bitrate 8M] [--fps 30] [--cbr] [--no-audio]\n");
        return 2;
    }

    char abs_in[4096], abs_out[4096];
    const char *src_send = realpath(in_path, abs_in) ? abs_in : in_path;
    const char *dst_send = out_path;
    if (out_path[0] != '/') {
        char cwd[2048];
        if (getcwd(cwd, sizeof(cwd))) {
            snprintf(abs_out, sizeof(abs_out), "%s/%s", cwd, out_path);
            dst_send = abs_out;
        }
    }

    Eva4Session sess;
    if (open_eva4_session(&sess, MODE_TRANSCODE, codec, width, height, fps, bitrate, flags,
                          48000, 2, gop, src_send, dst_send) != 0) {
        return 1;
    }
    fprintf(stderr, "[entropic-codec] Android VPU transcode started: %s (%ux%u, hw=%u)\n",
            sess.codec_name, sess.info.actual_width, sess.info.actual_height, sess.info.is_hardware);

    int rc = 1;
    Eva4Resp resp;
    while (read_all(sess.sock_fd, &resp, sizeof(resp)) == 0) {
        if (resp.status == RESP_PROGRESS) {
            fprintf(stderr, "\r[entropic-codec] %3u%% | %u frames | %.1f fps   ",
                    resp.byte_len, resp.width, (double)resp.height / 10.0);
            fflush(stderr);
        } else if (resp.status == RESP_EOS) {
            fprintf(stderr, "\r[entropic-codec] 100%% | %u frames | %.1f fps — DONE -> %s\n",
                    resp.width, (double)resp.height / 10.0, dst_send);
            rc = 0;
            break;
        } else {
            fprintf(stderr, "\n[entropic-codec] Transcode failed (status=%u)\n", resp.status);
            rc = 1;
            break;
        }
    }
    close_eva4_session(&sess, 0);
    return rc;
}

/* ==================== SUBCOMMAND: ENCODE (RAW STDIN -> SHM -> BITSTREAM STDOUT) ==================== */
static int submit_and_drain_loop(Eva4Session *sess, uint32_t in_slot, uint32_t byte_len,
                                 uint32_t cmd_flags, int64_t pts_us, int out_fd) {
    uint32_t out_slot = 0;
    for (int retry = 0; retry < 128; retry++) {
        Eva4Cmd cmd;
        Eva4Resp resp;
        memset(&cmd, 0, sizeof(cmd));
        cmd.cmd        = CMD_SUBMIT;
        cmd.in_slot    = in_slot;
        cmd.out_slot   = out_slot;
        cmd.byte_len   = byte_len;
        cmd.flags      = cmd_flags;
        cmd.timeout_us = 0;
        cmd.pts_us     = pts_us;

        if (write_all(sess->sock_fd, &cmd, sizeof(cmd)) != 0 ||
            read_all(sess->sock_fd, &resp, sizeof(resp)) != 0) {
            return -1;
        }
        if (resp.status == RESP_FRAME_READY && resp.byte_len > 0) {
            if (write_all(out_fd, out_slot_ptr(sess, resp.out_slot), resp.byte_len) != 0) return -1;
            out_slot = (resp.out_slot + 1u) % sess->info.out_slots;
        } else if (resp.status == RESP_ERROR) {
            return -1;
        }
        if (resp.flags & RESP_FLAG_INPUT_CONSUMED) {
            return 0;
        }
    }
    return -1;
}

static int drain_eos(Eva4Session *sess, int64_t last_pts_us, int out_fd) {
    Eva4Cmd cmd;
    Eva4Resp resp;
    memset(&cmd, 0, sizeof(cmd));
    cmd.cmd        = CMD_EOS;
    cmd.out_slot   = 0;
    cmd.timeout_us = 50000;
    cmd.pts_us     = last_pts_us;

    if (write_all(sess->sock_fd, &cmd, sizeof(cmd)) != 0 ||
        read_all(sess->sock_fd, &resp, sizeof(resp)) != 0) {
        return -1;
    }
    if (resp.status == RESP_FRAME_READY && resp.byte_len > 0) {
        if (write_all(out_fd, out_slot_ptr(sess, resp.out_slot), resp.byte_len) != 0) return -1;
        if (resp.flags & RESP_FLAG_EOS_TRAILING) return 0;
    } else if (resp.status == RESP_EOS) {
        return 0;
    }

    uint32_t out_slot = 1u % sess->info.out_slots;
    int empty_polls = 0;
    while (empty_polls < 20) {
        memset(&cmd, 0, sizeof(cmd));
        cmd.cmd        = CMD_POLL_OUT;
        cmd.out_slot   = out_slot;
        cmd.timeout_us = 30000;
        if (write_all(sess->sock_fd, &cmd, sizeof(cmd)) != 0 ||
            read_all(sess->sock_fd, &resp, sizeof(resp)) != 0) {
            return -1;
        }
        if (resp.status == RESP_EOS) return 0;
        if (resp.status == RESP_FRAME_READY) {
            empty_polls = 0;
            if (resp.byte_len > 0 && write_all(out_fd, out_slot_ptr(sess, resp.out_slot), resp.byte_len) != 0) {
                return -1;
            }
            if (resp.flags & RESP_FLAG_EOS_TRAILING) return 0;
            out_slot = (resp.out_slot + 1u) % sess->info.out_slots;
        } else if (resp.status == RESP_NEED_MORE) {
            empty_polls++;
        } else {
            return -1;
        }
    }
    return 0;
}

static int cmd_encode(int argc, char **argv) {
    const char *codec = "h264";
    uint32_t width = 1920, height = 1080, fps = 30, bitrate = 0, gop = 2;
    uint32_t sample_rate = 48000, channels = 2;
    uint32_t flags = FLAG_MAX_SPEED;

    for (int i = 0; i < argc; i++) {
        if ((strcmp(argv[i], "-c") == 0 || strcmp(argv[i], "--codec") == 0) && i + 1 < argc) {
            codec = argv[++i];
        } else if ((strcmp(argv[i], "-s") == 0 || strcmp(argv[i], "--size") == 0) && i + 1 < argc) {
            if (parse_size(argv[++i], &width, &height) != 0) {
                fprintf(stderr, "[entropic-codec] Invalid --size WxH\n");
                return 2;
            }
        } else if (strcmp(argv[i], "--fps") == 0 && i + 1 < argc) {
            fps = (uint32_t)atoi(argv[++i]);
        } else if ((strcmp(argv[i], "-b") == 0 || strcmp(argv[i], "--bitrate") == 0) && i + 1 < argc) {
            bitrate = parse_bitrate(argv[++i]);
        } else if (strcmp(argv[i], "--gop") == 0 && i + 1 < argc) {
            gop = (uint32_t)atoi(argv[++i]);
        } else if (strcmp(argv[i], "--in-fmt") == 0 && i + 1 < argc) {
            const char *f = argv[++i];
            if (strcasecmp(f, "i420") == 0 || strcasecmp(f, "yuv420p") == 0) flags |= FLAG_IN_I420;
        } else if (strcmp(argv[i], "--cbr") == 0) {
            flags |= FLAG_CBR;
        } else if (strcmp(argv[i], "--sample-rate") == 0 && i + 1 < argc) {
            sample_rate = (uint32_t)atoi(argv[++i]);
        } else if (strcmp(argv[i], "--channels") == 0 && i + 1 < argc) {
            channels = (uint32_t)atoi(argv[++i]);
        }
    }

    int is_audio = is_audio_codec_name(codec);
    Eva4Session sess;
    if (open_eva4_session(&sess, MODE_ENCODE, codec, width, height, fps, bitrate, flags,
                          sample_rate, channels, gop, NULL, NULL) != 0) {
        return 1;
    }
    fprintf(stderr, "[entropic-codec] Encoding via %s (hw=%u)\n", sess.codec_name, sess.info.is_hardware);

    size_t chunk_bytes = is_audio ? (size_t)(channels * 2u * 1024u) : ((size_t)width * (size_t)height * 3u) / 2u;
    if (chunk_bytes > sess.info.in_slot_bytes) {
        fprintf(stderr, "[entropic-codec] Frame size %zu exceeds SHM slot %u\n", chunk_bytes, sess.info.in_slot_bytes);
        close_eva4_session(&sess, 1);
        return 1;
    }

    uint32_t in_slot = 0;
    int64_t frame_idx = 0;
    int rc = 0;
    for (;;) {
        uint8_t *dst = in_slot_ptr(&sess, in_slot);
        ssize_t got = read_exact_or_eof(STDIN_FILENO, dst, chunk_bytes);
        if (got < 0) { rc = 1; break; }
        if (got == 0) break;
        if (!is_audio && (size_t)got < chunk_bytes) break;

        int64_t pts_us = is_audio
            ? (frame_idx * 1024LL * 1000000LL) / (int64_t)sample_rate
            : (frame_idx * 1000000LL) / (int64_t)(fps > 0 ? fps : 30);

        if (submit_and_drain_loop(&sess, in_slot, (uint32_t)got, 0, pts_us, STDOUT_FILENO) != 0) {
            rc = 1;
            break;
        }
        in_slot = (in_slot + 1u) % sess.info.in_slots;
        frame_idx++;
    }

    if (rc == 0) {
        int64_t last_pts = is_audio
            ? (frame_idx * 1024LL * 1000000LL) / (int64_t)sample_rate
            : (frame_idx * 1000000LL) / (int64_t)(fps > 0 ? fps : 30);
        if (drain_eos(&sess, last_pts, STDOUT_FILENO) != 0) rc = 1;
    }

    close_eva4_session(&sess, 1);
    return rc;
}

/* ==================== SUBCOMMAND: DECODE (BITSTREAM STDIN -> SHM -> RAW STDOUT) ==================== */
static int find_start_code(const uint8_t *buf, size_t len, size_t from, size_t *sc_len_out) {
    for (size_t i = from; i + 3 <= len; i++) {
        if (buf[i] == 0 && buf[i + 1] == 0) {
            if (buf[i + 2] == 1) { *sc_len_out = 3; return (int)i; }
            if (i + 4 <= len && buf[i + 2] == 0 && buf[i + 3] == 1) { *sc_len_out = 4; return (int)i; }
        }
    }
    return -1;
}

static int is_hevc_codec_name(const char *name) {
    if (!name) return 0;
    return strcasecmp(name, "hevc") == 0 || strcasecmp(name, "h265") == 0 ||
           strcasecmp(name, "x265") == 0 || strcasecmp(name, "hvc1") == 0 ||
           strcasecmp(name, "hev1") == 0 || strcasecmp(name, "video/hevc") == 0;
}

static int is_h264_codec_name(const char *name) {
    if (!name) return 0;
    return strcasecmp(name, "h264") == 0 || strcasecmp(name, "avc") == 0 ||
           strcasecmp(name, "x264") == 0 || strcasecmp(name, "avc1") == 0 ||
           strcasecmp(name, "video/avc") == 0;
}

static void classify_annexb_nal(
    int codec_kind, /* 1 = H.264, 2 = HEVC, 0 = other */
    const uint8_t *nal,
    size_t nal_len,
    int *is_vcl,
    int *is_first_slice,
    int *is_au_prefix,
    int *is_csd
) {
    *is_vcl = 0;
    *is_first_slice = 0;
    *is_au_prefix = 0;
    *is_csd = 0;
    if (nal_len == 0) return;

    if (codec_kind == 2) {
        /* ITU-T H.265: 2-byte NAL header, first_slice_segment_in_pic_flag is MSB of byte 2 */
        uint8_t t = (uint8_t)((nal[0] >> 1) & 0x3Fu);
        if (t <= 31u) {
            *is_vcl = 1;
            if (nal_len >= 3 && (nal[2] & 0x80u) != 0) *is_first_slice = 1;
        } else if (t == 32u || t == 33u || t == 34u) {
            *is_csd = 1;
            *is_au_prefix = 1;
        } else if (t == 35u || t == 39u || (t >= 41u && t <= 44u) || (t >= 48u && t <= 55u)) {
            *is_au_prefix = 1;
        }
    } else if (codec_kind == 1) {
        /* ITU-T H.264: 1-byte NAL header, first_mb_in_slice==0 iff MSB of byte 1 is 1 (ue(0)='1') */
        uint8_t t = (uint8_t)(nal[0] & 0x1Fu);
        if (t >= 1u && t <= 5u) {
            *is_vcl = 1;
            if ((t == 1u || t == 2u || t == 5u) && nal_len >= 2 && (nal[1] & 0x80u) != 0) {
                *is_first_slice = 1;
            }
        } else if (t == 7u || t == 8u) {
            *is_csd = 1;
            *is_au_prefix = 1;
        } else if (t == 6u || t == 9u || (t >= 14u && t <= 18u)) {
            *is_au_prefix = 1;
        }
    } else {
        *is_vcl = 1;
        *is_first_slice = 1;
    }
}

static int cmd_decode(int argc, char **argv) {
    const char *codec = "h264";
    uint32_t width = 1920, height = 1080, fps = 30;
    uint32_t sample_rate = 48000, channels = 2;
    uint32_t flags = 0;
    int framed_mode = 0;

    for (int i = 0; i < argc; i++) {
        if ((strcmp(argv[i], "-c") == 0 || strcmp(argv[i], "--codec") == 0) && i + 1 < argc) {
            codec = argv[++i];
        } else if ((strcmp(argv[i], "-s") == 0 || strcmp(argv[i], "--size") == 0) && i + 1 < argc) {
            if (parse_size(argv[++i], &width, &height) != 0) {
                fprintf(stderr, "[entropic-codec] Invalid --size WxH\n");
                return 2;
            }
        } else if (strcmp(argv[i], "--out-fmt") == 0 && i + 1 < argc) {
            const char *f = argv[++i];
            if (strcasecmp(f, "i420") == 0 || strcasecmp(f, "yuv420p") == 0) flags |= FLAG_OUT_I420;
        } else if (strcmp(argv[i], "--in-fmt") == 0 && i + 1 < argc) {
            if (strcasecmp(argv[++i], "framed") == 0) framed_mode = 1;
        } else if (strcmp(argv[i], "--low-latency") == 0) {
            flags |= FLAG_LOW_LATENCY;
        } else if (strcmp(argv[i], "--max-speed") == 0) {
            flags |= FLAG_MAX_SPEED;
        } else if (strcmp(argv[i], "--fps") == 0 && i + 1 < argc) {
            fps = (uint32_t)atoi(argv[++i]);
        } else if (strcmp(argv[i], "--sample-rate") == 0 && i + 1 < argc) {
            sample_rate = (uint32_t)atoi(argv[++i]);
        } else if (strcmp(argv[i], "--channels") == 0 && i + 1 < argc) {
            channels = (uint32_t)atoi(argv[++i]);
        }
    }

    Eva4Session sess;
    if (open_eva4_session(&sess, MODE_DECODE, codec, width, height, fps, 0, flags,
                          sample_rate, channels, 0, NULL, NULL) != 0) {
        return 1;
    }
    fprintf(stderr, "[entropic-codec] Decoding via %s (hw=%u)\n", sess.codec_name, sess.info.is_hardware);

    int rc = 0;
    uint32_t in_slot = 0;
    int64_t pkt_idx = 0;

    if (framed_mode || is_audio_codec_name(codec)) {
        /* Length-prefixed packet mode: [uint32_t len LE][int64_t pts_us LE][len bytes] */
        for (;;) {
            struct __attribute__((packed)) { uint32_t len; int64_t pts; } hdr;
            ssize_t got = read_exact_or_eof(STDIN_FILENO, &hdr, sizeof(hdr));
            if (got == 0) break;
            if (got != (ssize_t)sizeof(hdr)) { rc = 1; break; }
            if (hdr.len > sess.info.in_slot_bytes) { rc = 1; break; }
            if (hdr.len > 0 && read_all(STDIN_FILENO, in_slot_ptr(&sess, in_slot), hdr.len) != 0) {
                rc = 1; break;
            }
            if (submit_and_drain_loop(&sess, in_slot, hdr.len, 0, hdr.pts, STDOUT_FILENO) != 0) {
                rc = 1; break;
            }
            in_slot = (in_slot + 1u) % sess.info.in_slots;
            pkt_idx++;
        }
    } else {
        /*
         * Smart Annex-B Access Unit framer: groups multi-slice pictures (e.g. Qualcomm
         * 2-slice HEVC frames) into 1 complete Access Unit per queueInputBuffer(), and
         * coalesces initial VPS+SPS+PPS parameter sets into 1 CODEC_CONFIG packet.
         */
        int codec_kind = is_hevc_codec_name(codec) ? 2 : (is_h264_codec_name(codec) ? 1 : 0);
        size_t cap = 2 * 1024 * 1024;
        uint8_t *buf = (uint8_t *)malloc(cap);
        uint8_t *au_buf = (uint8_t *)malloc(sess.info.in_slot_bytes);
        if (!buf || !au_buf) {
            free(buf);
            free(au_buf);
            close_eva4_session(&sess, 1);
            return 1;
        }
        size_t filled = 0;
        size_t au_len = 0;
        int au_has_vcl = 0;
        int au_only_csd = 1;
        int sent_initial_csd = 0;
        int eof = 0;
        int need_more = 0;

        while (!eof || filled > 0) {
            if (!eof && (filled < cap / 2 || need_more)) {
                ssize_t n = read(STDIN_FILENO, buf + filled, cap - filled);
                if (n < 0) {
                    if (errno == EINTR) continue;
                    rc = 1; break;
                }
                if (n == 0) eof = 1;
                else filled += (size_t)n;
                need_more = 0;
            }

            size_t sc1_len = 0;
            int pos1 = find_start_code(buf, filled, 0, &sc1_len);
            if (pos1 < 0) {
                if (eof) break;
                filled = 0;
                need_more = 1;
                continue;
            }
            if (pos1 > 0) {
                memmove(buf, buf + pos1, filled - (size_t)pos1);
                filled -= (size_t)pos1;
                pos1 = 0;
            }

            size_t sc2_len = 0;
            int pos2 = find_start_code(buf, filled, sc1_len, &sc2_len);
            if (pos2 < 0) {
                if (!eof) {
                    if (filled == cap) {
                        size_t ncap = cap * 2;
                        if (ncap > sess.info.in_slot_bytes) ncap = sess.info.in_slot_bytes;
                        if (ncap <= cap) { rc = 1; break; }
                        uint8_t *nb = (uint8_t *)realloc(buf, ncap);
                        if (!nb) { rc = 1; break; }
                        buf = nb;
                        cap = ncap;
                    }
                    need_more = 1;
                    continue;
                }
                pos2 = (int)filled;
            }

            size_t nal_bytes = (size_t)pos2;
            const uint8_t *nal_hdr = (nal_bytes > sc1_len) ? (buf + sc1_len) : NULL;
            size_t nal_pay_len = (nal_bytes > sc1_len) ? (nal_bytes - sc1_len) : 0;

            int is_vcl = 0, is_first_slice = 0, is_au_prefix = 0, is_csd = 0;
            if (nal_hdr) {
                classify_annexb_nal(codec_kind, nal_hdr, nal_pay_len,
                                    &is_vcl, &is_first_slice, &is_au_prefix, &is_csd);
            }

            /* Flush completed Access Unit when a new picture or AU-prefix NAL arrives */
            int flush_now = 0;
            uint32_t flush_flags = 0;
            if (au_len > 0 && au_has_vcl && (is_au_prefix || is_first_slice)) {
                flush_now = 1;
            } else if (au_len > 0 && !au_has_vcl && au_only_csd && !sent_initial_csd && is_vcl) {
                flush_now = 1;
                flush_flags = CMD_FLAG_CODEC_CONFIG;
            } else if (au_len > 0 && au_len + nal_bytes > sess.info.in_slot_bytes) {
                flush_now = 1;
            }

            if (flush_now) {
                memcpy(in_slot_ptr(&sess, in_slot), au_buf, au_len);
                int64_t pts_us = (flush_flags & CMD_FLAG_CODEC_CONFIG)
                    ? 0LL
                    : (pkt_idx * 1000000LL) / (int64_t)(fps > 0 ? fps : 30);
                if (submit_and_drain_loop(&sess, in_slot, (uint32_t)au_len, flush_flags, pts_us, STDOUT_FILENO) != 0) {
                    rc = 1; break;
                }
                in_slot = (in_slot + 1u) % sess.info.in_slots;
                if (flush_flags & CMD_FLAG_CODEC_CONFIG) sent_initial_csd = 1;
                else pkt_idx++;
                au_len = 0;
                au_has_vcl = 0;
                au_only_csd = 1;
            }

            size_t append_bytes = nal_bytes;
            if (au_len + append_bytes > sess.info.in_slot_bytes) {
                append_bytes = sess.info.in_slot_bytes - au_len;
            }
            if (append_bytes > 0) {
                memcpy(au_buf + au_len, buf, append_bytes);
                au_len += append_bytes;
                if (is_vcl) au_has_vcl = 1;
                if (!is_csd) au_only_csd = 0;
            }

            memmove(buf, buf + pos2, filled - (size_t)pos2);
            filled -= (size_t)pos2;
        }

        /* Flush trailing Access Unit at EOF */
        if (rc == 0 && au_len > 0) {
            uint32_t flush_flags = (!au_has_vcl && au_only_csd) ? CMD_FLAG_CODEC_CONFIG : 0u;
            memcpy(in_slot_ptr(&sess, in_slot), au_buf, au_len);
            int64_t pts_us = (flush_flags & CMD_FLAG_CODEC_CONFIG)
                ? 0LL
                : (pkt_idx * 1000000LL) / (int64_t)(fps > 0 ? fps : 30);
            if (submit_and_drain_loop(&sess, in_slot, (uint32_t)au_len, flush_flags, pts_us, STDOUT_FILENO) != 0) {
                rc = 1;
            } else if (!(flush_flags & CMD_FLAG_CODEC_CONFIG)) {
                pkt_idx++;
            }
        }
        free(au_buf);
        free(buf);
    }

    if (rc == 0) {
        if (drain_eos(&sess, (pkt_idx * 1000000LL) / (int64_t)(fps > 0 ? fps : 30), STDOUT_FILENO) != 0) {
            rc = 1;
        }
    }
    close_eva4_session(&sess, 1);
    return rc;
}

static void print_usage(void) {
    fprintf(stderr,
        "entropic-codec — Android Native Hardware VPU Bridge (v4 SHM)\n"
        "Usage:\n"
        "  entropic-codec caps\n"
        "  entropic-codec transcode -i <in> -o <out> [--codec h264|hevc|vp9|av1|vp8|mpeg4] [--size WxH] [--bitrate 8M] [--fps 30] [--cbr] [--no-audio]\n"
        "  entropic-codec encode    --codec <name|mime> --size WxH [--fps 30] [--bitrate 8M] [--in-fmt nv12|i420] [--cbr] [--gop 2]\n"
        "  entropic-codec decode    --codec <name|mime> --size WxH [--out-fmt nv12|i420] [--in-fmt annexb|framed] [--low-latency]\n");
}

int main(int argc, char **argv) {
    if (argc < 2) {
        print_usage();
        return 2;
    }
    if (strcmp(argv[1], "caps") == 0)      return cmd_caps();
    if (strcmp(argv[1], "transcode") == 0) return cmd_transcode(argc - 2, argv + 2);
    if (strcmp(argv[1], "encode") == 0)    return cmd_encode(argc - 2, argv + 2);
    if (strcmp(argv[1], "decode") == 0)    return cmd_decode(argc - 2, argv + 2);
    print_usage();
    return 2;
}
