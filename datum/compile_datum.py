#!/usr/bin/env python3
"""
ENTROPIC // DATUM Token & Font Compiler (Phase 1)

Single source of truth: datum/datum-tokens.json (RGB and alpha stored separately).
Generates:
  - datum/generated/include/datum_tokens.h
  - datum/generated/include/datum_fonts.h  (build-time 8-bit alpha glyph atlases)
  - datum/generated/share/themes/DATUM/{index.theme,gtk-3.0/gtk.css,gtk-4.0/gtk.css,gtk-4.0/libadwaita-override.css}
  - datum/generated/share/themes/DATUM-Paper/{index.theme,gtk-3.0/gtk.css,gtk-4.0/gtk.css,gtk-4.0/libadwaita-override.css}
  - datum/generated/share/qt6ct/colors/{DATUM.conf,DATUM-Paper.conf}
  - datum/generated/share/qt6ct/qss/{datum.qss,datum-paper.qss}
  - datum/generated/etc/xdg/foot/{foot.ini,foot-paper.ini}
  - datum/generated/etc/fonts/fonts.conf

Usage:
  python3 datum/compile_datum.py              # Build all generated outputs + run gates
  python3 datum/compile_datum.py --check      # Verify outputs, Kotlin/XML parity, laws, contrast, and C pixel gate
  python3 datum/compile_datum.py --render-gate /path/to/proof.png
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
import math
import os
import re
import subprocess
import sys
import tarfile
import tempfile
from pathlib import Path
from typing import Dict, List, Tuple

REPO_ROOT = Path(__file__).resolve().parent.parent
DATUM_DIR = REPO_ROOT / "datum"
TOKENS_JSON = DATUM_DIR / "datum-tokens.json"
GEN_DIR = DATUM_DIR / "generated"
FONTS_DIR = DATUM_DIR / "fonts"
ASSETS_DIR = REPO_ROOT / "app/src/main/assets"
THEME_SYNC_SH = ASSETS_DIR / "scripts/entropic-theme-sync.sh"
WL_PRESENTD_SRC = ASSETS_DIR / "scripts/entropic-wl-presentd.c"
WL_PRESENTD_BIN = GEN_DIR / "bin/entropic-wl-presentd"
X11_SHELL_SRC = ASSETS_DIR / "scripts/entropic-x11-shell.c"
X11_SHELL_BIN = GEN_DIR / "bin/entropic-x11-shell"
GEN_INCLUDE_DIR = GEN_DIR / "include"
OVERLAY_TAR_GZ = ASSETS_DIR / "datum-overlay.tar.gz"
OVERLAY_SHA256 = ASSETS_DIR / "datum-overlay.sha256"


def posix_cksum(data: bytes) -> Tuple[int, int]:
    """POSIX cksum (the `cksum` utility): CRC-32 over poly 0x04C11DB7 MSB-first with the
    byte-length post-processed and the final result complemented. Verified byte-exact
    against coreutils cksum. Shared contract with entropic-session-entry.sh (A1/A3)."""
    crc = 0
    for byte in data:
        crc ^= byte << 24
        for _ in range(8):
            if crc & 0x80000000:
                crc = ((crc << 1) ^ 0x04C11DB7) & 0xFFFFFFFF
            else:
                crc = (crc << 1) & 0xFFFFFFFF
    n = len(data)
    while True:
        crc ^= (n & 0xFF) << 24
        for _ in range(8):
            if crc & 0x80000000:
                crc = ((crc << 1) ^ 0x04C11DB7) & 0xFFFFFFFF
            else:
                crc = (crc << 1) & 0xFFFFFFFF
        n >>= 8
        if n == 0:
            break
    return (~crc) & 0xFFFFFFFF, len(data)


def prebuilt_srcsum_bytes(c_src: Path, tokens_h: bytes, fonts_h: bytes) -> bytes:
    """A1/A3 srcsum core: `<crc> <size>\\n` of (C source + datum_tokens.h + datum_fonts.h)
    — exactly what the guest computes with `cat <src> <tokens> <fonts> | cksum` before
    trusting an overlay prebuilt. Header bytes are passed explicitly so callers can
    compute the contract over the exact headers they are embedding (R6-10)."""
    payload = c_src.read_bytes() + tokens_h + fonts_h
    crc, size = posix_cksum(payload)
    return f"{crc} {size}\n".encode("ascii")


def prebuilt_srcsum(c_src: Path) -> bytes:
    """On-disk variant — verify/`--check` paths, where the on-disk headers are the
    committed contract of a previous generate run."""
    return prebuilt_srcsum_bytes(
        c_src,
        (GEN_INCLUDE_DIR / "datum_tokens.h").read_bytes(),
        (GEN_INCLUDE_DIR / "datum_fonts.h").read_bytes(),
    )

# Printable ASCII 0x20..0x7E plus essential DATUM shell punctuation
EXTRA_CODEPOINTS = [
    0x00B0,  # °
    0x00B7,  # ·
    0x00D7,  # ×
    0x2014,  # —
    0x2022,  # •
    0x2026,  # …
    0x2039,  # ‹
    0x203A,  # ›
]
GLYPH_CODEPOINTS = list(range(0x20, 0x7F)) + EXTRA_CODEPOINTS

HUMAN_FONT_CANDIDATES = [
    str(FONTS_DIR / "Inter-Medium.ttf"),
    str(FONTS_DIR / "LiberationSans-Regular.ttf"),
    "/usr/share/fonts/truetype/inter/Inter-Medium.ttf",
    "/usr/share/fonts/truetype/liberation/LiberationSans-Regular.ttf",
    "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
]
HUMAN_BOLD_CANDIDATES = [
    str(FONTS_DIR / "Inter-SemiBold.ttf"),
    str(FONTS_DIR / "LiberationSans-Bold.ttf"),
    "/usr/share/fonts/truetype/inter/Inter-SemiBold.ttf",
    "/usr/share/fonts/truetype/liberation/LiberationSans-Bold.ttf",
    "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
]
MONO_FONT_CANDIDATES = [
    str(FONTS_DIR / "JetBrainsMono-Regular.ttf"),
    str(FONTS_DIR / "LiberationMono-Regular.ttf"),
    "/usr/share/fonts/truetype/jetbrains-mono/JetBrainsMono-Regular.ttf",
    "/usr/share/fonts/truetype/liberation/LiberationMono-Regular.ttf",
    "/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf",
]


def hex_rgb(tok: dict) -> str:
    return f"#{tok['r']:02X}{tok['g']:02X}{tok['b']:02X}"


def hex_rgb_bare(tok: dict) -> str:
    return f"{tok['r']:02x}{tok['g']:02x}{tok['b']:02x}"


def hex_argb(tok: dict) -> str:
    if tok["a"] == 255:
        return hex_rgb(tok)
    return f"#{tok['a']:02X}{tok['r']:02X}{tok['g']:02X}{tok['b']:02X}"


def hex_argb8(tok: dict) -> str:
    return f"#{tok['a']:02X}{tok['r']:02X}{tok['g']:02X}{tok['b']:02X}"


def css_color(tok: dict) -> str:
    """CSS ALWAYS gets #RRGGBB for opaque colors and rgba(r, g, b, a) for alpha colors (never #AARRGGBB)."""
    if tok["a"] == 255:
        return hex_rgb(tok)
    alpha = tok["a"] / 255.0
    return f"rgba({tok['r']}, {tok['g']}, {tok['b']}, {alpha:.3f})"


def c_argb_u32(tok: dict) -> str:
    val = ((tok["a"] & 0xFF) << 24) | ((tok["r"] & 0xFF) << 16) | ((tok["g"] & 0xFF) << 8) | (tok["b"] & 0xFF)
    return f"0x{val:08X}u"


def rel_luminance(tok: dict) -> float:
    def ch(v: int) -> float:
        s = v / 255.0
        return s / 12.92 if s <= 0.03928 else ((s + 0.055) / 1.055) ** 2.4

    return 0.2126 * ch(tok["r"]) + 0.7152 * ch(tok["g"]) + 0.0722 * ch(tok["b"])


def contrast_ratio(fg: dict, bg: dict) -> float:
    l1 = rel_luminance(fg)
    l2 = rel_luminance(bg)
    hi, lo = max(l1, l2), min(l1, l2)
    return (hi + 0.05) / (lo + 0.05)


def signal_fg_token(data: dict, pal_name: str) -> str:
    spec = data["accessibility"]["signal_on_fill_token"]
    return spec[pal_name] if isinstance(spec, dict) else spec


def ansi_palette(pal_name: str, pal: dict) -> dict:
    """Single source of truth for the foot.ini 16-color ANSI mapping (R14, audit F-20).

    Achromatic slots: dark themes map ANSI black -> ground and white -> ink; the LIGHT
    (paper) theme INVERTS the mapping so ANSI black stays dark and white stays light —
    the old one-size-fits-all mapping shipped paper ANSI black as the LIGHTEST palette
    color (1.1:1 on the terminal ground: htop/vim dialog text was invisible).

    Chromatic slots draw from the reduced DATUM palette. ANSI "blue" maps to
    ink_secondary: the old rule_active gray sat at 2.28:1 (graphite) / 2.2:1 (paper)
    on the terminal ground — unreadable `ls` directories and htop threads. The reduced
    palette has no true blue/cyan, so regular blue == regular cyan by design (the
    mapping already duplicates stop/proven/caution/signal across regular+bright).
    """
    if pal_name == "paper":
        regular0, bright0, regular7, bright7 = "ink", "ink_secondary", "ground", "plate"
    else:
        regular0, bright0, regular7, bright7 = "ground", "rule", "ink", "ink"
    return {
        "regular0": pal[regular0], "bright0": pal[bright0],
        "regular1": pal["stop"],     "bright1": pal["stop"],
        "regular2": pal["proven"],   "bright2": pal["proven"],
        "regular3": pal["caution"],  "bright3": pal["caution"],
        "regular4": pal["ink_secondary"], "bright4": pal["ink_secondary"],
        "regular5": pal["signal"],   "bright5": pal["signal"],
        "regular6": pal["ink_secondary"], "bright6": pal["ink"],
        "regular7": pal[regular7],   "bright7": pal[bright7],
    }


# R14 (audit F-19): the contrast thresholds are the LAW, not an attribute of the file
# being validated. The old gate read its own thresholds out of datum-tokens.json, so a
# single JSON edit (4.5 -> 4.4) silenced the accessibility gate while every generated
# artifact header still claimed ">= 4.5:1". The values below are hard-coded; the JSON's
# declared accessibility.* values must MATCH them or the build fails.
LAW_MIN_AA = 4.5
LAW_MIN_GRAPHITE_SIGNAL_ON_FILL = 5.0
LAW_MIN_PAPER_SIGNAL_ON_FILL = 4.5
# R14 (audit F-20): foot.ini ANSI achromatic pairs (dialog/box white-on-black fills)
# must meet AA; chromatic ANSI slots are foreground text on the well ground and must
# at least clear the WCAG non-text/large-text visibility floor (the reduced DATUM
# palette cannot give every ANSI hue 4.5:1 without abandoning the palette).
LAW_MIN_ANSI_ACHROMATIC = 4.5
LAW_MIN_ANSI_CHROMATIC_ON_WELL = 3.0


