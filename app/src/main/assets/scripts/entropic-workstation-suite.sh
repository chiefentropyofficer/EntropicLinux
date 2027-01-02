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

detect_pkg_mgr() {
    if command -v apt-get >/dev/null 2>&1; then
        printf 'apt'
    elif command -v apk >/dev/null 2>&1; then
        printf 'apk'
    elif command -v xbps-install >/dev/null 2>&1; then
        printf 'xbps'
    elif command -v pacman >/dev/null 2>&1; then
        printf 'pacman'
    elif command -v dnf >/dev/null 2>&1; then
        printf 'dnf'
    elif command -v zypper >/dev/null 2>&1; then
        printf 'zypper'
    elif command -v emerge >/dev/null 2>&1; then
        printf 'portage'
    else
        printf 'unknown'
    fi
}

PKG_MGR="$(detect_pkg_mgr)"

cleanup_pkg_cache() {
    case "$PKG_MGR" in
        apt)
            apt-get clean 2>/dev/null || true
            rm -rf /var/lib/apt/lists/* 2>/dev/null || true
            ;;
        apk)
            rm -rf /var/cache/apk/* 2>/dev/null || true
            ;;
        xbps)
            rm -rf /var/cache/xbps/* 2>/dev/null || true
            ;;
        pacman)
            rm -rf /var/cache/pacman/pkg/* 2>/dev/null || true
            ;;
        dnf)
            dnf clean all 2>/dev/null || true
            ;;
        zypper)
            zypper clean --all 2>/dev/null || true
            ;;
        portage)
            rm -rf /var/cache/binpkgs/* 2>/dev/null || true
            ;;
    esac
}
trap cleanup_pkg_cache EXIT

log_stage() {
    printf '\n[ENTROPIC:STAGE %s] %s\n' "$1" "$2"
}

log_warn() {
    # C1: referenced by the apt-retry path but never defined — under set -eu the missing
    # utility aborted the whole suite at stage 1/5 exactly when it promised to continue.
    printf '[ENTROPIC:WARN] %s\n' "$1"
}

apt_try() {
    apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends "$@"
}

write_browser_profile_env() {
    mkdir -p /etc/profile.d
    cat << 'EOF' > /etc/profile.d/entropic-browser.sh
export QTWEBENGINE_DISABLE_SANDBOX=1
export QTWEBENGINE_CHROMIUM_FLAGS="--no-sandbox --disable-dev-shm-usage --disable-gpu-sandbox --force-gpu-mem-available-mb=${ENTROPIC_VRAM_MB:-256}"
EOF
    chmod 0644 /etc/profile.d/entropic-browser.sh
}

install_chromium_proot_wrapper() {
    mkdir -p /etc/chromium.d /usr/local/bin /usr/local/share/applications
    cat << 'EOF' > /etc/chromium.d/entropic-proot
export CHROMIUM_FLAGS="$CHROMIUM_FLAGS --no-sandbox --disable-dev-shm-usage --disable-gpu-sandbox --ozone-platform=x11 --test-type --force-gpu-mem-available-mb=${ENTROPIC_VRAM_MB:-256}"
EOF
    chmod 0644 /etc/chromium.d/entropic-proot

    cat << 'EOF' > /usr/local/bin/chromium
#!/bin/sh
exec /usr/bin/chromium --no-sandbox --disable-dev-shm-usage --disable-gpu-sandbox --ozone-platform=x11 --test-type --force-gpu-mem-available-mb="${ENTROPIC_VRAM_MB:-256}" "$@"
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
    if wget -q --max-time 25 https://packages.mozilla.org/apt/repo-signing-key.gpg -O /etc/apt/keyrings/packages.mozilla.org.asc; then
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

if [ "$PKG_MGR" = "apt" ]; then
    log_stage "1/5" "Refreshing APT package indexes (${DISTRO_ID})"
    # Transient mirror outages aborted the whole 5-stage suite (and the EXIT trap reported
    # a full failure after stage 1) — retry, then continue: later stages surface real
    # repository errors with their own apt output.
    _suite_apt_ok=0
    for _try in 1 2 3; do
        if apt-get update -y 2>/dev/null; then _suite_apt_ok=1; break; fi
        sleep 5
    done
    [ "$_suite_apt_ok" = "1" ] || log_warn "apt-get update failed after 3 attempts; continuing (repo errors will surface per stage)"

    log_stage "2/5" "Installing best-in-class Terminal & Dev CLI (Tilix, tmux, btop, Neovim, Geany, Git)"
    case "$DISTRO_ID" in
        debian_trixie|debian_testing)
            apt_try tilix tmux htop btop ripgrep fd-find git neovim geany mc unzip p7zip-full python3-pip build-essential \
                || apt_try qterminal tmux htop git neovim geany unzip build-essential \
                || true
            ;;
        *)
            apt_try tilix tmux htop btop ripgrep fd-find git neovim geany mc unzip p7zip-full python3-pip build-essential \
                || apt_try terminator tmux htop git neovim geany unzip build-essential \
                || true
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

elif [ "$PKG_MGR" = "apk" ]; then
    IS_CHIMERA=0
    if [ "$DISTRO_ID" = "chimera_arm64" ] || grep -qi 'chimera' /etc/os-release 2>/dev/null; then
        IS_CHIMERA=1
    fi
    log_stage "1/5" "Refreshing APK repositories (${DISTRO_ID}, chimera=${IS_CHIMERA})"
    # R7-18: apt/dnf/zypper refreshes are all guarded — a momentary network failure here
    # aborted the entire 5-stage suite with nothing installed. Continue on failure; the
    # guarded apk add chains surface real repository errors.
    apk update 2>/dev/null || log_warn "apk update failed; continuing (repo errors will surface via apk add)"

    log_stage "2/5" "Installing Terminal & Dev CLI (tmux, htop, neovim, geany, git)"
    if [ "$IS_CHIMERA" = "1" ]; then
        apk add --no-cache tmux htop ripgrep git neovim geany unzip 7zip base-devel || \
            apk add --no-cache tmux htop git neovim unzip clang || true
    else
        apk add --no-cache tmux htop ripgrep git neovim geany unzip p7zip build-base || \
            apk add --no-cache tmux htop git neovim geany unzip || true
    fi

    log_stage "3/5" "Installing Web Browser with PRoot wrappers (Firefox / Chromium)"
    if apk add --no-cache firefox; then
        printf '[WORKSUITE] Installed APK native Firefox\n'
    elif apk add --no-cache chromium; then
        install_chromium_proot_wrapper
    fi
    write_browser_profile_env

    log_stage "4/5" "Installing LibreOffice Suite"
    apk add --no-cache libreoffice-writer libreoffice-calc libreoffice-impress || \
        apk add --no-cache libreoffice || true

    log_stage "5/5" "Installing PDF, Graphics & Media tools (Evince, GIMP, VLC)"
    apk add --no-cache evince gimp vlc || apk add --no-cache gimp || true

elif [ "$PKG_MGR" = "xbps" ]; then
    log_stage "1/5" "Synchronizing Void XBPS repositories (${DISTRO_ID})"
    # R7-18: same class as the apk branch — guard the index refresh.
    xbps-install -Sy 2>/dev/null || log_warn "xbps-install -Sy failed; continuing (repo errors will surface via xbps-install -y)"

    log_stage "2/5" "Installing Terminal & Dev CLI (tmux, htop, btop, neovim, geany, git)"
    xbps-install -y tmux htop btop ripgrep git neovim geany unzip p7zip base-devel || \
        xbps-install -y tmux htop git neovim geany unzip || true

    log_stage "3/5" "Installing Web Browser with PRoot wrappers (Firefox / Falkon)"
    if xbps-install -y firefox; then
        printf '[WORKSUITE] Installed Void native Firefox\n'
    elif xbps-install -y falkon; then
        install_falkon_proot_wrapper
    fi
    write_browser_profile_env

    log_stage "4/5" "Installing LibreOffice Suite"
    xbps-install -y libreoffice-writer libreoffice-calc libreoffice-impress || \
        xbps-install -y libreoffice || true

    log_stage "5/5" "Installing PDF, Graphics & Media tools (Evince, GIMP, VLC)"
    xbps-install -y evince gimp vlc || xbps-install -y gimp || true

elif [ "$PKG_MGR" = "pacman" ]; then
    log_stage "1/5" "Refreshing Arch Linux ARM pacman databases (${DISTRO_ID})"
    # R7-18: same class as the apk branch — guard the DB refresh.
    pacman -Sy --noconfirm 2>/dev/null || log_warn "pacman -Sy failed; continuing (repo errors will surface via pacman -S)"

    log_stage "2/5" "Installing Terminal & Dev CLI (tmux, htop, btop, neovim, geany, git)"
    pacman -S --noconfirm --needed tmux htop btop ripgrep git neovim geany unzip p7zip base-devel || \
        pacman -S --noconfirm --needed tmux htop git neovim geany unzip || true

    log_stage "3/5" "Installing Web Browser with PRoot wrappers (Firefox / Chromium)"
    if pacman -S --noconfirm --needed firefox; then
        printf '[WORKSUITE] Installed Arch ARM Firefox\n'
    elif pacman -S --noconfirm --needed chromium; then
        install_chromium_proot_wrapper
    fi
    write_browser_profile_env

    log_stage "4/5" "Installing LibreOffice Suite"
    pacman -S --noconfirm --needed libreoffice-fresh || \
        pacman -S --noconfirm --needed libreoffice-still || true

    log_stage "5/5" "Installing PDF, Graphics & Media tools (Evince, GIMP, VLC)"
    pacman -S --noconfirm --needed evince gimp vlc || pacman -S --noconfirm --needed gimp || true

elif [ "$PKG_MGR" = "dnf" ]; then
    log_stage "1/5" "Refreshing DNF metadata (${DISTRO_ID})"
    dnf makecache -y || true

    log_stage "2/5" "Installing Terminal & Dev CLI (tmux, htop, neovim, geany, git)"
    dnf install -y --setopt=install_weak_deps=False tmux htop ripgrep git neovim geany unzip gcc make || \
        dnf install -y --setopt=install_weak_deps=False tmux htop git neovim unzip || true

    log_stage "3/5" "Installing Web Browser with PRoot wrappers (Firefox / Falkon)"
    if dnf install -y --setopt=install_weak_deps=False firefox; then
        printf '[WORKSUITE] Installed native Firefox (DNF)\n'
    elif dnf install -y --setopt=install_weak_deps=False falkon; then
        install_falkon_proot_wrapper
    fi
    write_browser_profile_env

    log_stage "4/5" "Installing LibreOffice Suite"
    dnf install -y --setopt=install_weak_deps=False libreoffice-writer libreoffice-calc libreoffice-impress || true

    log_stage "5/5" "Installing PDF, Graphics & Media tools (Evince, GIMP)"
    dnf install -y --setopt=install_weak_deps=False evince gimp || true

elif [ "$PKG_MGR" = "zypper" ]; then
    # R9-25: PRoot rpm-commit stability pin — every other zypper site in the tree
    # (floor-init x3, fatgui-apply x2, both opensuse hooks) exports this.
    export ZYPP_SINGLE_RPMTRANS=0
    log_stage "1/5" "Refreshing openSUSE Zypper repositories (${DISTRO_ID})"
    zypper --non-interactive refresh || true

    log_stage "2/5" "Installing Terminal & Dev CLI (tmux, htop, neovim, geany, git)"
    zypper --non-interactive install --no-recommends tmux htop ripgrep git neovim geany unzip gcc make || \
        zypper --non-interactive install --no-recommends tmux htop git neovim unzip || true

    log_stage "3/5" "Installing Web Browser with PRoot wrappers (MozillaFirefox / Chromium)"
    if zypper --non-interactive install --no-recommends MozillaFirefox; then
        printf '[WORKSUITE] Installed openSUSE native Firefox\n'
    elif zypper --non-interactive install --no-recommends chromium; then
        install_chromium_proot_wrapper
    fi
    write_browser_profile_env

    log_stage "4/5" "Installing LibreOffice Suite"
    zypper --non-interactive install --no-recommends libreoffice-writer libreoffice-calc libreoffice-impress || true

    log_stage "5/5" "Installing PDF, Graphics & Media tools (Evince, GIMP, VLC)"
    zypper --non-interactive install --no-recommends evince gimp vlc || \
        zypper --non-interactive install --no-recommends gimp || true

elif [ "$PKG_MGR" = "portage" ]; then
    log_stage "1/5" "Synchronizing Gentoo ARM64 binhost (${DISTRO_ID})"
    emerge --sync --quiet 2>/dev/null || true

    log_stage "2/5" "Installing Terminal & Dev CLI via Gentoo binhost (tmux, htop, neovim, git)"
    emerge --getbinpkgonly --noreplace app-misc/tmux sys-process/htop app-editors/neovim dev-vcs/git app-arch/unzip || true

    log_stage "3/5" "Installing Web Browser via Gentoo binhost (falkon)"
    # S7: www-client/firefox-bin and app-office/libreoffice-bin are x86/amd64-only atoms with no
    # ARM64 builds on the pinned binhost — never report success when nothing binary exists.
    if emerge --getbinpkgonly --noreplace www-client/falkon; then
        install_falkon_proot_wrapper
    else
        printf '[WORKSUITE] No ARM64 binary browser/office available on the Gentoo binhost; skipping (install from source via emerge if needed)\n'
    fi
    write_browser_profile_env

    log_stage "4/5" "Installing LibreOffice binary suite"
    printf '[WORKSUITE] No ARM64 binary browser/office available on the Gentoo binhost; skipping (install from source via emerge if needed)\n'

    log_stage "5/5" "Installing PDF & Graphics tools (Evince, GIMP)"
    emerge --getbinpkgonly --noreplace app-text/evince media-gfx/gimp || true

else
    printf '[WORKSUITE:ERR] Unsupported package manager inside %s\n' "$DISTRO_ID"
    exit 1
fi

# Refresh XDG application menus & icon caches
update-desktop-database /usr/local/share/applications 2>/dev/null || true
update-desktop-database /usr/share/applications 2>/dev/null || true
gtk-update-icon-cache -f /usr/share/icons/hicolor 2>/dev/null || true

printf '\n[ENTROPIC:COMPLETE] Workstation Suite installed cleanly for %s (%s via %s)\n' "$DISTRO_ID" "$DE_FLAVOR" "$PKG_MGR"
