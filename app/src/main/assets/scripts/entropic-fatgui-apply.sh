#!/bin/sh
# EntropicLinux Universal Native FatGUI / ThinGUI Builder & Asset Synthesizer
# Single source of truth used by both entropic-floor-init.sh (deploy) and RootfsManager (in-place switch).
# Guarantees every FatGUI-capable distro receives its real native full desktop experience (themes, icons,
# fonts, native wallpapers, dark WM chrome, modern launcher menu, workstation utilities, and opaque Plank dock)
# and reverts cleanly to Lightweight ThinGUI while preserving /home/entropic user data.
set -eu

export DEBIAN_FRONTEND=noninteractive
export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

DISTRO_ID="${ENTROPIC_DISTRO_ID:-unknown}"
DE_FLAVOR="${ENTROPIC_DE:-xfce}"
USERNAME="${ENTROPIC_USER:-entropic}"
UHOME="/home/${USERNAME}"
TIER="${ENTROPIC_GUI_TIER:-entropic}"
FAT_CLASS="${ENTROPIC_FAT_CLASS:-A}"

detect_pkg_mgr() {
    if command -v apt-get >/dev/null 2>&1; then printf 'apt'; return; fi
    if command -v apk >/dev/null 2>&1; then printf 'apk'; return; fi
    if command -v xbps-install >/dev/null 2>&1; then printf 'xbps'; return; fi
    if command -v pacman >/dev/null 2>&1; then printf 'pacman'; return; fi
    if command -v dnf >/dev/null 2>&1; then printf 'dnf'; return; fi
    if command -v zypper >/dev/null 2>&1; then printf 'zypper'; return; fi
    if command -v emerge >/dev/null 2>&1; then printf 'portage'; return; fi
    if command -v nix-env >/dev/null 2>&1; then printf 'nix'; return; fi
    printf 'unknown'
}

PKG_MGR="$(detect_pkg_mgr)"

# Keep /etc/entropic/profile.conf synchronized with active tier
if [ -f /etc/entropic/profile.conf ]; then
    if grep -q '^ENTROPIC_GUI_TIER=' /etc/entropic/profile.conf 2>/dev/null; then
        sed -i "s|^ENTROPIC_GUI_TIER=.*|ENTROPIC_GUI_TIER=${TIER}|" /etc/entropic/profile.conf || true
    else
        printf 'ENTROPIC_GUI_TIER=%s\n' "$TIER" >> /etc/entropic/profile.conf
    fi
fi