def check_accessibility(data: dict) -> List[str]:
    errors: List[str] = []
    acc = data["accessibility"]
    # F-19: the JSON may not disagree with the hard-coded law (both drift directions).
    for json_key, law_val in (
        ("min_contrast_aa", LAW_MIN_AA),
        ("min_contrast_graphite_signal_on_fill", LAW_MIN_GRAPHITE_SIGNAL_ON_FILL),
        ("min_contrast_paper_signal_on_fill", LAW_MIN_PAPER_SIGNAL_ON_FILL),
    ):
        declared = float(acc.get(json_key, -1.0))
        if declared != law_val:
            errors.append(
                f"[law] accessibility.{json_key} = {declared} does not match the hard-coded "
                f"DATUM law ({law_val}); the JSON may not lower or raise the gate"
            )
    min_aa = LAW_MIN_AA
    min_g_sig = LAW_MIN_GRAPHITE_SIGNAL_ON_FILL
    min_p_sig = LAW_MIN_PAPER_SIGNAL_ON_FILL

    for pal_name, pal in data["palettes"].items():
        sig_fg_key = signal_fg_token(data, pal_name)
        cr_ink = contrast_ratio(pal["ink"], pal["ground"])
        cr_sec = contrast_ratio(pal["ink_secondary"], pal["ground"])
        cr_sig_fg = contrast_ratio(pal[sig_fg_key], pal["signal"])
        cr_sig_ink = contrast_ratio(pal["ink"], pal["signal"])
        cr_muted = contrast_ratio(pal["ink_muted"], pal["ground"])

        if cr_ink < 7.0:
            errors.append(f"[{pal_name}] ink on ground contrast {cr_ink:.2f} < 7.0")
        if cr_sec < min_aa:
            errors.append(f"[{pal_name}] ink_secondary on ground contrast {cr_sec:.2f} < {min_aa}")
        if pal_name == "graphite":
            if cr_sig_fg < min_g_sig:
                errors.append(f"[graphite] {sig_fg_key} on signal contrast {cr_sig_fg:.2f} < {min_g_sig} (expected ~5.06)")
            if not (2.9 <= cr_muted <= 3.2):
                errors.append(f"[graphite] ink_muted on ground contrast {cr_muted:.2f} drifted from spec 3.02")
            if cr_sig_ink >= min_aa:
                errors.append(f"[graphite] unexpected ink on signal contrast {cr_sig_ink:.2f}")
        elif pal_name == "paper":
            if cr_sig_fg < min_p_sig:
                errors.append(f"[paper] {sig_fg_key} on signal contrast {cr_sig_fg:.2f} < {min_p_sig}")

    # R14 (audit F-20): gate the foot.ini ANSI mapping itself. The old gate never
    # looked at the mapping, so the paper theme shipped ANSI black as the LIGHTEST
    # palette color (1.1:1 on the terminal ground) and graphite's ANSI "blue" sat at
    # 2.28:1 on well. ansi_palette() below is the same function generate_foot_ini
    # uses, so generator and gate can never diverge again.
    for pal_name, pal in data["palettes"].items():
        ansi = ansi_palette(pal_name, pal)
        bg = pal["well"]
        if rel_luminance(ansi["regular0"]) >= rel_luminance(ansi["regular7"]):
            errors.append(f"[{pal_name}] foot ANSI inversion: regular0 (black) must be darker than regular7 (white)")
        # htop/vim dialog boxes pair a regular0 fill with regular7 text (and bright0/bright7).
        cr_pair = contrast_ratio(ansi["regular7"], ansi["regular0"])
        cr_pair_bright = contrast_ratio(ansi["bright7"], ansi["bright0"])
        if cr_pair < LAW_MIN_ANSI_ACHROMATIC:
            errors.append(f"[{pal_name}] foot ANSI regular7-on-regular0 box pairing {cr_pair:.2f} < {LAW_MIN_ANSI_ACHROMATIC}")
        if cr_pair_bright < LAW_MIN_ANSI_ACHROMATIC:
            errors.append(f"[{pal_name}] foot ANSI bright7-on-bright0 box pairing {cr_pair_bright:.2f} < {LAW_MIN_ANSI_ACHROMATIC}")
        for slot in ("regular1", "regular2", "regular3", "regular4", "regular5", "regular6"):
            cr = contrast_ratio(ansi[slot], bg)
            if cr < LAW_MIN_ANSI_CHROMATIC_ON_WELL:
                errors.append(f"[{pal_name}] foot ANSI {slot} on well {cr:.2f} < {LAW_MIN_ANSI_CHROMATIC_ON_WELL} (invisible terminal color)")

    return errors


def generate_datum_tokens_h(data: dict) -> str:
    sp = data["spatial"]
    ty = data["typography"]["scale"]
    hud = data["hud"]

    def emit_palette(cname: str, pal_name: str, pal: dict) -> str:
        lines = [f"static const DatumPalette {cname} = {{"]
        order = [
            "ground", "well", "plate", "plate_hover",
            "rule", "rule_active",
            "ink", "ink_secondary", "ink_muted",
            "signal", "signal_wash",
            "proven", "caution", "stop", "scrim",
        ]
        for k in order:
            t = pal[k]
            lines.append(f"    .{k:<14} = {c_argb_u32(t)}, /* {hex_argb8(t)} r={t['r']} g={t['g']} b={t['b']} a={t['a']} */")
        sig_fg_key = signal_fg_token(data, pal_name)
        fg = pal[sig_fg_key]
        lines.append(f"    .signal_fg      = {c_argb_u32(fg)}, /* Part B5: {sig_fg_key} on signal fill */")
        lines.append(f"    .hud_ground     = {c_argb_u32(hud['ground'])},")
        lines.append(f"    .hud_rule       = {c_argb_u32(hud['rule'])},")
        lines.append(f"    .hud_ink        = {c_argb_u32(hud['ink'])},")
        lines.append(f"    .hud_secondary  = {c_argb_u32(hud['ink_secondary'])},")
        lines.append("};")
        return "\n".join(lines)

    return f"""/* Auto-generated by datum/compile_datum.py from datum/datum-tokens.json.
 * DO NOT EDIT BY HAND. Zero raw hex or pack_bgrx literals belong outside this header.
 *
 * Framebuffer wire format: little-endian 32-bit BGRX8888 / ARGB8888 (0xAARRGGBB).
 */
#ifndef ENTROPIC_DATUM_TOKENS_H
#define ENTROPIC_DATUM_TOKENS_H

#include <stdint.h>

typedef struct DatumPalette {{
    uint32_t ground;
    uint32_t well;
    uint32_t plate;
    uint32_t plate_hover;
    uint32_t rule;
    uint32_t rule_active;
    uint32_t ink;
    uint32_t ink_secondary;
    uint32_t ink_muted;
    uint32_t signal;
    uint32_t signal_wash;   /* ARGB8888 with alpha in [31:24] */
    uint32_t proven;
    uint32_t caution;
    uint32_t stop;
    uint32_t scrim;         /* ARGB8888 with alpha in [31:24] */
    uint32_t signal_fg;     /* Part B5: high-contrast text on signal fill */
    uint32_t hud_ground;    /* Dark-locked HUD strip */
    uint32_t hud_rule;
    uint32_t hud_ink;
    uint32_t hud_secondary;
}} DatumPalette;

{emit_palette("k_datum_graphite", "graphite", data["palettes"]["graphite"])}

{emit_palette("k_datum_paper", "paper", data["palettes"]["paper"])}

static inline const DatumPalette *datum_palette(int is_paper) {{
    return is_paper ? &k_datum_paper : &k_datum_graphite;
}}

/* Spatial constants (dp) — Part A §4 & Part B2/B3 */
#define DATUM_RAIL_H_PHONE_DP          {sp["rail_height_phone_dp"]}
#define DATUM_RAIL_H_TV_DP             {sp["rail_height_tv_dp"]}
#define DATUM_DOCK_H_PHONE_DP          {sp["dock_height_phone_dp"]}
#define DATUM_DOCK_H_TV_DP             {sp["dock_height_tv_dp"]}
#define DATUM_DOCK_TILE_PHONE_DP       {sp["dock_tile_phone_dp"]}
#define DATUM_DOCK_TILE_TV_DP          {sp["dock_tile_tv_dp"]}
#define DATUM_HUD_H_DP                 {sp["hud_height_dp"]}
#define DATUM_TITLEBAR_H_PHONE_DP      {sp["window_titlebar_phone_dp"]}
#define DATUM_TITLEBAR_H_TV_DP         {sp["window_titlebar_tv_dp"]}
#define DATUM_MARGIN_X_PHONE_DP        {sp["outer_margin_x_phone_dp"]}
#define DATUM_MARGIN_X_TV_DP           {sp["outer_margin_x_tv_dp"]}
#define DATUM_MARGIN_Y_PHONE_DP        {sp["outer_margin_y_phone_dp"]}
#define DATUM_MARGIN_Y_TV_DP           {sp["outer_margin_y_tv_dp"]}
#define DATUM_SHEET_MIN_W_DP           {sp["sheet_min_width_dp"]}
#define DATUM_SHEET_MAX_W_DP           {sp["sheet_max_width_dp"]}
#define DATUM_MEASURE_CAP_DP           {sp["max_measure_cap_dp"]}
#define DATUM_COMPACT_BREAKPOINT_DP    {sp["compact_width_breakpoint_dp"]}
#define DATUM_TV_SAFE_INSET_DP         {sp["tv_safe_inset_dp"]}
#define DATUM_RADIUS_SEAM_DP           {sp["radius_seam_dp"]}
#define DATUM_RADIUS_WELL_DP           {sp["radius_well_dp"]}
#define DATUM_RADIUS_BUTTON_DP         {sp["radius_button_dp"]}
#define DATUM_RULE_STROKE_DP           {sp["rule_stroke_dp"]}
#define DATUM_TICK_STROKE_DP           {sp["tick_stroke_dp"]}
#define DATUM_MOTION_SHEET_MS          {sp["motion_sheet_ms"]}

/* 4-step typographic scale (sp) — Part A §4.3 */
#define DATUM_T0_PHONE_SP              {ty["t0_instrument"]["phone_sp"]}
#define DATUM_T0_TV_SP                 {ty["t0_instrument"]["tv_sp"]}
#define DATUM_T1_PHONE_SP              {ty["t1_control"]["phone_sp"]}
#define DATUM_T1_TV_SP                 {ty["t1_control"]["tv_sp"]}
#define DATUM_T2_PHONE_SP              {ty["t2_row_title"]["phone_sp"]}
#define DATUM_T2_TV_SP                 {ty["t2_row_title"]["tv_sp"]}
#define DATUM_T3_PHONE_SP              {ty["t3_sheet_title"]["phone_sp"]}
#define DATUM_T3_TV_SP                 {ty["t3_sheet_title"]["tv_sp"]}

/* Part B2 unit conversion: px = round(dp * density), hairlines >= 1px */
static inline int32_t datum_dp_px(int32_t dp, float density) {{
    if (density <= 0.0f) density = 1.0f;
    float v = (float)dp * density;
    int32_t px = (int32_t)(v >= 0.0f ? (v + 0.5f) : (v - 0.5f));
    if (dp > 0 && px < 1) px = 1;
    return px;
}}

static inline int32_t datum_clamp_radius_px(int32_t r_px, float density) {{
    int32_t max_px = datum_dp_px(DATUM_RADIUS_BUTTON_DP, density);
    if (r_px < 0) return 0;
    return (r_px > max_px) ? max_px : r_px;
}}

/* Alpha-blend an ARGB8888 source (e.g. signal_wash or scrim) over an opaque BGRX8888 pixel. */
static inline uint32_t datum_blend_bgrx(uint32_t dst_bgrx, uint32_t src_argb) {{
    uint32_t a = (src_argb >> 24) & 0xFFu;
    if (a == 0u) return dst_bgrx;
    if (a == 255u) return 0xFF000000u | (src_argb & 0x00FFFFFFu);
    uint32_t inv = 255u - a;
    uint32_t sr = (src_argb >> 16) & 0xFFu;
    uint32_t sg = (src_argb >> 8) & 0xFFu;
    uint32_t sb = src_argb & 0xFFu;
    uint32_t dr = (dst_bgrx >> 16) & 0xFFu;
    uint32_t dg = (dst_bgrx >> 8) & 0xFFu;
    uint32_t db = dst_bgrx & 0xFFu;
    uint32_t rr = (sr * a + dr * inv + 127u) / 255u;
    uint32_t rg = (sg * a + dg * inv + 127u) / 255u;
    uint32_t rb = (sb * a + db * inv + 127u) / 255u;
    return 0xFF000000u | (rr << 16) | (rg << 8) | rb;
}}

/* Blend opaque fg_bgrx with explicit 8-bit coverage alpha (for anti-aliased glyph rendering). */
static inline uint32_t datum_blend_alpha_bgrx(uint32_t dst_bgrx, uint32_t fg_bgrx, uint8_t alpha) {{
    uint32_t src_argb = ((uint32_t)alpha << 24) | (fg_bgrx & 0x00FFFFFFu);
    return datum_blend_bgrx(dst_bgrx, src_argb);
}}

#endif /* ENTROPIC_DATUM_TOKENS_H */
"""


def find_font(candidates: List[str], label: str) -> str:
    for p in candidates:
        if os.path.isfile(p):
            return p
    raise RuntimeError(f"Could not find {label} font among: {candidates}")


