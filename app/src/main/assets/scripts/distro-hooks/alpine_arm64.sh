#!/bin/sh
# Bespoke runtime hook: Alpine Linux ARM64 (musl + OpenRC + apk + XFCE4)
# Enforces strict musl ABI isolation from glibc GPU vaults and wires native musl Mesa/Freedreno ICDs.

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

    # Strict musl isolation: never preload glibc GPU vault libraries into musl binaries
    case ":${LD_LIBRARY_PATH:-}:" in
        *:/opt/entropic/gpu*) unset LD_LIBRARY_PATH ;;
    esac
    case "${VK_ICD_FILENAMES:-}" in
        /opt/entropic/gpu*) unset VK_ICD_FILENAMES VK_DRIVER_FILES ;;
    esac
    for _icd in /usr/share/vulkan/icd.d/*freedreno*.json /usr/share/vulkan/icd.d/*turnip*.json; do
        if [ -f "$_icd" ]; then
            export VK_ICD_FILENAMES="$_icd"
            export VK_DRIVER_FILES="$_icd"
            break
        fi
    done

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
        xsetroot -solid "#0D1520" 2>/dev/null || true
    fi
    printf '[ENTROPIC:HOOK:alpine_arm64] Alpine musl/OpenRC XFCE profile ready (icd=%s)\n' "${VK_ICD_FILENAMES:-software}"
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
    if ! hydrant_pgrep xfwm4 >/dev/null 2>&1 && command -v xfwm4 >/dev/null 2>&1; then
        printf '[ENTROPIC:HOOK:alpine_arm64] xfwm4 absent after 8s; launching clean xfwm4 --compositor=off\n'
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="XFCE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo NO_AT_BRIDGE=1 \
            xfwm4 --compositor=off --replace >/tmp/entropic/wm-rescue.log 2>&1 &
    fi
    if ! hydrant_pgrep xfce4-panel >/dev/null 2>&1 && command -v xfce4-panel >/dev/null 2>&1; then
        printf '[ENTROPIC:HOOK:alpine_arm64] xfce4-panel absent after 8s; launching clean xfce4-panel\n'
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="XFCE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo NO_AT_BRIDGE=1 \
            xfce4-panel >/tmp/entropic/panel-rescue.log 2>&1 &
    fi
}

entropic_datum_deps() {
    # C2: presence gate — 'apk add --no-cache' downloads the index unconditionally, which
    # ran a network round-trip on EVERY session start even with all deps installed.
    _missing=0
    for _pkg in alsa-utils dbus wayland-libs-client xwayland; do
        apk info -e "$_pkg" >/dev/null 2>&1 || { _missing=1; break; }
    done
    [ "$_missing" = "0" ] && return 0
    apk add --no-cache alsa-utils dbus wayland-libs-client xwayland 2>/dev/null || true
}
