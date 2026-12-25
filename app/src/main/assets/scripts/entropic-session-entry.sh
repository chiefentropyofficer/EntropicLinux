#!/bin/sh
set -eu

export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
export HOME="/home/${ENTROPIC_USER:-entropic}"
export USER="${ENTROPIC_USER:-entropic}"
export SHELL="/bin/bash"

_ENV_GUI_TIER="${ENTROPIC_GUI_TIER:-}"
_ENV_GUI_WM_SAFE="${ENTROPIC_GUI_WM_SAFE:-}"

if [ -f /etc/entropic/profile.conf ]; then
    . /etc/entropic/profile.conf
fi

if [ -f /etc/profile.d/entropic-hw.sh ]; then
    . /etc/profile.d/entropic-hw.sh
fi

if [ -f /etc/profile.d/entropic-browser.sh ]; then
    . /etc/profile.d/entropic-browser.sh
fi

[ -n "$_ENV_GUI_TIER" ] && export ENTROPIC_GUI_TIER="$_ENV_GUI_TIER"
[ -n "$_ENV_GUI_WM_SAFE" ] && export ENTROPIC_GUI_WM_SAFE="$_ENV_GUI_WM_SAFE"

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

# 0. Arm Plato's Cave multi-init shadow suite & detect libc (musl vs glibc)
if [ -d /tmp/entropic/init-adapters ]; then
    [ -f /tmp/entropic/init-adapters/init-adapter-common.sh ] && sh /tmp/entropic/init-adapters/init-adapter-common.sh || true
    case "${ENTROPIC_DISTRO_ID:-}" in
        alpine_arm64|gentoo_openrc)
            [ -f /tmp/entropic/init-adapters/init-adapter-openrc.sh ] && sh /tmp/entropic/init-adapters/init-adapter-openrc.sh || true
            ;;
        void_glibc|void_musl)
            [ -f /tmp/entropic/init-adapters/init-adapter-runit.sh ] && sh /tmp/entropic/init-adapters/init-adapter-runit.sh || true
            ;;
        devuan_excalibur)
            [ -f /tmp/entropic/init-adapters/init-adapter-sysv.sh ] && sh /tmp/entropic/init-adapters/init-adapter-sysv.sh || true
            ;;
        chimera_arm64)
            [ -f /tmp/entropic/init-adapters/init-adapter-dinit.sh ] && sh /tmp/entropic/init-adapters/init-adapter-dinit.sh || true
            ;;
        *)
            [ -f /tmp/entropic/init-adapters/init-adapter-systemd.sh ] && sh /tmp/entropic/init-adapters/init-adapter-systemd.sh || true
            ;;
    esac
elif [ -f /tmp/entropic/entropic-systemd-shadow.sh ] && [ ! -x /usr/local/bin/systemctl ]; then
    sh /tmp/entropic/entropic-systemd-shadow.sh || true
fi
mkdir -p /run/systemd/system /run/systemd/entropic-units /run/entropic-init/units /run/dbus 2>/dev/null || true

# Self-heal /etc/asound.conf (48kHz S16_LE stereo plug conduit) & /etc/profile.d/entropic-hw.sh for existing rootfs
cat << 'EASOUNDEOF' > /etc/asound.conf 2>/dev/null || true
pcm.entropic_fifo {
    type file
    slave.pcm "null"
    file "/tmp/entropic/audio.pcm"
    format "raw"
}
pcm.!default {
    type plug
    slave {
        pcm "entropic_fifo"
        format S16_LE
        rate 48000
        channels 2
    }
}
ctl.!default {
    type null
}
EASOUNDEOF

mkdir -p /etc/profile.d 2>/dev/null || true
cat << 'EHWEOF' > /etc/profile.d/entropic-hw.sh 2>/dev/null || true
export DISPLAY="${DISPLAY:-:0}"
export XDG_CACHE_HOME="/var/tmp/entropic-cache"
mkdir -p "$XDG_CACHE_HOME" 2>/dev/null || true

if [ -f /tmp/entropic/display.env ]; then
    . /tmp/entropic/display.env
fi

if [ "${ENTROPIC_DISPLAY_DRIVER:-}" = "wayland_dmabuf" ] || [ "${ENTROPIC_DISPLAY_DRIVER:-}" = "wayland_shm" ]; then
    if [ -S /tmp/entropic/wayland-0 ]; then
        export XDG_RUNTIME_DIR="/tmp/entropic"
        export WAYLAND_DISPLAY="wayland-0"
        export XDG_SESSION_TYPE="wayland"
        export GDK_BACKEND="wayland,x11"
        export QT_QPA_PLATFORM="wayland;xcb"
        export SDL_VIDEODRIVER="wayland,x11"
        unset LIBGL_DRI3_DISABLE QT_XCB_GL_INTEGRATION __GLX_VENDOR_LIBRARY_NAME SDL_VIDEO_X11_FORCE_EGL
        if [ "${ENTROPIC_DISPLAY_DRIVER:-}" = "wayland_dmabuf" ]; then
            unset MESA_VK_WSI_DEBUG
        else
            export MESA_VK_WSI_DEBUG="sw"
        fi
    else
        export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp/entropic/runtime}"
        export GDK_BACKEND="x11"
    fi
else
    export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp/entropic/runtime}"
    export GDK_BACKEND="x11"
    export QT_X11_NO_MITSHM=0
    if [ "${ENTROPIC_SAFE_GRAPHICS:-0}" != "1" ]; then
        unset LIBGL_ALWAYS_SOFTWARE QT_QUICK_BACKEND GDK_GL GSK_RENDERER
        export LIBGL_DRI3_DISABLE=1
        export SDL_VIDEO_X11_FORCE_EGL=1
        export MESA_VK_WSI_DEBUG="${MESA_VK_WSI_DEBUG:-sw}"
        if [ -f /tmp/entropic/egl_vendor.d/50_mesa.json ] && [ -f /usr/local/lib/libEGL_entropic.so ]; then
            export __EGL_VENDOR_LIBRARY_DIRS="/tmp/entropic/egl_vendor.d"
            if [ -f /usr/local/lib/libGLX_entropic.so.0 ]; then
                export __GLX_VENDOR_LIBRARY_NAME="entropic"
                case ":${LD_LIBRARY_PATH:-}:" in
                    *:/usr/local/lib:*) ;;
                    *) export LD_LIBRARY_PATH="${LD_LIBRARY_PATH:+${LD_LIBRARY_PATH}:}/usr/local/lib" ;;
                esac
            fi
        fi
        if [ -f /tmp/entropic/vk_layers/VkLayer_entropic_vram.json ]; then
            export VK_ADD_LAYER_PATH="/tmp/entropic/vk_layers"
        fi
        if [ -f /tmp/entropic/qt-gl.env ]; then
            . /tmp/entropic/qt-gl.env
        else
            export QT_XCB_GL_INTEGRATION=xcb_egl
        fi
    else
        unset LD_LIBRARY_PATH LIBGL_DRIVERS_PATH __EGL_VENDOR_LIBRARY_DIRS __GLX_VENDOR_LIBRARY_NAME VK_ICD_FILENAMES VK_DRIVER_FILES VK_ADD_LAYER_PATH
        unset ENABLE_ENTROPIC_VRAM MESA_LOADER_DRIVER_OVERRIDE MESA_VK_WSI_DEBUG TU_DEBUG FD_DEV_FEATURES ZINK_DESCRIPTORS QT_XCB_GL_INTEGRATION SDL_VIDEO_X11_FORCE_EGL
        export LIBGL_ALWAYS_SOFTWARE=1
        export GALLIUM_DRIVER=llvmpipe
        export GSK_RENDERER=cairo
        export QT_QUICK_BACKEND=software
    fi
fi

mkdir -p "$XDG_RUNTIME_DIR" 2>/dev/null || true
chmod 0700 "$XDG_RUNTIME_DIR" 2>/dev/null || true

_ent_has_va=0
if [ "${ENTROPIC_VAAPI_ENABLE:-1}" = "1" ]; then
    for _vd in /opt/entropic/gpu/usr/lib/aarch64-linux-gnu/dri /opt/entropic/gpu/usr/lib/dri /usr/lib/aarch64-linux-gnu/dri /usr/lib/dri; do
        if [ -f "${_vd}/termuxva_drv_video.so" ]; then
            _ent_has_va=1
            break
        fi
    done
fi
if [ "${ENTROPIC_VAAPI_ENABLE:-1}" = "1" ]; then
    export ENTROPIC_CODEC_SOCKET=/tmp/entropic/termux-va.sock
    export ENTROPIC_CODEC_CAPS=/tmp/entropic/codecs.json
fi
if [ "$_ent_has_va" = "1" ]; then
    export LIBVA_DRIVER_NAME=termuxva
    export TERMUX_VA_BRIDGE=1
    export TERMUX_VA_SOCKET=/tmp/entropic/termux-va.sock
    export GST_VAAPI_ALL_DRIVERS=1
    export GST_PLUGIN_FEATURE_RANK="vah264dec:MAX,vahevcdec:MAX,vavp9dec:MAX,vah264enc:MAX,vahevcenc:MAX,vaapidecodebin:MAX"
else
    unset LIBVA_DRIVER_NAME TERMUX_VA_BRIDGE GST_VAAPI_ALL_DRIVERS GST_PLUGIN_FEATURE_RANK
fi

export SDL_AUDIODRIVER=alsa
export AUDIODEV=default
export PULSE_AUTOSPAWN=0
export PIPEWIRE_RUNTIME_DIR="/nonexistent"
export MESA_VK_WSI_PRESENT_MODE="${MESA_VK_WSI_PRESENT_MODE:-fifo}"

if [ -f /usr/local/lib/libentropic_shm.so ]; then
    case ":${LD_PRELOAD:-}:" in
        *:/usr/local/lib/libentropic_shm.so:*) ;;
        *) export LD_PRELOAD="/usr/local/lib/libentropic_shm.so${LD_PRELOAD:+:${LD_PRELOAD}}" ;;
    esac
fi
EHWEOF
chmod 0644 /etc/profile.d/entropic-hw.sh 2>/dev/null || true
if [ -f /etc/bash.bashrc ] && ! grep -qs '/etc/profile.d/entropic-hw.sh' /etc/bash.bashrc 2>/dev/null; then
    printf '\n[ -f /etc/profile.d/entropic-hw.sh ] && . /etc/profile.d/entropic-hw.sh\n' >> /etc/bash.bashrc 2>/dev/null || true
fi
if [ -f /etc/profile.d/entropic-hw.sh ]; then
    . /etc/profile.d/entropic-hw.sh
    [ -n "$_ENV_GUI_TIER" ] && export ENTROPIC_GUI_TIER="$_ENV_GUI_TIER"
    [ -n "$_ENV_GUI_WM_SAFE" ] && export ENTROPIC_GUI_WM_SAFE="$_ENV_GUI_WM_SAFE"
fi

# Re-bind display geometry AFTER fresh display.env is sourced; enforce even 8px alignment & HWC-safe ceiling
DISP_W="${ENTROPIC_DISPLAY_WIDTH:-1280}"
DISP_H="${ENTROPIC_DISPLAY_HEIGHT:-720}"
DISP_DPI="${ENTROPIC_DPI:-120}"
TARGET_FPS="${ENTROPIC_TARGET_FPS:-60}"
case "$DISP_W" in ''|*[!0-9]*) DISP_W=1280 ;; esac
case "$DISP_H" in ''|*[!0-9]*) DISP_H=720 ;; esac
[ "$DISP_W" -lt 640 ] && DISP_W=640
[ "$DISP_H" -lt 480 ] && DISP_H=480
if [ "$DISP_W" -gt 2560 ]; then
    DISP_H=$(( (DISP_H * 2560) / DISP_W ))
    DISP_W=2560
fi
if [ "$DISP_H" -gt 2560 ]; then
    DISP_W=$(( (DISP_W * 2560) / DISP_H ))
    DISP_H=2560
fi
DISP_W=$(( (DISP_W / 8) * 8 ))
DISP_H=$(( (DISP_H / 8) * 8 ))
export ENTROPIC_DISPLAY_WIDTH="$DISP_W"
export ENTROPIC_DISPLAY_HEIGHT="$DISP_H"

# Composite compiler + libc ABI signature so rolling-release glibc/musl/gcc upgrades invalidate stale .so/.bin caches
entropic_cc_abi_sig() {
    _cc="$1"
    _cv="$("$_cc" --version 2>/dev/null | head -n1 | cksum | awk '{print $1}')"
    _lv="$(ldd --version 2>&1 | head -n1 | cksum | awk '{print $1}')"
    printf '%s-%s' "${_cv:-0}" "${_lv:-0}"
}

# Future-proof stale build-lock reaper: flush locks BEFORE any entropic_lock_acquire call
# (fixes 967f52e/b76903d ordering bug where rmdir ran at line ~1315 after all acquires).
_ENT_BUILD_LOCKS="/tmp/entropic/.presentd-build.lock /tmp/entropic/.wl-presentd-build.lock /tmp/entropic/.shm-build.lock /tmp/entropic/.v4l2-build.lock /tmp/entropic/.egl-present-build.lock /tmp/entropic/.glx-bridge-build.lock /tmp/entropic/.codec-build.lock /tmp/entropic/.codec-shim-build.lock /tmp/entropic/.vk-vram-build.lock"
_ENT_ENTRY_SIG="$(cksum "$0" 2>/dev/null | awk '{print $1"-"$2}' || echo 'unknown')"
_ENT_STAMP_FILE="/tmp/entropic/.entry-align.stamp"
_ENT_PREV_SIG="$(cat "$_ENT_STAMP_FILE" 2>/dev/null || true)"
if [ "$_ENT_PREV_SIG" != "$_ENT_ENTRY_SIG" ]; then
    printf '[ENTROPIC:FLUSH] New build detected (%s -> %s); flushing stale build locks & re-aligning guest shims (user data untouched)...\n' "${_ENT_PREV_SIG:-none}" "$_ENT_ENTRY_SIG"
    for _ld in $_ENT_BUILD_LOCKS; do
        rm -f "${_ld}/pid" 2>/dev/null || true
        rmdir "$_ld" 2>/dev/null || true
    done
    printf '%s\n' "$_ENT_ENTRY_SIG" > "$_ENT_STAMP_FILE" 2>/dev/null || true
fi

entropic_lock_acquire() {
    _lpath="$1"
    _lmax="${2:-40}"
    _lw=0
    # Reap lock immediately if owner PID file points to a dead process
    if [ -d "$_lpath" ] && [ -f "${_lpath}/pid" ]; then
        _lpid="$(cat "${_lpath}/pid" 2>/dev/null || true)"
        if [ -n "$_lpid" ] && ! kill -0 "$_lpid" 2>/dev/null; then
            printf '[ENTROPIC:LOCK] Reaping stale lock %s (dead pid=%s)\n' "$_lpath" "$_lpid"
            rm -f "${_lpath}/pid" 2>/dev/null || true
            rmdir "$_lpath" 2>/dev/null || true
        fi
    fi
    while ! mkdir "$_lpath" 2>/dev/null; do
        sleep 0.2
        _lw=$((_lw + 1))
        if [ "$_lw" -ge "$_lmax" ]; then
            printf '[ENTROPIC:LOCK] Force-releasing timed-out lock %s after %d retries\n' "$_lpath" "$_lmax"
            rm -f "${_lpath}/pid" 2>/dev/null || true
            rmdir "$_lpath" 2>/dev/null || true
            break
        fi
    done
    [ -d "$_lpath" ] && printf '%s\n' "$$" > "${_lpath}/pid" 2>/dev/null || true
}

