#!/bin/sh
set -eu

DISTRO_ID="${ENTROPIC_DISTRO_ID:-unknown}"
DE_FLAVOR="${ENTROPIC_DE:-xfce}"
USERNAME="${ENTROPIC_USER:-entropic}"

log_stage() {
    printf '\n[ENTROPIC:STAGE %s] %s\n' "$1" "$2"
}

log_info() {
    printf '[ENTROPIC:INFO] %s\n' "$1"
}

log_warn() {
    printf '[ENTROPIC:WARN] %s\n' "$1"
}

export DEBIAN_FRONTEND=noninteractive
export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
export LC_ALL=C.UTF-8
export LANG=C.UTF-8

detect_pkg_mgr() {
    if command -v apt-get >/dev/null 2>&1; then printf 'apt'; return; fi
    if command -v apk >/dev/null 2>&1; then printf 'apk'; return; fi
    if command -v xbps-install >/dev/null 2>&1; then printf 'xbps'; return; fi
    if command -v pacman >/dev/null 2>&1; then printf 'pacman'; return; fi
    if command -v dnf >/dev/null 2>&1; then printf 'dnf'; return; fi
    if command -v zypper >/dev/null 2>&1; then printf 'zypper'; return; fi
    if command -v emerge >/dev/null 2>&1; then printf 'portage'; return; fi
    if command -v nix-env >/dev/null 2>&1; then printf 'nix'; return; fi
    printf 'unknown'
}

PKG_MGR="$(detect_pkg_mgr)"
INIT_SYS="${ENTROPIC_INIT_SYSTEM:-systemd}"
IS_MUSL=0
if [ -e /lib/ld-musl-aarch64.so.1 ] || (ldd --version 2>&1 | grep -qi musl); then
    IS_MUSL=1
fi
IS_CHIMERA=0
if [ "$DISTRO_ID" = "chimera_arm64" ] || grep -qi 'chimera' /etc/os-release 2>/dev/null; then
    IS_CHIMERA=1
fi
# Base-image truthfulness: a chimera_arm64 DISTRO_ID on a rootfs whose /etc/os-release is
# NOT Chimera means a foreign fallback base was deployed (the retired alpine:edge
# substitution path) — every downstream Chimera package name would be wrong, both apk
# fallback chains would fail silently, and the deploy would still report success while
# being permanently unbootable. Abort loudly instead.
if [ "$DISTRO_ID" = "chimera_arm64" ] && ! grep -qi 'chimera' /etc/os-release 2>/dev/null; then
    log_warn "FATAL: chimera_arm64 deploy on a non-Chimera base image (os-release mismatch) — aborting."
    printf '[FLOOR-INIT:FATAL] chimera_arm64 base image mismatch\n' >&2
    exit 1
fi

log_stage "1/5" "Normalizing ${PKG_MGR} floor (musl=${IS_MUSL}, init=${INIT_SYS}) and neutralizing PID-1 traps (${DISTRO_ID})"

chmod 1777 /tmp 2>/dev/null || true
mkdir -p /run/dbus /tmp/entropic /opt/entropic/gpu /etc/profile.d /etc/sudoers.d /usr/local/bin 2>/dev/null || true
chmod 1777 /tmp/entropic 2>/dev/null || true
mkdir -p /dev/shm 2>/dev/null || true
chmod 1777 /dev/shm 2>/dev/null || true

# Arm modular Plato's Cave init adapter BEFORE package scriptlets run (no false systemd shadow on non-systemd distros)
if [ -d /tmp/entropic/init-adapters ]; then
    [ -f /tmp/entropic/init-adapters/init-adapter-common.sh ] && sh /tmp/entropic/init-adapters/init-adapter-common.sh || true
    case "$INIT_SYS" in
        openrc)   [ -f /tmp/entropic/init-adapters/init-adapter-openrc.sh ]  && sh /tmp/entropic/init-adapters/init-adapter-openrc.sh || true ;;
        runit)    [ -f /tmp/entropic/init-adapters/init-adapter-runit.sh ]   && sh /tmp/entropic/init-adapters/init-adapter-runit.sh || true ;;
        sysvinit) [ -f /tmp/entropic/init-adapters/init-adapter-sysv.sh ]    && sh /tmp/entropic/init-adapters/init-adapter-sysv.sh || true ;;
        dinit)    [ -f /tmp/entropic/init-adapters/init-adapter-dinit.sh ]   && sh /tmp/entropic/init-adapters/init-adapter-dinit.sh || true ;;
        s6)       [ -f /tmp/entropic/init-adapters/init-adapter-s6.sh ]      && sh /tmp/entropic/init-adapters/init-adapter-s6.sh || true ;;
        *)
            [ -f /tmp/entropic/init-adapters/init-adapter-systemd.sh ] && sh /tmp/entropic/init-adapters/init-adapter-systemd.sh || true
            if [ -f /tmp/entropic/entropic-systemd-shadow.sh ]; then
                sh /tmp/entropic/entropic-systemd-shadow.sh || true
            fi
            ;;
    esac
    log_info "Plato's Cave init adapter armed (family=${INIT_SYS})"
elif [ "$INIT_SYS" = "systemd" ] && [ -f /tmp/entropic/entropic-systemd-shadow.sh ]; then
    sh /tmp/entropic/entropic-systemd-shadow.sh || true
    log_info "Plato's Cave systemd shadow suite armed (/usr/local/bin/systemctl, sysusers, tmpfiles, loginctl)"
fi

if [ -d /dev/shm ] && [ -w /dev/shm ]; then
    log_info "/dev/shm ready (writable)"
else
    log_warn "/dev/shm not writable under current PRoot bind; continuing"
fi

case "$PKG_MGR" in
    apt)
        cat << 'EOF' > /usr/sbin/policy-rc.d
#!/bin/sh
exit 101
EOF
        chmod 0755 /usr/sbin/policy-rc.d
        mkdir -p /etc/apt/apt.conf.d /etc/apt/preferences.d
        cat << 'EOF' > /etc/apt/apt.conf.d/99entropic
APT::Install-Recommends "false";
APT::Install-Suggests "false";
APT::Sandbox::User "root";
Acquire::Retries "3";
Dpkg::Options {
   "--force-confdef";
   "--force-confold";
};
EOF
        cat << 'EOF' > /etc/apt/preferences.d/nosnap.pref
