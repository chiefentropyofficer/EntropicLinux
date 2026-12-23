#!/bin/sh
set -eu

export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
export HOME="/home/${ENTROPIC_USER:-entropic}"
export USER="${ENTROPIC_USER:-entropic}"
export SHELL="/bin/bash"

if [ -f /etc/entropic/profile.conf ]; then
    . /etc/entropic/profile.conf
fi

if [ -f /etc/profile.d/entropic-hw.sh ]; then
    . /etc/profile.d/entropic-hw.sh
fi

DE_FLAVOR="${ENTROPIC_DE:-xfce}"
LAUNCH_MODE="${ENTROPIC_LAUNCH_MODE:-desktop}"
PERF_CORES="${ENTROPIC_PERF_CORES:-}"
DISP_W="${ENTROPIC_DISPLAY_WIDTH:-1280}"
DISP_H="${ENTROPIC_DISPLAY_HEIGHT:-720}"
DISP_DPI="${ENTROPIC_DPI:-120}"
TARGET_FPS="${ENTROPIC_TARGET_FPS:-60}"

run_pinned() {
    if [ "${ENTROPIC_PIN_PERF_CORES:-1}" = "1" ] && [ -n "$PERF_CORES" ] && command -v taskset >/dev/null 2>&1; then
        exec taskset -c "$PERF_CORES" "$@"
    fi
    exec "$@"
}

if [ "$LAUNCH_MODE" = "headless_web" ]; then
    printf '[ENTROPIC:WEB] Starting Zero-X11 Hardware WebView mode on 127.0.0.1\n'
    HAS_TTYD=0
    HAS_CODE=0
    command -v ttyd >/dev/null 2>&1 && HAS_TTYD=1
    command -v code-server >/dev/null 2>&1 && HAS_CODE=1
    if [ "$HAS_CODE" = "1" ] && [ "$HAS_TTYD" = "1" ]; then
        code-server --bind-addr 127.0.0.1:8080 --auth none &
        run_pinned ttyd -W -p 7681 -i 127.0.0.1 /bin/bash
    elif [ "$HAS_TTYD" = "1" ]; then
        run_pinned ttyd -W -p 7681 -i 127.0.0.1 /bin/bash
    elif [ "$HAS_CODE" = "1" ]; then
        run_pinned code-server --bind-addr 127.0.0.1:8080 --auth none
    fi
    printf '[ENTROPIC:WEB] Install ttyd or code-server inside this distro to serve http://127.0.0.1:7681\n'
    while true; do sleep 3600; done
fi

if [ "$LAUNCH_MODE" = "offload" ]; then
    printf '[ENTROPIC:OFFLOAD] Thin-Client Offload container active (/sdcard mounted).\n'
    while true; do sleep 3600; done
fi

# 1. Lazy idempotent bootstrap for Xvfb + entropic-presentd v2 (no rootfs reinstall required)
PRESENTD_BIN="/usr/local/bin/entropic-presentd"
PRESENTD_SRC="/tmp/entropic/entropic-presentd.c"
PRESENTD_VER="/usr/local/share/entropic-presentd.ver"
SRC_HASH=""
if [ -f "$PRESENTD_SRC" ]; then
    SRC_HASH="$(cksum "$PRESENTD_SRC" | awk '{print $1"-"$2}')"
fi
NEED_BUILD=0
if ! command -v Xvfb >/dev/null 2>&1 || [ ! -x "$PRESENTD_BIN" ]; then
    NEED_BUILD=1
elif [ -n "$SRC_HASH" ] && [ "$(cat "$PRESENTD_VER" 2>/dev/null || true)" != "$SRC_HASH" ]; then
    NEED_BUILD=1
fi

