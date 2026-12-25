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

entropic_ensure_resolute_universe() {
    if [ -f /etc/apt/sources.list.d/ubuntu.sources ]; then
        if ! grep -q 'universe' /etc/apt/sources.list.d/ubuntu.sources 2>/dev/null; then
            sed -i 's/^Components: main$/Components: main universe/' /etc/apt/sources.list.d/ubuntu.sources 2>/dev/null || true
            sed -i 's/^Components: main restricted$/Components: main restricted universe/' /etc/apt/sources.list.d/ubuntu.sources 2>/dev/null || true
            printf '[FATGUI:ubuntu_rolling] Enabled universe component in ubuntu.sources\n'
        fi
    elif [ -f /etc/apt/sources.list ]; then
        if ! grep -q 'universe' /etc/apt/sources.list 2>/dev/null; then
            sed -i 's/ main$/ main universe/g' /etc/apt/sources.list 2>/dev/null || true
        fi
    fi
}

entropic_write_resolute_fat_wallpaper() {
    mkdir -p /usr/share/backgrounds 2>/dev/null || true
    if [ ! -s /usr/share/backgrounds/entropic-ubuntu-fat.png ] && command -v base64 >/dev/null 2>&1; then
        base64 -d << 'EPNGEOF' > /usr/share/backgrounds/entropic-ubuntu-fat.png 2>/dev/null || rm -f /usr/share/backgrounds/entropic-ubuntu-fat.png
iVBORw0KGgoAAAANSUhEUgAAACAAAAASCAYAAAA6yNxSAAAAAXNSR0IArs4c6QAAAARnQU1BAACxjwv8YQUAAAAJcEhZcwAADsMAAA7DAcdvqGQAAAT+SURBVEhLldNHUxtZGIXh3g4odVbs3GrlHJGJBkzOIsMQHLDn/6/PnCtRLpdrZuHFUyVt9H7fvVfSo7mBB3Mdd8Yabo1V3BgruDKWcalPaAlTfUwjXOhDTI0B9XBpdnFldnCdbuMm08JtpoG7bB33uRoeclU85itUxgPd50u4y0W4yRZxmSniPB3imA7MADtGAEmEbxi+1lcYXGZswtgSzhk+Z/iM4TN9QH2cG11cGB1MzTau0i1cM3z7Hn7MV/HE8HOhjBerhFcrmnmxiniyQjwWAg4T4JqmuQCn2QAHGQ5wxfCU4QttgnNtCWfaGKfaCCfakAbUpx5O9A5O9TaHaOHCbOIy3eD2NW4+3/iJ4VeGv9gRvjpFfJsJ+TnAF/pMz/Rg+7ixfEwLPk5yPqRzhs8YPlHHOFZHOFKHOFQH1KcedXGotXGktXCsN3FqNHBu1jFN13gCFR5vmQOU8MxtP9tFBkO8uSG+uwF+eOT7+E7f6LPn49n1ce/4uLI9nBU8SMcMHzF8qAxxoAywr/Sxp/Swq3SpQ23sqU3sqw0caHUc6TUOUeVdVninZV5BxLvmMReKeLXnG7+9h/8J5n7QG33xPTx7Hh5cD9cOB7A4wAHDewzvyn3syD18krvYljvYktvU4ucmtpU6Pik17KpV7GsVHOplnJglDhHNHtZNLsQD7/jJnh/1V276JjZnVHgLPHylV/qbQ9xygKnj4sR2Ie0wvM3wVqqLzVQHH1NtbKRaWE81qUF1fq/io1zBplLGtlrCjhZhXy/iyAhxyhc95YMSj+veCvDI4xXH/MIhXhkTXuiJHkTcczF1GecA+xYH2GR4I9nBerKNtWQLq8kmVhINLCfqVMNyskoVrCRLWE1FWJOL2FBCbGkhdvQQ+/w7HfM1n/FBTfO8Wz6wGz60Wx7xHTcVxMbXjIrwGcNH3HzXcrBZcCCtMbySaDHWxAeGJ/E6luI1jONVjOIVKlMJo0SEcaKISSrEshxiVQ2woQXY5H/5k+ljL+PjIOvjKO/hmI/rlPc7w5g4ahHdpx2Gtxheyzv4QNIHhifxBoN1jGI1DGJV9GMV9GJlKqEbi6iIXjxEPxFikAwxTAUYKwEmHGJZ87Fq+FjnEBtpD5sZD1tZD9s5F9t5F1u0SR8ZE9EVmuQcDHM2ulkb0ihWx5DhPsO9xQo6i2W0F0toLURoLhTRXAzRjBEHaCUCtJMBOhygK/voKT76qo+h5mGkexgbHpZMF5M0ZeaWMg7GWQcjGlA3Y6NFdaqkLUgi2hXRhRKDERqM1qm2EKLGuFCNBajG52oJH7Wkj3qKZA8NxUNTJQ7R0ly0dBdtQ3DQMueaVE/bqFKZItNCQB5Jrfdw/S9GqcpwRWC4vBigxPhM3EckcICIA0RJD1HKQ4lDlBR3TiXNmdMdRLqNIoWGjYA8w4JLNuWNAnIkzaIkomUqCQxHVGQ4jPkIGQ4Exv2EB59xwUu5czIpDlxBFWw4mg2bLM1CQWeQcpTRC0iT+U76NTyLUkgBwz55DHtxDy45jAt20oUlMF5IOSjIDvKCYiNHWQ6QVRmjNAcwtQIM0t9p71SS/jdMsyjZZCUYozzDQi7pIMt4RpBtpMlk3FCsGZ1xTWXkF8pvZJJmUfoZpZ9RmkUpR1lGM5RmVDBTDDKskyZbUBlWSFbmP/5fUr+R/ihMsyjppDGsMqyQzHCK4eQfKeBf1HRJFrn5fXwAAAAASUVORK5CYII=
EPNGEOF
    fi
}

