#!/usr/bin/env bash
set -euo pipefail

# Reproducible Android NDK build + drift verification script for EntropicLinux JNI libraries.
# Usage:
#   ./native/build-jni.sh --check          # Verify cpp/ sources and committed jniLibs/*.so against JNI_MANIFEST.sha256
#   ANDROID_NDK_HOME=... ./native/build-jni.sh --build   # Rebuild libentropic_hwc.so (arm64-v8a, API 30; libentropic_wl.so removed as dead code)
#   ./native/build-jni.sh --update-manifest              # Recompute JNI_MANIFEST.sha256 after an intentional native rebuild

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
MANIFEST="${SCRIPT_DIR}/JNI_MANIFEST.sha256"
ABI="arm64-v8a"
API_LEVEL="${ENTROPIC_NDK_API:-30}"

cmd_check() {
    (cd "${REPO_ROOT}" && sha256sum -c "${MANIFEST}")
}

cmd_update_manifest() {
    (
        cd "${REPO_ROOT}"
        sha256sum \
            app/src/main/cpp/entropic_hwc.c \
            app/src/main/jniLibs/arm64-v8a/libentropic_hwc.so \
            app/src/main/jniLibs/arm64-v8a/libbsdtar.so \
            app/src/main/jniLibs/arm64-v8a/libbusybox.so \
            app/src/main/jniLibs/arm64-v8a/libproot.so \
            app/src/main/jniLibs/arm64-v8a/libproot-loader.so \
            app/src/main/jniLibs/arm64-v8a/libuproot.so \
            > "${MANIFEST}"
    )
    echo "Updated ${MANIFEST}"
}

cmd_build() {
    local ndk="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
    if [ -z "${ndk}" ] || [ ! -d "${ndk}" ]; then
        echo "ERROR: Set ANDROID_NDK_HOME (or ANDROID_NDK_ROOT) to an Android NDK installation." >&2
        exit 1
    fi
    local toolchain="${ndk}/build/cmake/android.toolchain.cmake"
    if [ ! -f "${toolchain}" ]; then
        echo "ERROR: Missing CMake toolchain file: ${toolchain}" >&2
        exit 1
    fi
    local build_dir="${REPO_ROOT}/native/build-${ABI}"
    cmake -S "${SCRIPT_DIR}" -B "${build_dir}" \
        -DCMAKE_TOOLCHAIN_FILE="${toolchain}" \
        -DANDROID_ABI="${ABI}" \
        -DANDROID_PLATFORM="android-${API_LEVEL}" \
        -DCMAKE_BUILD_TYPE=Release
    cmake --build "${build_dir}" -j"$(nproc 2>/dev/null || echo 4)"

    install -m 0755 "${build_dir}/libentropic_hwc.so" "${REPO_ROOT}/app/src/main/jniLibs/${ABI}/libentropic_hwc.so"

    # Strip debug symbols after install: NDK release .so files in the build tree
    # carry full debug info (multiple hundred KB); the committed jniLibs artifact
    # must stay at shipping size. --strip-unneeded keeps the dynamic symbol table
    # (JNI_OnLoad + registered natives) intact.
    local strip_bin
    strip_bin="$(ls "${ndk}"/toolchains/llvm/prebuilt/*/bin/llvm-strip 2>/dev/null | head -n 1 || true)"
    if [ -n "${strip_bin}" ]; then
        "${strip_bin}" --strip-unneeded "${REPO_ROOT}/app/src/main/jniLibs/${ABI}/libentropic_hwc.so"
    else
        echo "WARN: llvm-strip not found under ${ndk}; installed .so is unstripped." >&2
    fi

    echo "Built and installed libentropic_hwc.so into app/src/main/jniLibs/${ABI}/ ($(stat -c%s "${REPO_ROOT}/app/src/main/jniLibs/${ABI}/libentropic_hwc.so") bytes, stripped)"
    echo "Run './native/build-jni.sh --update-manifest' to record updated SHA-256 digests."
}

case "${1:---check}" in
    --check) cmd_check ;;
    --build) cmd_build ;;
    --update-manifest) cmd_update_manifest ;;
    *)
        echo "Usage: $0 [--check | --build | --update-manifest]" >&2
        exit 2
        ;;
esac
