#!/usr/bin/env python3
"""Gate A4: canonical asound.conf (plug/S16_LE/48000) across all writers.
The shared Kotlin constant + the shell heredocs all carry the canonical markers."""
import os, re, sys, pathlib
REPO = os.environ.get("REPO", ".")
failures = []
MARKERS = ("pcm.entropic_fifo", "type plug", "S16_LE", "48000", "channels 2")

for sh in ("entropic-session-entry.sh", "entropic-floor-init.sh"):
    text = open(os.path.join(REPO, "app/src/main/assets/scripts", sh), encoding="utf-8").read()
    if "asound.conf" in text and not all(m in text for m in MARKERS):
        failures.append(f"{sh}: canonical asound markers missing")

kt_root = pathlib.Path(REPO) / "app/src/main/kotlin/com/entropic/linux"
autoheal = (kt_root / "runtime/AutoHealEngine.kt").read_text(encoding="utf-8")
forensics = (kt_root / "runtime/RenderForensicsRunner.kt").read_text(encoding="utf-8")
const_ok = False
for f in kt_root.rglob("*.kt"):
    t = f.read_text(encoding="utf-8")
    m = re.search(r'CANONICAL_ASOUND_CONF\s*=\s*(?:"""(.*?)"""|"(.*?)")', t, re.S)
    if m and all(mk in (m.group(1) or m.group(2) or "") for mk in MARKERS):
        const_ok = True; break
if not const_ok:
    failures.append("CANONICAL_ASOUND_CONF constant missing or non-canonical")
if "CANONICAL_ASOUND_CONF" not in autoheal:
    failures.append("AutoHealEngine does not use the shared canonical constant")
if "CANONICAL_ASOUND_CONF" not in forensics and not all(m in forensics for m in MARKERS):
    failures.append("RenderForensicsRunner asound repair not canonical")
if "pcm.!default" in autoheal and "type plug" not in autoheal and "CANONICAL_ASOUND_CONF" not in autoheal:
    failures.append("AutoHealEngine still writes the degraded plug-less form")

if failures:
    for f in failures: print(f"A4-GATE-FAIL: {f}")
    sys.exit(1)
print("A4 OK: canonical asound.conf (plug/S16_LE/48000) across all writers")