distro_post_deploy_beautify() {
    [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] || return 0
    printf '[FATGUI:ubuntu_rolling] Installing Ubuntu Rolling Fat GUI stack (Yaru-dark + Ubuntu fonts + wallpapers + Plank dock)...\n'
    export DEBIAN_FRONTEND=noninteractive
    entropic_ensure_resolute_universe
    entropic_write_resolute_fat_wallpaper
    apt-get update -y || printf '[FATGUI:WARN] apt-get update returned non-zero\n'
    for _pkg in librsvg2-common yaru-theme-gtk yaru-theme-icon fonts-ubuntu ubuntu-wallpapers papirus-icon-theme plank; do
        if ! apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends "$_pkg"; then
            printf '[FATGUI:WARN] Package %s failed to install (continuing)\n' "$_pkg"
        fi
    done
    _uhome="/home/${ENTROPIC_USER:-entropic}"
    mkdir -p "${_uhome}/.config/gtk-3.0" "${_uhome}/.config/gtk-4.0"
    _gtk_t="Adwaita-dark"
    [ -d /usr/share/themes/Yaru-dark ] && _gtk_t="Yaru-dark"
    _ico_t="Adwaita"
    [ -d /usr/share/icons/Papirus-Dark ] && _ico_t="Papirus-Dark"
    [ -d /usr/share/icons/Yaru ] && _ico_t="Yaru"
    for _gd in "${_uhome}/.config/gtk-3.0" "${_uhome}/.config/gtk-4.0"; do
        cat << EGTKEOF > "${_gd}/settings.ini"
[Settings]
gtk-theme-name=${_gtk_t}
gtk-icon-theme-name=${_ico_t}
gtk-font-name=Ubuntu 11
gtk-application-prefer-dark-theme=1
EGTKEOF
    done
    chown -R "${ENTROPIC_USER:-entropic}:${ENTROPIC_USER:-entropic}" "${_uhome}/.config" 2>/dev/null || true
    printf '[FATGUI:OK] Ubuntu Rolling Fat GUI ready (gtk=%s icons=%s plank=%s)\n' \
        "$_gtk_t" "$_ico_t" "$(command -v plank || echo missing)"
}

