#!/bin/sh
# Bespoke runtime hook: Fedora 44 ARM64 (Experimental: dnf5 + systemd shadow + rolling GTK/XFCE4)
# Scopes Cairo rendering to XFCE desktop shell binaries to prevent Xvfb GLX/GSK aborts
# while keeping Turnip+Zink available for user apps.

_entropic_install_fedora_wrappers() {
    mkdir -p /usr/local/bin 2>/dev/null || true
    for _bin in xfwm4 xfce4-panel xfdesktop xfce4-session; do
        if [ -x "/usr/bin/${_bin}" ] && [ ! -f "/usr/local/bin/${_bin}" ]; then
            cat << EOF > "/usr/local/bin/${_bin}"
#!/bin/sh
export GDK_BACKEND=x11
export GDK_GL=disable
export GSK_RENDERER=cairo
export LIBGL_ALWAYS_SOFTWARE=1
export NO_AT_BRIDGE=1
exec /usr/bin/${_bin} "\$@"
EOF
            chmod 0755 "/usr/local/bin/${_bin}"
        fi
    done
}

distro_post_deploy_beautify() {
    entropic_datum_deps
}

entropic_distro_prepare() {
    entropic_datum_deps
    export XDG_SESSION_TYPE="x11"
    export XDG_CURRENT_DESKTOP="XFCE"
    export DESKTOP_SESSION="xfce"
    export NO_AT_BRIDGE=1
    export LIBGL_DRI3_DISABLE=1

    systemd-tmpfiles 2>/dev/null || true
    _entropic_install_fedora_wrappers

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
    if command -v xsetroot >/dev/null 2>&1; then
        xsetroot -solid "#111A2B" 2>/dev/null || true
    fi
    printf '[ENTROPIC:HOOK:fedora_arm64] Fedora 44 systemd-shadow + scoped XFCE profile ready\n'
}

entropic_distro_watchdog() {
    _w=0
    while [ "$_w" -lt 4 ]; do
        sleep 2
        if hydrant_pgrep xfwm4 >/dev/null 2>&1 && hydrant_pgrep xfce4-panel >/dev/null 2>&1; then
            return 0
        fi
        _w=$((_w + 1))
    done
    if ! hydrant_pgrep xfwm4 >/dev/null 2>&1 && [ -x /usr/bin/xfwm4 ]; then
        printf '[ENTROPIC:HOOK:fedora_arm64] xfwm4 absent after 8s; launching scoped Cairo xfwm4\n'
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="XFCE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo LIBGL_ALWAYS_SOFTWARE=1 NO_AT_BRIDGE=1 \
            /usr/bin/xfwm4 --compositor=off --replace >/tmp/entropic/wm-rescue.log 2>&1 &
    fi
    if ! hydrant_pgrep xfce4-panel >/dev/null 2>&1 && [ -x /usr/bin/xfce4-panel ]; then
        printf '[ENTROPIC:HOOK:fedora_arm64] xfce4-panel absent after 8s; launching scoped Cairo xfce4-panel\n'
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="XFCE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo LIBGL_ALWAYS_SOFTWARE=1 NO_AT_BRIDGE=1 \
            /usr/bin/xfce4-panel >/tmp/entropic/panel-rescue.log 2>&1 &
    fi
}

entropic_datum_deps() {
    # C2 (V9 pattern): rpm -q presence gate — dnf re-resolved remote metadata on EVERY
    # session start (30s+ on slow mirrors) even with all deps installed.
    _missing=0
    for _pkg in alsa-utils dbus-daemon libwayland-client xorg-x11-server-Xwayland; do
        rpm -q "$_pkg" >/dev/null 2>&1 || { _missing=1; break; }
    done
    [ "$_missing" = "0" ] && return 0
    dnf install -y --setopt=install_weak_deps=False alsa-utils dbus-daemon libwayland-client xorg-x11-server-Xwayland 2>/dev/null || true
}
