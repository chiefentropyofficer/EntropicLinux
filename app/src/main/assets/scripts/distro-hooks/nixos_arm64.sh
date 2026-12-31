#!/bin/sh
# Bespoke Hook: NixOS 26.05 ARM64 (single-user sandbox-free Nix store for rootless PRoot)

distro_post_deploy_beautify() {
    entropic_datum_deps
    mkdir -p /etc/nix 2>/dev/null || true
    cat << 'EOFNIX' > /etc/nix/nix.conf
sandbox = false
filter-syscalls = false
build-users-group =
experimental-features = nix-command flakes
EOFNIX
}

entropic_distro_prepare() {
    export ENTROPIC_DISTRO_HOOK="nixos_arm64"
    export NIX_REMOTE="local"
    export NO_AT_BRIDGE=1
}

entropic_datum_deps() {
    if command -v nix >/dev/null 2>&1; then
        nix profile install nixpkgs#alsa-utils nixpkgs#dbus nixpkgs#wayland nixpkgs#xwayland 2>/dev/null || true
    fi
}
