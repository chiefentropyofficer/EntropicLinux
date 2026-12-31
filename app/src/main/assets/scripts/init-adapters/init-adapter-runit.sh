#!/bin/sh
# EntropicLinux runit Shadow Adapter (Void Linux glibc/musl, Artix runit)
set -eu

[ -f /tmp/entropic/init-adapters/init-adapter-common.sh ] && /bin/sh /tmp/entropic/init-adapters/init-adapter-common.sh || true
mkdir -p /var/service /etc/sv /usr/local/sbin 2>/dev/null || true

cat << 'EOF' > /usr/local/sbin/sv
#!/bin/sh
CMD="${1:-status}"
shift 2>/dev/null || true

resolve_run() {
    _s="$1"
    for _p in "/var/service/${_s}/run" "/etc/sv/${_s}/run" "${_s}/run"; do
        if [ -f "$_p" ]; then printf '%s\n' "$_p"; return 0; fi
    done
    return 1
}

for SVC in "$@"; do
    NAME="$(basename "$SVC")"
    case "$CMD" in
        up|start|once)
            RUNF="$(resolve_run "$SVC" 2>/dev/null || true)"
            [ -n "$RUNF" ] && /usr/local/sbin/entropic-svc-ctl start "$NAME" "/bin/sh \"$RUNF\""
            ;;
        down|stop|force-stop)
            /usr/local/sbin/entropic-svc-ctl stop "$NAME"
            ;;
        restart|reload|hup)
            /usr/local/sbin/entropic-svc-ctl stop "$NAME"
            RUNF="$(resolve_run "$SVC" 2>/dev/null || true)"
            [ -n "$RUNF" ] && /usr/local/sbin/entropic-svc-ctl start "$NAME" "/bin/sh \"$RUNF\""
            ;;
        status|check)
            /usr/local/sbin/entropic-svc-ctl status "$NAME" || true
            ;;
    esac
done
exit 0
EOF
chmod 0755 /usr/local/sbin/sv

# Void Linux zzz/ZZZ suspend & hibernate tools -> route directly to EntropicLinux stop-valve
for _z in zzz ZZZ; do
    cat << 'EOF' > "/usr/local/sbin/${_z}"
#!/bin/sh
mkdir -p /tmp/entropic 2>/dev/null || true
printf 'suspend\n' > /tmp/entropic/host-power.req 2>/dev/null || true
printf '[ENTROPIC:RUNIT] Requested host hydrant suspend via zzz.\n'
exit 0
EOF
    chmod 0755 "/usr/local/sbin/${_z}"
done