Package: snapd
Pin: release a=*
Pin-Priority: -10
EOF
        # Transient mirror outages aborted stage 1/5 under set -e and wasted multi-GB
        # downloads; every other package branch here has fallback chains. Retry the index
        # refresh a few times and continue regardless — the bulk install surfaces real
        # repository failures with dpkg's own error.
        _apt_update_ok=0
        for _try in 1 2 3; do
            if apt-get update -y 2>/dev/null; then _apt_update_ok=1; break; fi
            sleep 5
        done
        [ "$_apt_update_ok" = "1" ] || log_warn "apt-get update failed after 3 attempts; continuing to bulk install (repo errors will surface via dpkg)"
        apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
            ca-certificates sudo locales dbus-x11 x11-utils x11-xserver-utils mesa-utils vainfo vulkan-tools \
            alsa-utils fontconfig fonts-dejavu-core fonts-liberation curl procps util-linux openssh-client \
            libgl1-mesa-dri mesa-vulkan-drivers libegl1 libgles2 xvfb gcc libc6-dev \
            libx11-dev libxext-dev libxdamage-dev libxfixes-dev libxtst-dev libxrandr-dev
        if apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends ttyd; then
            log_info "ttyd installed (Headless Web terminal ready)"
        else
            log_warn "ttyd not available in current repo (Headless Web requires manual web tool)"
        fi
        if dpkg -l snapd >/dev/null 2>&1; then
            log_info "Purging snapd from Ubuntu base"
            apt-get purge -y snapd || true
        fi
        ;;
    apk)
        # R7-17: bare `apk update` under set -eu aborted the whole Alpine/Chimera deploy at
        # stage 1/5 on a transient mirror outage — the apt branch got a retry loop for
        # exactly this failure (see the comment above) but apk never did. Retry and
        # continue regardless; the guarded `apk add` chains surface real repo errors.
        _apk_update_ok=0
        for _try in 1 2 3; do
            if apk update 2>/dev/null; then _apk_update_ok=1; break; fi
            sleep 5
        done
        [ "$_apk_update_ok" = "1" ] || log_warn "apk update failed after 3 attempts; continuing to bulk install (repo errors will surface via apk add)"
        if [ "$IS_CHIMERA" = "1" ]; then
            # S13: keep names that are unverified on Chimera (dbus-x11, mesa-*) OUT of the bulk
            # install so a single wrong package name can never abort the whole deploy at stage 1/5.
            apk add --no-cache \
                ca-certificates opendoas bash dbus xrandr xdpyinfo mesa-demos vulkan-tools alsa-utils \
                fontconfig font-dejavu-ttf curl procps util-linux openssh \
                xserver-xorg-xvfb clang musl-devel libx11-devel libxext-devel libxdamage-devel libxfixes-devel libxtst-devel libxrandr-devel || \
            apk add --no-cache \
                ca-certificates bash dbus fontconfig curl procps \
                xserver-xorg-xvfb clang musl-devel \
                libx11-devel libxext-devel libxdamage-devel libxfixes-devel libxtst-devel libxrandr-devel || \
                log_warn "Chimera core apk install reported failures; continuing deploy"
            for _cpkg in dbus-x11 mesa-dri mesa-vulkan-freedreno mesa-egl-libs mesa-gl-libs; do
                apk add --no-cache "$_cpkg" 2>/dev/null || log_warn "Chimera package ${_cpkg} unavailable; continuing"
            done
        else
            apk add --no-cache \
                ca-certificates sudo bash dbus dbus-x11 xrandr xdpyinfo mesa-demos vulkan-tools alsa-utils \
                fontconfig font-dejavu curl procps util-linux openssh-client \
                mesa-dri-gallium mesa-vulkan-freedreno mesa-egl mesa-gl \
                xvfb gcc musl-dev libx11-dev libxext-dev libxdamage-dev libxfixes-dev libxtst-dev libxrandr-dev \
                shadow || apk add --no-cache \
                ca-certificates sudo bash dbus dbus-x11 fontconfig font-dejavu curl procps \
                mesa-dri-gallium mesa-egl mesa-gl xvfb gcc musl-dev \
                libx11-dev libxext-dev libxdamage-dev libxfixes-dev libxtst-dev libxrandr-dev
        fi
        apk add --no-cache ttyd 2>/dev/null || true
        ;;
    xbps)
        xbps-install -Suy xbps || true
        if [ "$IS_MUSL" = "1" ]; then
            DEV_LIBC="musl-devel"
        else
            DEV_LIBC="glibc-devel"
        fi
        xbps-install -Sy \
            ca-certificates sudo bash dbus dbus-x11 xdpyinfo xrandr mesa-demos alsa-utils \
            fontconfig dejavu-fonts-ttf curl procps-ng util-linux openssh \
            mesa-dri vulkan-loader xorg-server-xvfb gcc "$DEV_LIBC" \
            libX11-devel libXext-devel libXdamage-devel libXfixes-devel libXtst-devel libXrandr-devel || \
        # R7-21: Void was the only one of the 8 managers whose MAIN base list was bare —
        # one renamed/missing package aborted the entire deploy at stage 1/5 (the apt
        # branch comment above asserts "every other package branch here has fallback
        # chains"). Reduced fallback: the same core minus the names most likely to churn.
        xbps-install -Sy \
            ca-certificates sudo bash dbus fontconfig dejavu-fonts-ttf curl procps-ng \
            mesa-dri xorg-server-xvfb gcc "$DEV_LIBC" \
            libX11-devel libXext-devel libXdamage-devel libXfixes-devel libXtst-devel libXrandr-devel
        xbps-install -Sy mesa-vulkan-freedreno 2>/dev/null || true
        xbps-install -Sy ttyd 2>/dev/null || true
        ;;
    pacman)
        if [ -f /etc/pacman.conf ]; then
            sed -i 's/^[[:space:]]*CheckSpace/#CheckSpace/' /etc/pacman.conf 2>/dev/null || true
            if ! grep -q '^DisableSandbox' /etc/pacman.conf 2>/dev/null; then
                sed -i '/^\[options\]/a DisableSandbox' /etc/pacman.conf 2>/dev/null || true
            fi
        fi
        pacman-key --init 2>/dev/null || true
        pacman-key --populate archlinuxarm 2>/dev/null || pacman-key --populate archlinux 2>/dev/null || true
        pacman -Sy --noconfirm --needed \
            ca-certificates sudo bash dbus xorg-xdpyinfo xorg-xrandr mesa-utils alsa-utils \
            fontconfig ttf-dejavu curl procps-ng util-linux openssh \
            mesa vulkan-freedreno xorg-server-xvfb gcc \
            libx11 libxext libxdamage libxfixes libxtst libxrandr || \
        pacman -Sy --noconfirm --needed \
            ca-certificates sudo bash dbus fontconfig ttf-dejavu curl procps-ng \
            mesa xorg-server-xvfb gcc libx11 libxext libxdamage libxfixes libxtst libxrandr
        ;;
    dnf)
        if grep -qiE 'rocky|almalinux|centos|rhel|oracle' /etc/os-release 2>/dev/null; then
            dnf -y install epel-release || true
            dnf -y install dnf-plugins-core 2>/dev/null || true
            dnf config-manager --set-enabled crb 2>/dev/null || dnf config-manager --set-enabled powertools 2>/dev/null || \
                dnf config-manager --set-enabled ol9_codeready_builder 2>/dev/null || true
        fi
        dnf -y --setopt=tsflags=nodocs --setopt=install_weak_deps=False install \
            ca-certificates sudo bash dbus-x11 xdpyinfo xrandr mesa-demos alsa-utils \
            fontconfig dejavu-sans-fonts curl procps-ng util-linux openssh-clients \
            mesa-dri-drivers mesa-vulkan-drivers xorg-x11-server-Xvfb gcc glibc-devel \
            libX11-devel libXext-devel libXdamage-devel libXfixes-devel libXtst-devel libXrandr-devel || \
        dnf -y --setopt=tsflags=nodocs --setopt=install_weak_deps=False install \
            ca-certificates sudo bash dbus-x11 fontconfig dejavu-sans-fonts curl procps-ng \
            mesa-dri-drivers xorg-x11-server-Xvfb gcc glibc-devel \
            libX11-devel libXext-devel libXdamage-devel libXfixes-devel libXtst-devel libXrandr-devel
        systemd-sysusers 2>/dev/null || true
        systemd-tmpfiles 2>/dev/null || true
        ;;
    zypper)
        export ZYPP_SINGLE_RPMTRANS=0
        zypper --non-interactive refresh || true
        # openSUSE Mesa/GPU names (verified against the live Leap 16.0 aarch64 oss repo):
        # Mesa-dri Mesa-libGL1 Mesa-libEGL1 (+ libvulkan1 for the Vulkan loader) — the Fedora
        # names mesa-dri-drivers/mesa-vulkan-drivers do not exist on openSUSE.
        zypper --non-interactive install --no-recommends \
            ca-certificates sudo bash dbus-1-x11 xdpyinfo xrandr Mesa-demo-x alsa-utils \
            fontconfig dejavu-fonts curl procps util-linux openssh \
            Mesa-dri Mesa-libGL1 Mesa-libEGL1 libvulkan1 xorg-x11-server-Xvfb gcc make glibc-devel \
            libX11-devel libXext-devel libXdamage-devel libXfixes-devel libXtst-devel libXrandr-devel || \
        zypper --non-interactive install --no-recommends \
            ca-certificates sudo bash dbus-1-x11 fontconfig dejavu-fonts curl procps \
            Mesa-dri Mesa-libGL1 Mesa-libEGL1 libvulkan1 xorg-x11-server-Xvfb gcc make glibc-devel \
            libX11-devel libXext-devel libXdamage-devel libXfixes-devel libXtst-devel libXrandr-devel
        systemd-sysusers 2>/dev/null || true
        systemd-tmpfiles 2>/dev/null || true
        ;;
    portage)
        mkdir -p /etc/portage/binrepos.conf /etc/portage/make.conf.d 2>/dev/null || true
        cat << 'EOFBIN' > /etc/portage/binrepos.conf/gentoobinhost.conf