# 0a. Per-hydrant native-libc build of libVkLayer_entropic_vram.so (exact glibc/musl ABI parity)
VK_LAYER_SO="/usr/local/lib/libVkLayer_entropic_vram.so"
VK_LAYER_SRC="/tmp/entropic/entropic-vk-vram-layer.c"
VK_LAYER_VER="/usr/local/share/entropic-vk-vram.ver"
if [ -f "$VK_LAYER_SRC" ]; then
    mkdir -p /usr/local/lib /usr/local/share /tmp/entropic/vk_layers 2>/dev/null || true
    _CC=""
    command -v gcc >/dev/null 2>&1 && _CC="gcc"
    [ -z "$_CC" ] && command -v clang >/dev/null 2>&1 && _CC="clang"
    [ -z "$_CC" ] && command -v cc >/dev/null 2>&1 && _CC="cc"
    if [ -n "$_CC" ]; then
        VK_LAYER_HASH="$(cksum "$VK_LAYER_SRC" | awk '{print $1"-"$2}')-$(entropic_cc_abi_sig "$_CC")"
        if [ ! -f "$VK_LAYER_SO" ] || [ "$(cat "$VK_LAYER_VER" 2>/dev/null || true)" != "$VK_LAYER_HASH" ]; then
            entropic_lock_acquire "/tmp/entropic/.vk-vram-build.lock" 100
            if [ ! -f "$VK_LAYER_SO" ] || [ "$(cat "$VK_LAYER_VER" 2>/dev/null || true)" != "$VK_LAYER_HASH" ]; then
                env -u LD_LIBRARY_PATH -u LD_PRELOAD "$_CC" -shared -fPIC -O2 "$VK_LAYER_SRC" -o "${VK_LAYER_SO}.tmp.$$" -ldl -lpthread 2>/dev/null \
                    && mv -f "${VK_LAYER_SO}.tmp.$$" "$VK_LAYER_SO" \
                    && chmod 0755 "$VK_LAYER_SO" \
                    && printf '%s\n' "$VK_LAYER_HASH" > "$VK_LAYER_VER" \
                    || rm -f "${VK_LAYER_SO}.tmp.$$"
            fi
            rm -f "/tmp/entropic/.vk-vram-build.lock/pid" 2>/dev/null || true; rmdir "/tmp/entropic/.vk-vram-build.lock" 2>/dev/null || true
        fi
    fi
    if [ -f "$VK_LAYER_SO" ]; then
        cat << 'VKLJSON' > /tmp/entropic/vk_layers/VkLayer_entropic_vram.json
{
  "file_format_version": "1.0.0",
  "layer": {
    "name": "VK_LAYER_ENTROPIC_vram",
    "type": "GLOBAL",
    "library_path": "/usr/local/lib/libVkLayer_entropic_vram.so",
    "api_version": "1.3.268",
    "implementation_version": "1",
    "description": "EntropicLinux UMA VRAM Budget & Memory Pressure Layer",
    "enable_environment": { "ENABLE_ENTROPIC_VRAM": "1" },
    "disable_environment": { "DISABLE_ENTROPIC_VRAM": "1" }
  }
}
VKLJSON
        export VK_ADD_LAYER_PATH="/tmp/entropic/vk_layers"
    fi
fi

# Preventive process compaction when Android Phantom Process monitoring is active
if [ "${ENTROPIC_COMPACT_PROCS:-0}" = "1" ]; then
    export NO_AT_BRIDGE=1
    export GVFS_DISABLE_FUSE=1
fi

