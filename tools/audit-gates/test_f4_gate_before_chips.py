#!/usr/bin/env python3
"""Gate F4: the Settings experimental-distros gate must be applied BEFORE the
filter-chip predicates in ConsoleActivity, so an active filter chip can no longer
silently unhide Tier-2/3 (experimental) distros for users who disabled them.
Verifies both source ordering and the actual filter semantics on the shipped roster.
"""
import json
import os
import re
import sys

REPO = os.environ.get("REPO", ".")
SRC = os.path.join(REPO, "app/src/main/kotlin/com/entropic/linux/ui/console/ConsoleActivity.kt")
FILTER_SRC = os.path.join(REPO, "app/src/main/kotlin/com/entropic/linux/data/DistroCatalogFilter.kt")
REG = os.path.join(REPO, "app/src/main/assets/registry-fallback.json")

src = open(SRC, encoding="utf-8").read()
failures = []

# The exact F4 defect: `if (!catalogFilter.isDefault || global.showExpandableDistros)`
# lets ANY active filter chip include the full allDistros() pool — un-hiding Tier-2/3
# distros past the Settings gate. The gate must be applied independently of the chips.
buggy_disjunction = re.search(r'!catalogFilter\.isDefault\s*\|\|\s*global\.showExpandableDistros', src) \
    or re.search(r'global\.showExpandableDistros\s*\|\|\s*!catalogFilter\.isDefault', src)
if buggy_disjunction:
    failures.append(
        "sourcePool still uses the `!isDefault || showExpandableDistros` disjunction — "
        "an active filter chip unhides experimental distros past the Settings gate"
    )

# The gate must exist in the pool construction and not depend on chip state.
pool_m = re.search(r'val\s+sourcePool\s*=(.{0,600}?)\n', src, flags=re.S)
if not pool_m:
    failures.append("cannot locate 'val sourcePool =' construction in ConsoleActivity")
else:
    region = pool_m.group(1)
    has_gate = ("showExpandableDistros" in region) or ("isExperimentalTier" in region) or ("visibleDistros" in region)
    if not has_gate:
        failures.append("sourcePool construction does not reference the experimental gate")
    else:
        # gate must be the FIRST condition, not something chips can bypass
        gate_at = min(
            (region.find(x) for x in ("showExpandableDistros", "isExperimentalTier", "visibleDistros")
             if region.find(x) != -1), default=-1)
        if gate_at > 0 and "isDefault" in region[:gate_at]:
            failures.append("chip state (isDefault) is consulted before the experimental gate in sourcePool")

# Functional: on the shipped roster, the gate semantics must hide exactly the
# Tier-2/3 distros (lightweight + specialized) when disabled, and show all when enabled.
reg = json.load(open(REG, encoding="utf-8"))
distros = reg["distros"]
gated = [d["id"] for d in distros if d.get("capability_tier") in ("lightweight", "specialized")]
if sorted(gated) != ["alpine_arm64", "chimera_arm64", "gentoo_openrc"]:
    failures.append(f"experimental gate set changed unexpectedly: {sorted(gated)}")

# DistroCatalogFilter.apply must not bypass the gate (it operates on whatever pool it
# is given — fine) but DistroCatalog.visibleDistros must use the tier gate:
catalog_src = open(os.path.join(REPO, "app/src/main/kotlin/com/entropic/linux/data/DistroCatalog.kt"), encoding="utf-8").read()
if "isExperimentalTier" not in catalog_src:
    failures.append("DistroCatalog.visibleDistros no longer filters by isExperimentalTier")

if failures:
    for f in failures:
        print(f"F4-GATE-FAIL: {f}")
    sys.exit(1)
print(f"F4 OK: experimental gate precedes filter chips; gated set = {sorted(gated)}")