def generate_datum_fonts_h(data: dict) -> str:
    from PIL import Image, ImageDraw, ImageFont

    human_path = find_font(HUMAN_FONT_CANDIDATES, "human sans")
    human_bold_path = find_font(HUMAN_BOLD_CANDIDATES, "human sans bold")
    mono_path = find_font(MONO_FONT_CANDIDATES, "instrument mono")

    sc = data["typography"]["scale"]
    # Build-time alpha atlases for both 1x phone and 1.35x TV scales across the two voices
    specs = [
        ("t0_mono_1x", mono_path, sc["t0_instrument"]["phone_sp"], True),
        ("t0_mono_tv", mono_path, sc["t0_instrument"]["tv_sp"], True),
        ("t1_sans_1x", human_bold_path, sc["t1_control"]["phone_sp"], False),
        ("t1_sans_tv", human_bold_path, sc["t1_control"]["tv_sp"], False),
        ("t2_sans_1x", human_path, sc["t2_row_title"]["phone_sp"], False),
        ("t2_sans_tv", human_path, sc["t2_row_title"]["tv_sp"], False),
        ("t3_sans_1x", human_bold_path, sc["t3_sheet_title"]["phone_sp"], False),
        ("t3_sans_tv", human_bold_path, sc["t3_sheet_title"]["tv_sp"], False),
    ]

    bitmap_pool = bytearray()
    atlas_defs: List[str] = []

    for atlas_name, font_path, px_size, is_mono in specs:
        font = ImageFont.truetype(font_path, size=px_size)
        ascent, descent = font.getmetrics()
        line_height = ascent + descent

        glyph_entries: List[str] = []
        digit_advances = set()

        for cp in GLYPH_CODEPOINTS:
            ch = chr(cp)
            adv = int(round(font.getlength(ch)))
            if is_mono and ord("0") <= cp <= ord("9"):
                digit_advances.add(adv)

            bbox = font.getbbox(ch, anchor="ls")
            if bbox is None or bbox[2] <= bbox[0] or bbox[3] <= bbox[1]:
                glyph_entries.append(f"    {{ 0x{cp:04X}u, 0u, 0u, 0u, 0, 0, {adv} }},")
                continue

            x0, y0, x1, y1 = bbox
            gw = x1 - x0
            gh = y1 - y0
            img = Image.new("L", (gw, gh), 0)
            draw = ImageDraw.Draw(img)
            draw.text((-x0, -y0), ch, font=font, fill=255, anchor="ls")
            raw = img.tobytes()

            offset = len(bitmap_pool)
            bitmap_pool.extend(raw)
            glyph_entries.append(
                f"    {{ 0x{cp:04X}u, {offset}u, {gw}u, {gh}u, {x0}, {y0}, {adv} }},"
            )

        if is_mono and len(digit_advances) != 1:
            raise AssertionError(
                f"Instrument mono font {atlas_name} ({font_path}) is not tabular: digit advances={digit_advances}"
            )

        table_sym = f"k_datum_glyphs_{atlas_name}"
        atlas_defs.append(
            f"static const DatumGlyph {table_sym}[{len(GLYPH_CODEPOINTS)}] = {{\n"
            + "\n".join(glyph_entries)
            + "\n};\n\n"
            + f"static const DatumFontAtlas k_datum_font_{atlas_name} = {{\n"
            + f"    .px_size     = {px_size}u,\n"
            + f"    .ascent      = {ascent},\n"
            + f"    .descent     = {descent},\n"
            + f"    .line_height = {line_height},\n"
            + f"    .is_mono     = {1 if is_mono else 0},\n"
            + f"    .glyph_count = {len(GLYPH_CODEPOINTS)}u,\n"
            + f"    .glyphs      = {table_sym},\n"
            + f"}};"
        )

    # Emit compact hex byte array (20 bytes per line)
    pool_lines: List[str] = []
    for i in range(0, len(bitmap_pool), 20):
        chunk = bitmap_pool[i : i + 20]
        pool_lines.append("    " + ", ".join(f"0x{b:02X}" for b in chunk) + ",")

    return f"""/* Auto-generated by datum/compile_datum.py from system TrueType fonts via FreeType/Pillow.
 * DO NOT EDIT BY HAND.
 *
 * Build-time 8-bit anti-aliased alpha glyph atlases replacing the 5x7 bitmap font in presentd:
 *   - Human voice (sans-serif medium/regular): T1 (13/18px), T2 (15/20px), T3 (20/27px)
 *   - Instrument voice (tabular monospace):    T0 (11/15px), equal digit advance verified
 * Total alpha bitmap pool: {len(bitmap_pool)} bytes.
 */
#ifndef ENTROPIC_DATUM_FONTS_H
#define ENTROPIC_DATUM_FONTS_H

#include <stdint.h>
#include <stddef.h>

typedef struct DatumGlyph {{
    uint32_t codepoint;
    uint32_t bitmap_offset;
    uint16_t width;
    uint16_t height;
    int16_t  xoff;      /* offset from pen x to left edge of glyph bitmap */
    int16_t  yoff;      /* offset from baseline y to top edge of glyph bitmap (usually negative) */
    int16_t  advance;   /* horizontal pen advance in pixels */
}} DatumGlyph;

typedef struct DatumFontAtlas {{
    uint16_t          px_size;
    int16_t           ascent;
    int16_t           descent;
    int16_t           line_height;
    uint8_t           is_mono;
    uint16_t          glyph_count;
    const DatumGlyph *glyphs;
}} DatumFontAtlas;

static const uint8_t k_datum_font_alpha_pool[{len(bitmap_pool)}] = {{
{chr(10).join(pool_lines)}
}};

{chr(10).join(atlas_defs)}

static inline const DatumGlyph *datum_font_find_glyph(const DatumFontAtlas *font, uint32_t cp) {{
    if (!font) return NULL;
    /* Fast direct index for printable ASCII 0x20..0x7E */
    if (cp >= 0x20u && cp <= 0x7Eu) {{
        return &font->glyphs[cp - 0x20u];
    }}
    /* Linear scan over small extra Unicode punctuation table */
    for (uint16_t i = 95u; i < font->glyph_count; i++) {{
        if (font->glyphs[i].codepoint == cp) return &font->glyphs[i];
    }}
    return &font->glyphs[(uint32_t)'?' - 0x20u];
}}

static inline uint32_t datum_utf8_next(const char **p) {{
    const unsigned char *s = (const unsigned char *)(*p);
    if (!s || !*s) return 0u;
    unsigned char c = *s++;
    uint32_t cp = c;
    if (c < 0x80u) {{
        cp = c;
    }} else if ((c & 0xE0u) == 0xC0u && (s[0] & 0xC0u) == 0x80u) {{
        cp = ((uint32_t)(c & 0x1Fu) << 6) | (uint32_t)(s[0] & 0x3Fu);
        s += 1;
    }} else if ((c & 0xF0u) == 0xE0u && (s[0] & 0xC0u) == 0x80u && (s[1] & 0xC0u) == 0x80u) {{
        cp = ((uint32_t)(c & 0x0Fu) << 12) | ((uint32_t)(s[0] & 0x3Fu) << 6) | (uint32_t)(s[1] & 0x3Fu);
        s += 2;
    }} else if ((c & 0xF8u) == 0xF0u && (s[0] & 0xC0u) == 0x80u && (s[1] & 0xC0u) == 0x80u && (s[2] & 0xC0u) == 0x80u) {{
        cp = ((uint32_t)(c & 0x07u) << 18) | ((uint32_t)(s[0] & 0x3Fu) << 12) | ((uint32_t)(s[1] & 0x3Fu) << 6) | (uint32_t)(s[2] & 0x3Fu);
        s += 3;
    }} else {{
        cp = (uint32_t)'?';
    }}
    *p = (const char *)s;
    return cp;
}}

static inline int32_t datum_font_measure_utf8(const DatumFontAtlas *font, const char *utf8) {{
    if (!font || !utf8) return 0;
    int32_t w = 0;
    const char *p = utf8;
    uint32_t cp;
    while ((cp = datum_utf8_next(&p)) != 0u) {{
        const DatumGlyph *g = datum_font_find_glyph(font, cp);
        if (g) w += g->advance;
    }}
    return w;
}}

static inline const DatumFontAtlas *datum_font_select(int level, int is_tv) {{
    switch (level) {{
        case 0: return is_tv ? &k_datum_font_t0_mono_tv : &k_datum_font_t0_mono_1x;
        case 1: return is_tv ? &k_datum_font_t1_sans_tv : &k_datum_font_t1_sans_1x;
        case 2: return is_tv ? &k_datum_font_t2_sans_tv : &k_datum_font_t2_sans_1x;
        default: return is_tv ? &k_datum_font_t3_sans_tv : &k_datum_font_t3_sans_1x;
    }}
}}

#endif /* ENTROPIC_DATUM_FONTS_H */
"""


def generate_index_theme(theme_name: str, comment: str) -> str:
    return f"""[Desktop Entry]
Type=X-GNOME-Metatheme
Name={theme_name}
Comment={comment}
Encoding=UTF-8

[X-GNOME-Metatheme]
GtkTheme={theme_name}
MetacityTheme={theme_name}
IconTheme=Papirus-Dark
CursorTheme=Adwaita
"""


