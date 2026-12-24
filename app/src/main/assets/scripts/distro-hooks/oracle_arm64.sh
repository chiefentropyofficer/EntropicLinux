#!/bin/sh
# Bespoke Hook: Oracle Linux 9 ARM64 (dnf + EPEL + systemd shadow)

distro_post_deploy_beautify() {
    [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] || return 0
    printf '[HOOK:oracle_arm64] Applying Oracle Redwood Dark Fat GUI...\n'
    dnf install -y --setopt=install_weak_deps=False adwaita-gtk2-theme adwaita-icon-theme xfce4-whiskermenu-plugin 2>/dev/null || true
    _UHOME="/home/${ENTROPIC_USER:-entropic}"
    mkdir -p "${_UHOME}/.config/gtk-3.0" 2>/dev/null || true
    cat << 'EOFGTK' > "${_UHOME}/.config/gtk-3.0/settings.ini"
[Settings]
gtk-theme-name=Adwaita-dark
gtk-icon-theme-name=Adwaita
gtk-application-prefer-dark-theme=1
EOFGTK
    chown -R "${ENTROPIC_USER:-entropic}:${ENTROPIC_USER:-entropic}" "${_UHOME}/.config" 2>/dev/null || true
    dnf clean all 2>/dev/null || true
}

entropic_distro_prepare() {
    export ENTROPIC_DISTRO_HOOK="oracle_arm64"
    export NO_AT_BRIDGE=1
}
