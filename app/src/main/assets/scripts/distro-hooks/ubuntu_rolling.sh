#!/bin/sh
# Bespoke runtime hook: Ubuntu Rolling 26.04 Resolute (MATE 1.28 + rolling GTK3/GTK4/glibc ABI)
# Fixes:
#   1. Empty /etc/machine-id in Ubuntu Resolute LXC breaking D-Bus + dconf.
#   2. GTK3 GLX / GTK4 GSK Vulkan crashes under Xvfb causing blank backdrop + cursor only.
#   3. Turnip GPU vault LD_LIBRARY_PATH ABI skew against Ubuntu 26.04's newer glibc/libstdc++/Mesa
#      silently crashing mate-session / marco / mate-panel / caja.
#   4. Empty /org/mate/panel/ toplevel-id-list after dconf reset (MATE 1.28 does not auto-apply
#      default-layout without explicit --reset --layout or populated dconf keys).
#   5. Watchdog verifying mapped panel window geometry (not a 1x1 hidden window) and rescuing
#      marco, mate-panel, and caja with clean Cairo/X11 wrappers.

entropic_write_resolute_panel_dconf() {
    if command -v dconf >/dev/null 2>&1; then
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            dconf load /org/mate/panel/ << 'EOF' 2>/dev/null || true
[general]
default-layout='entropic-resolute'
toplevel-id-list=['top', 'bottom']
object-id-list=['menu-bar', 'clock', 'window-list', 'workspace-switcher']

[toplevels/top]
orientation='top'
expand=true
size=28
screen=0
monitor=0

[toplevels/bottom]
orientation='bottom'
expand=true
size=26
screen=0
monitor=0

[objects/menu-bar]
object-type='menu-bar'
toplevel-id='top'
position=0
locked=true

[objects/clock]
object-type='applet'
applet-iid='ClockAppletFactory::ClockApplet'
toplevel-id='top'
position=0
panel-right-stick=true
locked=true

[objects/window-list]
object-type='applet'
applet-iid='WnckletFactory::WindowListApplet'
toplevel-id='bottom'
position=0
locked=true

[objects/workspace-switcher]
object-type='applet'
applet-iid='WnckletFactory::WorkspaceSwitcherApplet'
toplevel-id='bottom'
position=0
panel-right-stick=true
locked=true
EOF
    fi
}

