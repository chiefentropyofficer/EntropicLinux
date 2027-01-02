#!/bin/sh
# EntropicLinux Universal Init Bus & Power Shim (installed on ALL 18 distros)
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
# S10: dedicated service PID bus — session-entry's write_session_pids MERGES live entries from
# this file into /tmp/entropic/session.pids instead of svc-ctl appending to it directly
# (appends were dropped whenever session.pids was rewritten wholesale on desktop relaunch).
PID_BUS="/tmp/entropic/service.pids"
mkdir -p "$UNIT_DIR" /tmp/entropic 2>/dev/null || true

# Zombie-aware alive check (S8): kill -0 alone reports defunct 'Z'/'X' processes as running,
# so consult the /proc/<pid>/stat state field exactly like session-entry's proc_is_alive.
entropic_proc_alive() {
    _p="$1"
    [ -n "$_p" ] || return 1
    kill -0 "$_p" 2>/dev/null || return 1
    if [ -r "/proc/${_p}/stat" ]; then
        _st="$(awk '{for(i=1;i<=NF;i++) if($i ~ /\)$/) {print $(i+1); exit}}' "/proc/${_p}/stat" 2>/dev/null || true)"
        [ "$_st" = "Z" ] && return 1
        [ "$_st" = "X" ] && return 1
    fi
    return 0
}

ACTION="${1:-status}"
NAME="${2:-}"
shift 2 2>/dev/null || true

