#!/bin/sh
# EntropicLinux Universal Init Bus & Power Shim (installed on ALL 22 distros)
# Lives exclusively in /usr/local/sbin & /usr/local/bin so package manager upgrades never clobber it.
set -eu

mkdir -p /usr/local/sbin /usr/local/bin /etc/profile.d /run/entropic-init/units /run/dbus 2>/dev/null || true
chmod 0755 /run/entropic-init /run/entropic-init/units 2>/dev/null || true

# Guarantee /usr/local/sbin and /usr/local/bin always precede system paths across upgrades
cat << 'EOF' > /etc/profile.d/entropic-path.sh
export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
EOF
chmod 0644 /etc/profile.d/entropic-path.sh 2>/dev/null || true

# Universal host-power bridge for desktop Logout/Shut Down/Reboot/Suspend buttons
for _cmd in poweroff reboot halt shutdown; do
    cat << EOF > "/usr/local/sbin/${_cmd}"
#!/bin/sh
REQ="${_cmd}"
for _a in "\$@"; do
    case "\$_a" in
        -r|--reboot) REQ="reboot" ;;
        -h|-P|--poweroff|--halt) REQ="poweroff" ;;
        -H) REQ="halt" ;;
        -s|--suspend) REQ="suspend" ;;
    esac
done
mkdir -p /tmp/entropic 2>/dev/null || true
printf '%s\n' "\$REQ" > /tmp/entropic/host-power.req 2>/dev/null || true
printf '[ENTROPIC:INIT] Forwarded %s request to EntropicLinux host stop-valve.\n' "\$REQ"
exit 0
EOF
    chmod 0755 "/usr/local/sbin/${_cmd}"
done

# Uniform POSIX daemon supervisor shared by all 6 init-family adapters
cat << 'EOF' > /usr/local/sbin/entropic-svc-ctl
#!/bin/sh
UNIT_DIR="/run/entropic-init/units"
PID_BUS="/tmp/entropic/session.pids"
mkdir -p "$UNIT_DIR" /tmp/entropic 2>/dev/null || true

ACTION="${1:-status}"
NAME="${2:-}"
shift 2 2>/dev/null || true

[ -n "$NAME" ] || exit 0
KEY="$(printf '%s' "$NAME" | sed 's/\.service$//' | tr '/:@ ' '____')"
PF="${UNIT_DIR}/${KEY}.pid"
LF="${UNIT_DIR}/${KEY}.log"

# Kernel-privileged hardware daemons are virtualized cleanly in rootless PRoot
case "$KEY" in
    udevd|systemd-udevd|eudev|auditd|NetworkManager|firewalld|bluetooth|bluetoothd|ModemManager|systemd-logind|systemd-journald|systemd-resolved|thermald|irqbalance|upower|colord|accounts-daemon|rtkit-daemon)
        case "$ACTION" in
            is-active) printf 'active\n'; exit 0 ;;
            status) printf '%s: active (virtualized by EntropicLinux host)\n' "$NAME"; exit 0 ;;
            *) exit 0 ;;
        esac
        ;;
esac

is_running() {
    if [ -f "$PF" ]; then
        _p="$(cat "$PF" 2>/dev/null || true)"
        if [ -n "$_p" ] && kill -0 "$_p" 2>/dev/null; then
            return 0
        fi
    fi
    return 1
}

case "$ACTION" in
    start)
        is_running && exit 0
        CMD="$*"
        [ -n "$CMD" ] || exit 0
        /bin/sh -c "$CMD" >>"$LF" 2>&1 &
        _pid="$!"
        printf '%s\n' "$_pid" > "$PF"
        printf '%s\n' "$_pid" >> "$PID_BUS" 2>/dev/null || true
        exit 0
        ;;
    stop)
        if [ -f "$PF" ]; then
            _p="$(cat "$PF" 2>/dev/null || true)"
            if [ -n "$_p" ] && kill -0 "$_p" 2>/dev/null; then
                kill -TERM "$_p" 2>/dev/null || true
            fi
            rm -f "$PF" 2>/dev/null || true
        fi
        exit 0
        ;;
    is-active)
        if is_running; then printf 'active\n'; exit 0; else printf 'inactive\n'; exit 3; fi
        ;;
    status)
        if is_running; then
            printf '%s: active (pid %s)\n' "$NAME" "$(cat "$PF" 2>/dev/null)"
            exit 0
        else
            printf '%s: inactive\n' "$NAME"
            exit 3
        fi
        ;;
    list)
        for _f in "$UNIT_DIR"/*.pid; do
            [ -f "$_f" ] || continue
            _k="$(basename "$_f" .pid)"
            _p="$(cat "$_f" 2>/dev/null || true)"
            if [ -n "$_p" ] && kill -0 "$_p" 2>/dev/null; then
                printf '%s active pid=%s\n' "$_k" "$_p"
            fi
        done
        exit 0
        ;;
esac
exit 0
EOF
chmod 0755 /usr/local/sbin/entropic-svc-ctl
