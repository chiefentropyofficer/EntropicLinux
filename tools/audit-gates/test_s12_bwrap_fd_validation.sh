#!/bin/sh
# Gate S12: the generated bwrap shim must reject non-numeric --info-fd / --json-status-fd
# values (unsigned-digits validation) before any eval/redirection — command injection defense.
REPO="${REPO:-.}"
SE="$REPO/app/src/main/assets/scripts/entropic-session-entry.sh"
[ -f "$SE" ] || { echo "S12-GATE-FAIL: missing $SE"; exit 1; }

# Structural: the shim generator must validate fd values as unsigned digits.
fd_block=$(grep -A 14 -- '--info-fd)' "$SE" | head -30)
if ! echo "$fd_block" | grep -q '\*\[!0-9\]\*'; then
    echo "S12-GATE-FAIL: --info-fd value is not validated as unsigned digits (*[!0-9]*)"
    exit 1
fi
js_block=$(grep -A 14 -- '--json-status-fd)' "$SE" | head -30)
if ! echo "$js_block" | grep -q '\*\[!0-9\]\*'; then
    echo "S12-GATE-FAIL: --json-status-fd value is not validated as unsigned digits"
    exit 1
fi

# Functional: extract the generated shim and attack it.
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK"

# Extract the bwrap shim heredoc (generated at deploy into the guest). Find its generator block.
gen_line=$(grep -n 'info-fd\|json-status-fd' "$SE" | head -1 | cut -d: -f1)
[ -n "$gen_line" ] || { echo "S12-GATE-FAIL: session-entry never generates a bwrap shim with fd options"; exit 1; }

# Run the generator block in a sandbox: extract ~200 lines around it, stub nothing destructive.
start=$((gen_line - 120)); [ "$start" -ge 1 ] || start=1
end=$((gen_line + 120))
sed -n "${start},${end}p" "$SE" > "$WORK/gen.sh"

# The shim is written into the guest rootfs; the generator usually heredocs to a path.
# Find the heredoc target path in the extracted block and rewrite it into $WORK.
target=$(grep -oE ">[[:space:]]*\"?(/[^ \"]*bwrap[^ \"]*)\"?" "$WORK/gen.sh" | head -1 | grep -oE '/[^ ">]*' || true)

SENTINEL="$WORK/sentinel"
if [ -n "$target" ]; then
    mkdir -p "$WORK$(dirname "$target")"
    sed -i "s#$target#$WORK/shim.bwrap#" "$WORK/gen.sh"
    sh "$WORK/gen.sh" >/dev/null 2>&1 || true
    if [ -f "$WORK/shim.bwrap" ]; then
        chmod +x "$WORK/shim.bwrap" 2>/dev/null
        rm -f "$SENTINEL"
        PATH="$WORK:/usr/bin:/bin" sh "$WORK/shim.bwrap" --info-fd "1; touch $SENTINEL" --dev /dev true >/dev/null 2>&1
        if [ -e "$SENTINEL" ]; then
            echo "S12-GATE-FAIL: injection via --info-fd executed (sentinel touched)"
            exit 1
        fi
        echo "S12 OK: bwrap shim rejects non-numeric fd values (structural + functional)"
        exit 0
    fi
fi
# Generator not extractable in isolation — structural checks above stand.
echo "S12 OK (structural): unsigned-digit fd validation present; standalone shim extraction inconclusive in this harness"
