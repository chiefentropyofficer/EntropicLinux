#!/bin/sh
# Gate: functional C unit tests for the post-audit display/native fixes.
# Compiles the REAL production TUs on the host and exercises:
#   - N6: hwc_flush_part_locked / hwc_send_msg_locked split-write framing
#     (entropic_hwc.c with stub Android/Vulkan headers, send() interposed)
#   - D9: wl_flush_tx SCM_RIGHTS fd-offset accounting under partial writes
#     (entropic-wl-presentd.c, sendmsg()/send() interposed)
#   - N2 (structural): both `remain <= 0` early-return paths in the v4l2 shim
#     poll() free the heap scratch buffer before returning.
REPO="${REPO:-.}"
GATES="$(cd "$(dirname "$0")" && pwd)"
CC="${CC:-gcc}"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

# --- N6: host-compile the unmodified production TU with stub headers ---
"$CC" -std=c11 -O2 -Wall -Wextra -Wno-unused-parameter \
    -I"$GATES/hwc_stubs" -I"$REPO/app/src/main/cpp" \
    "$GATES/test_n6_hwc_partial_send.c" "$GATES/hwc_stubs/stub_android.c" \
    -o "$WORK/n6test" -Wl,--wrap=send -lpthread -ldl -lm \
    || { echo "N6-GATE-FAIL: unit test compile failed"; exit 1; }
"$WORK/n6test" || { echo "N6-GATE-FAIL: unit test run failed"; exit 1; }

# --- D9: host-compile the unmodified wl-presentd TU (pure POSIX) ---
"$CC" -std=c11 -O2 -Wall -Wextra -Werror \
    -I"$REPO/app/src/main/assets/scripts" -I"$REPO/datum/generated/include" \
    "$GATES/test_d9_wl_flush_tx.c" \
    -o "$WORK/d9test" -Wl,--wrap=sendmsg -Wl,--wrap=send -lpthread -lm \
    || { echo "D9-GATE-FAIL: unit test compile failed"; exit 1; }
"$WORK/d9test" || { echo "D9-GATE-FAIL: unit test run failed"; exit 1; }

# --- R7: registered-range SIGBUS pool recovery, on the same production TU ---
# (The negative-control child dies of SIGBUS by design — suppress core dumps
# so a gate run never litters the checkout.)
ulimit -c 0 2>/dev/null || true
"$CC" -std=c11 -O2 -Wall -Wextra -Werror \
    -I"$REPO/app/src/main/assets/scripts" -I"$REPO/datum/generated/include" \
    "$GATES/test_r7_sigbus_pool_recovery.c" \
    -o "$WORK/r7test" -lpthread -lm \
    || { echo "R7-GATE-FAIL: unit test compile failed"; exit 1; }
"$WORK/r7test" || { echo "R7-GATE-FAIL: unit test run failed"; exit 1; }

# --- N9: tx-token graveyard lifetime, under ASan+UBSan when available ---
SAN_FLAGS="-fsanitize=address,undefined -fno-omit-frame-pointer"
if ! echo 'int main(void){return 0;}' | "$CC" -x c - -fsanitize=address,undefined -o "$WORK/sanprobe" >/dev/null 2>&1; then
    echo "N9-NOTE: ASan/UBSan unavailable on this toolchain; running without (assertions still enforce the contract)"
    SAN_FLAGS=""
fi
"$CC" -std=c11 -O1 -g -Wall -Wextra -Wno-unused-parameter $SAN_FLAGS \
    -I"$GATES/hwc_stubs" -I"$REPO/app/src/main/cpp" \
    "$GATES/test_n9_tx_token_graveyard.c" "$GATES/hwc_stubs/stub_android.c" \
    -o "$WORK/n9test" -lpthread -ldl -lm \
    || { echo "N9-GATE-FAIL: unit test compile failed"; exit 1; }
"$WORK/n9test" || { echo "N9-GATE-FAIL: unit test run failed"; exit 1; }

# --- N2 (structural): every `remain <= 0` early return frees the scratch buffer ---
V4L2="$REPO/app/src/main/assets/scripts/entropic-v4l2-shim.c"
bad=$(awk '
    /remain <= 0/ { inblk = 1; freed = 0; depth = 0 }
    inblk {
        if ($0 ~ /free\(scratch\)/) freed = 1
        n = gsub(/\{/, "{"); depth += n
        n = gsub(/\}/, "}"); depth -= n
        if ($0 ~ /return 0;/) {
            if (!freed) { print NR": return 0 without free(scratch)" }
            inblk = 0
        } else if (depth <= 0 && NR > 1 && $0 ~ /\}/) {
            inblk = 0
        }
    }' "$V4L2")
if [ -n "$bad" ]; then
    echo "N2-GATE-FAIL: early-return path leaks the heap scratch buffer:"
    echo "$bad"
    exit 1
fi
nfree=$(grep -c 'if (heap_alloc) free(scratch);' "$V4L2")
[ "$nfree" -ge 4 ] || {
    echo "N2-GATE-FAIL: expected >= 4 guarded frees (2 fixed early returns + 2 loop-exit paths), found $nfree"
    exit 1
}

echo "C unit gates OK: N6 hwc split-write framing, D9 wl_flush_tx fd offsets, N2 scratch free, R7 SIGBUS pool recovery"
