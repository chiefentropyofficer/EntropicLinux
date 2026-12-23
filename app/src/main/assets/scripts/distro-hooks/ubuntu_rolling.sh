#!/bin/sh
# Bespoke runtime hook: Ubuntu Rolling 26.04 Resolute (MATE + rolling GTK3/GTK4/glibc ABI)
# Fixes:
#   1. Empty /etc/machine-id in Ubuntu Resolute LXC breaking D-Bus + dconf.
#   2. GTK3 GLX / GTK4 GSK Vulkan crashes under Xvfb causing black screen + cursor only.
#   3. Turnip GPU vault LD_LIBRARY_PATH ABI skew against Ubuntu 26.04's newer glibc/libstdc++/Mesa
#      crashing mate-session / marco / mate-panel silently before any window maps.
#   4. Broken Ubuntu default mate-panel applets (BriskMenu, IndicatorApplet, TrashApplet).
#   5. mate-session systemd-user stall under rootless PRoot (active 3s WM + panel + desktop rescue).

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

    # Scope GDK_GL=disable strictly to marco (window manager) via /usr/local/bin/marco
    # so user GTK3/GTK4 apps retain full Turnip+Zink GPU acceleration.
    if [ -x /usr/bin/marco ]; then
        mkdir -p /usr/local/bin
        cat << 'EOF' > /usr/local/bin/marco
#!/bin/sh
export GDK_GL=disable
export GSK_RENDERER=cairo
exec /usr/bin/marco --no-composite "$@"
EOF
        chmod 0755 /usr/local/bin/marco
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

    # 3. Pre-configure Marco (no compositing!), screensaver, backdrop, and panel layout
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
            gsettings set org.mate.background primary-color '#1A1F2B' 2>/dev/null || true

        _stamp="${HOME}/.config/.entropic-resolute-mate-v3"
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
                gsettings set org.mate.panel default-layout 'entropic-resolute' 2>/dev/null || true
            touch "$_stamp" 2>/dev/null || true
            printf '[ENTROPIC:HOOK:ubuntu_rolling] Reset Ubuntu Rolling panel layout -> entropic-resolute\n'
        else
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.panel default-layout 'entropic-resolute' 2>/dev/null || true
        fi
    fi

    # 4. Paint solid backdrop immediately so cursor-only black screen is impossible
    if command -v xsetroot >/dev/null 2>&1; then
        xsetroot -solid "#1A1F2B" 2>/dev/null || true
    fi

    printf '[ENTROPIC:HOOK:ubuntu_rolling] Ubuntu Rolling Resolute MATE profile ready (clean_shell=1, bins: ms=%s mc=%s mp=%s)\n' \
        "$(command -v mate-session || echo NONE)" \
        "$(command -v /usr/bin/marco || echo NONE)" \
        "$(command -v mate-panel || echo NONE)"
}

entropic_distro_watchdog() {
    # Wait up to 6s (3 x 2s) for cold PRoot mate-session startup; verify BOTH process and mapped X11 panel window
    _w=0
    while [ "$_w" -lt 3 ]; do
        sleep 2
        if pgrep -x mate-panel >/dev/null 2>&1; then
            if ! command -v xwininfo >/dev/null 2>&1 || xwininfo -root -children 2>/dev/null | grep -qi 'mate-panel\|Top Expanded Edge Panel\|Bottom Expanded Edge Panel'; then
                return 0
            fi
        fi
        _w=$((_w + 1))
    done

    {
        printf '[WATCHDOG +6s] mate-panel not mapped. Diagnostics:\n'
        printf '  bins: mate-session=%s marco=%s mate-panel=%s caja=%s mate-terminal=%s\n' \
            "$(command -v mate-session || echo NONE)" \
            "$(command -v /usr/bin/marco || echo NONE)" \
            "$(command -v mate-panel || echo NONE)" \
            "$(command -v caja || echo NONE)" \
            "$(command -v mate-terminal || echo NONE)"
        ps -ef 2>/dev/null | grep -E 'mate|marco|caja|dbus' | head -n 15 || true
        printf '--- desktop.log ---\n'
        tail -n 20 /tmp/entropic/desktop.log 2>/dev/null || true
    } > /tmp/entropic/panel-rescue.log 2>&1

    if ! pgrep -x marco >/dev/null 2>&1 && [ -x /usr/bin/marco ]; then
        printf '[ENTROPIC:HOOK:ubuntu_rolling] Launching clean marco --no-composite\n'
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="MATE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo NO_AT_BRIDGE=1 \
            /usr/bin/marco --no-composite --replace >/tmp/entropic/wm-rescue.log 2>&1 &
        sleep 0.5
    fi

    if command -v mate-panel >/dev/null 2>&1; then
        # Reset layout cleanly and launch mate-panel directly (no invalid --layout flag without --reset)
        pkill -x mate-panel 2>/dev/null || true
        sleep 0.2
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="MATE" \
            GDK_BACKEND=x11 NO_AT_BRIDGE=1 \
            mate-panel --reset --layout entropic-resolute >>/tmp/entropic/panel-rescue.log 2>&1 || true
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="MATE" \
            GDK_BACKEND=x11 NO_AT_BRIDGE=1 \
            mate-panel --replace >>/tmp/entropic/panel-rescue.log 2>&1 &
    elif command -v mate-terminal >/dev/null 2>&1; then
        printf '[ENTROPIC:HOOK:ubuntu_rolling] mate-panel missing; opening mate-terminal fallback\n'
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" GDK_BACKEND=x11 NO_AT_BRIDGE=1 \
            mate-terminal >>/tmp/entropic/panel-rescue.log 2>&1 &
    fi

    if ! pgrep -x caja >/dev/null 2>&1 && command -v caja >/dev/null 2>&1; then
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="MATE" \
            GDK_BACKEND=x11 NO_AT_BRIDGE=1 \
            caja --force-desktop >/tmp/entropic/caja-rescue.log 2>&1 &
    fi
}
