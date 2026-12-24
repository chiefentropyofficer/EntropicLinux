#!/bin/sh
# EntropicLinux s6 Shadow Adapter (Adelie Linux, Artix s6)
set -eu

[ -x /tmp/entropic/init-adapters/init-adapter-common.sh ] && /bin/sh /tmp/entropic/init-adapters/init-adapter-common.sh || true
mkdir -p /etc/s6/sv /usr/local/sbin 2>/dev/null || true

cat << 'EOF' > /usr/local/sbin/s6-svc
#!/bin/sh
ACT="up"
TARGET=""
for _a in "$@"; do
    case "$_a" in
        -u) ACT="up" ;;
        -d|-D) ACT="down" ;;
        -r|-h) ACT="restart" ;;
        -*) ;;
        *) TARGET="$_a" ;;
    esac
done
[ -n "$TARGET" ] || exit 0
NAME="$(basename "$TARGET")"
RUNF="${TARGET}/run"
[ -f "$RUNF" ] || RUNF="/etc/s6/sv/${NAME}/run"
case "$ACT" in
    up) [ -f "$RUNF" ] && /usr/local/sbin/entropic-svc-ctl start "$NAME" "/bin/sh \"$RUNF\"" ;;
    down) /usr/local/sbin/entropic-svc-ctl stop "$NAME" ;;
    restart)
        /usr/local/sbin/entropic-svc-ctl stop "$NAME"
        [ -f "$RUNF" ] && /usr/local/sbin/entropic-svc-ctl start "$NAME" "/bin/sh \"$RUNF\""
        ;;
esac
exit 0
EOF
chmod 0755 /usr/local/sbin/s6-svc

cat << 'EOF' > /usr/local/sbin/s6-rc
#!/bin/sh
ACT="up"
for _a in "$@"; do
    case "$_a" in
        -u) ACT="up" ;;
        -d) ACT="down" ;;
        change|list) ;;
        -*) ;;
        *)
            if [ "$ACT" = "up" ]; then
                /usr/local/sbin/s6-svc -u "$_a"
            else
                /usr/local/sbin/s6-svc -d "$_a"
            fi
            ;;
    esac
done
exit 0
EOF
chmod 0755 /usr/local/sbin/s6-rc
