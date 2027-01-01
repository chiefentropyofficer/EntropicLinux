#!/bin/sh
# Bespoke runtime hook: Ubuntu Rolling 26.04 Resolute (Full Native Ubuntu Desktop Experience in FatGUI; fast MATE in ThinGUI)
# Isolates rolling MATE 1.28 shell binaries (marco, mate-panel, caja, plank) from GPU vault ABI skew while
# keeping Turnip+Zink full acceleration for all user apps and delivering authentic Ubuntu Left Dock + Brisk Top Bar + Yaru Dark.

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

entropic_ensure_resolute_yaru_chrome() {
    mkdir -p /usr/share/themes/Entropic-Yaru/metacity-1 /usr/share/plank/themes/Ubuntu-Dark 2>/dev/null || true
    cat << 'EMETAEOF' > /usr/share/themes/Entropic-Yaru/metacity-1/metacity-theme-1.xml
<?xml version="1.0"?>
<metacity_theme>
<info>
  <name>Entropic-Yaru</name>
  <author>EntropicLinux</author>
  <date>2026</date>
  <description>Ubuntu Yaru Dark window frame with Ubuntu Orange close button</description>
</info>
<frame_geometry name="normal" rounded_top_left="false" rounded_top_right="false" rounded_bottom_left="false" rounded_bottom_right="false">
  <distance name="left_width" value="1"/>
  <distance name="right_width" value="1"/>
  <distance name="bottom_height" value="1"/>
  <distance name="left_titlebar_edge" value="8"/>
  <distance name="right_titlebar_edge" value="8"/>
  <distance name="button_width" value="22"/>
  <distance name="button_height" value="22"/>
  <distance name="title_vertical_pad" value="6"/>
  <border name="title_border" left="4" right="4" top="3" bottom="3"/>
  <border name="button_border" left="3" right="3" top="3" bottom="3"/>
</frame_geometry>
<draw_ops name="title_bg_focused">
  <rectangle color="#2B2830" x="0" y="0" width="width" height="height" filled="true"/>
  <line color="#3E3946" x1="0" y1="0" x2="width" y2="0"/>
  <line color="#1A181F" x1="0" y1="height - 1" x2="width" y2="height - 1"/>
</draw_ops>
<draw_ops name="title_bg_unfocused">
  <rectangle color="#222026" x="0" y="0" width="width" height="height" filled="true"/>
  <line color="#17151B" x1="0" y1="height - 1" x2="width" y2="height - 1"/>
</draw_ops>
<draw_ops name="title_text_focused">
  <title color="#F7F7F7" x="(width - title_width) / 2" y="(height - title_height) / 2"/>
</draw_ops>
<draw_ops name="title_text_unfocused">
  <title color="#9B97A4" x="(width - title_width) / 2" y="(height - title_height) / 2"/>
</draw_ops>
<draw_ops name="btn_close_focused">
  <rectangle color="#E95420" x="2" y="2" width="width - 4" height="height - 4" filled="true"/>
  <line color="#FFFFFF" x1="7" y1="7" x2="width - 7" y2="height - 7" width="2"/>
  <line color="#FFFFFF" x1="width - 7" y1="7" x2="7" y2="height - 7" width="2"/>
</draw_ops>
<draw_ops name="btn_close_unfocused">
  <rectangle color="#3A3642" x="2" y="2" width="width - 4" height="height - 4" filled="true"/>
  <line color="#B0ACB8" x1="7" y1="7" x2="width - 7" y2="height - 7" width="1"/>
  <line color="#B0ACB8" x1="width - 7" y1="7" x2="7" y2="height - 7" width="1"/>
</draw_ops>
<draw_ops name="btn_max">
  <rectangle color="#3A3642" x="2" y="2" width="width - 4" height="height - 4" filled="true"/>
  <rectangle color="#E4E2E8" x="7" y="7" width="width - 14" height="height - 14" filled="false"/>
</draw_ops>
<draw_ops name="btn_min">
  <rectangle color="#3A3642" x="2" y="2" width="width - 4" height="height - 4" filled="true"/>
  <line color="#E4E2E8" x1="7" y1="height - 8" x2="width - 7" y2="height - 8" width="2"/>
</draw_ops>
<draw_ops name="blank"/>
<frame_style name="focused" geometry="normal">
  <piece position="entire_background" draw_ops="title_bg_focused"/>
  <piece position="title" draw_ops="title_text_focused"/>
  <button function="close" state="normal" draw_ops="btn_close_focused"/>
  <button function="close" state="pressed" draw_ops="btn_close_focused"/>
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
  <button function="close" state="normal" draw_ops="btn_close_unfocused"/>
  <button function="close" state="pressed" draw_ops="btn_close_unfocused"/>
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

    cat << 'EUPLANK' > /usr/share/plank/themes/Ubuntu-Dark/dock.theme
[PlankTheme]
TopRoundness=0
BottomRoundness=0
LineWidth=1
OuterStrokeColor=56;;50;;64;;255
FillStartColor=26;;24;;31;;255
FillEndColor=20;;18;;25;;255
InnerStrokeColor=42;;37;;49;;255

[PlankDockTheme]
HorizPadding=2
TopPadding=3
BottomPadding=3
ItemPadding=4
IndicatorSize=5
IconShadowSize=0
UrgentBounceHeight=1.2
LaunchBounceHeight=0.4
FadeOpacity=1
ClickTime=200
UrgentBounceTime=500
LaunchBounceTime=400
ActiveTime=200
SlideTime=200
FadeTime=200
HideTime=200
GlowSize=24
GlowTime=6000
GlowPulseTime=1800
UrgentHueShift=150
ItemMoveTime=300
CascadeHide=true
BadgeColor=233;;84;;32;;255
EUPLANK
}

