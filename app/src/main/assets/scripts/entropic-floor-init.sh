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
    printf 'unknown'
}

PKG_MGR="$(detect_pkg_mgr)"
IS_MUSL=0
if [ -e /lib/ld-musl-aarch64.so.1 ] || (ldd --version 2>&1 | grep -qi musl); then
    IS_MUSL=1
fi

log_stage "1/5" "Normalizing ${PKG_MGR} floor (musl=${IS_MUSL}) and neutralizing PID-1 traps (${DISTRO_ID})"

chmod 1777 /tmp 2>/dev/null || true
mkdir -p /run/dbus /tmp/entropic /opt/entropic/gpu /etc/profile.d /etc/sudoers.d /usr/local/bin 2>/dev/null || true
chmod 1777 /tmp/entropic 2>/dev/null || true
mkdir -p /dev/shm 2>/dev/null || true
chmod 1777 /dev/shm 2>/dev/null || true

# Install Plato's Cave systemd shadow suite BEFORE package scriptlets run
if [ -f /tmp/entropic/entropic-systemd-shadow.sh ]; then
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
        apt-get update -y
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
        apk update
        apk add --no-cache \
            ca-certificates sudo bash dbus dbus-x11 xrandr xdpyinfo mesa-demos vulkan-tools alsa-utils \
            fontconfig font-dejavu curl procps util-linux openssh-client \
            mesa-dri-gallium mesa-vulkan-freedreno mesa-egl mesa-gl \
            xvfb gcc musl-dev libx11-dev libxext-dev libxdamage-dev libxfixes-dev libxtst-dev libxrandr-dev \
            shadow || apk add --no-cache \
            ca-certificates sudo bash dbus dbus-x11 fontconfig font-dejavu curl procps \
            mesa-dri-gallium mesa-egl mesa-gl xvfb gcc musl-dev \
            libx11-dev libxext-dev libxdamage-dev libxfixes-dev libxtst-dev libxrandr-dev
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
        if grep -qiE 'rocky|almalinux|centos|rhel' /etc/os-release 2>/dev/null; then
            dnf -y install epel-release || true
            dnf -y install dnf-plugins-core 2>/dev/null || true
            dnf config-manager --set-enabled crb 2>/dev/null || dnf config-manager --set-enabled powertools 2>/dev/null || true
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
        zypper --non-interactive install --no-recommends \
            ca-certificates sudo bash dbus-1-x11 xdpyinfo xrandr Mesa-demo-x alsa-utils \
            fontconfig dejavu-fonts curl procps util-linux openssh \
            Mesa-dri xorg-x11-server-extra gcc glibc-devel \
            libX11-devel libXext-devel libXdamage-devel libXfixes-devel libXtst-devel libXrandr-devel || \
        zypper --non-interactive install --no-recommends \
            ca-certificates sudo bash dbus-1-x11 fontconfig dejavu-fonts curl procps \
            Mesa-dri xorg-x11-server-extra gcc glibc-devel \
            libX11-devel libXext-devel libXdamage-devel libXfixes-devel libXtst-devel libXrandr-devel
        systemd-sysusers 2>/dev/null || true
        systemd-tmpfiles 2>/dev/null || true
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

log_stage "2/5" "Installing desktop environment (${DE_FLAVOR} via ${PKG_MGR})"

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
        case "$DE_FLAVOR" in
            lxqt) apk add --no-cache lxqt-desktop openbox qterminal pcmanfm-qt adwaita-icon-theme xdg-user-dirs ;;
            mate) apk add --no-cache mate-desktop-environment mate-terminal caja adwaita-icon-theme xdg-user-dirs ;;
            *)    apk add --no-cache xfce4 xfce4-terminal thunar mousepad adwaita-icon-theme xdg-user-dirs xdg-utils ;;
        esac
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

cat << 'EOF' > /etc/profile.d/entropic-hw.sh
export DISPLAY="${DISPLAY:-:0}"
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp/entropic/runtime}"
mkdir -p "$XDG_RUNTIME_DIR" 2>/dev/null || true
chmod 0700 "$XDG_RUNTIME_DIR" 2>/dev/null || true

export XDG_CACHE_HOME="/var/tmp/entropic-cache"
mkdir -p "$XDG_CACHE_HOME" 2>/dev/null || true

if [ -f /tmp/entropic/display.env ]; then
    . /tmp/entropic/display.env
fi

if [ "${ENTROPIC_VAAPI_ENABLE:-1}" = "1" ]; then
    export LIBVA_DRIVER_NAME=termuxva
    export TERMUX_VA_BRIDGE=1
    export TERMUX_VA_SOCKET=/tmp/entropic/termux-va.sock
else
    unset LIBVA_DRIVER_NAME TERMUX_VA_BRIDGE
fi

export QT_X11_NO_MITSHM=0
export GDK_BACKEND=x11
export MESA_VK_WSI_PRESENT_MODE="${MESA_VK_WSI_PRESENT_MODE:-fifo}"
if [ -f /usr/local/lib/libentropic_shm.so ]; then
    case ":${LD_PRELOAD:-}:" in
        *:/usr/local/lib/libentropic_shm.so:*) ;;
        *) export LD_PRELOAD="/usr/local/lib/libentropic_shm.so${LD_PRELOAD:+:${LD_PRELOAD}}" ;;
    esac
fi
EOF
chmod 0644 /etc/profile.d/entropic-hw.sh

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