[gentoobinhost]
priority = 1
sync-uri = https://distfiles.gentoo.org/releases/arm64/binpackages/23.0/arm64/
EOFBIN
        if [ -f /etc/portage/make.conf ] && ! grep -q "getbinpkgonly" /etc/portage/make.conf 2>/dev/null; then
            printf '\nFEATURES="${FEATURES} getbinpkg binpkg-request-signature -sandbox -usersandbox -pid-sandbox -network-sandbox"\nEMERGE_DEFAULT_OPTS="--getbinpkgonly --quiet-build=y"\n' >> /etc/portage/make.conf
        fi
        emerge --sync --quiet 2>/dev/null || emerge-webrsync 2>/dev/null || true
        emerge --getbinpkgonly --noreplace \
            app-admin/sudo sys-apps/dbus media-libs/mesa x11-base/xorg-server media-fonts/dejavu \
            x11-libs/libX11 x11-libs/libXext x11-libs/libXdamage x11-libs/libXfixes x11-libs/libXtst x11-libs/libXrandr \
            x11-apps/xrandr x11-apps/xdpyinfo || \
        emerge --getbinpkgonly --noreplace sys-apps/dbus media-libs/mesa x11-base/xorg-server || true
        ;;
    nix)
        mkdir -p /etc/nix 2>/dev/null || true
        cat << 'EOFNIX' > /etc/nix/nix.conf
sandbox = false
filter-syscalls = false
build-users-group =
experimental-features = nix-command flakes
EOFNIX
        export NIX_REMOTE="local"
        nix-channel --update 2>/dev/null || true
        nix-env -iA nixpkgs.xorg.xorgserver nixpkgs.dbus nixpkgs.mesa nixpkgs.gcc \
            nixpkgs.xorg.libX11 nixpkgs.xorg.libXext nixpkgs.xorg.libXdamage nixpkgs.xorg.libXfixes \
            nixpkgs.xorg.libXtst nixpkgs.xorg.libXrandr nixpkgs.dejavu_fonts nixpkgs.curl nixpkgs.procps || true
        ;;
    *)
        log_warn "Unsupported package manager; continuing with preinstalled tools"
        ;;
esac