if [ "$NEED_BUILD" = "1" ]; then
    printf '[ENTROPIC:DISPLAY] Preparing headless Xvfb + entropic-presentd v2...\n'
    NEED_APT=0
    for pkg in xvfb gcc libx11-dev libxext-dev libxdamage-dev libxfixes-dev libxtst-dev libxrandr-dev; do
        if ! dpkg -s "$pkg" >/dev/null 2>&1; then
            NEED_APT=1
            break
        fi
    done
    if [ "$NEED_APT" = "1" ]; then
        export DEBIAN_FRONTEND=noninteractive
        apt-get update -y || true
        apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
            xvfb gcc libc6-dev libx11-dev libxext-dev libxdamage-dev libxfixes-dev libxtst-dev libxrandr-dev
    fi
    if [ -f "$PRESENTD_SRC" ]; then
        BUILD_LOCK="/tmp/entropic/.presentd-build.lock"
        LOCK_WAIT=0
        while ! mkdir "$BUILD_LOCK" 2>/dev/null; do
            sleep 0.2
            LOCK_WAIT=$((LOCK_WAIT + 1))
            if [ "$LOCK_WAIT" -ge 150 ]; then
                rmdir "$BUILD_LOCK" 2>/dev/null || true
                break
            fi
        done
        if [ ! -x "$PRESENTD_BIN" ] || [ "$(cat "$PRESENTD_VER" 2>/dev/null || true)" != "$SRC_HASH" ]; then
            TMP_OUT="${PRESENTD_BIN}.tmp.$$"
            gcc -O2 -Wall -Wextra "$PRESENTD_SRC" -o "$TMP_OUT" \
                -lX11 -lXext -lXdamage -lXfixes -lXtst -lXrandr
            mv -f "$TMP_OUT" "$PRESENTD_BIN"
            chmod 0755 "$PRESENTD_BIN"
            mkdir -p /usr/local/share
            printf '%s\n' "$SRC_HASH" > "$PRESENTD_VER"
            printf '[ENTROPIC:DISPLAY] Compiled %s cleanly (hash=%s)\n' "$PRESENTD_BIN" "$SRC_HASH"
        fi
        rmdir "$BUILD_LOCK" 2>/dev/null || true
    else
        printf '[ENTROPIC:DISPLAY:ERR] Missing %s\n' "$PRESENTD_SRC"
        exit 1
    fi
fi

# 1a. Compile rootless SysV SHM -> /dev/shm direct-arena shim (/usr/local/lib/libentropic_shm.so)
SHM_SO="/usr/local/lib/libentropic_shm.so"
SHM_SRC="/tmp/entropic/entropic-shm-shim.c"
SHM_VER="/usr/local/share/entropic-shm.ver"
if [ -f "$SHM_SRC" ] && command -v gcc >/dev/null 2>&1; then
    SHM_HASH="$(cksum "$SHM_SRC" | awk '{print $1"-"$2}')"
    if [ ! -f "$SHM_SO" ] || [ "$(cat "$SHM_VER" 2>/dev/null || true)" != "$SHM_HASH" ]; then
        SLOCK="/tmp/entropic/.shm-build.lock"
        SW=0
        while ! mkdir "$SLOCK" 2>/dev/null; do
            sleep 0.2; SW=$((SW + 1))
            [ "$SW" -ge 100 ] && { rmdir "$SLOCK" 2>/dev/null || true; break; }
        done
        if [ ! -f "$SHM_SO" ] || [ "$(cat "$SHM_VER" 2>/dev/null || true)" != "$SHM_HASH" ]; then
            mkdir -p /usr/local/lib /usr/local/share
            if gcc -O2 -shared -fPIC -Wall -Wextra "$SHM_SRC" -o "${SHM_SO}.tmp.$$" -lpthread 2>/tmp/entropic/shm-build.log; then
                mv -f "${SHM_SO}.tmp.$$" "$SHM_SO"
                chmod 0755 "$SHM_SO"
                printf '%s\n' "$SHM_HASH" > "$SHM_VER"
                printf '[ENTROPIC:SHM] Compiled %s cleanly (hash=%s)\n' "$SHM_SO" "$SHM_HASH"
            else
                rm -f "${SHM_SO}.tmp.$$" 2>/dev/null || true
                printf '[ENTROPIC:SHM:WARN] SHM shim compile failed (continuing without MIT-SHM shim):\n'
                cat /tmp/entropic/shm-build.log 2>/dev/null | head -n 12 || true
            fi
        fi
        rmdir "$SLOCK" 2>/dev/null || true
    fi
fi

