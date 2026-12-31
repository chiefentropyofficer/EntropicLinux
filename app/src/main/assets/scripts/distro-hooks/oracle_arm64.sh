#!/bin/sh
# Bespoke Hook: Oracle Linux 9 ARM64 (dnf + EPEL + systemd shadow)

distro_post_deploy_beautify() {
    entropic_datum_deps
    [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] || return 0
    printf '[HOOK:oracle_arm64] Applying Oracle Redwood Dark Fat GUI...\n'
    dnf install -y --setopt=install_weak_deps=False adwaita-gtk2-theme adwaita-icon-theme xfce4-whiskermenu-plugin 2>/dev/null || true
    _UHOME="/home/${ENTROPIC_USER:-entropic}"
    _sync_bin=""
    [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
    [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
    if [ -n "$_sync_bin" ]; then
        sh "$_sync_bin" --home "$_UHOME" --tier fat --de "${ENTROPIC_DE:-xfce}" \
            --gtk-theme "Adwaita-dark" --icon-theme "Adwaita" --prefer-dark 1 || true
    fi
    chown -R "${ENTROPIC_USER:-entropic}:${ENTROPIC_USER:-entropic}" "${_UHOME}/.config" 2>/dev/null || true
    dnf clean all 2>/dev/null || true
}

entropic_distro_prepare() {
    export ENTROPIC_DISTRO_HOOK="oracle_arm64"
    export NO_AT_BRIDGE=1
}

entropic_datum_deps() {
    dnf install -y --setopt=install_weak_deps=False alsa-utils dbus-daemon libwayland-client xorg-x11-server-Xwayland 2>/dev/null || true
}
