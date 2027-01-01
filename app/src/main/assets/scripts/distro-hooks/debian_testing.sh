#!/bin/sh
# Bespoke runtime hook: Debian Testing Forky (Rolling Qt6 LXQt 2.x + Openbox + Glycin/GTK4)
# Fixes:
#   1. Empty /etc/machine-id in Debian LXC.
#   2. Isolates rolling Qt6/glibc/libstdc++ shell binaries via ENTROPIC_CLEAN_SESSION_SHELL=1
#      (using run_clean_gui_proc so libentropic_shm.so stays preloaded while user apps get Turnip+Zink).
#   3. Scopes QT_XCB_GL_INTEGRATION=none + GDK_GL=disable to LXQt shell wrappers (/usr/local/bin).
#   4. Pre-seeds Openbox WM, clean bottom lxqt-panel.conf, and pcmanfm-qt backdrop + icons.
#   5. Relies on global POSIX bwrap-shim in entropic-session-entry.sh for Debian Forky Glycin loaders.
#   6. Hydrant-scoped watchdog verifying openbox, visible lxqt-panel, and pcmanfm-qt desktop.

distro_post_deploy_beautify() {
    entropic_datum_deps
}

entropic_distro_prepare() {
    entropic_datum_deps
    export XDG_SESSION_TYPE="x11"
    export XDG_CURRENT_DESKTOP="LXQt"
    export DESKTOP_SESSION="lxqt"
    export QT_QPA_PLATFORM="xcb"
    export QT_X11_NO_MITSHM=0
    export NO_AT_BRIDGE=1
    export LIBGL_DRI3_DISABLE=1

    # Isolate rolling Debian Forky Qt6/glibc shell binaries from Turnip GPU vault LD_LIBRARY_PATH
    # while terminals/user apps still source /etc/profile.d/entropic-hw.sh for Turnip+Zink.
    export ENTROPIC_CLEAN_SESSION_SHELL=1

    mkdir -p /usr/local/bin
    for _qtbin in lxqt-panel pcmanfm-qt lxqt-notificationd lxqt-runner; do
        if [ -x "/usr/bin/${_qtbin}" ]; then
            cat << EOF > "/usr/local/bin/${_qtbin}"
#!/bin/sh
export XDG_SESSION_TYPE=x11
export XDG_CURRENT_DESKTOP=LXQt
export QT_QPA_PLATFORM=xcb
export QT_X11_NO_MITSHM=0
export QT_XCB_GL_INTEGRATION=none
export QT_QUICK_BACKEND=software
export GDK_BACKEND=x11
export GDK_GL=disable
export GSK_RENDERER=cairo
export NO_AT_BRIDGE=1
exec /usr/bin/${_qtbin} "\$@"
EOF
            chmod 0755 "/usr/local/bin/${_qtbin}"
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

    _lxqt_dir="${HOME}/.config/lxqt"
    _pcm_dir="${HOME}/.config/pcmanfm-qt/lxqt"
    mkdir -p "$_lxqt_dir" "$_pcm_dir"

    if [ ! -f "${_lxqt_dir}/session.conf" ] || ! grep -q '^window_manager=' "${_lxqt_dir}/session.conf" 2>/dev/null; then
        cat << 'EOF' > "${_lxqt_dir}/session.conf"
[General]
__userfile__=true
window_manager=openbox
leave_confirmation=false
lock_screen_before_power_actions=false
EOF
    fi

    if [ ! -f "${_lxqt_dir}/panel.conf" ]; then
        cat << 'EOF' > "${_lxqt_dir}/panel.conf"
[General]
__userfile__=true
panels=panel1

[panel1]
alignment=0
animation-duration=0
background-color=@Variant(\0\0\0\x43\x1\xff\xff\x14\x14\x1b\x1b\x24\x24\0\0)
desktop=0
hidable=false
iconSize=22
lineCount=1
panelSize=32
plugins=mainmenu, quicklaunch, taskbar, desktopswitch, tray, clock
position=Bottom
reserve-space=true

[mainmenu]
type=mainmenu

[quicklaunch]
type=quicklaunch

[taskbar]
type=taskbar

[desktopswitch]
type=desktopswitch

[tray]
type=tray

[clock]
type=clock
EOF
    fi

    if [ ! -f "${_pcm_dir}/settings.conf" ]; then
        cat << 'EOF' > "${_pcm_dir}/settings.conf"
[Desktop]
WallpaperMode=color
BgColor=#141B24
FgColor=#F8FAFC
ShowHidden=false
EOF
    fi

    if command -v xsetroot >/dev/null 2>&1; then
        xsetroot -solid "#141B24" 2>/dev/null || true
    fi

    printf '[ENTROPIC:HOOK:debian_testing] Debian Testing Forky LXQt+Openbox profile ready (clean_shell=1, bins: ls=%s ob=%s lp=%s pc=%s)\n' \
        "$(command -v lxqt-session || echo NONE)" \
        "$(command -v openbox || echo NONE)" \
        "$(command -v /usr/bin/lxqt-panel || echo NONE)" \
        "$(command -v /usr/bin/pcmanfm-qt || echo NONE)"
}

entropic_distro_watchdog() {
    _w=0
    while [ "$_w" -lt 4 ]; do
        sleep 2
        if hydrant_pgrep openbox >/dev/null 2>&1 && hydrant_pgrep lxqt-panel >/dev/null 2>&1; then
            return 0
        fi
        _w=$((_w + 1))
    done
    if ! hydrant_pgrep openbox >/dev/null 2>&1 && command -v openbox >/dev/null 2>&1; then
        printf '[ENTROPIC:HOOK:debian_testing] openbox absent after 8s; launching clean openbox\n'
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" \
            openbox --replace >/tmp/entropic/wm-rescue.log 2>&1 &
        sleep 0.4
    fi
    if ! hydrant_pgrep lxqt-panel >/dev/null 2>&1 && [ -x /usr/bin/lxqt-panel ]; then
        printf '[ENTROPIC:HOOK:debian_testing] lxqt-panel absent after 8s; launching clean lxqt-panel\n'
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="LXQt" \
            QT_QPA_PLATFORM=xcb QT_XCB_GL_INTEGRATION=none QT_QUICK_BACKEND=software NO_AT_BRIDGE=1 \
            /usr/bin/lxqt-panel >/tmp/entropic/panel-rescue.log 2>&1 &
    fi
    if ! hydrant_pgrep pcmanfm-qt >/dev/null 2>&1 && [ -x /usr/bin/pcmanfm-qt ]; then
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="LXQt" \
            QT_QPA_PLATFORM=xcb QT_XCB_GL_INTEGRATION=none QT_QUICK_BACKEND=software NO_AT_BRIDGE=1 \
            /usr/bin/pcmanfm-qt --desktop --profile=lxqt >/tmp/entropic/desktop-rescue.log 2>&1 &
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