# Synthesize universal opaque Plank themes + Openbox/XFWM4 dark themes (zero uncomposited X11 artifacts)
entropic_install_universal_dark_themes() {
    # 1. Opaque Ubuntu-Dark Plank theme (full-height left Ubuntu Dock with #E95420 active indicator)
    mkdir -p /usr/share/plank/themes/Ubuntu-Dark /usr/share/plank/themes/Entropic-Dark 2>/dev/null || true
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

    # 2. Opaque Entropic-Dark Plank theme (sleek dark floating dock for XFCE/LXQt/MATE distros)
    cat << 'EEPLANK' > /usr/share/plank/themes/Entropic-Dark/dock.theme
[PlankTheme]
TopRoundness=0
BottomRoundness=0
LineWidth=1
OuterStrokeColor=38;;56;;78;;255
FillStartColor=18;;24;;34;;255
FillEndColor=13;;18;;26;;255
InnerStrokeColor=28;;40;;58;;255

[PlankDockTheme]
HorizPadding=4
TopPadding=2
BottomPadding=3
ItemPadding=4
IndicatorSize=4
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
BadgeColor=0;;229;;255;;255
EEPLANK

    # 3. Sleek dark Openbox-3 theme (Debian Trixie / Testing LXQt)
    mkdir -p /usr/share/themes/Entropic-Dark/openbox-3 2>/dev/null || true
    cat << 'EOBTHEME' > /usr/share/themes/Entropic-Dark/openbox-3/themerc
border.width: 1
border.color: #2A2D32
padding.width: 8
padding.height: 5
window.handle.width: 2
window.client.padding.width: 0
window.client.padding.height: 0
window.label.text.justify: left
window.active.title.bg: flat solid
window.active.title.bg.color: #191B1E
window.active.label.bg: parentrelative
window.active.label.text.color: #ECEAE4
window.active.button.unpressed.bg: parentrelative
window.active.button.unpressed.image.color: #9E9C94
window.active.button.hover.bg: flat solid
window.active.button.hover.bg.color: #22252A
window.active.button.hover.image.color: #E05A2B
window.active.button.pressed.bg: flat solid
window.active.button.pressed.bg.color: #E05A2B
window.active.button.pressed.image.color: #0A0B0C
window.active.button.disabled.bg: parentrelative
window.active.button.disabled.image.color: #474C54
window.active.handle.bg: flat solid
window.active.handle.bg.color: #191B1E
window.active.grip.bg: flat solid
window.active.grip.bg.color: #E05A2B
window.inactive.title.bg: flat solid
window.inactive.title.bg.color: #111214
window.inactive.label.bg: parentrelative
window.inactive.label.text.color: #63615A
window.inactive.button.unpressed.bg: parentrelative
window.inactive.button.unpressed.image.color: #63615A
window.inactive.handle.bg: flat solid
window.inactive.handle.bg.color: #111214
window.inactive.grip.bg: flat solid
window.inactive.grip.bg.color: #2A2D32
menu.border.width: 1
menu.border.color: #2A2D32
menu.title.bg: flat solid
menu.title.bg.color: #191B1E
menu.title.text.color: #E05A2B
menu.items.bg: flat solid
menu.items.bg.color: #191B1E
menu.items.text.color: #ECEAE4
menu.items.active.bg: flat solid
menu.items.active.bg.color: #22252A
menu.items.active.text.color: #FFFFFF
menu.separator.color: #2A2D32
EOBTHEME

    # 4. Sleek dark XFWM4 theme (guaranteed dark modern frames on every XFCE distro, even without arc-theme)
    mkdir -p /usr/share/themes/Entropic-Dark/xfwm4 2>/dev/null || true
    cat << 'EXFWMRC' > /usr/share/themes/Entropic-Dark/xfwm4/themerc
active_text_color=#ECEAE4
inactive_text_color=#9E9C94
active_color_1=#191B1E
active_hilight_1=#2A2D32
active_shadow_1=#0A0B0C
active_mid_1=#191B1E
inactive_color_1=#111214
inactive_hilight_1=#22252A
inactive_shadow_1=#0A0B0C
inactive_mid_1=#111214
title_horizontal_offset=8
title_vertical_offset_active=0
title_vertical_offset_inactive=0
title_shadow_active=false
title_shadow_inactive=false
button_offset=6
button_spacing=4
maximized_offset=0
full_width_title=true
show_app_icon=true
EXFWMRC

    # Minimal crisp XPM sprites for Entropic-Dark xfwm4 titlebar, borders, and window buttons
    _xdir="/usr/share/themes/Entropic-Dark/xfwm4"
    for _t in title-1 title-2 title-3 title-4 title-5; do
        cat << 'EXPM' > "${_xdir}/${_t}-active.xpm"
/* XPM */
static char * x[] = {
"1 28 3 1",
"a c #E05A2B",
"b c #191B1E",
"c c #22252A",
"a","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","c"};
EXPM
        cat << 'EXPM' > "${_xdir}/${_t}-inactive.xpm"
/* XPM */
static char * x[] = {
"1 28 2 1",
"b c #111214",
"c c #1B2638",
"b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","b","c"};
EXPM
    done
    for _c in top-left top-right; do
        cp -f "${_xdir}/title-1-active.xpm" "${_xdir}/${_c}-active.xpm"
        cp -f "${_xdir}/title-1-inactive.xpm" "${_xdir}/${_c}-inactive.xpm"
    done
    cat << 'EXPM' > "${_xdir}/left-active.xpm"
/* XPM */
static char * x[] = {"2 1 2 1","a c #25364C","b c #191B1E","ab"};
EXPM
    cp -f "${_xdir}/left-active.xpm" "${_xdir}/right-active.xpm"
    cp -f "${_xdir}/left-active.xpm" "${_xdir}/bottom-left-active.xpm"
    cp -f "${_xdir}/left-active.xpm" "${_xdir}/bottom-right-active.xpm"
    cat << 'EXPM' > "${_xdir}/bottom-active.xpm"
/* XPM */
static char * x[] = {"1 2 2 1","a c #191B1E","b c #25364C","a","b"};
EXPM
    cp -f "${_xdir}/left-active.xpm" "${_xdir}/left-inactive.xpm"
    cp -f "${_xdir}/right-active.xpm" "${_xdir}/right-inactive.xpm"
    cp -f "${_xdir}/bottom-active.xpm" "${_xdir}/bottom-inactive.xpm"
    cp -f "${_xdir}/bottom-left-active.xpm" "${_xdir}/bottom-left-inactive.xpm"
    cp -f "${_xdir}/bottom-right-active.xpm" "${_xdir}/bottom-right-inactive.xpm"

    cat << 'EXPM' > "${_xdir}/close-active.xpm"
/* XPM */
static char * x[] = {
"16 16 3 1",
". c #191B1E",
"r c #E11D48",
"w c #FFFFFF",
"................",
"................",
"..rrrrrrrrrrrr..",
"..rrrrrrrrrrrr..",
"..rrwrrrrrrwrr..",
"..rrrwrrrrwrrr..",
"..rrrrwrrwrrrr..",
"..rrrrrwwrrrrr..",
"..rrrrrwwrrrrr..",
"..rrrrwrrwrrrr..",
"..rrrwrrrrwrrr..",
"..rrwrrrrrrwrr..",
"..rrrrrrrrrrrr..",
"..rrrrrrrrrrrr..",
"................",
"................"};
EXPM
    cp -f "${_xdir}/close-active.xpm" "${_xdir}/close-prelight.xpm"
    cp -f "${_xdir}/close-active.xpm" "${_xdir}/close-pressed.xpm"
    cat << 'EXPM' > "${_xdir}/close-inactive.xpm"
/* XPM */
static char * x[] = {
"16 16 2 1",
". c #111214",
"g c #63615A",
"................","................","................","................",
"....g......g....",".....g....g.....","......g..g......",".......gg.......",
".......gg.......","......g..g......",".....g....g.....","....g......g....",
"................","................","................","................"};
EXPM
    cat << 'EXPM' > "${_xdir}/maximize-active.xpm"
/* XPM */
static char * x[] = {
"16 16 2 1",
". c #191B1E",
"w c #9E9C94",
"................","................","................","...wwwwwwwwww...",
"...w........w...","...w........w...","...w........w...","...w........w...",
"...w........w...","...w........w...","...w........w...","...w........w...",
"...wwwwwwwwww...","................","................","................"};
EXPM
    cp -f "${_xdir}/maximize-active.xpm" "${_xdir}/maximize-prelight.xpm"
    cp -f "${_xdir}/maximize-active.xpm" "${_xdir}/maximize-pressed.xpm"
    cp -f "${_xdir}/maximize-active.xpm" "${_xdir}/maximize-toggled-active.xpm"
    cp -f "${_xdir}/maximize-active.xpm" "${_xdir}/maximize-toggled-prelight.xpm"
    cp -f "${_xdir}/maximize-active.xpm" "${_xdir}/maximize-toggled-pressed.xpm"
    cat << 'EXPM' > "${_xdir}/maximize-inactive.xpm"
/* XPM */
static char * x[] = {
"16 16 2 1",
". c #111214",
"g c #63615A",
"................","................","................","...gggggggggg...",
"...g........g...","...g........g...","...g........g...","...g........g...",
"...g........g...","...g........g...","...g........g...","...g........g...",
"...gggggggggg...","................","................","................"};
EXPM
    cp -f "${_xdir}/maximize-inactive.xpm" "${_xdir}/maximize-toggled-inactive.xpm"
    cat << 'EXPM' > "${_xdir}/hide-active.xpm"
/* XPM */
static char * x[] = {
"16 16 2 1",
". c #191B1E",
"w c #9E9C94",
"................","................","................","................",
"................","................","................","................",
"................","................","...wwwwwwwwww...","...wwwwwwwwww...",
"................","................","................","................"};
EXPM
    cp -f "${_xdir}/hide-active.xpm" "${_xdir}/hide-prelight.xpm"
    cp -f "${_xdir}/hide-active.xpm" "${_xdir}/hide-pressed.xpm"
    cat << 'EXPM' > "${_xdir}/hide-inactive.xpm"
/* XPM */
static char * x[] = {
"16 16 2 1",
". c #111214",
"g c #63615A",
"................","................","................","................",
"................","................","................","................",
"................","................","...gggggggggg...","...gggggggggg...",
"................","................","................","................"};
EXPM
    cp -f "${_xdir}/hide-active.xpm" "${_xdir}/menu-active.xpm"
    cp -f "${_xdir}/hide-inactive.xpm" "${_xdir}/menu-inactive.xpm"
}

