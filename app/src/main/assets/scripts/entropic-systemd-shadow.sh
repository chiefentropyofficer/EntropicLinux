#!/bin/sh
# EntropicLinux "Plato's Cave" Systemd Shadow Suite (POSIX sh, zero dependencies)
# Projects the exact filesystem & CLI contracts (sd_booted, systemctl, systemd-sysusers,
# systemd-tmpfiles, loginctl, hostnamectl, timedatectl) expected by systemd-coupled
# packages across Fedora, Arch, openSUSE, Rocky, Alma, Debian, and Ubuntu under PRoot.

set -eu

mkdir -p /run/systemd/system /run/systemd/entropic-units /run/dbus /usr/local/bin 2>/dev/null || true
chmod 0755 /run/systemd /run/systemd/system /run/systemd/entropic-units 2>/dev/null || true

# 1. Real unit-file parsing systemctl supervisor (/usr/local/bin/systemctl)
cat << 'EOF' > /usr/local/bin/systemctl
#!/bin/sh
UNIT_DIR="/run/systemd/entropic-units"
mkdir -p /run/systemd/system "$UNIT_DIR" 2>/dev/null || true

# Strip flags ANYWHERE in the argument list (--no-pager, --quiet, --system, --user, -q, ...).
# R9-26: real scriptlets overwhelmingly use verb-then-flag form ("systemctl enable
# --now foo"), which the old leading-only loop broke at the verb, leaving --now in the
# unit list and NOW_FLAG unset — the unit was linked but never started.
NOW_FLAG=0
_args=""
for _a in "$@"; do
    case "$_a" in
        --now) NOW_FLAG=1 ;;
        --*=*|-q|-l|-a|--no-pager|--no-block|--no-reload|--quiet|--system|--user|--full|--plain|--no-legend|--force) ;;
        *) _args="$_args${_args:+ }$_a" ;;
    esac
done
set -- $_args

CMD="${1:-status}"
shift 2>/dev/null || true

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

find_unit_file() {
    u="$1"
    case "$u" in *.service) ;; *) u="${u}.service" ;; esac
    for dir in /etc/systemd/system /usr/lib/systemd/system /lib/systemd/system; do
        if [ -f "${dir}/${u}" ]; then
            printf '%s\n' "${dir}/${u}"
            return 0
        fi
    done
    return 1
}

unit_key() {
    printf '%s' "$1" | sed 's/\.service$//' | tr '/:@ ' '____'
}

parse_unit_exec() {
    uf="$1"
    grep -E '^[[:space:]]*ExecStart=' "$uf" 2>/dev/null | head -n 1 | sed 's/^[[:space:]]*ExecStart=//; s/^[-@+!]*//'
}

parse_unit_user() {
    uf="$1"
    grep -E '^[[:space:]]*User=' "$uf" 2>/dev/null | head -n 1 | sed 's/^[[:space:]]*User=//'
}

is_unit_running() {
    k="$(unit_key "$1")"
    pf="${UNIT_DIR}/${k}.pid"
    # R14 (audit M-28): pidfiles may hold several pids (a Type=forking daemon's adopted
    # family, one per line) — ANY live line means the unit is running.
    if [ -f "$pf" ]; then
        while IFS= read -r p; do
            case "$p" in ''|*[!0-9]*) continue ;; esac
            if [ -n "$p" ] && entropic_proc_alive "$p"; then
                return 0
            fi
        done < "$pf"
    fi
    return 1
}

