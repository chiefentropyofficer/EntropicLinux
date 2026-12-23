#!/bin/sh
# Bespoke runtime hook: Debian Testing Forky (Rolling Qt6 LXQt + Openbox)
# Fixes:
#   1. Empty /etc/machine-id in Debian LXC.
#   2. Pre-seeds Openbox in lxqt/session.conf so first launch never stalls.
#   3. Guards rolling Qt6/glibc/libstdc++ ABI against Mesa vault mismatches.

entropic_distro_prepare() {
    export XDG_CURRENT_DESKTOP="LXQt"
    export DESKTOP_SESSION="lxqt"
    export QT_QPA_PLATFORM="xcb"
    export QT_X11_NO_MITSHM=0
    export QT_XCB_GL_INTEGRATION="none"
    export NO_AT_BRIDGE=1

    if [ ! -s /etc/machine-id ]; then
        if command -v dbus-uuidgen >/dev/null 2>&1; then
            dbus-uuidgen --ensure=/etc/machine-id 2>/dev/null || true
        elif [ -r /proc/sys/kernel/random/uuid ]; then
            tr -d '-' < /proc/sys/kernel/random/uuid > /etc/machine-id 2>/dev/null || true
        fi
    fi
    if [ -s /etc/machine-id ]; then
        mkdir -p /var/lib/dbus
        cp -f /etc/machine-id /var/lib/dbus/machine-id 2>/dev/null || true
    fi

    _lxqt_dir="${HOME}/.config/lxqt"
    mkdir -p "$_lxqt_dir"
    if [ ! -f "${_lxqt_dir}/session.conf" ] || ! grep -q '^window_manager=' "${_lxqt_dir}/session.conf" 2>/dev/null; then
        cat << 'EOF' > "${_lxqt_dir}/session.conf"
[General]
__userfile__=true
window_manager=openbox
EOF
    fi

    if command -v xsetroot >/dev/null 2>&1; then
        xsetroot -solid "#141B24" 2>/dev/null || true
    fi

    for _bin in lxqt-session lxqt-panel openbox; do
        if command -v "$_bin" >/dev/null 2>&1; then
            if ! "$_bin" --version >/dev/null 2>&1; then
                export ENTROPIC_CLEAN_SESSION_SHELL=1
                printf '[ENTROPIC:HOOK:debian_testing] %s ABI probe failed under GPU vault; isolating shell\n' "$_bin"
                break
            fi
        fi
    done
    printf '[ENTROPIC:HOOK:debian_testing] Debian Testing Forky LXQt+Openbox profile ready (clean_shell=%s)\n' "${ENTROPIC_CLEAN_SESSION_SHELL:-0}"
}

entropic_distro_watchdog() {
    _w=0
    while [ "$_w" -lt 5 ]; do
        sleep 2
        if pgrep -x openbox >/dev/null 2>&1 && pgrep -x lxqt-panel >/dev/null 2>&1; then
            return 0
        fi
        _w=$((_w + 1))
    done
    if ! pgrep -x openbox >/dev/null 2>&1 && command -v openbox >/dev/null 2>&1; then
        printf '[ENTROPIC:HOOK:debian_testing] openbox still absent after 10s; launching clean openbox\n'
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            openbox --replace >/tmp/entropic/wm-rescue.log 2>&1 &
    fi
    if ! pgrep -x lxqt-panel >/dev/null 2>&1 && command -v lxqt-panel >/dev/null 2>&1; then
        printf '[ENTROPIC:HOOK:debian_testing] lxqt-panel still absent after 10s; launching clean lxqt-panel\n'
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_CURRENT_DESKTOP="LXQt" \
            QT_QPA_PLATFORM=xcb QT_XCB_GL_INTEGRATION=none \
            lxqt-panel >/tmp/entropic/panel-rescue.log 2>&1 &
    fi
}