if ! id "$USERNAME" >/dev/null 2>&1; then
    USER_SHELL="/bin/bash"
    [ -x "$USER_SHELL" ] || USER_SHELL="/bin/sh"
    useradd -m -s "$USER_SHELL" "$USERNAME" 2>/dev/null || \
        adduser -D -s "$USER_SHELL" "$USERNAME" 2>/dev/null || \
        adduser --disabled-password --gecos "" "$USERNAME" 2>/dev/null || true
fi

echo "${USERNAME} ALL=(ALL) NOPASSWD:ALL" > "/etc/sudoers.d/${USERNAME}"
chmod 0440 "/etc/sudoers.d/${USERNAME}" 2>/dev/null || true

# R7-32: Chimera installs opendoas but no sudo binary — the NOPASSWD sudoers file above is
# inert there, and with a locked password the entropic user had no privilege-elevation path
# at all after `su entropic`. Write the doas permit rule Chimera actually consults
# (/etc/doas.d/); harmless no-op on non-Chimera distros (doas simply absent).
if [ "$IS_CHIMERA" = "1" ] || [ "${DISTRO_ID:-}" = "chimera_arm64" ]; then
    mkdir -p /etc/doas.d 2>/dev/null || true
    printf 'permit nopass %s\n' "$USERNAME" > /etc/doas.d/entropic.conf 2>/dev/null || true
    chmod 0600 /etc/doas.d/entropic.conf 2>/dev/null || true
fi

log_stage "2/5" "Installing desktop environment (${DE_FLAVOR} via ${PKG_MGR})"

# S13: Chimera's XFCE packaging may be split like its LXQt — never let one wrong apk name
# abort the deploy; fall back to individually-guarded split XFCE packages instead.
entropic_chimera_split_xfce() {
    log_warn "Chimera: DE metapackage unavailable; installing split XFCE packages individually"
    for _cpkg in xfce4-session xfwm4 xfce4-panel xfce4-settings xfdesktop thunar xfce4-terminal; do
        apk add --no-cache "$_cpkg" 2>/dev/null || log_warn "Chimera package ${_cpkg} unavailable; continuing"
    done
}

case "$PKG_MGR" in
    apt)
        case "$DE_FLAVOR" in
            xfce)
                apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends xfce4 xfce4-terminal thunar mousepad ristretto xfce4-whiskermenu-plugin xdg-user-dirs xdg-utils adwaita-icon-theme || apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends xfce4 xfce4-terminal thunar xdg-user-dirs xdg-utils
                ;;
            lxqt)
                apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends lxqt-core openbox obconf qterminal pcmanfm-qt xdg-user-dirs xdg-utils adwaita-icon-theme || apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends lxqt-core openbox qterminal xdg-user-dirs xdg-utils
                ;;
            mate)
                apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends mate-desktop-environment-core mate-terminal caja pluma dconf-cli xdg-user-dirs xdg-utils adwaita-icon-theme || apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends mate-desktop-environment-core mate-terminal xdg-user-dirs xdg-utils
                ;;
            *)
                DE_FLAVOR="lxqt"
                apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends lxqt-core openbox qterminal xdg-user-dirs
                ;;
        esac
        ;;
    apk)
        if [ "$IS_CHIMERA" = "1" ]; then
            case "$DE_FLAVOR" in
                lxqt) apk add --no-cache lxqt-session openbox qterminal pcmanfm-qt adwaita-icon-theme xdg-user-dirs xdg-utils || entropic_chimera_split_xfce ;;
                mate) apk add --no-cache mate-session-manager marco mate-panel mate-terminal caja adwaita-icon-theme xdg-user-dirs xdg-utils || entropic_chimera_split_xfce ;;
                *)
                    if apk add --no-cache xfce4 xfce4-terminal thunar; then
                        for _cpkg in mousepad adwaita-icon-theme xdg-user-dirs xdg-utils; do
                            apk add --no-cache "$_cpkg" 2>/dev/null || log_warn "Chimera package ${_cpkg} unavailable; continuing"
                        done
                    else
                        entropic_chimera_split_xfce
                    fi
                    ;;
            esac
        else
            case "$DE_FLAVOR" in
                lxqt) apk add --no-cache lxqt-desktop openbox qterminal pcmanfm-qt adwaita-icon-theme xdg-user-dirs ;;
                mate) apk add --no-cache mate-desktop-environment mate-terminal caja adwaita-icon-theme xdg-user-dirs ;;
                *)    apk add --no-cache xfce4 xfce4-terminal thunar mousepad adwaita-icon-theme xdg-user-dirs xdg-utils ;;
            esac
        fi
        ;;
    xbps)
        case "$DE_FLAVOR" in
            lxqt) xbps-install -Sy lxqt openbox qterminal pcmanfm-qt adwaita-icon-theme xdg-user-dirs xdg-utils ;;
            mate) xbps-install -Sy mate mate-terminal caja adwaita-icon-theme xdg-user-dirs xdg-utils ;;
            *)    xbps-install -Sy xfce4 xfce4-terminal thunar mousepad adwaita-icon-theme xdg-user-dirs xdg-utils ;;
        esac
        ;;
    pacman)
        case "$DE_FLAVOR" in
            lxqt) pacman -Sy --noconfirm --needed lxqt openbox qterminal pcmanfm-qt adwaita-icon-theme xdg-user-dirs xdg-utils ;;
            mate) pacman -Sy --noconfirm --needed mate mate-terminal caja adwaita-icon-theme xdg-user-dirs xdg-utils ;;
            *)    pacman -Sy --noconfirm --needed xfce4 xfce4-terminal thunar mousepad adwaita-icon-theme xdg-user-dirs xdg-utils ;;
        esac
        ;;
    dnf)
        case "$DE_FLAVOR" in
            lxqt) dnf -y --setopt=tsflags=nodocs --setopt=install_weak_deps=False install lxqt-session openbox qterminal pcmanfm-qt adwaita-icon-theme xdg-user-dirs xdg-utils ;;
            mate) dnf -y --setopt=tsflags=nodocs --setopt=install_weak_deps=False install mate-session-manager marco mate-panel mate-terminal caja adwaita-icon-theme xdg-user-dirs xdg-utils ;;
            *)    dnf -y --setopt=tsflags=nodocs --setopt=install_weak_deps=False install xfce4-session xfwm4 xfce4-panel xfdesktop xfce4-terminal thunar xfce4-settings adwaita-icon-theme xdg-user-dirs xdg-utils ;;
        esac
        ;;
    zypper)
        export ZYPP_SINGLE_RPMTRANS=0
        case "$DE_FLAVOR" in
            lxqt) zypper --non-interactive install --no-recommends lxqt-session openbox qterminal pcmanfm-qt adwaita-icon-theme xdg-user-dirs xdg-utils ;;
            mate) zypper --non-interactive install --no-recommends mate-session-manager marco mate-panel mate-terminal caja adwaita-icon-theme xdg-user-dirs xdg-utils ;;
            *)    zypper --non-interactive install --no-recommends xfce4-session xfwm4 xfce4-panel xfdesktop xfce4-terminal thunar xfce4-settings adwaita-icon-theme xdg-user-dirs xdg-utils ;;
        esac
        ;;
    portage)
        case "$DE_FLAVOR" in
            lxqt) emerge --getbinpkgonly --noreplace lxqt-base/lxqt-meta x11-wm/openbox x11-terms/qterminal || emerge --getbinpkgonly --noreplace xfce-base/xfce4-meta x11-terms/xfce4-terminal || true ;;
            mate) emerge --getbinpkgonly --noreplace mate-base/mate x11-terms/mate-terminal || emerge --getbinpkgonly --noreplace xfce-base/xfce4-meta x11-terms/xfce4-terminal || true ;;
            *)    emerge --getbinpkgonly --noreplace xfce-base/xfce4-meta x11-terms/xfce4-terminal xfce-base/thunar x11-themes/adwaita-icon-theme || true ;;
        esac
        ;;
    nix)
        export NIX_REMOTE="local"
        case "$DE_FLAVOR" in
            lxqt) nix-env -iA nixpkgs.lxqt.lxqt-session nixpkgs.openbox nixpkgs.lxqt.qterminal nixpkgs.lxqt.pcmanfm-qt || nix-env -iA nixpkgs.xfce.xfce4-session nixpkgs.xfce.xfwm4 nixpkgs.xfce.xfce4-panel nixpkgs.xfce.xfce4-terminal || true ;;
            mate) nix-env -iA nixpkgs.mate.mate-session-manager nixpkgs.mate.marco nixpkgs.mate.mate-panel nixpkgs.mate.mate-terminal || nix-env -iA nixpkgs.xfce.xfce4-session nixpkgs.xfce.xfwm4 nixpkgs.xfce.xfce4-panel nixpkgs.xfce.xfce4-terminal || true ;;
            *)    nix-env -iA nixpkgs.xfce.xfce4-session nixpkgs.xfce.xfwm4 nixpkgs.xfce.xfce4-panel nixpkgs.xfce.xfdesktop nixpkgs.xfce.xfce4-terminal nixpkgs.xfce.thunar nixpkgs.adwaita-icon-theme || true ;;
        esac
        ;;
