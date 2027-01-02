#!/bin/sh
# Bespoke Hook: elementary OS 8.1 Pantheon (Ubuntu 24.04 ARM64 base + HTTPS PPA + Wingpanel/Plank)
# Zero add-apt-repository / gpg dirmngr hangs; automatic Fat Class B (gala) -> Class A (xfwm4) WM failover.

distro_post_deploy_beautify() {
    entropic_datum_deps
    [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] || return 0
    printf '[HOOK:elementary_pantheon] Applying Pantheon 8.1 Fat GUI (class=%s)...\n' "${ENTROPIC_FAT_CLASS:-A}"
    export DEBIAN_FRONTEND=noninteractive
    [ -z "$(ls -A /var/lib/apt/lists 2>/dev/null || true)" ] && apt-get update -y 2>/dev/null || true
    mkdir -p /etc/apt/keyrings /etc/apt/sources.list.d /etc/apt/preferences.d 2>/dev/null || true

    # Fetch Elementary Launchpad PPA signing key over HTTPS (no dirmngr needed in PRoot).
    # The long-id 0x4E1F8A594F647B6A does not exist on the keyserver (verified: HTTP 404),
    # which silently skipped this whole block and delivered plain XFCE instead of Pantheon.
    # The elementary-os team's actual PPA signing fingerprint is 364837CF91E070910231C2FE8219B3A0AEF3D498.
    apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
        curl ca-certificates fonts-inter plank elementary-icon-theme xfce4-whiskermenu-plugin 2>/dev/null || true

    # R7-36: --max-time 25 mirrors parrot_arm64's flag set — a black-holed keyserver on
    # mobile data used to stall the fat beautify up to kernel TCP timeout (~15-30 min)
    # inside the 45-min watchdog.
    if curl -fsSL --max-time 25 "https://keyserver.ubuntu.com/pks/lookup?op=get&search=0x364837CF91E070910231C2FE8219B3A0AEF3D498" \
        -o /etc/apt/keyrings/elementary.asc 2>/dev/null && [ -s /etc/apt/keyrings/elementary.asc ]; then
        cat << 'EOFR' > /etc/apt/sources.list.d/elementary.list
deb [arch=arm64 signed-by=/etc/apt/keyrings/elementary.asc] https://ppa.launchpadcontent.net/elementary-os/stable/ubuntu noble main
deb [arch=arm64 signed-by=/etc/apt/keyrings/elementary.asc] https://ppa.launchpadcontent.net/elementary-os/os-patches/ubuntu noble main
EOFR
        cat << 'EOFP' > /etc/apt/preferences.d/elementary
Package: wingpanel* elementary-* io.elementary.* pantheon-* gala* switchboard*
Pin: release o=LP-PPA-elementary-os-stable
Pin-Priority: 900
EOFP
        apt-get update -y 2>/dev/null || true
        apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
            elementary-stylesheet elementary-icon-theme elementary-wallpapers wingpanel plank \
            io.elementary.terminal io.elementary.files 2>/dev/null || true
        if [ "${ENTROPIC_FAT_CLASS:-A}" = "B" ] && [ "${ENTROPIC_GUI_WM_SAFE:-1}" = "0" ]; then
            apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends gala 2>/dev/null || true
        fi
    else
        # Never degrade silently: a failed key fetch previously skipped the whole Pantheon
        # block with zero log output and the user got plain XFCE labeled "Pantheon 8.1".
        printf '[HOOK:elementary_pantheon:ERR] PPA signing key fetch failed — Pantheon packages were NOT installed; XFCE fallback is in effect. Re-run the fat tier when online.\n'
    fi

    # Pre-seed Pantheon-styled top bar + bottom Plank dock + Inter typography (works on Class A & B)
    _UHOME="/home/${ENTROPIC_USER:-entropic}"
    mkdir -p "${_UHOME}/.config/autostart" 2>/dev/null || true
    _sync_bin=""
    [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
    [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
    if [ -n "$_sync_bin" ]; then
        sh "$_sync_bin" --home "$_UHOME" --tier fat --de "${ENTROPIC_DE:-xfce}" \
            --gtk-theme "io.elementary.stylesheet.blueberry" --icon-theme "elementary" \
            --font "Inter 10" --prefer-dark 1 || true
    fi
    cat << 'EOFDOCK' > "${_UHOME}/.config/autostart/entropic-plank.desktop"
[Desktop Entry]
Type=Application
Name=Pantheon Dock
Exec=sh -c 'sleep 1; command -v plank >/dev/null 2>&1 && exec plank'
X-GNOME-Autostart-enabled=true
EOFDOCK
    chown -R "${ENTROPIC_USER:-entropic}:${ENTROPIC_USER:-entropic}" "${_UHOME}/.config" 2>/dev/null || true
    apt-get clean 2>/dev/null || true
}

entropic_distro_prepare() {
    export ENTROPIC_DISTRO_HOOK="elementary_pantheon"
    export CLUTTER_PAINT="disable-clipped-redraws"
    export NO_AT_BRIDGE=1
    if [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] && command -v plank >/dev/null 2>&1; then
        export ENTROPIC_FAT_DOCK="plank"
    fi
    # R14 (audit M-25/GS-2): wire the WM-override knob — the hook installs gala for
    # Class B wm-unsafe deployments, but ENTROPIC_PREFERRED_WM was never set by
    # anything, so the session always launched XFCE and gala sat as ~100 MB of dead
    # weight. Export it only when the binary actually exists; session-entry's
    # command -v check plus the universal shell guard keep the advertised
    # Class A (xfwm4) failover intact if gala is absent or dies.
    if [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ] && [ "${ENTROPIC_FAT_CLASS:-A}" = "B" ] \
        && [ "${ENTROPIC_GUI_WM_SAFE:-1}" = "0" ] && command -v gala >/dev/null 2>&1; then
        export ENTROPIC_PREFERRED_WM="gala"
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
