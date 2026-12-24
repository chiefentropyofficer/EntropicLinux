#!/bin/sh
# EntropicLinux Systemd Shadow Adapter (wraps entropic-systemd-shadow.sh + adds journalctl & common bus)
set -eu

[ -x /tmp/entropic/init-adapters/init-adapter-common.sh ] && /bin/sh /tmp/entropic/init-adapters/init-adapter-common.sh || true
[ -f /tmp/entropic/entropic-systemd-shadow.sh ] && /bin/sh /tmp/entropic/entropic-systemd-shadow.sh || true

# Add upgrade-proof journalctl reader over /run/systemd/entropic-units and /run/entropic-init/units
cat << 'EOF' > /usr/local/bin/journalctl
#!/bin/sh
UNIT=""
LINES="50"
while [ $# -gt 0 ]; do
    case "$1" in
        -u|--unit) UNIT="${2:-}"; shift 2 2>/dev/null || shift ;;
        --unit=*) UNIT="${1#--unit=}"; shift ;;
        -n) LINES="${2:-50}"; shift 2 2>/dev/null || shift ;;
        *) shift ;;
    esac
done
if [ -n "$UNIT" ]; then
    KEY="$(printf '%s' "$UNIT" | sed 's/\.service$//' | tr '/:@ ' '____')"
    for _f in "/run/systemd/entropic-units/${KEY}.log" "/run/entropic-init/units/${KEY}.log"; do
        [ -f "$_f" ] && tail -n "$LINES" "$_f" && exit 0
    done
    printf '[journalctl-shadow] No log recorded yet for %s\n' "$UNIT"
    exit 0
fi
for _f in /run/systemd/entropic-units/*.log /run/entropic-init/units/*.log; do
    [ -f "$_f" ] || continue
    printf '=== %s ===\n' "$(basename "$_f")"
    tail -n 20 "$_f" 2>/dev/null || true
done
exit 0
EOF
chmod 0755 /usr/local/bin/journalctl
