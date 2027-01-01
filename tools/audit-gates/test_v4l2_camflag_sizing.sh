#!/bin/sh
# Driver for the functional V6 gate: compiles the real v4l2 shim TU together
# with the wrap-malloc flip harness and runs it. Requires gcc (host build,
# x86_64 or aarch64 — the harness is architecture-independent C11).
REPO="${REPO:-.}"
GATES_DIR="$(cd "$(dirname "$0")" && pwd)"
SHIM_DIR="$REPO/app/src/main/assets/scripts"
SRC="$GATES_DIR/test_v4l2_camflag_sizing.c"

command -v gcc >/dev/null 2>&1 || { echo "V6-GATE-FAIL: gcc not available"; exit 1; }
[ -f "$SHIM_DIR/entropic-v4l2-shim.c" ] || { echo "V6-GATE-FAIL: shim source missing"; exit 1; }

# W8: the shim maps a fixed ring path (/tmp/entropic/cam.ring). A leftover
# VALID ring on the gate host would make the cameras ring-ready and
# false-fail scenario 1 — move it aside for the duration and restore after.
RING=/tmp/entropic/cam.ring
RING_STASH=""
if [ -e "$RING" ]; then
    RING_STASH="$(mktemp /tmp/entropic-camring.XXXXXX)"
    mv "$RING" "$RING_STASH" || { echo "V6-GATE-FAIL: cannot stash $RING"; exit 1; }
fi
BIN=$(mktemp /tmp/entropic-v6-gate.XXXXXX)
trap 'rm -f "$BIN"; if [ -n "$RING_STASH" ]; then mv "$RING_STASH" "$RING"; fi' EXIT

if ! gcc -std=c11 -O2 -Wall -Wextra -Werror -I"$SHIM_DIR" \
        -Wl,--wrap=malloc,--wrap=free \
        "$SRC" -o "$BIN" -ldl -lpthread 2>/tmp/v6-gate-build.log; then
    echo "V6-GATE-FAIL: build failed:"
    cat /tmp/v6-gate-build.log
    exit 1
fi

if ! "$BIN"; then
    exit 1
fi
