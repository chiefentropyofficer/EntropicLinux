#!/bin/sh
# Bespoke runtime hook: openSUSE Tumbleweed ARM64 (Experimental: zypper + rolling GTK/XFCE4)
# Pins ZYPP_SINGLE_RPMTRANS=0 for PRoot RPM stability and scopes Cairo wrappers to XFCE chrome.

_entropic_install_suse_wrappers() {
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
    export ZYPP_SINGLE_RPMTRANS=0

    systemd-tmpfiles 2>/dev/null || true
    _entropic_install_suse_wrappers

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
        xsetroot -solid "#0D1A18" 2>/dev/null || true
    fi
    printf '[ENTROPIC:HOOK:opensuse_tumbleweed] openSUSE Tumbleweed scoped XFCE + zypper guard ready\n'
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
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="XFCE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo LIBGL_ALWAYS_SOFTWARE=1 NO_AT_BRIDGE=1 \
            /usr/bin/xfwm4 --compositor=off --replace >/tmp/entropic/wm-rescue.log 2>&1 &
    fi
    if ! hydrant_pgrep xfce4-panel >/dev/null 2>&1 && [ -x /usr/bin/xfce4-panel ]; then
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="XFCE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo LIBGL_ALWAYS_SOFTWARE=1 NO_AT_BRIDGE=1 \
            /usr/bin/xfce4-panel >/tmp/entropic/panel-rescue.log 2>&1 &
    fi
}

_ENTROPIC_TW_WAYLAND_PKGS="alsa-utils dbus-1 libwayland-client0 xwayland"
_ENTROPIC_TW_X11_PKGS="xorg-x11-server-Xvfb Mesa-dri Mesa-libGL1 Mesa-libEGL1 libvulkan1"

entropic_tw_deps_present() {
    for _pkg in $_ENTROPIC_TW_WAYLAND_PKGS $_ENTROPIC_TW_X11_PKGS; do
        rpm -q "$_pkg" >/dev/null 2>&1 || return 1
    done
    return 0
}

entropic_datum_deps() {
    # V9: presence gate, mirroring the Leap hook. TW is rolling: an ungated
    # zypper round-trip here re-resolved the whole X11 set (often tens of MB
    # of RPMDB refresh) on every session start AND at deploy time.
    if entropic_tw_deps_present; then
        return 0
    fi
    # The ZYPP pin must be in effect for THIS transaction: the beautify phase
    # calls this hook without entropic_distro_prepare's exports, and prepare
    # itself used to invoke it before the export below ran.
    ZYPP_SINGLE_RPMTRANS=0
    export ZYPP_SINGLE_RPMTRANS
    zypper --non-interactive install --no-recommends \
        $_ENTROPIC_TW_WAYLAND_PKGS \
        $_ENTROPIC_TW_X11_PKGS 2>/dev/null || true
}
