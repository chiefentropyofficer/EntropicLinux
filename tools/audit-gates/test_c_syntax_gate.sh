#!/bin/sh
# Gate C-SYN (R6-1/R6-2): every host-checkable C unit in assets/scripts must pass
# `gcc -fsyntax-only`.
#
# The r5 B6/B3 fixes referenced identifiers (VK_NULL_HANDLE, VK_ERROR_OUT_OF_HOST_MEMORY,
# VK_ERROR_INITIALIZATION_FAILED) that no audit gate compiled. These units build on-device
# with plain `gcc ... 2>/dev/null` (stderr discarded), so the broken compiles failed
# silently and the hardened fail-closed paths never shipped. This gate makes that class
# impossible to reintroduce: a syntax error in any host-checkable unit now fails CI.
#
# Coverage:
#  - cube-bench, egl-present, render-probe, shm-shim, v4l2-shim, vk-vram-layer are fully
#    self-contained (own ABI blocks, no external headers).
#  - wl-presentd and x11-shell additionally include the committed generated datum headers
#    (datum_tokens.h / datum_fonts.h) — passed via -I datum/generated/include.
#  - entropic-presentd.c requires guest X11/Xdamage headers that a plain host never has;
#    it is compiled only inside the guest and is excluded here.
set -u
REPO="${REPO:-.}"
SCRIPTS="$REPO/app/src/main/assets/scripts"
[ -f "$SCRIPTS/entropic-cube-bench.c" ] || { echo "C-SYN-GATE-FAIL: missing $SCRIPTS"; exit 1; }

command -v gcc >/dev/null 2>&1 || { echo "C-SYN-GATE-FAIL: gcc not available"; exit 1; }

fails=0
checked=0
for f in "$SCRIPTS"/*.c; do
    [ -f "$f" ] || continue
    base=$(basename "$f")
    [ "$base" = "entropic-presentd.c" ] && continue # guest-only X11/Xdamage headers

    checked=$((checked + 1))
    inc=""
    case "$base" in
        entropic-wl-presentd.c|entropic-x11-shell.c)
            inc="-I$REPO/datum/generated/include"
            ;;
    esac
    if ! gcc -fsyntax-only $inc "$f" 2>/tmp/gate-c-syntax.log; then
        echo "C-SYN-GATE-FAIL: $base does not compile (gcc -fsyntax-only $inc):"
        head -5 /tmp/gate-c-syntax.log
        fails=$((fails + 1))
    fi
done

# Guard against the gate silently checking nothing (renamed/moved scripts dir).
if [ "$checked" -lt 8 ]; then
    echo "C-SYN-GATE-FAIL: expected >= 8 host-checkable C units, found $checked"
    exit 1
fi
[ "$fails" -eq 0 ] || exit 1
echo "C-SYN OK: $checked host-checkable C units pass gcc -fsyntax-only"
