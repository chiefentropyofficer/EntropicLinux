#!/bin/sh
# Entropic Linux — Per-Distro Workstation Suite Installer
# Installs best-in-class ARM64 desktop work applications tailored per distro
# (zero Snap traps on Ubuntu, PRoot-safe Chromium/Falkon wrappers, toolkit-matched LibreOffice).
set -eu

DISTRO_ID="${ENTROPIC_DISTRO_ID:-unknown}"
DE_FLAVOR="${ENTROPIC_DE:-xfce}"

export DEBIAN_FRONTEND=noninteractive
export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
export LC_ALL=C.UTF-8
export LANG=C.UTF-8

cleanup_apt() {
    apt-get clean 2>/dev/null || true
    rm -rf /var/lib/apt/lists/* 2>/dev/null || true
}
trap cleanup_apt EXIT

log_stage() {
    printf '\n[ENTROPIC:STAGE %s] %s\n' "$1" "$2"
}

apt_try() {
    apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends "$@"
}

write_browser_profile_env() {
    mkdir -p /etc/profile.d
    cat << 'EOF' > /etc/profile.d/entropic-browser.sh
export QTWEBENGINE_DISABLE_SANDBOX=1
export QTWEBENGINE_CHROMIUM_FLAGS="--no-sandbox --disable-dev-shm-usage --disable-gpu-sandbox"
EOF
    chmod 0644 /etc/profile.d/entropic-browser.sh
}

install_chromium_proot_wrapper() {
    mkdir -p /etc/chromium.d /usr/local/bin /usr/local/share/applications
    cat << 'EOF' > /etc/chromium.d/entropic-proot
export CHROMIUM_FLAGS="$CHROMIUM_FLAGS --no-sandbox --disable-dev-shm-usage --disable-gpu-sandbox --ozone-platform=x11 --test-type"
EOF
    chmod 0644 /etc/chromium.d/entropic-proot

    cat << 'EOF' > /usr/local/bin/chromium
#!/bin/sh
exec /usr/bin/chromium --no-sandbox --disable-dev-shm-usage --disable-gpu-sandbox --ozone-platform=x11 --test-type "$@"
EOF
    chmod 0755 /usr/local/bin/chromium

    # Write upgrade-proof .desktop override in /usr/local/share/applications (precedes /usr/share/applications)
    for dfile in /usr/share/applications/chromium.desktop /usr/share/applications/chromium-browser.desktop; do
        if [ -f "$dfile" ]; then
            _base="$(basename "$dfile")"
            sed 's|^Exec=[^ ]*|Exec=/usr/local/bin/chromium|g' "$dfile" > "/usr/local/share/applications/${_base}" || true
            chmod 0644 "/usr/local/share/applications/${_base}" 2>/dev/null || true
        fi
    done
    write_browser_profile_env
}

install_falkon_proot_wrapper() {
    mkdir -p /usr/local/bin /usr/local/share/applications
    cat << 'EOF' > /usr/local/bin/falkon
#!/bin/sh
export QTWEBENGINE_DISABLE_SANDBOX=1
export QTWEBENGINE_CHROMIUM_FLAGS="--no-sandbox --disable-dev-shm-usage --disable-gpu-sandbox"
exec /usr/bin/falkon --no-sandbox "$@"
EOF
    chmod 0755 /usr/local/bin/falkon

    if [ -f /usr/share/applications/org.kde.falkon.desktop ]; then
        sed 's|^Exec=[^ ]*|Exec=/usr/local/bin/falkon|g' /usr/share/applications/org.kde.falkon.desktop \
            > /usr/local/share/applications/org.kde.falkon.desktop || true
        chmod 0644 /usr/local/share/applications/org.kde.falkon.desktop 2>/dev/null || true
    fi
    write_browser_profile_env
}

install_mozilla_firefox_apt_ubuntu() {
    printf '[WORKSUITE] Configuring official Mozilla non-Snap APT repository (Pin-Priority 1000)...\n'
    apt_try wget gpg ca-certificates || true
    mkdir -p /etc/apt/keyrings
    if wget -q https://packages.mozilla.org/apt/repo-signing-key.gpg -O /etc/apt/keyrings/packages.mozilla.org.asc; then
        printf 'deb [signed-by=/etc/apt/keyrings/packages.mozilla.org.asc] https://packages.mozilla.org/apt mozilla main\n' \
            > /etc/apt/sources.list.d/mozilla.list
        cat << 'EOF' > /etc/apt/preferences.d/mozilla
Package: *
Pin: origin packages.mozilla.org
Pin-Priority: 1000
EOF
        apt-get update -y || true
        if apt_try firefox; then
            printf '[WORKSUITE] Installed native non-Snap Firefox (.deb)\n'
            return 0
        fi
    fi
    return 1
}

log_stage "1/5" "Refreshing APT package indexes (${DISTRO_ID})"
apt-get update -y

log_stage "2/5" "Installing best-in-class Terminal & Dev CLI (Tilix, tmux, btop, Neovim, Geany, Git)"
case "$DISTRO_ID" in
    debian_trixie|debian_testing)
        apt_try tilix tmux htop btop ripgrep fd-find git neovim geany mc unzip p7zip-full python3-pip build-essential \
            || apt_try qterminal tmux htop git neovim geany unzip build-essential
        ;;
    *)
        apt_try tilix tmux htop btop ripgrep fd-find git neovim geany mc unzip p7zip-full python3-pip build-essential \
            || apt_try terminator tmux htop git neovim geany unzip build-essential
        ;;
esac
apt-get clean 2>/dev/null || true

log_stage "3/5" "Installing distro-native Web Browser with upgrade-proof PRoot wrappers (${DISTRO_ID})"
case "$DISTRO_ID" in
    devuan_excalibur|debian_trixie|debian_testing|kali_arm64)
        if apt_try chromium; then
            install_chromium_proot_wrapper
            printf '[WORKSUITE] Native ARM64 Chromium installed + /usr/local/bin & /usr/local/share overrides active\n'
        else
            printf '[WORKSUITE:WARN] chromium unavailable; trying firefox-esr + falkon\n'
            apt_try firefox-esr || true
            if apt_try falkon; then install_falkon_proot_wrapper; fi
        fi
        ;;
    ubuntu_lts|ubuntu_rolling)
        # Ubuntu's default chromium-browser is a Snap stub (blocked by nosnap.pref).
        # Install native ARM64 Falkon (QtWebEngine Chromium) + native Mozilla APT Firefox (.deb, pin 1000).
        if apt_try falkon; then
            install_falkon_proot_wrapper
            printf '[WORKSUITE] Native ARM64 Falkon (Chromium engine) installed + QTWEBENGINE sandbox wrapper active\n'
        fi
        install_mozilla_firefox_apt_ubuntu || printf '[WORKSUITE:WARN] Mozilla APT unreachable; Falkon ready\n'
        ;;
    *)
        if apt_try chromium; then
            install_chromium_proot_wrapper
        elif apt_try falkon; then
            install_falkon_proot_wrapper
        fi
        ;;
esac
apt-get clean 2>/dev/null || true

log_stage "4/5" "Installing LibreOffice Suite (Writer, Calc, Impress) matched to ${DE_FLAVOR}"
case "$DE_FLAVOR" in
    lxqt)
        apt_try libreoffice-writer libreoffice-calc libreoffice-impress libreoffice-qt6 \
            || apt_try libreoffice-writer libreoffice-calc libreoffice-impress libreoffice-gtk3
        ;;
    *)
        apt_try libreoffice-writer libreoffice-calc libreoffice-impress libreoffice-gtk3 \
            || apt_try libreoffice-writer libreoffice-calc libreoffice-impress
        ;;
esac
apt-get clean 2>/dev/null || true

log_stage "5/5" "Installing PDF, Graphics, Media & Archive tools (Evince/Qpdfview, GIMP, VLC)"
case "$DE_FLAVOR" in
    lxqt)
        apt_try qpdfview gimp vlc xarchiver || apt_try gimp vlc || true
        ;;
    *)
        apt_try evince gimp vlc file-roller || apt_try evince gimp vlc || true
        ;;
esac
apt-get clean 2>/dev/null || true

# Refresh XDG application menus & icon caches
update-desktop-database /usr/local/share/applications 2>/dev/null || true
update-desktop-database /usr/share/applications 2>/dev/null || true
gtk-update-icon-cache -f /usr/share/icons/hicolor 2>/dev/null || true

printf '\n[ENTROPIC:COMPLETE] Workstation Suite installed cleanly for %s (%s)\n' "$DISTRO_ID" "$DE_FLAVOR"