entropic_distro_prepare() {
    export XDG_SESSION_TYPE="x11"
    export XDG_CURRENT_DESKTOP="MATE"
    export DESKTOP_SESSION="mate"
    export MATE_DESKTOP_SESSION_ID="this-is-deprecated"
    export GTK_OVERLAY_SCROLLING=0
    export NO_AT_BRIDGE=1
    export LIBGL_DRI3_DISABLE=1

    # Isolate Ubuntu 26.04 Resolute's rolling MATE 1.28 shell binaries from the GPU vault
    # LD_LIBRARY_PATH and LD_PRELOAD so glibc/Mesa skew never silently kills mate-panel or marco.
    # Terminals and user apps still source /etc/profile.d/entropic-hw.sh for Turnip+Zink acceleration.
    export ENTROPIC_CLEAN_SESSION_SHELL=1

    # Scope GDK_GL=disable / GSK_RENDERER=cairo strictly to the 3 MATE shell daemons via
    # /usr/local/bin wrappers so the desktop chrome never aborts on Xvfb GLX visuals while
    # user GTK3/GTK4/Vulkan apps launched from terminals/menus retain full GPU acceleration.
    mkdir -p /usr/local/bin
    if [ -x /usr/bin/marco ]; then
        cat << 'EOF' > /usr/local/bin/marco
#!/bin/sh
export XDG_SESSION_TYPE=x11
export XDG_CURRENT_DESKTOP=MATE
export GDK_BACKEND=x11
export GDK_GL=disable
export GSK_RENDERER=cairo
export LIBGL_DRI3_DISABLE=1
export NO_AT_BRIDGE=1
exec /usr/bin/marco --no-composite "$@"
EOF
        chmod 0755 /usr/local/bin/marco
    fi
    if [ -x /usr/bin/mate-panel ]; then
        cat << 'EOF' > /usr/local/bin/mate-panel
#!/bin/sh
export XDG_SESSION_TYPE=x11
export XDG_CURRENT_DESKTOP=MATE
export GDK_BACKEND=x11
export GDK_GL=disable
export GSK_RENDERER=cairo
export LIBGL_DRI3_DISABLE=1
export NO_AT_BRIDGE=1
exec /usr/bin/mate-panel "$@"
EOF
        chmod 0755 /usr/local/bin/mate-panel
    fi
    if [ -x /usr/bin/caja ]; then
        cat << 'EOF' > /usr/local/bin/caja
#!/bin/sh
export XDG_SESSION_TYPE=x11
export XDG_CURRENT_DESKTOP=MATE
export GDK_BACKEND=x11
export GDK_GL=disable
export GSK_RENDERER=cairo
export LIBGL_DRI3_DISABLE=1
export NO_AT_BRIDGE=1
export GIO_USE_VFS=local
exec /usr/bin/caja "$@"
EOF
        chmod 0755 /usr/local/bin/caja
    fi

    # 1. Populate /etc/machine-id + /var/lib/dbus/machine-id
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

    # 2. Core-only in-process MATE panel layout for Ubuntu Resolute
    if [ -d /usr/share/mate-panel/layouts ]; then
        cat << 'EOF' > /usr/share/mate-panel/layouts/entropic-resolute.layout
[Toplevel top]
orientation=top
expand=true
size=28

[Toplevel bottom]
orientation=bottom
expand=true
size=26

[Object menu-bar]
object-type=menu-bar
toplevel-id=top
position=0
locked=true

[Object clock]
object-type=applet
applet-iid=ClockAppletFactory::ClockApplet
toplevel-id=top
position=0
panel-right-stick=true
locked=true

[Object window-list]
object-type=applet
applet-iid=WnckletFactory::WindowListApplet
toplevel-id=bottom
position=0
locked=true

[Object workspace-switcher]
object-type=applet
applet-iid=WnckletFactory::WorkspaceSwitcherApplet
toplevel-id=bottom
position=0
panel-right-stick=true
locked=true
EOF
    fi

    # 3. Pre-configure Marco (no compositing), required session components, desktop icons, and panel tree
    mkdir -p "${HOME}/.config/dconf" "${HOME}/.config/autostart"
    if command -v gsettings >/dev/null 2>&1; then
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings set org.mate.session.required-components windowmanager 'marco' 2>/dev/null || true
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings set org.mate.session.required-components panel 'mate-panel' 2>/dev/null || true
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings set org.mate.session.required-components filemanager 'caja' 2>/dev/null || true
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings set org.mate.Marco.general compositing-manager false 2>/dev/null || true
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings set org.mate.screensaver idle-activation-enabled false 2>/dev/null || true
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings set org.mate.screensaver lock-enabled false 2>/dev/null || true
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings set org.mate.background draw-background true 2>/dev/null || true
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings set org.mate.background show-desktop-icons true 2>/dev/null || true
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings set org.mate.background color-shading-type 'solid' 2>/dev/null || true
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings set org.mate.background primary-color '#1A1F2B' 2>/dev/null || true
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings set org.mate.caja.desktop home-icon-visible true 2>/dev/null || true
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings set org.mate.caja.desktop computer-icon-visible true 2>/dev/null || true

        _stamp="${HOME}/.config/.entropic-resolute-mate-v4"
        _top_list="$(run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings get org.mate.panel toplevel-id-list 2>/dev/null || true)"
        if [ ! -f "$_stamp" ] || [ -z "$_top_list" ] || [ "$_top_list" = "@as []" ] || [ "$_top_list" = "[]" ]; then
            if command -v dconf >/dev/null 2>&1; then
                run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                    HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                    dconf reset -f /org/mate/panel/ 2>/dev/null || true
            fi
            entropic_write_resolute_panel_dconf
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.panel default-layout 'entropic-resolute' 2>/dev/null || true
            touch "$_stamp" 2>/dev/null || true
            printf '[ENTROPIC:HOOK:ubuntu_rolling] Seeded populated MATE panel dconf tree -> entropic-resolute\n'
        fi
    fi

    # 4. Paint solid backdrop immediately so cursor-only black screen is impossible
    if command -v xsetroot >/dev/null 2>&1; then
        xsetroot -solid "#1A1F2B" 2>/dev/null || true
    fi

    printf '[ENTROPIC:HOOK:ubuntu_rolling] Ubuntu Rolling Resolute MATE profile ready (clean_shell=1, bins: ms=%s mc=%s mp=%s cj=%s)\n' \
        "$(command -v mate-session || echo NONE)" \
        "$(command -v /usr/bin/marco || echo NONE)" \
        "$(command -v /usr/bin/mate-panel || echo NONE)" \
        "$(command -v /usr/bin/caja || echo NONE)"
}

