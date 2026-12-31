#!/bin/sh
# Bespoke Hook: Linux Mint / LMDE Cinnamon ARM64 (Debian 13 Trixie base + Cinnamon / Mint-Y failover)

distro_post_deploy_beautify() {
    entropic_datum_deps
    [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] || return 0
    printf '[HOOK:mint_cinnamon] Applying Mint / LMDE Fat GUI (class=%s)...\n' "${ENTROPIC_FAT_CLASS:-A}"
    export DEBIAN_FRONTEND=noninteractive
    [ -z "$(ls -A /var/lib/apt/lists 2>/dev/null || true)" ] && apt-get update -y 2>/dev/null || true
    apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
        arc-theme papirus-icon-theme xfce4-whiskermenu-plugin plank fonts-ubuntu 2>/dev/null || true
    if [ "${ENTROPIC_FAT_CLASS:-A}" = "B" ] && [ "${ENTROPIC_GUI_WM_SAFE:-1}" = "0" ]; then
        apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
            cinnamon-core nemo 2>/dev/null || true
    fi
    _UHOME="/home/${ENTROPIC_USER:-entropic}"
    _sync_bin=""
    [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
    [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
    if [ -n "$_sync_bin" ]; then
        sh "$_sync_bin" --home "$_UHOME" --tier fat --de "${ENTROPIC_DE:-xfce}" \
            --gtk-theme "Arc-Dark" --icon-theme "Papirus-Dark" --font "Ubuntu 10" --prefer-dark 1 || true
    fi
    chown -R "${ENTROPIC_USER:-entropic}:${ENTROPIC_USER:-entropic}" "${_UHOME}/.config" 2>/dev/null || true
    apt-get clean 2>/dev/null || true
}

entropic_distro_prepare() {
    export ENTROPIC_DISTRO_HOOK="mint_cinnamon"
    export NO_AT_BRIDGE=1
    if [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] && [ "${ENTROPIC_GUI_WM_SAFE:-1}" = "0" ] && command -v cinnamon-session-cinnamon2d >/dev/null 2>&1; then
        export ENTROPIC_PREFERRED_WM="cinnamon2d"
    fi
}

entropic_datum_deps() {
    export DEBIAN_FRONTEND=noninteractive
    [ -z "$(ls -A /var/lib/apt/lists 2>/dev/null || true)" ] && apt-get update -y 2>/dev/null || true
    apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
        alsa-utils dbus libwayland-client0 xwayland 2>/dev/null || true
}