esac

if [ ! -s /etc/machine-id ]; then
    dbus-uuidgen --ensure=/etc/machine-id 2>/dev/null || true
fi
if [ -s /etc/machine-id ]; then
    mkdir -p /var/lib/dbus
    cp -f /etc/machine-id /var/lib/dbus/machine-id 2>/dev/null || true
fi

log_stage "3/5" "Configuring isolated /opt/entropic/gpu hook (stock /usr/lib untouched)"

mkdir -p /opt/entropic/gpu

# S5: ONE canonical hardware-profile generator (the session-entry SUPERSET variant, including
# the Wayland-branch `unset QT_XCB_GL_INTEGRATION`, wayland_shm `MESA_VK_WSI_DEBUG=sw`, the
# SAFE_GRAPHICS software exports, and qt-gl.env sourcing) is installed at
# /usr/local/lib/entropic/hw-profile.sh. entropic-session-entry.sh sources+invokes it at every
# session start to refresh /etc/profile.d/entropic-hw.sh, so the two writers can never drift.
mkdir -p /usr/local/lib/entropic 2>/dev/null || true
cat << 'EHWGEN' > /usr/local/lib/entropic/hw-profile.sh
#!/bin/sh
# EntropicLinux canonical /etc/profile.d/entropic-hw.sh generator (single source of truth).
# Installed at deploy time by entropic-floor-init.sh; sourced+invoked at session start by
# entropic-session-entry.sh to refresh the guest hardware profile in place.

entropic_write_hw_profile() {
    mkdir -p /etc/profile.d 2>/dev/null || true
    cat << 'EHWEOF' > /etc/profile.d/entropic-hw.sh 2>/dev/null || true
export DISPLAY="${DISPLAY:-:0}"
export XDG_CACHE_HOME="/var/tmp/entropic-cache"
mkdir -p "$XDG_CACHE_HOME" 2>/dev/null || true

if [ -f /tmp/entropic/display.env ]; then
    . /tmp/entropic/display.env
fi

if [ "${ENTROPIC_DISPLAY_DRIVER:-}" = "wayland_dmabuf" ] || [ "${ENTROPIC_DISPLAY_DRIVER:-}" = "wayland_shm" ]; then
    if [ -S /tmp/entropic/wayland-0 ]; then
        export XDG_RUNTIME_DIR="/tmp/entropic"
        export WAYLAND_DISPLAY="wayland-0"
        export XDG_SESSION_TYPE="wayland"
        export GDK_BACKEND="wayland,x11"
        export QT_QPA_PLATFORM="wayland;xcb"
        export SDL_VIDEODRIVER="wayland,x11"
        unset LIBGL_DRI3_DISABLE QT_XCB_GL_INTEGRATION
        if [ "${ENTROPIC_DISPLAY_DRIVER:-}" = "wayland_dmabuf" ]; then
            unset MESA_VK_WSI_DEBUG
        else
            export MESA_VK_WSI_DEBUG="sw"
        fi
    else
        export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp/entropic/runtime}"
        export GDK_BACKEND="x11"
    fi
