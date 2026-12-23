#!/bin/sh
# Bespoke runtime hook: Kali Linux ARM64 (Rolling XFCE)
# Fixes:
#   1. Empty /etc/machine-id in Kali LXC image.
#   2. Uncomposited xfwm4 + disabled xfce4-screensaver/light-locker under PRoot.
#   3. Rolling Kali GTK/xfwm4 ABI guard against GPU vault LD_LIBRARY_PATH skew.

entropic_distro_prepare() {
    export XDG_CURRENT_DESKTOP="XFCE"
    export DESKTOP_SESSION="xfce"
    export NO_AT_BRIDGE=1
    export LIBGL_DRI3_DISABLE=1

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

    _xfconf_dir="${HOME}/.config/xfce4/xfconf/xfce-perchannel-xml"
    mkdir -p "$_xfconf_dir"
    if [ ! -f "${_xfconf_dir}/xfwm4.xml" ]; then
        cat << 'EOF' > "${_xfconf_dir}/xfwm4.xml"
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfwm4" version="1.0">
  <property name="general" type="empty">
    <property name="use_compositing" type="bool" value="false"/>
    <property name="vblank_mode" type="string" value="off"/>
    <property name="theme" type="string" value="Default"/>
  </property>
</channel>
EOF
    fi

    if command -v xfconf-query >/dev/null 2>&1; then
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            xfconf-query -c xfwm4 -p /general/use_compositing -n -t bool -s false 2>/dev/null || true
    fi

    if command -v xsetroot >/dev/null 2>&1; then
        xsetroot -solid "#0D1520" 2>/dev/null || true
    fi

    for _bin in xfwm4 xfce4-panel; do
        if command -v "$_bin" >/dev/null 2>&1; then
            if ! "$_bin" --version >/dev/null 2>&1; then
                export ENTROPIC_CLEAN_SESSION_SHELL=1
                printf '[ENTROPIC:HOOK:kali_arm64] %s ABI probe failed under GPU vault; isolating shell\n' "$_bin"
                break
            fi
        fi
    done
    printf '[ENTROPIC:HOOK:kali_arm64] Kali ARM64 XFCE profile ready (clean_shell=%s)\n' "${ENTROPIC_CLEAN_SESSION_SHELL:-0}"
}

entropic_distro_watchdog() {
    _w=0
    while [ "$_w" -lt 5 ]; do
        sleep 2
        if pgrep -x xfwm4 >/dev/null 2>&1 && pgrep -x xfce4-panel >/dev/null 2>&1; then
            return 0
        fi
        _w=$((_w + 1))
    done
    if ! pgrep -x xfwm4 >/dev/null 2>&1 && command -v xfwm4 >/dev/null 2>&1; then
        printf '[ENTROPIC:HOOK:kali_arm64] xfwm4 still absent after 10s; launching clean xfwm4 --compositor=off\n'
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_CURRENT_DESKTOP="XFCE" NO_AT_BRIDGE=1 \
            xfwm4 --compositor=off --replace >/tmp/entropic/wm-rescue.log 2>&1 &
    fi
    if ! pgrep -x xfce4-panel >/dev/null 2>&1 && command -v xfce4-panel >/dev/null 2>&1; then
        printf '[ENTROPIC:HOOK:kali_arm64] xfce4-panel still absent after 10s; launching clean xfce4-panel\n'
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_CURRENT_DESKTOP="XFCE" NO_AT_BRIDGE=1 \
            xfce4-panel >/tmp/entropic/panel-rescue.log 2>&1 &
    fi
}