def generate_gtk_css(data: dict, pal_name: str, gtk_major: int) -> str:
    pal = data["palettes"][pal_name]
    sp = data["spatial"]
    c = {k: css_color(v) for k, v in pal.items()}
    sig_fg = c[signal_fg_token(data, pal_name)]
    r_seam = f"{sp['radius_seam_dp']}px"
    r_well = f"{sp['radius_well_dp']}px"
    r_btn = f"{sp['radius_button_dp']}px"

    adw_defs = ""
    if gtk_major == 4:
        adw_defs = f"""
/* libadwaita semantic variable bindings (GTK4) */
@define-color window_bg_color {c["ground"]};
@define-color window_fg_color {c["ink"]};
@define-color view_bg_color {c["well"]};
@define-color view_fg_color {c["ink"]};
@define-color headerbar_bg_color {c["ground"]};
@define-color headerbar_fg_color {c["ink"]};
@define-color headerbar_border_color {c["rule"]};
@define-color headerbar_backdrop_color {c["ground"]};
@define-color headerbar_shade_color transparent;
@define-color sidebar_bg_color {c["ground"]};
@define-color sidebar_fg_color {c["ink"]};
@define-color sidebar_backdrop_color {c["ground"]};
@define-color sidebar_shade_color transparent;
@define-color secondary_sidebar_bg_color {c["ground"]};
@define-color secondary_sidebar_fg_color {c["ink"]};
@define-color card_bg_color {c["plate"]};
@define-color card_fg_color {c["ink"]};
@define-color card_shade_color transparent;
@define-color dialog_bg_color {c["plate"]};
@define-color dialog_fg_color {c["ink"]};
@define-color popover_bg_color {c["plate"]};
@define-color popover_fg_color {c["ink"]};
@define-color popover_shade_color transparent;
@define-color shade_color {c["scrim"]};
@define-color scrollbar_outline_color {c["rule"]};
@define-color accent_bg_color {c["signal"]};
@define-color accent_fg_color {sig_fg};
@define-color accent_color {c["signal"]};
@define-color success_bg_color {c["proven"]};
@define-color success_fg_color {c["ground"]};
@define-color success_color {c["proven"]};
@define-color warning_bg_color {c["caution"]};
@define-color warning_fg_color {c["ground"]};
@define-color warning_color {c["caution"]};
@define-color error_bg_color {c["stop"]};
@define-color error_fg_color {c["ground"]};
@define-color error_color {c["stop"]};
"""

    return f"""/* Auto-generated by datum/compile_datum.py from datum/datum-tokens.json.
 * Theme: DATUM ({pal_name}) — GTK {gtk_major}
 * Part A/B4/B5/C1 laws:
 *   - All alpha colors use rgba() (never #AARRGGBB).
 *   - Radii capped at {r_btn} max ({r_seam} seams, {r_well} wells/switches, {r_btn} buttons).
 *   - Zero box-shadow, zero text-shadow, zero gradients, zero blur, zero ALL-CAPS.
 *   - Switches & checkboxes remain neutral (rule_active + ink), never vermilion.
 *   - Primary action uses signal fill with ground text (Part B5 contrast >= 4.5:1).
 *   - Placeholders use ink_secondary; ink_muted is restricted strictly to :disabled.
 */

@define-color datum_ground {c["ground"]};
@define-color datum_well {c["well"]};
@define-color datum_plate {c["plate"]};
@define-color datum_plate_hover {c["plate_hover"]};
@define-color datum_rule {c["rule"]};
@define-color datum_rule_active {c["rule_active"]};
@define-color datum_ink {c["ink"]};
@define-color datum_ink_secondary {c["ink_secondary"]};
@define-color datum_ink_muted {c["ink_muted"]};
@define-color datum_signal {c["signal"]};
@define-color datum_signal_wash {c["signal_wash"]};
@define-color datum_signal_fg {sig_fg};
@define-color datum_proven {c["proven"]};
@define-color datum_caution {c["caution"]};
@define-color datum_stop {c["stop"]};
@define-color datum_scrim {c["scrim"]};

/* Standard GTK named colors */
@define-color theme_bg_color @datum_ground;
@define-color theme_fg_color @datum_ink;
@define-color theme_base_color @datum_well;
@define-color theme_text_color @datum_ink;
@define-color theme_selected_bg_color @datum_signal_wash;
@define-color theme_selected_fg_color @datum_ink;
@define-color insensitive_bg_color @datum_ground;
@define-color insensitive_fg_color @datum_ink_muted;
@define-color insensitive_base_color @datum_well;
@define-color theme_unfocused_bg_color @datum_ground;
@define-color theme_unfocused_fg_color @datum_ink_secondary;
@define-color theme_unfocused_base_color @datum_well;
@define-color theme_unfocused_text_color @datum_ink_secondary;
@define-color theme_unfocused_selected_bg_color @datum_plate_hover;
@define-color theme_unfocused_selected_fg_color @datum_ink;
@define-color borders @datum_rule;
@define-color unfocused_borders @datum_rule;
@define-color warning_color @datum_caution;
@define-color error_color @datum_stop;
@define-color success_color @datum_proven;
{adw_defs}
/* Flat reset: zero shadows, zero gradients; 1dp focus ring only when focused */
* {{
  background-image: none;
  outline-style: none;
  outline-width: 0px;
}}

*:{'focus-visible' if gtk_major == 4 else 'focus'} {{
  outline-color: @datum_rule_active;
  outline-style: solid;
  outline-width: 1px;
  outline-offset: -1px;
}}

window,
.background,
dialog,
messagedialog {{
  background-color: @datum_ground;
  color: @datum_ink;
  border-radius: {r_seam};
}}

/* Headers & sidebars: flat ground with 1px hairline seams, no cards */
headerbar,
.titlebar,
menubar,
toolbar,
actionbar {{
  background-color: @datum_ground;
  color: @datum_ink;
  border-radius: {r_seam};
  border-bottom: 1px solid @datum_rule;
  min-height: 36px;
  padding: 0 8px;
}}

placessidebar,
.sidebar,
.navigation-sidebar,
stacksidebar {{
  background-color: @datum_ground;
  color: @datum_ink;
  border-right: 1px solid @datum_rule;
  border-radius: {r_seam};
}}

/* Recessed wells: inputs, text views, lists, logs */
entry,
spinbutton,
textview,
textview text,
treeview.view,
.view,
scrolledwindow > viewport,
list,
listview {{
  background-color: @datum_well;
  color: @datum_ink;
  border-radius: {r_well};
}}

entry,
spinbutton {{
  border: 1px solid @datum_rule;
  padding: 5px 8px;
  caret-color: @datum_ink;
}}

entry:focus,
entry:focus-within,
spinbutton:focus,
spinbutton:focus-within {{
  border-color: @datum_rule_active;
}}

/* Part B5: placeholders use ink_secondary, never ink_muted */
entry placeholder,
text placeholder {{
  color: @datum_ink_secondary;
}}

/* Buttons: 4dp max radius, plate fill, plate_hover on hover */
button {{
  background-color: @datum_plate;
  color: @datum_ink;
  border: 1px solid @datum_rule;
  border-radius: {r_btn};
  padding: 5px 12px;
  min-height: 28px;
}}

button:hover {{
  background-color: @datum_plate_hover;
  border-color: @datum_rule_active;
}}

button:active,
button:checked {{
  background-color: @datum_plate_hover;
  border-color: @datum_rule_active;
}}

button.flat {{
  background-color: transparent;
  border-color: transparent;
}}

button.flat:hover {{
  background-color: @datum_plate_hover;
  border-color: @datum_rule;
}}

/* Primary execute trigger: signal fill + ground text (Part B5 >= 4.5:1) */
button.suggested-action {{
  background-color: @datum_signal;
  color: @datum_signal_fg;
  border-color: @datum_signal;
  font-weight: 600;
}}

button.suggested-action:hover {{
  background-color: @datum_signal;
  color: @datum_signal_fg;
  border-color: @datum_rule_active;
}}

button.destructive-action {{
  background-color: @datum_stop;
  color: @datum_ground;
  border-color: @datum_stop;
  font-weight: 600;
}}

/* Switches, checkboxes, radios: machined 2px radius, strictly neutral ON state (NEVER signal) */
switch {{
  background-color: @datum_rule;
  border: 1px solid @datum_rule;
  border-radius: {r_well};
  min-width: 36px;
  min-height: 20px;
  color: transparent;
}}

switch slider {{
  /* R14 (audit F-21): the enabled-state knob used ink_muted — the token the law
     reserves strictly for :disabled controls — on every generated GTK theme. The
     knob is an enabled control component: use ink_secondary (non-text 3.9:1 on the
     rule track). ink_muted remains on :disabled styling only. */
  background-color: @datum_ink_secondary;
  border-radius: {r_well};
  min-width: 16px;
  min-height: 16px;
  margin: 1px;
}}

switch:checked {{
  background-color: @datum_rule_active;
  border-color: @datum_rule_active;
}}

switch:checked slider {{
  background-color: @datum_ink;
}}

checkbutton check,
radiobutton radio {{
  background-color: @datum_well;
  border: 1px solid @datum_rule;
  border-radius: {r_well};
  min-width: 16px;
  min-height: 16px;
}}

checkbutton check:checked,
radiobutton radio:checked {{
  background-color: @datum_rule_active;
  border-color: @datum_rule_active;
  color: @datum_ink;
}}

/* Selected rows: 2px left signal tick + vermilion signal_wash */
list row,
listview > row {{
  background-color: transparent;
  color: @datum_ink;
  border-bottom: 1px solid @datum_rule;
  border-left: 2px solid transparent;
  padding: 6px 12px;
  border-radius: {r_seam};
}}

list row:hover,
listview > row:hover {{
  background-color: @datum_plate_hover;
}}

list row:selected,
listview > row:selected,
treeview.view:selected {{
  background-color: @datum_signal_wash;
  color: @datum_ink;
  border-left: 2px solid @datum_signal;
}}

/* Tabs: hairline strip with 2px bottom signal underline + signal_wash */
notebook header {{
  background-color: @datum_ground;
  border-bottom: 1px solid @datum_rule;
}}

notebook tab {{
  background-color: transparent;
  color: @datum_ink_secondary;
  border-right: 1px solid @datum_rule;
  border-bottom: 2px solid transparent;
  border-radius: {r_seam};
  padding: 6px 14px;
}}

notebook tab:hover {{
  background-color: @datum_plate_hover;
  color: @datum_ink;
}}

notebook tab:checked {{
  background-color: @datum_signal_wash;
  color: @datum_ink;
  border-bottom: 2px solid @datum_signal;
}}

/* Seam-welded popovers & menus */
popover,
popover.background,
popover > contents,
menu,
.context-menu {{
  background-color: @datum_plate;
  color: @datum_ink;
  border: 1px solid @datum_rule_active;
  border-radius: {r_well};
  padding: 4px;
}}

menuitem,
modelbutton {{
  background-color: transparent;
  color: @datum_ink;
  border-radius: {r_seam};
  padding: 6px 12px;
}}

menuitem:hover,
modelbutton:hover {{
  background-color: @datum_plate_hover;
}}

/* Separators, scrollbars, progress */
separator {{
  background-color: @datum_rule;
  min-width: 1px;
  min-height: 1px;
}}

scrollbar {{
  background-color: @datum_ground;
  border-left: 1px solid @datum_rule;
}}

scrollbar slider {{
  background-color: @datum_rule_active;
  border-radius: {r_seam};
  min-width: 6px;
  min-height: 24px;
}}

progressbar trough,
scale trough {{
  background-color: @datum_rule;
  border-radius: {r_seam};
  min-height: 4px;
}}

progressbar progress,
scale highlight {{
  background-color: @datum_signal;
  border-radius: {r_seam};
}}

scale slider {{
  background-color: @datum_ink;
  border: 1px solid @datum_rule_active;
  border-radius: {r_well};
  min-width: 12px;
  min-height: 12px;
}}

/* Disabled controls ONLY use ink_muted (Part B5) */
*:disabled {{
  color: @datum_ink_muted;
  border-color: @datum_rule;
}}
"""


def generate_libadwaita_override_css(data: dict, pal_name: str) -> str:
    theme_dir = "DATUM-Paper" if pal_name == "paper" else "DATUM"
    return f"""/* Auto-generated by datum/compile_datum.py — GTK4 / libadwaita DATUM bridge */
@import url("/opt/entropic/datum/share/themes/{theme_dir}/gtk-4.0/gtk.css");
"""


def generate_qt6ct_colors(data: dict, pal_name: str) -> str:
    """Qt color scheme uses #AARRGGBB strictly per Part C §1."""
    pal = data["palettes"][pal_name]
    h = {k: hex_argb8(v) for k, v in pal.items()}
    sig_fg = h[signal_fg_token(data, pal_name)]
    # QPalette 21 ColorRole order used by qt5ct/qt6ct:
    # 0:WindowText, 1:Button, 2:Light, 3:Midlight, 4:Dark, 5:Mid, 6:Text, 7:BrightText,
    # 8:ButtonText, 9:Base, 10:Window, 11:Shadow, 12:Highlight, 13:HighlightedText,
    # 14:Link, 15:LinkVisited, 16:AlternateBase, 17:NoRole, 18:ToolTipBase,
    # 19:ToolTipText, 20:PlaceholderText
    active = [
        h["ink"], h["plate"], h["rule_active"], h["plate_hover"], h["well"],
        h["rule"], h["ink"], h["ink"], h["ink"], h["well"],
        h["ground"], h["well"], h["signal_wash"], h["ink"],
        h["signal"], h["caution"], h["plate"], h["ground"], h["plate"],
        h["ink"], h["ink_secondary"],
    ]
    disabled = [
        h["ink_muted"], h["plate"], h["rule"], h["plate"], h["well"],
        h["rule"], h["ink_muted"], h["ink_muted"], h["ink_muted"], h["well"],
        h["ground"], h["well"], h["rule"], h["ink_muted"],
        h["ink_muted"], h["ink_muted"], h["plate"], h["ground"], h["plate"],
        h["ink_muted"], h["ink_muted"],
    ]
    inactive = [
        h["ink_secondary"], h["plate"], h["rule"], h["plate_hover"], h["well"],
        h["rule"], h["ink"], h["ink"], h["ink_secondary"], h["well"],
        h["ground"], h["well"], h["plate_hover"], h["ink"],
        h["signal"], h["caution"], h["plate"], h["ground"], h["plate"],
        h["ink"], h["ink_secondary"],
    ]
    return (
        f"# Auto-generated by datum/compile_datum.py — Qt6/qt6ct DATUM ({pal_name}) palette (#AARRGGBB)\n"
        f"# Primary action foreground: {sig_fg} on {h['signal']}\n"
        "[ColorScheme]\n"
        f"active_colors={', '.join(active)}\n"
        f"disabled_colors={', '.join(disabled)}\n"
        f"inactive_colors={', '.join(inactive)}\n"
    )


def generate_qt6_qss(data: dict, pal_name: str) -> str:
    """Qt QSS supports #AARRGGBB directly (Part C §1) and enforces DATUM geometry & neutral toggles."""
    pal = data["palettes"][pal_name]
    sp = data["spatial"]
    h = {k: hex_argb8(v) for k, v in pal.items()}
    sig_fg = h[signal_fg_token(data, pal_name)]
    r_seam = f"{sp['radius_seam_dp']}px"
    r_well = f"{sp['radius_well_dp']}px"
    r_btn = f"{sp['radius_button_dp']}px"
    return f"""/* Auto-generated by datum/compile_datum.py — Qt6 DATUM ({pal_name}) stylesheet (#AARRGGBB) */
QWidget {{
  background-color: {h["ground"]};
  color: {h["ink"]};
  selection-background-color: {h["signal_wash"]};
  selection-color: {h["ink"]};
}}

QMenuBar, QToolBar, QStatusBar {{
  background-color: {h["ground"]};
  color: {h["ink"]};
  border-bottom: 1px solid {h["rule"]};
}}

QLineEdit, QPlainTextEdit, QTextEdit, QSpinBox, QComboBox, QAbstractItemView {{
  background-color: {h["well"]};
  color: {h["ink"]};
  border: 1px solid {h["rule"]};
  border-radius: {r_well};
  padding: 4px 8px;
}}

QLineEdit:focus, QPlainTextEdit:focus, QTextEdit:focus, QComboBox:focus {{
  border: 1px solid {h["rule_active"]};
}}

QPushButton, QToolButton {{
  background-color: {h["plate"]};
  color: {h["ink"]};
  border: 1px solid {h["rule"]};
  border-radius: {r_btn};
  padding: 5px 12px;
}}

QPushButton:hover, QToolButton:hover {{
  background-color: {h["plate_hover"]};
  border-color: {h["rule_active"]};
}}

QPushButton:default {{
  background-color: {h["signal"]};
  color: {sig_fg};
  border-color: {h["signal"]};
}}

/* Checkboxes & radios remain neutral (rule_active + ink), never vermilion */
QCheckBox::indicator, QRadioButton::indicator {{
  width: 14px;
  height: 14px;
  background-color: {h["well"]};
  border: 1px solid {h["rule"]};
  border-radius: {r_well};
}}

QCheckBox::indicator:checked, QRadioButton::indicator:checked {{
  background-color: {h["rule_active"]};
  border: 1px solid {h["ink"]};
}}

QAbstractItemView::item:selected {{
  background-color: {h["signal_wash"]};
  color: {h["ink"]};
  border-left: 2px solid {h["signal"]};
}}

QTabBar::tab {{
  background-color: {h["ground"]};
  color: {h["ink_secondary"]};
  border-right: 1px solid {h["rule"]};
  border-bottom: 2px solid transparent;
  border-radius: {r_seam};
  padding: 6px 14px;
}}

QTabBar::tab:selected {{
  background-color: {h["signal_wash"]};
  color: {h["ink"]};
  border-bottom: 2px solid {h["signal"]};
}}

QMenu {{
  background-color: {h["plate"]};
  color: {h["ink"]};
  border: 1px solid {h["rule_active"]};
  border-radius: {r_well};
}}

QMenu::item:selected {{
  background-color: {h["plate_hover"]};
}}

QWidget:disabled {{
  color: {h["ink_muted"]};
}}
"""


