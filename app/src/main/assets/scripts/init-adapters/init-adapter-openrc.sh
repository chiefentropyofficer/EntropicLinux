#!/bin/sh
# EntropicLinux OpenRC Shadow Adapter (Alpine Linux, Gentoo OpenRC, Artix OpenRC)
set -eu

[ -f /tmp/entropic/init-adapters/init-adapter-common.sh ] && /bin/sh /tmp/entropic/init-adapters/init-adapter-common.sh || true
mkdir -p /run/openrc /run/openrc/started /etc/runlevels/default /usr/local/sbin 2>/dev/null || true
: > /run/openrc/softlevel 2>/dev/null || true

cat << 'EOF' > /usr/local/sbin/rc-service
#!/bin/sh
SVC="${1:-}"
ACT="${2:-status}"
[ -n "$SVC" ] || exit 0
SCRIPT="/etc/init.d/${SVC}"

extract_cmd() {
    [ -f "$SCRIPT" ] || return 1
    _c="$(grep -E '^[[:space:]]*command=' "$SCRIPT" 2>/dev/null | head -n 1 | sed 's/^[[:space:]]*command=//; s/^["'"'"']//; s/["'"'"']$//')"
    _a="$(grep -E '^[[:space:]]*command_args=' "$SCRIPT" 2>/dev/null | head -n 1 | sed 's/^[[:space:]]*command_args=//; s/^["'"'"']//; s/["'"'"']$//')"
    [ -n "$_c" ] && printf '%s %s\n' "$_c" "$_a" && return 0
    return 1
}

case "$ACT" in
    start)
        CMD="$(extract_cmd 2>/dev/null || true)"
        if [ -n "$CMD" ]; then
            /usr/local/sbin/entropic-svc-ctl start "$SVC" "$CMD"
        fi
        : > "/run/openrc/started/${SVC}" 2>/dev/null || true
        exit 0
        ;;
    stop)
        /usr/local/sbin/entropic-svc-ctl stop "$SVC"
        rm -f "/run/openrc/started/${SVC}" 2>/dev/null || true
        exit 0
        ;;
    restart|reload)
        "$0" "$SVC" stop || true
        "$0" "$SVC" start || true
        exit 0
        ;;
    status)
        /usr/local/sbin/entropic-svc-ctl status "$SVC"
        exit $?
        ;;
    *) exit 0 ;;
esac
EOF
chmod 0755 /usr/local/sbin/rc-service

cat << 'EOF' > /usr/local/sbin/rc-update
#!/bin/sh
ACT="${1:-show}"
SVC="${2:-}"
LVL="${3:-default}"
mkdir -p "/etc/runlevels/${LVL}" 2>/dev/null || true
case "$ACT" in
    add)
        [ -n "$SVC" ] && [ -f "/etc/init.d/${SVC}" ] && ln -sf "/etc/init.d/${SVC}" "/etc/runlevels/${LVL}/${SVC}" 2>/dev/null || true
        exit 0
        ;;
    del|delete)
        [ -n "$SVC" ] && rm -f "/etc/runlevels/${LVL}/${SVC}" 2>/dev/null || true
        exit 0
        ;;
    show)
        ls "/etc/runlevels/${LVL}" 2>/dev/null || true
        exit 0
        ;;
esac
exit 0
EOF
chmod 0755 /usr/local/sbin/rc-update

cat << 'EOF' > /usr/local/sbin/rc-status
#!/bin/sh
printf 'Runlevel: default (EntropicLinux OpenRC Shadow)\n'
/usr/local/sbin/entropic-svc-ctl list "" 2>/dev/null || true
exit 0
EOF
chmod 0755 /usr/local/sbin/rc-status
