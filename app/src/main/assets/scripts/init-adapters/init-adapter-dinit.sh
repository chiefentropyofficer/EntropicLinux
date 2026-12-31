#!/bin/sh
# EntropicLinux dinit Shadow Adapter (Chimera Linux ARM64, Artix dinit)
set -eu

[ -f /tmp/entropic/init-adapters/init-adapter-common.sh ] && /bin/sh /tmp/entropic/init-adapters/init-adapter-common.sh || true
mkdir -p /etc/dinit.d/boot.d /usr/local/sbin 2>/dev/null || true

cat << 'EOF' > /usr/local/sbin/dinitctl
#!/bin/sh
CMD="${1:-list}"
shift 2>/dev/null || true

parse_dinit_cmd() {
    _f="/etc/dinit.d/$1"
    [ -f "$_f" ] || return 1
    grep -E '^[[:space:]]*command[[:space:]]*=' "$_f" 2>/dev/null | head -n 1 | sed 's/^[[:space:]]*command[[:space:]]*=[[:space:]]*//'
}

case "$CMD" in
    poweroff|halt|reboot)
        mkdir -p /tmp/entropic 2>/dev/null || true
        printf '%s\n' "$CMD" > /tmp/entropic/host-power.req 2>/dev/null || true
        exit 0
        ;;
    start)
        for _s in "$@"; do
            _c="$(parse_dinit_cmd "$_s" 2>/dev/null || true)"
            [ -n "$_c" ] && /usr/local/sbin/entropic-svc-ctl start "$_s" "$_c"
        done
        exit 0
        ;;
    stop)
        for _s in "$@"; do
            /usr/local/sbin/entropic-svc-ctl stop "$_s"
        done
        exit 0
        ;;
    restart)
        for _s in "$@"; do
            /usr/local/sbin/entropic-svc-ctl stop "$_s"
            _c="$(parse_dinit_cmd "$_s" 2>/dev/null || true)"
            [ -n "$_c" ] && /usr/local/sbin/entropic-svc-ctl start "$_s" "$_c"
        done
        exit 0
        ;;
    enable)
        for _s in "$@"; do
            [ -f "/etc/dinit.d/${_s}" ] && ln -sf "../${_s}" "/etc/dinit.d/boot.d/${_s}" 2>/dev/null || true
        done
        exit 0
        ;;
    disable)
        for _s in "$@"; do
            rm -f "/etc/dinit.d/boot.d/${_s}" 2>/dev/null || true
        done
        exit 0
        ;;
    status|is-started)
        /usr/local/sbin/entropic-svc-ctl status "${1:-}"
        exit $?
        ;;
    list)
        /usr/local/sbin/entropic-svc-ctl list ""
        exit 0
        ;;
esac
exit 0
EOF
chmod 0755 /usr/local/sbin/dinitctl