def generate_foot_ini(data: dict, pal_name: str) -> str:
    pal = data["palettes"][pal_name]
    b = {k: hex_rgb_bare(v) for k, v in pal.items()}
    # R14 (audit F-20): the 16-color ANSI mapping comes from ansi_palette() — the same
    # function check_accessibility gates, so generator and gate can never diverge.
    a = {k: hex_rgb_bare(v) for k, v in ansi_palette(pal_name, pal).items()}
    sig_fg = b[signal_fg_token(data, pal_name)]
    t0 = data["typography"]["scale"]["t0_instrument"]["phone_sp"]
    # Part B4: Terminal uses well ground, ink text, tabular mono
    return f"""# Auto-generated by datum/compile_datum.py — foot terminal DATUM ({pal_name})
[main]
font=monospace:size={t0}
pad=10x8
dpi-aware=yes

[cursor]
style=block
color={b["well"]} {b["ink"]}

[colors]
alpha=1.0
background={b["well"]}
foreground={b["ink"]}
selection-foreground={sig_fg}
selection-background={b["signal"]}
search-box-no-match={b["ground"]} {b["stop"]}
search-box-match={b["ground"]} {b["proven"]}

regular0={a["regular0"]}
regular1={a["regular1"]}
regular2={a["regular2"]}
regular3={a["regular3"]}
regular4={a["regular4"]}
regular5={a["regular5"]}
regular6={a["regular6"]}
regular7={a["regular7"]}

bright0={a["bright0"]}
bright1={a["bright1"]}
bright2={a["bright2"]}
bright3={a["bright3"]}
bright4={a["bright4"]}
bright5={a["bright5"]}
bright6={a["bright6"]}
bright7={a["bright7"]}
"""


def generate_fonts_conf(data: dict) -> str:
    """Part C §4: overlay fonts.conf includes /etc/fonts/fonts.conf; used via FONTCONFIG_FILE."""
    human_list = [f for f in data["typography"]["human_fallbacks"] if f != "sans-serif"]
    mono_list = [f for f in data["typography"]["instrument_fallbacks"] if f != "monospace"]
    human_pref = "\n".join(f"      <family>{f}</family>" for f in data["typography"]["human_fallbacks"])
    mono_pref = "\n".join(f"      <family>{f}</family>" for f in data["typography"]["instrument_fallbacks"])
    human_top = "\n".join(f"      <string>{f}</string>" for f in human_list[:2])
    mono_top = "\n".join(f"      <string>{f}</string>" for f in mono_list[:2])
    return f"""<?xml version="1.0"?>
<!DOCTYPE fontconfig SYSTEM "urn:fontconfig:fonts.dtd">
<!-- Auto-generated by datum/compile_datum.py — Part C §4 -->
<!-- Export FONTCONFIG_FILE=/opt/entropic/datum/etc/fonts/fonts.conf (never FONTCONFIG_PATH) -->
<fontconfig>
  <include ignore_missing="yes">/etc/fonts/fonts.conf</include>
  <dir>/opt/entropic/datum/share/fonts</dir>

  <match target="font">
    <edit name="antialias" mode="assign"><bool>true</bool></edit>
    <edit name="hinting" mode="assign"><bool>true</bool></edit>
    <edit name="hintstyle" mode="assign"><const>hintslight</const></edit>
    <edit name="rgba" mode="assign"><const>none</const></edit>
  </match>

  <!-- Override distro 60-latin.conf defaults for generic sans-serif / monospace without clobbering explicit families -->
  <match target="pattern">
    <test qual="any" name="family"><string>sans-serif</string></test>
    <edit name="family" mode="prepend" binding="strong">
{human_top}
    </edit>
  </match>

  <match target="pattern">
    <test qual="any" name="family"><string>monospace</string></test>
    <edit name="family" mode="prepend" binding="strong">
{mono_top}
    </edit>
  </match>

  <alias>
    <family>sans-serif</family>
    <prefer>
{human_pref}
    </prefer>
  </alias>

  <alias>
    <family>monospace</family>
    <prefer>
{mono_pref}
    </prefer>
  </alias>
</fontconfig>
"""


def build_all_outputs(data: dict) -> Dict[Path, str]:
    outputs: Dict[Path, str] = {}
    outputs[GEN_DIR / "include/datum_tokens.h"] = generate_datum_tokens_h(data)
    outputs[GEN_DIR / "include/datum_fonts.h"] = generate_datum_fonts_h(data)

    for pal_name, dir_name, label in [
        ("graphite", "DATUM", "ENTROPIC // DATUM Graphite Matte"),
        ("paper", "DATUM-Paper", "ENTROPIC // DATUM Drafting Paper"),
    ]:
        tdir = GEN_DIR / "share/themes" / dir_name
        outputs[tdir / "index.theme"] = generate_index_theme(dir_name, label)
        outputs[tdir / "gtk-3.0/gtk.css"] = generate_gtk_css(data, pal_name, 3)
        outputs[tdir / "gtk-4.0/gtk.css"] = generate_gtk_css(data, pal_name, 4)
        outputs[tdir / "gtk-4.0/libadwaita-override.css"] = generate_libadwaita_override_css(data, pal_name)

    outputs[GEN_DIR / "share/qt6ct/colors/DATUM.conf"] = generate_qt6ct_colors(data, "graphite")
    outputs[GEN_DIR / "share/qt6ct/colors/DATUM-Paper.conf"] = generate_qt6ct_colors(data, "paper")
    outputs[GEN_DIR / "share/qt6ct/qss/datum.qss"] = generate_qt6_qss(data, "graphite")
    outputs[GEN_DIR / "share/qt6ct/qss/datum-paper.qss"] = generate_qt6_qss(data, "paper")

    outputs[GEN_DIR / "etc/xdg/foot/foot.ini"] = generate_foot_ini(data, "graphite")
    outputs[GEN_DIR / "etc/xdg/foot/foot-paper.ini"] = generate_foot_ini(data, "paper")
    outputs[GEN_DIR / "etc/fonts/fonts.conf"] = generate_fonts_conf(data)
    return outputs


def _flat_css_blocks(content: str):
    """Yield (selector_text, body_text) for each flat top-level CSS/QSS rule.

    The generated stylesheets are machine-written and never nest braces, so splitting
    on '}' and then on the first '{' recovers exactly one (selector, body) pair per
    rule. Braceless statements (@define-color ..., @import ...) fall outside any body
    and are therefore invisible to scope checks that inspect bodies only.
    """
    for chunk in content.split("}"):
        if "{" not in chunk:
            continue
        sel, body = chunk.split("{", 1)
        yield sel, body


def audit_generated_laws(outputs: Dict[Path, str], data: dict) -> List[str]:
    errors: List[str] = []
    # R14 (audit M-45): each pattern below was demonstrated passing through the old
    # checker. Gradients now cover the Qt-native and conic/repeating spellings.
    banned_css_patterns = [
        (r"box-shadow\s*:", "box-shadow forbidden by DATUM Law 1"),
        (r"text-shadow\s*:", "text-shadow forbidden by DATUM Law 1"),
        (r"(?:linear|radial|conic|repeating-linear|repeating-radial|qlineargradient)-gradient\s*\(", "gradient forbidden by DATUM Law 2"),
        (r"backdrop-filter\s*:", "backdrop-filter blur forbidden by DATUM Law 1"),
        (r"text-transform\s*:\s*uppercase", "ALL-CAPS forbidden by DATUM Law 3"),
    ]
    hex8_re = re.compile(r"#[0-9A-Fa-f]{8}\b")
    # M-45: 3-5 digit hex (#E05B, #E05, #E05B2) previously passed the 8-digit-only ban.
    hex35_re = re.compile(r"#[0-9A-Fa-f]{3,5}(?![0-9A-Fa-f])")
    # M-45: multi-value radius ("border-radius: 2px 12px") and -gtk-outline-radius
    # previously escaped the single-value check.
    radius_val_re = re.compile(r"(?:-gtk-outline-)?border-radius\s*:\s*([^;}]+)")

    muted_hexes = {hex_argb(pal["ink_muted"]).upper() for pal in data["palettes"].values()}
    signal_refs = ["@datum_signal"]

    for path, content in outputs.items():
        rel = path.relative_to(REPO_ROOT)
        # M-45: .conf/.ini/.theme outputs were never scanned at all — run the generic
        # banned-pattern sweep over every generated text artifact.
        if path.suffix in (".css", ".qss", ".conf", ".ini", ".theme"):
            for pat, msg in banned_css_patterns:
                if re.search(pat, content, re.IGNORECASE):
                    errors.append(f"{rel}: {msg}")

        if path.suffix in (".css", ".qss"):
            for m in radius_val_re.finditer(content):
                for num in re.findall(r"(\d+)\s*px", m.group(1)):
                    if int(num) > 4:
                        errors.append(f"{rel}: border-radius value '{m.group(1).strip()}' has {num}px > 4px")
                        break

            # M-45/F-21: ink_muted is reserved for :disabled/:insensitive styling. A
            # block whose body references the token must say so in its selector.
            # (The switch-slider regression shipped for exactly this reason.)
            for sel, body in _flat_css_blocks(content):
                if "@datum_ink_muted" in body or any(h in body.upper() for h in muted_hexes):
                    if not re.search(r"disabled|insensitive", sel, re.IGNORECASE):
                        errors.append(f"{rel}: ink_muted used outside :disabled/:insensitive in selector '{sel.strip()[:80]}'")
                # M-45: the switch ON state must stay strictly neutral (NEVER signal).
                if re.search(r"switch\s*:\s*checked", sel):
                    if any(ref in body for ref in signal_refs):
                        errors.append(f"{rel}: switch:checked block references the signal accent (must stay neutral)")

        if path.suffix == ".css":
            if hex8_re.search(content):
                errors.append(f"{rel}: 8-digit hex (#AARRGGBB/#RRGGBBAA) forbidden in CSS; use rgba()")
            if hex35_re.search(content):
                errors.append(f"{rel}: short-form hex (#RGB/#RGBA) forbidden in CSS; use #RRGGBB or rgba()")
            if "gtk.css" == path.name:
                pal_key = "paper" if "DATUM-Paper" in str(path) else "graphite"
                want_wash = css_color(data["palettes"][pal_key]["signal_wash"])
                want_scrim = css_color(data["palettes"][pal_key]["scrim"])
                if want_wash not in content:
                    errors.append(f"{rel}: missing vermilion rgba wash {want_wash}")
                if want_scrim not in content:
                    errors.append(f"{rel}: missing rgba scrim {want_scrim}")

    return errors


