#!/bin/sh
# Gate for the SUSE-lane distro hooks (V9/V13 + ZYPP pin):
#   (1) entropic_datum_deps must be gated on an rpm -q presence check — no
#       zypper round-trip when the packages are already installed (V9; TW is
#       rolling, this ran on every session start and deploy otherwise),
#   (2) the zypper transaction must run with ZYPP_SINGLE_RPMTRANS=0 in its
#       environment even when entropic_distro_prepare did not run first
#       (the beautify phase calls the hook bare),
#   (3) the TW install set includes libvulkan1 (V13, parity with Leap) and
#       the Xvfb package name xorg-x11-server-Xvfb (the SUSE rename).
REPO="${REPO:-.}"
for h in opensuse_leap opensuse_tumbleweed; do
    [ -f "$REPO/app/src/main/assets/scripts/distro-hooks/$h.sh" ] || {
        echo "SUSE-GATE-FAIL: hook missing: $h.sh"; exit 1; }
done

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/bin"

# rpm stub (W5: package-aware): -q exits per STUB_ALL_PRESENT AND logs the
# queried package name, so the gate can verify the presence check covers
# exactly the install set — a hook whose check queries a subset of (or an
# unrelated proxy for) what it installs passes the skip case but fails the
# set-equality assertion below.
cat > "$WORK/bin/rpm" <<'EOF'
#!/bin/sh
prev=""
for a in "$@"; do prev="$a"; done
case " $* " in
    *" -q "*)
        echo "q ${prev}" >> "$RPM_LOG"
        if [ -n "$STUB_ALL_PRESENT" ]; then exit 0; else exit 1; fi ;;
    *) exit 0 ;;
esac
EOF
chmod +x "$WORK/bin/rpm"

# zypper stub: record the invocation plus the transaction-mode pin state.
cat > "$WORK/bin/zypper" <<'EOF'
#!/bin/sh
echo "zypper $* ZYPP_SINGLE_RPMTRANS=${ZYPP_SINGLE_RPMTRANS:-unset}" >> "$STUB_LOG"
exit 0
EOF
chmod +x "$WORK/bin/zypper"

export STUB_LOG="$WORK/zypper.log"
export RPM_LOG="$WORK/rpm-query.log"
export STUB_ALL_PRESENT=
export PATH="$WORK/bin:$PATH"
export HOME="$WORK/home"
mkdir -p "$HOME"

run_deps() {
    ( . "$REPO/app/src/main/assets/scripts/distro-hooks/$1.sh" 2>/dev/null; entropic_datum_deps 2>/dev/null ) >/dev/null 2>&1
}

for h in opensuse_leap opensuse_tumbleweed; do
    # Case 1: everything installed -> NO zypper invocation at all (V9). The
    # presence check runs to completion (no early return on success), so its
    # full query set lands in RPM_LOG — captured for the set check below.
    STUB_ALL_PRESENT=1
    : > "$STUB_LOG"
    : > "$RPM_LOG"
    run_deps "$h"
    if [ -s "$STUB_LOG" ]; then
        echo "SUSE-GATE-FAIL: $h: zypper invoked even though all deps installed:"
        cat "$STUB_LOG"
        exit 1
    fi
    q_set="$(sort -u "$RPM_LOG" | awk '{print $2}' | sort -u)"

    # Case 2: missing -> install runs, pinned, with the right package set.
    STUB_ALL_PRESENT=
    : > "$STUB_LOG"
    run_deps "$h"
    grep -q "install" "$STUB_LOG" || {
        echo "SUSE-GATE-FAIL: $h: no zypper install when deps missing"; exit 1; }
    grep -q "ZYPP_SINGLE_RPMTRANS=0" "$STUB_LOG" || {
        echo "SUSE-GATE-FAIL: $h: zypper ran without the ZYPP_SINGLE_RPMTRANS=0 pin:"; cat "$STUB_LOG"; exit 1; }
    grep -q "xorg-x11-server-Xvfb" "$STUB_LOG" || {
        echo "SUSE-GATE-FAIL: $h: Xvfb package name regressed (xorg-x11-server-Xvfb missing)"; exit 1; }

    # W5: the presence check must cover EXACTLY the install set. A check
    # querying a strict subset would pass case 1 while a missing package in
    # the gap never gets reinstalled; a check querying something the install
    # never provides reinstalls on every boot.
    i_set="$(sed -n 's/^zypper --non-interactive install --no-recommends //p' "$STUB_LOG" \
             | sed 's/ ZYPP_SINGLE_RPMTRANS=.*//' | tr ' ' '\n' | sort -u)"
    if [ -z "$q_set" ]; then
        echo "SUSE-GATE-FAIL: $h: presence check never ran (no rpm -q captured)"; exit 1
    fi
    printf '%s\n' "$q_set" > "$WORK/q.set"
    printf '%s\n' "$i_set" > "$WORK/i.set"
    if ! cmp -s "$WORK/q.set" "$WORK/i.set"; then
        echo "SUSE-GATE-FAIL: $h: presence-check set != install set (minus = checked-only, plus = install-only):"
        diff "$WORK/q.set" "$WORK/i.set"
        exit 1
    fi
done

# V13: the TW set must carry libvulkan1 (parity with the Leap set).
STUB_ALL_PRESENT=
: > "$STUB_LOG"
run_deps opensuse_tumbleweed
grep -q "libvulkan1" "$STUB_LOG" || {
    echo "SUSE-GATE-FAIL: opensuse_tumbleweed: libvulkan1 missing from the install set"; exit 1; }

echo "SUSE OK: rpm -q presence gate + ZYPP pin + Xvfb/libvulkan1 package sets verified on both SUSE hooks"
