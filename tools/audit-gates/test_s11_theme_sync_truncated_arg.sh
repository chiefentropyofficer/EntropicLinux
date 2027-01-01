#!/bin/sh
# Gate S11: theme-sync arg parser must exit cleanly on a truncated value-taking flag
# (e.g. `--home` with no value) instead of spinning forever on `shift 2`.
REPO="${REPO:-.}"
TS="$REPO/app/src/main/assets/scripts/entropic-theme-sync.sh"
[ -f "$TS" ] || { echo "S11-GATE-FAIL: missing $TS"; exit 1; }
sh -n "$TS" || { echo "S11-GATE-FAIL: theme-sync fails sh -n"; exit 1; }

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
export HOME="$WORK/home"
mkdir -p "$HOME"

# Truncated flag must terminate within 5 seconds with a non-zero, clean exit
start=$(date +%s)
timeout 5 sh "$TS" --home >/dev/null 2>&1
rc=$?
end=$(date +%s)
elapsed=$((end - start))

if [ "$rc" -eq 124 ] || [ "$elapsed" -ge 5 ]; then
    echo "S11-GATE-FAIL: truncated --home flag hung (rc=$rc, ${elapsed}s) — parser still spins"
    exit 1
fi
if [ "$rc" -eq 0 ]; then
    echo "S11-GATE-FAIL: truncated --home flag silently accepted (rc=0) — must be a usage error"
    exit 1
fi
echo "S11 OK: truncated flag exits cleanly (rc=$rc, ${elapsed}s)"