else
    export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp/entropic/runtime}"
    export GDK_BACKEND="x11"
    export QT_X11_NO_MITSHM=0
    if [ "${ENTROPIC_SAFE_GRAPHICS:-0}" != "1" ]; then
        unset LIBGL_ALWAYS_SOFTWARE QT_QUICK_BACKEND GDK_GL GSK_RENDERER
        export LIBGL_DRI3_DISABLE=1
        if [ -f /tmp/entropic/egl_vendor.d/50_mesa.json ] && [ -f /usr/local/lib/libEGL_entropic.so ]; then
            export __EGL_VENDOR_LIBRARY_DIRS="/tmp/entropic/egl_vendor.d"
        fi
        if [ -f /tmp/entropic/qt-gl.env ]; then
            . /tmp/entropic/qt-gl.env
        elif [ -f /usr/lib/aarch64-linux-gnu/qt6/plugins/xcbglintegrations/libqxcb-egl-integration.so ] || \
             [ -f /usr/lib/aarch64-linux-gnu/qt5/plugins/xcbglintegrations/libqxcb-egl-integration.so ] || \
             [ -f /usr/lib/qt6/plugins/xcbglintegrations/libqxcb-egl-integration.so ]; then
            export QT_XCB_GL_INTEGRATION=xcb_egl
        else
            unset QT_XCB_GL_INTEGRATION
        fi
    else
        unset LD_LIBRARY_PATH LIBGL_DRIVERS_PATH __EGL_VENDOR_LIBRARY_DIRS VK_ICD_FILENAMES VK_DRIVER_FILES VK_ADD_LAYER_PATH
        unset ENABLE_ENTROPIC_VRAM MESA_LOADER_DRIVER_OVERRIDE TU_DEBUG FD_DEV_FEATURES ZINK_DESCRIPTORS QT_XCB_GL_INTEGRATION
        export LIBGL_ALWAYS_SOFTWARE=1
        export GALLIUM_DRIVER=llvmpipe
        export GSK_RENDERER=cairo
        export QT_QUICK_BACKEND=software
    fi
fi

mkdir -p "$XDG_RUNTIME_DIR" 2>/dev/null || true
chmod 0700 "$XDG_RUNTIME_DIR" 2>/dev/null || true

_ent_has_va=0
if [ "${ENTROPIC_VAAPI_ENABLE:-1}" = "1" ]; then
    for _vd in /opt/entropic/gpu/usr/lib/aarch64-linux-gnu/dri /opt/entropic/gpu/usr/lib/dri /usr/lib/aarch64-linux-gnu/dri /usr/lib/dri; do
        if [ -f "${_vd}/termuxva_drv_video.so" ]; then
            _ent_has_va=1
            break
        fi
    done
fi
if [ "$_ent_has_va" = "1" ]; then
    export LIBVA_DRIVER_NAME=termuxva
    export TERMUX_VA_BRIDGE=1
    export TERMUX_VA_SOCKET=/tmp/entropic/termux-va.sock
else
    unset LIBVA_DRIVER_NAME TERMUX_VA_BRIDGE
fi

export SDL_AUDIODRIVER=alsa
export AUDIODEV=default
export PULSE_AUTOSPAWN=0
export PIPEWIRE_RUNTIME_DIR="/nonexistent"
export MESA_VK_WSI_PRESENT_MODE="${MESA_VK_WSI_PRESENT_MODE:-fifo}"

if [ -f /usr/local/lib/libentropic_shm.so ]; then
    case ":${LD_PRELOAD:-}:" in
        *:/usr/local/lib/libentropic_shm.so:*) ;;
        *) export LD_PRELOAD="/usr/local/lib/libentropic_shm.so${LD_PRELOAD:+:${LD_PRELOAD}}" ;;
    esac
fi
EHWEOF
    chmod 0644 /etc/profile.d/entropic-hw.sh 2>/dev/null || true
    return 0
}

# Execute when invoked directly (not when sourced)
case "${0##*/}" in
    hw-profile.sh) entropic_write_hw_profile ;;
esac
EHWGEN
chmod 0755 /usr/local/lib/entropic/hw-profile.sh 2>/dev/null || true
. /usr/local/lib/entropic/hw-profile.sh
entropic_write_hw_profile

if [ -f /etc/bash.bashrc ] && ! grep -q "entropic-hw.sh" /etc/bash.bashrc 2>/dev/null; then
    printf '\n[ -f /etc/profile.d/entropic-hw.sh ] && . /etc/profile.d/entropic-hw.sh\n' >> /etc/bash.bashrc
fi

log_stage "4/5" "Disabling conflicting window-manager compositors (${DE_FLAVOR})"

USER_HOME="/home/${USERNAME}"
mkdir -p "${USER_HOME}/.config"

if [ "$DE_FLAVOR" = "xfce" ]; then
    mkdir -p "${USER_HOME}/.config/xfce4/xfconf/xfce-perchannel-xml"
    cat << 'EOF' > "${USER_HOME}/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml"
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfwm4" version="1.0">
  <property name="general" type="empty">
    <property name="use_compositing" type="bool" value="false"/>
    <property name="vblank_mode" type="string" value="off"/>
    <property name="theme" type="string" value="Default"/>
  </property>
</channel>
EOF
elif [ "$DE_FLAVOR" = "mate" ]; then
    mkdir -p "${USER_HOME}/.config/autostart"
    cat << 'EOF' > "${USER_HOME}/.config/autostart/entropic-marco-nocomp.desktop"
[Desktop Entry]
Type=Application
Name=Entropic Disable Marco Compositing
Exec=gsettings set org.mate.Marco.general compositing-manager false
NoDisplay=true
EOF
fi

GUI_TIER="${ENTROPIC_GUI_TIER:-entropic}"
mkdir -p /etc/entropic
printf 'ENTROPIC_DE=%s\nENTROPIC_USER=%s\nENTROPIC_DISTRO_ID=%s\nENTROPIC_PKG_MGR=%s\nENTROPIC_MUSL=%s\nENTROPIC_GUI_TIER=%s\nENTROPIC_INIT_SYSTEM=%s\n' \
    "$DE_FLAVOR" "$USERNAME" "$DISTRO_ID" "$PKG_MGR" "$IS_MUSL" "$GUI_TIER" "$INIT_SYS" > /etc/entropic/profile.conf

