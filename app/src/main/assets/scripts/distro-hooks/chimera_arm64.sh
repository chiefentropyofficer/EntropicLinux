#!/bin/sh
# Bespoke Hook: Chimera Linux ARM64 (dinit + apk + musl + FreeBSD/LLVM userland)

distro_post_deploy_beautify() {
    entropic_datum_deps
    [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] || return 0
    printf '[HOOK:chimera_arm64] Applying Chimera Modern Fat GUI...\n'
    if command -v apk >/dev/null 2>&1; then
        apk add --no-cache adwaita-icon-theme papirus-icon-theme font-inter 2>/dev/null || \
            apk add --no-cache adwaita-icon-theme 2>/dev/null || true
    fi
    _UHOME="/home/${ENTROPIC_USER:-entropic}"
    _sync_bin=""
    [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
    [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
    if [ -n "$_sync_bin" ]; then
        sh "$_sync_bin" --home "$_UHOME" --tier fat --de "${ENTROPIC_DE:-xfce}" \
            --gtk-theme "Adwaita-dark" --icon-theme "Adwaita" --prefer-dark 1 || true
    fi
    chown -R "${ENTROPIC_USER:-entropic}:${ENTROPIC_USER:-entropic}" "${_UHOME}/.config" 2>/dev/null || true
}

entropic_distro_prepare() {
    export ENTROPIC_DISTRO_HOOK="chimera_arm64"
    # musl libc: guarantee glibc GPU vault isolation
    case ":${LD_LIBRARY_PATH:-}:" in *:/opt/entropic/gpu*) unset LD_LIBRARY_PATH ;; esac
    case "${VK_ICD_FILENAMES:-}" in /opt/entropic/gpu*) unset VK_ICD_FILENAMES VK_DRIVER_FILES ;; esac
    export NO_AT_BRIDGE=1
}

entropic_datum_deps() {
    # C2: presence gate — 'apk add --no-cache' downloads the index unconditionally, which
    # ran a network round-trip on EVERY session start even with all deps installed.
    _missing=0
    for _pkg in alsa-utils dbus wayland xwayland; do
        apk info -e "$_pkg" >/dev/null 2>&1 || { _missing=1; break; }
    done
    [ "$_missing" = "0" ] && return 0
    apk add --no-cache alsa-utils dbus wayland xwayland 2>/dev/null || true
}