if [ "$ACTION" = "list" ]; then
    for _f in "$UNIT_DIR"/*.pid; do
        [ -f "$_f" ] || continue
        _k="$(basename "$_f" .pid)"
        # R14 (audit M-28): multi-pid pidfiles — first live line wins for display.
        while IFS= read -r _p; do
            case "$_p" in ''|*[!0-9]*) continue ;; esac
            if entropic_proc_alive "$_p"; then
                printf '%s active pid=%s\n' "$_k" "$_p"
                break
            fi
        done < "$_f"
    done
    exit 0
fi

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
    # R14 (audit M-28): the pidfile may hold several pids (a Type=forking daemon's
    # adopted family, one per line) — ANY live line means the unit is running.
    [ -f "$PF" ] || return 1
    while IFS= read -r _p; do
        case "$_p" in ''|*[!0-9]*) continue ;; esac
        entropic_proc_alive "$_p" && return 0
    done < "$PF"
    return 1
}

case "$ACTION" in
    start)
        is_running && exit 0
        CMD="$*"
        [ -n "$CMD" ] || exit 0
        # R14 (audit M-28): a Type=forking daemon's wrapper shell (/bin/sh -c) forks the
        # real daemon and EXITS — recording the wrapper's $! left a dead pid in the
        # pidfile: status flipped to inactive, stop killed nothing, and the real daemon
        # lingered past session teardown. Snapshot live pids, launch, give a forking
        # wrapper ~1s to exit, and adopt whatever NEW pids appeared; a still-alive
        # wrapper (Type=simple/foreground) keeps its own pid as before.
        # R15 (audit F-2): under PRoot /proc is the HOST's /proc — sibling hydrants'
        # processes and same-UID Android churn are all visible — so "every numeric entry
        # new to /proc" adopted UNRELATED processes into the pidfile, and stop/teardown
        # later TERMed them (cross-hydrant wrong-pid kill). The wrapper now stamps a
        # unique environment marker inherited by the daemon family, and adoption accepts
        # only new pids whose /proc/<pid>/environ carries it (fails closed: unreadable
        # environ is never adopted; env-sanitizing daemons simply stay unadopted, which
        # is the safe pre-M-28 behavior for them).
        _svc_mark="ENTROPIC_SVC_MARK_$(printf '%s' "$KEY" | tr -cd 'A-Za-z0-9')_$$"
        _pre="$(ls /proc 2>/dev/null | grep -E '^[0-9]+$' || true)"
        /bin/sh -c "export $_svc_mark=1; $CMD" >>"$LF" 2>&1 &
        _pid="$!"
        _i=0
        while [ "$_i" -lt 20 ]; do
            entropic_proc_alive "$_pid" || break
            _i=$((_i + 1))
            sleep 0.05 2>/dev/null || { sleep 1; _i=20; }
        done
        _adopted=""
        if ! entropic_proc_alive "$_pid"; then
            for _np in $(ls /proc 2>/dev/null); do
                case "$_np" in ''|*[!0-9]*) continue ;; esac
                [ "$_np" = "$$" ] && continue
                [ "$_np" = "$_pid" ] && continue
                printf '%s\n' "$_pre" 2>/dev/null | grep -qx "$_np" && continue
                entropic_proc_alive "$_np" || continue
                grep -aq "${_svc_mark}=" "/proc/$_np/environ" 2>/dev/null || continue
                _adopted="$_adopted$_np "
            done
        fi
        if [ -n "$_adopted" ]; then
            printf '%s\n' $_adopted > "$PF"
            _first=1
            for _ap in $_adopted; do
                [ "$_first" = "1" ] && _pid="$_ap" && _first=0
            done
        else
            printf '%s\n' "$_pid" > "$PF"
        fi
        # Record on the service PID bus: prune dead/stale entries, then append the new PID(s)
        # (atomically via tmp+mv so concurrent starts never corrupt the bus).
        {
            if [ -s "$PID_BUS" ]; then
                while IFS= read -r _old; do
                    case "$_old" in ''|*[!0-9]*) continue ;; esac
                    case " $_adopted" in *" $_old "*) continue ;; esac
                    entropic_proc_alive "$_old" && printf '%s\n' "$_old"
                done < "$PID_BUS"
            fi
            if [ -n "$_adopted" ]; then
                for _ap in $_adopted; do printf '%s\n' "$_ap"; done
            else
                printf '%s\n' "$_pid"
            fi
        } > "${PID_BUS}.tmp.$$" 2>/dev/null \
            && mv -f "${PID_BUS}.tmp.$$" "$PID_BUS" 2>/dev/null \
            || rm -f "${PID_BUS}.tmp.$$" 2>/dev/null || true
        exit 0
        ;;
    adopt-pid)
        # C4/C7: register an ALREADY-RUNNING daemon pid (started by a SysV init.d script
        # or the systemd shadow) on the service PID bus so session teardown can sweep it.
        _npid="${1:-}"
        case "$_npid" in ''|*[!0-9]*) exit 0 ;; esac
        entropic_proc_alive "$_npid" || exit 0
        # R14 (audit M-28): MERGE into the pidfile instead of replacing it — the
        # systemd shadow adopts a forking daemon's whole family one pid at a time,
        # and each replace dropped the previously adopted siblings.
        {
            if [ -s "$PF" ]; then
                while IFS= read -r _old; do
                    case "$_old" in ''|*[!0-9]*) continue ;; esac
                    [ "$_old" = "$_npid" ] && continue
                    entropic_proc_alive "$_old" && printf '%s\n' "$_old"
                done < "$PF"
            fi
            printf '%s\n' "$_npid"
        } > "${PF}.tmp.$$" 2>/dev/null \
            && mv -f "${PF}.tmp.$$" "$PF" 2>/dev/null \
            || rm -f "${PF}.tmp.$$" 2>/dev/null || true
        {
            if [ -s "$PID_BUS" ]; then
                while IFS= read -r _old; do
                    case "$_old" in ''|*[!0-9]*) continue ;; esac
                    [ "$_old" = "$_npid" ] && continue
                    entropic_proc_alive "$_old" && printf '%s\n' "$_old"
                done < "$PID_BUS"
            fi
            printf '%s\n' "$_npid"
        } > "${PID_BUS}.tmp.$$" 2>/dev/null \
            && mv -f "${PID_BUS}.tmp.$$" "$PID_BUS" 2>/dev/null \
            || rm -f "${PID_BUS}.tmp.$$" 2>/dev/null || true
        exit 0
        ;;
    stop)
        if [ -f "$PF" ]; then
            # R14 (audit M-28): TERM every pid the pidfile holds — a forking daemon's
            # adopted family may be several lines.
            while IFS= read -r _p; do
                case "$_p" in ''|*[!0-9]*) continue ;; esac
                entropic_proc_alive "$_p" && kill -TERM "$_p" 2>/dev/null || true
            done < "$PF"
            rm -f "$PF" 2>/dev/null || true
        fi
        exit 0
        ;;
    is-active)
        if is_running; then printf 'active\n'; exit 0; else printf 'inactive\n'; exit 3; fi
        ;;
    status)
        if is_running; then
            printf '%s: active (pid %s)\n' "$NAME" "$(head -n 1 "$PF" 2>/dev/null)"
            exit 0
        else
            printf '%s: inactive\n' "$NAME"
            exit 3
        fi
        ;;
esac
exit 0
EOF
chmod 0755 /usr/local/sbin/entropic-svc-ctl