entropic_install_datum_extras() {
    # Install lightweight DATUM Pantheon Wayland extras (foot terminal, qt6ct/qt5ct, fontconfig, xdg-utils)
    # on top of the distro's Thin base DE so both Wayland (Entropic GUI) and X11 fallback work offline.
    case "$PKG_MGR" in
        apt)
            for _ep in foot qt6ct fontconfig xdg-utils; do
                apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends "$_ep" 2>/dev/null || true
            done
            ;;
        apk)
            for _ep in foot qt6ct fontconfig xdg-utils; do
                apk add --no-cache "$_ep" 2>/dev/null || true
            done
            ;;
        xbps)
            for _ep in foot qt6ct fontconfig xdg-utils; do
                xbps-install -Sy "$_ep" 2>/dev/null || true
            done
            ;;
        pacman)
            for _ep in foot qt6ct fontconfig xdg-utils; do
                pacman -Sy --noconfirm --needed "$_ep" 2>/dev/null || true
            done
            ;;
        dnf)
            for _ep in foot qt6ct fontconfig xdg-utils; do
                dnf -y --setopt=tsflags=nodocs --setopt=install_weak_deps=False install "$_ep" 2>/dev/null || true
            done
            ;;
        zypper)
            export ZYPP_SINGLE_RPMTRANS=0
            for _ep in foot qt6ct fontconfig xdg-utils; do
                zypper --non-interactive install --no-recommends "$_ep" 2>/dev/null || true
            done
            ;;
        portage)
            emerge --getbinpkgonly --noreplace gui-apps/foot x11-misc/xdg-utils 2>/dev/null || true
            ;;
        nix)
            NIX_REMOTE=local nix-env -iA nixpkgs.foot nixpkgs.xdg-utils 2>/dev/null || true
            ;;
    esac
}

case "$GUI_TIER" in
    fat)
        log_stage "5/5" "Applying Full Native Fat GUI Desktop (${DISTRO_ID}, class=${ENTROPIC_FAT_CLASS:-A})"
        if [ -f /tmp/entropic/entropic-fatgui-apply.sh ]; then
            sh /tmp/entropic/entropic-fatgui-apply.sh || log_warn "entropic-fatgui-apply.sh reported warnings; continuing..."
        elif [ -f "/tmp/entropic/distro-hook-${DISTRO_ID}.sh" ]; then
            # R7-34: the host stages hooks per-distro now (distro-hook-<id>.sh) — sourcing
            # the old shared plain name let another distro's concurrent deploy/fatgui
            # clobber it mid-flight.
            . "/tmp/entropic/distro-hook-${DISTRO_ID}.sh" || true
            if command -v distro_post_deploy_beautify >/dev/null 2>&1; then
                distro_post_deploy_beautify || log_warn "Distro Fat beautification reported warnings; verifying assets..."
            fi
        fi
        # Always write guaranteed native PNG Entropic Fat wallpaper (zero librsvg dependency) and GTK3/GTK4 dark config
        mkdir -p /usr/share/backgrounds "${USER_HOME}/.config/gtk-3.0" "${USER_HOME}/.config/gtk-4.0" 2>/dev/null || true
        if [ ! -s /usr/share/backgrounds/entropic-fat-wallpaper.png ] && command -v base64 >/dev/null 2>&1; then
            base64 -d << 'EFATPNG' > /usr/share/backgrounds/entropic-fat-wallpaper.png 2>/dev/null || rm -f /usr/share/backgrounds/entropic-fat-wallpaper.png
