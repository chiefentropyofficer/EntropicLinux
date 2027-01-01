#!/bin/sh
# Bespoke runtime hook: openSUSE Leap 16.0 ARM64 (Core tier: zypper + XFCE4)
# Leap 16 defaults to Wayland desktop variants while keeping Xorg packages installable
# post-deploy, so this hook explicitly installs the X11/Xvfb + XFCE4 + DATUM build deps
# required for BOTH the X11 lane (Xvfb + entropic-presentd + entropic-x11-shell) and the
# Wayland lane (xwayland + entropic-wl-presentd). All package names verified against the
# Leap 16.0 aarch64 oss repository. Pins ZYPP_SINGLE_RPMTRANS=0 for PRoot RPM stability.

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

# Explicit lane package set (skip zypper entirely when everything is already installed,
# so steady-state boots pay no RPM round-trip).
_ENTROPIC_LEAP_X11_PKGS="xorg-x11-server-Xvfb Mesa-dri Mesa-libGL1 Mesa-libEGL1 libvulkan1"
_ENTROPIC_LEAP_XFCE_PKGS="xfwm4 xfce4-session xfce4-panel xfce4-settings xfdesktop thunar xfce4-terminal"
_ENTROPIC_LEAP_WAYLAND_PKGS="alsa-utils dbus-1 libwayland-client0 xwayland"
_ENTROPIC_LEAP_BUILD_PKGS="gcc make glibc-devel libX11-devel libXext-devel libXdamage-devel libXfixes-devel libXtst-devel libXrandr-devel"

entropic_leap_deps_present() {
    for _pkg in $_ENTROPIC_LEAP_X11_PKGS $_ENTROPIC_LEAP_XFCE_PKGS $_ENTROPIC_LEAP_WAYLAND_PKGS $_ENTROPIC_LEAP_BUILD_PKGS; do
        rpm -q "$_pkg" >/dev/null 2>&1 || return 1
    done
    return 0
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
    printf '[ENTROPIC:HOOK:opensuse_leap] openSUSE Leap 16.0 X11+XFCE4 lanes + zypper guard ready\n'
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

entropic_datum_deps() {
    if entropic_leap_deps_present; then
        return 0
    fi
    # The ZYPP pin must be in effect for THIS transaction: the beautify phase
    # calls this hook without entropic_distro_prepare's exports, and prepare
    # itself used to invoke it before its own export ran.
    ZYPP_SINGLE_RPMTRANS=0
    export ZYPP_SINGLE_RPMTRANS
    zypper --non-interactive install --no-recommends \
        $_ENTROPIC_LEAP_WAYLAND_PKGS \
        $_ENTROPIC_LEAP_X11_PKGS \
        $_ENTROPIC_LEAP_XFCE_PKGS \
        $_ENTROPIC_LEAP_BUILD_PKGS 2>/dev/null || true
}