entropic_find_resolute_wallpaper() {
    for _cand in /usr/share/backgrounds/warty-final-ubuntu.png /usr/share/backgrounds/ubuntu-default-greyscale-wallpaper.png; do
        [ -s "$_cand" ] && { printf '%s' "$_cand"; return 0; }
    done
    _best=""
    if [ -d /usr/share/backgrounds ]; then
        _best="$(find /usr/share/backgrounds \( -type f -o -type l \) \( -iname '*ubuntu*.png' -o -iname '*ubuntu*.jpg' -o -iname '*.png' -o -iname '*.jpg' \) ! -name 'entropic-*' 2>/dev/null | head -n 1 || true)"
    fi
    if [ -n "$_best" ] && [ -s "$_best" ]; then
        printf '%s' "$_best"
    else
        printf '/usr/share/backgrounds/entropic-ubuntu-fat.png'
    fi
}

entropic_detect_resolute_brisk_iid() {
    _bf="$(ls /usr/share/mate-panel/applets/*brisk*.mate-panel-applet 2>/dev/null | head -n 1 || true)"
    if [ -f "$_bf" ]; then
        _fac="$(awk -F= '/^Id=/{print $2; exit}' "$_bf" 2>/dev/null || true)"
        _app="$(awk '/^\[/{gsub(/[\[\]]/,""); if($0!="Applet Factory"){print $0; exit}}' "$_bf" 2>/dev/null || true)"
        if [ -n "$_fac" ] && [ -n "$_app" ]; then
            printf '%s::%s' "$_fac" "$_app"
            return 0
        fi
    fi
    printf ''
}

