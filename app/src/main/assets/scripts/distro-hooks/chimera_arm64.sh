#!/bin/sh
# Bespoke Hook: Chimera Linux ARM64 (dinit + apk + musl + FreeBSD/LLVM userland)

distro_post_deploy_beautify() {
    [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] || return 0
    printf '[HOOK:chimera_arm64] Applying Chimera Modern Fat GUI...\n'
    if command -v apk >/dev/null 2>&1; then
        apk add --no-cache adwaita-icon-theme papirus-icon-theme font-inter 2>/dev/null || \
            apk add --no-cache adwaita-icon-theme 2>/dev/null || true
    fi
    _UHOME="/home/${ENTROPIC_USER:-entropic}"
    mkdir -p "${_UHOME}/.config/gtk-3.0" 2>/dev/null || true
    cat << 'EOFGTK' > "${_UHOME}/.config/gtk-3.0/settings.ini"
[Settings]
gtk-theme-name=Adwaita-dark
gtk-icon-theme-name=Adwaita
gtk-application-prefer-dark-theme=1
EOFGTK
    chown -R "${ENTROPIC_USER:-entropic}:${ENTROPIC_USER:-entropic}" "${_UHOME}/.config" 2>/dev/null || true
}

entropic_distro_prepare() {
    export ENTROPIC_DISTRO_HOOK="chimera_arm64"
    # musl libc: guarantee glibc GPU vault isolation
    case ":${LD_LIBRARY_PATH:-}:" in *:/opt/entropic/gpu*) unset LD_LIBRARY_PATH ;; esac
    case "${VK_ICD_FILENAMES:-}" in /opt/entropic/gpu*) unset VK_ICD_FILENAMES VK_DRIVER_FILES ;; esac
    export NO_AT_BRIDGE=1
}
