#!/bin/sh
# Bespoke Hook: Pop!_OS / COSMIC ARM64 (Ubuntu 24.04 base + Pop/COSMIC Wayland-first with Class A failover)

distro_post_deploy_beautify() {
    [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] || return 0
    printf '[HOOK:pop_cosmic] Applying Pop!_OS / COSMIC Fat GUI (class=%s)...\n' "${ENTROPIC_FAT_CLASS:-A}"
    export DEBIAN_FRONTEND=noninteractive
    [ -z "$(ls -A /var/lib/apt/lists 2>/dev/null || true)" ] && apt-get update -y 2>/dev/null || true
    apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
        yaru-theme-gtk yaru-theme-icon papirus-icon-theme plank xfce4-whiskermenu-plugin fonts-firacode 2>/dev/null || true
    _UHOME="/home/${ENTROPIC_USER:-entropic}"
    mkdir -p "${_UHOME}/.config/gtk-3.0" "${_UHOME}/.config/autostart" 2>/dev/null || true
    cat << 'EOFGTK' > "${_UHOME}/.config/gtk-3.0/settings.ini"
[Settings]
gtk-theme-name=Yaru-dark
gtk-icon-theme-name=Papirus-Dark
gtk-font-name=Sans 10
gtk-application-prefer-dark-theme=1
EOFGTK
    cat << 'EOFDOCK' > "${_UHOME}/.config/autostart/entropic-plank.desktop"
[Desktop Entry]
Type=Application
Name=Pop Dock
Exec=sh -c 'sleep 1; command -v plank >/dev/null 2>&1 && exec plank'
X-GNOME-Autostart-enabled=true
EOFDOCK
    chown -R "${ENTROPIC_USER:-entropic}:${ENTROPIC_USER:-entropic}" "${_UHOME}/.config" 2>/dev/null || true
    apt-get clean 2>/dev/null || true
}

entropic_distro_prepare() {
    export ENTROPIC_DISTRO_HOOK="pop_cosmic"
    export NO_AT_BRIDGE=1
}
