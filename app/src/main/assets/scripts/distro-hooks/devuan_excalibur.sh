#!/bin/sh
# Bespoke runtime hook: Devuan 6 Excalibur (SysVinit + XFCE)
# Devuan already boots cleanly under PRoot; keep interventions strictly minimal.

entropic_distro_prepare() {
    export XDG_CURRENT_DESKTOP="XFCE"
    export DESKTOP_SESSION="xfce"
    export NO_AT_BRIDGE=1

    # Guarantee uncomposited xfwm4 so HWC ASurfaceControl owns all pacing
    _xfconf_dir="${HOME}/.config/xfce4/xfconf/xfce-perchannel-xml"
    if [ ! -f "${_xfconf_dir}/xfwm4.xml" ]; then
        mkdir -p "$_xfconf_dir"
        cat << 'EOF' > "${_xfconf_dir}/xfwm4.xml"
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfwm4" version="1.0">
  <property name="general" type="empty">
    <property name="use_compositing" type="bool" value="false"/>
    <property name="vblank_mode" type="string" value="off"/>
    <property name="theme" type="string" value="Default"/>
  </property>
</channel>
EOF
    fi
    printf '[ENTROPIC:HOOK:devuan_excalibur] XFCE uncomposited profile ready\n'
}

entropic_distro_watchdog() {
    sleep 5
    if ! pgrep -x xfwm4 >/dev/null 2>&1 && command -v xfwm4 >/dev/null 2>&1; then
        printf '[ENTROPIC:HOOK:devuan_excalibur] xfwm4 missing after 5s; launching uncomposited xfwm4\n'
        run_clean_display_proc env DISPLAY="$DISPLAY" DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-}" \
            HOME="$HOME" xfwm4 --compositor=off >/tmp/entropic/wm-rescue.log 2>&1 &
    fi
}
