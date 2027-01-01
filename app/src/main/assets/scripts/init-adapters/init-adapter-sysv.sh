#!/bin/sh
# EntropicLinux SysVinit Shadow Adapter (Devuan 6 Excalibur, MX/antiX)
set -eu

[ -f /tmp/entropic/init-adapters/init-adapter-common.sh ] && /bin/sh /tmp/entropic/init-adapters/init-adapter-common.sh || true
mkdir -p /usr/local/sbin /usr/local/bin 2>/dev/null || true

# Safe service wrapper that keeps SysV /etc/init.d scripts PRoot-safe and tracked
cat << 'EOF' > /usr/local/sbin/service
#!/bin/sh
SVC="${1:-}"
ACT="${2:-status}"
[ -n "$SVC" ] || exit 0
case "$ACT" in
    start)
        if [ -x "/etc/init.d/${SVC}" ]; then
            "/etc/init.d/${SVC}" start 2>/dev/null || /usr/local/sbin/entropic-svc-ctl start "$SVC" "/etc/init.d/${SVC} start"
        fi
        # C7: the primary init.d path daemonizes without ever registering on the service
        # PID bus (only the FALLBACK path was tracked) — adopt the daemon's pidfile pid
        # so the Android-side teardown sweep can see the service.
        for _pf in "/run/${SVC}.pid" "/var/run/${SVC}.pid" "/run/${SVC}/${SVC}.pid"; do
            [ -r "$_pf" ] || continue
            _dp="$(cat "$_pf" 2>/dev/null || true)"
            case "$_dp" in ''|*[!0-9]*) continue ;; esac
            /usr/local/sbin/entropic-svc-ctl adopt-pid "$SVC" "$_dp" 2>/dev/null || true
            break
        done
        exit 0
        ;;
    stop)
        if [ -x "/etc/init.d/${SVC}" ]; then
            "/etc/init.d/${SVC}" stop 2>/dev/null || true
        fi
        /usr/local/sbin/entropic-svc-ctl stop "$SVC"
        exit 0
        ;;
    restart|force-reload|reload)
        "$0" "$SVC" stop || true
        "$0" "$SVC" start || true
        exit 0
        ;;
    status)
        if [ -x "/etc/init.d/${SVC}" ]; then
            "/etc/init.d/${SVC}" status 2>/dev/null && exit 0
        fi
        /usr/local/sbin/entropic-svc-ctl status "$SVC"
        exit $?
        ;;
esac
exit 0
EOF
chmod 0755 /usr/local/sbin/service

# Devuan pm-suspend / elogind loginctl power shim -> EntropicLinux stop-valve
cat << 'EOF' > /usr/local/sbin/pm-suspend
#!/bin/sh
mkdir -p /tmp/entropic 2>/dev/null || true
printf 'suspend\n' > /tmp/entropic/host-power.req 2>/dev/null || true
exit 0
EOF
chmod 0755 /usr/local/sbin/pm-suspend

if [ ! -x /usr/local/bin/loginctl ]; then
    cat << 'EOF' > /usr/local/bin/loginctl
#!/bin/sh
mkdir -p /tmp/entropic 2>/dev/null || true
case "${1:-}" in
    poweroff|reboot|halt) printf '%s\n' "$1" > /tmp/entropic/host-power.req 2>/dev/null || true ;;
    suspend|hibernate|hybrid-sleep) printf 'suspend\n' > /tmp/entropic/host-power.req 2>/dev/null || true ;;
esac
exit 0
EOF
    chmod 0755 /usr/local/bin/loginctl
fi
