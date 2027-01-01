#!/bin/sh
# Bespoke runtime hook: Devuan 6 Excalibur (SysVinit + XFCE4)
# Proven baseline: uncomposited xfwm4 + DPMS off + hydrant-scoped watchdog.

distro_post_deploy_beautify() {
    entropic_datum_deps
}

entropic_distro_prepare() {
    entropic_datum_deps
    if [ "${ENTROPIC_DISPLAY_DRIVER:-}" = "wayland_dmabuf" ] || [ "${ENTROPIC_DISPLAY_DRIVER:-}" = "wayland_shm" ]; then
        export XDG_SESSION_TYPE="wayland"
        export XDG_CURRENT_DESKTOP="DATUM"
        export DESKTOP_SESSION="datum"
        export NO_AT_BRIDGE=1
        unset LIBGL_DRI3_DISABLE
        printf '[ENTROPIC:HOOK:devuan_excalibur] DATUM Wayland split ready (skipped X11/XFCE overrides)\n'
        return 0
    fi
    if [ "${ENTROPIC_GUI_TIER:-}" = "entropic" ]; then
        export XDG_SESSION_TYPE="x11"
        export XDG_CURRENT_DESKTOP="DATUM"
        export DESKTOP_SESSION="datum"
        export NO_AT_BRIDGE=1
        export LIBGL_DRI3_DISABLE=1
        printf '[ENTROPIC:HOOK:devuan_excalibur] DATUM X11 split ready (skipped XFCE overrides)\n'
        return 0
    fi

    export XDG_SESSION_TYPE="x11"
    export XDG_CURRENT_DESKTOP="XFCE"
    export DESKTOP_SESSION="xfce"
    export NO_AT_BRIDGE=1
    export LIBGL_DRI3_DISABLE=1

    # Guarantee uncomposited xfwm4 so HWC ASurfaceControl owns all VSync pacing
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

    if command -v xsetroot >/dev/null 2>&1; then
        xsetroot -solid "#121822" 2>/dev/null || true
    fi
    printf '[ENTROPIC:HOOK:devuan_excalibur] XFCE uncomposited profile ready\n'
}

entropic_distro_watchdog() {
    if [ "${ENTROPIC_GUI_TIER:-}" = "entropic" ]; then
        return 0
    fi
    _w=0
    while [ "$_w" -lt 4 ]; do
        sleep 2
        if hydrant_pgrep xfwm4 >/dev/null 2>&1 && hydrant_pgrep xfce4-panel >/dev/null 2>&1; then
            return 0
        fi
        _w=$((_w + 1))
    done
    if ! hydrant_pgrep xfwm4 >/dev/null 2>&1 && command -v xfwm4 >/dev/null 2>&1; then
        printf '[ENTROPIC:HOOK:devuan_excalibur] xfwm4 absent after 8s; launching clean xfwm4 --compositor=off\n'
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="XFCE" \
            GDK_BACKEND=x11 NO_AT_BRIDGE=1 \
            xfwm4 --compositor=off --replace >/tmp/entropic/wm-rescue.log 2>&1 &
    fi
    if ! hydrant_pgrep xfce4-panel >/dev/null 2>&1 && command -v xfce4-panel >/dev/null 2>&1; then
        printf '[ENTROPIC:HOOK:devuan_excalibur] xfce4-panel absent after 8s; launching clean xfce4-panel\n'
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="XFCE" \
            GDK_BACKEND=x11 NO_AT_BRIDGE=1 \
            xfce4-panel >/tmp/entropic/panel-rescue.log 2>&1 &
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
