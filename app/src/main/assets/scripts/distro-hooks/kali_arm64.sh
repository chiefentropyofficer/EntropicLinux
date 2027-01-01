#!/bin/sh
# Bespoke runtime hook: Kali Linux ARM64 (Rolling XFCE4 + Glycin/GTK3/4)
# Fixes:
#   1. Empty /etc/machine-id in Kali LXC image.
#   2. Isolates rolling Kali GTK3/glibc shell chrome via ENTROPIC_CLEAN_SESSION_SHELL=1
#      (using run_clean_gui_proc so libentropic_shm.so stays preloaded while user tools get Turnip+Zink).
#   3. Scopes GDK_GL=disable / GSK_RENDERER=cairo strictly to xfwm4, xfce4-panel, and xfdesktop.
#   4. Uncomposited xfwm4 + DPMS/screensaver suppression + solid #0D1520 backdrop.
#   5. Relies on global POSIX bwrap-shim in entropic-session-entry.sh for Kali rolling Glycin loaders.
#   6. Hydrant-scoped watchdog (hydrant_pgrep + run_clean_gui_proc) rescuing xfwm4, xfce4-panel, xfdesktop.

distro_post_deploy_beautify() {
    entropic_datum_deps
}

    # R7-33: this hook is invoked from the Wayland lane too (session-entry calls
    # entropic_distro_prepare before run_clean_display_proc is defined — that helper
    # lives on the X11 path). The hook used to die with "run_clean_display_proc: not
    # found" at its first _gset, the caller's `|| true` swallowed it, and every later
    # prepare step was silently skipped. Devuan demonstrates the intended contract:
    # export the Wayland session identity and return early instead of running the
    # X11-shell overrides.
    if [ "${ENTROPIC_DISPLAY_DRIVER:-}" = "wayland_dmabuf" ] || [ "${ENTROPIC_DISPLAY_DRIVER:-}" = "wayland_shm" ]; then
        export XDG_SESSION_TYPE="wayland"
        export XDG_CURRENT_DESKTOP="DATUM"
        export DESKTOP_SESSION="datum"
        export NO_AT_BRIDGE=1
        unset LIBGL_DRI3_DISABLE
        printf '[ENTROPIC:HOOK:kali_arm64] DATUM Wayland split ready (skipped X11-shell overrides)\n'
        return 0
    fi
entropic_distro_prepare() {
    entropic_datum_deps
    export XDG_SESSION_TYPE="x11"
    export XDG_CURRENT_DESKTOP="XFCE"
    export DESKTOP_SESSION="xfce"
    export NO_AT_BRIDGE=1
    export LIBGL_DRI3_DISABLE=1

    # Isolate rolling Kali XFCE shell binaries from Turnip GPU vault LD_LIBRARY_PATH skew
    export ENTROPIC_CLEAN_SESSION_SHELL=1

    mkdir -p /usr/local/bin
    if [ -x /usr/bin/xfwm4 ]; then
        cat << 'EOF' > /usr/local/bin/xfwm4
#!/bin/sh
export XDG_SESSION_TYPE=x11
export XDG_CURRENT_DESKTOP=XFCE
export GDK_BACKEND=x11
export GDK_GL=disable
export GSK_RENDERER=cairo
export LIBGL_DRI3_DISABLE=1
export NO_AT_BRIDGE=1
exec /usr/bin/xfwm4 --compositor=off "$@"
EOF
        chmod 0755 /usr/local/bin/xfwm4
    fi
    for _xfbin in xfce4-panel xfdesktop; do
        if [ -x "/usr/bin/${_xfbin}" ]; then
            cat << EOF > "/usr/local/bin/${_xfbin}"
#!/bin/sh
export XDG_SESSION_TYPE=x11
export XDG_CURRENT_DESKTOP=XFCE
export GDK_BACKEND=x11
export GDK_GL=disable
export GSK_RENDERER=cairo
export LIBGL_DRI3_DISABLE=1
export NO_AT_BRIDGE=1
exec /usr/bin/${_xfbin} "\$@"
EOF
            chmod 0755 "/usr/local/bin/${_xfbin}"
        fi
    done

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
    if [ ! -f "${_xfconf_dir}/xfce4-power-manager.xml" ]; then
        cat << 'EOF' > "${_xfconf_dir}/xfce4-power-manager.xml"
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfce4-power-manager" version="1.0">
  <property name="xfce4-power-manager" type="empty">
    <property name="dpms-enabled" type="bool" value="false"/>
    <property name="blank-on-ac" type="int" value="0"/>
    <property name="blank-on-battery" type="int" value="0"/>
    <property name="lock-screen-suspend-hibernate" type="bool" value="false"/>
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

    printf '[ENTROPIC:HOOK:kali_arm64] Kali ARM64 XFCE profile ready (clean_shell=1, bins: xs=%s wm=%s pn=%s dk=%s)\n' \
        "$(command -v startxfce4 || echo NONE)" \
        "$(command -v /usr/bin/xfwm4 || echo NONE)" \
        "$(command -v /usr/bin/xfce4-panel || echo NONE)" \
        "$(command -v /usr/bin/xfdesktop || echo NONE)"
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
        printf '[ENTROPIC:HOOK:kali_arm64] xfwm4 absent after 8s; launching clean xfwm4 --compositor=off\n'
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="XFCE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo LIBGL_DRI3_DISABLE=1 NO_AT_BRIDGE=1 \
            /usr/bin/xfwm4 --compositor=off --replace >/tmp/entropic/wm-rescue.log 2>&1 &
        sleep 0.4
    fi
    if ! hydrant_pgrep xfce4-panel >/dev/null 2>&1 && [ -x /usr/bin/xfce4-panel ]; then
        printf '[ENTROPIC:HOOK:kali_arm64] xfce4-panel absent after 8s; launching clean xfce4-panel\n'
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="XFCE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo LIBGL_DRI3_DISABLE=1 NO_AT_BRIDGE=1 \
            /usr/bin/xfce4-panel >/tmp/entropic/panel-rescue.log 2>&1 &
    fi
    if ! hydrant_pgrep xfdesktop >/dev/null 2>&1 && [ -x /usr/bin/xfdesktop ]; then
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="XFCE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo LIBGL_DRI3_DISABLE=1 NO_AT_BRIDGE=1 \
            /usr/bin/xfdesktop >/tmp/entropic/desktop-rescue.log 2>&1 &
    fi
}

entropic_datum_deps() {
    export DEBIAN_FRONTEND=noninteractive
    # S6: installed-check FIRST — when all four DATUM deps are present, skip the apt-get update
    # AND the install entirely (floor-init's cleanup empties /var/lib/apt/lists, which otherwise
    # forced a full update round-trip on every single session start).
    _deps_missing=0
    for _pkg in alsa-utils dbus libwayland-client0 xwayland; do
        if ! dpkg-query -W -f='${Status}' "$_pkg" 2>/dev/null | grep -q "install ok installed"; then
            _deps_missing=1
            break
        fi
    done
    [ "$_deps_missing" = "1" ] || return 0
    [ -z "$(ls -A /var/lib/apt/lists 2>/dev/null || true)" ] && apt-get update -y 2>/dev/null || true
    apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
        alsa-utils dbus libwayland-client0 xwayland 2>/dev/null || true
}