def check_kotlin_and_xml_parity(data: dict) -> List[str]:
    errors: List[str] = []
    g = data["palettes"]["graphite"]
    p = data["palettes"]["paper"]
    hud = data["hud"]

    expected_kt_constants = {
        "HEX_GROUND": hex_argb(g["ground"]),
        "HEX_WELL": hex_argb(g["well"]),
        "HEX_PLATE": hex_argb(g["plate"]),
        "HEX_PLATE_HOVER": hex_argb(g["plate_hover"]),
        "HEX_RULE": hex_argb(g["rule"]),
        "HEX_RULE_ACTIVE": hex_argb(g["rule_active"]),
        "HEX_INK": hex_argb(g["ink"]),
        "HEX_INK_SECONDARY": hex_argb(g["ink_secondary"]),
        "HEX_INK_MUTED": hex_argb(g["ink_muted"]),
        "HEX_SIGNAL": hex_argb(g["signal"]),
        "HEX_SIGNAL_WASH": hex_argb(g["signal_wash"]),
        "HEX_PROVEN": hex_argb(g["proven"]),
        "HEX_CAUTION": hex_argb(g["caution"]),
        "HEX_STOP": hex_argb(g["stop"]),
        "HEX_SCRIM": hex_argb(g["scrim"]),
        "HEX_PAPER_GROUND": hex_argb(p["ground"]),
        "HEX_PAPER_WELL": hex_argb(p["well"]),
        "HEX_PAPER_PLATE": hex_argb(p["plate"]),
        "HEX_PAPER_PLATE_HOVER": hex_argb(p["plate_hover"]),
        "HEX_PAPER_RULE": hex_argb(p["rule"]),
        "HEX_PAPER_RULE_ACTIVE": hex_argb(p["rule_active"]),
        "HEX_PAPER_INK": hex_argb(p["ink"]),
        "HEX_PAPER_INK_SECONDARY": hex_argb(p["ink_secondary"]),
        "HEX_PAPER_INK_MUTED": hex_argb(p["ink_muted"]),
        "HEX_PAPER_SIGNAL": hex_argb(p["signal"]),
        "HEX_PAPER_SIGNAL_WASH": hex_argb(p["signal_wash"]),
        "HEX_PAPER_PROVEN": hex_argb(p["proven"]),
        "HEX_PAPER_CAUTION": hex_argb(p["caution"]),
        "HEX_PAPER_STOP": hex_argb(p["stop"]),
        "HEX_PAPER_SCRIM": hex_argb(p["scrim"]),
        "HEX_HUD_GROUND": hex_argb(hud["ground"]),
        "HEX_HUD_RULE": hex_argb(hud["rule"]),
        "HEX_HUD_INK": hex_argb(hud["ink"]),
        # R6-24: the HUD secondary ink was the one color token absent from this map —
        # a drifted HEX_HUD_INK_SECONDARY would have passed parity silently.
        "HEX_HUD_INK_SECONDARY": hex_argb(hud["ink_secondary"]),
    }

    kt_targets = [
        REPO_ROOT / "app/src/main/kotlin/com/entropic/linux/ui/datum/DatumTokens.kt",
        REPO_ROOT.parent / "EntropicUI/app/src/main/kotlin/com/entropic/ui/DatumTokens.kt",
    ]
    const_re = re.compile(r'const\s+val\s+(HEX_[A-Z0-9_]+)\s*=\s*"(#[0-9A-Fa-f]{6,8})"')

    for kt_path in kt_targets:
        if not kt_path.is_file():
            continue
        found = dict(const_re.findall(kt_path.read_text(encoding="utf-8")))
        for k, want in expected_kt_constants.items():
            got = found.get(k)
            if got is None:
                errors.append(f"{kt_path}: missing constant {k} (expected {want})")
            elif got.upper() != want.upper():
                errors.append(f"{kt_path}: {k} = {got}, expected {want}")

    # R15 (audit F-24): raw token-valued literals in UI code were invisible to the
    # parity scan above (which only validates the DatumTokens.kt constants themselves)
    # — a token change would silently desync every hardcoded copy of that color.
    # Scan every Kotlin source for quoted literals equal to a DATUM token value; they
    # must reference DatumTokens.HEX_* instead. DatumTokens.kt is the one sanctioned
    # home of these strings.
    token_values = {v.upper(): k for k, v in expected_kt_constants.items()}
    token_values["#E6111214"] = "HEX_GROUND_WASH"  # r14/F-23 composite: ground at 90% alpha
    ui_literal_re = re.compile(r'"(#[0-9A-Fa-f]{6,8})"')
    for kt_path in sorted((REPO_ROOT / "app/src/main/kotlin").rglob("*.kt")):
        if kt_path.name == "DatumTokens.kt":
            continue
        kt_text = kt_path.read_text(encoding="utf-8")
        for m in ui_literal_re.finditer(kt_text):
            const = token_values.get(m.group(1).upper())
            if const is not None:
                errors.append(
                    f"{kt_path}: raw DATUM literal {m.group(1)} — use DatumTokens.{const} "
                    f"(raw copies silently desync when the token changes)"
                )

    # Check EntropicLinux colors.xml
    colors_xml = REPO_ROOT / "app/src/main/res/values/colors.xml"
    if colors_xml.is_file():
        xml_text = colors_xml.read_text(encoding="utf-8")
        xml_map = dict(re.findall(r'<color\s+name="(datum_[a-z_]+)">(#[0-9A-Fa-f]{6,8})</color>', xml_text))
        for tok_key, tok in g.items():
            cname = f"datum_{tok_key}"
            want = hex_argb(tok)
            got = xml_map.get(cname)
            if got is None:
                errors.append(f"{colors_xml}: missing {cname} (expected {want})")
            elif got.upper() != want.upper():
                errors.append(f"{colors_xml}: {cname} = {got}, expected {want}")
        # R6-24: the HUD palette (datum_hud_*) was unverified — the old loop only walked
        # the graphite palette, so a drifted HUD color in colors.xml passed parity.
        for tok_key, tok in hud.items():
            cname = f"datum_hud_{tok_key}"
            want = hex_argb(tok)
            got = xml_map.get(cname)
            if got is None:
                errors.append(f"{colors_xml}: missing {cname} (expected {want})")
            elif got.upper() != want.upper():
                errors.append(f"{colors_xml}: {cname} = {got}, expected {want}")

    # R6-24: spatial-token parity. Most JSON `*_dp` spatial values are mirrored as
    # <UPPER_NAME>_DP constants in DatumTokens.kt and must carry the same numbers.
    # The exceptions below are deliberate:
    #   - sheet_min/sheet_max_width_dp live as dp() literals in DatumAnchors.kt (checked next);
    #   - dock_tile_*_dp have no Kotlin consumer at all — they are consumed guest-side via the
    #     generated datum_tokens.h, which is produced from this same JSON in the same run.
    kt_tokens = REPO_ROOT / "app/src/main/kotlin/com/entropic/linux/ui/datum/DatumTokens.kt"
    spatial = data.get("spatial", {})
    SPATIAL_NOT_IN_KOTLIN = {"sheet_min_width_dp", "sheet_max_width_dp", "dock_tile_phone_dp", "dock_tile_tv_dp"}
    if kt_tokens.is_file():
        kt_text = kt_tokens.read_text(encoding="utf-8")
        for key, val in sorted(spatial.items()):
            if not key.endswith("_dp") or key in SPATIAL_NOT_IN_KOTLIN:
                continue
            const_name = key.upper()
            m = re.search(rf'const\s+val\s+{const_name}\s*=\s*([0-9]+(?:\.[0-9]+)?)f?', kt_text)
            if m is None:
                errors.append(f"{kt_tokens}: missing spatial constant {const_name} (JSON spatial.{key} = {val})")
            elif float(m.group(1)) != float(val):
                errors.append(f"{kt_tokens}: {const_name} = {m.group(1)}, expected {val} (JSON spatial.{key})")

    # R6-24: the sheet width band and the compact breakpoint are hardcoded dp() literals in
    # DatumAnchors.kt — if their JSON tokens move, these literals must move with them.
    anchors_kt = REPO_ROOT / "app/src/main/kotlin/com/entropic/linux/ui/datum/DatumAnchors.kt"
    if anchors_kt.is_file():
        lit_set = set(re.findall(r'DatumTokens\.dp\(context,\s*([0-9]+)\)', anchors_kt.read_text(encoding="utf-8")))
        for key in ("sheet_min_width_dp", "sheet_max_width_dp", "compact_width_breakpoint_dp"):
            val = spatial.get(key)
            if val is None:
                continue
            if str(int(val)) not in lit_set:
                errors.append(
                    f"{anchors_kt}: no DatumTokens.dp(context, {int(val)}) literal found — "
                    f"spatial.{key} is not reflected in the anchor math"
                )

    # R14 (audit F-23): motion + TV-scale had NO parity check — MOTION_SHEET_MS and
    # TV_SCALE_MULTIPLIER are the only consumers of their JSON keys, so a JSON change
    # would silently strand both constants (an unowned drift surface).
    if kt_tokens.is_file():
        kt_text_motion = kt_tokens.read_text(encoding="utf-8")
        for key, const_name in (("motion_sheet_ms", "MOTION_SHEET_MS"), ("tv_scale_multiplier", "TV_SCALE_MULTIPLIER")):
            val = spatial.get(key)
            if val is None:
                continue
            m = re.search(rf'const\s+val\s+{const_name}\s*=\s*([0-9]+(?:\.[0-9]+)?)f?L?', kt_text_motion)
            if m is None:
                errors.append(f"{kt_tokens}: missing constant {const_name} (JSON spatial.{key} = {val})")
            elif float(m.group(1)) != float(val):
                errors.append(f"{kt_tokens}: {const_name} = {m.group(1)}, expected {val} (JSON spatial.{key})")

    # R14 (audit F-23): the raw-hex scan covered ONLY SystemsQuickSwitcher.kt while
    # 266 token-duplicating literals sat invisible across the app — a token change in
    # this JSON would silently leave every hardcoded copy rendering the old color,
    # and three genuinely off-token colors shipped (#E6111214, #99000000,
    # #24D4A14A). Scan every Kotlin/XML source under app/src/main:
    #   - a literal whose value is in the CURRENT token set passes (in-sync duplicate);
    #   - DatumTokens.kt (token definitions) and res/drawable*/ vector artwork are exempt;
    #   - anything else is either an off-token color or a STALE duplicate of a moved
    #     token, and must become a DatumTokens constant / @color resource.
    SANCTIONED_NON_TOKEN_HEXES = {
        # caution (#D4A14A) at the signal_wash alpha 0x24 — Android XML cannot compose
        # alpha over a @color reference, so entropic_amber_dim is expressed as one literal.
        "#24D4A14A",
        # pure-black display-canvas letterbox behind the live HWC surface (video
        # dead-space convention; deliberately not a surface color token).
        "#000000",
    }
    token_hex_set = set()
    for pal in list(data["palettes"].values()) + [data["hud"]]:
        for tok in pal.values():
            token_hex_set.add(hex_argb(tok).upper())
            token_hex_set.add(hex_argb8(tok).upper())
            token_hex_set.add(f"#{tok['r']:02X}{tok['g']:02X}{tok['b']:02X}".upper())
    kt_hex_re = re.compile(r'"(#[0-9A-Fa-f]{6,8})"')
    app_root = REPO_ROOT / "app/src/main"
    for kt_path in sorted(app_root.rglob("*.kt")):
        if kt_path.name == "DatumTokens.kt":
            continue
        bad = [m for m in kt_hex_re.findall(kt_path.read_text(encoding="utf-8")) if m.upper() not in token_hex_set]
        if bad:
            errors.append(
                f"{kt_path.relative_to(REPO_ROOT)}: off-token raw hex literal(s) {sorted(set(bad))[:5]} — "
                f"use DatumTokens constants"
            )
    xml_attr_re = re.compile(r'"(#[0-9A-Fa-f]{6,8})"')
    xml_val_re = re.compile(r'>(#[0-9A-Fa-f]{6,8})<')
    for xml_path in sorted(app_root.rglob("*.xml")):
        rel_parts = xml_path.relative_to(app_root).parts
        if rel_parts and rel_parts[0] == "res" and len(rel_parts) > 1 and rel_parts[1].startswith("drawable"):
            continue  # vector icon artwork (distro brand colors) — not DATUM surfaces
        text = xml_path.read_text(encoding="utf-8")
        bad = []
        for m in xml_attr_re.findall(text):
            if m.upper() not in token_hex_set and m.upper() not in SANCTIONED_NON_TOKEN_HEXES:
                bad.append(m)
        if xml_path.name == "colors.xml":
            # <color> definitions: datum_* entries are parity-checked above; every
            # other raw-hex value must be a token value or a SANCTIONED composite.
            for m in xml_val_re.findall(text):
                if m.upper() not in token_hex_set and m.upper() not in SANCTIONED_NON_TOKEN_HEXES:
                    bad.append(m)
        if bad:
            errors.append(
                f"{xml_path.relative_to(REPO_ROOT)}: off-token raw hex literal(s) {sorted(set(bad))[:5]} — "
                f"use @color/datum_* resources"
            )

    return errors