distro_post_deploy_beautify() {
    entropic_datum_deps
    [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] || return 0
    printf '[FATGUI:ubuntu_rolling] Installing Full Native Ubuntu Rolling Desktop Suite...\n'
    export DEBIAN_FRONTEND=noninteractive
    entropic_ensure_resolute_universe
    entropic_write_resolute_fat_wallpaper
    entropic_ensure_resolute_yaru_chrome
    apt-get update -y || printf '[FATGUI:WARN] apt-get update returned non-zero\n'
    for _pkg in \
        librsvg2-common yaru-theme-gtk yaru-theme-icon fonts-ubuntu fonts-ubuntu-console \
        ubuntu-wallpapers gtk2-engines-murrine \
        mate-applet-brisk-menu mate-control-center mate-system-monitor mate-utils \
        engrampa atril eom galculator synaptic papirus-icon-theme plank; do
        if ! apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends "$_pkg"; then
            printf '[FATGUI:WARN] Package %s unavailable or failed (continuing)\n' "$_pkg"
        fi
    done
    _uhome="/home/${ENTROPIC_USER:-entropic}"
    mkdir -p "${_uhome}/.config/gtk-3.0" "${_uhome}/.config/gtk-4.0"
    _gtk_t="Adwaita-dark"
    [ -d /usr/share/themes/Yaru-dark ] && _gtk_t="Yaru-dark"
    _ico_t="Adwaita"
    [ -d /usr/share/icons/Papirus-Dark ] && _ico_t="Papirus-Dark"
    [ -d /usr/share/icons/Yaru ] && _ico_t="Yaru"
    _sync_bin=""
    [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
    [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
    if [ -n "$_sync_bin" ]; then
        sh "$_sync_bin" --home "$_uhome" --tier fat --de mate \
            --gtk-theme "$_gtk_t" --icon-theme "$_ico_t" \
            --font "Ubuntu 11" --prefer-dark 1 || true
    fi
    chown -R "${ENTROPIC_USER:-entropic}:${ENTROPIC_USER:-entropic}" "${_uhome}/.config" 2>/dev/null || true
    printf '[FATGUI:OK] Ubuntu Rolling Full Desktop ready (gtk=%s icons=%s plank=%s)\n' \
        "$_gtk_t" "$_ico_t" "$(command -v plank || echo missing)"
}

entropic_write_resolute_panel_dconf() {
    _tier="${ENTROPIC_GUI_TIER:-thin}"
    if command -v dconf >/dev/null 2>&1; then
        if [ "$_tier" = "fat" ]; then
            _brisk_iid="$(entropic_detect_resolute_brisk_iid)"
            if [ -n "$_brisk_iid" ]; then
                run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                    HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                    dconf load /org/mate/panel/ << EOF 2>/dev/null || true
[general]
default-layout='entropic-resolute-fat'
toplevel-id-list=['top']
object-id-list=['brisk-menu', 'window-list', 'notification-area', 'workspace-switcher', 'clock']

[toplevels/top]
orientation='top'
expand=true
size=28
screen=0
monitor=0

[toplevels/top/background]
type='color'
color='#16141B'

[objects/brisk-menu]
object-type='applet'
applet-iid='${_brisk_iid}'
toplevel-id='top'
position=0
locked=true

[objects/window-list]
object-type='applet'
applet-iid='WnckletFactory::WindowListApplet'
toplevel-id='top'
position=120
locked=true

[objects/notification-area]
object-type='applet'
applet-iid='NotificationAreaAppletFactory::NotificationAreaApplet'
toplevel-id='top'
position=140
panel-right-stick=true
locked=true

[objects/workspace-switcher]
object-type='applet'
applet-iid='WnckletFactory::WorkspaceSwitcherApplet'
toplevel-id='top'
position=85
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
                run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                    HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                    gsettings set com.solus-project.brisk-menu label-text 'Activities' 2>/dev/null || true
            else
                run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                    HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                    dconf load /org/mate/panel/ << 'EOF' 2>/dev/null || true
[general]
default-layout='entropic-resolute-fat'
toplevel-id-list=['top']
object-id-list=['menu-bar', 'window-list', 'notification-area', 'workspace-switcher', 'clock']

[toplevels/top]
orientation='top'
expand=true
size=28
screen=0
monitor=0

[toplevels/top/background]
type='color'
color='#16141B'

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

[objects/notification-area]
object-type='applet'
applet-iid='NotificationAreaAppletFactory::NotificationAreaApplet'
toplevel-id='top'
position=140
panel-right-stick=true
locked=true

[objects/workspace-switcher]
object-type='applet'
applet-iid='WnckletFactory::WorkspaceSwitcherApplet'
toplevel-id='top'
position=85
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
            fi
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

entropic_seed_resolute_left_dock() {
    command -v plank >/dev/null 2>&1 || return 0
    export ENTROPIC_FAT_DOCK="plank"
    export ENTROPIC_PLANK_CUSTOM="1"
    _pdir="${HOME}/.config/plank/dock1/launchers"
    mkdir -p "$_pdir" 2>/dev/null || true
    if [ -z "$(ls -A "$_pdir" 2>/dev/null || true)" ]; then
        _idx=1
        for _df in \
            /usr/share/applications/caja-browser.desktop \
            /usr/share/applications/mate-terminal.desktop \
            /usr/share/applications/firefox.desktop \
            /usr/share/applications/firefox-esr.desktop \
            /usr/share/applications/chromium.desktop \
            /usr/share/applications/org.kde.kdenlive.desktop \
            /usr/share/applications/synaptic.desktop \
            /usr/share/applications/mate-system-monitor.desktop \
            /usr/share/applications/mate-control-center.desktop \
            /usr/share/applications/pluma.desktop \
            /usr/share/applications/galculator.desktop; do
            if [ -f "$_df" ]; then
                _bn="$(basename "$_df" .desktop)"
                printf '[PlankDockItemPreferences]\nLauncher=file://%s\n' "$_df" > "${_pdir}/0${_idx}-${_bn}.dockitem"
                _idx=$((_idx + 1))
            fi
        done
    fi
    if command -v dconf >/dev/null 2>&1; then
        _dock_theme="Ubuntu-Dark"
        [ -d /usr/share/plank/themes/Ubuntu-Dark ] || _dock_theme="Gtk+"
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
            dconf load /net/launchpad/plank/docks/dock1/ << EOF 2>/dev/null || true
[/]
theme='${_dock_theme}'
icon-size=44
position='left'
hide-mode='none'
alignment='fill'
items-alignment='start'
pin-only=false
show-dock-item=false
EOF
    fi
}

    # R7-33: this hook is invoked from the Wayland lane too (session-entry calls
    # entropic_distro_prepare before run_clean_display_proc is defined — that helper
    # lives on the X11 path). The hook used to die with "run_clean_display_proc: not
    # found" at its first _gset, the caller's `|| true` swallowed it, and every later
    # prepare step was silently skipped. Devuan demonstrates the intended contract:
    # export the Wayland session identity and return early instead of running the
    # X11-shell overrides.
entropic_distro_prepare() {
    if [ "${ENTROPIC_DISPLAY_DRIVER:-}" = "wayland_dmabuf" ] || [ "${ENTROPIC_DISPLAY_DRIVER:-}" = "wayland_shm" ]; then
        export XDG_SESSION_TYPE="wayland"
        export XDG_CURRENT_DESKTOP="DATUM"
        export DESKTOP_SESSION="datum"
        export NO_AT_BRIDGE=1
        unset LIBGL_DRI3_DISABLE
        printf '[ENTROPIC:HOOK:ubuntu_rolling] DATUM Wayland split ready (skipped X11-shell overrides)\n'
        return 0
    fi
    export XDG_SESSION_TYPE="x11"
    export XDG_CURRENT_DESKTOP="MATE"
    export DESKTOP_SESSION="mate"
    export MATE_DESKTOP_SESSION_ID="this-is-deprecated"
    export GTK_OVERLAY_SCROLLING=0
    export NO_AT_BRIDGE=1
    export LIBGL_DRI3_DISABLE=1
    export ENTROPIC_CLEAN_SESSION_SHELL=1

    # Scope GDK_GL=disable / GSK_RENDERER=cairo strictly to MATE shell daemons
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
    for _mbin in mate-panel caja plank; do
        if [ -x "/usr/bin/${_mbin}" ]; then
            cat << EOF > "/usr/local/bin/${_mbin}"
#!/bin/sh
export XDG_SESSION_TYPE=x11
export XDG_CURRENT_DESKTOP=MATE
export GDK_BACKEND=x11
export GDK_GL=disable
export GSK_RENDERER=cairo
export LIBGL_DRI3_DISABLE=1
export NO_AT_BRIDGE=1
export GIO_USE_VFS=local
exec /usr/bin/${_mbin} "\$@"
EOF
            chmod 0755 "/usr/local/bin/${_mbin}"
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

    entropic_write_resolute_fat_wallpaper
    entropic_ensure_resolute_yaru_chrome

    _gui_tier="${ENTROPIC_GUI_TIER:-thin}"
    mkdir -p "${HOME}/.config/gtk-3.0" "${HOME}/.config/dconf" "${HOME}/.config/autostart"
    _sync_bin=""
    [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
    [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
    if [ "$_gui_tier" = "fat" ]; then
        _ub_css='.mate-panel-menu-bar, PanelToplevel { background-color: #16141B; color: #F2F2F2; border-bottom: 1px solid #2A2533; font-family: "Ubuntu", sans-serif; font-weight: 500; }
.mate-panel-menu-bar button, PanelToplevel button { background-color: transparent; color: #F2F2F2; border: none; border-radius: 4px; padding: 2px 8px; }
.mate-panel-menu-bar button:hover, .mate-panel-menu-bar button:checked, PanelToplevel button:hover, PanelToplevel button:checked { background-color: #E95420; color: #FFFFFF; }'
        export ENTROPIC_EXTRA_GTK3_CSS="$_ub_css"
        if [ -n "$_sync_bin" ]; then
            ( . "$_sync_bin" && datum_write_managed_css "${HOME}/.config/gtk-3.0/gtk.css" "$_ub_css" ) || true
        fi
    else
        unset ENTROPIC_EXTRA_GTK3_CSS
        if [ -n "$_sync_bin" ]; then
            sh "$_sync_bin" --home "$HOME" --tier "$_gui_tier" --de mate || true
        fi
    fi

    if command -v gsettings >/dev/null 2>&1; then
        _gset() {
            run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
                HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" \
                gsettings set "$@" 2>/dev/null || true
        }
        _gset org.mate.session.required-components windowmanager 'marco'
        _gset org.mate.session.required-components panel 'mate-panel'
        _gset org.mate.session.required-components filemanager 'caja'
        _gset org.mate.Marco.general compositing-manager false
        _gset org.mate.screensaver idle-activation-enabled false
        _gset org.mate.screensaver lock-enabled false
        _gset org.mate.background draw-background true
        _gset org.mate.background show-desktop-icons true

        if [ "$_gui_tier" = "fat" ]; then
            _gtk_t="Adwaita-dark"
            [ -d /usr/share/themes/Arc-Dark ] && _gtk_t="Arc-Dark"
            [ -d /usr/share/themes/Yaru-dark ] && _gtk_t="Yaru-dark"
            _ico_t="Adwaita"
            [ -d /usr/share/icons/Papirus-Dark ] && _ico_t="Papirus-Dark"
            [ -d /usr/share/icons/Yaru ] && _ico_t="Yaru"
            _wall="$(entropic_find_resolute_wallpaper)"
            _gset org.mate.interface gtk-theme "$_gtk_t"
            _gset org.mate.interface icon-theme "$_ico_t"
            _gset org.mate.interface font-name 'Ubuntu 11'
            _gset org.mate.interface document-font-name 'Ubuntu 11'
            _gset org.mate.interface monospace-font-name 'Ubuntu Mono 11'
            _gset org.mate.Marco.general theme 'Entropic-Yaru'
            _gset org.mate.Marco.general titlebar-font 'Ubuntu Bold 10'
            _gset org.mate.Marco.general button-layout ':minimize,maximize,close'
            _gset org.mate.background color-shading-type 'vertical-gradient'
            _gset org.mate.background primary-color '#300A24'
            _gset org.mate.background secondary-color '#14091B'
            _gset org.mate.background picture-filename "$_wall"
            _gset org.mate.background picture-options 'zoom'
            _gset org.mate.caja.desktop home-icon-visible true
            _gset org.mate.caja.desktop trash-icon-visible true
            _gset org.mate.caja.desktop computer-icon-visible false
            entropic_seed_resolute_left_dock
        else
            _datum_root="${ENTROPIC_DATUM_ROOT:-/opt/entropic/datum}"
            _mate_gtk="Adwaita"
            if [ -d "${_datum_root}/share/themes/DATUM/gtk-3.0" ]; then
                _mate_gtk="DATUM"
                [ "${ENTROPIC_DATUM_THEME:-graphite}" = "paper" ] && [ -d "${_datum_root}/share/themes/DATUM-Paper/gtk-3.0" ] && _mate_gtk="DATUM-Paper"
            fi
            _gset org.mate.interface gtk-theme "$_mate_gtk"
            _gset org.mate.Marco.general theme 'Entropic-Yaru'
            _gset org.mate.background color-shading-type 'solid'
            _gset org.mate.background primary-color '#111214'
            _gset org.mate.background picture-filename ''
            unset ENTROPIC_FAT_DOCK ENTROPIC_PLANK_CUSTOM
        fi

        _stamp="${HOME}/.config/.entropic-resolute-mate-${_gui_tier}-v6"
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
            _gset org.mate.panel default-layout "$_layout"
            touch "$_stamp" 2>/dev/null || true
            printf '[ENTROPIC:HOOK:ubuntu_rolling] Seeded Ubuntu Rolling panel tree -> %s\n' "$_layout"
        fi
    fi

    if command -v xsetroot >/dev/null 2>&1; then
        if [ "$_gui_tier" = "fat" ]; then
            xsetroot -solid "#2C0A24" 2>/dev/null || true
        else
            xsetroot -solid "#1A1F2B" 2>/dev/null || true
        fi
    fi

    printf '[ENTROPIC:HOOK:ubuntu_rolling] Ubuntu Rolling profile ready (tier=%s clean_shell=1)\n' "$_gui_tier"
}

entropic_panel_geometry_mapped() {
    if ! hydrant_pgrep mate-panel >/dev/null 2>&1; then
        return 1
    fi
    if ! command -v xwininfo >/dev/null 2>&1; then
        return 0
    fi
    # Geometry must accept ANY panel orientation: the old pattern demanded a 3+ digit
    # width and an exactly-2-digit height, so a healthy user-configured VERTICAL panel
    # (e.g. 28x1280) never matched and the watchdog pkilled and relaunched it every boot.
    xwininfo -root -children 2>/dev/null | grep -iE '(Top Expanded Edge Panel|Bottom Expanded Edge Panel|Top Panel|Bottom Panel|mate-panel).*[0-9]+x[1-9][0-9]*' >/dev/null 2>&1
}

entropic_distro_watchdog() {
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

    if ! hydrant_pgrep marco >/dev/null 2>&1 && [ -x /usr/bin/marco ]; then
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="MATE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo LIBGL_DRI3_DISABLE=1 NO_AT_BRIDGE=1 \
            /usr/bin/marco --no-composite --replace >/tmp/entropic/wm-rescue.log 2>&1 &
        sleep 0.5
    fi
    if ! hydrant_pgrep mate-panel >/dev/null 2>&1 && [ -x /usr/bin/mate-panel ]; then
        # C5: guard restored (was in ubuntu_lts, lost in the rolling variant) — without it
        # the watchdog unconditionally killed a HEALTHY panel whenever the 6s geometry probe
        # missed (cold fontconfig caches, localized panel titles).
        entropic_write_resolute_panel_dconf
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="MATE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo LIBGL_DRI3_DISABLE=1 NO_AT_BRIDGE=1 \
            /usr/bin/mate-panel --replace >/tmp/entropic/panel-rescue.log 2>&1 &
    fi
    if ! hydrant_pgrep caja >/dev/null 2>&1 && [ -x /usr/bin/caja ]; then
        run_clean_gui_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" XDG_RUNTIME_DIR="$XDG_RUNTIME_DIR" XDG_SESSION_TYPE="x11" XDG_CURRENT_DESKTOP="MATE" \
            GDK_BACKEND=x11 GDK_GL=disable GSK_RENDERER=cairo LIBGL_DRI3_DISABLE=1 NO_AT_BRIDGE=1 GIO_USE_VFS=local \
            /usr/bin/caja --force-desktop >/tmp/entropic/caja-rescue.log 2>&1 &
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