mkdir -p /etc/entropic
printf 'ENTROPIC_DE=%s\nENTROPIC_USER=%s\nENTROPIC_DISTRO_ID=%s\nENTROPIC_PKG_MGR=%s\nENTROPIC_MUSL=%s\nENTROPIC_GUI_TIER=%s\nENTROPIC_INIT_SYSTEM=%s\n' \
    "$DE_FLAVOR" "$USERNAME" "$DISTRO_ID" "$PKG_MGR" "$IS_MUSL" "${ENTROPIC_GUI_TIER:-thin}" "${ENTROPIC_INIT_SYSTEM:-systemd}" > /etc/entropic/profile.conf

# Arm modular Plato's Cave init adapter for this distro's native init family
if [ -d /tmp/entropic/init-adapters ]; then
    [ -f /tmp/entropic/init-adapters/init-adapter-common.sh ] && sh /tmp/entropic/init-adapters/init-adapter-common.sh || true
    case "${ENTROPIC_INIT_SYSTEM:-systemd}" in
        openrc)   [ -f /tmp/entropic/init-adapters/init-adapter-openrc.sh ]  && sh /tmp/entropic/init-adapters/init-adapter-openrc.sh || true ;;
        runit)    [ -f /tmp/entropic/init-adapters/init-adapter-runit.sh ]   && sh /tmp/entropic/init-adapters/init-adapter-runit.sh || true ;;
        sysvinit) [ -f /tmp/entropic/init-adapters/init-adapter-sysv.sh ]    && sh /tmp/entropic/init-adapters/init-adapter-sysv.sh || true ;;
        dinit)    [ -f /tmp/entropic/init-adapters/init-adapter-dinit.sh ]   && sh /tmp/entropic/init-adapters/init-adapter-dinit.sh || true ;;
        s6)       [ -f /tmp/entropic/init-adapters/init-adapter-s6.sh ]      && sh /tmp/entropic/init-adapters/init-adapter-s6.sh || true ;;
        *)        [ -f /tmp/entropic/init-adapters/init-adapter-systemd.sh ] && sh /tmp/entropic/init-adapters/init-adapter-systemd.sh || true ;;
    esac
fi

# Apply optional Fat GUI beautification (non-fatal; preserves clean boot floor on any upstream mirror lag)
if [ "${ENTROPIC_GUI_TIER:-thin}" = "fat" ]; then
    log_stage "5/5" "Applying Fat GUI Beautification (${DISTRO_ID}, class=${ENTROPIC_FAT_CLASS:-A})"
    if [ -f /tmp/entropic/distro-hook.sh ]; then
        . /tmp/entropic/distro-hook.sh || true
        if command -v distro_post_deploy_beautify >/dev/null 2>&1; then
            distro_post_deploy_beautify || printf '[FLOOR:WARN] Distro Fat beautification partial; Thin floor preserved.\n'
        fi
    fi
    # Universal Fat Class A polish for distros without a bespoke beautify function
    if ! command -v distro_post_deploy_beautify >/dev/null 2>&1; then
        case "$PKG_MGR" in
            apt)
                case "$DISTRO_ID" in
                    ubuntu_lts|ubuntu_rolling)
                        apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
                            yaru-theme-gtk yaru-theme-icon ubuntu-wallpapers fonts-ubuntu plank 2>/dev/null || true
                        ;;
                    kali_arm64)
                        apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
                            kali-themes kali-wallpapers-2025 xfce4-whiskermenu-plugin plank 2>/dev/null || \
                        apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
                            kali-themes xfce4-whiskermenu-plugin plank 2>/dev/null || true
                        ;;
                    *)
                        apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends \
                            arc-theme papirus-icon-theme xfce4-whiskermenu-plugin plank 2>/dev/null || true
                        ;;
                esac
                ;;
            apk)    apk add --no-cache adwaita-icon-theme papirus-icon-theme plank 2>/dev/null || true ;;
            xbps)   xbps-install -y void-artwork arc-theme papirus-icon-theme plank 2>/dev/null || true ;;
            pacman) pacman -S --noconfirm --needed archlinux-wallpaper arc-gtk-theme papirus-icon-theme plank 2>/dev/null || true ;;
            dnf)    dnf install -y --setopt=install_weak_deps=False fedora-workstation-backgrounds adwaita-icon-theme plank 2>/dev/null || true ;;
            zypper) zypper --non-interactive install --no-recommends branding-openSUSE papirus-icon-theme plank 2>/dev/null || true ;;
        esac
    fi
else
    log_stage "5/5" "Wiring AAudio ALSA floor, /sdcard symlinks, and font cache (Thin GUI)"
fi

cat << 'EOF' > /etc/asound.conf
pcm.!default {
    type file
    slave.pcm "null"
    file "/tmp/entropic/audio.pcm"
    format "raw"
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
        rm -rf "$dst_dir"
        ln -s "$src_dir" "$dst_dir"
    fi
done

chown -R "${USERNAME}:${USERNAME}" "${USER_HOME}" 2>/dev/null || true
fc-cache -f >/dev/null 2>&1 || true

case "$PKG_MGR" in
    apt)     apt-get clean; rm -rf /var/lib/apt/lists/* ;;
    apk)     rm -rf /var/cache/apk/* ;;
    xbps)    xbps-remove -O -y 2>/dev/null || true ;;
    pacman)  pacman -Sc --noconfirm 2>/dev/null || true ;;
    dnf)     dnf clean all 2>/dev/null || true ;;
    zypper)  zypper clean --all 2>/dev/null || true ;;
    portage) rm -rf /var/cache/binpkgs/* 2>/dev/null || true ;;
    nix)     nix-collect-garbage 2>/dev/null || true ;;
esac

printf '\n[ENTROPIC:COMPLETE] Floor initialization finished cleanly for %s (%s/%s via %s)\n' \
    "$DISTRO_ID" "$DE_FLAVOR" "${ENTROPIC_GUI_TIER:-thin}" "$PKG_MGR"