entropic_panel_geometry_mapped() {
    if ! pgrep -x mate-panel >/dev/null 2>&1; then
        return 1
    fi
    if ! command -v xwininfo >/dev/null 2>&1; then
        return 0
    fi
    # Require an actual wide visible panel bar (width >= 300px, height 16-69px), never a 1x1 hidden window
    xwininfo -root -children 2>/dev/null | grep -iE '(Top Expanded Edge Panel|Bottom Expanded Edge Panel|Top Panel|Bottom Panel|mate-panel).*[0-9]{3,}x[1-6][0-9]' >/dev/null 2>&1
}

entropic_distro_watchdog() {
    # Wait up to 6s (3 x 2s) for cold PRoot mate-session startup; verify visible mapped panel geometry
    _w=0
    while [ "$_w" -lt 3 ]; do
        sleep 2
        if entropic_panel_geometry_mapped && pgrep -x marco >/dev/null 2>&1; then
            if ! pgrep -x caja >/dev/null 2>&1 && [ -x /usr/bin/caja ]; then
                run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                    HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="MATE" \
                    GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo NO_AT_BRIDGE=1 GIO_USE_VFS=local \
                    /usr/bin/caja --force-desktop >/tmp/entropic/caja-rescue.log 2>&1 &
            fi
            return 0
        fi
        _w=$((_w + 1))
    done

    {
        printf '[WATCHDOG +6s] Visible MATE panel/WM not mapped. Diagnostics:\n'
        printf '  bins: mate-session=%s marco=%s mate-panel=%s caja=%s mate-terminal=%s\n' \
            "$(command -v mate-session || echo NONE)" \
            "$(command -v /usr/bin/marco || echo NONE)" \
            "$(command -v /usr/bin/mate-panel || echo NONE)" \
            "$(command -v /usr/bin/caja || echo NONE)" \
            "$(command -v mate-terminal || echo NONE)"
        ps -ef 2>/dev/null | grep -E 'mate|marco|caja|dbus' | head -n 15 || true
        if command -v xwininfo >/dev/null 2>&1; then
            printf '--- xwininfo ---\n'
            xwininfo -root -children 2>/dev/null | head -n 25 || true
        fi
        printf '--- desktop.log ---\n'
        tail -n 20 /tmp/entropic/desktop.log 2>/dev/null || true
    } > /tmp/entropic/panel-rescue.log 2>&1

    if ! pgrep -x marco >/dev/null 2>&1 && [ -x /usr/bin/marco ]; then
        printf '[ENTROPIC:HOOK:ubuntu_rolling] Launching clean marco --no-composite\n'
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="MATE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo LIBGL_DRI3_DISABLE=1 NO_AT_BRIDGE=1 \
            /usr/bin/marco --no-composite --replace >/tmp/entropic/wm-rescue.log 2>&1 &
        sleep 0.5
    fi

    if [ -x /usr/bin/mate-panel ]; then
        pkill -x mate-panel 2>/dev/null || true
        sleep 0.2
        entropic_write_resolute_panel_dconf
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="MATE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo LIBGL_DRI3_DISABLE=1 NO_AT_BRIDGE=1 \
            /usr/bin/mate-panel --replace >>/tmp/entropic/panel-rescue.log 2>&1 &
    elif command -v mate-terminal >/dev/null 2>&1; then
        printf '[ENTROPIC:HOOK:ubuntu_rolling] mate-panel missing; opening mate-terminal fallback\n'
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo NO_AT_BRIDGE=1 \
            mate-terminal >>/tmp/entropic/panel-rescue.log 2>&1 &
    fi

    if ! pgrep -x caja >/dev/null 2>&1 && [ -x /usr/bin/caja ]; then
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="MATE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo LIBGL_DRI3_DISABLE=1 NO_AT_BRIDGE=1 GIO_USE_VFS=local \
            /usr/bin/caja --force-desktop >/tmp/entropic/caja-rescue.log 2>&1 &
    fi
}
