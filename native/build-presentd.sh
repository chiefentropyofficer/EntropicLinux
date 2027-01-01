#!/usr/bin/env bash
# Reproducible static aarch64-linux-musl builder for entropic-wl-presentd (Part C §7).
# Zero dynamic libraries; runs identically across all 18 glibc and musl PRoot guest distros.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SRC="$REPO_ROOT/app/src/main/assets/scripts/entropic-wl-presentd.c"
INC="$REPO_ROOT/datum/generated/include"
OUT_BIN="$REPO_ROOT/datum/generated/bin/entropic-wl-presentd"
OUT_SHA="$REPO_ROOT/datum/generated/bin/entropic-wl-presentd.sha256"
MUSL_VER="${MUSL_VER:-1.2.5}"
# N16: isolated default sysroot — this script rm -rf's its prefix when
# bootstrapping, so it must NOT share /tmp/musl-aarch64 with build-x11-shell.sh
# (concurrent runs used to clobber each other's sysroot). An explicit
# MUSL_AARCH64_PREFIX override still wins.
MUSL_PREFIX="${MUSL_AARCH64_PREFIX:-/tmp/musl-aarch64-presentd}"

if [ "${1:-}" = "--check" ]; then
    test -x "$OUT_BIN"
    file "$OUT_BIN" | grep -q "ARM aarch64"
    file "$OUT_BIN" | grep -q "statically linked"
    if readelf -d "$OUT_BIN" 2>/dev/null | grep -q "NEEDED"; then
        echo "FAIL: $OUT_BIN has dynamic NEEDED entries!" >&2
        exit 1
    fi
    (cd "$(dirname "$OUT_BIN")" && sha256sum -c "$(basename "$OUT_SHA")")
    echo "PRESENTD_STATIC_CHECK OK: $(file "$OUT_BIN")"
    exit 0
fi

# 1. Ensure generated DATUM headers exist
if [ ! -f "$INC/datum_tokens.h" ] || [ ! -f "$INC/datum_fonts.h" ]; then
    python3 "$REPO_ROOT/datum/compile_datum.py"
fi

# 2. Preflight tool checks & resolve aarch64-linux-musl compiler
for _tool in file readelf; do
    command -v "$_tool" >/dev/null 2>&1 || { echo "ERROR: required tool '$_tool' not found in PATH" >&2; exit 1; }
done
CC_CMD=""
if command -v aarch64-linux-musl-gcc >/dev/null 2>&1; then
    CC_CMD="aarch64-linux-musl-gcc"
else
    command -v aarch64-linux-gnu-gcc >/dev/null 2>&1 || { echo "ERROR: neither aarch64-linux-musl-gcc nor aarch64-linux-gnu-gcc found in PATH" >&2; exit 1; }
    if [ ! -x "$MUSL_PREFIX/bin/musl-gcc" ] || [ ! -f "$MUSL_PREFIX/lib/libc.a" ]; then
        echo "[presentd] Bootstrapping aarch64-linux-musl ${MUSL_VER} static sysroot in ${MUSL_PREFIX}..."
        WORK="$(mktemp -d "${TMPDIR:-/tmp}/musl-build-${MUSL_VER}.XXXXXX")"
        trap 'rm -rf "$WORK"' EXIT
        rm -rf "$MUSL_PREFIX"
        curl -fsSL "https://musl.libc.org/releases/musl-${MUSL_VER}.tar.gz" -o "$WORK/musl.tar.gz"
        if [ "$MUSL_VER" = "1.2.5" ]; then
            echo "a9a118bbe84d8764da0ea0d28b3ab3fae8477fc7e4085d90102b8596fc7c75e4  $WORK/musl.tar.gz" | sha256sum -c -
        fi
        tar -xzf "$WORK/musl.tar.gz" -C "$WORK"
        (
            cd "$WORK/musl-${MUSL_VER}"
            CC=aarch64-linux-gnu-gcc \
            CROSS_COMPILE=aarch64-linux-gnu- \
            ./configure --target=aarch64-linux-musl --prefix="$MUSL_PREFIX" --disable-shared >/dev/null
            make -j"$(nproc)" >/dev/null
            make install >/dev/null
        )
        # Ensure musl-gcc invokes aarch64-linux-gnu-gcc rather than host gcc
        sed -i 's/\${REALGCC:-gcc}/${REALGCC:-aarch64-linux-gnu-gcc}/g' "$MUSL_PREFIX/bin/musl-gcc"
        rm -rf "$WORK"
    fi
    CC_CMD="$MUSL_PREFIX/bin/musl-gcc"
fi

mkdir -p "$(dirname "$OUT_BIN")"
echo "[presentd] Building static aarch64-linux-musl entropic-wl-presentd via $CC_CMD..."
"$CC_CMD" -std=c11 -O2 -Wall -Wextra -Werror -static \
    -I"$INC" \
    "$SRC" \
    -o "${OUT_BIN}.tmp" \
    -lm -lpthread

if command -v aarch64-linux-gnu-strip >/dev/null 2>&1; then
    aarch64-linux-gnu-strip --strip-unneeded "${OUT_BIN}.tmp"
fi
mv -f "${OUT_BIN}.tmp" "$OUT_BIN"
chmod 0755 "$OUT_BIN"
(cd "$(dirname "$OUT_BIN")" && sha256sum "$(basename "$OUT_BIN")" > "$(basename "$OUT_SHA")")

file "$OUT_BIN"
ls -lh "$OUT_BIN"
if readelf -d "$OUT_BIN" 2>/dev/null | grep -q "NEEDED"; then
    echo "FAIL: dynamic dependencies leaked into static binary!" >&2
    exit 1
fi
echo "[presentd] Built static aarch64-linux-musl binary cleanly -> $OUT_BIN"