IS_MUSL=0
if [ -e /lib/ld-musl-aarch64.so.1 ] || (ldd --version 2>&1 | grep -qi musl); then
    IS_MUSL=1
    # Guard: musl binaries cannot dlopen glibc GPU vaults; prefer native musl Mesa ICDs.
    case ":${LD_LIBRARY_PATH:-}:" in
        *:/opt/entropic/gpu*) unset LD_LIBRARY_PATH ;;
    esac
    case "${VK_ICD_FILENAMES:-}" in
        /opt/entropic/gpu*) unset VK_ICD_FILENAMES VK_DRIVER_FILES ;;
    esac
    if [ -z "${VK_ICD_FILENAMES:-}" ]; then
        for micd in /usr/share/vulkan/icd.d/*freedreno*.json /usr/share/vulkan/icd.d/*turnip*.json; do
            if [ -f "$micd" ]; then
                export VK_ICD_FILENAMES="$micd"
                export VK_DRIVER_FILES="$micd"
                break
            fi
        done
    fi
fi

# 0b. Native Wayland Compositor & Stacking Desktop Lane (entropic-wl-presentd -> unified libentropic_hwc.so)
if [ "${ENTROPIC_DISPLAY_DRIVER:-}" = "wayland_dmabuf" ] || [ "${ENTROPIC_DISPLAY_DRIVER:-}" = "wayland_shm" ]; then
    printf '[ENTROPIC:WAYLAND] Unified Wayland->HWC Compositor lane active (%s) — zero Xvfb, DPU cursor_sc enabled\n' "$ENTROPIC_DISPLAY_DRIVER"
    export XDG_RUNTIME_DIR="/tmp/entropic"
    export WAYLAND_DISPLAY="wayland-0"
    export XDG_SESSION_TYPE="wayland"
    export GDK_BACKEND="wayland,x11"
    export QT_QPA_PLATFORM="wayland;xcb"
    export MOZ_ENABLE_WAYLAND=1
    export ELECTRON_OZONE_PLATFORM_HINT="wayland"
    export SDL_VIDEODRIVER="wayland,x11"
    unset LIBGL_DRI3_DISABLE QT_XCB_GL_INTEGRATION
    if [ "${ENTROPIC_DISPLAY_DRIVER:-}" = "wayland_dmabuf" ]; then
        unset MESA_VK_WSI_DEBUG
        WL_MODE_FLAG="--dmabuf"
    else
        export MESA_VK_WSI_DEBUG="sw"
        WL_MODE_FLAG="--shm"
    fi
    export GVFS_DISABLE_FUSE=1
    export GIO_USE_VOLUME_MONITOR=unix
    export GIO_USE_VFS=local
    export NO_AT_BRIDGE="${NO_AT_BRIDGE:-1}"
    export GTK_A11Y="${GTK_A11Y:-none}"
    export GTK_USE_PORTAL=0
    export PULSE_AUTOSPAWN=0
    export PIPEWIRE_RUNTIME_DIR="/nonexistent"
    mkdir -p "$XDG_RUNTIME_DIR" "${HOME}/.config" "${HOME}/.cache" "${HOME}/.local/share" 2>/dev/null || true

    # Locate C compiler (install minimal gcc only if completely absent and compositor not yet built)
    _WL_CC=""
    command -v gcc >/dev/null 2>&1 && _WL_CC="gcc"
    [ -z "$_WL_CC" ] && command -v clang >/dev/null 2>&1 && _WL_CC="clang"
    [ -z "$_WL_CC" ] && command -v cc >/dev/null 2>&1 && _WL_CC="cc"
    WL_COMP_BIN="/usr/local/bin/entropic-wl-presentd"
    WL_COMP_SRC="/tmp/entropic/entropic-wl-presentd.c"
    WL_COMP_VER="/usr/local/share/entropic-wl-presentd.ver"
    if [ -z "$_WL_CC" ] && [ ! -x "$WL_COMP_BIN" ]; then
        if command -v apt-get >/dev/null 2>&1; then
            export DEBIAN_FRONTEND=noninteractive
            apt-get update -y >/dev/null 2>&1 || true
            apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends gcc libc6-dev >/dev/null 2>&1 || true
        elif command -v apk >/dev/null 2>&1; then
            apk add --no-cache gcc musl-dev >/dev/null 2>&1 || true
        elif command -v pacman >/dev/null 2>&1; then
            pacman -Sy --noconfirm --needed gcc >/dev/null 2>&1 || true
        fi
        command -v gcc >/dev/null 2>&1 && _WL_CC="gcc"
        [ -z "$_WL_CC" ] && command -v clang >/dev/null 2>&1 && _WL_CC="clang"
        [ -z "$_WL_CC" ] && command -v cc >/dev/null 2>&1 && _WL_CC="cc"
    fi

    if [ -n "$_WL_CC" ]; then
        mkdir -p /usr/local/bin /usr/local/lib /usr/local/share 2>/dev/null || true
        _WL_ABI="$(entropic_cc_abi_sig "$_WL_CC")"
        if [ -f "$WL_COMP_SRC" ]; then
            _WL_CH="$(cksum "$WL_COMP_SRC" | awk '{print $1"-"$2}')-${_WL_ABI}"
            if [ ! -x "$WL_COMP_BIN" ] || [ "$(cat "$WL_COMP_VER" 2>/dev/null || true)" != "$_WL_CH" ]; then
                entropic_lock_acquire "/tmp/entropic/.wl-presentd-build.lock" 150
                if [ ! -x "$WL_COMP_BIN" ] || [ "$(cat "$WL_COMP_VER" 2>/dev/null || true)" != "$_WL_CH" ]; then
                    printf '[ENTROPIC:WAYLAND] Compiling entropic-wl-presentd (pure C11, zero external -dev deps)...\n'
                    if env -u LD_LIBRARY_PATH -u LD_PRELOAD "$_WL_CC" -O2 -Wall -Wextra "$WL_COMP_SRC" \
                        -o "${WL_COMP_BIN}.tmp.$$" -lm -lpthread >/tmp/entropic/wl-build.log 2>&1; then
                        mv -f "${WL_COMP_BIN}.tmp.$$" "$WL_COMP_BIN"
                        chmod 0755 "$WL_COMP_BIN"
                        printf '%s\n' "$_WL_CH" > "$WL_COMP_VER"
                    else
                        printf '[ENTROPIC:WAYLAND:WARN] entropic-wl-presentd compile failed (see wl-build.log)\n'
                        rm -f "${WL_COMP_BIN}.tmp.$$" 2>/dev/null || true
                    fi
                fi
                rm -f "/tmp/entropic/.wl-presentd-build.lock/pid" 2>/dev/null || true; rmdir "/tmp/entropic/.wl-presentd-build.lock" 2>/dev/null || true
            fi
        fi
        if [ -f /tmp/entropic/entropic-shm-shim.c ]; then
            _WL_SHM_H="$(cksum /tmp/entropic/entropic-shm-shim.c | awk '{print $1"-"$2}')-${_WL_ABI}"
            if [ ! -f /usr/local/lib/libentropic_shm.so ] || [ "$(cat /usr/local/share/entropic-shm.ver 2>/dev/null || true)" != "$_WL_SHM_H" ]; then
                entropic_lock_acquire "/tmp/entropic/.shm-build.lock" 100
                if [ ! -f /usr/local/lib/libentropic_shm.so ] || [ "$(cat /usr/local/share/entropic-shm.ver 2>/dev/null || true)" != "$_WL_SHM_H" ]; then
                    env -u LD_LIBRARY_PATH -u LD_PRELOAD "$_WL_CC" -O2 -shared -fPIC /tmp/entropic/entropic-shm-shim.c \
                        -o /usr/local/lib/libentropic_shm.so.tmp.$$ -ldl -lpthread 2>/dev/null \
                        && mv -f /usr/local/lib/libentropic_shm.so.tmp.$$ /usr/local/lib/libentropic_shm.so \
                        && chmod 0755 /usr/local/lib/libentropic_shm.so \
                        && printf '%s\n' "$_WL_SHM_H" > /usr/local/share/entropic-shm.ver \
                        || rm -f /usr/local/lib/libentropic_shm.so.tmp.$$ 2>/dev/null || true
                fi
                rm -f "/tmp/entropic/.shm-build.lock/pid" 2>/dev/null || true; rmdir "/tmp/entropic/.shm-build.lock" 2>/dev/null || true
            fi
        fi
        if [ -f /tmp/entropic/entropic-v4l2-shim.c ]; then
            _WL_V4L_H="$(cksum /tmp/entropic/entropic-v4l2-shim.c | awk '{print $1"-"$2}')-${_WL_ABI}"
            if [ ! -f /usr/local/lib/libentropic_v4l2.so ] || [ "$(cat /usr/local/share/entropic-v4l2.ver 2>/dev/null || true)" != "$_WL_V4L_H" ]; then
                entropic_lock_acquire "/tmp/entropic/.v4l2-build.lock" 100
                if [ ! -f /usr/local/lib/libentropic_v4l2.so ] || [ "$(cat /usr/local/share/entropic-v4l2.ver 2>/dev/null || true)" != "$_WL_V4L_H" ]; then
                    env -u LD_LIBRARY_PATH -u LD_PRELOAD "$_WL_CC" -O2 -shared -fPIC /tmp/entropic/entropic-v4l2-shim.c \
                        -o /usr/local/lib/libentropic_v4l2.so.tmp.$$ -ldl -lpthread 2>/dev/null \
                        && mv -f /usr/local/lib/libentropic_v4l2.so.tmp.$$ /usr/local/lib/libentropic_v4l2.so \
                        && chmod 0755 /usr/local/lib/libentropic_v4l2.so \
                        && printf '%s\n' "$_WL_V4L_H" > /usr/local/share/entropic-v4l2.ver \
                        || rm -f /usr/local/lib/libentropic_v4l2.so.tmp.$$ 2>/dev/null || true
                fi
                rm -f "/tmp/entropic/.v4l2-build.lock/pid" 2>/dev/null || true; rmdir "/tmp/entropic/.v4l2-build.lock" 2>/dev/null || true
            fi
        fi
        if [ -f /tmp/entropic/entropic-codec.c ]; then
            _WL_CODEC_H="$(cksum /tmp/entropic/entropic-codec.c | awk '{print $1"-"$2}')-${_WL_ABI}"
            if [ ! -x /usr/local/bin/entropic-codec ] || [ "$(cat /usr/local/share/entropic-codec.ver 2>/dev/null || true)" != "$_WL_CODEC_H" ]; then
                entropic_lock_acquire "/tmp/entropic/.codec-build.lock" 100
                if [ ! -x /usr/local/bin/entropic-codec ] || [ "$(cat /usr/local/share/entropic-codec.ver 2>/dev/null || true)" != "$_WL_CODEC_H" ]; then
                    mkdir -p /usr/local/bin /usr/local/share
                    env -u LD_LIBRARY_PATH -u LD_PRELOAD "$_WL_CC" -O2 /tmp/entropic/entropic-codec.c \
                        -o /usr/local/bin/entropic-codec.tmp.$$ 2>/dev/null \
                        && mv -f /usr/local/bin/entropic-codec.tmp.$$ /usr/local/bin/entropic-codec \
                        && chmod 0755 /usr/local/bin/entropic-codec \
                        && printf '%s\n' "$_WL_CODEC_H" > /usr/local/share/entropic-codec.ver \
                        || rm -f /usr/local/bin/entropic-codec.tmp.$$ 2>/dev/null || true
                fi
                rm -f "/tmp/entropic/.codec-build.lock/pid" 2>/dev/null || true; rmdir "/tmp/entropic/.codec-build.lock" 2>/dev/null || true
            fi
        fi
        if [ -f /tmp/entropic/entropic-codec-shim.c ]; then
            _WL_CSHIM_H="$(cksum /tmp/entropic/entropic-codec-shim.c | awk '{print $1"-"$2}')-${_WL_ABI}"
            if [ ! -f /usr/local/lib/libentropic_codec.so ] || [ "$(cat /usr/local/share/entropic-codec-shim.ver 2>/dev/null || true)" != "$_WL_CSHIM_H" ]; then
                entropic_lock_acquire "/tmp/entropic/.codec-shim-build.lock" 100
                if [ ! -f /usr/local/lib/libentropic_codec.so ] || [ "$(cat /usr/local/share/entropic-codec-shim.ver 2>/dev/null || true)" != "$_WL_CSHIM_H" ]; then
                    mkdir -p /usr/local/lib /usr/local/share
                    env -u LD_LIBRARY_PATH -u LD_PRELOAD "$_WL_CC" -O2 -shared -fPIC /tmp/entropic/entropic-codec-shim.c \
                        -o /usr/local/lib/libentropic_codec.so.tmp.$$ -ldl -pthread 2>/dev/null \
                        && mv -f /usr/local/lib/libentropic_codec.so.tmp.$$ /usr/local/lib/libentropic_codec.so \
                        && chmod 0755 /usr/local/lib/libentropic_codec.so \
                        && printf '%s\n' "$_WL_CSHIM_H" > /usr/local/share/entropic-codec-shim.ver \
                        || rm -f /usr/local/lib/libentropic_codec.so.tmp.$$ 2>/dev/null || true
                fi
                rm -f "/tmp/entropic/.codec-shim-build.lock/pid" 2>/dev/null || true; rmdir "/tmp/entropic/.codec-shim-build.lock" 2>/dev/null || true
            fi
        fi
        [ -f /usr/local/lib/libentropic_codec.so ] && export ENTROPIC_CODEC_SHIM=/usr/local/lib/libentropic_codec.so
    fi

    if [ ! -x "$WL_COMP_BIN" ]; then
        printf '[ENTROPIC:WAYLAND:WARN] entropic-wl-presentd unavailable; falling back cleanly to X11 HWC lane\n'
    else
        # Start session D-Bus
        WL_DBUS_PID=""
        rm -f /tmp/entropic/dbus-session.sock /tmp/entropic/wayland-0 /tmp/entropic/entropic-display.sock 2>/dev/null || true
        if command -v dbus-daemon >/dev/null 2>&1; then
            env -u LD_PRELOAD -u LD_LIBRARY_PATH dbus-daemon --session \
                --address="unix:path=/tmp/entropic/dbus-session.sock" --nofork --nopidfile \
                >/tmp/entropic/dbus.log 2>&1 &
            WL_DBUS_PID=$!
            _WD=0
            while [ "$_WD" -lt 25 ] && [ ! -S /tmp/entropic/dbus-session.sock ]; do
                sleep 0.1; _WD=$((_WD + 1))
            done
            if [ -S /tmp/entropic/dbus-session.sock ]; then
                export DBUS_SESSION_BUS_ADDRESS="unix:path=/tmp/entropic/dbus-session.sock"
                export DBUS_SESSION_BUS_PID="$WL_DBUS_PID"
            fi
        fi

        # Source bespoke per-distro hook (preserving Wayland env)
        if [ -f /tmp/entropic/distro-hook.sh ]; then
            . /tmp/entropic/distro-hook.sh
            if type entropic_distro_prepare >/dev/null 2>&1; then
                entropic_distro_prepare || true
            elif type distro_pre_start >/dev/null 2>&1; then
                distro_pre_start || true
            fi
            export XDG_RUNTIME_DIR="/tmp/entropic"
            export WAYLAND_DISPLAY="wayland-0"
            export XDG_SESSION_TYPE="wayland"
            export GDK_BACKEND="wayland,x11"
            export QT_QPA_PLATFORM="wayland;xcb"
            export SDL_VIDEODRIVER="wayland,x11"
        fi

        # Arm Bi-Directional Glovebox + UMA VRAM + V4L2 shims for all apps launched from Wayland shell
        _WL_PRELOAD=""
        [ -f /usr/local/lib/libentropic_shm.so ] && _WL_PRELOAD="/usr/local/lib/libentropic_shm.so"
        if [ -f /usr/local/lib/libentropic_v4l2.so ]; then
            _WL_PRELOAD="${_WL_PRELOAD:+${_WL_PRELOAD}:}/usr/local/lib/libentropic_v4l2.so"
        fi
        [ -n "$_WL_PRELOAD" ] && export LD_PRELOAD="${_WL_PRELOAD}${LD_PRELOAD:+:${LD_PRELOAD}}"

        if command -v kdenlive >/dev/null 2>&1; then
            if [ ! -f /usr/lib/aarch64-linux-gnu/qt6/plugins/platforms/libqwayland-generic.so ] && \
               [ ! -f /usr/lib/qt6/plugins/platforms/libqwayland-generic.so ]; then
                printf '[ENTROPIC:WAYLAND:TIP] qt6-wayland plugin not detected; install qt6-wayland for native Wayland Kdenlive.\n'
            fi
        fi

        if command -v dbus-update-activation-environment >/dev/null 2>&1 && [ -n "${DBUS_SESSION_BUS_ADDRESS:-}" ]; then
            dbus-update-activation-environment \
                WAYLAND_DISPLAY XDG_RUNTIME_DIR XDG_SESSION_TYPE GDK_BACKEND QT_QPA_PLATFORM \
                MOZ_ENABLE_WAYLAND HOME USER LANG NO_AT_BRIDGE 2>/dev/null || true
        fi

        # Launch unified guest Wayland Compositor & Stacking Desktop Shell (zero forced Terminal!)
        WL_W="${ENTROPIC_DISPLAY_WIDTH:-1280}"
        WL_H="${ENTROPIC_DISPLAY_HEIGHT:-720}"
        WL_HZ="${ENTROPIC_TARGET_FPS:-60}"
        WL_FAST_FAILS=0
        while [ ! -f /tmp/entropic/shutdown.flag ]; do
            _T0="$(date +%s 2>/dev/null || echo 0)"
            "$WL_COMP_BIN" \
                --width "$WL_W" --height "$WL_H" --hz "$WL_HZ" \
                --sock /tmp/entropic/entropic-display.sock \
                --wl-sock /tmp/entropic/wayland-0 \
                "$WL_MODE_FLAG" >/tmp/entropic/wl-presentd.log 2>&1 &
            WL_COMP_PID=$!
            printf '%s\n%s\n' "${WL_DBUS_PID:-}" "$WL_COMP_PID" | awk 'NF>0' > /tmp/entropic/session.pids 2>/dev/null || true
            printf '[ENTROPIC:WAYLAND] Started entropic-wl-presentd (%sx%s@%sHz %s, pid=%s)\n' "$WL_W" "$WL_H" "$WL_HZ" "$WL_MODE_FLAG" "$WL_COMP_PID"
            set +e
            wait "$WL_COMP_PID"
            WL_RC=$?
            set -e
            _T1="$(date +%s 2>/dev/null || echo 99)"
            if [ -f /tmp/entropic/shutdown.flag ]; then break; fi
            if [ $((_T1 - _T0)) -lt 4 ] && [ "$WL_RC" -ne 0 ]; then
                WL_FAST_FAILS=$((WL_FAST_FAILS + 1))
                if [ "$WL_FAST_FAILS" -ge 2 ]; then
                    printf '[ENTROPIC:WAYLAND:ERR] entropic-wl-presentd exited repeatedly (rc=%s)\n' "$WL_RC"
                    [ -n "$WL_DBUS_PID" ] && kill -TERM "$WL_DBUS_PID" 2>/dev/null || true
                    exit "$WL_RC"
                fi
            fi
            sleep 0.3
        done
        [ -n "$WL_DBUS_PID" ] && kill -TERM "$WL_DBUS_PID" 2>/dev/null || true
        exit 0
    fi
fi

# 1. Lazy idempotent bootstrap for Xvfb + entropic-presentd v2 (multi-distro: apt/apk/xbps/pacman/dnf/zypper)
PRESENTD_BIN="/usr/local/bin/entropic-presentd"
PRESENTD_SRC="/tmp/entropic/entropic-presentd.c"
PRESENTD_VER="/usr/local/share/entropic-presentd.ver"
GUEST_CC=""
if command -v gcc >/dev/null 2>&1; then
    GUEST_CC="gcc"
elif command -v clang >/dev/null 2>&1; then
    GUEST_CC="clang"
elif command -v cc >/dev/null 2>&1; then
    GUEST_CC="cc"
fi
GUEST_ABI_SIG=""
[ -n "$GUEST_CC" ] && GUEST_ABI_SIG="$(entropic_cc_abi_sig "$GUEST_CC")"
SRC_HASH=""
if [ -f "$PRESENTD_SRC" ]; then
    SRC_HASH="$(cksum "$PRESENTD_SRC" | awk '{print $1"-"$2}')${GUEST_ABI_SIG:+-${GUEST_ABI_SIG}}"
fi
NEED_BUILD=0
if ! command -v Xvfb >/dev/null 2>&1 || [ ! -x "$PRESENTD_BIN" ]; then
    NEED_BUILD=1
elif [ -n "$SRC_HASH" ] && [ "$(cat "$PRESENTD_VER" 2>/dev/null || true)" != "$SRC_HASH" ]; then
    NEED_BUILD=1
elif [ "$("$PRESENTD_BIN" --version 2>/dev/null || true)" != "entropic-presentd-v2" ]; then
    NEED_BUILD=1
fi

X11_DEV_OK=0
if [ -f /usr/include/X11/extensions/Xdamage.h ] && [ -f /usr/include/X11/extensions/Xfixes.h ] \
   && [ -f /usr/include/X11/extensions/XTest.h ] && [ -f /usr/include/X11/extensions/Xrandr.h ] \
   && [ -f /usr/include/X11/Xlib.h ]; then
    X11_DEV_OK=1
fi
# Nix keeps headers in the store, not /usr/include; trust nix-env's own resolution there.
if command -v nix-env >/dev/null 2>&1 && ! command -v apt-get >/dev/null 2>&1; then X11_DEV_OK=1; fi

if [ "$NEED_BUILD" = "1" ]; then
    printf '[ENTROPIC:DISPLAY] Preparing headless Xvfb + entropic-presentd v2...\n'
    if command -v apt-get >/dev/null 2>&1; then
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
    elif command -v apk >/dev/null 2>&1; then
        if ! command -v Xvfb >/dev/null 2>&1 || [ -z "$GUEST_CC" ] || [ "$X11_DEV_OK" != "1" ]; then
            if [ "${ENTROPIC_DISTRO_ID:-}" = "chimera_arm64" ] || grep -qi 'chimera' /etc/os-release 2>/dev/null; then
                apk add --no-cache xserver-xorg-xvfb clang musl-devel libx11-devel libxext-devel libxdamage-devel libxfixes-devel libxtst-devel libxrandr-devel
            else
                apk add --no-cache xvfb gcc musl-dev libx11-dev libxext-dev libxdamage-dev libxfixes-dev libxtst-dev libxrandr-dev
            fi
        fi
    elif command -v xbps-install >/dev/null 2>&1; then
        if ! command -v Xvfb >/dev/null 2>&1 || [ -z "$GUEST_CC" ] || [ "$X11_DEV_OK" != "1" ]; then
            DEV_LIBC="glibc-devel"; [ "$IS_MUSL" = "1" ] && DEV_LIBC="musl-devel"
            xbps-install -Sy xorg-server-xvfb gcc "$DEV_LIBC" libX11-devel libXext-devel libXdamage-devel libXfixes-devel libXtst-devel libXrandr-devel
        fi
    elif command -v pacman >/dev/null 2>&1; then
        if ! command -v Xvfb >/dev/null 2>&1 || [ -z "$GUEST_CC" ] || [ "$X11_DEV_OK" != "1" ]; then
            sed -i 's/^[[:space:]]*CheckSpace/#CheckSpace/' /etc/pacman.conf 2>/dev/null || true
            grep -q '^DisableSandbox' /etc/pacman.conf 2>/dev/null || sed -i '/^\[options\]/a DisableSandbox' /etc/pacman.conf 2>/dev/null || true
            pacman -Sy --noconfirm --needed xorg-server-xvfb gcc libx11 libxext libxdamage libxfixes libxtst libxrandr
        fi
    elif command -v dnf >/dev/null 2>&1; then
        if ! command -v Xvfb >/dev/null 2>&1 || [ -z "$GUEST_CC" ] || [ "$X11_DEV_OK" != "1" ]; then
            dnf -y --setopt=tsflags=nodocs --setopt=install_weak_deps=False install xorg-x11-server-Xvfb gcc glibc-devel libX11-devel libXext-devel libXdamage-devel libXfixes-devel libXtst-devel libXrandr-devel
        fi
    elif command -v zypper >/dev/null 2>&1; then
        if ! command -v Xvfb >/dev/null 2>&1 || [ -z "$GUEST_CC" ] || [ "$X11_DEV_OK" != "1" ]; then
            ZYPP_SINGLE_RPMTRANS=0 zypper --non-interactive install --no-recommends xorg-x11-server-extra gcc glibc-devel libX11-devel libXext-devel libXdamage-devel libXfixes-devel libXtst-devel libXrandr-devel
        fi
    elif command -v emerge >/dev/null 2>&1; then
        if ! command -v Xvfb >/dev/null 2>&1 || [ -z "$GUEST_CC" ] || [ "$X11_DEV_OK" != "1" ]; then
            emerge --getbinpkgonly --noreplace x11-base/xorg-server x11-libs/libX11 x11-libs/libXext x11-libs/libXdamage x11-libs/libXfixes x11-libs/libXtst x11-libs/libXrandr || true
        fi
    elif command -v nix-env >/dev/null 2>&1; then
        if ! command -v Xvfb >/dev/null 2>&1 || [ -z "$GUEST_CC" ] || [ "$X11_DEV_OK" != "1" ]; then
            NIX_REMOTE=local nix-env -iA nixpkgs.xorg.xorgserver nixpkgs.gcc nixpkgs.xorg.libX11 nixpkgs.xorg.libXext nixpkgs.xorg.libXdamage nixpkgs.xorg.libXfixes nixpkgs.xorg.libXtst nixpkgs.xorg.libXrandr || true
        fi
    fi
    if [ -z "$GUEST_CC" ]; then
        if command -v gcc >/dev/null 2>&1; then GUEST_CC="gcc"
        elif command -v clang >/dev/null 2>&1; then GUEST_CC="clang"
        elif command -v cc >/dev/null 2>&1; then GUEST_CC="cc"
        fi
    fi
    if [ -n "$GUEST_CC" ] && [ -z "$GUEST_ABI_SIG" ]; then
        GUEST_ABI_SIG="$(entropic_cc_abi_sig "$GUEST_CC")"
        [ -f "$PRESENTD_SRC" ] && SRC_HASH="$(cksum "$PRESENTD_SRC" | awk '{print $1"-"$2}')-${GUEST_ABI_SIG}"
    fi
    if [ -f "$PRESENTD_SRC" ] && [ -n "$GUEST_CC" ]; then
        BUILD_LOCK="/tmp/entropic/.presentd-build.lock"
        entropic_lock_acquire "$BUILD_LOCK" 150
        if [ ! -x "$PRESENTD_BIN" ] || [ "$(cat "$PRESENTD_VER" 2>/dev/null || true)" != "$SRC_HASH" ] || [ "$("$PRESENTD_BIN" --version 2>/dev/null || true)" != "entropic-presentd-v2" ]; then
            TMP_OUT="${PRESENTD_BIN}.tmp.$$"
            env -u LD_LIBRARY_PATH -u LD_PRELOAD "$GUEST_CC" -O2 -Wall -Wextra "$PRESENTD_SRC" -o "$TMP_OUT" \
                -lX11 -lXext -lXdamage -lXfixes -lXtst -lXrandr
            mv -f "$TMP_OUT" "$PRESENTD_BIN"
            chmod 0755 "$PRESENTD_BIN"
            mkdir -p /usr/local/share
            printf '%s\n' "$SRC_HASH" > "$PRESENTD_VER"
            printf '[ENTROPIC:DISPLAY] Compiled %s cleanly via %s (hash=%s)\n' "$PRESENTD_BIN" "$GUEST_CC" "$SRC_HASH"
        fi
        rmdir "$BUILD_LOCK" 2>/dev/null || true
    else
        printf '[ENTROPIC:DISPLAY:ERR] Missing %s or C compiler\n' "$PRESENTD_SRC"
        exit 1
    fi
fi

# 1a. Compile rootless SysV SHM -> /dev/shm direct-arena shim (/usr/local/lib/libentropic_shm.so)
SHM_SO="/usr/local/lib/libentropic_shm.so"
SHM_SRC="/tmp/entropic/entropic-shm-shim.c"
SHM_VER="/usr/local/share/entropic-shm.ver"
if [ -f "$SHM_SRC" ] && [ -n "$GUEST_CC" ]; then
    [ -z "$GUEST_ABI_SIG" ] && GUEST_ABI_SIG="$(entropic_cc_abi_sig "$GUEST_CC")"
    SHM_HASH="$(cksum "$SHM_SRC" | awk '{print $1"-"$2}')-${GUEST_ABI_SIG}"
    if [ ! -f "$SHM_SO" ] || [ "$(cat "$SHM_VER" 2>/dev/null || true)" != "$SHM_HASH" ]; then
        SLOCK="/tmp/entropic/.shm-build.lock"
        entropic_lock_acquire "$SLOCK" 100
        if [ ! -f "$SHM_SO" ] || [ "$(cat "$SHM_VER" 2>/dev/null || true)" != "$SHM_HASH" ]; then
            mkdir -p /usr/local/lib /usr/local/share
            if env -u LD_LIBRARY_PATH -u LD_PRELOAD "$GUEST_CC" -O2 -shared -fPIC -Wall -Wextra "$SHM_SRC" -o "${SHM_SO}.tmp.$$" -ldl -lpthread 2>/tmp/entropic/shm-build.log; then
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
        rm -f "$SLOCK/pid" 2>/dev/null || true; rmdir "$SLOCK" 2>/dev/null || true
    fi
fi

# 1b. Compile rootless V4L2 LD_PRELOAD shim (/usr/local/lib/libentropic_v4l2.so) + entropic-cam CLI
V4L2_SO="/usr/local/lib/libentropic_v4l2.so"
V4L2_SRC="/tmp/entropic/entropic-v4l2-shim.c"
V4L2_VER="/usr/local/share/entropic-v4l2.ver"
if [ -f "$V4L2_SRC" ] && [ -n "$GUEST_CC" ]; then
    [ -z "$GUEST_ABI_SIG" ] && GUEST_ABI_SIG="$(entropic_cc_abi_sig "$GUEST_CC")"
    V4L2_HASH="$(cksum "$V4L2_SRC" | awk '{print $1"-"$2}')-${GUEST_ABI_SIG}"
    if [ ! -f "$V4L2_SO" ] || [ "$(cat "$V4L2_VER" 2>/dev/null || true)" != "$V4L2_HASH" ]; then
        VLOCK="/tmp/entropic/.v4l2-build.lock"
        entropic_lock_acquire "$VLOCK" 100
        if [ ! -f "$V4L2_SO" ] || [ "$(cat "$V4L2_VER" 2>/dev/null || true)" != "$V4L2_HASH" ]; then
            mkdir -p /usr/local/lib /usr/local/share
            if env -u LD_LIBRARY_PATH -u LD_PRELOAD "$GUEST_CC" -O2 -shared -fPIC -Wall -Wextra "$V4L2_SRC" -o "${V4L2_SO}.tmp.$$" -ldl -lpthread 2>/tmp/entropic/v4l2-build.log; then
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
        rm -f "$VLOCK/pid" 2>/dev/null || true; rmdir "$VLOCK" 2>/dev/null || true
    fi
fi

# 1c. Compile libglvnd EGL Vendor Proxy ICD (/usr/local/lib/libEGL_entropic.so)
# Bridges Turnip+Zink / Freedreno GPU backbuffers onto DRI3=0 Xvfb MIT-SHM windows with zero LD_PRELOAD blast radius
EGL_PRESENT_SO="/usr/local/lib/libEGL_entropic.so"
EGL_PRESENT_SRC="/tmp/entropic/entropic-egl-present.c"
EGL_PRESENT_VER="/usr/local/share/entropic-egl-present.ver"
if [ -f "$EGL_PRESENT_SRC" ] && [ -n "$GUEST_CC" ]; then
    [ -z "$GUEST_ABI_SIG" ] && GUEST_ABI_SIG="$(entropic_cc_abi_sig "$GUEST_CC")"
    EGL_HASH="$(cksum "$EGL_PRESENT_SRC" | awk '{print $1"-"$2}')-${GUEST_ABI_SIG}"
    if [ ! -f "$EGL_PRESENT_SO" ] || [ "$(cat "$EGL_PRESENT_VER" 2>/dev/null || true)" != "$EGL_HASH" ]; then
        ELOCK="/tmp/entropic/.egl-present-build.lock"
        entropic_lock_acquire "$ELOCK" 100
        if [ ! -f "$EGL_PRESENT_SO" ] || [ "$(cat "$EGL_PRESENT_VER" 2>/dev/null || true)" != "$EGL_HASH" ]; then
            mkdir -p /usr/local/lib /usr/local/share
            if env -u LD_LIBRARY_PATH -u LD_PRELOAD "$GUEST_CC" -O2 -shared -fPIC -Wall -Wextra "$EGL_PRESENT_SRC" -o "${EGL_PRESENT_SO}.tmp.$$" -ldl -lpthread 2>/tmp/entropic/egl-present-build.log; then
                mv -f "${EGL_PRESENT_SO}.tmp.$$" "$EGL_PRESENT_SO"
                chmod 0755 "$EGL_PRESENT_SO"
                printf '%s\n' "$EGL_HASH" > "$EGL_PRESENT_VER"
                printf '[ENTROPIC:EGL] Compiled %s cleanly (hash=%s)\n' "$EGL_PRESENT_SO" "$EGL_HASH"
            else
                rm -f "${EGL_PRESENT_SO}.tmp.$$" 2>/dev/null || true
                printf '[ENTROPIC:EGL:WARN] EGL present proxy compile warning (desktop continues):\n'
                cat /tmp/entropic/egl-present-build.log 2>/dev/null | head -n 12 || true
            fi
        fi
        rm -f "$ELOCK/pid" 2>/dev/null || true; rmdir "$ELOCK" 2>/dev/null || true
    fi
fi
rm -rf /tmp/entropic/egl_vendor.d 2>/dev/null || true
if [ "${ENTROPIC_SAFE_GRAPHICS:-0}" != "1" ] && [ -f "$EGL_PRESENT_SO" ]; then
    if [ -f /opt/entropic/gpu/usr/lib/aarch64-linux-gnu/libEGL_mesa.so.0 ] || \
       [ -f /usr/lib/aarch64-linux-gnu/libEGL_mesa.so.0 ] || \
       [ -f /usr/lib/libEGL_mesa.so.0 ]; then
        mkdir -p /tmp/entropic/egl_vendor.d
        cat << 'EGLVEOF' > /tmp/entropic/egl_vendor.d/50_mesa.json
{
    "file_format_version" : "1.0.0",
    "ICD" : {
        "library_path" : "/usr/local/lib/libEGL_entropic.so"
    }
}
EGLVEOF
        export __EGL_VENDOR_LIBRARY_DIRS="/tmp/entropic/egl_vendor.d"
        printf '[ENTROPIC:EGL] Activated libglvnd X11 present proxy (%s)\n' "$EGL_PRESENT_SO"
    fi
fi

# 1d. Compile libglvnd GLX-to-EGL Hardware Bridge (/usr/local/lib/libGLX_entropic.so.0)
# App-agnostic hardware OpenGL 4.6 Core/Compat for Blender, FreeCAD, Godot, GLFW, GLUT, SDL2, Wine over DRI3=0 Xvfb
GLX_BRIDGE_SO="/usr/local/lib/libGLX_entropic.so.0"
GLX_BRIDGE_SRC="/tmp/entropic/entropic-glx-bridge.c"
GLX_BRIDGE_VER="/usr/local/share/entropic-glx-bridge.ver"
if [ -f "$GLX_BRIDGE_SRC" ] && [ -n "$GUEST_CC" ]; then
    [ -z "$GUEST_ABI_SIG" ] && GUEST_ABI_SIG="$(entropic_cc_abi_sig "$GUEST_CC")"
    GLX_HASH="$(cksum "$GLX_BRIDGE_SRC" | awk '{print $1"-"$2}')-${GUEST_ABI_SIG}"
    if [ ! -f "$GLX_BRIDGE_SO" ] || [ "$(cat "$GLX_BRIDGE_VER" 2>/dev/null || true)" != "$GLX_HASH" ]; then
        GLOCK="/tmp/entropic/.glx-bridge-build.lock"
        entropic_lock_acquire "$GLOCK" 100
        if [ ! -f "$GLX_BRIDGE_SO" ] || [ "$(cat "$GLX_BRIDGE_VER" 2>/dev/null || true)" != "$GLX_HASH" ]; then
            mkdir -p /usr/local/lib /usr/local/share
            if env -u LD_LIBRARY_PATH -u LD_PRELOAD "$GUEST_CC" -O2 -shared -fPIC -Wall -Wextra "$GLX_BRIDGE_SRC" -o "${GLX_BRIDGE_SO}.tmp.$$" -ldl -lpthread 2>/tmp/entropic/glx-bridge-build.log; then
                mv -f "${GLX_BRIDGE_SO}.tmp.$$" "$GLX_BRIDGE_SO"
                chmod 0755 "$GLX_BRIDGE_SO"
                printf '%s\n' "$GLX_HASH" > "$GLX_BRIDGE_VER"
                printf '[ENTROPIC:GLX] Compiled %s cleanly (hash=%s)\n' "$GLX_BRIDGE_SO" "$GLX_HASH"
            else
                rm -f "${GLX_BRIDGE_SO}.tmp.$$" 2>/dev/null || true
                printf '[ENTROPIC:GLX:WARN] GLX bridge compile warning (desktop continues):\n'
                cat /tmp/entropic/glx-bridge-build.log 2>/dev/null | head -n 12 || true
            fi
        fi
        rm -f "$GLOCK/pid" 2>/dev/null || true; rmdir "$GLOCK" 2>/dev/null || true
    fi
fi
if [ "${ENTROPIC_SAFE_GRAPHICS:-0}" != "1" ] && [ -f "$GLX_BRIDGE_SO" ] && [ -f "$EGL_PRESENT_SO" ] && [ -f /tmp/entropic/egl_vendor.d/50_mesa.json ]; then
    export __GLX_VENDOR_LIBRARY_NAME="entropic"
    case ":${LD_LIBRARY_PATH:-}:" in
        *:/usr/local/lib:*) ;;
        *) export LD_LIBRARY_PATH="${LD_LIBRARY_PATH:+${LD_LIBRARY_PATH}:}/usr/local/lib" ;;
    esac
    printf '[ENTROPIC:GLX] Activated libglvnd GLX-to-EGL hardware bridge (%s)\n' "$GLX_BRIDGE_SO"
fi

# Auto-compile Universal Android Hardware Codec CLI (/usr/local/bin/entropic-codec)
CODEC_CLI_SRC="/tmp/entropic/entropic-codec.c"
CODEC_CLI_BIN="/usr/local/bin/entropic-codec"
CODEC_CLI_VER="/usr/local/share/entropic-codec.ver"
if [ -f "$CODEC_CLI_SRC" ]; then
    CODEC_CC=""
    for _cc in gcc clang cc; do
        if command -v "$_cc" >/dev/null 2>&1; then CODEC_CC="$_cc"; break; fi
    done
    if [ -n "$CODEC_CC" ]; then
        CODEC_HASH="$(cksum "$CODEC_CLI_SRC" | awk '{print $1"-"$2}')-$(entropic_cc_abi_sig "$CODEC_CC")"
        if [ ! -x "$CODEC_CLI_BIN" ] || [ "$(cat "$CODEC_CLI_VER" 2>/dev/null || true)" != "$CODEC_HASH" ]; then
            CLOCK="/tmp/entropic/.codec-build.lock"
            entropic_lock_acquire "$CLOCK" 100
            if [ ! -x "$CODEC_CLI_BIN" ] || [ "$(cat "$CODEC_CLI_VER" 2>/dev/null || true)" != "$CODEC_HASH" ]; then
                mkdir -p /usr/local/bin /usr/local/share
                if env -u LD_LIBRARY_PATH -u LD_PRELOAD "$CODEC_CC" -O2 -Wall -Wextra "$CODEC_CLI_SRC" -o "${CODEC_CLI_BIN}.tmp.$$" 2>/tmp/entropic/codec-build.log; then
                    mv -f "${CODEC_CLI_BIN}.tmp.$$" "$CODEC_CLI_BIN"
                    chmod 0755 "$CODEC_CLI_BIN"
                    printf '%s\n' "$CODEC_HASH" > "$CODEC_CLI_VER"
                    printf '[ENTROPIC:CODEC] Compiled %s cleanly (hash=%s)\n' "$CODEC_CLI_BIN" "$CODEC_HASH"
                else
                    rm -f "${CODEC_CLI_BIN}.tmp.$$" 2>/dev/null || true
                fi
            fi
            rm -f "$CLOCK/pid" 2>/dev/null || true; rmdir "$CLOCK" 2>/dev/null || true
        fi
    fi
fi

# Auto-compile App-Agnostic libavcodec VA-API interposer (/usr/local/lib/libentropic_codec.so)
CODEC_SHIM_SRC="/tmp/entropic/entropic-codec-shim.c"
CODEC_SHIM_SO="/usr/local/lib/libentropic_codec.so"
CODEC_SHIM_VER="/usr/local/share/entropic-codec-shim.ver"
if [ -f "$CODEC_SHIM_SRC" ]; then
    CODEC_SCC=""
    for _cc in gcc clang cc; do
        if command -v "$_cc" >/dev/null 2>&1; then CODEC_SCC="$_cc"; break; fi
    done
    if [ -n "$CODEC_SCC" ]; then
        CODEC_SHASH="$(cksum "$CODEC_SHIM_SRC" | awk '{print $1"-"$2}')-$(entropic_cc_abi_sig "$CODEC_SCC")"
        if [ ! -f "$CODEC_SHIM_SO" ] || [ "$(cat "$CODEC_SHIM_VER" 2>/dev/null || true)" != "$CODEC_SHASH" ]; then
            CSLOCK="/tmp/entropic/.codec-shim-build.lock"
            entropic_lock_acquire "$CSLOCK" 100
            if [ ! -f "$CODEC_SHIM_SO" ] || [ "$(cat "$CODEC_SHIM_VER" 2>/dev/null || true)" != "$CODEC_SHASH" ]; then
                mkdir -p /usr/local/lib /usr/local/share
                if env -u LD_LIBRARY_PATH -u LD_PRELOAD "$CODEC_SCC" -O2 -Wall -Wextra -shared -fPIC "$CODEC_SHIM_SRC" -o "${CODEC_SHIM_SO}.tmp.$$" -ldl -pthread 2>/tmp/entropic/codec-shim-build.log; then
                    mv -f "${CODEC_SHIM_SO}.tmp.$$" "$CODEC_SHIM_SO"
                    chmod 0755 "$CODEC_SHIM_SO"
                    printf '%s\n' "$CODEC_SHASH" > "$CODEC_SHIM_VER"
                    printf '[ENTROPIC:CODEC] Compiled %s cleanly (hash=%s)\n' "$CODEC_SHIM_SO" "$CODEC_SHASH"
                else
                    rm -f "${CODEC_SHIM_SO}.tmp.$$" 2>/dev/null || true
                fi
            fi
            rm -f "$CSLOCK/pid" 2>/dev/null || true; rmdir "$CSLOCK" 2>/dev/null || true
        fi
    fi
fi
if [ -f "$CODEC_SHIM_SO" ]; then
    export ENTROPIC_CODEC_SHIM="$CODEC_SHIM_SO"
    mkdir -p /usr/local/bin 2>/dev/null || true
    cat << 'ECRUNEOF' > /usr/local/bin/entropic-codec-run 2>/dev/null || true
#!/bin/sh
if [ $# -eq 0 ]; then
    printf 'Usage: entropic-codec-run <app> [args...]\n' >&2
    exit 2
fi
_cs="/usr/local/lib/libentropic_codec.so"
if [ "${ENTROPIC_CODEC_AUTO:-1}" != "0" ] && [ -f "$_cs" ]; then
    case ":${LD_PRELOAD:-}:" in
        *:"$_cs":*) ;;
        *) LD_PRELOAD="${_cs}${LD_PRELOAD:+:${LD_PRELOAD}}" ; export LD_PRELOAD ;;
    esac
fi
exec "$@"
ECRUNEOF
    chmod 0755 /usr/local/bin/entropic-codec-run 2>/dev/null || true
fi

# Install transparent POSIX sh wrapper at /usr/local/bin/ffmpeg (preserving real /usr/bin/ffmpeg)
if [ -x /usr/bin/ffmpeg ]; then
    if [ ! -e /usr/local/bin/ffmpeg ] || grep -qs '^# ENTROPIC_FFMPEG_WRAPPER$' /usr/local/bin/ffmpeg 2>/dev/null; then
        mkdir -p /usr/local/bin 2>/dev/null || true
        cat << 'EFFMPEGEOF' > /usr/local/bin/ffmpeg 2>/dev/null || true
#!/bin/sh
# ENTROPIC_FFMPEG_WRAPPER
REAL_FFMPEG="/usr/bin/ffmpeg"
[ -x "$REAL_FFMPEG" ] || { printf 'entropic-ffmpeg: missing %s\n' "$REAL_FFMPEG" >&2; exit 127; }

if [ "${ENTROPIC_FFMPEG_NO_HW:-0}" = "1" ] || [ "${ENTROPIC_CODEC_AUTO:-1}" = "0" ] || [ ! -S /tmp/entropic/termux-va.sock ] || [ ! -r /tmp/entropic/codecs.json ]; then
    exec "$REAL_FFMPEG" "$@"
fi

_skip=0
_has_input=0
_prev_i=0
for _arg in "$@"; do
    if [ "$_prev_i" = "1" ]; then
        _prev_i=0
        case "$_arg" in
            -|pipe:*|/dev/fd/*)
                _skip=1
                break
                ;;
        esac
    fi
    case "$_arg" in
        -hwaccel|-hwaccel_device|-vaapi_device|-init_hw_device|-filter_hw_device|-filter_complex|-vf|-lavfi|-version|-codecs|-encoders|-decoders|-formats|-filters|-h|-help|--help|-L|-buildconf)
            _skip=1
            break
            ;;
        -i)
            _has_input=1
            _prev_i=1
            ;;
    esac
done

if [ "$_skip" = "1" ] || [ "$_has_input" = "0" ]; then
    exec "$REAL_FFMPEG" "$@"
fi

_hw_dec_ok=0
if awk '
    BEGIN { in_obj=0; hw=0; enc=-1; v=0; found=0 }
    /\{/ { in_obj=1; hw=0; enc=-1; v=0 }
    in_obj && /"hardware"[[:space:]]*:[[:space:]]*true/ { hw=1 }
    in_obj && /"encoder"[[:space:]]*:[[:space:]]*false/ { enc=0 }
    in_obj && /"encoder"[[:space:]]*:[[:space:]]*true/ { enc=1 }
    in_obj && (/video\/avc/ || /video\\\/avc/ || /video\/hevc/ || /video\\\/hevc/ || /video\/x-vnd\.on2\.vp9/ || /video\\\/x-vnd\.on2\.vp9/) { v=1 }
    /\}/ { if (in_obj && hw && enc == 0 && v) found=1; in_obj=0 }
    END { exit (found ? 0 : 1) }
' /tmp/entropic/codecs.json 2>/dev/null; then
    _hw_dec_ok=1
fi

if [ "$_hw_dec_ok" != "1" ]; then
    exec "$REAL_FFMPEG" "$@"
fi

if [ -e /dev/dri/renderD128 ]; then
    "$REAL_FFMPEG" -hwaccel vaapi -hwaccel_device /dev/dri/renderD128 "$@"
else
    "$REAL_FFMPEG" -hwaccel vaapi "$@"
fi
_rc=$?
if [ "$_rc" -ne 0 ]; then
    exec "$REAL_FFMPEG" "$@"
fi
exit 0
EFFMPEGEOF
        chmod 0755 /usr/local/bin/ffmpeg 2>/dev/null || true
    fi
fi

# Auto-seed Kdenlive Android Hardware VA-API export presets for both user & root (non-destructive)
for _khome in "${HOME}" /root; do
    [ -d "$_khome" ] || continue
    _kdir="${_khome}/.local/share/kdenlive/export"
    _kxml="${_kdir}/customprofiles.xml"
    if [ ! -f "$_kxml" ] && command -v kdenlive >/dev/null 2>&1; then
        mkdir -p "$_kdir" 2>/dev/null || true
        cat << 'KDENEOF' > "$_kxml" 2>/dev/null || true
<profiles version="1">
 <profile name="Entropic Android HW H.264 (VA-API)" category="Hardware Accelerated (experimental)" extension="mp4" args="vaapi_device=/dev/dri/renderD128 f=mp4 vcodec=h264_vaapi vb=12000k acodec=aac ab=192k"/>
 <profile name="Entropic Android HW H.265/HEVC (VA-API)" category="Hardware Accelerated (experimental)" extension="mp4" args="vaapi_device=/dev/dri/renderD128 f=mp4 vcodec=hevc_vaapi vb=10000k acodec=aac ab=192k"/>
</profiles>
KDENEOF
    fi
done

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

# Self-healing POSIX sh bwrap stand-in for PRoot (fixes gdk-pixbuf 2.44+ / Glycin on Ubuntu 26.04+, Debian Forky, Kali):
# Android's kernel blocks unprivileged CLONE_NEWUSER/mount/pivot_root/seccomp, causing real /usr/bin/bwrap to exit 1
# and abort every GTK3/GTK4 process (marco, mate-panel, caja, browsers) on its first PNG/SVG icon load.
# Must be POSIX /bin/sh (dash) so it stays under Glycin's strict RLIMIT_AS memory cap.
if [ -x /usr/bin/bwrap ] || [ -L /usr/bin/bwrap ] || [ -d /usr/libexec/glycin-loaders ] || [ -d /usr/lib/glycin-loaders ]; then
    mkdir -p /usr/local/lib/entropic /usr/local/bin
    cat << 'EBWRAPEOF' > /usr/local/lib/entropic/bwrap-shim
#!/bin/sh
# Entropic Linux rootless PRoot bubblewrap 0.11+ stand-in
# Applies env/chdir directives, answers --info-fd/--json-status-fd, handles --args FD,
# preserves inherited file descriptors (e.g. Glycin --dbus-fd), and strips namespace flags.
_entropic_bwrap_info_fd=""
_entropic_bwrap_json_fd=""
_entropic_parse_args() {
    while [ $# -gt 0 ]; do
        case "$1" in
            --version)
                printf 'bubblewrap 0.11.0\n'
                exit 0
                ;;
            --help)
                printf 'bwrap (entropic rootless passthrough)\n'
                exit 0
                ;;
            --)
                shift
                break
                ;;
            --setenv)
                if [ $# -ge 3 ]; then
                    export "$2=$3" 2>/dev/null || true
                    shift 3
                else
                    shift $#
                fi
                ;;
            --unsetenv)
                if [ $# -ge 2 ]; then
                    unset "$2" 2>/dev/null || true
                    shift 2
                else
                    shift $#
                fi
                ;;
            --chdir)
                if [ $# -ge 2 ]; then
                    cd "$2" 2>/dev/null || true
                    shift 2
                else
                    shift $#
                fi
                ;;
            --info-fd)
                if [ $# -ge 2 ]; then
                    case "$2" in
                        ''|*[!0-9]*) ;;
                        *) _entropic_bwrap_info_fd="$2" ;;
                    esac
                fi
                shift 2 2>/dev/null || shift $#
                ;;
            --json-status-fd)
                if [ $# -ge 2 ]; then
                    case "$2" in
                        ''|*[!0-9]*) ;;
                        *) _entropic_bwrap_json_fd="$2" ;;
                    esac
                fi
                shift 2 2>/dev/null || shift $#
                ;;
            --args)
                # Read NUL-separated bubblewrap arguments from inherited FD preserving empty strings ("") & spaces
                if [ $# -ge 2 ]; then
                    case "$2" in
                        ''|*[!0-9]*)
                            shift 2 2>/dev/null || shift $#
                            ;;
                        *)
                            _afd="$2"
                            shift 2
                            if [ -r "/proc/self/fd/$_afd" ]; then
                                _bwrap_qargs="$(tr '\0' '\n' < "/proc/self/fd/$_afd" 2>/dev/null | sed "s/'/'\\\\''/g; s/^/'/; s/\$/'/" | tr '\n' ' ')"
                                if [ -n "$_bwrap_qargs" ]; then
                                    eval "set -- ${_bwrap_qargs} \"\$@\""
                                fi
                            fi
                            ;;
                    esac
                else
                    shift $#
                fi
                ;;
            --unshare-all|--unshare-user|--unshare-user-try|--unshare-ipc|--unshare-pid|--unshare-net|--unshare-uts|--unshare-cgroup|--unshare-cgroup-try|--share-net|--die-with-parent|--new-session|--as-pid-1|--clearenv|--disable-userns|--assert-userns-disabled|--level-prefix)
                shift
                ;;
            --dev|--proc|--tmpfs|--mqueue|--dir|--remount-ro|--seccomp|--add-seccomp-fd|--sync-fd|--block-fd|--userns-block-fd|--userns|--userns2|--pidns|--uid|--gid|--hostname|--cap-add|--cap-drop|--perms|--size|--exec-label|--file-label|--lock-file|--overlay-src|--tmp-overlay|--ro-overlay)
                shift 2 2>/dev/null || shift $#
                ;;
            --bind|--bind-try|--dev-bind|--dev-bind-try|--ro-bind|--ro-bind-try|--bind-data|--ro-bind-data|--file|--symlink|--chmod)
                shift 3 2>/dev/null || shift $#
                ;;
            --overlay)
                shift 4 2>/dev/null || shift $#
                ;;
            -*)
                shift
                ;;
            *)
                break
                ;;
        esac
    done
    [ $# -gt 0 ] || exit 0
    case "$1" in
        true|/bin/true|/usr/bin/true)
            # Answer Glycin's sandbox availability probe the exact way bwrap fails without userns
            # so libglycin switches directly to SandboxMechanism::NotSandboxed for the process lifetime.
            printf 'bwrap: Creating new namespace failed: Operation not permitted\n' >&2
            exit 1
            ;;
    esac
    case "$_entropic_bwrap_info_fd" in
        ''|*[!0-9]*) ;;
        *) eval "printf '{\"child-pid\": %s}\n' \"\$\$\" >&${_entropic_bwrap_info_fd}" 2>/dev/null || true ;;
    esac
    case "$_entropic_bwrap_json_fd" in
        ''|*[!0-9]*) ;;
        *) eval "printf '{\"child-pid\": %s}\n' \"\$\$\" >&${_entropic_bwrap_json_fd}" 2>/dev/null || true ;;
    esac
    exec "$@"
}
_entropic_parse_args "$@"
EBWRAPEOF
    chmod 0755 /usr/local/lib/entropic/bwrap-shim 2>/dev/null || true
    ln -sf /usr/local/lib/entropic/bwrap-shim /usr/local/bin/bwrap 2>/dev/null || true
    if [ -e /usr/bin/bwrap ] && [ ! -L /usr/bin/bwrap ]; then
        if [ ! -e /usr/bin/bwrap.entropic-real ]; then
            mv -f /usr/bin/bwrap /usr/bin/bwrap.entropic-real 2>/dev/null || true
        else
            rm -f /usr/bin/bwrap 2>/dev/null || true
        fi
    fi
    ln -sf /usr/local/lib/entropic/bwrap-shim /usr/bin/bwrap 2>/dev/null || true
fi

# Helper: true alive check (rejects Linux zombie 'Z' state that fools kill -0)
proc_is_alive() {
    _pid="$1"
    [ -n "$_pid" ] || return 1
    kill -0 "$_pid" 2>/dev/null || return 1
    if [ -r "/proc/${_pid}/stat" ]; then
        _st="$(awk '{for(i=1;i<=NF;i++) if($i ~ /\)$/) {print $(i+1); exit}}' "/proc/${_pid}/stat" 2>/dev/null || true)"
        [ "$_st" = "Z" ] && return 1
        [ "$_st" = "X" ] && return 1
    fi
    return 0
}

# Clean env runner for Xvfb and entropic-presentd so host X server NEVER loads Turnip/Zink GPU vault
run_clean_display_proc() {
    env -u LD_LIBRARY_PATH \
        -u MESA_LOADER_DRIVER_OVERRIDE \
        -u GALLIUM_DRIVER \
        -u VK_ICD_FILENAMES \
        -u VK_DRIVER_FILES \
        -u LIBGL_DRIVERS_PATH \
        -u LIBVA_DRIVERS_PATH \
        -u __EGL_VENDOR_LIBRARY_DIRS \
        -u FD_DEV_FEATURES \
        -u TU_DEBUG \
        -u ZINK_DESCRIPTORS \
        -u MESA_VK_WSI_DEBUG \
        -u MESA_VK_WSI_PRESENT_MODE \
        -u LD_PRELOAD \
        LIBGL_ALWAYS_SOFTWARE=1 \
        "$@"
}

# Clean GUI runner for desktop shell processes (mate-session, marco, mate-panel, caja):
# strips GPU vault LD_LIBRARY_PATH to prevent glibc/Mesa ABI skew, while PRESERVING
# libentropic_shm.so in LD_PRELOAD so X11 MIT-SHM shmget() never triggers Android seccomp SIGSYS.
run_clean_gui_proc() {
    if [ -n "${PRELOAD_CHAIN:-}" ]; then
        env -u LD_LIBRARY_PATH \
            -u MESA_LOADER_DRIVER_OVERRIDE \
            -u GALLIUM_DRIVER \
            -u VK_ICD_FILENAMES \
            -u VK_DRIVER_FILES \
            -u LIBGL_DRIVERS_PATH \
            -u LIBVA_DRIVERS_PATH \
            -u __EGL_VENDOR_LIBRARY_DIRS \
            -u FD_DEV_FEATURES \
            -u TU_DEBUG \
            -u ZINK_DESCRIPTORS \
            -u MESA_VK_WSI_DEBUG \
            -u MESA_VK_WSI_PRESENT_MODE \
            LD_PRELOAD="$PRELOAD_CHAIN" \
            LIBGL_ALWAYS_SOFTWARE=1 \
            "$@"
    else
        run_clean_display_proc "$@"
    fi
}

# Hydrant-scoped process lookup/kill: matches ONLY processes belonging to THIS hydrant's
# unique DISPLAY=:<N> so concurrent/suspended distros never see or signal each other in /proc.
# Supports both exact names ("xfwm4") and pipe-separated alternates ("openbox|xfwm4|marco").
hydrant_pgrep() {
    _target="$1"
    _want_disp="DISPLAY=${DISPLAY:-${DISP_STR:-:0}}"
    _found=1
    for _p in /proc/[0-9]*; do
        _pid="${_p#/proc/}"
        [ -r "${_p}/comm" ] || continue
        _comm="$(cat "${_p}/comm" 2>/dev/null || true)"
        [ -n "$_comm" ] || continue
        case "|${_target}|" in
            *"|${_comm}|"*) ;;
            *) continue ;;
        esac
        if [ -r "${_p}/environ" ]; then
            if tr '\0' '\n' < "${_p}/environ" 2>/dev/null | grep -Fx "$_want_disp" >/dev/null 2>&1; then
                printf '%s\n' "$_pid"
                _found=0
            fi
        fi
    done
    return "$_found"
}

hydrant_pkill() {
    _target="$1"
    for _pid in $(hydrant_pgrep "$_target" 2>/dev/null || true); do
        kill -TERM "$_pid" 2>/dev/null || true
    done
}

# 2. Start headless Xvfb on per-hydrant display slot (isolated from GPU vault & other hydrants)
DISP_NUM="${ENTROPIC_DISPLAY_NUM:-0}"
DISP_STR=":${DISP_NUM}"
mkdir -p /tmp/.X11-unix /tmp/entropic /dev/shm
chmod 1777 /tmp/.X11-unix /tmp/entropic /dev/shm 2>/dev/null || true
rm -f "/tmp/.X${DISP_NUM}-lock" "/tmp/.X11-unix/X${DISP_NUM}" \
      /tmp/entropic/Xvfb_screen0 /dev/shm/Xvfb_screen0 \
      /tmp/entropic/entropic-fb.ring /tmp/entropic/entropic-display.sock \
      /tmp/entropic/entropic-dmabuf.sock /tmp/entropic/entropic-display.hdr \
      /tmp/entropic/presentd.log /tmp/entropic/xvfb.log \
      /tmp/entropic/session.pids /tmp/entropic/shutdown.flag \
      /dev/shm/.entropic_sysv_v2 /dev/shm/.entropic_sysv_v3 /dev/shm/entropic_seg_* 2>/dev/null || true
rmdir /tmp/entropic/.presentd-build.lock /tmp/entropic/.wl-presentd-build.lock /tmp/entropic/.shm-build.lock /tmp/entropic/.v4l2-build.lock \
      /tmp/entropic/.egl-present-build.lock /tmp/entropic/.glx-bridge-build.lock /tmp/entropic/.codec-build.lock /tmp/entropic/.codec-shim-build.lock /tmp/entropic/.vk-vram-build.lock 2>/dev/null || true

FB_DIR="/dev/shm"
if [ ! -d "$FB_DIR" ] || [ ! -w "$FB_DIR" ]; then
    FB_DIR="/tmp/entropic"
fi
XWD_PATH="${FB_DIR}/Xvfb_screen0"
SHM_ACTIVE=0

start_xvfb_attempt() {
    _use_shm="$1"
    rm -f "/tmp/.X${DISP_NUM}-lock" "/tmp/.X11-unix/X${DISP_NUM}" "$XWD_PATH" /tmp/entropic/xvfb.log 2>/dev/null || true
    if [ "$_use_shm" = "1" ] && [ -f "$SHM_SO" ]; then
        run_clean_display_proc env LD_PRELOAD="$SHM_SO" \
            Xvfb "$DISP_STR" -screen 0 "${DISP_W}x${DISP_H}x24+32" -fbdir "$FB_DIR" -ac -nolisten tcp -noreset \
            +extension MIT-SHM +extension GLX +extension RANDR +extension DAMAGE +extension XFIXES +extension XTEST \
            >/tmp/entropic/xvfb.log 2>&1 &
    else
        run_clean_display_proc \
            Xvfb "$DISP_STR" -screen 0 "${DISP_W}x${DISP_H}x24+32" -fbdir "$FB_DIR" -ac -nolisten tcp -noreset \
            +extension GLX +extension RANDR +extension DAMAGE +extension XFIXES +extension XTEST \
            >/tmp/entropic/xvfb.log 2>&1 &
    fi
    XVFB_PID=$!

    WAIT_I=0
    while [ "$WAIT_I" -lt 80 ]; do
        if ! proc_is_alive "$XVFB_PID"; then
            return 1
        fi
        if [ -S "/tmp/.X11-unix/X${DISP_NUM}" ] && [ -s "$XWD_PATH" ]; then
            return 0
        fi
        sleep 0.1
        WAIT_I=$((WAIT_I + 1))
    done
    return 1
}

if [ -f "$SHM_SO" ] && start_xvfb_attempt 1; then
    SHM_ACTIVE=1
else
    if [ -f "$SHM_SO" ]; then
        printf '[ENTROPIC:DISPLAY:WARN] Xvfb with MIT-SHM preload failed; retrying clean Xvfb:\n'
        cat /tmp/entropic/xvfb.log 2>/dev/null | tail -n 10 || true
        kill -KILL "${XVFB_PID:-0}" 2>/dev/null || true
    fi
    if ! start_xvfb_attempt 0; then
        printf '[ENTROPIC:DISPLAY:ERR] Xvfb failed to start:\n'
        cat /tmp/entropic/xvfb.log 2>/dev/null || true
        exit 1
    fi
    SHM_ACTIVE=0
fi
printf '[ENTROPIC:DISPLAY] Xvfb %s alive (%sx%s, arena=%s, mit_shm=%s, pid=%s)\n' \
    "$DISP_STR" "$DISP_W" "$DISP_H" "$XWD_PATH" "$SHM_ACTIVE" "$XVFB_PID"

# 3. Start entropic-presentd v2 in clean system env (memfd ctrl arena + SCM_RIGHTS + VSync credits)
run_clean_display_proc "$PRESENTD_BIN" "$DISP_STR" "$XWD_PATH" /tmp/entropic/entropic-display.sock "$TARGET_FPS" \
    >/tmp/entropic/presentd.log 2>&1 &
PRESENTD_PID=$!

DESKTOP_PID=""
DBUS_PID=""
WATCHDOG_PID=""
write_session_pids() {
    {
        printf '%s\n' "$$"
        [ -n "${XVFB_PID:-}" ] && printf '%s\n' "$XVFB_PID"
        [ -n "${PRESENTD_PID:-}" ] && printf '%s\n' "$PRESENTD_PID"
        [ -n "${DBUS_PID:-}" ] && printf '%s\n' "$DBUS_PID"
        [ -n "${WATCHDOG_PID:-}" ] && printf '%s\n' "$WATCHDOG_PID"
        [ -n "${DESKTOP_PID:-}" ] && printf '%s\n' "$DESKTOP_PID"
    } > /tmp/entropic/session.pids 2>/dev/null || true
}
write_session_pids

cleanup_display() {
    trap - EXIT INT TERM
    [ -n "${WATCHDOG_PID:-}" ] && kill -TERM "$WATCHDOG_PID" 2>/dev/null || true
    [ -n "${DESKTOP_PID:-}" ] && kill -TERM "$DESKTOP_PID" 2>/dev/null || true
    [ -n "${DBUS_PID:-}" ] && kill -TERM "$DBUS_PID" 2>/dev/null || true
    [ -n "${PRESENTD_PID:-}" ] && kill -TERM "$PRESENTD_PID" 2>/dev/null || true
    [ -n "${XVFB_PID:-}" ] && kill -TERM "$XVFB_PID" 2>/dev/null || true
    sleep 0.3
    [ -n "${DBUS_PID:-}" ] && kill -0 "$DBUS_PID" 2>/dev/null && kill -KILL "$DBUS_PID" 2>/dev/null || true
    [ -n "${PRESENTD_PID:-}" ] && kill -0 "$PRESENTD_PID" 2>/dev/null && kill -KILL "$PRESENTD_PID" 2>/dev/null || true
    [ -n "${XVFB_PID:-}" ] && kill -0 "$XVFB_PID" 2>/dev/null && kill -KILL "$XVFB_PID" 2>/dev/null || true
    sync 2>/dev/null || true
    rm -f "/tmp/.X${DISP_NUM}-lock" "/tmp/.X11-unix/X${DISP_NUM}" \
          /tmp/entropic/Xvfb_screen0 /dev/shm/Xvfb_screen0 \
          /tmp/entropic/entropic-fb.ring /tmp/entropic/entropic-display.sock \
          /tmp/entropic/entropic-dmabuf.sock /tmp/entropic/entropic-display.hdr \
          /tmp/entropic/dbus-session.sock \
          /tmp/entropic/session.pids \
          /dev/shm/.entropic_sysv_v2 /dev/shm/.entropic_sysv_v3 /dev/shm/entropic_seg_* 2>/dev/null || true
    if [ -f /tmp/entropic/shutdown.flag ]; then
        rm -f /tmp/entropic/shutdown.flag 2>/dev/null || true
        exit 0
    fi
}
trap cleanup_display EXIT INT TERM

# 4. Xvfb GPU Gate for desktop clients (Turnip+Zink Rung 1, fifo WSI default for thermal safety)
export DISPLAY="$DISP_STR"
export QT_X11_NO_MITSHM=0
export GDK_BACKEND=x11
export SDL_AUDIODRIVER=alsa
export AUDIODEV=default
rm -f /tmp/entropic/qt-gl.env 2>/dev/null || true
if [ "${ENTROPIC_SAFE_GRAPHICS:-0}" != "1" ]; then
    unset LIBGL_ALWAYS_SOFTWARE QT_QUICK_BACKEND GDK_GL GSK_RENDERER
    export LIBGL_DRI3_DISABLE=1
    export SDL_VIDEO_X11_FORCE_EGL=1
    export MESA_VK_WSI_DEBUG="${MESA_VK_WSI_DEBUG:-sw}"
    export MESA_VK_WSI_PRESENT_MODE="${MESA_VK_WSI_PRESENT_MODE:-fifo}"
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
    fi

    # Probe live windowed X11-EGL and X11-GLX against Xvfb so Qt6 (Kdenlive) latches hardware Turnip+Zink EGL cleanly
    _HAS_XCB_EGL=0
    for _qplug in /usr/lib/aarch64-linux-gnu/qt6/plugins/xcbglintegrations/libqxcb-egl-integration.so \
                  /usr/lib/aarch64-linux-gnu/qt5/plugins/xcbglintegrations/libqxcb-egl-integration.so \
                  /usr/lib/qt6/plugins/xcbglintegrations/libqxcb-egl-integration.so; do
        if [ -f "$_qplug" ]; then
            _HAS_XCB_EGL=1
            break
        fi
    done

    _EGL_X11_OK=0
    _EGL_X11_REND=""
    if command -v eglinfo >/dev/null 2>&1; then
        _EGL_OUT="$(eglinfo -p x11 -B 2>&1 || true)"
        _EGL_X11_REND="$(printf '%s\n' "$_EGL_OUT" | grep -iE 'OpenGL.*renderer|zink|adreno|turnip' | head -n 1 || true)"
        if printf '%s' "$_EGL_X11_REND" | grep -qiE 'zink|adreno|turnip|freedreno|mali|panvk|virgl' && \
           ! printf '%s' "$_EGL_X11_REND" | grep -qiE 'llvmpipe|softpipe|swrast'; then
            _EGL_X11_OK=1
        fi
    else
        _EGL_X11_OK=1
    fi

    _GLX_X11_OK=0
    _GLX_X11_REND=""
    if command -v glxinfo >/dev/null 2>&1; then
        _GLX_OUT="$(glxinfo -B 2>&1 || true)"
        _GLX_X11_REND="$(printf '%s\n' "$_GLX_OUT" | grep -i 'OpenGL renderer string' | head -n 1 || true)"
        if printf '%s' "$_GLX_X11_REND" | grep -qiE 'zink|adreno|turnip|freedreno|mali|panvk|virgl' && \
           ! printf '%s' "$_GLX_X11_REND" | grep -qiE 'llvmpipe|softpipe|swrast'; then
            _GLX_X11_OK=1
        fi
    fi

    if [ "$_EGL_X11_OK" = "1" ] || [ "$_GLX_X11_OK" != "1" ]; then
        export QT_XCB_GL_INTEGRATION=xcb_egl
        printf 'export QT_XCB_GL_INTEGRATION="xcb_egl"\n' > /tmp/entropic/qt-gl.env
    else
        unset QT_XCB_GL_INTEGRATION
        printf 'unset QT_XCB_GL_INTEGRATION\n' > /tmp/entropic/qt-gl.env
    fi
    printf '[ENTROPIC:GPU:GATE] pipe=%s target=%sHz wsi=%s mit_shm=%s qt_gl=%s | X11-EGL(ok=%s)=[%s] | X11-GLX(ok=%s)=[%s]\n' \
        "${ENTROPIC_ACTIVE_PIPE:-unknown}" "$TARGET_FPS" "$MESA_VK_WSI_PRESENT_MODE" "$SHM_ACTIVE" \
        "${QT_XCB_GL_INTEGRATION:-xcb_glx}" "$_EGL_X11_OK" "${_EGL_X11_REND:-n/a}" "$_GLX_X11_OK" "${_GLX_X11_REND:-n/a}"
fi

# 5. Verify entropic-presentd v2 display socket came online (zombie-safe + full forensic dump on fail)
WAIT_P=0
PRESENTD_DIED=0
while [ "$WAIT_P" -lt 60 ]; do
    if [ -S /tmp/entropic/entropic-display.sock ]; then
        break
    fi
    if ! proc_is_alive "$PRESENTD_PID"; then
        PRESENTD_DIED=1
        break
    fi
    sleep 0.1
    WAIT_P=$((WAIT_P + 1))
done
if proc_is_alive "$PRESENTD_PID" && [ -S /tmp/entropic/entropic-display.sock ]; then
    cat /tmp/entropic/presentd.log 2>/dev/null | head -n 20 || true
else
    printf '[ENTROPIC:DISPLAY:ERR] entropic-presentd failed (died=%s wait_ticks=%s xvfb_alive=%s):\n' \
        "$PRESENTD_DIED" "$WAIT_P" "$(proc_is_alive "$XVFB_PID" && echo 1 || echo 0)"
    if [ "$PRESENTD_DIED" = "1" ]; then
        set +e
        wait "$PRESENTD_PID"
        printf '[ENTROPIC:DISPLAY:ERR] presentd exit_code=%s\n' "$?"
        set -e
    fi
    printf '[ENTROPIC:DISPLAY:ERR] --- presentd.log ---\n'
    cat /tmp/entropic/presentd.log 2>/dev/null || printf '(empty)\n'
    printf '[ENTROPIC:DISPLAY:ERR] --- xvfb.log ---\n'
    cat /tmp/entropic/xvfb.log 2>/dev/null | tail -n 15 || printf '(empty)\n'
    printf '[ENTROPIC:DISPLAY:ERR] --- runtime ls ---\n'
    ls -la /tmp/entropic /dev/shm /tmp/.X11-unix 2>&1 | head -n 30 || true
    exit 1
fi

# 6. Start isolated session D-Bus + invoke bespoke per-distro hook (/tmp/entropic/distro-hook.sh)
mkdir -p "${HOME}/.config" "${HOME}/.cache" "${HOME}/.local/share" "${HOME}/Inbox" /tmp/entropic/runtime
chmod 0700 /tmp/entropic/runtime 2>/dev/null || true
# ~/Downloads etc. are host bind mounts (see ContainerSupervisor ANDROID_MEDIA_BINDS).
# Only migrate away legacy links into /sdcard; never create new ones, never delete contents.
for _mp in Pictures Videos Downloads Documents Music; do
    if [ -L "${HOME}/${_mp}" ]; then
        case "$(readlink "${HOME}/${_mp}" 2>/dev/null)" in
            /sdcard/*|/storage/*) rm -f "${HOME}/${_mp}" 2>/dev/null || true ;;
        esac
    fi
    [ -e "${HOME}/${_mp}" ] || mkdir -p "${HOME}/${_mp}" 2>/dev/null || true
done
export XDG_RUNTIME_DIR="/tmp/entropic/runtime"
export XDG_DATA_DIRS="${XDG_DATA_DIRS:-/usr/local/share:/usr/share}"
# Suppress 8-10 dead Android-unsupported background daemons (GVFS monitors, AT-SPI a11y bus,
# xdg-desktop-portal, PulseAudio/PipeWire autospawn) per hydrant so 3+ concurrent distros stay
# well below Android's 32-phantom-process limit without losing audio (which uses Entropic's own bridge).
export GVFS_DISABLE_FUSE=1
export GIO_USE_VOLUME_MONITOR=unix
export GIO_USE_VFS=local
export NO_AT_BRIDGE="${NO_AT_BRIDGE:-1}"
export GTK_A11Y="${GTK_A11Y:-none}"
export GTK_USE_PORTAL=0
export PULSE_AUTOSPAWN=0
export PIPEWIRE_RUNTIME_DIR="/nonexistent"

rm -f /tmp/entropic/dbus-session.sock /tmp/entropic/desktop.log \
      /tmp/entropic/wm-rescue.log /tmp/entropic/panel-rescue.log \
      /tmp/entropic/caja-rescue.log /tmp/entropic/desktop-rescue.log 2>/dev/null || true

if [ -z "${DBUS_SESSION_BUS_ADDRESS:-}" ]; then
    if command -v dbus-daemon >/dev/null 2>&1; then
        run_clean_display_proc env HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            GVFS_DISABLE_FUSE=1 GIO_USE_VOLUME_MONITOR=unix GIO_USE_VFS=local \
            NO_AT_BRIDGE=1 GTK_A11Y=none GTK_USE_PORTAL=0 PULSE_AUTOSPAWN=0 PIPEWIRE_RUNTIME_DIR=/nonexistent \
            dbus-daemon --session --address="unix:path=/tmp/entropic/dbus-session.sock" --nofork --nopidfile \
            >/tmp/entropic/dbus.log 2>&1 &
        DBUS_PID=$!
        WAIT_D=0
        while [ "$WAIT_D" -lt 25 ]; do
            [ -S /tmp/entropic/dbus-session.sock ] && break
            proc_is_alive "$DBUS_PID" || break
            sleep 0.1
            WAIT_D=$((WAIT_D + 1))
        done
        if [ -S /tmp/entropic/dbus-session.sock ]; then
            export DBUS_SESSION_BUS_ADDRESS="unix:path=/tmp/entropic/dbus-session.sock"
            export DBUS_SESSION_BUS_PID="$DBUS_PID"
            printf '[ENTROPIC:DBUS] Isolated session bus ready (pid=%s)\n' "$DBUS_PID"
        else
            printf '[ENTROPIC:DBUS:WARN] dbus-daemon socket did not bind; falling back to dbus-launch\n'
            cat /tmp/entropic/dbus.log 2>/dev/null | tail -n 6 || true
            DBUS_PID=""
        fi
    fi
    if [ -z "${DBUS_SESSION_BUS_ADDRESS:-}" ] && command -v dbus-launch >/dev/null 2>&1; then
        eval "$(run_clean_display_proc dbus-launch --sh-syntax)"
        export DBUS_SESSION_BUS_ADDRESS
        DBUS_PID="${DBUS_SESSION_BUS_PID:-}"
    fi
fi
write_session_pids

if [ -n "$DISP_DPI" ] && command -v xrdb >/dev/null 2>&1; then
    printf 'Xft.dpi: %s\n' "$DISP_DPI" | xrdb -merge 2>/dev/null || true
fi

# Execute bespoke per-distro hook if staged by ContainerSupervisor
ENTROPIC_CLEAN_SESSION_SHELL=0
if [ -f /tmp/entropic/distro-hook.sh ]; then
    . /tmp/entropic/distro-hook.sh
    if type entropic_distro_prepare >/dev/null 2>&1; then
        entropic_distro_prepare || true
    elif type distro_pre_start >/dev/null 2>&1; then
        distro_pre_start || true
    fi
fi

# Universal FatGUI / ThinGUI runtime applicator (genuine full native desktop across ALL 22 distros)
entropic_apply_universal_gui_tier() {
    _tier="${ENTROPIC_GUI_TIER:-thin}"
    mkdir -p "${HOME}/.config/gtk-3.0" "${HOME}/.config/gtk-4.0" /usr/share/backgrounds 2>/dev/null || true
    if [ "$_tier" = "fat" ]; then
        if [ ! -s /usr/share/backgrounds/entropic-fat-wallpaper.png ] && command -v base64 >/dev/null 2>&1; then
            base64 -d << 'EFATPNG' > /usr/share/backgrounds/entropic-fat-wallpaper.png 2>/dev/null || rm -f /usr/share/backgrounds/entropic-fat-wallpaper.png
iVBORw0KGgoAAAANSUhEUgAAACAAAAASCAYAAAA6yNxSAAAAAXNSR0IArs4c6QAAAARnQU1BAACxjwv8YQUAAAAJcEhZcwAADsMAAA7DAcdvqGQAAATBSURBVEhLddPnVxpZGMdx3t0yDWtQBFFBkF5VFJQiXUCMLbGkmGw2W7K7//+L3z73DqA5e/bF58wwnDPf596Z8SzlB1jK9bGY7ZEu6WDhFa+S68Kb78Ip9uCUBrAPhrDLY1iVCayTtzDr1zCbtzBb72F07mH0HmH0HyH7T4SOvQfIznvI1h1k8xqyNoGsjCDLfXh0NNOZamMh3XJlWvAq2TacXAdOQQ3Qp/g5xUdu/JTijRsKv4PRfYAx+AA5+gR58Qw5+QpxOTX5AjH+DDH8ANF/gOjcQTSvIE7GNEC6jUUVTJ1NNeGdSZ/BoSGcXBt2oQO71INFA1jHY5gnl7TyGxgqTiuWw48UptDbbxDX3yFufwe/m7r9DfzmV/CrX8AvPoOfP4F334HTEJ6FZBOuBryJuitZh6OkGnDSTdjZM9j5Niw1wOE5TDUArd5o0gC05VKtfPzsxlXs3Z/g93+BP/7teqDze7p2R/9dz4Z4AG/f0gAqGK+R0zlHSZBkDXaqDjvThJVrwSp2YB70YR6NYNAOqAH0sz2nraVtF1ff3BXf/9Bh9vQP2AeijjQEe/8HGO0Eu3wGGz6CdWkA794JvDGlCidWmbP3qrDjJHECK1WDlWnAzLdglrowygMY1TFk/a1+sfRzpWfP6Xnzm++0AxR6+AH2SFGNzu/p2t13sOuvYBefwAb3YO1rGiBKwd1jcjRnK1GXtXcMiwYxk6cwM3UY+TMYpQ69wQNIGkLQEKLtDsFHH2mIZ73N7JZWSlvuovDNN7CrLxT/CEbbzzo3YI0JPE6kDCd8qNnhgzlLiZDdQ5jRMkwaxEhUYaRPYeQakKU25GEPojKEoM9KnF27L9aABhk+gY0ppFY6ISo6omsq3LsDa12B1cdgFfoMnR0Kbu+TEinC3irC2irA2laKMHdIuAQzsg8jeggjfgSZqkJma5CFJsR+G4K+Z1EdgtcuwBuX4GdX9ILRCtUqFdpqHW1OwGojsGofrNwGKzXgUUE7VCB5WJu5qSzMmRDZysHYzsMIF2HsliBjB5B6kApE5gQiX4coNsEP2uDlLvhRD5xWxysDvUrtqOtG95tgxRpYtgKWOqQBVDCYJRlYASUNM5CCuUHoaChBspmGEcpAbmUhd/KQkQJktARBw4h4GSJ5BJGugGer4LkTcgqedzH6rYOZYx1l8X2wWAEskoFHRzfShIL+JEnAXI9rhv+VjThkIEGSkEESSkFspSG2sxDhHEQkD7FbAI+SWPEnOhbNUzALFk6DbSfBQntgwSgNoKLr0+janmasxaaic3JmnfhjmtjYgwiQYFzjmwnw0M9YKA62qWIxsEAUbCMC5t8BW9sG84XgmUVNHwV9FPPtwnijRKbCkP+xA+ELv1gLg7+2ruzQ+SzkxtibTbDVINhKAGx5g/hpAB0ls+iqEiY7kCvKNtmaEyuhVzY1/pOgxpZVZBpa8pN1sEVlDWxB8YF5ffC8hN2oMYsuU3A55FqikBYkAYhFZUPjmh98QVnXdMCrqMibF87MqstepQFUmKKGjr4KU1Cq4KIyDS4ofggvhbQ1l+Mj05vTTZm98v8sZXnO87JasjQNz6ILyktUh52XILcVCuqbTm9sLhF1/D/q/5kl/AsDPj2VWJ3p7AAAAABJRU5ErkJggg==
EFATPNG
        fi

        _gtk_t="Adwaita-dark"
        [ -d /usr/share/themes/Arc-Dark ] && _gtk_t="Arc-Dark"
        [ -d /usr/share/themes/Pop-dark ] && _gtk_t="Pop-dark"
        [ -d /usr/share/themes/io.elementary.stylesheet.blueberry ] && _gtk_t="io.elementary.stylesheet.blueberry"
        [ -d /usr/share/themes/Kali-Dark ] && _gtk_t="Kali-Dark"
        [ -d /usr/share/themes/Yaru-dark ] && _gtk_t="Yaru-dark"

        _ico_t="Adwaita"
        [ -d /usr/share/icons/breeze-dark ] && _ico_t="breeze-dark"
        [ -d /usr/share/icons/elementary ] && _ico_t="elementary"
        [ -d /usr/share/icons/Pop ] && _ico_t="Pop"
        [ -d /usr/share/icons/Papirus ] && _ico_t="Papirus"
        [ -d /usr/share/icons/Papirus-Dark ] && _ico_t="Papirus-Dark"
        [ -d /usr/share/icons/Yaru ] && _ico_t="Yaru"

        _font_n="DejaVu Sans 10"
        if fc-list : family 2>/dev/null | grep -qi '^Ubuntu$'; then _font_n="Ubuntu 11"
        elif fc-list : family 2>/dev/null | grep -qi '^Inter$'; then _font_n="Inter 10"
        elif fc-list : family 2>/dev/null | grep -qi '^Noto Sans$'; then _font_n="Noto Sans 10"
        fi

        for _gd in "${HOME}/.config/gtk-3.0" "${HOME}/.config/gtk-4.0"; do
            cat << EGTKEOF > "${_gd}/settings.ini" 2>/dev/null || true
[Settings]
gtk-theme-name=${_gtk_t}
gtk-icon-theme-name=${_ico_t}
gtk-font-name=${_font_n}
gtk-application-prefer-dark-theme=1
EGTKEOF
        done

        # Recursive native distro wallpaper discovery (excludes 32px emergency fallbacks)
        _wall="/usr/share/backgrounds/entropic-fat-wallpaper.png"
        [ -s /usr/share/backgrounds/entropic-ubuntu-fat.png ] && _wall="/usr/share/backgrounds/entropic-ubuntu-fat.png"
        _found_wall=""
        for _wroot in /usr/share/backgrounds /usr/share/desktop-base /usr/share/wallpapers; do
            [ -d "$_wroot" ] || continue
            _found_wall="$(find "$_wroot" \( -type f -o -type l \) \( -iname '*warty*.png' -o -iname '*numbat*.png' -o -iname '*kali*.png' -o -iname '*kali*.jpg' -o -iname '*ceratopsian*.png' -o -iname '*emerald*.png' -o -iname '*debian*.png' -o -iname '*arch*.png' -o -iname '*arch*.jpg' -o -iname '*void*.png' -o -iname '*fedora*.png' -o -iname '*fedora*.jpg' -o -iname '*suse*.png' -o -iname '*suse*.jpg' -o -iname '*elementary*.jpg' -o -iname '*elementary*.png' \) ! -name 'entropic-*' 2>/dev/null | head -n 1 || true)"
            [ -n "$_found_wall" ] && break
        done
        if [ -z "$_found_wall" ] && [ -d /usr/share/backgrounds ]; then
            _found_wall="$(find /usr/share/backgrounds \( -type f -o -type l \) \( -iname '*.jpg' -o -iname '*.png' \) ! -name 'entropic-*' 2>/dev/null | head -n 1 || true)"
        fi
        [ -n "$_found_wall" ] && [ -s "$_found_wall" ] && _wall="$_found_wall"

        case "$DE_FLAVOR" in
            xfce)
                _xfd="${HOME}/.config/xfce4/xfconf/xfce-perchannel-xml"
                mkdir -p "$_xfd" 2>/dev/null || true
                _xfwm_t="Entropic-Dark"
                [ -d /usr/share/themes/Arc-Dark/xfwm4 ] && _xfwm_t="Arc-Dark"
                [ -d /usr/share/themes/Kali-Dark/xfwm4 ] && _xfwm_t="Kali-Dark"
                [ -d "/usr/share/themes/${_xfwm_t}/xfwm4" ] || _xfwm_t="Default"

                cat << EXFWMEOF > "${_xfd}/xfwm4.xml" 2>/dev/null || true
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfwm4" version="1.0">
  <property name="general" type="empty">
    <property name="use_compositing" type="bool" value="false"/>
    <property name="vblank_mode" type="string" value="off"/>
    <property name="theme" type="string" value="${_xfwm_t}"/>
    <property name="title_font" type="string" value="${_font_n}"/>
    <property name="button_layout" type="string" value="O|HMC"/>
  </property>
</channel>
EXFWMEOF

                cat << EXSETEOF > "${_xfd}/xsettings.xml" 2>/dev/null || true
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xsettings" version="1.0">
  <property name="Net" type="empty">
    <property name="ThemeName" type="string" value="${_gtk_t}"/>
    <property name="IconThemeName" type="string" value="${_ico_t}"/>
  </property>
  <property name="Gtk" type="empty">
    <property name="FontName" type="string" value="${_font_n}"/>
  </property>
</channel>
EXSETEOF

                # Sleek single dark 32px desktop top bar (Whisker Menu if installed, else applicationsmenu; removes clunky bottom panel)
                _xf_menu="applicationsmenu"
                if [ -f /usr/lib/aarch64-linux-gnu/xfce4/panel/plugins/libwhiskermenu.so ] || \
                   [ -f /usr/lib/xfce4/panel/plugins/libwhiskermenu.so ] || \
                   [ -f /usr/lib64/xfce4/panel/plugins/libwhiskermenu.so ]; then
                    _xf_menu="whiskermenu"
                fi
                cat << EXPNLEOF > "${_xfd}/xfce4-panel.xml" 2>/dev/null || true
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfce4-panel" version="1.0">
  <property name="configver" type="int" value="2"/>
  <property name="panels" type="array">
    <value type="int" value="1"/>
    <property name="dark-mode" type="bool" value="true"/>
    <property name="panel-1" type="empty">
      <property name="position" type="string" value="p=6;x=0;y=0"/>
      <property name="length" type="uint" value="100"/>
      <property name="position-locked" type="bool" value="true"/>
      <property name="size" type="uint" value="30"/>
      <property name="background-style" type="uint" value="1"/>
      <property name="background-rgba" type="array">
        <value type="double" value="0.067"/>
        <value type="double" value="0.098"/>
        <value type="double" value="0.141"/>
        <value type="double" value="1.0"/>
      </property>
      <property name="plugin-ids" type="array">
        <value type="int" value="1"/>
        <value type="int" value="2"/>
        <value type="int" value="3"/>
        <value type="int" value="4"/>
        <value type="int" value="5"/>
        <value type="int" value="6"/>
      </property>
    </property>
  </property>
  <property name="plugins" type="empty">
    <property name="plugin-1" type="string" value="${_xf_menu}"/>
    <property name="plugin-2" type="string" value="tasklist">
      <property name="flat-buttons" type="bool" value="true"/>
      <property name="show-handle" type="bool" value="false"/>
    </property>
    <property name="plugin-3" type="string" value="separator">
      <property name="expand" type="bool" value="true"/>
      <property name="style" type="uint" value="0"/>
    </property>
    <property name="plugin-4" type="string" value="pager"/>
    <property name="plugin-5" type="string" value="systray"/>
    <property name="plugin-6" type="string" value="clock"/>
  </property>
</channel>
EXPNLEOF

                cat << EXDTEOF > "${_xfd}/xfce4-desktop.xml" 2>/dev/null || true
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfce4-desktop" version="1.0">
  <property name="backdrop" type="empty">
    <property name="screen0" type="empty">
      <property name="monitorscreen" type="empty">
        <property name="workspace0" type="empty">
          <property name="color-style" type="int" value="1"/>
          <property name="image-style" type="int" value="5"/>
          <property name="last-image" type="string" value="${_wall}"/>
        </property>
      </property>
      <property name="monitor0" type="empty">
        <property name="workspace0" type="empty">
          <property name="color-style" type="int" value="1"/>
          <property name="image-style" type="int" value="5"/>
          <property name="last-image" type="string" value="${_wall}"/>
        </property>
      </property>
      <property name="monitorVirtual1" type="empty">
        <property name="workspace0" type="empty">
          <property name="color-style" type="int" value="1"/>
          <property name="image-style" type="int" value="5"/>
          <property name="last-image" type="string" value="${_wall}"/>
        </property>
      </property>
    </property>
  </property>
</channel>
EXDTEOF

                cat << 'EXFCSS' > "${HOME}/.config/gtk-3.0/gtk.css" 2>/dev/null || true
.xfce4-panel { background-color: #111924; color: #E2E8F0; border-bottom: 1px solid #1E2D40; }
.xfce4-panel button { background: transparent; color: #E2E8F0; border: none; border-radius: 4px; padding: 2px 8px; }
.xfce4-panel button:hover, .xfce4-panel button:checked { background-color: #1D3552; color: #00E5FF; }
EXFCSS
                ;;
            mate)
                if [ "${ENTROPIC_DISTRO_ID:-}" != "ubuntu_lts" ] && [ "${ENTROPIC_DISTRO_ID:-}" != "ubuntu_rolling" ] && command -v gsettings >/dev/null 2>&1; then
                    run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                        HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                        gsettings set org.mate.interface gtk-theme "$_gtk_t" 2>/dev/null || true
                    run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                        HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                        gsettings set org.mate.interface icon-theme "$_ico_t" 2>/dev/null || true
                    run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                        HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                        gsettings set org.mate.background draw-background true 2>/dev/null || true
                    run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                        HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                        gsettings set org.mate.background picture-filename "$_wall" 2>/dev/null || true
                    run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                        HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                        gsettings set org.mate.background picture-options 'zoom' 2>/dev/null || true
                fi
                ;;
            lxqt)
                mkdir -p "${HOME}/.config/lxqt" "${HOME}/.config/openbox" "${HOME}/.config/pcmanfm-qt/lxqt" 2>/dev/null || true
                cat << ELXQTEOF > "${HOME}/.config/lxqt/lxqt.conf" 2>/dev/null || true
[General]
theme=dark
icon_theme=${_ico_t}
single_click_activate=false

[Qt]
style=Fusion
font="${_font_n}"
ELXQTEOF
                cat << EPCMEOF > "${HOME}/.config/pcmanfm-qt/lxqt/settings.conf" 2>/dev/null || true
[Desktop]
BgColor=#0f1722
FgColor=#f1f5f9
ShadowColor=#000000
Wallpaper=${_wall}
WallpaperMode=zoom
ShowDesktopIcons=true
EPCMEOF
                if [ -d /usr/share/themes/Entropic-Dark/openbox-3 ]; then
                    if [ ! -f "${HOME}/.config/openbox/rc.xml" ] && [ -f /etc/xdg/openbox/rc.xml ]; then
                        cp -f /etc/xdg/openbox/rc.xml "${HOME}/.config/openbox/rc.xml" 2>/dev/null || true
                    fi
                    if [ -f "${HOME}/.config/openbox/rc.xml" ]; then
                        sed -i '/<theme>/,/<\/theme>/s|<name>[^<]*</name>|<name>Entropic-Dark</name>|' "${HOME}/.config/openbox/rc.xml" 2>/dev/null || true
                    fi
                fi
                ;;
        esac

        # Seed Plank dock unless distro hook already installed a custom dock (e.g. Ubuntu Left-edge Ubuntu-Dark Dock)
        if command -v plank >/dev/null 2>&1 && [ "${ENTROPIC_PLANK_CUSTOM:-0}" != "1" ]; then
            export ENTROPIC_FAT_DOCK="plank"
            _pdir="${HOME}/.config/plank/dock1/launchers"
            mkdir -p "$_pdir" 2>/dev/null || true
            if [ -z "$(ls -A "$_pdir" 2>/dev/null || true)" ]; then
                _idx=1
                for _df in \
                    /usr/share/applications/thunar.desktop \
                    /usr/share/applications/pcmanfm-qt.desktop \
                    /usr/share/applications/caja-browser.desktop \
                    /usr/share/applications/xfce4-terminal.desktop \
                    /usr/share/applications/qterminal.desktop \
                    /usr/share/applications/mate-terminal.desktop \
                    /usr/share/applications/firefox-esr.desktop \
                    /usr/share/applications/firefox.desktop \
                    /usr/share/applications/chromium.desktop \
                    /usr/share/applications/org.kde.kdenlive.desktop \
                    /usr/share/applications/synaptic.desktop \
                    /usr/share/applications/xfce4-taskmanager.desktop \
                    /usr/share/applications/qps.desktop \
                    /usr/share/applications/mousepad.desktop \
                    /usr/share/applications/featherpad.desktop \
                    /usr/share/applications/pluma.desktop \
                    /usr/share/applications/galculator.desktop; do
                    if [ -f "$_df" ]; then
                        _bn="$(basename "$_df" .desktop)"
                        printf '[PlankDockItemPreferences]\nLauncher=file://%s\n' "$_df" > "${_pdir}/0${_idx}-${_bn}.dockitem"
                        _idx=$((_idx + 1))
                    fi
                done
            fi
            if command -v dconf >/dev/null 2>&1; then
                _ptheme="Entropic-Dark"
                [ -d /usr/share/plank/themes/Entropic-Dark ] || _ptheme="Gtk+"
                run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                    HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                    dconf load /net/launchpad/plank/docks/dock1/ << EPLANKEOF 2>/dev/null || true
[/]
theme='${_ptheme}'
icon-size=42
position='bottom'
hide-mode='none'
alignment='center'
show-dock-item=false
EPLANKEOF
            fi
        fi
        printf '[ENTROPIC:GUI] tier=fat de=%s gtk=%s icons=%s wall=%s dock=%s(custom=%s)\n' \
            "$DE_FLAVOR" "$_gtk_t" "$_ico_t" "$_wall" "${ENTROPIC_FAT_DOCK:-none}" "${ENTROPIC_PLANK_CUSTOM:-0}"
    else
        unset ENTROPIC_FAT_DOCK ENTROPIC_PLANK_CUSTOM
        rm -f "${HOME}/.config/gtk-3.0/gtk.css" 2>/dev/null || true
        printf '[ENTROPIC:GUI] tier=thin de=%s\n' "$DE_FLAVOR"
    fi
}
entropic_apply_universal_gui_tier || true

if command -v dbus-update-activation-environment >/dev/null 2>&1 && [ -n "${DBUS_SESSION_BUS_ADDRESS:-}" ]; then
    env -u LD_PRELOAD -u LD_LIBRARY_PATH -u LIBGL_ALWAYS_SOFTWARE -u QT_QUICK_BACKEND -u GDK_GL -u GSK_RENDERER \
        DISPLAY="$DISPLAY" \
        DBUS_SESSION_BUS_ADDRESS="$DBUS_SESSION_BUS_ADDRESS" \
        XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
        XDG_SESSION_TYPE="${XDG_SESSION_TYPE:-x11}" \
        XDG_CURRENT_DESKTOP="${XDG_CURRENT_DESKTOP:-}" \
        DESKTOP_SESSION="${DESKTOP_SESSION:-}" \
        XDG_DATA_DIRS="$XDG_DATA_DIRS" \
        GDK_BACKEND=x11 QT_QPA_PLATFORM="${QT_QPA_PLATFORM:-xcb}" QT_X11_NO_MITSHM=0 \
        QT_XCB_GL_INTEGRATION="${QT_XCB_GL_INTEGRATION:-}" \
        SDL_AUDIODRIVER=alsa AUDIODEV=default \
        LIBGL_DRI3_DISABLE="${LIBGL_DRI3_DISABLE:-1}" \
        MESA_LOADER_DRIVER_OVERRIDE="${MESA_LOADER_DRIVER_OVERRIDE:-}" \
        GALLIUM_DRIVER="${GALLIUM_DRIVER:-}" \
        VK_ICD_FILENAMES="${VK_ICD_FILENAMES:-}" \
        VK_DRIVER_FILES="${VK_DRIVER_FILES:-}" \
        LIBGL_DRIVERS_PATH="${LIBGL_DRIVERS_PATH:-}" \
        __EGL_VENDOR_LIBRARY_DIRS="${__EGL_VENDOR_LIBRARY_DIRS:-}" \
        MESA_VK_WSI_DEBUG="${MESA_VK_WSI_DEBUG:-}" \
        MESA_VK_WSI_PRESENT_MODE="${MESA_VK_WSI_PRESENT_MODE:-fifo}" \
        TU_DEBUG="${TU_DEBUG:-}" \
        ZINK_DESCRIPTORS="${ZINK_DESCRIPTORS:-}" \
        FD_DEV_FEATURES="${FD_DEV_FEATURES:-}" \
        GVFS_DISABLE_FUSE=1 GIO_USE_VOLUME_MONITOR=unix GIO_USE_VFS=local \
        GTK_A11Y=none GTK_USE_PORTAL=0 PULSE_AUTOSPAWN=0 PIPEWIRE_RUNTIME_DIR=/nonexistent \
        HOME="$HOME" USER="$USER" LANG="${LANG:-C.UTF-8}" NO_AT_BRIDGE="${NO_AT_BRIDGE:-1}" \
        dbus-update-activation-environment \
        DISPLAY XDG_RUNTIME_DIR XDG_SESSION_TYPE XDG_CURRENT_DESKTOP DESKTOP_SESSION XDG_DATA_DIRS \
        GDK_BACKEND QT_QPA_PLATFORM QT_X11_NO_MITSHM QT_XCB_GL_INTEGRATION \
        SDL_AUDIODRIVER AUDIODEV LIBGL_DRI3_DISABLE MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER \
        VK_ICD_FILENAMES VK_DRIVER_FILES LIBGL_DRIVERS_PATH __EGL_VENDOR_LIBRARY_DIRS \
        MESA_VK_WSI_DEBUG MESA_VK_WSI_PRESENT_MODE TU_DEBUG ZINK_DESCRIPTORS FD_DEV_FEATURES \
        GVFS_DISABLE_FUSE GIO_USE_VOLUME_MONITOR GIO_USE_VFS \
        GTK_A11Y GTK_USE_PORTAL PULSE_AUTOSPAWN PIPEWIRE_RUNTIME_DIR HOME USER LANG NO_AT_BRIDGE \
        2>/dev/null || true
fi

case "$DE_FLAVOR" in
    xfce) SESSION_CMD="startxfce4" ;;
    lxqt) SESSION_CMD="startlxqt" ;;
    mate) SESSION_CMD="mate-session" ;;
    *)    SESSION_CMD="startxfce4" ;;
esac
if [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] && [ "${ENTROPIC_GUI_WM_SAFE:-1}" = "0" ] && [ -n "${ENTROPIC_PREFERRED_WM:-}" ]; then
    case "$ENTROPIC_PREFERRED_WM" in
        cinnamon2d)
            if command -v cinnamon-session-cinnamon2d >/dev/null 2>&1; then
                SESSION_CMD="cinnamon-session-cinnamon2d"
            fi
            ;;
        *)
            if command -v "$ENTROPIC_PREFERRED_WM" >/dev/null 2>&1; then
                SESSION_CMD="$ENTROPIC_PREFERRED_WM"
            fi
            ;;
    esac
fi
if ! command -v "$SESSION_CMD" >/dev/null 2>&1; then
    for cand in startxfce4 startlxqt mate-session; do
        if command -v "$cand" >/dev/null 2>&1; then
            SESSION_CMD="$cand"
            break
        fi
    done
fi

PRELOAD_CHAIN=""
if [ "$SHM_ACTIVE" = "1" ] && [ -f "$SHM_SO" ]; then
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

# Universal post-boot WM + Panel + Fat Dock safety verifier (runs once after bespoke watchdog and exits = 0 steady-state PIDs)
entropic_universal_shell_guard() {
    [ -f /tmp/entropic/shutdown.flag ] && return 0
    if ! hydrant_pgrep 'openbox|xfwm4|marco|metacity|fluxbox|gala|cinnamon'; then
        for _wm in openbox xfwm4 marco metacity fluxbox; do
            if command -v "$_wm" >/dev/null 2>&1; then
                printf '[ENTROPIC:GUARD] No WM live on %s — launching fallback %s\n' "$DISP_STR" "$_wm"
                case "$_wm" in
                    xfwm4)
                        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo \
                            xfwm4 --compositor=off --replace >/tmp/entropic/wm-rescue.log 2>&1 &
                        ;;
                    marco)
                        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo \
                            marco --no-composite --replace >/tmp/entropic/wm-rescue.log 2>&1 &
                        ;;
                    *)
                        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo \
                            "$_wm" >/tmp/entropic/wm-rescue.log 2>&1 &
                        ;;
                esac
                break
            fi
        done
    fi
    if ! hydrant_pgrep 'lxqt-panel|xfce4-panel|mate-panel|wingpanel|cinnamon|tint2|fbpanel'; then
        for _pnl in lxqt-panel xfce4-panel mate-panel tint2 fbpanel; do
            if command -v "$_pnl" >/dev/null 2>&1; then
                printf '[ENTROPIC:GUARD] No panel live on %s — launching fallback %s\n' "$DISP_STR" "$_pnl"
                run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                    GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo \
                    QT_QPA_PLATFORM=xcb QT_X11_NO_MITSHM=0 QT_XCB_GL_INTEGRATION=none QT_QUICK_BACKEND=software \
                    "$_pnl" >/tmp/entropic/panel-rescue.log 2>&1 &
                break
            fi
        done
    fi
    if [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] && [ -n "${ENTROPIC_FAT_DOCK:-}" ]; then
        if command -v "$ENTROPIC_FAT_DOCK" >/dev/null 2>&1 && ! hydrant_pgrep "$ENTROPIC_FAT_DOCK"; then
            printf '[ENTROPIC:GUARD] Launching Fat GUI dock %s\n' "$ENTROPIC_FAT_DOCK"
            run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo \
                "$ENTROPIC_FAT_DOCK" >/tmp/entropic/dock-rescue.log 2>&1 &
        fi
    fi
}

# Launch bespoke watchdog + universal fallback verifier in a single one-shot subshell
(
    if type entropic_distro_watchdog >/dev/null 2>&1; then
        entropic_distro_watchdog || true
    else
        sleep 5
    fi
    sleep 2
    entropic_universal_shell_guard || true
) &
WATCHDOG_PID=$!

launch_desktop_session_once() {
    _use_clean="$1"
    if [ "$_use_clean" = "1" ]; then
        run_clean_gui_proc env \
            DISPLAY="$DISPLAY" \
            DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" USER="$USER" PATH="$PATH" \
            XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            XDG_SESSION_TYPE="${XDG_SESSION_TYPE:-x11}" \
            XDG_CURRENT_DESKTOP="${XDG_CURRENT_DESKTOP:-}" \
            DESKTOP_SESSION="${DESKTOP_SESSION:-}" \
            XDG_DATA_DIRS="$XDG_DATA_DIRS" \
            GDK_BACKEND=x11 GDK_GL="${GDK_GL:-disable}" GSK_RENDERER="${GSK_RENDERER:-cairo}" \
            QT_QPA_PLATFORM="${QT_QPA_PLATFORM:-xcb}" QT_X11_NO_MITSHM=0 \
            QT_XCB_GL_INTEGRATION="${QT_XCB_GL_INTEGRATION:-none}" QT_QUICK_BACKEND="${QT_QUICK_BACKEND:-software}" \
            GVFS_DISABLE_FUSE=1 GIO_USE_VOLUME_MONITOR=unix GIO_USE_VFS=local \
            GTK_A11Y=none GTK_USE_PORTAL=0 PULSE_AUTOSPAWN=0 PIPEWIRE_RUNTIME_DIR=/nonexistent \
            NO_AT_BRIDGE="${NO_AT_BRIDGE:-1}" \
            "$SESSION_CMD" >/tmp/entropic/desktop.log 2>&1 &
    elif [ "${ENTROPIC_PIN_PERF_CORES:-1}" = "1" ] && [ -n "$PERF_CORES" ] && command -v taskset >/dev/null 2>&1; then
        taskset -c "$PERF_CORES" "$SESSION_CMD" >/tmp/entropic/desktop.log 2>&1 &
    else
        "$SESSION_CMD" >/tmp/entropic/desktop.log 2>&1 &
    fi
    DESKTOP_PID=$!
    write_session_pids
}

printf '[ENTROPIC:DESKTOP] Starting %s on DISPLAY=%s (distro=%s HWC=%sHz clean_shell=%s)\n' \
    "$SESSION_CMD" "$DISPLAY" "${ENTROPIC_DISTRO_ID:-unknown}" "$TARGET_FPS" "$ENTROPIC_CLEAN_SESSION_SHELL"
SESSION_START_EPOCH="$(date +%s 2>/dev/null || echo 0)"
set +e
launch_desktop_session_once "$ENTROPIC_CLEAN_SESSION_SHELL"
wait "$DESKTOP_PID"
WAIT_RC=$?
SESSION_END_EPOCH="$(date +%s 2>/dev/null || echo 99)"
SESSION_ELAPSED=$((SESSION_END_EPOCH - SESSION_START_EPOCH))

# Self-healing early-crash recovery: if an un-isolated GPU shell crashes within 12s, immediately
# re-launch under clean software shell chrome while preserving Turnip+Zink for user apps & 60Hz HWC.
if [ ! -f /tmp/entropic/shutdown.flag ] && [ "$ENTROPIC_CLEAN_SESSION_SHELL" != "1" ] && [ "$SESSION_ELAPSED" -lt 12 ]; then
    printf '[ENTROPIC:DESKTOP:RECOVER] %s exited early (rc=%s, %ss) — auto-retrying under clean shell chrome\n' \
        "$SESSION_CMD" "$WAIT_RC" "$SESSION_ELAPSED"
    tail -n 12 /tmp/entropic/desktop.log 2>/dev/null || true
    launch_desktop_session_once 1
    (sleep 4; entropic_universal_shell_guard || true) &
    wait "$DESKTOP_PID"
    WAIT_RC=$?
fi
set -e
if [ -s /tmp/entropic/desktop.log ]; then
    printf '[ENTROPIC:DESKTOP] Session exited rc=%s — desktop.log tail:\n' "$WAIT_RC"
    tail -n 20 /tmp/entropic/desktop.log 2>/dev/null || true
fi
if [ -f /tmp/entropic/shutdown.flag ]; then exit 0; fi
exit "$WAIT_RC"