iVBORw0KGgoAAAANSUhEUgAAACAAAAASCAYAAAA6yNxSAAAAAXNSR0IArs4c6QAAAARnQU1BAACxjwv8YQUAAAAJcEhZcwAADsMAAA7DAcdvqGQAAATBSURBVEhLddPnVxpZGMdx3t0yDWtQBFFBkF5VFJQiXUCMLbGkmGw2W7K7//+L3z73DqA5e/bF58wwnDPf596Z8SzlB1jK9bGY7ZEu6WDhFa+S68Kb78Ip9uCUBrAPhrDLY1iVCayTtzDr1zCbtzBb72F07mH0HmH0HyH7T4SOvQfIznvI1h1k8xqyNoGsjCDLfXh0NNOZamMh3XJlWvAq2TacXAdOQQ3Qp/g5xUdu/JTijRsKv4PRfYAx+AA5+gR58Qw5+QpxOTX5AjH+DDH8ANF/gOjcQTSvIE7GNEC6jUUVTJ1NNeGdSZ/BoSGcXBt2oQO71INFA1jHY5gnl7TyGxgqTiuWw48UptDbbxDX3yFufwe/m7r9DfzmV/CrX8AvPoOfP4F334HTEJ6FZBOuBryJuitZh6OkGnDSTdjZM9j5Niw1wOE5TDUArd5o0gC05VKtfPzsxlXs3Z/g93+BP/7teqDze7p2R/9dz4Z4AG/f0gAqGK+R0zlHSZBkDXaqDjvThJVrwSp2YB70YR6NYNAOqAH0sz2nraVtF1ff3BXf/9Bh9vQP2AeijjQEe/8HGO0Eu3wGGz6CdWkA794JvDGlCidWmbP3qrDjJHECK1WDlWnAzLdglrowygMY1TFk/a1+sfRzpWfP6Xnzm++0AxR6+AH2SFGNzu/p2t13sOuvYBefwAb3YO1rGiBKwd1jcjRnK1GXtXcMiwYxk6cwM3UY+TMYpQ69wQNIGkLQEKLtDsFHH2mIZ73N7JZWSlvuovDNN7CrLxT/CEbbzzo3YI0JPE6kDCd8qNnhgzlLiZDdQ5jRMkwaxEhUYaRPYeQakKU25GEPojKEoM9KnF27L9aABhk+gY0ppFY6ISo6omsq3LsDa12B1cdgFfoMnR0Kbu+TEinC3irC2irA2laKMHdIuAQzsg8jeggjfgSZqkJma5CFJsR+G4K+Z1EdgtcuwBuX4GdX9ILRCtUqFdpqHW1OwGojsGofrNwGKzXgUUE7VCB5WJu5qSzMmRDZysHYzsMIF2HsliBjB5B6kApE5gQiX4coNsEP2uDlLvhRD5xWxysDvUrtqOtG95tgxRpYtgKWOqQBVDCYJRlYASUNM5CCuUHoaChBspmGEcpAbmUhd/KQkQJktARBw4h4GSJ5BJGugGer4LkTcgqedzH6rYOZYx1l8X2wWAEskoFHRzfShIL+JEnAXI9rhv+VjThkIEGSkEESSkFspSG2sxDhHEQkD7FbAI+SWPEnOhbNUzALFk6DbSfBQntgwSgNoKLr0+janmasxaaic3JmnfhjmtjYgwiQYFzjmwnw0M9YKA62qWIxsEAUbCMC5t8BW9sG84XgmUVNHwV9FPPtwnijRKbCkP+xA+ELv1gLg7+2ruzQ+SzkxtibTbDVINhKAGx5g/hpAB0ls+iqEiY7kCvKNtmaEyuhVzY1/pOgxpZVZBpa8pN1sEVlDWxB8YF5ffC8hN2oMYsuU3A55FqikBYkAYhFZUPjmh98QVnXdMCrqMibF87MqstepQFUmKKGjr4KU1Cq4KIyDS4ofggvhbQ1l+Mj05vTTZm98v8sZXnO87JasjQNz6ILyktUh52XILcVCuqbTm9sLhF1/D/q/5kl/AsDPj2VWJ3p7AAAAABJRU5ErkJggg==
EFATPNG
        fi
        _f_gtk="Adwaita-dark"
        [ -d /usr/share/themes/Arc-Dark ] && _f_gtk="Arc-Dark"
        [ -d /usr/share/themes/Kali-Dark ] && _f_gtk="Kali-Dark"
        [ -d /usr/share/themes/Yaru-dark ] && _f_gtk="Yaru-dark"
        _f_ico="Adwaita"
        [ -d /usr/share/icons/Papirus-Dark ] && _f_ico="Papirus-Dark"
        [ -d /usr/share/icons/Yaru ] && _f_ico="Yaru"
        _f_font="DejaVu Sans 10"
        if [ -d /usr/share/fonts/truetype/ubuntu ] || fc-list : family 2>/dev/null | grep -qi '^Ubuntu$'; then
            _f_font="Ubuntu 11"
        fi
        _sync_bin=""
        [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
        [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
        if [ -n "$_sync_bin" ]; then
            sh "$_sync_bin" --home "$USER_HOME" --tier fat --de "$DE_FLAVOR" \
                --gtk-theme "$_f_gtk" --icon-theme "$_f_ico" --font "$_f_font" --prefer-dark 1 || true
        fi
        log_info "Fat GUI verification: gtk=${_f_gtk} icons=${_f_ico} font=${_f_font} plank=$(command -v plank || echo missing)"
        ;;
    entropic)
        log_stage "5/5" "Layering Entropic Datum over ${DE_FLAVOR} base"
        entropic_install_datum_extras
        _sync_bin=""
        [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
        [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
        if [ -n "$_sync_bin" ]; then
            sh "$_sync_bin" --home "$USER_HOME" --tier entropic --de "$DE_FLAVOR" || true
        fi
        log_info "Entropic GUI ready: base_de=${DE_FLAVOR} foot=$(command -v foot || echo fallback) overlay=$([ -L /opt/entropic/datum ] && echo linked || echo pending)"
        ;;
    thin|*)
        log_stage "5/5" "Wiring AAudio ALSA floor, DATUM managed theme, /sdcard symlinks, and font cache (thin GUI)"
        _sync_bin=""
        [ -f /tmp/entropic/entropic-theme-sync.sh ] && _sync_bin="/tmp/entropic/entropic-theme-sync.sh"
        [ -z "$_sync_bin" ] && [ -f /opt/entropic/datum/bin/entropic-theme-sync.sh ] && _sync_bin="/opt/entropic/datum/bin/entropic-theme-sync.sh"
        if [ -n "$_sync_bin" ]; then
            sh "$_sync_bin" --home "$USER_HOME" --tier thin --de "$DE_FLAVOR" || true
        fi
        ;;
esac

cat << 'EOF' > /etc/asound.conf
pcm.entropic_fifo {
    type file
    slave.pcm "null"
    file "/tmp/entropic/audio.pcm"
    format "raw"
}
pcm.!default {
    type plug
    slave {
        pcm "entropic_fifo"
        format S16_LE
        rate 48000
        channels 2
    }
}
ctl.!default {
    type null
}
EOF

mkdir -p /var/tmp/entropic-cache
chmod 1777 /var/tmp/entropic-cache

for pair in "DCIM:Pictures" "Movies:Videos" "Download:Downloads" "Documents:Documents"; do
    src_dir="/sdcard/${pair%%:*}"
    dst_dir="${USER_HOME}/${pair##*:}"
    if [ -d "$src_dir" ]; then
        if [ -L "$dst_dir" ]; then
            rm -f "$dst_dir"
            ln -s "$src_dir" "$dst_dir"
        elif [ ! -e "$dst_dir" ]; then
            ln -s "$src_dir" "$dst_dir"
        elif [ -d "$dst_dir" ]; then
            # Only replace an empty directory; never rm -rf a non-empty or bind-mounted host folder
            rmdir "$dst_dir" 2>/dev/null && ln -s "$src_dir" "$dst_dir" || true
        fi
    fi
done

chown -R "${USERNAME}:${USERNAME}" "${USER_HOME}" 2>/dev/null || true
fc-cache -f >/dev/null 2>&1 || true

case "$PKG_MGR" in
    apt)     apt-get clean 2>/dev/null || true; rm -rf /var/lib/apt/lists/* 2>/dev/null || true ;;
    apk)     rm -rf /var/cache/apk/* ;;
    xbps)    xbps-remove -O -y 2>/dev/null || true ;;
    pacman)  pacman -Sc --noconfirm 2>/dev/null || true ;;
    dnf)     dnf clean all 2>/dev/null || true ;;
    zypper)  zypper clean --all 2>/dev/null || true ;;
    portage) rm -rf /var/cache/binpkgs/* 2>/dev/null || true ;;
    nix)     nix-collect-garbage 2>/dev/null || true ;;
esac

printf '\n[ENTROPIC:COMPLETE] Floor initialization finished cleanly for %s (%s/%s via %s)\n' \
    "$DISTRO_ID" "$DE_FLAVOR" "$GUI_TIER" "$PKG_MGR"
