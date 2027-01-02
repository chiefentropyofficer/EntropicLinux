#!/bin/sh
# Bespoke Hook: pop_cosmic ARM64 (Ubuntu 24.04 base re-styled with Pop-look Yaru/Papirus
# theming on an XFCE session — the COSMIC desktop itself is NOT installed).
# R14 (audit D-4): the old header/log announced "Pop!_OS / COSMIC" while the r12
# registry label correctly retreated to "Pop-Styled Ubuntu XFCE" — keep the hook
# honest about delivering Pop styling, not the COSMIC desktop.

distro_post_deploy_beautify() {
    entropic_datum_deps
    [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] || return 0
    printf '[HOOK:pop_cosmic] Applying Pop-Styled Ubuntu XFCE Fat GUI (class=%s)...\n' "${ENTROPIC_FAT_CLASS:-A}"
    export DEBIAN_FRONTEND=noninteractive
    [ -z "$(ls -A /var/lib/apt/lists 2>/dev/null || true)" ] && apt-get update -y 2>/dev/null || true
    apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
        yaru-theme-gtk yaru-theme-icon papirus-icon-theme plank xfce4-whiskermenu-plugin fonts-firacode 2>/dev/null || true
    _UHOME="/home/${ENTROPIC_USER:-entropic}"
    mkdir -p "${_UHOME}/.config/autostart" 2>/dev/null || true
    _sync_bin=""
    [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
    [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
    if [ -n "$_sync_bin" ]; then
        sh "$_sync_bin" --home "$_UHOME" --tier fat --de "${ENTROPIC_DE:-xfce}" \
            --gtk-theme "Yaru-dark" --icon-theme "Papirus-Dark" --font "Sans 10" --prefer-dark 1 || true
    fi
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
