#!/bin/sh
# Gate S6 (V10/V11-hardened): every apt-based distro hook must
#   (1) NOT invoke apt-get at all when the DATUM lane packages are installed,
#   (2) still install when they are missing, and
#   (3) still install when packages are in the removed-but-configured (rc)
#       state — the case where the old `dpkg -s` idiom wrongly reported
#       "installed" and skipped the reinstall forever.
# The sweep covers ALL apt hooks, not just debian_trixie (V11), and the
# dpkg-query stub honors -f='${Status}' (V10): a hook that drops the -f
# argument or lets the shell expand it gets NO installed status out of the
# stub and fails case (1).
REPO="${REPO:-.}"
HOOKS="debian_trixie devuan_excalibur ubuntu_lts debian_testing kali_arm64 ubuntu_rolling parrot_arm64 elementary_pantheon pop_cosmic"

for h in $HOOKS; do
    [ -f "$REPO/app/src/main/assets/scripts/distro-hooks/$h.sh" ] || {
        echo "S6-GATE-FAIL: hook missing: $h.sh"; exit 1; }
done

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/bin"

# dpkg stub: models the rc-state trap that made `dpkg -s` wrong — real dpkg
# -s exits 0 for removed-but-configured packages too.
cat > "$WORK/bin/dpkg" <<'EOF'
#!/bin/sh
case " $* " in
    *" -s "*)
        if [ -n "$STUB_ALL_INSTALLED" ] || [ -n "$STUB_RC_STATE" ]; then exit 0; else exit 1; fi ;;
    *) exit 0 ;;
esac
EOF
chmod +x "$WORK/bin/dpkg"

# dpkg-query stub (V10, W5-faithful): -W/--show reports a Status line ONLY
# when the caller asked for it with -f='${Status}' (single-arg or
# `-f '${Status}'` form) and prints ONE line per queried package, like real
# dpkg-query — so a correct batched single query (grep -c == N) behaves
# exactly as on a real system. Any status query without a correct -f exits 1
# with no output — the gate still catches dropped/unexpanded -f mutations.
cat > "$WORK/bin/dpkg-query" <<'EOF'
#!/bin/sh
fstat=0
prev=""
npkg=0
for a in "$@"; do
    if [ "$prev" = "-f" ]; then
        [ "$a" = '${Status}' ] && fstat=1
    else
        case "$a" in -*) ;; *) npkg=$((npkg + 1)) ;; esac
    fi
    [ "$a" = '-f=${Status}' ] && fstat=1
    prev="$a"
done
case " $* " in
    *" -W "*|*" --show "*)
        if [ "$fstat" != "1" ]; then
            echo "dpkg-query-stub: status query without a correct -f='\${Status}' argument" >&2
            exit 1
        fi
        i=0
        while [ "$i" -lt "$npkg" ]; do
            if [ -n "$STUB_ALL_INSTALLED" ]; then
                printf 'install ok installed\n'
            else
                printf 'deinstall ok config-files\n'
            fi
            i=$((i + 1))
        done
        exit 0 ;;
    *) exit 0 ;;
esac
EOF
chmod +x "$WORK/bin/dpkg-query"

# Stub apt-get: record every invocation.
cat > "$WORK/bin/apt-get" <<'EOF'
#!/bin/sh
echo "apt-get $*" >> "$STUB_LOG"
exit 0
EOF
chmod +x "$WORK/bin/apt-get"
export STUB_LOG="$WORK/apt.log"
export STUB_ALL_INSTALLED=
export STUB_RC_STATE=
export PATH="$WORK/bin:$PATH"
export DEBIAN_FRONTEND=noninteractive
export HOME="$WORK/home"
mkdir -p "$HOME"

run_deps() {
    ( . "$REPO/app/src/main/assets/scripts/distro-hooks/$1.sh" 2>/dev/null; entropic_datum_deps 2>/dev/null ) >/dev/null 2>&1
}

for h in $HOOKS; do
    # Case 1: all installed -> NO apt-get invocation at all
    STUB_ALL_INSTALLED=1
    STUB_RC_STATE=
    : > "$STUB_LOG"
    run_deps "$h"
    if [ -s "$STUB_LOG" ]; then
        echo "S6-GATE-FAIL: $h: apt-get invoked even though all deps installed:"
        cat "$STUB_LOG"
        exit 1
    fi

    # Case 2: packages missing -> install must run
    STUB_ALL_INSTALLED=
    STUB_RC_STATE=
    : > "$STUB_LOG"
    run_deps "$h"
    grep -q "install" "$STUB_LOG" || {
        echo "S6-GATE-FAIL: $h: no apt-get install when deps missing"; exit 1; }

    # Case 3: rc-state (removed-but-configured) -> install MUST run; a
    # regression to `dpkg -s` sees exit 0 here and wrongly skips.
    STUB_ALL_INSTALLED=
    STUB_RC_STATE=1
    : > "$STUB_LOG"
    run_deps "$h"
    grep -q "install" "$STUB_LOG" || {
        echo "S6-GATE-FAIL: $h: no apt-get install for rc-state packages (dpkg -s regression?)"
        exit 1; }
done

echo "S6 OK: all 9 apt hooks skip apt-get when installed; install path intact; rc-state reinstall intact; -f idiom verified"
