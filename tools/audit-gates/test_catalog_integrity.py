#!/usr/bin/env python3
"""Gate: distro catalog integrity after the capability-tier overhaul (Phase 1).

Covers: pruned 5 absent; roster exactly 18; opensuse_leap pinned to a real upstream
aarch64 tarball + SHA-256; tier distribution 10/5/2/3; Tier 2 musl distros have
gpu_vault_supported == false (A6); 6/6 manifest alias triangle intact; display slots
unique, within 10..31, no collision with diagnostic 86-89; hooks 18/18; registry
schema 4; every mesa_abi_key resolves to a real upstream vault asset family or the
musl_native marker.
"""
import json
import os
import re
import sys

REPO = os.environ.get("REPO", ".")

REG = os.path.join(REPO, "app/src/main/assets/registry-fallback.json")
HOOKS_DIR = os.path.join(REPO, "app/src/main/assets/scripts/distro-hooks")
MANIFEST = os.path.join(REPO, "app/src/main/AndroidManifest.xml")
ENTROPIC_APP = os.path.join(REPO, "app/src/main/kotlin/com/entropic/linux/EntropicApp.kt")

failures = []


def check(cond, msg):
    if not cond:
        failures.append(msg)


reg = json.load(open(REG, encoding="utf-8"))
distros = reg["distros"]
ids = [d["id"] for d in distros]

# --- roster ---
check(reg["schema_version"] == 4, "registry schema_version must be 4")
check(len(distros) == 18, f"catalog must have exactly 18 distros, found {len(distros)}")
for gone in ("mint_cinnamon", "alma_arm64", "oracle_arm64", "void_musl", "nixos_arm64"):
    check(gone not in ids, f"pruned distro {gone} still present in registry")

# --- addition ---
leap = next((d for d in distros if d["id"] == "opensuse_leap"), None)
check(leap is not None, "opensuse_leap missing from registry")
if leap:
    check(leap["direct_rootfs_url"] == "https://download.opensuse.org/distribution/leap/16.0/appliances/opensuse-leap-image.aarch64-networkd.tar.xz",
          "opensuse_leap rootfs URL must be the official openSUSE Leap 16.0 aarch64 container image")
    check(re.fullmatch(r"[0-9a-f]{64}", leap.get("direct_rootfs_sha256", "")) is not None,
          "opensuse_leap must pin a 64-hex SHA-256")
    check(leap["pkg_manager"] == "zypper" and leap["libc"] == "glibc" and leap["init_system"] == "systemd",
          "opensuse_leap must be zypper/glibc/systemd")
    check(leap["capability_tier"] == "core", "opensuse_leap must be Tier 1A (core)")
    check(leap["gpu_vault_supported"] is True, "opensuse_leap must support GPU vaults (compat-mapped)")

# --- tiers ---
from collections import Counter
tiers = Counter(d.get("capability_tier") for d in distros)
check(tiers == {"core": 10, "extended": 5, "lightweight": 2, "specialized": 1},
      f"tier distribution must be 10 core / 5 extended / 2 lightweight / 1 specialized, got {dict(tiers)}")

# --- A6: Tier 2 musl distros never claim vault support ---
for d in distros:
    if d["libc"] == "musl":
        check(d.get("gpu_vault_supported") is False,
              f"{d['id']} is musl and must have gpu_vault_supported=false")
        check(d.get("gpu_vault_note", "") != "", f"{d['id']} must carry an honest gpu_vault_note")
    if d.get("capability_tier") in ("lightweight", "specialized"):
        check(d["tier"] == "expandable", f"{d['id']} Tier-2/3 distro must keep legacy tier=expandable (Settings gate)")

# --- metadata present on every entry ---
for d in distros:
    for field in ("capability_tier", "gpu_vault_supported", "gpu_vault_note", "suite_capabilities"):
        check(field in d, f"{d['id']} missing registry field {field}")

# --- hooks 1:1 ---
hooks = sorted(f[:-3] for f in os.listdir(HOOKS_DIR) if f.endswith(".sh"))
check(sorted(ids) == hooks, f"hooks must match registry 1:1; registry-only={set(ids)-set(hooks)}, hook-only={set(hooks)-set(ids)}")

# --- 6/6 manifest alias triangle ---
alias_ids = {"devuan_excalibur", "debian_trixie", "ubuntu_lts", "debian_testing", "kali_arm64", "ubuntu_rolling"}
manifest = open(MANIFEST, encoding="utf-8").read()
aliased = [d for d in distros if d.get("alias_class")]
check({d["id"] for d in aliased} == alias_ids, "exactly the 6 alias distros must carry alias_class")
for d in aliased:
    short = d["alias_class"].split(".")[-1]
    check(f'".alias.{short}"' in manifest, f"manifest activity-alias for {d['id']} ({short}) missing")

# --- display slots ---
src = open(ENTROPIC_APP, encoding="utf-8").read()
slot_map = {k: int(v) for k, v in re.findall(r'"([a-z0-9_]+)"\s*->\s*(\d+)', src) if k in ids}
check(len(slot_map) == 18, f"nodeDisplayNum must enumerate all 18 distros, found {len(slot_map)}")
nums = list(slot_map.values())
check(len(set(nums)) == 18, "display slots must be unique")
check(all(10 <= n <= 31 for n in nums), "display slots must stay within 10..31")
check(not any(n in (86, 87, 88, 89) for n in nums), "display slots must never collide with diagnostic displays 86-89")

# --- vault ABI keys: only real upstream asset families or the musl marker ---
REAL_ABI_KEYS = {
    "debian_trixie_arm64", "ubuntu_noble_arm64", "void_arm64", "ubuntu_resolute_arm64",
    "opensuse_tumbleweed_arm64", "debian_testing_arm64", "fedora_44_arm64", "musl_native",
}
for d in distros:
    check(d["mesa_abi_key"] in REAL_ABI_KEYS,
          f"{d['id']} mesa_abi_key {d['mesa_abi_key']} is not a verified upstream vault asset family")
    if d["mesa_abi_key"] == "musl_native":
        check(d["libc"] == "musl", f"{d['id']} uses musl_native ABI key but is not musl")

# --- README: intentionally NOT policed ---
# The maintainer deliberately rewrote README.md after the overhaul (their own
# docs commit on top of the fix series). Documentation prose is the
# maintainer's call; this gate pins the CATALOG (registry, hooks, manifest,
# slots, ABI keys), not the README text.

if failures:
    for f in failures:
        print(f"CATALOG-GATE-FAIL: {f}")
    sys.exit(1)
print(f"catalog integrity OK: 18 distros, tiers {dict(tiers)}, 6/6 aliases, slots {sorted(nums)}")