def run_c_pixel_gate(render_png: Path | None = None) -> List[str]:
    """Compile a C11 harness against generated datum_tokens.h & datum_fonts.h to prove Phase 1 exit gate."""
    errors: List[str] = []
    c_src = r"""
#include <stdio.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "datum_tokens.h"
#include "datum_fonts.h"

static void put_px(uint32_t *fb, int w, int h, int x, int y, uint32_t col) {
    if (x < 0 || y < 0 || x >= w || y >= h) return;
    fb[y * w + x] = col;
}

static void fill_rect(uint32_t *fb, int w, int h, int x, int y, int rw, int rh, uint32_t col) {
    for (int j = y; j < y + rh; j++) {
        for (int i = x; i < x + rw; i++) {
            put_px(fb, w, h, i, j, datum_blend_bgrx(fb[j * w + i], col));
        }
    }
}

static void draw_text(uint32_t *fb, int w, int h, const DatumFontAtlas *font, int x, int y_base, const char *s, uint32_t fg) {
    int pen = x;
    const char *p = s;
    uint32_t cp;
    while ((cp = datum_utf8_next(&p)) != 0u) {
        const DatumGlyph *g = datum_font_find_glyph(font, cp);
        if (!g) continue;
        const uint8_t *bm = &k_datum_font_alpha_pool[g->bitmap_offset];
        for (int row = 0; row < g->height; row++) {
            for (int col = 0; col < g->width; col++) {
                uint8_t a = bm[row * g->width + col];
                if (a == 0u) continue;
                int px = pen + g->xoff + col;
                int py = y_base + g->yoff + row;
                if (px >= 0 && py >= 0 && px < w && py < h) {
                    fb[py * w + px] = datum_blend_alpha_bgrx(fb[py * w + px], fg, a);
                }
            }
        }
        pen += g->advance;
    }
}

int main(int argc, char **argv) {
    const DatumPalette *g = datum_palette(0);
    const DatumPalette *p = datum_palette(1);

    /* 1. Verify signal_wash blends VERMILION (red dominant over green & blue), NOT broken blue/cyan! */
    uint32_t g_wash = datum_blend_bgrx(g->plate, g->signal_wash);
    uint8_t wr = (g_wash >> 16) & 0xFFu, wg = (g_wash >> 8) & 0xFFu, wb = g_wash & 0xFFu;
    if (!(wr > wg + 15 && wr > wb + 20)) {
        fprintf(stderr, "FAIL: graphite signal_wash not vermilion! rgb=(%u,%u,%u)\n", wr, wg, wb);
        return 1;
    }
    uint32_t p_wash = datum_blend_bgrx(p->plate, p->signal_wash);
    uint8_t pwr = (p_wash >> 16) & 0xFFu, pwg = (p_wash >> 8) & 0xFFu, pwb = p_wash & 0xFFu;
    if (!(pwr > pwg + 10 && pwr > pwb + 15)) {
        fprintf(stderr, "FAIL: paper signal_wash not vermilion! rgb=(%u,%u,%u)\n", pwr, pwg, pwb);
        return 1;
    }

    /* 2. Verify scrim actually dims plate (~54% dark on graphite, ~40% dim on paper) */
    uint32_t g_scrim = datum_blend_bgrx(g->ink, g->scrim);
    uint8_t gr = (g_scrim >> 16) & 0xFFu;
    uint8_t ir = (g->ink >> 16) & 0xFFu;
    if (!(gr < (ir / 2) && gr > (ir / 3))) {
        fprintf(stderr, "FAIL: graphite scrim dimming out of range: ink_r=%u dimmed_r=%u\n", ir, gr);
        return 1;
    }
    uint32_t p_scrim = datum_blend_bgrx(p->plate, p->scrim);
    uint8_t pr = (p_scrim >> 16) & 0xFFu;
    uint8_t pir = (p->plate >> 16) & 0xFFu;
    if (!(pr < (pir * 7 / 10) && pr > (pir * 5 / 10))) {
        fprintf(stderr, "FAIL: paper scrim dimming out of range: plate_r=%u dimmed_r=%u\n", pir, pr);
        return 1;
    }

    /* 3. Verify tabular mono numerals have identical advance across 0..9 */
    const DatumFontAtlas *m1 = datum_font_select(0, 0);
    const DatumFontAtlas *mtv = datum_font_select(0, 1);
    int16_t adv0 = datum_font_find_glyph(m1, '0')->advance;
    int16_t adv0_tv = datum_font_find_glyph(mtv, '0')->advance;
    for (uint32_t d = '1'; d <= '9'; d++) {
        if (datum_font_find_glyph(m1, d)->advance != adv0 ||
            datum_font_find_glyph(mtv, d)->advance != adv0_tv) {
            fprintf(stderr, "FAIL: mono digits not tabular!\n");
            return 1;
        }
    }

    /* 4. Optional PPM proof render for visual verification */
    if (argc > 1 && argv[1][0] != '\0') {
        const int W = 720, H = 320;
        uint32_t *fb = (uint32_t *)calloc((size_t)(W * H), sizeof(uint32_t));
        for (int side = 0; side < 2; side++) {
            const DatumPalette *pal = datum_palette(side);
            int ox = side * 360;
            fill_rect(fb, W, H, ox, 0, 360, H, pal->ground);
            /* Band 1 spine */
            fill_rect(fb, W, H, ox, 0, 360, DATUM_RAIL_H_PHONE_DP, pal->ground);
            fill_rect(fb, W, H, ox, DATUM_RAIL_H_PHONE_DP - 1, 360, 1, pal->rule);
            draw_text(fb, W, H, datum_font_select(1, 0), ox + 14, 25, "Applications", pal->ink);
            draw_text(fb, W, H, datum_font_select(0, 0), ox + 150, 24, "14:22 · 0123456789", pal->ink);
            /* Welded L1 sheet with selected row (2px vermilion tick + vermilion wash) */
            fill_rect(fb, W, H, ox + 16, DATUM_RAIL_H_PHONE_DP, 220, 160, pal->plate);
            fill_rect(fb, W, H, ox + 16, DATUM_RAIL_H_PHONE_DP, 220, 1, pal->rule_active);
            fill_rect(fb, W, H, ox + 16, DATUM_RAIL_H_PHONE_DP + 159, 220, 1, pal->rule_active);
            fill_rect(fb, W, H, ox + 16, DATUM_RAIL_H_PHONE_DP + 12, 220, 32, pal->signal_wash);
            fill_rect(fb, W, H, ox + 16, DATUM_RAIL_H_PHONE_DP + 12, 2, 32, pal->signal);
            draw_text(fb, W, H, datum_font_select(2, 0), ox + 28, DATUM_RAIL_H_PHONE_DP + 33, "Selected row (wash)", pal->ink);
            /* Primary button (ground on signal) */
            fill_rect(fb, W, H, ox + 28, DATUM_RAIL_H_PHONE_DP + 60, 140, 32, pal->signal);
            draw_text(fb, W, H, datum_font_select(1, 0), ox + 44, DATUM_RAIL_H_PHONE_DP + 81, "Primary action", pal->signal_fg);
            /* Neutral switch ON (rule_active + ink, NEVER vermilion) */
            fill_rect(fb, W, H, ox + 28, DATUM_RAIL_H_PHONE_DP + 108, 36, 18, pal->rule_active);
            fill_rect(fb, W, H, ox + 47, DATUM_RAIL_H_PHONE_DP + 110, 15, 14, pal->ink);
            draw_text(fb, W, H, datum_font_select(1, 0), ox + 74, DATUM_RAIL_H_PHONE_DP + 122, "Neutral toggle", pal->ink_secondary);
            /* Scrim strip below spine on right */
            fill_rect(fb, W, H, ox + 250, DATUM_RAIL_H_PHONE_DP + 12, 94, 140, pal->plate);
            draw_text(fb, W, H, datum_font_select(1, 0), ox + 260, DATUM_RAIL_H_PHONE_DP + 45, "Scrim", pal->ink);
            fill_rect(fb, W, H, ox + 250, DATUM_RAIL_H_PHONE_DP + 12, 94, 140, pal->scrim);
            /* Recessed well */
            fill_rect(fb, W, H, ox + 16, 224, 328, 76, pal->well);
            draw_text(fb, W, H, datum_font_select(3, 0), ox + 26, 256, side == 0 ? "Graphite Matte" : "Drafting Paper", pal->ink);
            draw_text(fb, W, H, datum_font_select(0, 0), ox + 26, 282, "wash=vermilion  scrim=dimmed  tnum=ok", pal->proven);
        }
        FILE *f = fopen(argv[1], "wb");
        if (f) {
            fprintf(f, "P6\n%d %d\n255\n", W, H);
            for (int i = 0; i < W * H; i++) {
                uint32_t px = fb[i];
                uint8_t rgb[3] = { (uint8_t)((px >> 16) & 0xFFu), (uint8_t)((px >> 8) & 0xFFu), (uint8_t)(px & 0xFFu) };
                fwrite(rgb, 1, 3, f);
            }
            fclose(f);
        }
        free(fb);
    }

    printf("C_PIXEL_GATE OK: graphite_wash=(%u,%u,%u) paper_wash=(%u,%u,%u) scrim_r=%u/%u tabular_adv=%d/%d\n",
           wr, wg, wb, pwr, pwg, pwb, gr, ir, adv0, adv0_tv);
    return 0;
}
"""
    with tempfile.TemporaryDirectory() as td:
        td_path = Path(td)
        src_file = td_path / "gate.c"
        bin_file = td_path / "gate"
        ppm_file = td_path / "proof.ppm"
        src_file.write_text(c_src, encoding="utf-8")

        cmd = [
            "gcc", "-std=c11", "-Wall", "-Wextra", "-Werror",
            f"-I{GEN_DIR / 'include'}",
            str(src_file), "-o", str(bin_file),
        ]
        res = subprocess.run(cmd, capture_output=True, text=True)
        if res.returncode != 0:
            errors.append(f"C header compile failed:\n{res.stderr}")
            return errors

        run_args = [str(bin_file), str(ppm_file) if render_png else ""]
        run_res = subprocess.run(run_args, capture_output=True, text=True)
        if run_res.returncode != 0:
            errors.append(f"C pixel gate failed:\n{run_res.stderr}")
            return errors
        print(run_res.stdout.strip())

        if render_png and ppm_file.is_file():
            from PIL import Image
            render_png.parent.mkdir(parents=True, exist_ok=True)
            Image.open(ppm_file).save(render_png)
            print(f"Rendered Phase 1 visual gate proof -> {render_png}")

    return errors


def check_presentd_compliance() -> List[str]:
    """Verify Part C §7 (wl-presentd) + A3 (x11-shell): zero pack_bgrx/raw color
    literals/k_font5x7 in both pure-C DATUM shells, static aarch64 ELF prebuilts,
    and A1 srcsum contract files matching the CURRENT sources (drift detection)."""
    errors: List[str] = []
    for src_path, bin_path in ((WL_PRESENTD_SRC, WL_PRESENTD_BIN), (X11_SHELL_SRC, X11_SHELL_BIN)):
        if not src_path.is_file():
            errors.append(f"Missing {src_path}")
            continue

        src = src_path.read_text(encoding="utf-8")
        # Strip comments so docstrings citing the rule itself do not false-positive
        src_no_comments = re.sub(r"/\*.*?\*/", "", src, flags=re.S)
        src_no_comments = re.sub(r"//.*", "", src_no_comments)

        if re.search(r"\bpack_bgrx\s*\(", src_no_comments):
            errors.append(f"{src_path}: forbidden pack_bgrx() call found")
        if re.search(r"\bk_font5x7\b", src_no_comments):
            errors.append(f"{src_path}: forbidden legacy k_font5x7 table found")
        if '"datum_tokens.h"' not in src or '"datum_fonts.h"' not in src:
            errors.append(f"{src_path}: must include generated datum_tokens.h and datum_fonts.h")
        css_hex = re.findall(r'"#[0-9A-Fa-f]{6,8}"', src_no_comments)
        if css_hex:
            errors.append(f"{src_path}: raw hex color literal(s) found: {css_hex[:5]}")
        # R14 (audit M-46): the old scan only caught 0xFF-prefixed ARGB literals, so a
        # color written as 0x24E05A2Bu (RGBA order), 0xE05A2B (no alpha) or any
        # non-0xFF-alpha form passed. Ban EVERY 6/8-digit 0x literal that is not in
        # the audited allowlist below (Wayland server object-ID bases + wire magics).
        # Decimal- or shift-built colors remain beyond a static scan by design.
        HEX_LITERAL_ALLOWLIST = {
            "0XFF000000",   # Wayland server object ID base
            "0XFF100000",   # Wayland server object ID base (xdg segment)
            "0X454E5432",   # wire magic "ENT2"
            "0X34325258",   # wl-presentd hello magic
            "0X34325241",   # wl-presentd hello magic
        }
        bad_u32 = [
            m for m in re.findall(r"0x[0-9A-Fa-f]{6,8}u?", src_no_comments, flags=re.I)
            if m.upper().rstrip("U") not in HEX_LITERAL_ALLOWLIST
        ]
        if bad_u32:
            errors.append(f"{src_path}: raw 32-bit color hex literal(s) found: {bad_u32[:5]}")

        builder = "./native/build-presentd.sh" if bin_path == WL_PRESENTD_BIN else "./native/build-x11-shell.sh"
        if not bin_path.is_file():
            errors.append(f"Missing prebuilt static aarch64-musl binary: {bin_path} (run {builder})")
        else:
            raw = bin_path.read_bytes()
            if len(raw) < 64 or raw[:4] != b"\x7fELF" or raw[4] != 2 or raw[5] != 1:
                errors.append(f"{bin_path}: not a 64-bit little-endian ELF binary")
            else:
                e_machine = int.from_bytes(raw[18:20], "little")
                if e_machine != 183:  # EM_AARCH64
                    errors.append(f"{bin_path}: expected EM_AARCH64 (183), got {e_machine}")
                e_phoff = int.from_bytes(raw[32:40], "little")
                e_phentsize = int.from_bytes(raw[54:56], "little")
                e_phnum = int.from_bytes(raw[56:58], "little")
                # R14 (audit M-46): a truncated/crafted stub could claim any e_phnum
                # while its phdr table lay past EOF — Python slices past the end
                # silently return b"" (p_type 0), so the PT_INTERP walk passed
                # vacuously. Bounds-check the table before trusting it.
                phdr_end = e_phoff + e_phnum * e_phentsize
                if e_phentsize < 56 or phdr_end > len(raw) or e_phoff < 64:
                    errors.append(
                        f"{bin_path}: malformed ELF phdr table (phoff={e_phoff}, "
                        f"phentsize={e_phentsize}, phnum={e_phnum}, file={len(raw)} bytes)"
                    )
                else:
                    for idx in range(e_phnum):
                        off = e_phoff + idx * e_phentsize
                        p_type = int.from_bytes(raw[off:off + 4], "little")
                        if p_type == 3:  # PT_INTERP
                            errors.append(f"{bin_path}: dynamically linked (PT_INTERP present); must be static musl")
                            break

            # R14 (audit M-46): the srcsum contract covers SOURCES, so a binary whose
            # bytes were corrupted after build would still pass. The build scripts
            # already emit a .sha256 sidecar next to every prebuilt — verify the
            # actual bytes against it here (the guest executes these bytes).
            sha_sidecar = bin_path.with_name(bin_path.name + ".sha256")
            if sha_sidecar.is_file():
                want_line = sha_sidecar.read_text(encoding="utf-8").strip()
                want_hash = want_line.split()[0] if want_line else ""
                got_hash = hashlib.sha256(raw).hexdigest()
                if len(want_hash) == 64 and got_hash != want_hash:
                    errors.append(
                        f"{bin_path}: binary sha256 mismatch — committed bytes do not match "
                        f"{sha_sidecar.name} (want {want_hash[:16]}…, got {got_hash[:16]}…)"
                    )

        # A1 drift gate: the committed srcsum contract must match the CURRENT sources.
        srcsum_path = bin_path.with_name(bin_path.name + ".srcsum")
        expected_sum = prebuilt_srcsum(src_path)
        if not srcsum_path.is_file():
            errors.append(f"Missing {srcsum_path} (run python3 datum/compile_datum.py to regenerate)")
        elif srcsum_path.read_bytes() != expected_sum:
            errors.append(
                f"{srcsum_path}: srcsum drift — contract file does not match current {src_path.name} "
                f"+ datum headers (rebuild the prebuilt and regenerate; a mismatched prebuilt must never "
                f"bypass guest recompilation)"
            )
    return errors