entropic_write_resolute_panel_dconf() {
    _tier="${ENTROPIC_GUI_TIER:-thin}"
    if command -v dconf >/dev/null 2>&1; then
        if [ "$_tier" = "fat" ]; then
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                dconf load /org/mate/panel/ << 'EOF' 2>/dev/null || true
[general]
default-layout='entropic-resolute-fat'
toplevel-id-list=['top']
object-id-list=['menu-bar', 'window-list', 'workspace-switcher', 'clock']

[toplevels/top]
orientation='top'
expand=true
size=30
screen=0
monitor=0

[toplevels/top/background]
type='color'
color='#18141E'

[objects/menu-bar]
object-type='menu-bar'
toplevel-id='top'
position=0
locked=true

[objects/window-list]
object-type='applet'
applet-iid='WnckletFactory::WindowListApplet'
toplevel-id='top'
position=180
locked=true

[objects/workspace-switcher]
object-type='applet'
applet-iid='WnckletFactory::WorkspaceSwitcherApplet'
toplevel-id='top'
position=110
panel-right-stick=true
locked=true

[objects/clock]
object-type='applet'
applet-iid='ClockAppletFactory::ClockApplet'
toplevel-id='top'
position=0
panel-right-stick=true
locked=true
EOF
        else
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
        cat << 'EOF' > /usr/share/mate-panel/layouts/entropic-resolute-fat.layout
[Toplevel top]
orientation=top
expand=true
size=30

[Object menu-bar]
object-type=menu-bar
toplevel-id=top
position=0
locked=true

[Object window-list]
object-type=applet
applet-iid=WnckletFactory::WindowListApplet
toplevel-id=top
position=180
locked=true

[Object workspace-switcher]
object-type=applet
applet-iid=WnckletFactory::WorkspaceSwitcherApplet
toplevel-id=top
position=110
panel-right-stick=true
locked=true

[Object clock]
object-type=applet
applet-iid=ClockAppletFactory::ClockApplet
toplevel-id=top
position=0
panel-right-stick=true
locked=true
EOF
    fi

    # 3. Guarantee a valid Metacity window border theme (Ubuntu 26.04 Yaru lacks <window type="normal">)
    _marco_theme=""
    for _cand in Menta TraditionalOk Clearlooks Raleigh Entropic; do
        if [ -f "/usr/share/themes/${_cand}/metacity-1/metacity-theme-1.xml" ] || \
           [ -f "/usr/share/themes/${_cand}/metacity-1/metacity-theme-2.xml" ] || \
           [ -f "/usr/share/themes/${_cand}/metacity-1/metacity-theme-3.xml" ]; then
            _marco_theme="$_cand"
            break
        fi
    done
    if [ -z "$_marco_theme" ]; then
        mkdir -p /usr/share/themes/Entropic/metacity-1
        cat << 'EMETAEOF' > /usr/share/themes/Entropic/metacity-1/metacity-theme-1.xml
<?xml version="1.0"?>
<metacity_theme>
<info>
  <name>Entropic</name>
  <author>EntropicLinux</author>
  <date>2026</date>
  <description>Minimal dark fallback window frame for Ubuntu Rolling Marco</description>
</info>
<frame_geometry name="normal" rounded_top_left="false" rounded_top_right="false" rounded_bottom_left="false" rounded_bottom_right="false">
  <distance name="left_width" value="2"/>
  <distance name="right_width" value="2"/>
  <distance name="bottom_height" value="2"/>
  <distance name="left_titlebar_edge" value="6"/>
  <distance name="right_titlebar_edge" value="6"/>
  <distance name="button_width" value="20"/>
  <distance name="button_height" value="20"/>
  <distance name="title_vertical_pad" value="4"/>
  <border name="title_border" left="4" right="4" top="2" bottom="2"/>
  <border name="button_border" left="2" right="2" top="2" bottom="2"/>
</frame_geometry>
<draw_ops name="title_bg_focused">
  <rectangle color="#182230" x="0" y="0" width="width" height="height" filled="true"/>
  <line color="#00E5FF" x1="0" y1="height - 1" x2="width" y2="height - 1"/>
</draw_ops>
<draw_ops name="title_bg_unfocused">
  <rectangle color="#111824" x="0" y="0" width="width" height="height" filled="true"/>
</draw_ops>
<draw_ops name="title_text_focused">
  <title color="#F8FAFC" x="4" y="(height - title_height) / 2"/>
</draw_ops>
<draw_ops name="title_text_unfocused">
  <title color="#94A3B8" x="4" y="(height - title_height) / 2"/>
</draw_ops>
<draw_ops name="btn_close">
  <line color="#FB7185" x1="5" y1="5" x2="width - 5" y2="height - 5" width="2"/>
  <line color="#FB7185" x1="width - 5" y1="5" x2="5" y2="height - 5" width="2"/>
</draw_ops>
<draw_ops name="btn_max">
  <rectangle color="#94A3B8" x="5" y="5" width="width - 10" height="height - 10" filled="false"/>
</draw_ops>
<draw_ops name="btn_min">
  <line color="#94A3B8" x1="5" y1="height - 6" x2="width - 5" y2="height - 6" width="2"/>
</draw_ops>
<draw_ops name="blank"/>
<frame_style name="focused" geometry="normal">
  <piece position="entire_background" draw_ops="title_bg_focused"/>
  <piece position="title" draw_ops="title_text_focused"/>
  <button function="close" state="normal" draw_ops="btn_close"/>
  <button function="close" state="pressed" draw_ops="btn_close"/>
  <button function="maximize" state="normal" draw_ops="btn_max"/>
  <button function="maximize" state="pressed" draw_ops="btn_max"/>
  <button function="minimize" state="normal" draw_ops="btn_min"/>
  <button function="minimize" state="pressed" draw_ops="btn_min"/>
  <button function="menu" state="normal" draw_ops="blank"/>
  <button function="menu" state="pressed" draw_ops="blank"/>
</frame_style>
<frame_style name="unfocused" geometry="normal">
  <piece position="entire_background" draw_ops="title_bg_unfocused"/>
  <piece position="title" draw_ops="title_text_unfocused"/>
  <button function="close" state="normal" draw_ops="btn_close"/>
  <button function="close" state="pressed" draw_ops="btn_close"/>
  <button function="maximize" state="normal" draw_ops="btn_max"/>
  <button function="maximize" state="pressed" draw_ops="btn_max"/>
  <button function="minimize" state="normal" draw_ops="btn_min"/>
  <button function="minimize" state="pressed" draw_ops="btn_min"/>
  <button function="menu" state="normal" draw_ops="blank"/>
  <button function="menu" state="pressed" draw_ops="blank"/>
</frame_style>
<frame_style_set name="normal_set">
  <frame focus="yes" state="normal" resize="both" style="focused"/>
  <frame focus="no" state="normal" resize="both" style="unfocused"/>
  <frame focus="yes" state="maximized" style="focused"/>
  <frame focus="no" state="maximized" style="unfocused"/>
  <frame focus="yes" state="shaded" style="focused"/>
  <frame focus="no" state="shaded" style="unfocused"/>
  <frame focus="yes" state="maximized_and_shaded" style="focused"/>
  <frame focus="no" state="maximized_and_shaded" style="unfocused"/>
</frame_style_set>
<window type="normal" style_set="normal_set"/>
<window type="dialog" style_set="normal_set"/>
<window type="modal_dialog" style_set="normal_set"/>
<window type="menu" style_set="normal_set"/>
<window type="utility" style_set="normal_set"/>
<window type="border" style_set="normal_set"/>
</metacity_theme>
EMETAEOF
        _marco_theme="Entropic"
    fi

    # 4. Pre-configure Marco (no compositing + valid theme), required session components, desktop icons, and panel tree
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
            gsettings set org.mate.Marco.general theme "$_marco_theme" 2>/dev/null || true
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
        _gui_tier="${ENTROPIC_GUI_TIER:-thin}"
        entropic_write_resolute_fat_wallpaper
        if [ "$_gui_tier" = "fat" ]; then
            _gtk_t="Adwaita-dark"
            [ -d /usr/share/themes/Arc-Dark ] && _gtk_t="Arc-Dark"
            [ -d /usr/share/themes/Yaru-dark ] && _gtk_t="Yaru-dark"
            _ico_t="Adwaita"
            [ -d /usr/share/icons/Papirus-Dark ] && _ico_t="Papirus-Dark"
            [ -d /usr/share/icons/Yaru ] && _ico_t="Yaru"
            _wall="/usr/share/backgrounds/entropic-ubuntu-fat.png"
            for _cand in /usr/share/backgrounds/warty-final-ubuntu.png /usr/share/backgrounds/*ubuntu*.jpg /usr/share/backgrounds/*ubuntu*.png; do
                if [ -s "$_cand" ] && [ "$_cand" != "/usr/share/backgrounds/entropic-ubuntu-fat.png" ]; then
                    _wall="$_cand"
                    break
                fi
            done
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.interface gtk-theme "$_gtk_t" 2>/dev/null || true
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.interface icon-theme "$_ico_t" 2>/dev/null || true
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.interface font-name 'Ubuntu 11' 2>/dev/null || true
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.background color-shading-type 'vertical-gradient' 2>/dev/null || true
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.background primary-color '#300A24' 2>/dev/null || true
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.background secondary-color '#12081B' 2>/dev/null || true
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.background picture-filename "$_wall" 2>/dev/null || true
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.background picture-options 'zoom' 2>/dev/null || true
            if command -v plank >/dev/null 2>&1; then
                export ENTROPIC_FAT_DOCK="plank"
            fi
        else
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.interface gtk-theme 'Adwaita' 2>/dev/null || true
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.background color-shading-type 'solid' 2>/dev/null || true
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.background primary-color '#1A1F2B' 2>/dev/null || true
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.background picture-filename '' 2>/dev/null || true
            unset ENTROPIC_FAT_DOCK
        fi
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings set org.mate.caja.desktop home-icon-visible true 2>/dev/null || true
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings set org.mate.caja.desktop computer-icon-visible true 2>/dev/null || true

        _stamp="${HOME}/.config/.entropic-resolute-mate-${_gui_tier}-v5"
        _top_list="$(run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            gsettings get org.mate.panel toplevel-id-list 2>/dev/null || true)"
        if [ ! -f "$_stamp" ] || [ -z "$_top_list" ] || [ "$_top_list" = "@as []" ] || [ "$_top_list" = "[]" ]; then
            rm -f "${HOME}/.config/.entropic-resolute-mate-"* 2>/dev/null || true
            if command -v dconf >/dev/null 2>&1; then
                run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                    HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                    dconf reset -f /org/mate/panel/ 2>/dev/null || true
            fi
            entropic_write_resolute_panel_dconf
            _layout="entropic-resolute"
            [ "$_gui_tier" = "fat" ] && _layout="entropic-resolute-fat"
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set org.mate.panel default-layout "$_layout" 2>/dev/null || true
            touch "$_stamp" 2>/dev/null || true
            printf '[ENTROPIC:HOOK:ubuntu_rolling] Seeded populated MATE panel dconf tree -> %s\n' "$_layout"
        fi
    fi

    # 4. Paint solid backdrop immediately so cursor-only black screen is impossible
    if command -v xsetroot >/dev/null 2>&1; then
        if [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ]; then
            xsetroot -solid "#300A24" 2>/dev/null || true
        else
            xsetroot -solid "#1A1F2B" 2>/dev/null || true
        fi
    fi

    printf '[ENTROPIC:HOOK:ubuntu_rolling] Ubuntu Rolling Resolute MATE profile ready (clean_shell=1, bins: ms=%s mc=%s mp=%s cj=%s)\n' \
        "$(command -v mate-session || echo NONE)" \
        "$(command -v /usr/bin/marco || echo NONE)" \
        "$(command -v /usr/bin/mate-panel || echo NONE)" \
        "$(command -v /usr/bin/caja || echo NONE)"
}

entropic_panel_geometry_mapped() {
    if ! hydrant_pgrep mate-panel >/dev/null 2>&1; then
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
        if entropic_panel_geometry_mapped && hydrant_pgrep marco >/dev/null 2>&1; then
            if ! hydrant_pgrep caja >/dev/null 2>&1 && [ -x /usr/bin/caja ]; then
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
            printf -- '--- xwininfo ---\n'
            xwininfo -root -children 2>/dev/null | head -n 25 || true
        fi
        printf -- '--- desktop.log ---\n'
        tail -n 20 /tmp/entropic/desktop.log 2>/dev/null || true
    } > /tmp/entropic/panel-rescue.log 2>&1

    if ! hydrant_pgrep marco >/dev/null 2>&1 && [ -x /usr/bin/marco ]; then
        printf '[ENTROPIC:HOOK:ubuntu_rolling] Launching clean marco --no-composite\n'
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="MATE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo LIBGL_DRI3_DISABLE=1 NO_AT_BRIDGE=1 \
            /usr/bin/marco --no-composite --replace >/tmp/entropic/wm-rescue.log 2>&1 &
        sleep 0.5
    fi

    if [ -x /usr/bin/mate-panel ]; then
        hydrant_pkill mate-panel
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

    if ! hydrant_pgrep caja >/dev/null 2>&1 && [ -x /usr/bin/caja ]; then
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="MATE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo LIBGL_DRI3_DISABLE=1 NO_AT_BRIDGE=1 GIO_USE_VFS=local \
            /usr/bin/caja --force-desktop >/tmp/entropic/caja-rescue.log 2>&1 &
    fi
}
