#!/bin/sh
# Bespoke Hook: Gentoo Linux ARM64 OpenRC (strictly pinned to official ARM64 binhost --getbinpkgonly)

distro_post_deploy_beautify() {
    entropic_datum_deps
    mkdir -p /etc/portage/binrepos.conf /etc/portage/make.conf.d 2>/dev/null || true
    cat << 'EOFBIN' > /etc/portage/binrepos.conf/gentoobinhost.conf
[gentoobinhost]
priority = 1
sync-uri = https://distfiles.gentoo.org/releases/arm64/binpackages/23.0/arm64/
EOFBIN
    if [ -f /etc/portage/make.conf ] && ! grep -q "getbinpkgonly" /etc/portage/make.conf 2>/dev/null; then
        printf '\nFEATURES="${FEATURES} getbinpkg binpkg-request-signature -sandbox -usersandbox -pid-sandbox -network-sandbox"\nEMERGE_DEFAULT_OPTS="--getbinpkgonly --quiet-build=y"\n' >> /etc/portage/make.conf
    fi
    [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] || return 0
    printf '[HOOK:gentoo_openrc] Applying Gentoo Binhost Fat GUI...\n'
    if command -v emerge >/dev/null 2>&1; then
        emerge --getbinpkgonly --noreplace x11-themes/arc-theme x11-themes/papirus-icon-theme 2>/dev/null || true
    fi
    rm -rf /var/cache/binpkgs/* 2>/dev/null || true
}

entropic_distro_prepare() {
    export ENTROPIC_DISTRO_HOOK="gentoo_openrc"
    export NO_AT_BRIDGE=1
}

entropic_datum_deps() {
    if command -v emerge >/dev/null 2>&1; then
        # C2: has_version presence gate — the binhost Packages index fetch ran on EVERY
        # session start even when all four atoms were already installed.
        _missing=0
        for _atom in media-sound/alsa-utils sys-apps/dbus dev-libs/wayland x11-base/xwayland; do
            portageq has_version / "$_atom" >/dev/null 2>&1 || { _missing=1; break; }
        done
        [ "$_missing" = "0" ] && return 0
        emerge --getbinpkgonly --noreplace media-sound/alsa-utils sys-apps/dbus dev-libs/wayland x11-base/xwayland 2>/dev/null || true
    fi
}
