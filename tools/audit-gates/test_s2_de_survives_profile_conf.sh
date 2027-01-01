#!/bin/sh
# Gate S2: the per-launch ENTROPIC_DE passed by Kotlin must survive the sourcing of
# /etc/entropic/profile.conf in entropic-session-entry.sh (snapshot-restore pattern,
# identical to the pre-existing ENTROPIC_GUI_TIER / GUI_WM_SAFE handling).
REPO="${REPO:-.}"
SE="$REPO/app/src/main/assets/scripts/entropic-session-entry.sh"
[ -f "$SE" ] || { echo "S2-GATE-FAIL: missing $SE"; exit 1; }

# --- Structural: a snapshot of ENTROPIC_DE is taken before the sourcing and restored after ---
snap_line=$(grep -nE '_ENTROPIC_DE_SAVED=|^_ENV_DE=' "$SE" | head -1 | cut -d: -f1)
[ -n "$snap_line" ] || { echo "S2-GATE-FAIL: no ENTROPIC_DE snapshot variable found in session-entry"; exit 1; }
source_line=$(grep -n '/etc/entropic/profile\.conf' "$SE" | head -1 | cut -d: -f1)
[ -n "$source_line" ] || { echo "S2-GATE-FAIL: session-entry never sources /etc/entropic/profile.conf"; exit 1; }
restore_line=$(grep -nF 'export ENTROPIC_DE="$_ENV_DE"' "$SE" | head -1 | cut -d: -f1)
[ -n "$restore_line" ] || restore_line=$(grep -nF 'ENTROPIC_DE="${_ENTROPIC_DE_SAVED:-' "$SE" | head -1 | cut -d: -f1)
[ -n "$restore_line" ] || restore_line=$(awk -v s="$source_line" 'NR>s && /ENTROPIC_DE=/ && /_ENV_DE|_ENTROPIC_DE_SAVED/ {print NR; exit}' "$SE")
[ -n "$restore_line" ] || { echo "S2-GATE-FAIL: no ENTROPIC_DE restore after sourcing (snap=$snap_line src=$source_line)"; exit 1; }
[ "$snap_line" -lt "$source_line" ] || { echo "S2-GATE-FAIL: snapshot (line $snap_line) must precede sourcing (line $source_line)"; exit 1; }
[ "$restore_line" -gt "$source_line" ] || { echo "S2-GATE-FAIL: restore (line $restore_line) must follow sourcing (line $source_line)"; exit 1; }

# --- Functional: run the actual block against a fake rootfs profile ---
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/rootfs/etc/entropic"
cat > "$WORK/rootfs/etc/entropic/profile.conf" <<'EOF'
ENTROPIC_DE="lxqt"
ENTROPIC_GUI_TIER="thin"
GUI_WM_SAFE="1"
EOF

start=$((snap_line - 2)); [ "$start" -ge 1 ] || start=1
end=$((restore_line + 2))
{
    printf 'set -u\n'
    printf 'export ENTROPIC_DE="xfce"\n'
    printf 'export ENTROPIC_GUI_TIER="fat"\n'
    printf 'export GUI_WM_SAFE="0"\n'
    sed -n "${start},${end}p" "$SE" | sed "s#/etc/entropic/profile.conf#$WORK/rootfs/etc/entropic/profile.conf#g"
    printf 'printf "RESULT_DE=%%s\\n" "$ENTROPIC_DE"\n'
    printf 'printf "RESULT_TIER=%%s\\n" "$ENTROPIC_GUI_TIER"\n'
} > "$WORK/block.sh"

OUT=$(sh "$WORK/block.sh" 2>/dev/null | grep RESULT || true)
echo "$OUT" | grep -q "RESULT_DE=xfce" || {
    echo "S2-GATE-FAIL: ENTROPIC_DE did not survive profile.conf sourcing (output: $OUT)"
    exit 1
}
echo "S2 OK: ENTROPIC_DE survives /etc/entropic/profile.conf sourcing ($OUT)"
