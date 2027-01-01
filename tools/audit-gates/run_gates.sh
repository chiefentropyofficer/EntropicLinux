#!/bin/sh
# EntropicLinux post-audit regression gates.
# Runs every test_*.sh and test_*.py in this directory against a checkout.
# Usage: tools/audit-gates/run_gates.sh [repo-root]   (defaults to the repo containing this file)
set -u

GATES_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO="${1:-$(cd "$GATES_DIR/../.." && pwd)}"
export REPO
cd "$REPO" || exit 1

pass=0
fail=0
failed_names=""

for t in "$GATES_DIR"/test_*.sh; do
    [ -f "$t" ] || continue
    name=$(basename "$t")
    if sh "$t" >/tmp/gate-$name.log 2>&1; then
        echo "PASS  $name"
        pass=$((pass + 1))
    else
        echo "FAIL  $name (see /tmp/gate-$name.log)"
        fail=$((fail + 1))
        failed_names="$failed_names $name"
    fi
done

for t in "$GATES_DIR"/test_*.py; do
    [ -f "$t" ] || continue
    name=$(basename "$t")
    if python3 -I "$t" >/tmp/gate-$name.log 2>&1; then
        echo "PASS  $name"
        pass=$((pass + 1))
    else
        echo "FAIL  $name (see /tmp/gate-$name.log)"
        fail=$((fail + 1))
        failed_names="$failed_names $name"
    fi
done

echo "----------------------------------------"
echo "GATES: $pass passed, $fail failed"
[ "$fail" -eq 0 ] || { echo "FAILED GATES:$failed_names"; exit 1; }
exit 0