def build_overlay_tarball(outputs: Dict[Path, str]) -> Tuple[bytes, str, int]:
    """Build deterministic /opt/entropic/datum overlay tar.gz + SHA-256 (Part C §2-5, §7)."""
    entries: Dict[str, Tuple[bytes, int]] = {}

    # 1. Include all generated share/, etc/, and include/ assets (include/ supports fallback on-device compile)
    for path, content in outputs.items():
        rel = path.relative_to(GEN_DIR).as_posix()
        if rel.startswith("share/") or rel.startswith("etc/") or rel.startswith("include/"):
            entries[rel] = (content.encode("utf-8"), 0o644)

    # 2. Include managed POSIX theme/config writer
    if not THEME_SYNC_SH.is_file():
        raise FileNotFoundError(f"Missing theme writer script: {THEME_SYNC_SH}")
    entries["bin/entropic-theme-sync.sh"] = (THEME_SYNC_SH.read_bytes(), 0o755)

    # 2b. Include prebuilt static aarch64-linux-musl entropic-wl-presentd (Part C §7)
    #     and entropic-x11-shell (A3), each with its source-checksum contract file (A1):
    #     a prebuilt may only skip guest recompilation when its .srcsum matches the
    #     guest's `cat src tokens fonts | cksum` — see prebuilt_srcsum_bytes().
    #     R6-10: the srcsums are computed over the IN-MEMORY header contents this tarball
    #     itself embeds (from `outputs`). Reading the headers from disk instead computed
    #     them over the previous run's headers, so after a token edit the tarball's
    #     .srcsum did not match its own headers and a second run changed tarball bytes —
    #     a nondeterminism the tool's own contract forbids.
    tokens_h = outputs[GEN_DIR / "include/datum_tokens.h"].encode("utf-8")
    fonts_h = outputs[GEN_DIR / "include/datum_fonts.h"].encode("utf-8")
    for src, bin_path in ((WL_PRESENTD_SRC, WL_PRESENTD_BIN), (X11_SHELL_SRC, X11_SHELL_BIN)):
        if not bin_path.is_file():
            raise FileNotFoundError(
                f"Missing prebuilt static aarch64-musl binary: {bin_path} (run ./native/build-presentd.sh"
                + (" and ./native/build-x11-shell.sh)" if bin_path == X11_SHELL_BIN else ")")
            )
        entries[f"bin/{bin_path.name}"] = (bin_path.read_bytes(), 0o755)
        entries[f"bin/{bin_path.name}.srcsum"] = (prebuilt_srcsum_bytes(src, tokens_h, fonts_h), 0o644)

    # 3. Include bundled SIL-OFL fonts + license under share/fonts/
    if FONTS_DIR.is_dir():
        for font_file in sorted(FONTS_DIR.iterdir()):
            if font_file.is_file() and (font_file.suffix.lower() in (".ttf", ".otf") or font_file.name.startswith("LICENSE")):
                entries[f"share/fonts/{font_file.name}"] = (font_file.read_bytes(), 0o644)

    # 4. Generate sorted internal MANIFEST.sha256
    manifest_lines = [
        f"{hashlib.sha256(payload).hexdigest()}  {rel}"
        for rel, (payload, _) in sorted(entries.items())
    ]
    entries["MANIFEST.sha256"] = (("\n".join(manifest_lines) + "\n").encode("utf-8"), 0o644)

    # 5. Collect explicit parent directories in sorted order for clean bsdtar extraction
    dirs = set()
    for rel in entries:
        parts = rel.split("/")[:-1]
        for i in range(1, len(parts) + 1):
            dirs.add("/".join(parts[:i]))

    tar_buf = io.BytesIO()
    with tarfile.open(fileobj=tar_buf, mode="w", format=tarfile.USTAR_FORMAT) as tf:
        for d in sorted(dirs):
            ti = tarfile.TarInfo(name=d)
            ti.type = tarfile.DIRTYPE
            ti.mode = 0o755
            ti.uid = 0
            ti.gid = 0
            ti.uname = "root"
            ti.gname = "root"
            ti.mtime = 0
            tf.addfile(ti)

        for rel in sorted(entries):
            payload, mode = entries[rel]
            ti = tarfile.TarInfo(name=rel)
            ti.type = tarfile.REGTYPE
            ti.size = len(payload)
            ti.mode = mode
            ti.uid = 0
            ti.gid = 0
            ti.uname = "root"
            ti.gname = "root"
            ti.mtime = 0
            tf.addfile(ti, io.BytesIO(payload))

    gz_buf = io.BytesIO()
    with gzip.GzipFile(filename="", mode="wb", fileobj=gz_buf, compresslevel=9, mtime=0) as gz:
        gz.write(tar_buf.getvalue())

    gz_bytes = gz_buf.getvalue()
    sha_hex = hashlib.sha256(gz_bytes).hexdigest()
    return gz_bytes, sha_hex, len(entries)


def require_pil() -> None:
    """R14 (audit M-48): Pillow is a hard dependency of EVERY mode (datum_fonts.h glyph
    rasterization runs even under --check), but the failure used to surface as a raw
    ImportError traceback mid-build. Fail fast with a clean, actionable diagnostic."""
    try:
        import PIL  # noqa: F401
    except ImportError as e:
        print(
            "[PIL:ERR] Pillow is required to rasterize datum_fonts.h (every mode, including --check). "
            "Install the CI-pinned version: python3 -m pip install 'Pillow==13.0.0' — it reproduces the "
            "committed atlas byte-for-byte (see .github/workflows/audit-gates.yml).",
            file=sys.stderr,
        )
        raise SystemExit(2) from e


def main() -> int:
    ap = argparse.ArgumentParser(description="ENTROPIC // DATUM Token & Font Compiler")
    ap.add_argument("--check", action="store_true", help="Verify generated files, overlay tarball, contrast, laws, parity, and C gate without modifying files")
    ap.add_argument("--render-gate", type=Path, default=None, help="Render visual proof PNG from C headers (read-only: implies --check freshness verification)")
    args = ap.parse_args()

    # R14 (audit M-48): --render-gate looks like a read-only proof mode but used to run
    # the full write path — all 17 artifacts, the tarball, and both .srcsum re-stamps
    # over whatever binaries sat in bin/ — another silent trigger of the stale-prebuilt
    # hazard (F-4). It now implies --check's read-only behavior.
    read_only = args.check or args.render_gate is not None

    require_pil()

    data = json.loads(TOKENS_JSON.read_text(encoding="utf-8"))

    # R14 (audit F-4 remediation): run every gate and report ALL drift categories
    # before exiting — the old flow returned on the first failing category, so a
    # contrast error hid overlay drift, or parity drift hid a missing prebuilt.
    failed = False

    # 1. Accessibility & contrast gate
    acc_errors = check_accessibility(data)
    if acc_errors:
        for e in acc_errors:
            print(f"[CONTRAST:ERR] {e}", file=sys.stderr)
        failed = True

    # 2. Generate all outputs in memory
    outputs = build_all_outputs(data)

    # 3. Law audit on generated outputs
    law_errors = audit_generated_laws(outputs, data)
    if law_errors:
        for e in law_errors:
            print(f"[LAW:ERR] {e}", file=sys.stderr)
        failed = True

    # 3b. Build deterministic datum-overlay.tar.gz + sha256 in memory.
    #     The overlay embeds both static aarch64 prebuilts + their A1 srcsum contracts, so it can
    #     only be built when they exist. The header/bootstrap flow (native/build-*.sh invoke this
    #     compiler just to generate datum headers before the toolchain runs) must stay usable on a
    #     fresh clone with no prebuilts yet — in that case the overlay step is skipped loudly and
    #     --check reports the missing binaries via the PRESENTD compliance gate instead.
    prebuilts_ready = WL_PRESENTD_BIN.is_file() and X11_SHELL_BIN.is_file()
    overlay_bytes = b""
    overlay_sha = ""
    overlay_count = 0
    expected_sha_txt = ""
    if prebuilts_ready:
        overlay_bytes, overlay_sha, overlay_count = build_overlay_tarball(outputs)
        expected_sha_txt = f"{overlay_sha}  datum-overlay.tar.gz\n"
    elif not read_only:
        print(
            "[OVERLAY:SKIP] static aarch64 prebuilts missing — generated DATUM headers/themes only. "
            "Run ./native/build-presentd.sh and ./native/build-x11-shell.sh, then re-run "
            "python3 datum/compile_datum.py to regenerate the overlay tarball.",
            file=sys.stderr,
        )

    # 4. Write or verify freshness
    if read_only:
        stale: List[str] = []
        for path, expected in outputs.items():
            if not path.is_file() or path.read_text(encoding="utf-8") != expected:
                stale.append(str(path.relative_to(REPO_ROOT)))
        if prebuilts_ready:
            if not OVERLAY_TAR_GZ.is_file() or OVERLAY_TAR_GZ.read_bytes() != overlay_bytes:
                stale.append(str(OVERLAY_TAR_GZ.relative_to(REPO_ROOT)))
            if not OVERLAY_SHA256.is_file() or OVERLAY_SHA256.read_text(encoding="utf-8") != expected_sha_txt:
                stale.append(str(OVERLAY_SHA256.relative_to(REPO_ROOT)))
        if stale:
            print(f"[DRIFT:ERR] Generated files out of date (run python3 datum/compile_datum.py): {stale}", file=sys.stderr)
            failed = True
    else:
        for path, content in outputs.items():
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content, encoding="utf-8")
        if prebuilts_ready:
            OVERLAY_TAR_GZ.parent.mkdir(parents=True, exist_ok=True)
            OVERLAY_TAR_GZ.write_bytes(overlay_bytes)
            OVERLAY_SHA256.write_text(expected_sha_txt, encoding="utf-8")
            # A1: persist the srcsum contract files next to the prebuilts (verified in --check mode).
            # R6-10: use the same in-memory header bytes the tarball's srcsums were computed
            # from, so the standalone contract file and the in-tarball copy are always identical.
            tokens_h = outputs[GEN_DIR / "include/datum_tokens.h"].encode("utf-8")
            fonts_h = outputs[GEN_DIR / "include/datum_fonts.h"].encode("utf-8")
            for src_path, bin_path in ((WL_PRESENTD_SRC, WL_PRESENTD_BIN), (X11_SHELL_SRC, X11_SHELL_BIN)):
                srcsum_path = bin_path.with_name(bin_path.name + ".srcsum")
                srcsum_path.parent.mkdir(parents=True, exist_ok=True)
                srcsum_path.write_bytes(prebuilt_srcsum_bytes(src_path, tokens_h, fonts_h))
            print(
                f"Generated {len(outputs)} DATUM artifacts under {GEN_DIR.relative_to(REPO_ROOT)}/ "
                f"+ overlay tarball ({overlay_count} files, {len(overlay_bytes) // 1024} KiB, sha256={overlay_sha[:16]})"
            )
        else:
            print(
                f"Generated {len(outputs)} DATUM artifacts under {GEN_DIR.relative_to(REPO_ROOT)}/ "
                f"(overlay tarball NOT regenerated — prebuilts missing)"
            )

    # 5. Kotlin & XML parity check
    parity_errors = check_kotlin_and_xml_parity(data)
    if parity_errors:
        for e in parity_errors:
            print(f"[PARITY:ERR] {e}", file=sys.stderr)
        failed = True

    # 5b. Part C §7 presentd source law & static aarch64-musl binary check
    presentd_errors = check_presentd_compliance()
    if presentd_errors:
        for e in presentd_errors:
            print(f"[PRESENTD:ERR] {e}", file=sys.stderr)
        failed = True

    # 6. C11 compile & pixel gate (vermilion wash, scrim dim, tabular numerals)
    c_errors = run_c_pixel_gate(args.render_gate)
    if c_errors:
        for e in c_errors:
            print(f"[C-GATE:ERR] {e}", file=sys.stderr)
        failed = True

    if failed:
        return 1

    g = data["palettes"]["graphite"]
    p = data["palettes"]["paper"]
    g_fg = signal_fg_token(data, "graphite")
    p_fg = signal_fg_token(data, "paper")
    overlay_note = (
        f"overlay={overlay_sha[:16]} ({len(overlay_bytes) // 1024} KiB)" if prebuilts_ready
        else "overlay=SKIPPED (prebuilts missing — see PRESENTD gate)"
    )
    print(
        f"DATUM COMPILER GATES PASSED: "
        f"graphite({g_fg}/signal={contrast_ratio(g[g_fg], g['signal']):.2f}:1, ink/ground={contrast_ratio(g['ink'], g['ground']):.2f}:1, muted/ground={contrast_ratio(g['ink_muted'], g['ground']):.2f}:1) | "
        f"paper({p_fg}/signal={contrast_ratio(p[p_fg], p['signal']):.2f}:1, ink/ground={contrast_ratio(p['ink'], p['ground']):.2f}:1) | "
        f"{overlay_note}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