start_unit() {
    u="$1"
    is_unit_running "$u" && return 0
    uf="$(find_unit_file "$u" 2>/dev/null || true)"
    [ -n "$uf" ] || return 0
    cmd_line="$(parse_unit_exec "$uf")"
    [ -n "$cmd_line" ] || return 0
    run_user="$(parse_unit_user "$uf")"
    k="$(unit_key "$u")"
    logf="${UNIT_DIR}/${k}.log"
    # R14 (audit M-28): a Type=forking daemon's wrapper shell forks the real daemon and
    # EXITS — recording the wrapper's $! left a dead pid in the pidfile (status flipped
    # inactive, stop killed nothing, the daemon lingered past session teardown). Snapshot
    # live pids, launch, give a forking wrapper ~1s to exit, adopt the NEW pids; a
    # still-alive wrapper (Type=simple/foreground) keeps its own pid as before.
    # R15 (audit F-2): the adopt-scan took every numeric entry new to /proc — under
    # PRoot that is the HOST /proc (sibling hydrants' trees and same-UID Android churn
    # included), so unrelated processes were adopted into the pidfile and later TERMed
    # by stop/teardown. The wrapper now stamps a unique environment marker inherited by
    # the daemon family; adoption accepts only new pids whose environ carries it (fails
    # closed — unreadable environ is never adopted; env-sanitizing daemons stay
    # unadopted, the safe pre-M-28 behavior for them).
    svc_mark="ENTROPIC_SVC_MARK_$(printf '%s' "$k" | tr -cd 'A-Za-z0-9')_$$"
    pre_pids="$(ls /proc 2>/dev/null | grep -E '^[0-9]+$' || true)"
    if [ -n "$run_user" ] && [ "$run_user" != "root" ] && id "$run_user" >/dev/null 2>&1; then
        su -s /bin/sh "$run_user" -c "export $svc_mark=1; $cmd_line" >>"$logf" 2>&1 &
    else
        /bin/sh -c "export $svc_mark=1; $cmd_line" >>"$logf" 2>&1 &
    fi
    wpid="$!"
    i=0
    while [ "$i" -lt 20 ]; do
        entropic_proc_alive "$wpid" || break
        i=$((i + 1))
        sleep 0.05 2>/dev/null || { sleep 1; i=20; }
    done
    adopted=""
    if ! entropic_proc_alive "$wpid"; then
        for np in $(ls /proc 2>/dev/null); do
            case "$np" in ''|*[!0-9]*) continue ;; esac
            [ "$np" = "$$" ] && continue
            [ "$np" = "$wpid" ] && continue
            printf '%s\n' "$pre_pids" 2>/dev/null | grep -qx "$np" && continue
            entropic_proc_alive "$np" || continue
            grep -aq "${svc_mark}=" "/proc/$np/environ" 2>/dev/null || continue
            adopted="$adopted$np "
        done
    fi
    if [ -n "$adopted" ]; then
        printf '%s\n' $adopted > "${UNIT_DIR}/${k}.pid"
        first=1
        for ap in $adopted; do
            [ "$first" = "1" ] && wpid="$ap" && first=0
        done
    else
        printf '%s\n' "$wpid" > "${UNIT_DIR}/${k}.pid"
    fi
    # C4: shadow-started services were invisible to session teardown — the Android-side
    # orphan sweep reads only the S10 service PID bus (/tmp/entropic/service.pids via
    # session.pids). Adopt every spawned pid there (namespaced key, no adapter collision).
    if [ -x /usr/local/sbin/entropic-svc-ctl ]; then
        if [ -n "$adopted" ]; then
            for ap in $adopted; do
                /usr/local/sbin/entropic-svc-ctl adopt-pid "systemd-${k}" "$ap" 2>/dev/null || true
            done
        else
            /usr/local/sbin/entropic-svc-ctl adopt-pid "systemd-${k}" "$wpid" 2>/dev/null || true
        fi
    fi
    return 0
}

stop_unit() {
    u="$1"
    k="$(unit_key "$u")"
    pf="${UNIT_DIR}/${k}.pid"
    if [ -f "$pf" ]; then
        # R14 (audit M-28): TERM every pid the pidfile holds (adopted forking family).
        while IFS= read -r p; do
            case "$p" in ''|*[!0-9]*) continue ;; esac
            if [ -n "$p" ] && entropic_proc_alive "$p"; then
                kill -TERM "$p" 2>/dev/null || true
            fi
        done < "$pf"
        rm -f "$pf" 2>/dev/null || true
    fi
    return 0
}