# 1b. Compile rootless V4L2 LD_PRELOAD shim (/usr/local/lib/libentropic_v4l2.so) + entropic-cam CLI
V4L2_SO="/usr/local/lib/libentropic_v4l2.so"
V4L2_SRC="/tmp/entropic/entropic-v4l2-shim.c"
V4L2_VER="/usr/local/share/entropic-v4l2.ver"
if [ -f "$V4L2_SRC" ] && command -v gcc >/dev/null 2>&1; then
    V4L2_HASH="$(cksum "$V4L2_SRC" | awk '{print $1"-"$2}')"
    if [ ! -f "$V4L2_SO" ] || [ "$(cat "$V4L2_VER" 2>/dev/null || true)" != "$V4L2_HASH" ]; then
        VLOCK="/tmp/entropic/.v4l2-build.lock"
        VW=0
        while ! mkdir "$VLOCK" 2>/dev/null; do
            sleep 0.2; VW=$((VW + 1))
            [ "$VW" -ge 100 ] && { rmdir "$VLOCK" 2>/dev/null || true; break; }
        done
        if [ ! -f "$V4L2_SO" ] || [ "$(cat "$V4L2_VER" 2>/dev/null || true)" != "$V4L2_HASH" ]; then
            mkdir -p /usr/local/lib /usr/local/share
            if gcc -O2 -shared -fPIC -Wall -Wextra "$V4L2_SRC" -o "${V4L2_SO}.tmp.$$" -ldl -lpthread 2>/tmp/entropic/v4l2-build.log; then
                mv -f "${V4L2_SO}.tmp.$$" "$V4L2_SO"
                chmod 0755 "$V4L2_SO"
                printf '%s\n' "$V4L2_HASH" > "$V4L2_VER"
                printf '[ENTROPIC:CAM] Compiled %s cleanly (hash=%s)\n' "$V4L2_SO" "$V4L2_HASH"
            else
                rm -f "${V4L2_SO}.tmp.$$" 2>/dev/null || true
                printf '[ENTROPIC:CAM:WARN] V4L2 shim compile warning (desktop continues):\n'
                cat /tmp/entropic/v4l2-build.log 2>/dev/null | head -n 12 || true
            fi
        fi
        rmdir "$VLOCK" 2>/dev/null || true
    fi
fi

cat << 'ECAMEOF' > /usr/local/bin/entropic-cam
#!/bin/sh
CFG="/tmp/entropic/cam.cfg"
case "${1:-status}" in
    front|back|off)
        printf '%s\n' "$1" > "$CFG"
        printf 'Entropic camera lens set to: %s\n' "$1"
        ;;
    status)
        printf 'Lens: %s\n' "$(cat "$CFG" 2>/dev/null || echo front)"
        printf 'Node: '; ls -l /dev/video0 2>&1 || true
        printf 'Shim: '; ls -l /usr/local/lib/libentropic_v4l2.so 2>&1 || true
        printf 'Sock: '; ls -l /tmp/entropic/cam.sock 2>&1 || true
        printf 'Ring: '; ls -l /tmp/entropic/cam.ring 2>&1 || true
        ;;
    *)
        printf 'Usage: entropic-cam [front|back|off|status]\n'
        ;;
esac
ECAMEOF
chmod 0755 /usr/local/bin/entropic-cam 2>/dev/null || true

cat << 'EWIFIEOF' > /usr/local/bin/entropic-wifi
#!/usr/bin/env python3
import socket, sys
cmd = 'wifi ' + (' '.join(sys.argv[1:]) if len(sys.argv) > 1 else 'status')
s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
s.settimeout(5.0)
try:
    s.connect('/tmp/entropic/radio.sock')
    s.sendall((cmd + '\n').encode('utf-8'))
    out = []
    while True:
        chunk = s.recv(4096)
        if not chunk: break
        out.append(chunk.decode('utf-8', 'replace'))
    print(''.join(out), end='')
except Exception as e:
    print(f'entropic-wifi error: {e}', file=sys.stderr)
    sys.exit(1)
finally:
    s.close()
EWIFIEOF
chmod 0755 /usr/local/bin/entropic-wifi 2>/dev/null || true

cat << 'EBTEOF' > /usr/local/bin/entropic-bt
#!/usr/bin/env python3
import socket, sys
cmd = 'bt ' + (' '.join(sys.argv[1:]) if len(sys.argv) > 1 else 'status')
s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
s.settimeout(5.0)
try:
    s.connect('/tmp/entropic/radio.sock')
    s.sendall((cmd + '\n').encode('utf-8'))
    out = []
    while True:
        chunk = s.recv(4096)
        if not chunk: break
        out.append(chunk.decode('utf-8', 'replace'))
    print(''.join(out), end='')
