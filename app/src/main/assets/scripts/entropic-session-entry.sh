#!/bin/sh
set -eu

export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
export HOME="/home/${ENTROPIC_USER:-entropic}"
export USER="${ENTROPIC_USER:-entropic}"
export SHELL="/bin/bash"

_ENV_GUI_TIER="${ENTROPIC_GUI_TIER:-}"
_ENV_GUI_WM_SAFE="${ENTROPIC_GUI_WM_SAFE:-}"
_ENV_DE="${ENTROPIC_DE:-}"

if [ -f /etc/entropic/profile.conf ]; then
    . /etc/entropic/profile.conf
fi

if [ -f /etc/profile.d/entropic-hw.sh ]; then
    . /etc/profile.d/entropic-hw.sh
fi

if [ -f /etc/profile.d/entropic-browser.sh ]; then
    . /etc/profile.d/entropic-browser.sh
fi

# S2: the per-launch values passed by the Kotlin layer always win over the deploy-time
# defaults recorded in /etc/entropic/profile.conf (only ever rewritten for GUI_TIER).
[ -n "$_ENV_GUI_TIER" ] && export ENTROPIC_GUI_TIER="$_ENV_GUI_TIER"
[ -n "$_ENV_GUI_WM_SAFE" ] && export ENTROPIC_GUI_WM_SAFE="$_ENV_GUI_WM_SAFE"
[ -n "$_ENV_DE" ] && export ENTROPIC_DE="$_ENV_DE"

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
    printf '[ENTROPIC:WEB] Starting authenticated Zero-X11 Hardware WebView mode on 127.0.0.1\n'
    TOKEN_FILE="/tmp/entropic/web_auth.token"
    WEB_TOKEN=""
    if [ -f "$TOKEN_FILE" ] && [ ! -L "$TOKEN_FILE" ]; then
        WEB_TOKEN="$(tr -d '\r\n' < "$TOKEN_FILE" 2>/dev/null || true)"
    fi
    if [ -z "$WEB_TOKEN" ]; then
        # Standalone fallback: generate 256-bit hex secret with 0600 perms
        WEB_TOKEN="$(od -An -tx1 -N32 /dev/urandom 2>/dev/null | tr -d ' \n\r' || true)"
        if [ -n "$WEB_TOKEN" ]; then
            (umask 077; printf '%s\n' "$WEB_TOKEN" > "$TOKEN_FILE")
            chmod 600 "$TOKEN_FILE" 2>/dev/null || true
        fi
    fi
    if [ -z "$WEB_TOKEN" ]; then
        printf '[ENTROPIC:WEB:ERR] Failed to initialize per-session browser authentication secret; refusing unauthenticated shell.\n'
        exit 1
    fi

    HAS_TTYD=0
    HAS_CODE=0
    command -v ttyd >/dev/null 2>&1 && HAS_TTYD=1
    command -v code-server >/dev/null 2>&1 && HAS_CODE=1
    # R7-19: every hydrant runs as the same app UID and sees sibling distros' processes
    # through the shared /proc — a token passed via env (or argv) is readable from
    # /proc/<pid>/environ (cmdline) by any sibling distro's guest, which then gets a fully
    # authenticated shell on THIS distro's terminal (127.0.0.1 is shared; PRoot does not
    # isolate the network namespace). code-server now takes its secret from a 0600 config
    # file (same trust domain as web_auth.token) instead of the PASSWORD environment
    # variable, so nothing publishes it via environ.
    CODE_CFG="/tmp/entropic/code-server.yaml"
    if [ "$HAS_CODE" = "1" ]; then
        (umask 077; cat > "$CODE_CFG" << COEOF
bind-addr: 127.0.0.1:8080
auth: password
password: ${WEB_TOKEN}
COEOF
)
        chmod 600 "$CODE_CFG" 2>/dev/null || true
    fi
    if [ "$HAS_CODE" = "1" ] && [ "$HAS_TTYD" = "1" ]; then
        code-server --config "$CODE_CFG" --bind-addr 127.0.0.1:8080 &
        # Residual, documented exposure: ttyd's only HTTP-auth mechanism is its -c
        # credential argument, which lives in argv (/proc/<pid>/cmdline). Removing it needs
        # one of the host-side designs the R7-19 fix names (authenticated local proxy, or
        # /proc scoping beyond what an unprivileged PRoot bind can express).
        run_pinned ttyd -W -O -c "entropic:${WEB_TOKEN}" -p 7681 -i 127.0.0.1 /bin/bash
    elif [ "$HAS_TTYD" = "1" ]; then
        run_pinned ttyd -W -O -c "entropic:${WEB_TOKEN}" -p 7681 -i 127.0.0.1 /bin/bash
    elif [ "$HAS_CODE" = "1" ]; then
        run_pinned code-server --config "$CODE_CFG" --bind-addr 127.0.0.1:8080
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
    # R7-20/R7-35: dispatch on the INIT SYSTEM first — floor-init arms adapters by
    # ENTROPIC_INIT_SYSTEM at deploy time and profile.conf (sourced above) carries it into
    # every session. The old DISTRO_ID hardcode re-armed the systemd adapter on EVERY
    # session start for any registry-added distro with init_system: openrc/runit/sysvinit/
    # dinit/s6, and its `s6|s6_*` arm could never match any real distro id (dead code —
    # no catalog or registry distro uses an s6 id). DISTRO_ID stays as the fallback only
    # for rootfs generations deployed before profile.conf carried the variable.
    _init_family="${ENTROPIC_INIT_SYSTEM:-}"
    case "${_init_family}" in
        openrc|runit|sysvinit|dinit|s6) ;;
        *)
            case "${ENTROPIC_DISTRO_ID:-}" in
                alpine_arm64|gentoo_openrc) _init_family=openrc ;;
                void_glibc) _init_family=runit ;;
                devuan_excalibur) _init_family=sysvinit ;;
                chimera_arm64) _init_family=dinit ;;
                *) _init_family=systemd ;;
            esac
            ;;
    esac
    case "${_init_family}" in
        openrc)
            [ -f /tmp/entropic/init-adapters/init-adapter-openrc.sh ] && sh /tmp/entropic/init-adapters/init-adapter-openrc.sh || true
            ;;
        runit)
            [ -f /tmp/entropic/init-adapters/init-adapter-runit.sh ] && sh /tmp/entropic/init-adapters/init-adapter-runit.sh || true
            ;;
        sysvinit)
            [ -f /tmp/entropic/init-adapters/init-adapter-sysv.sh ] && sh /tmp/entropic/init-adapters/init-adapter-sysv.sh || true
            ;;
        dinit)
            [ -f /tmp/entropic/init-adapters/init-adapter-dinit.sh ] && sh /tmp/entropic/init-adapters/init-adapter-dinit.sh || true
            ;;
        s6)
            [ -f /tmp/entropic/init-adapters/init-adapter-s6.sh ] && sh /tmp/entropic/init-adapters/init-adapter-s6.sh || true
            ;;
        *)
            [ -f /tmp/entropic/init-adapters/init-adapter-systemd.sh ] && sh /tmp/entropic/init-adapters/init-adapter-systemd.sh || true
            ;;
    esac
elif [ -f /tmp/entropic/entropic-systemd-shadow.sh ] && [ ! -x /usr/local/bin/systemctl ]; then
    sh /tmp/entropic/entropic-systemd-shadow.sh || true
