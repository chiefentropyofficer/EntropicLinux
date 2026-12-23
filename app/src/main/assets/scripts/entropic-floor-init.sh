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

log_stage "1/5" "Normalizing Debian/apt floor and neutralizing PID-1 traps (${DISTRO_ID})"

cat << 'EOF' > /usr/sbin/policy-rc.d
#!/bin/sh
exit 101
EOF
chmod 0755 /usr/sbin/policy-rc.d

mkdir -p /etc/apt/apt.conf.d /etc/apt/preferences.d /opt/entropic/gpu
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

chmod 1777 /tmp 2>/dev/null || true
mkdir -p /run/dbus /tmp/entropic
chmod 1777 /tmp/entropic 2>/dev/null || true
mkdir -p /dev/shm 2>/dev/null || true
chmod 1777 /dev/shm 2>/dev/null || true
if [ -d /dev/shm ] && [ -w /dev/shm ]; then
    log_info "/dev/shm ready (writable)"
else
    log_warn "/dev/shm not writable under current PRoot bind; continuing"
fi

if ! id "$USERNAME" >/dev/null 2>&1; then
    useradd -m -s /bin/bash "$USERNAME" 2>/dev/null || adduser --disabled-password --gecos "" "$USERNAME"
fi

apt-get update -y
apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends ca-certificates sudo locales dbus-x11 x11-utils x11-xserver-utils mesa-utils vainfo vulkan-tools alsa-utils fontconfig fonts-dejavu-core fonts-liberation curl procps util-linux openssh-client libgl1-mesa-dri mesa-vulkan-drivers libegl1 libgles2 xvfb gcc libc6-dev libx11-dev libxext-dev libxdamage-dev libxfixes-dev libxtst-dev libxrandr-dev

# Optional web-terminal tool for Headless Web mode (non-fatal if absent in repo)
if apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends ttyd; then
    log_info "ttyd installed (Headless Web terminal ready)"
else
    log_warn "ttyd not available in current repo (Headless Web requires manual web tool)"
fi

if dpkg -l snapd >/dev/null 2>&1; then
    log_info "Purging snapd from Ubuntu base"
    apt-get purge -y snapd || true
fi

echo "${USERNAME} ALL=(ALL) NOPASSWD:ALL" > "/etc/sudoers.d/${USERNAME}"
chmod 0440 "/etc/sudoers.d/${USERNAME}"

log_stage "2/5" "Installing desktop environment (${DE_FLAVOR})"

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
        log_warn "Unknown DE '${DE_FLAVOR}', falling back to LXQt"
        DE_FLAVOR="lxqt"
        apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-install-recommends lxqt-core openbox qterminal xdg-user-dirs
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

# Never extract Mesa tarballs into /. Driver vaults bind-mount cleanly to /opt/entropic/gpu per session.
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

# Decoupled MediaCodec VA-API: stays active when ENTROPIC_VAAPI_ENABLE=1 even in Rung 6 2D mode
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

if ! grep -q "entropic-hw.sh" /etc/bash.bashrc 2>/dev/null; then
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
printf 'ENTROPIC_DE=%s\nENTROPIC_USER=%s\nENTROPIC_DISTRO_ID=%s\n' "$DE_FLAVOR" "$USERNAME" "$DISTRO_ID" > /etc/entropic/profile.conf

log_stage "5/5" "Wiring AAudio ALSA floor, /sdcard symlinks, and font cache"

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

apt-get clean
rm -rf /var/lib/apt/lists/*

printf '\n[ENTROPIC:COMPLETE] Floor initialization finished cleanly for %s (%s)\n' "$DISTRO_ID" "$DE_FLAVOR"