except Exception as e:
    print(f'entropic-bt error: {e}', file=sys.stderr)
    sys.exit(1)
finally:
    s.close()
EBTEOF
chmod 0755 /usr/local/bin/entropic-bt 2>/dev/null || true

# 2. Start headless Xvfb :0 with zero-disk unlinked RAM arena + MIT-SHM direct shim
mkdir -p /tmp/.X11-unix /tmp/entropic /dev/shm
chmod 1777 /tmp/.X11-unix /tmp/entropic /dev/shm 2>/dev/null || true
rm -f /tmp/.X0-lock /tmp/.X11-unix/X0 \
      /tmp/entropic/Xvfb_screen0 /dev/shm/Xvfb_screen0 \
      /tmp/entropic/entropic-fb.ring /tmp/entropic/entropic-display.sock \
      /tmp/entropic/entropic-dmabuf.sock /tmp/entropic/entropic-display.hdr \
      /tmp/entropic/session.pids /tmp/entropic/shutdown.flag \
      /tmp/entropic/.presentd-build.lock /tmp/entropic/.shm-build.lock /tmp/entropic/.v4l2-build.lock \
      /dev/shm/.entropic_sysv_v2 /dev/shm/entropic_seg_* 2>/dev/null || true

FB_DIR="/dev/shm"
if [ ! -d "$FB_DIR" ] || [ ! -w "$FB_DIR" ]; then
    FB_DIR="/tmp/entropic"
fi
XWD_PATH="${FB_DIR}/Xvfb_screen0"

if [ -f "$SHM_SO" ]; then
    LD_PRELOAD="$SHM_SO" Xvfb :0 -screen 0 "${DISP_W}x${DISP_H}x24+32" -fbdir "$FB_DIR" -ac -nolisten tcp -noreset \
        +extension MIT-SHM +extension GLX +extension RANDR +extension DAMAGE +extension XFIXES +extension XTEST \
        >/tmp/entropic/xvfb.log 2>&1 &
else
    Xvfb :0 -screen 0 "${DISP_W}x${DISP_H}x24+32" -fbdir "$FB_DIR" -ac -nolisten tcp -noreset \
        +extension MIT-SHM +extension GLX +extension RANDR +extension DAMAGE +extension XFIXES +extension XTEST \
        >/tmp/entropic/xvfb.log 2>&1 &
fi
XVFB_PID=$!

WAIT_I=0
while [ "$WAIT_I" -lt 60 ]; do
    if ! kill -0 "$XVFB_PID" 2>/dev/null; then
        printf '[ENTROPIC:DISPLAY:ERR] Xvfb exited early:\n'
        cat /tmp/entropic/xvfb.log 2>/dev/null || true
        exit 1
    fi
    if [ -S /tmp/.X11-unix/X0 ] && [ -s "$XWD_PATH" ]; then
        break
    fi
    sleep 0.1
    WAIT_I=$((WAIT_I + 1))
done
if [ ! -S /tmp/.X11-unix/X0 ] || [ ! -s "$XWD_PATH" ]; then
    printf '[ENTROPIC:DISPLAY:ERR] Xvfb socket or %s did not appear.\n' "$XWD_PATH"
    cat /tmp/entropic/xvfb.log 2>/dev/null || true
    exit 1
fi
printf '[ENTROPIC:DISPLAY] Xvfb :0 alive (%sx%s, arena=%s, mit_shm=%s)\n' \
    "$DISP_W" "$DISP_H" "$XWD_PATH" "$([ -f "$SHM_SO" ] && echo 1 || echo 0)"

# 3. Start entropic-presentd v2 (unlinks XWD immediately -> zero UFS writeback, SCM_RIGHTS fd handoff, VSync-paced)
"$PRESENTD_BIN" :0 "$XWD_PATH" /tmp/entropic/entropic-display.sock "$TARGET_FPS" \
    >/tmp/entropic/presentd.log 2>&1 &
PRESENTD_PID=$!

