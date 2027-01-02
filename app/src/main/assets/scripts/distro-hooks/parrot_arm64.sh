#!/bin/sh
# Bespoke Hook: Parrot OS ARM64 (Debian 13 base converted to Parrot 7 'Echo' when
# deb.parrot.sh is reachable; Parrot Dark/Cyan MATE styling as the offline fallback)

distro_post_deploy_beautify() {
    entropic_datum_deps
    [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] || return 0
    printf '[HOOK:parrot_arm64] Applying Parrot MATE Fat GUI...\n'
    export DEBIAN_FRONTEND=noninteractive
    [ -z "$(ls -A /var/lib/apt/lists 2>/dev/null || true)" ] && apt-get update -y 2>/dev/null || true
    apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
        curl ca-certificates arc-theme papirus-icon-theme plank mate-themes fonts-jetbrains-mono 2>/dev/null || true

    _UHOME="/home/${ENTROPIC_USER:-entropic}"
    _gtk_theme="Arc-Dark"
    _icon_theme="Papirus-Dark"
    _parrot_converted=0

    # The deployed base is debian:trixie — convert it into actual Parrot OS by adding the
    # Parrot repository + signing key (arm64; suite 'parrot' = Parrot 7 Echo) and pulling the
    # Parrot MATE desktop and identity. Previously this hook only re-themed Debian while the
    # catalog card advertised Parrot OS and its security-toolkit capabilities.
    mkdir -p /etc/apt/keyrings /etc/apt/sources.list.d /etc/apt/preferences.d 2>/dev/null || true
    if curl -fsSL --max-time 25 "https://keyserver.ubuntu.com/pks/lookup?op=get&search=0xB711822346552E4D92DA02DF7A8286AF0E81EE4A" \
        -o /etc/apt/keyrings/parrot.asc 2>/dev/null && [ -s /etc/apt/keyrings/parrot.asc ]; then
        cat << 'EOFP' > /etc/apt/sources.list.d/parrot.list
deb [arch=arm64 signed-by=/etc/apt/keyrings/parrot.asc] https://deb.parrot.sh/parrot parrot main contrib non-free non-free-firmware
EOFP
        cat << 'EOFPP' > /etc/apt/preferences.d/parrot
Package: *
Pin: release o=Parrot
Pin-Priority: 900
EOFPP
        # Pin 900 (NOT >1000): Parrot wins over the Debian base's default-500, but
        # downgrade authorization (>1000) would let the Parrot repo replace core trixie
        # packages with OLDER versions mid-conversion.
        if apt-get update -y 2>/dev/null; then
            # Package names verified against the live arm64 index (dists/parrot/main/binary-arm64):
            # parrot-desktop-mate (metapackage: mate-core + parrot-interface-common + ara-icon-theme),
            # parrot-themes (Parrot MATE/GTK theme), parrot-wallpapers. The previously used
            # 'parrot-mate-meta'/'parrot-icons-theme' do not exist in any suite section.
            if apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
                parrot-archive-keyring parrot-desktop-mate parrot-themes parrot-wallpapers 2>/dev/null; then
                _parrot_converted=1
                # Theme dirs actually installed by the Parrot stack (verified against the
                # live arm64 index: echo-themes ships Echo/Echo-hdpi/Echo-xhdpi; parrot-themes
                # ships ARK-Dark/ARK-Light/... — no 'Parrot'/'parrot' theme dir exists).
                for _t in Echo Echo-hdpi ARK-Dark; do
                    [ -d "/usr/share/themes/$_t" ] && _gtk_theme="$_t" && break
                done
                for _i in Ara ara; do
                    [ -d "/usr/share/icons/$_i" ] && _icon_theme="$_i" && break
                done
                printf '[HOOK:parrot_arm64] Converted Debian base to Parrot 7 (Echo) — parrot-desktop-mate installed (theme=%s, icons=%s).\n' "$_gtk_theme" "$_icon_theme"
            else
                printf '[HOOK:parrot_arm64:ERR] Parrot repo added but parrot-desktop-mate install failed; keeping Debian MATE with Parrot theme.\n'
            fi
        else
            printf '[HOOK:parrot_arm64:ERR] Parrot repo added but apt update failed (offline?); keeping Debian MATE with Parrot theme.\n'
        fi
    else
        printf '[HOOK:parrot_arm64:WARN] Parrot signing key unreachable — deploying Debian base with Parrot Dark/Cyan styling only (no Parrot repos, tools, or identity). Retry the fat tier when online.\n'
    fi

    _sync_bin=""
    [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
    [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
    if [ -n "$_sync_bin" ]; then
        sh "$_sync_bin" --home "$_UHOME" --tier fat --de "${ENTROPIC_DE:-mate}" \
            --gtk-theme "$_gtk_theme" --icon-theme "$_icon_theme" --font "Sans 10" --prefer-dark 1 || true
    fi
    chown -R "${ENTROPIC_USER:-entropic}:${ENTROPIC_USER:-entropic}" "${_UHOME}/.config" 2>/dev/null || true
    apt-get clean 2>/dev/null || true
}

entropic_distro_prepare() {
    export ENTROPIC_DISTRO_HOOK="parrot_arm64"
    export NO_AT_BRIDGE=1
    # R14 (audit F-15): export the hook's identity picks so the session-start
    # universal theme detector (entropic-session-entry.sh) honors them instead of
    # re-detecting Arc-Dark/Papirus every boot — this hook installs arc-theme as
    # its offline fallback, which the detector's -d probes always preferred over
    # the Echo/Ara conversion performed at deploy time. Only exported when the
    # converted dirs actually exist, so an offline fallback deploy keeps the
    # universal detector behavior.
    if [ -d /usr/share/themes/Echo ]; then
        export ENTROPIC_DISTRO_THEME="Echo"
    elif [ -d /usr/share/themes/ARK-Dark ]; then
        export ENTROPIC_DISTRO_THEME="ARK-Dark"
    fi
    if [ -d /usr/share/icons/Ara ]; then
        export ENTROPIC_DISTRO_ICONS="Ara"
    elif [ -d /usr/share/icons/ara ]; then
        export ENTROPIC_DISTRO_ICONS="ara"
    fi
    if [ -d /usr/share/backgrounds/parrot ]; then
        _pw="$(find /usr/share/backgrounds/parrot \( -type f -o -type l \) \( -iname '*.png' -o -iname '*.jpg' \) 2>/dev/null | head -n 1 || true)"
        [ -n "$_pw" ] && [ -s "$_pw" ] && export ENTROPIC_DISTRO_WALLPAPER="$_pw"
        unset _pw
    fi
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
