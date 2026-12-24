#!/bin/sh
# Bespoke Hook: Parrot OS ARM64 (Debian 13 base + Parrot Dark/Cyan MATE styling)

distro_post_deploy_beautify() {
    [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] || return 0
    printf '[HOOK:parrot_arm64] Applying Parrot Dark/Cyan MATE Fat GUI...\n'
    export DEBIAN_FRONTEND=noninteractive
    [ -z "$(ls -A /var/lib/apt/lists 2>/dev/null || true)" ] && apt-get update -y 2>/dev/null || true
    apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
        arc-theme papirus-icon-theme plank mate-themes fonts-jetbrains-mono 2>/dev/null || true
    _UHOME="/home/${ENTROPIC_USER:-entropic}"
    mkdir -p "${_UHOME}/.config/gtk-3.0" 2>/dev/null || true
    cat << 'EOFGTK' > "${_UHOME}/.config/gtk-3.0/settings.ini"
[Settings]
gtk-theme-name=Arc-Dark
gtk-icon-theme-name=Papirus-Dark
gtk-font-name=Sans 10
gtk-application-prefer-dark-theme=1
EOFGTK
    chown -R "${ENTROPIC_USER:-entropic}:${ENTROPIC_USER:-entropic}" "${_UHOME}/.config" 2>/dev/null || true
    apt-get clean 2>/dev/null || true
}

entropic_distro_prepare() {
    export ENTROPIC_DISTRO_HOOK="parrot_arm64"
    export NO_AT_BRIDGE=1
}