DESKTOP_PID=""
write_session_pids() {
    {
        printf '%s\n' "$$"
        [ -n "${XVFB_PID:-}" ] && printf '%s\n' "$XVFB_PID"
        [ -n "${PRESENTD_PID:-}" ] && printf '%s\n' "$PRESENTD_PID"
        [ -n "${DESKTOP_PID:-}" ] && printf '%s\n' "$DESKTOP_PID"
    } > /tmp/entropic/session.pids 2>/dev/null || true
}
write_session_pids

cleanup_display() {
    trap - EXIT INT TERM
    [ -n "${DESKTOP_PID:-}" ] && kill -TERM "$DESKTOP_PID" 2>/dev/null || true
    [ -n "${PRESENTD_PID:-}" ] && kill -TERM "$PRESENTD_PID" 2>/dev/null || true
    [ -n "${XVFB_PID:-}" ] && kill -TERM "$XVFB_PID" 2>/dev/null || true
    sleep 0.3
    [ -n "${PRESENTD_PID:-}" ] && kill -0 "$PRESENTD_PID" 2>/dev/null && kill -KILL "$PRESENTD_PID" 2>/dev/null || true
    [ -n "${XVFB_PID:-}" ] && kill -0 "$XVFB_PID" 2>/dev/null && kill -KILL "$XVFB_PID" 2>/dev/null || true
    sync 2>/dev/null || true
    rm -f /tmp/.X0-lock /tmp/.X11-unix/X0 \
          /tmp/entropic/Xvfb_screen0 /dev/shm/Xvfb_screen0 \
          /tmp/entropic/entropic-fb.ring /tmp/entropic/entropic-display.sock \
          /tmp/entropic/entropic-dmabuf.sock /tmp/entropic/entropic-display.hdr \
          /tmp/entropic/session.pids \
          /dev/shm/.entropic_sysv_v2 /dev/shm/entropic_seg_* 2>/dev/null || true
    if [ -f /tmp/entropic/shutdown.flag ]; then
        rm -f /tmp/entropic/shutdown.flag 2>/dev/null || true
        exit 0
    fi
}
trap cleanup_display EXIT INT TERM

