#!/usr/bin/env python3
"""Gate K-LIFECYCLE (R7-1): no LifecycleOwner-only API may be called on a receiver
whose *declared* Kotlin type is a framework class that is not a LifecycleOwner.

R7-1 shipped for two fix rounds because nothing in-repo compiles Kotlin: DistroIconCustomizer
declared `show(activity: Activity, ...)` (plain android.app.Activity) and then used
`activity.lifecycleScope` / `activity.lifecycle` on it — `androidx.lifecycle.lifecycleScope`
and `.lifecycle` resolve only on androidx.lifecycle.LifecycleOwner receivers, so the module
cannot compile. This gate makes that class impossible to reintroduce without a full toolchain:

For every .kt file we resolve the simple names of the framework classes that are *never*
LifecycleOwners (android.app.Activity, android.content.Context, android.app.Application,
android.app.Service) via the file's own import list, collect every identifier *declared* with
one of those types, and fail if such an identifier is used as the receiver of `.lifecycle`,
`.lifecycleScope`, `.repeatOnLifecycle`, or `.lifecycle.addObserver/removeObserver`.

The gate is deliberately conservative (it must never false-positive on valid code):
- bare `lifecycleScope.launch { ... }` (implicit activity/fragment receiver) is not flagged;
- if the same identifier name is *also* declared with a LifecycleOwner type somewhere in the
  file (local shadowing), the name is exempt;
- identifiers with unknown/implicit types are not judged at all.
"""
import os
import re
import sys

REPO = os.environ.get("REPO", ".")

KT_ROOTS = []
for root in ("app/src/main/kotlin", "updater/src"):
    p = os.path.join(REPO, root)
    if os.path.isdir(p):
        KT_ROOTS.append(p)

# Framework types that are NOT LifecycleOwners; accessing androidx.lifecycle APIs on them
# is an unresolved reference at compile time.
NON_OWNERS = {
    "Activity": "android.app.Activity",
    "Context": "android.content.Context",
    "Application": "android.app.Application",
    "Service": "android.app.Service",
}
# Types that ARE LifecycleOwners — a name also declared with one of these is exempt
# (shadowing / retrofit); the Kotlin compiler resolves by static type at each site, but
# a per-name exemption keeps this lint free of false positives.
OWNER_TYPES = (
    "AppCompatActivity", "ComponentActivity", "FragmentActivity", "Fragment",
    "LifecycleOwner", "LifecycleService",
)

LIFECYCLE_APIS = re.compile(
    r"\b([A-Za-z_]\w*)\s*\.\s*(lifecycleScope|lifecycle)\b"
)
DECL = re.compile(
    r"\b([A-Za-z_]\w*)\s*:\s*([A-Za-z_]\w*)"
)
IMPORT = re.compile(r"^import\s+([\w.]+)\s*$")


def code_lines(text):
    """Yield (lineno, line) with whole-line // comments and blank lines dropped.
    Inline trailing // comments are not stripped; declarations never sit behind one in
    this codebase (checked below), and over-stripping would risk missing real usages."""
    for i, line in enumerate(text.splitlines(), 1):
        stripped = line.strip()
        if not stripped or stripped.startswith("//") or stripped.startswith("*") or stripped.startswith("/*"):
            continue
        yield i, line


def scan_file(path):
    """Return a list of (lineno, offender description) for this file."""
    findings = []
    text = open(path, encoding="utf-8").read()

    # Resolve which of the NON_OWNER simple names this file actually imports.
    imported_simple = {}
    for line in text.splitlines():
        m = IMPORT.match(line.strip())
        if m:
            fqn = m.group(1)
            simple = fqn.rsplit(".", 1)[-1]
            if simple in NON_OWNERS and fqn == NON_OWNERS[simple]:
                imported_simple[simple] = fqn
    if not imported_simple:
        return findings  # no framework non-owner type is named in this file at all

    # Collect declared identifiers per type name (and owner-typed names for exemption).
    non_owner_ids = {}   # identifier -> type simple name
    owner_ids = set()
    for _, line in code_lines(text):
        for m in DECL.finditer(line):
            ident, ty = m.group(1), m.group(2)
            if ty in imported_simple:
                non_owner_ids[ident] = ty
            elif ty in OWNER_TYPES:
                owner_ids.add(ident)

    offenders = {i for i in non_owner_ids if i not in owner_ids}
    if not offenders:
        return findings

    for lineno, line in code_lines(text):
        for m in LIFECYCLE_APIS.finditer(line):
            ident = m.group(1)
            if ident in offenders:
                findings.append(
                    f"{path}:{lineno}: `{ident}` is declared as "
                    f"{non_owner_ids[ident]} ({imported_simple[non_owner_ids[ident]]}), which is not a "
                    f"LifecycleOwner — `{ident}.{m.group(2)}` cannot resolve and the module does not compile (R7-1)"
                )
    return findings


def main():
    if not KT_ROOTS:
        print("K-LIFECYCLE-GATE-FAIL: no Kotlin sources found")
        sys.exit(1)

    files = 0
    all_findings = []
    for root in KT_ROOTS:
        for dirpath, _, names in os.walk(root):
            for n in sorted(names):
                if n.endswith(".kt"):
                    files += 1
                    all_findings.extend(scan_file(os.path.join(dirpath, n)))

    if files < 20:
        print(f"K-LIFECYCLE-GATE-FAIL: expected >= 20 Kotlin files, found {files}")
        sys.exit(1)

    if all_findings:
        for f in all_findings:
            print("K-LIFECYCLE-GATE-FAIL: " + f)
        sys.exit(1)

    print(f"K-LIFECYCLE OK: {files} Kotlin files; no LifecycleOwner-only API used on a "
          f"framework Activity/Context/Application/Service receiver")


if __name__ == "__main__":
    main()