case "$CMD" in
    is-system-running)
        printf 'running\n'
        exit 0
        ;;
    daemon-reload|daemon-reexec|reset-failed|preset|preset-all|try-restart|try-reload-or-restart|condrestart|reload-or-restart)
        exit 0
        ;;
    enable)
        for u in "$@"; do
            uf="$(find_unit_file "$u" 2>/dev/null || true)"
            if [ -n "$uf" ]; then
                mkdir -p /etc/systemd/system/multi-user.target.wants 2>/dev/null || true
                ln -sf "$uf" "/etc/systemd/system/multi-user.target.wants/$(basename "$uf")" 2>/dev/null || true
            fi
            [ "$NOW_FLAG" = "1" ] && start_unit "$u" || true
        done
        exit 0
        ;;
    disable|mask|unmask)
        for u in "$@"; do
            [ "$NOW_FLAG" = "1" ] && stop_unit "$u" || true
            case "$u" in *.service) bn="$u" ;; *) bn="${u}.service" ;; esac
            rm -f "/etc/systemd/system/multi-user.target.wants/${bn}" 2>/dev/null || true
        done
        exit 0
        ;;
    start)
        for u in "$@"; do start_unit "$u" || true; done
        exit 0
        ;;
    stop)
        for u in "$@"; do stop_unit "$u" || true; done
        exit 0
        ;;
    restart|reload)
        for u in "$@"; do stop_unit "$u" || true; start_unit "$u" || true; done
        exit 0
        ;;
    is-active)
        u="${1:-}"
        if [ -n "$u" ] && is_unit_running "$u"; then
            printf 'active\n'
            exit 0
        fi
        printf 'inactive\n'
        exit 3
        ;;
    is-enabled)
        u="${1:-}"
        case "$u" in *.service) bn="$u" ;; *) bn="${u}.service" ;; esac
        if [ -L "/etc/systemd/system/multi-user.target.wants/${bn}" ]; then
            printf 'enabled\n'
            exit 0
        fi
        printf 'disabled\n'
        exit 1
        ;;
    status)
        u="${1:-entropic-shadow}"
        if is_unit_running "$u"; then
            printf '● %s - Entropic Systemd Shadow Unit\n   Active: active (running)\n' "$u"
            exit 0
        else
            printf '○ %s - Entropic Systemd Shadow Unit\n   Active: inactive (dead)\n' "$u"
            exit 3
        fi
        ;;
    list-units|list-unit-files)
        for pf in "${UNIT_DIR}"/*.pid; do
            [ -f "$pf" ] || continue
            # R15 (audit F-13): the pidfile may hold an M-28 adopted family (one pid per
            # line) — the old whole-file `cat` fed a multi-line value to kill -0, which
            # always failed, so an actively RUNNING forking-daemon unit was omitted from
            # list-units entirely. Same any-live-line rule as is_unit_running.
            _listed=0
            while IFS= read -r p; do
                case "$p" in ''|*[!0-9]*) continue ;; esac
                if entropic_proc_alive "$p"; then
                    printf '%s.service loaded active running (pid %s)\n' "$(basename "$pf" .pid)" "$p"
                    _listed=1
                    break
                fi
            done < "$pf"
        done
        exit 0
        ;;
    poweroff|halt|reboot)
        printf '%s\n' "$CMD" > /tmp/entropic/host-power.req 2>/dev/null || true
        exit 0
        ;;
    suspend|hibernate)
        printf 'suspend\n' > /tmp/entropic/host-power.req 2>/dev/null || true
        exit 0
        ;;
    *)
        exit 0
        ;;
esac
EOF
chmod 0755 /usr/local/bin/systemctl

# 2. Real sysusers.d processor (/usr/local/bin/systemd-sysusers)
cat << 'EOF' > /usr/local/bin/systemd-sysusers
#!/bin/sh
# Process /etc/sysusers.d and /usr/lib/sysusers.d entries so RPM/pacman/deb service users exist.
for dir in /etc/sysusers.d /usr/lib/sysusers.d /lib/sysusers.d; do
    [ -d "$dir" ] || continue
    for conf in "$dir"/*.conf; do
        [ -f "$conf" ] || continue
        while IFS= read -r line; do
            case "$line" in ""|\#*) continue ;; esac
            set -- $line
            kind="${1:-}"
            name="${2:-}"
            [ -n "$name" ] || continue
            case "$kind" in
                g)
                    if ! grep -q "^${name}:" /etc/group 2>/dev/null; then
                        groupadd -r "$name" 2>/dev/null || addgroup -S "$name" 2>/dev/null || true
                    fi
                    ;;
                u)
                    if ! id "$name" >/dev/null 2>&1; then
                        useradd -r -s /sbin/nologin "$name" 2>/dev/null || adduser -S -D -H -s /sbin/nologin "$name" 2>/dev/null || true
                    fi
                    ;;
                m)
                    grp="${3:-}"
                    if [ -n "$grp" ] && id "$name" >/dev/null 2>&1; then
                        usermod -aG "$grp" "$name" 2>/dev/null || addgroup "$name" "$grp" 2>/dev/null || true
                    fi
                    ;;
            esac
        done < "$conf"
    done
done
exit 0
EOF
chmod 0755 /usr/local/bin/systemd-sysusers

# 3. Real tmpfiles.d directory/file provisioner (/usr/local/bin/systemd-tmpfiles)
cat << 'EOF' > /usr/local/bin/systemd-tmpfiles
#!/bin/sh
for dir in /etc/tmpfiles.d /usr/lib/tmpfiles.d /lib/tmpfiles.d; do
    [ -d "$dir" ] || continue
    for conf in "$dir"/*.conf; do
        [ -f "$conf" ] || continue
        while IFS= read -r line; do
            case "$line" in ""|\#*) continue ;; esac
            set -- $line
            kind="${1:-}"
            path="${2:-}"
            mode="${3:-}"
            case "$path" in /*) ;; *) continue ;; esac
            case "$kind" in
                d|D)
                    mkdir -p "$path" 2>/dev/null || true
                    case "$mode" in [0-7][0-7][0-7]*) chmod "$mode" "$path" 2>/dev/null || true ;; esac
                    ;;
                f|F)
                    mkdir -p "$(dirname "$path")" 2>/dev/null || true
                    [ -e "$path" ] || : > "$path" 2>/dev/null || true
                    ;;
            esac
        done < "$conf"
    done
done
exit 0
EOF
chmod 0755 /usr/local/bin/systemd-tmpfiles

# 4. loginctl / hostnamectl / timedatectl facades
cat << 'EOF' > /usr/local/bin/loginctl
#!/bin/sh
case "${1:-list-sessions}" in
    list-sessions)
        printf 'SESSION  UID USER     SEAT  TTY\n      1 1000 entropic seat0 tty1\n'
        ;;
    list-seats)
        printf 'SEAT\nseat0\n'
        ;;
    show-session)
        printf 'Id=1\nName=entropic\nSeat=seat0\nState=active\nActive=yes\nType=x11\nClass=user\n'
        ;;
    poweroff|reboot)
        printf '%s\n' "$1" > /tmp/entropic/host-power.req 2>/dev/null || true
        ;;
    suspend|hibernate)
        printf 'suspend\n' > /tmp/entropic/host-power.req 2>/dev/null || true
        ;;
esac
exit 0
EOF
chmod 0755 /usr/local/bin/loginctl

cat << 'EOF' > /usr/local/bin/hostnamectl
#!/bin/sh
HN="$(cat /etc/hostname 2>/dev/null || printf 'entropic')"
printf '   Static hostname: %s\n         Icon name: computer-embedded\n           Chassis: handset\n  Operating System: EntropicLinux\n      Architecture: arm64\n' "$HN"
exit 0
EOF
chmod 0755 /usr/local/bin/hostnamectl

cat << 'EOF' > /usr/local/bin/timedatectl
#!/bin/sh
printf '               Local time: %s\n           Universal time: %s\n                Time zone: %s\n' \
    "$(date 2>/dev/null || true)" "$(date -u 2>/dev/null || true)" "${TZ:-UTC}"
exit 0
EOF
chmod 0755 /usr/local/bin/timedatectl