# 4. Xvfb GPU Gate: Turnip+Zink is Rung 1 (sysmem+gmem dynamic, mailbox WSI, zero-socket-copy MIT-SHM)
export DISPLAY=":0"
export QT_X11_NO_MITSHM=0
export GDK_BACKEND=x11
if [ "${ENTROPIC_SAFE_GRAPHICS:-0}" != "1" ]; then
    export LIBGL_DRI3_DISABLE=1
    export MESA_VK_WSI_DEBUG="${MESA_VK_WSI_DEBUG:-sw}"
    export MESA_VK_WSI_PRESENT_MODE="${MESA_VK_WSI_PRESENT_MODE:-mailbox}"
    if [ "${ENTROPIC_ACTIVE_PIPE:-}" = "freedreno" ]; then
        GLX_OUT="$(glxinfo -B 2>&1 || true)"
        GLX_REND="$(printf '%s\n' "$GLX_OUT" | grep -i 'OpenGL renderer string' | head -n 1 || true)"
        printf '[ENTROPIC:GPU:GATE] Freedreno check -> %s\n' "${GLX_REND:-no-glx-renderer}"
        if ! printf '%s' "$GLX_REND" | grep -qiE 'freedreno|adreno|fd[5678]|zink'; then
            printf '[ENTROPIC:GPU:GATE] Freedreno X11 visual unavailable on Xvfb; promoting to Turnip+Zink on KGSL vault\n'
            export MESA_LOADER_DRIVER_OVERRIDE=zink
            export GALLIUM_DRIVER=zink
            export TU_DEBUG="${TU_DEBUG:-noconform}"
            export ZINK_DESCRIPTORS="${ZINK_DESCRIPTORS:-lazy}"
            if [ -z "${VK_ICD_FILENAMES:-}" ]; then
                for icd in /opt/entropic/gpu/usr/share/vulkan/icd.d/*freedreno*.json /opt/entropic/gpu/usr/share/vulkan/icd.d/*turnip*.json /opt/entropic/gpu/usr/share/vulkan/icd.d/*.json; do
                    if [ -f "$icd" ]; then
                        export VK_ICD_FILENAMES="$icd"
                        export VK_DRIVER_FILES="$icd"
                        break
                    fi
                done
            fi
        fi
    else
        printf '[ENTROPIC:GPU:GATE] Active pipe=%s target=%sHz (mailbox WSI + MIT-SHM)\n' \
            "${ENTROPIC_ACTIVE_PIPE:-unknown}" "$TARGET_FPS"
    fi
fi

# 5. Verify entropic-presentd v2 display socket came online
WAIT_P=0
while [ "$WAIT_P" -lt 40 ]; do
    if ! kill -0 "$PRESENTD_PID" 2>/dev/null; then
        printf '[ENTROPIC:DISPLAY:ERR] entropic-presentd exited early:\n'
        cat /tmp/entropic/presentd.log 2>/dev/null || true
        exit 1
    fi
    if [ -S /tmp/entropic/entropic-display.sock ]; then
        break
    fi
    sleep 0.05
    WAIT_P=$((WAIT_P + 1))
done
if kill -0 "$PRESENTD_PID" 2>/dev/null && [ -S /tmp/entropic/entropic-display.sock ]; then
    cat /tmp/entropic/presentd.log 2>/dev/null | head -n 12 || true
else
    printf '[ENTROPIC:DISPLAY:ERR] entropic-presentd failed to open display socket:\n'
    cat /tmp/entropic/presentd.log 2>/dev/null || true
    exit 1
fi

# 6. Launch D-Bus + Desktop Environment with MIT-SHM & V4L2 shims preloaded
if [ -z "${DBUS_SESSION_BUS_ADDRESS:-}" ]; then
    eval "$(dbus-launch --sh-syntax)"
    export DBUS_SESSION_BUS_ADDRESS
fi

if [ -n "$DISP_DPI" ] && command -v xrdb >/dev/null 2>&1; then
    printf 'Xft.dpi: %s\n' "$DISP_DPI" | xrdb -merge 2>/dev/null || true
fi

case "$DE_FLAVOR" in
    xfce) SESSION_CMD="startxfce4" ;;
    lxqt) SESSION_CMD="startlxqt" ;;
    mate) SESSION_CMD="mate-session" ;;
    *)    SESSION_CMD="startxfce4" ;;
esac
if ! command -v "$SESSION_CMD" >/dev/null 2>&1; then
    for cand in startxfce4 startlxqt mate-session; do
        if command -v "$cand" >/dev/null 2>&1; then
            SESSION_CMD="$cand"
            break
        fi
    done
fi

PRELOAD_CHAIN=""
if [ -f "$SHM_SO" ]; then
    PRELOAD_CHAIN="$SHM_SO"
    printf '[ENTROPIC:SHM] Zero-socket-copy MIT-SHM LD_PRELOAD active\n'
fi
if [ -f /usr/local/lib/libentropic_v4l2.so ]; then
    if [ -n "$PRELOAD_CHAIN" ]; then
        PRELOAD_CHAIN="${PRELOAD_CHAIN}:/usr/local/lib/libentropic_v4l2.so"
    else
        PRELOAD_CHAIN="/usr/local/lib/libentropic_v4l2.so"
    fi
    printf '[ENTROPIC:CAM] /dev/video0 V4L2 LD_PRELOAD active for desktop session\n'
fi
if [ -n "$PRELOAD_CHAIN" ]; then
    if [ -n "${LD_PRELOAD:-}" ]; then
        export LD_PRELOAD="${PRELOAD_CHAIN}:${LD_PRELOAD}"
    else
        export LD_PRELOAD="$PRELOAD_CHAIN"
    fi
fi

printf '[ENTROPIC:DESKTOP] Starting %s on DISPLAY=%s (HWC target=%sHz)\n' "$SESSION_CMD" "$DISPLAY" "$TARGET_FPS"
set +e
if [ "${ENTROPIC_PIN_PERF_CORES:-1}" = "1" ] && [ -n "$PERF_CORES" ] && command -v taskset >/dev/null 2>&1; then
    taskset -c "$PERF_CORES" $SESSION_CMD &
else
    $SESSION_CMD &
fi
DESKTOP_PID=$!
write_session_pids
wait "$DESKTOP_PID"
WAIT_RC=$?
set -e
if [ -f /tmp/entropic/shutdown.flag ]; then exit 0; fi
exit "$WAIT_RC"