apt_install_each() {
    for _p in "$@"; do
        if ! apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends "$_p"; then
            printf '[FATGUI:WARN] Optional package unavailable or failed: %s\n' "$_p"
        fi
    done
}

case "$TIER" in
fat)
    printf '\n[ENTROPIC:STAGE 1/2] Installing Full Native Fat GUI Desktop (%s, de=%s, pkg=%s, class=%s)\n' \
        "$DISTRO_ID" "$DE_FLAVOR" "$PKG_MGR" "$FAT_CLASS"

    entropic_install_universal_dark_themes

    # 1. Run bespoke per-distro hook beautifier if defined
    HOOK_RAN=0
    if [ -f "/tmp/entropic/distro-hook-${DISTRO_ID}.sh" ]; then
        # R7-34: per-distro staged hook (see RootfsManager) — the shared plain name could
        # be clobbered by another distro's concurrent deploy/tier-switch mid-source.
        . "/tmp/entropic/distro-hook-${DISTRO_ID}.sh" || true
        if command -v distro_post_deploy_beautify >/dev/null 2>&1; then
            distro_post_deploy_beautify || printf '[FATGUI:WARN] Distro hook beautify reported warnings\n'
            HOOK_RAN=1
        fi
    fi

    # 2. Universal full native desktop suite per package manager & DE flavor (so EVERY distro gets a full desktop!)
    case "$PKG_MGR" in
        apt)
            [ -z "$(ls -A /var/lib/apt/lists 2>/dev/null || true)" ] && apt-get update -y || true
            case "$DISTRO_ID" in
                ubuntu_lts|ubuntu_rolling)
                    # Handled in depth by ubuntu_lts.sh / ubuntu_rolling.sh; ensure core desktop utilities exist even if hook skipped
                    if [ "$HOOK_RAN" = "0" ]; then
                        apt_install_each librsvg2-common yaru-theme-gtk yaru-theme-icon fonts-ubuntu \
                            ubuntu-wallpapers ubuntu-wallpapers-noble mate-applet-brisk-menu \
                            mate-control-center mate-system-monitor engrampa atril eom galculator synaptic papirus-icon-theme plank
                    fi
                    ;;
                debian_trixie|debian_testing)
                    apt_install_each librsvg2-common desktop-base papirus-icon-theme breeze-icon-theme \
                        lxqt-themes fonts-noto-core featherpad lximage-qt qps engrampa galculator synaptic plank
                    ;;
                kali_arm64)
                    apt_install_each librsvg2-common kali-themes kali-wallpapers-2025 kali-wallpapers-2024 \
                        papirus-icon-theme xfce4-whiskermenu-plugin xfce4-taskmanager xfce4-screenshooter \
                        engrampa atril galculator synaptic plank
                    ;;
                *)
                    case "$DE_FLAVOR" in
                        mate)
                            apt_install_each librsvg2-common arc-theme papirus-icon-theme fonts-noto-core \
                                mate-applet-brisk-menu mate-control-center mate-system-monitor engrampa atril eom galculator synaptic plank
                            ;;
                        lxqt)
                            apt_install_each librsvg2-common desktop-base papirus-icon-theme breeze-icon-theme \
                                lxqt-themes fonts-noto-core featherpad lximage-qt qps engrampa galculator synaptic plank
                            ;;
                        *)
                            apt_install_each librsvg2-common arc-theme papirus-icon-theme fonts-noto-core \
                                xfce4-whiskermenu-plugin xfce4-taskmanager xfce4-screenshooter xfce4-clipman-plugin \
                                engrampa atril ristretto galculator synaptic plank
                            ;;
                    esac
                    ;;
            esac
            apt-get clean 2>/dev/null || true
            ;;
        apk)
            apk update 2>/dev/null || true
            for _p in librsvg adwaita-icon-theme papirus-icon-theme font-noto xfce4-whiskermenu-plugin xfce4-taskmanager xfce4-screenshooter galculator plank; do
                apk add --no-cache "$_p" 2>/dev/null || printf '[FATGUI:WARN] apk pkg unavailable: %s\n' "$_p"
            done
            ;;
        xbps)
            xbps-install -Sy librsvg void-artwork arc-theme papirus-icon-theme noto-fonts-ttf \
                xfce4-whiskermenu-plugin xfce4-taskmanager xfce4-screenshooter engrampa galculator plank \
                || printf '[FATGUI:WARN] xbps FatGUI partial\n'
            ;;
        pacman)
            pacman -Sy --noconfirm 2>/dev/null || true
            for _p in librsvg archlinux-wallpaper arc-gtk-theme papirus-icon-theme noto-fonts \
                      xfce4-whiskermenu-plugin xfce4-taskmanager xfce4-screenshooter engrampa galculator plank; do
                pacman -S --noconfirm --needed "$_p" 2>/dev/null || printf '[FATGUI:WARN] pacman pkg unavailable: %s\n' "$_p"
            done
            ;;
        dnf)
            for _p in librsvg2 fedora-workstation-backgrounds arc-theme papirus-icon-theme google-noto-sans-fonts \
                      xfce4-whiskermenu-plugin xfce4-taskmanager xfce4-screenshooter engrampa galculator plank; do
                dnf install -y --setopt=install_weak_deps=False "$_p" 2>/dev/null || printf '[FATGUI:WARN] dnf pkg unavailable: %s\n' "$_p"
            done
            dnf clean all 2>/dev/null || true
            ;;
        zypper)
            export ZYPP_SINGLE_RPMTRANS=0
            for _p in librsvg-2-2 branding-openSUSE wallpaper-branding-openSUSE gtk3-metatheme-arc papirus-icon-theme \
                      noto-sans-fonts xfce4-panel-plugin-whiskermenu xfce4-taskmanager xfce4-screenshooter engrampa galculator plank; do
                zypper --non-interactive install --no-recommends "$_p" 2>/dev/null || printf '[FATGUI:WARN] zypper pkg unavailable: %s\n' "$_p"
            done
            zypper clean --all 2>/dev/null || true
            ;;
        portage)
            emerge --getbinpkgonly --noreplace x11-themes/arc-theme x11-themes/papirus-icon-theme xfce-extra/xfce4-whiskermenu-plugin 2>/dev/null \
                || printf '[FATGUI:WARN] portage FatGUI partial\n'
            ;;
        nix)
            NIX_REMOTE=local nix-env -iA nixpkgs.arc-theme nixpkgs.papirus-icon-theme nixpkgs.xfce.xfce4-whiskermenu-plugin 2>/dev/null \
                || printf '[FATGUI:WARN] nix FatGUI partial\n'
            ;;
    esac

    # Reset stale panel/desktop stamps so next boot applies upgraded FatGUI chrome immediately
    rm -f "${UHOME}/.config/.entropic-"*-mate-* "${UHOME}/.config/.entropic-xfce-fat-"* "${UHOME}/.config/.entropic-lxqt-fat-"* 2>/dev/null || true
    rm -rf "${UHOME}/.config/plank/dock1/launchers" 2>/dev/null || true
    chown -R "${USERNAME}:${USERNAME}" "${UHOME}/.config" 2>/dev/null || true

    _sync_bin=""
    [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
    [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
    if [ -n "$_sync_bin" ]; then
        sh "$_sync_bin" --home "$UHOME" --tier fat --de "$DE_FLAVOR" || true
    fi
    chown -R "${USERNAME}:${USERNAME}" "${UHOME}/.config" 2>/dev/null || true

    printf '\n[ENTROPIC:STAGE 2/2] Refreshing icon & font caches (Native Fat GUI ready, /home/%s preserved)\n' "$USERNAME"
    fc-cache -f >/dev/null 2>&1 || true
    ;;
entropic)
    printf '\n[ENTROPIC:STAGE 1/2] Applying Entropic GUI (DATUM Pantheon over %s base, /home/%s preserved)\n' "$DE_FLAVOR" "$USERNAME"
    rm -f "${UHOME}/.config/autostart/entropic-plank.desktop" \
          "${UHOME}/.config/.entropic-"*-mate-* \
          "${UHOME}/.config/.entropic-xfce-fat-"* \
          "${UHOME}/.config/.entropic-lxqt-fat-"* \
          "${UHOME}/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-desktop.xml" \
          "${UHOME}/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-panel.xml" 2>/dev/null || true

    # Best-effort install of lightweight Wayland/DATUM companion packages (foot, qt6ct, fontconfig, xdg-utils)
    case "$PKG_MGR" in
        apt)
            [ -z "$(ls -A /var/lib/apt/lists 2>/dev/null || true)" ] && apt-get update -y 2>/dev/null || true
            for _ep in foot qt6ct fontconfig xdg-utils; do
                apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends "$_ep" 2>/dev/null || true
            done
            apt-get clean 2>/dev/null || true
            ;;
        apk)
            for _ep in foot qt6ct fontconfig xdg-utils; do
                apk add --no-cache "$_ep" 2>/dev/null || true
            done
            ;;
        xbps)
            for _ep in foot qt6ct fontconfig xdg-utils; do
                xbps-install -Sy "$_ep" 2>/dev/null || true
            done
            ;;
        pacman)
            for _ep in foot qt6ct fontconfig xdg-utils; do
                pacman -Sy --noconfirm --needed "$_ep" 2>/dev/null || true
            done
            ;;
        dnf)
            for _ep in foot qt6ct fontconfig xdg-utils; do
                dnf -y --setopt=tsflags=nodocs --setopt=install_weak_deps=False install "$_ep" 2>/dev/null || true
            done
            dnf clean all 2>/dev/null || true
            ;;
        zypper)
            export ZYPP_SINGLE_RPMTRANS=0
            for _ep in foot qt6ct fontconfig xdg-utils; do
                zypper --non-interactive install --no-recommends "$_ep" 2>/dev/null || true
            done
            zypper clean --all 2>/dev/null || true
            ;;
        portage)
            emerge --getbinpkgonly --noreplace gui-apps/foot x11-misc/xdg-utils 2>/dev/null || true
            ;;
        nix)
            NIX_REMOTE=local nix-env -iA nixpkgs.foot nixpkgs.xdg-utils 2>/dev/null || true
            ;;
    esac

    _sync_bin=""
    [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
    [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
    if [ -n "$_sync_bin" ]; then
        sh "$_sync_bin" --home "$UHOME" --tier entropic --de "$DE_FLAVOR" || true
    fi
    chown -R "${USERNAME}:${USERNAME}" "${UHOME}/.config" 2>/dev/null || true
    fc-cache -f >/dev/null 2>&1 || true
    printf '\n[ENTROPIC:STAGE 2/2] Entropic Datum active (/home/%s and user CSS preserved)\n' "$USERNAME"
    ;;
thin|*)
    printf '\n[ENTROPIC:STAGE 1/2] Reverting to Lightweight Thin GUI (%s, /home/%s preserved)\n' "$DISTRO_ID" "$USERNAME"
    rm -f "${UHOME}/.config/autostart/entropic-plank.desktop" \
          "${UHOME}/.config/.entropic-"*-mate-* \
          "${UHOME}/.config/.entropic-xfce-fat-"* \
          "${UHOME}/.config/.entropic-lxqt-fat-"* \
          "${UHOME}/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-desktop.xml" \
          "${UHOME}/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-panel.xml" 2>/dev/null || true

    if [ "$DE_FLAVOR" = "xfce" ]; then
        mkdir -p "${UHOME}/.config/xfce4/xfconf/xfce-perchannel-xml" 2>/dev/null || true
        cat << 'EOFXFWM' > "${UHOME}/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml"
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfwm4" version="1.0">
  <property name="general" type="empty">
    <property name="use_compositing" type="bool" value="false"/>
    <property name="vblank_mode" type="string" value="off"/>
    <property name="theme" type="string" value="Default"/>
  </property>
</channel>
EOFXFWM
    elif [ "$DE_FLAVOR" = "lxqt" ]; then
        rm -f "${UHOME}/.config/lxqt/lxqt.conf" "${UHOME}/.config/openbox/rc.xml" 2>/dev/null || true
    fi

    _sync_bin=""
    [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
    [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
    if [ -n "$_sync_bin" ]; then
        sh "$_sync_bin" --home "$UHOME" --tier thin --de "$DE_FLAVOR" || true
    fi
    chown -R "${USERNAME}:${USERNAME}" "${UHOME}/.config" 2>/dev/null || true
    printf '\n[ENTROPIC:STAGE 2/2] Lightweight Thin GUI floor active (/home/%s and user CSS preserved)\n' "$USERNAME"
    ;;
esac