fi
mkdir -p /run/systemd/system /run/systemd/entropic-units /run/entropic-init/units /run/dbus 2>/dev/null || true
# R7-31: /run is never bind-mounted fresh, so both unit dirs' *.pid files persist across
# sessions in the rootfs. A recycled pid number now belongs to any same-UID Android process
# (possibly another distro's guest): a stale pid made svc-ctl/systemctl 'start' no-op (the
# shim believes the service is up), 'status' lie, and 'stop' TERM the innocent process.
# Clear both dirs at adapter-arming time — the same freshness contract the S10 fix applies
# to /tmp/entropic/service.pids every session.
rm -f /run/systemd/entropic-units/*.pid /run/entropic-init/units/*.pid 2>/dev/null || true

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
# S5: /etc/profile.d/entropic-hw.sh is refreshed from the ONE canonical generator that
# entropic-floor-init.sh installs at /usr/local/lib/entropic/hw-profile.sh (superset variant:
# Wayland QT_XCB_GL_INTEGRATION unset, wayland_shm MESA_VK_WSI_DEBUG=sw, SAFE_GRAPHICS software
# exports, qt-gl.env sourcing). Legacy installs without the generator keep their existing
# profile untouched — redeploying upgrades the generator.
if [ -f /usr/local/lib/entropic/hw-profile.sh ]; then
    # sh -n pre-check: sourcing a corrupt/truncated file would abort this script outright
    if sh -n /usr/local/lib/entropic/hw-profile.sh 2>/dev/null; then
        . /usr/local/lib/entropic/hw-profile.sh
        entropic_write_hw_profile
    else
        printf '[ENTROPIC:HW] /usr/local/lib/entropic/hw-profile.sh failed validation; keeping existing /etc/profile.d/entropic-hw.sh\n'
    fi
else
    printf '[ENTROPIC:HW] /usr/local/lib/entropic/hw-profile.sh not present (legacy install); keeping existing /etc/profile.d/entropic-hw.sh — redeploy to upgrade the hardware profile generator\n'
fi
if [ -f /etc/profile.d/entropic-hw.sh ]; then
    . /etc/profile.d/entropic-hw.sh
    [ -n "$_ENV_GUI_TIER" ] && export ENTROPIC_GUI_TIER="$_ENV_GUI_TIER"
    [ -n "$_ENV_GUI_WM_SAFE" ] && export ENTROPIC_GUI_WM_SAFE="$_ENV_GUI_WM_SAFE"
    [ -n "$_ENV_DE" ] && export ENTROPIC_DE="$_ENV_DE"
fi

# Re-bind display geometry AFTER fresh display.env is sourced; enforce even 8px alignment & HWC-safe ceiling
DISP_W="${ENTROPIC_DISPLAY_WIDTH:-1280}"
DISP_H="${ENTROPIC_DISPLAY_HEIGHT:-720}"
DISP_DPI="${ENTROPIC_DPI:-120}"
TARGET_FPS="${ENTROPIC_TARGET_FPS:-60}"
# PERF_CORES must be re-bound here too: it was captured at script start (line ~33), BEFORE
# /etc/profile.d/entropic-hw.sh sourced the fresh display.env — the only place the
# perf-core mask arrives on the default launch path — so run_pinned and the desktop pin
# always tested a stale empty value and taskset never engaged.
PERF_CORES="${ENTROPIC_PERF_CORES:-}"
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

# Helper: true alive check (rejects Linux zombie 'Z'/'X' states that fool kill -0)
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

# Emit live adapter-service PIDs from the dedicated /tmp/entropic/service.pids bus (written by
# entropic-svc-ctl) on stdout, so every session.pids rewrite MERGES them instead of dropping
# service entries started after the last session bootstrap (S10).
entropic_emit_service_pids() {
    [ -f /tmp/entropic/service.pids ] || return 0
    while IFS= read -r _spid; do
        case "$_spid" in ''|*[!0-9]*) continue ;; esac
        if proc_is_alive "$_spid"; then
            printf '%s\n' "$_spid"
        fi
    done < /tmp/entropic/service.pids
    return 0
}

# 0a. Per-hydrant native-libc build of libVkLayer_entropic_vram.so (exact glibc/musl ABI parity)
VK_LAYER_SO="/usr/local/lib/libVkLayer_entropic_vram.so"
VK_LAYER_SRC="/tmp/entropic/entropic-vk-vram-layer.c"
VK_LAYER_VER="/usr/local/share/entropic-vk-vram.ver"
if [ -f "$VK_LAYER_SRC" ]; then
    mkdir -p /usr/local/lib /usr/local/share /tmp/entropic/vk_layers 2>/dev/null || true
    VK_LAYER_HASH="$(cksum "$VK_LAYER_SRC" | awk '{print $1"-"$2}')"
    if [ ! -f "$VK_LAYER_SO" ] || [ "$(cat "$VK_LAYER_VER" 2>/dev/null || true)" != "$VK_LAYER_HASH" ]; then
        _CC=""
        command -v gcc >/dev/null 2>&1 && _CC="gcc"
        [ -z "$_CC" ] && command -v clang >/dev/null 2>&1 && _CC="clang"
        [ -z "$_CC" ] && command -v cc >/dev/null 2>&1 && _CC="cc"
        if [ -n "$_CC" ]; then
            env -u LD_LIBRARY_PATH -u LD_PRELOAD "$_CC" -shared -fPIC -O2 "$VK_LAYER_SRC" -o "${VK_LAYER_SO}.tmp.$$" -ldl -lpthread 2>/dev/null \
                && mv -f "${VK_LAYER_SO}.tmp.$$" "$VK_LAYER_SO" \
                && printf '%s\n' "$VK_LAYER_HASH" > "$VK_LAYER_VER" \
                || rm -f "${VK_LAYER_SO}.tmp.$$"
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
    WL_PREBUILT_BIN="${ENTROPIC_DATUM_ROOT:-/opt/entropic/datum}/bin/entropic-wl-presentd"
    WL_PREBUILT_SUM="${ENTROPIC_DATUM_ROOT:-/opt/entropic/datum}/bin/entropic-wl-presentd.srcsum"
    WL_COMP_SRC="/tmp/entropic/entropic-wl-presentd.c"
    WL_COMP_VER="/usr/local/share/entropic-wl-presentd.ver"
    WL_INC_DIR="${ENTROPIC_DATUM_ROOT:-/opt/entropic/datum}/include"
    # A1: use the overlay prebuilt ONLY when it exists, is executable, AND its .srcsum matches
    # cksum(source + datum_tokens.h + datum_fonts.h); a stale/mismatched prebuilt falls through
    # to the guarded in-guest recompile so the auto-rebuild contract is never bypassed.
    _wl_prebuilt_ok=0
    _wl_prebuilt_why="absent or unverifiable"
    if [ -x "$WL_PREBUILT_BIN" ] && [ -f "$WL_PREBUILT_SUM" ] && [ -f "$WL_COMP_SRC" ] \
       && [ -f "${WL_INC_DIR}/datum_tokens.h" ] && [ -f "${WL_INC_DIR}/datum_fonts.h" ]; then
        _wl_sum_now="$(cat "$WL_COMP_SRC" "${WL_INC_DIR}/datum_tokens.h" "${WL_INC_DIR}/datum_fonts.h" | cksum)"
        _wl_sum_want="$(cat "$WL_PREBUILT_SUM" 2>/dev/null || true)"
        if [ -n "$_wl_sum_now" ] && [ "$_wl_sum_now" = "$_wl_sum_want" ]; then
            _wl_prebuilt_ok=1
        elif [ -n "$_wl_sum_want" ]; then
            _wl_prebuilt_why="srcsum mismatch"
        fi
    fi
    if [ "$_wl_prebuilt_ok" = "1" ]; then
        WL_COMP_BIN="$WL_PREBUILT_BIN"
        printf '[ENTROPIC:WAYLAND] Using overlay prebuilt entropic-wl-presentd (srcsum verified)\n'
    elif [ -x "$WL_PREBUILT_BIN" ]; then
        printf '[ENTROPIC:WAYLAND] overlay prebuilt entropic-wl-presentd unusable (%s); rebuilding in guest\n' "$_wl_prebuilt_why"
    fi
    if [ -z "$_WL_CC" ] && [ ! -x "$WL_COMP_BIN" ]; then
        if command -v apt-get >/dev/null 2>&1; then
            export DEBIAN_FRONTEND=noninteractive
            apt-get update -y >/dev/null 2>&1 || true
            apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends gcc libc6-dev >/dev/null 2>&1 || true
        elif command -v apk >/dev/null 2>&1; then
            # S4: Chimera has no gcc/musl-dev packages — its LLVM toolchain is clang/musl-devel
            # (llvm-clang kept as a fallback name), while Alpine keeps gcc/musl-dev.
            if [ "${ENTROPIC_DISTRO_ID:-}" = "chimera_arm64" ] || grep -qi 'chimera' /etc/os-release 2>/dev/null; then
                apk add --no-cache clang musl-devel >/dev/null 2>&1 \
                    || apk add --no-cache llvm-clang musl-devel >/dev/null 2>&1 || true
            else
                apk add --no-cache gcc musl-dev >/dev/null 2>&1 || true
            fi
        elif command -v pacman >/dev/null 2>&1; then
            pacman -Sy --noconfirm --needed gcc >/dev/null 2>&1 || true
        fi
        command -v gcc >/dev/null 2>&1 && _WL_CC="gcc"
        [ -z "$_WL_CC" ] && command -v clang >/dev/null 2>&1 && _WL_CC="clang"
        [ -z "$_WL_CC" ] && command -v cc >/dev/null 2>&1 && _WL_CC="cc"
    fi
    if [ "$_wl_prebuilt_ok" != "1" ] && [ -z "$_WL_CC" ] && [ -x "$WL_COMP_BIN" ]; then
        # V14: say what is actually known. The in-guest binary was built from
        # these exact sources when its .ver marker matches the source cksum —
        # then there is nothing to warn about. Otherwise name the real reason
        # the prebuilt was not used instead of always claiming a mismatch.
        if [ "$(cat "$WL_COMP_VER" 2>/dev/null || true)" = "$(cksum "$WL_COMP_SRC" | awk '{print $1"-"$2}')" ]; then
            printf '[ENTROPIC:WAYLAND] existing in-guest entropic-wl-presentd matches the shipped sources (.ver verified); keeping it\n'
        else
            printf '[ENTROPIC:WAYLAND:WARN] overlay prebuilt unusable (%s) and no guest compiler; running the existing binary at %s which may not match the shipped sources\n' "$_wl_prebuilt_why" "$WL_COMP_BIN"
        fi
    fi

    if [ -n "$_WL_CC" ]; then
        mkdir -p /usr/local/bin /usr/local/lib /usr/local/share 2>/dev/null || true
        if [ "$WL_COMP_BIN" != "$WL_PREBUILT_BIN" ] && [ -f "$WL_COMP_SRC" ]; then
            _WL_CH="$(cksum "$WL_COMP_SRC" | awk '{print $1"-"$2}')"
            if [ ! -x "$WL_COMP_BIN" ] || [ "$(cat "$WL_COMP_VER" 2>/dev/null || true)" != "$_WL_CH" ]; then
                printf '[ENTROPIC:WAYLAND] Compiling entropic-wl-presentd (pure C11, zero external -dev deps)...\n'
                _WL_INC="$WL_INC_DIR"
                if env -u LD_LIBRARY_PATH -u LD_PRELOAD "$_WL_CC" -std=c11 -O2 -Wall -Wextra -I"$_WL_INC" "$WL_COMP_SRC" \
                    -o "${WL_COMP_BIN}.tmp.$$" -lm -lpthread >/tmp/entropic/wl-build.log 2>&1; then
                    mv -f "${WL_COMP_BIN}.tmp.$$" "$WL_COMP_BIN"
                    chmod 0755 "$WL_COMP_BIN"
                    printf '%s\n' "$_WL_CH" > "$WL_COMP_VER"
                else
                    printf '[ENTROPIC:WAYLAND:WARN] entropic-wl-presentd compile failed (see wl-build.log)\n'
                    rm -f "${WL_COMP_BIN}.tmp.$$" 2>/dev/null || true
                fi
            fi
        fi
        if [ -f /tmp/entropic/entropic-shm-shim.c ]; then
            _WL_SHM_H="$(cksum /tmp/entropic/entropic-shm-shim.c | awk '{print $1"-"$2}')"
            if [ ! -f /usr/local/lib/libentropic_shm.so ] || [ "$(cat /usr/local/share/entropic-shm.ver 2>/dev/null || true)" != "$_WL_SHM_H" ]; then
                env -u LD_LIBRARY_PATH -u LD_PRELOAD "$_WL_CC" -O2 -shared -fPIC /tmp/entropic/entropic-shm-shim.c \
                    -o /usr/local/lib/libentropic_shm.so.tmp.$$ -ldl -lpthread 2>/dev/null \
                    && mv -f /usr/local/lib/libentropic_shm.so.tmp.$$ /usr/local/lib/libentropic_shm.so \
                    && printf '%s\n' "$_WL_SHM_H" > /usr/local/share/entropic-shm.ver \
                    || rm -f /usr/local/lib/libentropic_shm.so.tmp.$$ 2>/dev/null || true
            fi
        fi
        if [ -f /tmp/entropic/entropic-v4l2-shim.c ]; then
            _WL_V4L_H="$(cksum /tmp/entropic/entropic-v4l2-shim.c | awk '{print $1"-"$2}')"
            if [ ! -f /usr/local/lib/libentropic_v4l2.so ] || [ "$(cat /usr/local/share/entropic-v4l2.ver 2>/dev/null || true)" != "$_WL_V4L_H" ]; then
                env -u LD_LIBRARY_PATH -u LD_PRELOAD "$_WL_CC" -O2 -shared -fPIC /tmp/entropic/entropic-v4l2-shim.c \
                    -o /usr/local/lib/libentropic_v4l2.so.tmp.$$ -ldl -lpthread 2>/dev/null \
                    && mv -f /usr/local/lib/libentropic_v4l2.so.tmp.$$ /usr/local/lib/libentropic_v4l2.so \
                    && printf '%s\n' "$_WL_V4L_H" > /usr/local/share/entropic-v4l2.ver \
                    || rm -f /usr/local/lib/libentropic_v4l2.so.tmp.$$ 2>/dev/null || true
            fi
        fi
    fi

    if [ ! -x "$WL_COMP_BIN" ]; then
        printf '[ENTROPIC:WAYLAND:WARN] entropic-wl-presentd unavailable; falling back cleanly to X11 HWC lane\n'
        unset WAYLAND_DISPLAY
        export XDG_SESSION_TYPE="x11"
        export GDK_BACKEND="x11"
        export QT_QPA_PLATFORM="xcb"
        export SDL_VIDEODRIVER="x11"
    else
        # Start session D-Bus
        WL_DBUS_PID=""
        # R15 (audit F-14): desktop.pid is X11-lane state (written by write_session_pids);
        # a Wayland relaunch of a distro whose previous session ran X11 left the stale
        # file behind (this lane's session.pids write bypasses write_session_pids' clear),
        # and the host's graceful-shutdown flush phase read it. Host-side hydrant
        # screening made it a no-op, but the stale file never belonged to this lane.
        rm -f /tmp/entropic/dbus-session.sock /tmp/entropic/wayland-0 /tmp/entropic/entropic-display.sock \
              /tmp/entropic/service.pids /tmp/entropic/desktop.pid 2>/dev/null || true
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
            export XDG_CURRENT_DESKTOP="DATUM"
            export DESKTOP_SESSION="datum"
            export GDK_BACKEND="wayland,x11"
            export QT_QPA_PLATFORM="wayland;xcb"
            export SDL_VIDEODRIVER="wayland,x11"
            unset LIBGL_DRI3_DISABLE QT_XCB_GL_INTEGRATION
        fi

        # Sync DATUM managed theme (GTK3/GTK4/libadwaita/qt6ct/foot) without clobbering user CSS
        _wl_sync_bin=""
        [ -f /tmp/entropic/entropic-theme-sync.sh ] && _wl_sync_bin="/tmp/entropic/entropic-theme-sync.sh"
        [ -z "$_wl_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _wl_sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
        if [ -n "$_wl_sync_bin" ]; then
            # R15 (audit F-7): F-15's hook-ownership override was wired into the X11 lane
            # only — this call passed no override, so theme-sync's own detector applied,
            # and it has no Echo/Ara/ARK-Dark entries: a Wayland-driver Parrot session
            # re-clobbered the hook's conversion back to Arc-Dark/Papirus EVERY session.
            # Forward the hook-exported identity with the same existence guards the X11
            # lane uses (theme/icon names and the css path carry no spaces, so the
            # deliberate word-splitting of $_wl_sync_flags is safe).
            _wl_sync_flags=""
            if [ -n "${ENTROPIC_DISTRO_THEME:-}" ] && [ -d "/usr/share/themes/${ENTROPIC_DISTRO_THEME}" ]; then
                _wl_sync_flags="$_wl_sync_flags --gtk-theme ${ENTROPIC_DISTRO_THEME}"
            fi
            if [ -n "${ENTROPIC_DISTRO_ICONS:-}" ] && [ -d "/usr/share/icons/${ENTROPIC_DISTRO_ICONS}" ]; then
                _wl_sync_flags="$_wl_sync_flags --icon-theme ${ENTROPIC_DISTRO_ICONS}"
            fi
            if [ -n "${ENTROPIC_EXTRA_GTK3_CSS:-}" ] && [ -f "${ENTROPIC_EXTRA_GTK3_CSS}" ]; then
                _wl_sync_flags="$_wl_sync_flags --extra-gtk3-css ${ENTROPIC_EXTRA_GTK3_CSS}"
            fi
            sh "$_wl_sync_bin" --home "$HOME" --tier "${ENTROPIC_GUI_TIER:-entropic}" --de "$DE_FLAVOR" $_wl_sync_flags || true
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
            export XDG_DATA_DIRS="${XDG_DATA_DIRS:-/usr/local/share:/usr/share}"
            dbus-update-activation-environment \
                WAYLAND_DISPLAY XDG_RUNTIME_DIR XDG_SESSION_TYPE XDG_DATA_DIRS GDK_BACKEND QT_QPA_PLATFORM \
                MOZ_ENABLE_WAYLAND ENTROPIC_GUI_TIER ENTROPIC_DATUM_ROOT ENTROPIC_DATUM_ACTIVE \
                ENTROPIC_DATUM_THEME ENTROPIC_UI_DENSITY ENTROPIC_UI_TV \
                HOME USER LANG NO_AT_BRIDGE 2>/dev/null || true
            for _wdv in GTK_THEME FONTCONFIG_FILE QT_QPA_PLATFORMTHEME QT_STYLE_OVERRIDE; do
                eval "_wdval=\"\${${_wdv}:-}\""
                if [ -n "$_wdval" ]; then
                    env -u LD_PRELOAD -u LD_LIBRARY_PATH DBUS_SESSION_BUS_ADDRESS="$DBUS_SESSION_BUS_ADDRESS" \
                        "${_wdv}=${_wdval}" dbus-update-activation-environment "$_wdv" 2>/dev/null || true
                fi
            done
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
            {
                printf '%s\n' "$$"
                [ -n "${WL_DBUS_PID:-}" ] && printf '%s\n' "$WL_DBUS_PID"
                printf '%s\n' "$WL_COMP_PID"
                entropic_emit_service_pids
            } > /tmp/entropic/session.pids 2>/dev/null || true
            printf '[ENTROPIC:WAYLAND] Started %s (%sx%s@%sHz %s tier=%s pid=%s)\n' "$WL_COMP_BIN" "$WL_W" "$WL_H" "$WL_HZ" "$WL_MODE_FLAG" "${ENTROPIC_GUI_TIER:-entropic}" "$WL_COMP_PID"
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
                    if [ -f /tmp/entropic/wl-presentd.log ]; then
                        tail -n 25 /tmp/entropic/wl-presentd.log 2>/dev/null || true
                    fi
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

# C6 (R15, audit F-9): the four build locks are DIRECTORIES (mkdir-based, atomic) — a
# SIGKILLed build leaked its lock dir and the next boot spun the full lock-wait timeout
# (up to ~90s across all four sections) before force-breaking. This flush used to sit at
# the END of the script (after every acquire), where it could only delete locks the same
# session had already released — a no-op for its stated purpose on every affected boot.
# It now runs BEFORE section 1 so a stale lock never costs a spin. Safe by construction:
# /tmp/entropic is the per-hydrant node tmp (isolated per distro), only session-entry
# takes these locks (bench/chamber compiles are lock-free; deploy-time runs live in the
# shared runtime dir), and one session per distro means any lock dir found at entry was
# left by a previous, now-dead entry.
rm -rf /tmp/entropic/.presentd-build.lock /tmp/entropic/.shm-build.lock /tmp/entropic/.v4l2-build.lock /tmp/entropic/.egl-present-build.lock 2>/dev/null || true

# 1. Lazy idempotent bootstrap for Xvfb + entropic-presentd v2 (multi-distro: apt/apk/xbps/pacman/dnf/zypper)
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
elif [ "$("$PRESENTD_BIN" --version 2>/dev/null || true)" != "entropic-presentd-v2" ]; then
    NEED_BUILD=1
fi

GUEST_CC=""
if command -v gcc >/dev/null 2>&1; then
    GUEST_CC="gcc"
elif command -v clang >/dev/null 2>&1; then
    GUEST_CC="clang"
elif command -v cc >/dev/null 2>&1; then
    GUEST_CC="cc"
fi

X11_DEV_OK=0
if [ -f /usr/include/X11/extensions/Xdamage.h ] && [ -f /usr/include/X11/extensions/Xfixes.h ] \
   && [ -f /usr/include/X11/extensions/XTest.h ] && [ -f /usr/include/X11/extensions/Xrandr.h ] \
   && [ -f /usr/include/X11/Xlib.h ]; then
    X11_DEV_OK=1
fi

if [ "$NEED_BUILD" = "1" ]; then
    printf '[ENTROPIC:DISPLAY] Preparing headless Xvfb + entropic-presentd v2...\n'
    if command -v apt-get >/dev/null 2>&1; then
        NEED_APT=0
        for pkg in xvfb gcc libx11-dev libxext-dev libxdamage-dev libxfixes-dev libxtst-dev libxrandr-dev; do
            if ! dpkg-query -W -f='${Status}' "$pkg" 2>/dev/null | grep -q "install ok installed"; then
                NEED_APT=1
                break
            fi
        done
        if [ "$NEED_APT" = "1" ]; then
            export DEBIAN_FRONTEND=noninteractive
            apt-get update -y || true
            apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
                xvfb gcc libc6-dev libx11-dev libxext-dev libxdamage-dev libxfixes-dev libxtst-dev libxrandr-dev || true
        fi
    elif command -v apk >/dev/null 2>&1; then
        if ! command -v Xvfb >/dev/null 2>&1 || [ -z "$GUEST_CC" ] || [ "$X11_DEV_OK" != "1" ]; then
            if [ "${ENTROPIC_DISTRO_ID:-}" = "chimera_arm64" ] || grep -qi 'chimera' /etc/os-release 2>/dev/null; then
                apk add --no-cache xserver-xorg-xvfb clang musl-devel libx11-devel libxext-devel libxdamage-devel libxfixes-devel libxtst-devel libxrandr-devel || true
            else
                apk add --no-cache xvfb gcc musl-dev libx11-dev libxext-dev libxdamage-dev libxfixes-dev libxtst-dev libxrandr-dev || true
            fi
        fi
    elif command -v xbps-install >/dev/null 2>&1; then
        if ! command -v Xvfb >/dev/null 2>&1 || [ -z "$GUEST_CC" ] || [ "$X11_DEV_OK" != "1" ]; then
            DEV_LIBC="glibc-devel"; [ "$IS_MUSL" = "1" ] && DEV_LIBC="musl-devel"
            xbps-install -Sy xorg-server-xvfb gcc "$DEV_LIBC" libX11-devel libXext-devel libXdamage-devel libXfixes-devel libXtst-devel libXrandr-devel || true
        fi
    elif command -v pacman >/dev/null 2>&1; then
        if ! command -v Xvfb >/dev/null 2>&1 || [ -z "$GUEST_CC" ] || [ "$X11_DEV_OK" != "1" ]; then
            sed -i 's/^[[:space:]]*CheckSpace/#CheckSpace/' /etc/pacman.conf 2>/dev/null || true
            grep -q '^DisableSandbox' /etc/pacman.conf 2>/dev/null || sed -i '/^\[options\]/a DisableSandbox' /etc/pacman.conf 2>/dev/null || true
            pacman -Sy --noconfirm --needed xorg-server-xvfb gcc libx11 libxext libxdamage libxfixes libxtst libxrandr || true
        fi
    elif command -v dnf >/dev/null 2>&1; then
        if ! command -v Xvfb >/dev/null 2>&1 || [ -z "$GUEST_CC" ] || [ "$X11_DEV_OK" != "1" ]; then
            dnf -y --setopt=tsflags=nodocs --setopt=install_weak_deps=False install xorg-x11-server-Xvfb gcc glibc-devel libX11-devel libXext-devel libXdamage-devel libXfixes-devel libXtst-devel libXrandr-devel || true
        fi
    elif command -v zypper >/dev/null 2>&1; then
        if ! command -v Xvfb >/dev/null 2>&1 || [ -z "$GUEST_CC" ] || [ "$X11_DEV_OK" != "1" ]; then
            ZYPP_SINGLE_RPMTRANS=0 zypper --non-interactive install --no-recommends xorg-x11-server-Xvfb gcc glibc-devel libX11-devel libXext-devel libXdamage-devel libXfixes-devel libXtst-devel libXrandr-devel || true
        fi
    elif command -v emerge >/dev/null 2>&1; then
        if ! command -v Xvfb >/dev/null 2>&1 || [ -z "$GUEST_CC" ] || [ "$X11_DEV_OK" != "1" ]; then
            emerge --getbinpkgonly --noreplace x11-base/xorg-server x11-libs/libX11 x11-libs/libXext x11-libs/libXdamage x11-libs/libXfixes x11-libs/libXtst x11-libs/libXrandr || true
        fi
    fi
    if [ -z "$GUEST_CC" ]; then
        if command -v gcc >/dev/null 2>&1; then GUEST_CC="gcc"
        elif command -v clang >/dev/null 2>&1; then GUEST_CC="clang"
        elif command -v cc >/dev/null 2>&1; then GUEST_CC="cc"
        fi
    fi
    if [ -f "$PRESENTD_SRC" ] && [ -n "$GUEST_CC" ]; then
        BUILD_LOCK="/tmp/entropic/.presentd-build.lock"
        presentd_release_build_lock() { rmdir "$BUILD_LOCK" 2>/dev/null || true; }
        LOCK_WAIT=0
        while ! mkdir "$BUILD_LOCK" 2>/dev/null; do
            sleep 0.2
            LOCK_WAIT=$((LOCK_WAIT + 1))
            if [ "$LOCK_WAIT" -ge 150 ]; then
                rmdir "$BUILD_LOCK" 2>/dev/null || true
                break
            fi
        done
        # S3: guarantee the build lock is released on EVERY exit/error path (a leaked lock makes
        # the next boot pay the full 30s lock-wait timeout); disarm once released explicitly.
        trap presentd_release_build_lock EXIT INT TERM
        if [ ! -x "$PRESENTD_BIN" ] || [ "$(cat "$PRESENTD_VER" 2>/dev/null || true)" != "$SRC_HASH" ] || [ "$("$PRESENTD_BIN" --version 2>/dev/null || true)" != "entropic-presentd-v2" ]; then
            TMP_OUT="${PRESENTD_BIN}.tmp.$$"
            if env -u LD_LIBRARY_PATH -u LD_PRELOAD "$GUEST_CC" -O2 -Wall -Wextra "$PRESENTD_SRC" -o "$TMP_OUT" \
                    -lX11 -lXext -lXdamage -lXfixes -lXtst -lXrandr 2>/tmp/entropic/presentd-build.log; then
                mv -f "$TMP_OUT" "$PRESENTD_BIN"
                chmod 0755 "$PRESENTD_BIN"
                mkdir -p /usr/local/share
                printf '%s\n' "$SRC_HASH" > "$PRESENTD_VER"
                printf '[ENTROPIC:DISPLAY] Compiled %s cleanly via %s (hash=%s)\n' "$PRESENTD_BIN" "$GUEST_CC" "$SRC_HASH"
            else
                rm -f "$TMP_OUT" 2>/dev/null || true
                printf '[ENTROPIC:DISPLAY:ERR] entropic-presentd compile failed via %s (see /tmp/entropic/presentd-build.log):\n' "$GUEST_CC"
                head -n 12 /tmp/entropic/presentd-build.log 2>/dev/null || true
            fi
        fi
        rmdir "$BUILD_LOCK" 2>/dev/null || true
        trap - EXIT INT TERM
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
    SHM_HASH="$(cksum "$SHM_SRC" | awk '{print $1"-"$2}')"
    if [ ! -f "$SHM_SO" ] || [ "$(cat "$SHM_VER" 2>/dev/null || true)" != "$SHM_HASH" ]; then
        SLOCK="/tmp/entropic/.shm-build.lock"
        shm_release_build_lock() { rmdir "$SLOCK" 2>/dev/null || true; }
        SW=0
        while ! mkdir "$SLOCK" 2>/dev/null; do
            sleep 0.2; SW=$((SW + 1))
            [ "$SW" -ge 100 ] && { rmdir "$SLOCK" 2>/dev/null || true; break; }
        done
        # R15 (audit F-8): the r14 S3 trap covered ONLY the presentd section — a TERM or
        # set -e abort during this section's tens-of-seconds compile leaked .shm-build.lock
        # and the next boot spun the full 20s force-break wait. Same install/disarm pair.
        trap shm_release_build_lock EXIT INT TERM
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
        rmdir "$SLOCK" 2>/dev/null || true
        trap - EXIT INT TERM
    fi
fi

# 1b. Compile rootless V4L2 LD_PRELOAD shim (/usr/local/lib/libentropic_v4l2.so) + entropic-cam CLI
V4L2_SO="/usr/local/lib/libentropic_v4l2.so"
V4L2_SRC="/tmp/entropic/entropic-v4l2-shim.c"
V4L2_VER="/usr/local/share/entropic-v4l2.ver"
if [ -f "$V4L2_SRC" ] && [ -n "$GUEST_CC" ]; then
    V4L2_HASH="$(cksum "$V4L2_SRC" | awk '{print $1"-"$2}')"
    if [ ! -f "$V4L2_SO" ] || [ "$(cat "$V4L2_VER" 2>/dev/null || true)" != "$V4L2_HASH" ]; then
        VLOCK="/tmp/entropic/.v4l2-build.lock"
        v4l2_release_build_lock() { rmdir "$VLOCK" 2>/dev/null || true; }
        VW=0
        while ! mkdir "$VLOCK" 2>/dev/null; do
            sleep 0.2; VW=$((VW + 1))
            [ "$VW" -ge 100 ] && { rmdir "$VLOCK" 2>/dev/null || true; break; }
        done
        # R15 (audit F-8): same trap coverage as the presentd/shm sections.
        trap v4l2_release_build_lock EXIT INT TERM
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
        rmdir "$VLOCK" 2>/dev/null || true
        trap - EXIT INT TERM
    fi
fi

# 1c. Compile libglvnd EGL Vendor Proxy ICD (/usr/local/lib/libEGL_entropic.so)
# Bridges Turnip+Zink / Freedreno GPU backbuffers onto DRI3=0 Xvfb MIT-SHM windows with zero LD_PRELOAD blast radius
EGL_PRESENT_SO="/usr/local/lib/libEGL_entropic.so"
EGL_PRESENT_SRC="/tmp/entropic/entropic-egl-present.c"
EGL_PRESENT_VER="/usr/local/share/entropic-egl-present.ver"
if [ -f "$EGL_PRESENT_SRC" ] && [ -n "$GUEST_CC" ]; then
    EGL_HASH="$(cksum "$EGL_PRESENT_SRC" | awk '{print $1"-"$2}')"
    if [ ! -f "$EGL_PRESENT_SO" ] || [ "$(cat "$EGL_PRESENT_VER" 2>/dev/null || true)" != "$EGL_HASH" ]; then
        ELOCK="/tmp/entropic/.egl-present-build.lock"
        egl_release_build_lock() { rmdir "$ELOCK" 2>/dev/null || true; }
        EW=0
        while ! mkdir "$ELOCK" 2>/dev/null; do
            sleep 0.2; EW=$((EW + 1))
            [ "$EW" -ge 100 ] && { rmdir "$ELOCK" 2>/dev/null || true; break; }
        done
        # R15 (audit F-8): same trap coverage as the presentd/shm/v4l2 sections.
        trap egl_release_build_lock EXIT INT TERM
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
        rmdir "$ELOCK" 2>/dev/null || true
        trap - EXIT INT TERM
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
                    # S12: never eval/redirect a raw caller value — accept unsigned digits only
                    case "$2" in
                        ''|*[!0-9]*)
                            printf 'bwrap (entropic rootless passthrough): --info-fd requires an unsigned integer file descriptor\n' >&2
                            exit 2
                            ;;
                    esac
                    _entropic_bwrap_info_fd="$2"
                fi
                shift 2 2>/dev/null || shift $#
                ;;
            --json-status-fd)
                if [ $# -ge 2 ]; then
                    case "$2" in
                        ''|*[!0-9]*)
                            printf 'bwrap (entropic rootless passthrough): --json-status-fd requires an unsigned integer file descriptor\n' >&2
                            exit 2
                            ;;
                    esac
                    _entropic_bwrap_json_fd="$2"
                fi
                shift 2 2>/dev/null || shift $#
                ;;
            --args)
                # Read NUL-separated bubblewrap arguments from inherited FD if readable
                if [ $# -ge 2 ]; then
                    case "$2" in
                        ''|*[!0-9]*)
                            printf 'bwrap (entropic rootless passthrough): --args requires an unsigned integer file descriptor\n' >&2
                            exit 2
                            ;;
                    esac
                fi
                if [ $# -ge 2 ] && [ -r "/proc/self/fd/$2" ]; then
                    _afd="$2"
                    shift 2
                    _saved_ifs="$IFS"
                    IFS='
'
                    set -f
                    # shellcheck disable=SC2046
                    set -- $(tr '\0' '\n' < "/proc/self/fd/$_afd" 2>/dev/null) "$@"
                    set +f
                    IFS="$_saved_ifs"
                else
                    shift 2 2>/dev/null || shift $#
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
    if [ -n "$_entropic_bwrap_info_fd" ]; then
        eval "printf '{\"child-pid\": %s}\n' \"\$\$\" >&${_entropic_bwrap_info_fd}" 2>/dev/null || true
    fi
    if [ -n "$_entropic_bwrap_json_fd" ]; then
        eval "printf '{\"child-pid\": %s}\n' \"\$\$\" >&${_entropic_bwrap_json_fd}" 2>/dev/null || true
    fi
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
      /tmp/entropic/session.pids /tmp/entropic/desktop.pid /tmp/entropic/service.pids /tmp/entropic/shutdown.flag \
      /dev/shm/.entropic_sysv_v2 /dev/shm/.entropic_sysv_v3 /dev/shm/entropic_seg_* 2>/dev/null || true
# C6 (R15, audit F-9): the stale-lock flush moved to the TOP of the script (before
# section 1) — see the C6 comment there; at this depth it only ever deleted locks this
# same session had already released or force-broken.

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
        [ -n "${XVFB_PID:-}" ] && [ "$XVFB_PID" -gt 1 ] && kill -KILL "$XVFB_PID" 2>/dev/null || true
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
        # S10: merge live adapter-service entries (entropic-svc-ctl writes service.pids) so a
        # wholesale session.pids rewrite never drops them on desktop relaunch.
        entropic_emit_service_pids
    } > /tmp/entropic/session.pids 2>/dev/null || true
    # R14 (audit M-2/KR-5): the DESKTOP session manager (xfce4-session & co) RESPAWNS
    # crashed clients — the host's graceful shutdown must TERM it in the flush phase
    # together with the apps, or it re-launches just-TERMed apps during the 750ms flush
    # window. session.pids is unlabeled, so expose the session manager on its own line.
    if [ -n "${DESKTOP_PID:-}" ]; then
        printf '%s\n' "$DESKTOP_PID" > /tmp/entropic/desktop.pid 2>/dev/null || true
    else
        rm -f /tmp/entropic/desktop.pid 2>/dev/null || true
    fi
}
write_session_pids

cleanup_display() {
    trap - EXIT INT TERM
    # PID-reuse guard: this session may have run for hours — a recorded PID that died and
    # was recycled now belongs to an unrelated process (proot shares the host PID namespace
    # and the whole Android app UID). Accept a pid only when its /proc/<pid>/cmdline names
    # one of OUR components OR it is a descendant of this entry script ($$); never signal a
    # pid we cannot identify.
    pid_is_ours() {
        _p="${1:-}"
        [ -n "$_p" ] && [ "$_p" -gt 1 ] || return 1
        _cl="/proc/$_p/cmdline"
        if [ -f "$_cl" ]; then
            _nm="$(tr '\000' ' ' < "$_cl" 2>/dev/null)"
            case "$_nm" in
                *entropic-session-entry*|*entropic-presentd*|*entropic-wl-presentd*|*Xvfb*|*dbus-daemon*|*dbus-launch*) return 0 ;;
            esac
        fi
        _cur="$_p"
        _hops=0
        while [ "$_hops" -lt 64 ]; do
            [ "$_cur" = "$$" ] && return 0
            _pp="$(grep -E '^PPid:' "/proc/$_cur/status" 2>/dev/null | awk '{print $2}')"
            [ -n "$_pp" ] && [ "$_pp" -gt 1 ] || return 1
            _cur="$_pp"
            _hops=$((_hops + 1))
        done
        return 1
    }
    [ -n "${WATCHDOG_PID:-}" ] && pid_is_ours "$WATCHDOG_PID" && kill -TERM "$WATCHDOG_PID" 2>/dev/null || true
    [ -n "${DESKTOP_PID:-}" ] && pid_is_ours "$DESKTOP_PID" && kill -TERM "$DESKTOP_PID" 2>/dev/null || true
    [ -n "${DBUS_PID:-}" ] && pid_is_ours "$DBUS_PID" && kill -TERM "$DBUS_PID" 2>/dev/null || true
    [ -n "${PRESENTD_PID:-}" ] && pid_is_ours "$PRESENTD_PID" && kill -TERM "$PRESENTD_PID" 2>/dev/null || true
    [ -n "${XVFB_PID:-}" ] && pid_is_ours "$XVFB_PID" && kill -TERM "$XVFB_PID" 2>/dev/null || true
    sleep 0.3
    [ -n "${DBUS_PID:-}" ] && pid_is_ours "$DBUS_PID" && kill -KILL "$DBUS_PID" 2>/dev/null || true
    [ -n "${PRESENTD_PID:-}" ] && pid_is_ours "$PRESENTD_PID" && kill -KILL "$PRESENTD_PID" 2>/dev/null || true
    [ -n "${XVFB_PID:-}" ] && pid_is_ours "$XVFB_PID" && kill -KILL "$XVFB_PID" 2>/dev/null || true
    sync 2>/dev/null || true
    rm -f "/tmp/.X${DISP_NUM}-lock" "/tmp/.X11-unix/X${DISP_NUM}" \
          /tmp/entropic/Xvfb_screen0 /dev/shm/Xvfb_screen0 \
          /tmp/entropic/entropic-fb.ring /tmp/entropic/entropic-display.sock \
          /tmp/entropic/entropic-dmabuf.sock /tmp/entropic/entropic-display.hdr \
          /tmp/entropic/dbus-session.sock \
          /tmp/entropic/session.pids \
          /tmp/entropic/service.pids \
          /dev/shm/.entropic_sysv_v2 /dev/shm/.entropic_sysv_v3 /dev/shm/entropic_seg_* 2>/dev/null || true
    if [ -f /tmp/entropic/shutdown.flag ]; then
        rm -f /tmp/entropic/shutdown.flag 2>/dev/null || true
        exit 0
    fi
}
# C3: on INT/TERM the handler must EXIT after teardown — returning made the shell resume
# its interrupted wait, and the <12s self-healing branch then relaunched the desktop
# against the just-torn-down Xvfb (and rewrote session.pids after cleanup deleted it).
trap cleanup_display EXIT
trap 'cleanup_display; exit 143' INT TERM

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

    if [ "$_HAS_XCB_EGL" = "1" ] && [ "$_EGL_X11_OK" = "1" ]; then
        export QT_XCB_GL_INTEGRATION=xcb_egl
        printf 'export QT_XCB_GL_INTEGRATION="xcb_egl"\n' > /tmp/entropic/qt-gl.env
    elif [ "$_GLX_X11_OK" = "1" ]; then
        unset QT_XCB_GL_INTEGRATION
        printf 'unset QT_XCB_GL_INTEGRATION\n' > /tmp/entropic/qt-gl.env
    elif [ "$_HAS_XCB_EGL" = "1" ]; then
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
if [ -d /sdcard/Download ]; then
    if [ ! -e "${HOME}/Downloads" ]; then
        ln -s /sdcard/Download "${HOME}/Downloads" 2>/dev/null || true
    elif [ -d "${HOME}/Downloads" ] && [ ! -L "${HOME}/Downloads" ] && [ -z "$(ls -A "${HOME}/Downloads" 2>/dev/null || true)" ]; then
        rmdir "${HOME}/Downloads" 2>/dev/null && ln -s /sdcard/Download "${HOME}/Downloads" 2>/dev/null || true
    fi
fi
# The XDG home links to shared Android storage were previously only attempted at deploy
# time (floor-init), when /sdcard is NOT yet bound into the guest — so only Downloads ever
# materialized. Create them here instead, where the user mounts exist.
for _xdg_pair in "Pictures:/sdcard/DCIM" "Videos:/sdcard/Movies" "Documents:/sdcard/Documents" "Music:/sdcard/Music"; do
    _xdg_name="${_xdg_pair%%:*}"
    _xdg_src="${_xdg_pair#*:}"
    if [ -d "$_xdg_src" ]; then
        if [ ! -e "${HOME}/${_xdg_name}" ]; then
            ln -s "$_xdg_src" "${HOME}/${_xdg_name}" 2>/dev/null || true
        elif [ -d "${HOME}/${_xdg_name}" ] && [ ! -L "${HOME}/${_xdg_name}" ] && [ -z "$(ls -A "${HOME}/${_xdg_name}" 2>/dev/null || true)" ]; then
            rmdir "${HOME}/${_xdg_name}" 2>/dev/null && ln -s "$_xdg_src" "${HOME}/${_xdg_name}" 2>/dev/null || true
        fi
    fi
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

# Universal 3-way EntropicGUI / ThinGUI / FatGUI runtime applicator across ALL 18 distros
entropic_apply_universal_gui_tier() {
    _tier="${ENTROPIC_GUI_TIER:-entropic}"
    mkdir -p "${HOME}/.config/gtk-3.0" "${HOME}/.config/gtk-4.0" /usr/share/backgrounds 2>/dev/null || true
    case "$_tier" in
    fat)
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

        # R14 (audit F-15): a bespoke distro hook owns its distro's identity. If the
        # hook (sourced above, whose entropic_distro_prepare already ran) exported a
        # preferred theme/icon set and those dirs actually exist in the rootfs, they
        # win over the universal detector pick. Without this the parrot hook's
        # Echo/Ara conversion was clobbered back to Arc-Dark/Papirus at every session
        # start — the hook itself installs arc-theme as its offline fallback, so the
        # detector's -d probes guaranteed the wrong pick forever.
        [ -n "${ENTROPIC_DISTRO_THEME:-}" ] && [ -d "/usr/share/themes/${ENTROPIC_DISTRO_THEME}" ] && _gtk_t="${ENTROPIC_DISTRO_THEME}"
        [ -n "${ENTROPIC_DISTRO_ICONS:-}" ] && [ -d "/usr/share/icons/${ENTROPIC_DISTRO_ICONS}" ] && _ico_t="${ENTROPIC_DISTRO_ICONS}"

        _font_n="DejaVu Sans 10"
        if fc-list : family 2>/dev/null | grep -qi '^Ubuntu$'; then _font_n="Ubuntu 11"
        elif fc-list : family 2>/dev/null | grep -qi '^Inter$'; then _font_n="Inter 10"
        elif fc-list : family 2>/dev/null | grep -qi '^Noto Sans$'; then _font_n="Noto Sans 10"
        fi

        _sync_bin=""
        [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
        [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"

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
        # R14 (audit F-15): same hook-ownership rule for the wallpaper — the parrot
        # stack's wallpaper dir matches none of the distro name probes above.
        [ -n "${ENTROPIC_DISTRO_WALLPAPER:-}" ] && [ -s "${ENTROPIC_DISTRO_WALLPAPER}" ] && _wall="${ENTROPIC_DISTRO_WALLPAPER}"

        _extra_gtk3_css="${ENTROPIC_EXTRA_GTK3_CSS:-}"

        case "$DE_FLAVOR" in
            xfce)
                _xfd="${HOME}/.config/xfce4/xfconf/xfce-perchannel-xml"
                mkdir -p "$_xfd" 2>/dev/null || true
                _xfwm_t="Entropic-Dark"
                [ -d /usr/share/themes/Arc-Dark/xfwm4 ] && _xfwm_t="Arc-Dark"
                [ -d /usr/share/themes/Kali-Dark/xfwm4 ] && _xfwm_t="Kali-Dark"
                [ -d "/usr/share/themes/${_xfwm_t}/xfwm4" ] || _xfwm_t="Default"

                # Only lay down the stock layout ONCE; re-running every boot reset user panel/WM customizations.
                if [ ! -f "${_xfd}/xfwm4.xml" ]; then cat << EXFWMEOF > "${_xfd}/xfwm4.xml" 2>/dev/null || true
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
fi
                # Sleek single dark 32px desktop top bar (Whisker Menu if installed, else applicationsmenu; removes clunky bottom panel)
                _xf_menu="applicationsmenu"
                if [ -f /usr/lib/aarch64-linux-gnu/xfce4/panel/plugins/libwhiskermenu.so ] || \
                   [ -f /usr/lib/xfce4/panel/plugins/libwhiskermenu.so ] || \
                   [ -f /usr/lib64/xfce4/panel/plugins/libwhiskermenu.so ]; then
                    _xf_menu="whiskermenu"
                fi
                if [ ! -f "${_xfd}/xfce4-panel.xml" ]; then cat << EXPNLEOF > "${_xfd}/xfce4-panel.xml" 2>/dev/null || true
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
fi
                if [ ! -f "${_xfd}/xfce4-desktop.xml" ]; then cat << EXDTEOF > "${_xfd}/xfce4-desktop.xml" 2>/dev/null || true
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
fi
                if [ -z "$_extra_gtk3_css" ]; then
                    _extra_gtk3_css=".xfce4-panel { background-color: #111214; color: #ECEAE4; border-bottom: 1px solid #2A2D32; }
.xfce4-panel button { background: transparent; color: #ECEAE4; border: none; border-radius: 2px; padding: 2px 8px; }
.xfce4-panel button:hover, .xfce4-panel button:checked { background-color: #22252A; color: #E05A2B; }"
                fi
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
                if [ ! -f "${HOME}/.config/lxqt/lxqt.conf" ]; then cat << ELXQTEOF > "${HOME}/.config/lxqt/lxqt.conf" 2>/dev/null || true
[General]
theme=dark
icon_theme=${_ico_t}
single_click_activate=false

[Qt]
style=Fusion
font="${_font_n}"
ELXQTEOF
fi
                if [ ! -f "${HOME}/.config/pcmanfm-qt/lxqt/settings.conf" ]; then cat << EPCMEOF > "${HOME}/.config/pcmanfm-qt/lxqt/settings.conf" 2>/dev/null || true
[Desktop]
BgColor=#0f1722
FgColor=#f1f5f9
ShadowColor=#000000
Wallpaper=${_wall}
WallpaperMode=zoom
ShowDesktopIcons=true
EPCMEOF
fi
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

        if [ -n "$_sync_bin" ]; then
            sh "$_sync_bin" --home "$HOME" --tier fat --de "$DE_FLAVOR" \
                --gtk-theme "$_gtk_t" --icon-theme "$_ico_t" --font "$_font_n" \
                --prefer-dark 1 --extra-gtk3-css "$_extra_gtk3_css" || true
        fi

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
        ;;
    entropic)
        unset ENTROPIC_FAT_DOCK ENTROPIC_PLANK_CUSTOM ENTROPIC_EXTRA_GTK3_CSS
        _sync_bin=""
        [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
        [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
        if [ -n "$_sync_bin" ]; then
            sh "$_sync_bin" --home "$HOME" --tier entropic --de "$DE_FLAVOR" || true
        fi
        ENTROPIC_X11_SHELL_BIN=""
        _x11_prebuilt="${ENTROPIC_DATUM_ROOT:-/opt/entropic/datum}/bin/entropic-x11-shell"
        _x11_prebuilt_sum="${ENTROPIC_DATUM_ROOT:-/opt/entropic/datum}/bin/entropic-x11-shell.srcsum"
        _x11_bin="/usr/local/bin/entropic-x11-shell"
        _x11_src="/tmp/entropic/entropic-x11-shell.c"
        _x11_ver="/usr/local/share/entropic-x11-shell.ver"
        _x11_inc="${ENTROPIC_DATUM_ROOT:-/opt/entropic/datum}/include"
        # A1/A3: same checksum-gated prebuilt contract as entropic-wl-presentd — the DATUM X11
        # shell uses the overlay prebuilt ONLY when it exists, is executable, AND its .srcsum
        # matches cksum(source + datum_tokens.h + datum_fonts.h); otherwise fall through to the
        # guarded in-guest compile path (which previously had no prebuilt route at all).
        _x11_prebuilt_ok=0
        _x11_prebuilt_why="absent or unverifiable"
        if [ -x "$_x11_prebuilt" ] && [ -f "$_x11_prebuilt_sum" ] && [ -f "$_x11_src" ] \
           && [ -f "${_x11_inc}/datum_tokens.h" ] && [ -f "${_x11_inc}/datum_fonts.h" ]; then
            _x11_sum_now="$(cat "$_x11_src" "${_x11_inc}/datum_tokens.h" "${_x11_inc}/datum_fonts.h" | cksum)"
            _x11_sum_want="$(cat "$_x11_prebuilt_sum" 2>/dev/null || true)"
            if [ -n "$_x11_sum_now" ] && [ "$_x11_sum_now" = "$_x11_sum_want" ]; then
                _x11_prebuilt_ok=1
            elif [ -n "$_x11_sum_want" ]; then
                _x11_prebuilt_why="srcsum mismatch"
            fi
        fi
        if [ "$_x11_prebuilt_ok" = "1" ]; then
            ENTROPIC_X11_SHELL_BIN="$_x11_prebuilt"
            printf '[ENTROPIC:DATUM-X11] Using overlay prebuilt entropic-x11-shell (srcsum verified)\n'
        elif [ -x "$_x11_prebuilt" ]; then
            printf '[ENTROPIC:DATUM-X11] overlay prebuilt entropic-x11-shell unusable (%s); rebuilding in guest\n' "$_x11_prebuilt_why"
        fi
        if [ -z "$ENTROPIC_X11_SHELL_BIN" ] && [ -f "$_x11_src" ]; then
            _x11_cc=""
            command -v gcc >/dev/null 2>&1 && _x11_cc="gcc"
            [ -z "$_x11_cc" ] && command -v clang >/dev/null 2>&1 && _x11_cc="clang"
            [ -z "$_x11_cc" ] && command -v cc >/dev/null 2>&1 && _x11_cc="cc"
            if [ -z "$_x11_cc" ] && [ ! -x "$_x11_bin" ]; then
                if command -v apt-get >/dev/null 2>&1; then
                    export DEBIAN_FRONTEND=noninteractive
                    apt-get update -y >/dev/null 2>&1 || true
                    apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends gcc libc6-dev >/dev/null 2>&1 || true
                elif command -v apk >/dev/null 2>&1; then
                    # S4: Chimera toolchain is clang/musl-devel (llvm-clang fallback), not gcc/musl-dev
                    if [ "${ENTROPIC_DISTRO_ID:-}" = "chimera_arm64" ] || grep -qi 'chimera' /etc/os-release 2>/dev/null; then
                        apk add --no-cache clang musl-devel >/dev/null 2>&1 \
                            || apk add --no-cache llvm-clang musl-devel >/dev/null 2>&1 || true
                    else
                        apk add --no-cache gcc musl-dev >/dev/null 2>&1 || true
                    fi
                elif command -v pacman >/dev/null 2>&1; then
                    pacman -Sy --noconfirm --needed gcc >/dev/null 2>&1 || true
                fi
                command -v gcc >/dev/null 2>&1 && _x11_cc="gcc"
                [ -z "$_x11_cc" ] && command -v clang >/dev/null 2>&1 && _x11_cc="clang"
                [ -z "$_x11_cc" ] && command -v cc >/dev/null 2>&1 && _x11_cc="cc"
            fi
            if [ -z "$_x11_cc" ] && [ -x "$_x11_bin" ]; then
                # V14: same precision as the Wayland lane — the .ver marker
                # proves the existing binary was built from these sources.
                if [ "$(cat "$_x11_ver" 2>/dev/null || true)" = "$(cksum "$_x11_src" | awk '{print $1"-"$2}')" ]; then
                    printf '[ENTROPIC:DATUM-X11] existing in-guest entropic-x11-shell matches the shipped sources (.ver verified); keeping it\n'
                else
                    printf '[ENTROPIC:DATUM-X11:WARN] overlay prebuilt unusable (%s) and no guest compiler; running the existing binary at %s which may not match the shipped sources\n' "$_x11_prebuilt_why" "$_x11_bin"
                fi
            fi
            if [ -n "$_x11_cc" ]; then
                mkdir -p /usr/local/bin /usr/local/share 2>/dev/null || true
                _x11_ch="$(cksum "$_x11_src" | awk '{print $1"-"$2}')"
                if [ ! -x "$_x11_bin" ] || [ "$(cat "$_x11_ver" 2>/dev/null || true)" != "$_x11_ch" ]; then
                    printf '[ENTROPIC:DATUM-X11] Compiling entropic-x11-shell (pure C11, zero external -dev deps)...\n'
                    if env -u LD_LIBRARY_PATH -u LD_PRELOAD "$_x11_cc" -std=c11 -O2 -Wall -Wextra -I"$_x11_inc" "$_x11_src" \
                        -o "${_x11_bin}.tmp.$$" -lm -lpthread >/tmp/entropic/x11-shell-build.log 2>&1; then
                        mv -f "${_x11_bin}.tmp.$$" "$_x11_bin"
                        chmod 0755 "$_x11_bin"
                        printf '%s\n' "$_x11_ch" > "$_x11_ver"
                    else
                        printf '[ENTROPIC:DATUM-X11:WARN] entropic-x11-shell compile failed (see x11-shell-build.log)\n'
                        rm -f "${_x11_bin}.tmp.$$" 2>/dev/null || true
                    fi
                fi
            fi
            [ -x "$_x11_bin" ] && ENTROPIC_X11_SHELL_BIN="$_x11_bin"
        fi
        if [ -n "$ENTROPIC_X11_SHELL_BIN" ]; then
            export ENTROPIC_X11_SHELL_BIN
            export XDG_CURRENT_DESKTOP="DATUM"
            export DESKTOP_SESSION="datum"
            printf '[ENTROPIC:GUI] tier=entropic de=%s datum=%s (DATUM X11 split: %s)\n' "$DE_FLAVOR" "${ENTROPIC_DATUM_THEME:-graphite}" "$ENTROPIC_X11_SHELL_BIN"
        else
            printf '[ENTROPIC:GUI] tier=entropic de=%s datum=%s (X11 base fallback — entropic-x11-shell unavailable)\n' "$DE_FLAVOR" "${ENTROPIC_DATUM_THEME:-graphite}"
        fi
        ;;
    thin|*)
        unset ENTROPIC_FAT_DOCK ENTROPIC_PLANK_CUSTOM ENTROPIC_EXTRA_GTK3_CSS
        _sync_bin=""
        [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
        [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
        if [ -n "$_sync_bin" ]; then
            sh "$_sync_bin" --home "$HOME" --tier thin --de "$DE_FLAVOR" || true
        fi
        printf '[ENTROPIC:GUI] tier=thin de=%s datum=%s\n' "$DE_FLAVOR" "${ENTROPIC_DATUM_THEME:-graphite}"
        ;;
    esac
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
        GDK_BACKEND="${GDK_BACKEND:-x11}" QT_QPA_PLATFORM="${QT_QPA_PLATFORM:-xcb}" QT_X11_NO_MITSHM=0 \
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
        ENTROPIC_DATUM_ROOT="${ENTROPIC_DATUM_ROOT:-/opt/entropic/datum}" \
        ENTROPIC_DATUM_ACTIVE="${ENTROPIC_DATUM_ACTIVE:-1}" \
        ENTROPIC_DATUM_THEME="${ENTROPIC_DATUM_THEME:-graphite}" \
        ENTROPIC_UI_DENSITY="${ENTROPIC_UI_DENSITY:-1.0}" \
        ENTROPIC_UI_TV="${ENTROPIC_UI_TV:-0}" \
        HOME="$HOME" USER="$USER" LANG="${LANG:-C.UTF-8}" NO_AT_BRIDGE="${NO_AT_BRIDGE:-1}" \
        dbus-update-activation-environment \
        DISPLAY XDG_RUNTIME_DIR XDG_SESSION_TYPE XDG_CURRENT_DESKTOP DESKTOP_SESSION XDG_DATA_DIRS \
        GDK_BACKEND QT_QPA_PLATFORM QT_X11_NO_MITSHM QT_XCB_GL_INTEGRATION \
        SDL_AUDIODRIVER AUDIODEV LIBGL_DRI3_DISABLE MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER \
        VK_ICD_FILENAMES VK_DRIVER_FILES LIBGL_DRIVERS_PATH __EGL_VENDOR_LIBRARY_DIRS \
        MESA_VK_WSI_DEBUG MESA_VK_WSI_PRESENT_MODE TU_DEBUG ZINK_DESCRIPTORS FD_DEV_FEATURES \
        GVFS_DISABLE_FUSE GIO_USE_VOLUME_MONITOR GIO_USE_VFS \
        GTK_A11Y GTK_USE_PORTAL PULSE_AUTOSPAWN PIPEWIRE_RUNTIME_DIR \
        ENTROPIC_DATUM_ROOT ENTROPIC_DATUM_ACTIVE ENTROPIC_DATUM_THEME ENTROPIC_UI_DENSITY ENTROPIC_UI_TV \
        HOME USER LANG NO_AT_BRIDGE \
        2>/dev/null || true

    for _dv in GTK_THEME FONTCONFIG_FILE QT_QPA_PLATFORMTHEME QT_STYLE_OVERRIDE; do
        eval "_dval=\"\${${_dv}:-}\""
        if [ -n "$_dval" ]; then
            env -u LD_PRELOAD -u LD_LIBRARY_PATH DBUS_SESSION_BUS_ADDRESS="$DBUS_SESSION_BUS_ADDRESS" \
                "${_dv}=${_dval}" dbus-update-activation-environment "$_dv" 2>/dev/null || true
        fi
    done
fi

case "$DE_FLAVOR" in
    xfce) SESSION_CMD="startxfce4" ;;
    lxqt) SESSION_CMD="startlxqt" ;;
    mate) SESSION_CMD="mate-session" ;;
    *)    SESSION_CMD="startxfce4" ;;
esac
if [ "${ENTROPIC_GUI_TIER:-thin}" = "entropic" ] && [ -n "${ENTROPIC_X11_SHELL_BIN:-}" ] && [ -x "${ENTROPIC_X11_SHELL_BIN:-}" ]; then
    SESSION_CMD="$ENTROPIC_X11_SHELL_BIN"
    printf '[ENTROPIC:DATUM-X11] Launching Entropic Datum (X11): %s\n' "$SESSION_CMD"
fi
if [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] && [ "${ENTROPIC_GUI_WM_SAFE:-1}" = "0" ] && [ -n "${ENTROPIC_PREFERRED_WM:-}" ]; then
    case "$ENTROPIC_PREFERRED_WM" in
        cinnamon2d)
            if command -v cinnamon-session-cinnamon2d >/dev/null 2>&1; then
                SESSION_CMD="cinnamon-session-cinnamon2d"
            fi
            ;;
        gala)
            # R15 (audit F-15): gala is a WM, not a session manager — exec'ing it bare
            # skipped XDG autostart (the hook's own entropic-plank.desktop died) and left
            # the Pantheon shell headless. Prefer the real session wrapper when present;
            # the guard launch list below gained wingpanel for the bare-WM fallback.
            if command -v gala-session >/dev/null 2>&1; then
                SESSION_CMD="gala-session"
            elif command -v gala >/dev/null 2>&1; then
                SESSION_CMD="gala"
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
        # R15 (audit F-15): wingpanel was in the DETECTION list but not the launch list —
        # the bare-gala fallback lane (gala-session absent) ran a WM with no panel at all.
        for _pnl in lxqt-panel xfce4-panel mate-panel wingpanel tint2 fbpanel; do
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
    if [ "${ENTROPIC_GUI_TIER:-thin}" = "entropic" ] && [ -n "${ENTROPIC_X11_SHELL_BIN:-}" ] && [ -x "${ENTROPIC_X11_SHELL_BIN:-}" ]; then
        printf '[ENTROPIC:GUARD] Skipping DE watchdog and universal shell guard for Entropic Datum X11\n'
    else
        if type entropic_distro_watchdog >/dev/null 2>&1; then
            entropic_distro_watchdog || true
        else
            sleep 5
        fi
        sleep 2
        entropic_universal_shell_guard || true
    fi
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
    # S1: hydrant-scoped kill ONLY — an unscoped process-kill would signal every
    # concurrent distro's desktop processes across the shared host /proc bind.
    for _stale in xfce4-panel xfsettingsd xfwm4 lxqt-panel mate-panel; do
        hydrant_pkill "$_stale" || true
    done
    sleep 0.3
    launch_desktop_session_once 1
    if ! { [ "${ENTROPIC_GUI_TIER:-thin}" = "entropic" ] && [ -n "${ENTROPIC_X11_SHELL_BIN:-}" ] && [ -x "${ENTROPIC_X11_SHELL_BIN:-}" ]; }; then
        (sleep 4; entropic_universal_shell_guard || true) &
    fi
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
