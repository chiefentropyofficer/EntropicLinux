#!/bin/sh
# Bespoke runtime hook: Ubuntu 24.04 LTS Noble (MATE 1.26)
# Proven baseline upgraded with hydrant-scoped watchdog, populated /org/mate/panel/ dconf tree,
# clean GUI MIT-SHM rescue runner, and zero broken Recommends applets.

entropic_write_noble_panel_dconf() {
    if command -v dconf >/dev/null 2>&1; then
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            dconf load /org/mate/panel/ << 'EOF' 2>/dev/null || true
[general]
default-layout='entropic-noble'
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

    # 2. Core-only in-process MATE panel layout (eliminates BriskMenu/Indicator/Trash popups)
    if [ -d /usr/share/mate-panel/layouts ]; then
        cat << 'EOF' > /usr/share/mate-panel/layouts/entropic-noble.layout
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

    # 3. Pre-configure Marco, screensaver, desktop icons, and panel tree BEFORE mate-session starts
    mkdir -p "${HOME}/.config/dconf" "${HOME}/.config/autostart"
    if command -v gsettings >/dev/null 2>&1; then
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
            gsettings set org.mate.background primary-color '#16202C' 2>/dev/null || true

        _stamp="${HOME}/.config/.entropic-noble-mate-v3"
        _top_list="$(run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings get org.mate.panel toplevel-id-list 2>/dev/null || true)"
        if [ ! -f "$_stamp" ] || [ -z "$_top_list" ] || [ "$_top_list" = "@as []" ] || [ "$_top_list" = "[]" ]; then
            if command -v dconf >/dev/null 2>&1; then
                run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                    HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                    dconf reset -f /org/mate/panel/ 2>/dev/null || true
            fi
            entropic_write_noble_panel_dconf
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.panel default-layout 'entropic-noble' 2>/dev/null || true
            touch "$_stamp" 2>/dev/null || true
            printf '[ENTROPIC:HOOK:ubuntu_lts] Seeded populated MATE panel tree -> entropic-noble\n'
        fi
    fi

    if command -v xsetroot >/dev/null 2>&1; then
        xsetroot -solid "#16202C" 2>/dev/null || true
    fi

    if command -v mate-panel >/dev/null 2>&1; then
        if ! mate-panel --version >/dev/null 2>&1; then
            export ENTROPIC_CLEAN_SESSION_SHELL=1
            printf '[ENTROPIC:HOOK:ubuntu_lts] mate-panel ABI mismatch under GPU vault; isolating shell binaries\n'
        fi
    fi
    printf '[ENTROPIC:HOOK:ubuntu_lts] Ubuntu 24.04 Noble MATE profile ready\n'
}

entropic_distro_watchdog() {
    _w=0
    while [ "$_w" -lt 4 ]; do
        sleep 2
        if hydrant_pgrep marco >/dev/null 2>&1 && hydrant_pgrep mate-panel >/dev/null 2>&1; then
            return 0
        fi
        _w=$((_w + 1))
    done
    if ! hydrant_pgrep marco >/dev/null 2>&1 && command -v marco >/dev/null 2>&1; then
        printf '[ENTROPIC:HOOK:ubuntu_lts] marco absent after 8s; launching clean marco --no-composite\n'
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="MATE" \
            GDK_BACKEND=x11 NO_AT_BRIDGE=1 \
            marco --no-composite --replace >/tmp/entropic/wm-rescue.log 2>&1 &
    fi
    if ! hydrant_pgrep mate-panel >/dev/null 2>&1 && command -v mate-panel >/dev/null 2>&1; then
        printf '[ENTROPIC:HOOK:ubuntu_lts] mate-panel absent after 8s; launching clean mate-panel\n'
        entropic_write_noble_panel_dconf
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="MATE" \
            GDK_BACKEND=x11 NO_AT_BRIDGE=1 \
            mate-panel --replace >/tmp/entropic/panel-rescue.log 2>&1 &
    fi
}
