#!/bin/sh
# Gate S1: zero unscoped pkill/killall anywhere in the guest script tree.
# The early-crash recovery path once killed OTHER hydrants' desktops with plain pkill;
# every kill site must now go through hydrant_pkill (or an explicitly PID-scoped kill).
REPO="${REPO:-.}"
SCRIPTS="$REPO/app/src/main/assets/scripts"

violations=$(grep -rnE '(^|[^_a-zA-Z])(pkill|killall)([^_-]|$)' "$SCRIPTS" 2>/dev/null \
    | grep -v 'hydrant_pkill' \
    | grep -v '^[^:]*:[0-9]*:[[:space:]]*#' \
    | grep -vE ':[[:space:]]*#' \
    || true)

if [ -n "$violations" ]; then
    echo "S1-GATE-FAIL: unscoped pkill/killall found:"
    echo "$violations"
    exit 1
fi

# hydrant_pkill must actually exist and scope by the hydrant's cgroup/PID namespace
if ! grep -q 'hydrant_pkill()' "$SCRIPTS/entropic-session-entry.sh"; then
    echo "S1-GATE-FAIL: hydrant_pkill() definition missing from entropic-session-entry.sh"
    exit 1
fi
echo "S1 OK: zero unscoped pkill/killall; hydrant_pkill defined"
