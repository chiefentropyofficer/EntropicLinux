#!/bin/sh
# Bespoke runtime hook: Ubuntu 24.04 LTS Noble (MATE Desktop)
# Fixes:
#   1. Empty /etc/machine-id in LXC Ubuntu Noble breaking D-Bus & dconf activation.
#   2. Ubuntu's default mate-panel layout referencing uninstalled Recommends applets
#      (IndicatorAppletCompleteFactory, BriskMenuFactory, TrashAppletFactory).
#   3. Marco compositing starting enabled before autostart can disable it.
#   4. Missing desktop canvas / screensaver lockouts under rootless PRoot.

entropic_distro_prepare() {
    export XDG_CURRENT_DESKTOP="MATE"
    export DESKTOP_SESSION="mate"
    export MATE_DESKTOP_SESSION_ID="this-is-deprecated"
    export GTK_OVERLAY_SCROLLING=0
    export NO_AT_BRIDGE=1
    export LIBGL_DRI3_DISABLE=1

    # 1. Ubuntu Noble LXC ships without machine-id (required by dconf + MATE D-Bus)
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

    # 2. Install Noble core-only MATE panel layout (100% in-process built-in applets;
    #    eliminates BriskMenuFactory, IndicatorAppletCompleteFactory, TrashAppletFactory popups)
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

[Object notification-area]
object-type=applet
applet-iid=NotificationAreaAppletFactory::NotificationArea
toplevel-id=top
position=10
panel-right-stick=true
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

    # 3. Pre-configure Marco, screensaver, background, and panel layout BEFORE mate-session starts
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
            gsettings set org.mate.background color-shading-type 'solid' 2>/dev/null || true
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings set org.mate.background primary-color '#16202C' 2>/dev/null || true

        # One-time wipe of Ubuntu Noble's broken Brisk/Indicator/Trash panel entries
        _stamp="${HOME}/.config/.entropic-noble-mate-v2"
        if [ ! -f "$_stamp" ]; then
            if command -v dconf >/dev/null 2>&1; then
                run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                    HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                    dconf reset -f /org/mate/panel/ 2>/dev/null || true
            else
                run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                    HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                    gsettings reset-recursively org.mate.panel 2>/dev/null || true
            fi
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.panel default-layout 'entropic-noble' 2>/dev/null || true
            touch "$_stamp" 2>/dev/null || true
            printf '[ENTROPIC:HOOK:ubuntu_lts] Reset broken Ubuntu panel layout -> entropic-noble\n'
        else
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.panel default-layout 'entropic-noble' 2>/dev/null || true
        fi
    fi

    # 4. Paint solid root backdrop immediately so screen is never dead black while Caja loads
    if command -v xsetroot >/dev/null 2>&1; then
        xsetroot -solid "#16202C" 2>/dev/null || true
    fi

    # 5. Probe whether Turnip GPU vault LD_LIBRARY_PATH breaks Ubuntu Noble's marco/mate-panel ABI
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
    while [ "$_w" -lt 5 ]; do
        sleep 2
        if pgrep -x marco >/dev/null 2>&1 && pgrep -x mate-panel >/dev/null 2>&1; then
            return 0
        fi
        _w=$((_w + 1))
    done
    if ! pgrep -x marco >/dev/null 2>&1 && command -v marco >/dev/null 2>&1; then
        printf '[ENTROPIC:HOOK:ubuntu_lts] marco still absent after 10s; launching clean marco --no-composite\n'
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_CURRENT_DESKTOP="MATE" NO_AT_BRIDGE=1 \
            marco --no-composite --replace >/tmp/entropic/wm-rescue.log 2>&1 &
    fi
    if ! pgrep -x mate-panel >/dev/null 2>&1 && command -v mate-panel >/dev/null 2>&1; then
        printf '[ENTROPIC:HOOK:ubuntu_lts] mate-panel still absent after 10s; launching clean mate-panel\n'
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="MATE" NO_AT_BRIDGE=1 \
            mate-panel --replace >/tmp/entropic/panel-rescue.log 2>&1 &
    fi
}
