#!/bin/sh
# ENTROPIC // DATUM — Single Managed Theme & Config Writer (Part C §2-4)
#
# Strict POSIX sh (compatible with dash, busybox ash, bash, chimerautils).
# Guarantees:
#   - NEVER deletes or truncates user ~/.config/gtk-{3,4}.0/gtk.css, settings.ini, qt6ct.conf, or foot.ini.
#   - Edits ONLY the /* ENTROPIC-DATUM-MANAGED:START */ ... /* ENTROPIC-DATUM-MANAGED:END */ block
#     (placed at top of CSS so @import rules remain valid and user rules below always win).
#   - Updates ONLY managed keys inside [Settings] / [Appearance] sections of INI files.
#   - Bridges libadwaita via ~/.config/gtk-4.0/gtk.css @import when DATUM is active.
#   - Supports both sourcing (`. entropic-theme-sync.sh`) and direct CLI execution.

DATUM_ROOT="${ENTROPIC_DATUM_ROOT:-/opt/entropic/datum}"
DATUM_CSS_BEGIN="/* ENTROPIC-DATUM-MANAGED:START */"
DATUM_CSS_END="/* ENTROPIC-DATUM-MANAGED:END */"
DATUM_HASH_BEGIN="# ENTROPIC-DATUM-MANAGED:START"
DATUM_HASH_END="# ENTROPIC-DATUM-MANAGED:END"

# Replace (or clear when body is empty) ONLY the managed block in a CSS file.
# Usage: datum_write_managed_css <target_css_path> [block_body_string]
datum_write_managed_css() {
    _css_target="$1"
    _css_body="${2:-}"
    _css_dir="$(dirname "$_css_target")"
    mkdir -p "$_css_dir" 2>/dev/null || return 0

    # C9: the target may be a symlink into the user's dotfiles repo — the old code avoided
    # READING through it but still replaced the link itself with a regular file. Operate on
    # the resolved path so the user's symlink stays intact.
    if [ -L "$_css_target" ]; then
        _resolved="$(readlink -f "$_css_target" 2>/dev/null || true)"
        [ -n "$_resolved" ] && [ -f "$_resolved" ] && _css_target="$_resolved"
    fi

    _css_tmp="${_css_target}.entropic.tmp.$$"
    : > "$_css_tmp" || return 0

    if [ -n "$_css_body" ]; then
        printf '%s\n%s\n%s\n' "$DATUM_CSS_BEGIN" "$_css_body" "$DATUM_CSS_END" >> "$_css_tmp"
    fi

    if [ -f "$_css_target" ] && [ ! -L "$_css_target" ]; then
        awk -v b="$DATUM_CSS_BEGIN" -v e="$DATUM_CSS_END" '
            BEGIN { in_blk = 0 }
            $0 == b { in_blk = 1; next }
            $0 == e { in_blk = 0; next }
            !in_blk { print }
        ' "$_css_target" >> "$_css_tmp" 2>/dev/null || true
    fi

    # Trim leading blank lines when clearing a managed block from a previously managed-only file
    if [ -z "$_css_body" ] && [ ! -s "$_css_tmp" ]; then
        # File had ONLY our managed block (zero user content): leave empty file intact (never rm -f user paths)
        mv -f "$_css_tmp" "$_css_target" 2>/dev/null || rm -f "$_css_tmp"
        return 0
    fi

    mv -f "$_css_tmp" "$_css_target" 2>/dev/null || rm -f "$_css_tmp"
}

# Replace (or clear when body is empty) ONLY the hash-delimited managed block (e.g. foot.ini).
datum_write_managed_hash_block() {
    _hb_target="$1"
    _hb_body="${2:-}"
    _hb_dir="$(dirname "$_hb_target")"
    mkdir -p "$_hb_dir" 2>/dev/null || return 0

    # C9/R6-20: resolve a symlinked target BEFORE creating the tmp file — creating
    # the tmp at the unresolved path first leaked an empty .entropic.tmp.<pid> file
    # next to the user's symlink on every write.
    if [ -L "$_hb_target" ]; then
        _hb_resolved="$(readlink -f "$_hb_target" 2>/dev/null || true)"
        [ -n "$_hb_resolved" ] && [ -f "$_hb_resolved" ] && _hb_target="$_hb_resolved"
    fi

    _hb_tmp="${_hb_target}.entropic.tmp.$$"
    : > "$_hb_tmp" || return 0

    if [ -n "$_hb_body" ]; then
        printf '%s\n%s\n%s\n' "$DATUM_HASH_BEGIN" "$_hb_body" "$DATUM_HASH_END" >> "$_hb_tmp"
    fi

    if [ -f "$_hb_target" ] && [ ! -L "$_hb_target" ]; then
        awk -v b="$DATUM_HASH_BEGIN" -v e="$DATUM_HASH_END" '
            BEGIN { in_blk = 0 }
            $0 == b { in_blk = 1; next }
            $0 == e { in_blk = 0; next }
            !in_blk { print }
        ' "$_hb_target" >> "$_hb_tmp" 2>/dev/null || true
    fi

    mv -f "$_hb_tmp" "$_hb_target" 2>/dev/null || rm -f "$_hb_tmp"
}

# Update a single key inside a named INI [section] while preserving all other sections, keys, and comments.
# Usage: datum_set_ini_key <ini_file> <section_name_no_brackets> <key> <value>
datum_set_ini_key() {
    _ini_file="$1"
    _ini_sec="$2"
    _ini_key="$3"
    _ini_val="$4"
    _ini_dir="$(dirname "$_ini_file")"
    mkdir -p "$_ini_dir" 2>/dev/null || return 0

    _ini_tmp="${_ini_file}.entropic.tmp.$$"

    # R6-4: an existing INI file may be a symlink into the user's dotfiles repo
    # (stow etc.). Resolve it — the same contract as datum_write_managed_css —
    # instead of taking the missing-file branch and clobbering the link with a
    # two-line stub that destroys every pre-existing key in the linked file.
    # R7-22: a symlink whose target does not exist (a stow placeholder for a file the
    # repo does not manage yet) previously fell through to the missing-file branch and
    # the mv -f replaced the SYMLINK itself with a regular stub — link structure
    # destroyed. Skip with a warning instead of clobbering.
    if [ -L "$_ini_file" ]; then
        _ini_resolved="$(readlink -f "$_ini_file" 2>/dev/null || true)"
        if [ -n "$_ini_resolved" ] && [ -f "$_ini_resolved" ]; then
            _ini_file="$_ini_resolved"
            _ini_tmp="${_ini_file}.entropic.tmp.$$"
        else
            printf 'entropic-theme-sync: datum_set_ini_key: %s is a symlink whose target does not exist (stow placeholder?) — skipping to preserve the link\n' "$_ini_file" >&2
            return 0
        fi
    fi

    if [ ! -f "$_ini_file" ]; then
        printf '[%s]\n%s=%s\n' "$_ini_sec" "$_ini_key" "$_ini_val" > "$_ini_tmp" 2>/dev/null || return 0
        mv -f "$_ini_tmp" "$_ini_file" 2>/dev/null || rm -f "$_ini_tmp"
        return 0
    fi

    awk -v sec="[$_ini_sec]" -v k="$_ini_key" -v v="$_ini_val" '
        BEGIN { in_sec = 0; found_sec = 0; written = 0 }
        /^[[:space:]]*\[.*\][[:space:]]*$/ {
            if (in_sec && !written) {
                print k "=" v
                written = 1
            }
            trimmed = $0
            sub(/^[[:space:]]+/, "", trimmed)
            sub(/[[:space:]]+$/, "", trimmed)
            if (trimmed == sec) {
                in_sec = 1
                found_sec = 1
            } else {
                in_sec = 0
            }
            print $0
            next
        }
        {
            if (in_sec) {
                line_k = $0
                sub(/=.*/, "", line_k)
                sub(/^[[:space:]]+/, "", line_k)
                sub(/[[:space:]]+$/, "", line_k)
                if (line_k == k && index($0, "=") > 0) {
                    if (!written) {
                        print k "=" v
                        written = 1
                    }
                    next
                }
            }
            print $0
        }
        END {
            if (in_sec && !written) {
                print k "=" v
                written = 1
            } else if (!found_sec) {
                print ""
                print sec
                print k "=" v
            }
        }
    ' "$_ini_file" > "$_ini_tmp" 2>/dev/null || { rm -f "$_ini_tmp"; return 0; }

    mv -f "$_ini_tmp" "$_ini_file" 2>/dev/null || rm -f "$_ini_tmp"
}

# Update XFCE xsettings.xml Net/ThemeName, Net/IconThemeName, Gtk/FontName without discarding other keys.
datum_sync_xfce_xsettings() {
    _xhome="$1"
    _xgtk="$2"
    _xico="$3"
    _xfont="$4"
    _xfd="${_xhome}/.config/xfce4/xfconf/xfce-perchannel-xml"
    _xfile="${_xfd}/xsettings.xml"
    mkdir -p "$_xfd" 2>/dev/null || return 0

    # R7-16: the R6-4 symlink resolution ran AFTER the marker-check branch below, so a
    # symlinked xsettings.xml whose target LACKED the '<channel name="xsettings"' marker
    # (a stow placeholder / differently-formatted dotfiles file) fell into the stub
    # branch, which wrote its tmp next to the UNRESOLVED path and mv'd over the link —
    # severing the user's symlink structure exactly as R6-4 intended to prevent.
    # Resolution now happens first: every later read/write targets the resolved file.
    if [ -L "$_xfile" ]; then
        _xr="$(readlink -f "$_xfile" 2>/dev/null || true)"
        [ -n "$_xr" ] && [ -f "$_xr" ] && _xfile="$_xr"
    fi

    if [ ! -f "$_xfile" ] || ! grep -q '<channel name="xsettings"' "$_xfile" 2>/dev/null; then
        _xtmp="${_xfile}.entropic.tmp.$$"
        cat << EXSETEOF > "$_xtmp" 2>/dev/null || { rm -f "$_xtmp"; return 0; }
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xsettings" version="1.0">
  <property name="Net" type="empty">
    <property name="ThemeName" type="string" value="${_xgtk}"/>
    <property name="IconThemeName" type="string" value="${_xico}"/>
  </property>
  <property name="Gtk" type="empty">
    <property name="FontName" type="string" value="${_xfont}"/>
  </property>
</channel>
EXSETEOF
        mv -f "$_xtmp" "$_xfile" 2>/dev/null || rm -f "$_xtmp"
        return 0
    fi

    _xtmp="${_xfile}.entropic.tmp.$$"
    awk -v gtk="$_xgtk" -v ico="$_xico" -v fnt="$_xfont" '
        {
            if ($0 ~ /name="ThemeName"/) {
                sub(/value="[^"]*"/, "value=\"" gtk "\"")
            } else if ($0 ~ /name="IconThemeName"/) {
                sub(/value="[^"]*"/, "value=\"" ico "\"")
            } else if ($0 ~ /name="FontName"/) {
                sub(/value="[^"]*"/, "value=\"" fnt "\"")
            }
            print
        }
    ' "$_xfile" > "$_xtmp" 2>/dev/null || { rm -f "$_xtmp"; return 0; }
    mv -f "$_xtmp" "$_xfile" 2>/dev/null || rm -f "$_xtmp"
}

datum_sync_qtct() {
    _qhome="$1"
    _qactive="$2"
    _qtheme="$3"
    _qico="$4"

    _qcolor="${DATUM_ROOT}/share/qt6ct/colors/DATUM.conf"
    _qqss="${DATUM_ROOT}/share/qt6ct/qss/datum.qss"
    if [ "$_qtheme" = "paper" ]; then
        _qcolor="${DATUM_ROOT}/share/qt6ct/colors/DATUM-Paper.conf"
        _qqss="${DATUM_ROOT}/share/qt6ct/qss/datum-paper.qss"
    fi

    for _qtdir in qt6ct qt5ct; do
        _qconf="${_qhome}/.config/${_qtdir}/${_qtdir}.conf"
        if [ "$_qactive" = "1" ] && [ -f "$_qcolor" ]; then
            datum_set_ini_key "$_qconf" "Appearance" "style" "Fusion"
            datum_set_ini_key "$_qconf" "Appearance" "custom_palette" "true"
            datum_set_ini_key "$_qconf" "Appearance" "color_scheme_path" "$_qcolor"
            datum_set_ini_key "$_qconf" "Appearance" "icon_theme" "$_qico"
            if [ -f "$_qqss" ]; then
                datum_set_ini_key "$_qconf" "Interface" "stylesheets" "$_qqss"
            fi
        elif [ -f "$_qconf" ]; then
            datum_set_ini_key "$_qconf" "Appearance" "custom_palette" "false"
            datum_set_ini_key "$_qconf" "Interface" "stylesheets" "@Invalid()"
        fi
    done
}

datum_sync_foot() {
    _fhome="$1"
    _factive="$2"
    _ftheme="$3"
    _fconf="${_fhome}/.config/foot/foot.ini"
    _finc="${DATUM_ROOT}/etc/xdg/foot/foot.ini"
    if [ "$_ftheme" = "paper" ]; then
        _finc="${DATUM_ROOT}/etc/xdg/foot/foot-paper.ini"
    fi
    if [ "$_factive" = "1" ] && [ -f "$_finc" ]; then
        datum_write_managed_hash_block "$_fconf" "include=${_finc}"
    elif [ -f "$_fconf" ]; then
        datum_write_managed_hash_block "$_fconf" ""
    fi
}

# Master synchronizer: updates GTK3/GTK4 settings.ini, GTK3/GTK4 managed CSS blocks (incl. libadwaita),
# XFCE xsettings.xml, qt6ct/qt5ct, and foot.ini while preserving all user customizations.
entropic_sync_theme() {
    _st_home="${HOME:-/home/${ENTROPIC_USER:-entropic}}"
    _st_tier="${ENTROPIC_GUI_TIER:-thin}"
    _st_variant="${ENTROPIC_DATUM_THEME:-graphite}"
    _st_de="${ENTROPIC_DE:-xfce}"
    _st_gtk_override=""
    _st_ico_override=""
    _st_font_override=""
    _st_dark_override=""
    _st_extra_gtk3_css=""

    while [ $# -gt 0 ]; do
        case "$1" in
            # S11: value-taking options must verify a value is present BEFORE `shift 2` —
            # a truncated flag previously spun forever re-processing the same argument.
            --home|--tier|--variant|--de|--gtk-theme|--icon-theme|--font|--prefer-dark|--extra-gtk3-css)
                if [ $# -lt 2 ]; then
                    printf 'entropic-theme-sync: option %s requires a value (truncated command line)\n' "$1" >&2
                    printf 'usage: entropic-theme-sync.sh --home DIR --tier thin|entropic|fat --de xfce|lxqt|mate [--variant graphite|paper] [--gtk-theme NAME] [--icon-theme NAME] [--font NAME] [--prefer-dark 0|1] [--extra-gtk3-css CSS]\n' >&2
                    exit 2
                fi
                case "$1" in
                    --home)           _st_home="$2" ;;
                    --tier)           _st_tier="$2" ;;
                    --variant)        _st_variant="$2" ;;
                    --de)             _st_de="$2" ;;
                    --gtk-theme)      _st_gtk_override="$2" ;;
                    --icon-theme)     _st_ico_override="$2" ;;
                    --font)           _st_font_override="$2" ;;
                    --prefer-dark)    _st_dark_override="$2" ;;
                    --extra-gtk3-css) _st_extra_gtk3_css="$2" ;;
                esac
                shift 2
                ;;
            *)                shift ;;
        esac
    done

    # Part B1: Entropic & Thin use DATUM visual tokens; Fat keeps native distro identity.
    # R14 (audit M-27/GS-4): the old ENTROPIC_FAT_DATUM_OVERRIDE / --fat-datum toggle was
    # removed — it had no producer anywhere (host, prefs, hooks) and was unreachable dead
    # code. Fat-tier DATUM theming needs a real host-side feature before it can exist.
    _datum_on=0
    case "$_st_tier" in
        entropic|thin) _datum_on=1 ;;
    esac

    _datum_theme_dir="DATUM"
    _prefer_dark=1
    if [ "$_st_variant" = "paper" ]; then
        _datum_theme_dir="DATUM-Paper"
        _prefer_dark=0
    fi
    [ -n "$_st_dark_override" ] && _prefer_dark="$_st_dark_override"

    # Determine GTK theme name
    if [ "$_datum_on" = "1" ] && [ -d "${DATUM_ROOT}/share/themes/${_datum_theme_dir}/gtk-3.0" ]; then
        _gtk_theme="$_datum_theme_dir"
    elif [ -n "$_st_gtk_override" ]; then
        _gtk_theme="$_st_gtk_override"
    else
        _gtk_theme="Adwaita-dark"
        [ -d /usr/share/themes/Arc-Dark ] && _gtk_theme="Arc-Dark"
        [ -d /usr/share/themes/Pop-dark ] && _gtk_theme="Pop-dark"
        [ -d /usr/share/themes/io.elementary.stylesheet.blueberry ] && _gtk_theme="io.elementary.stylesheet.blueberry"
        [ -d /usr/share/themes/Kali-Dark ] && _gtk_theme="Kali-Dark"
        [ -d /usr/share/themes/Yaru-dark ] && _gtk_theme="Yaru-dark"
    fi

    # Determine icon theme name
    if [ -n "$_st_ico_override" ]; then
        _ico_theme="$_st_ico_override"
    else
        _ico_theme="Adwaita"
        [ -d /usr/share/icons/breeze-dark ] && _ico_theme="breeze-dark"
        [ -d /usr/share/icons/elementary ] && _ico_theme="elementary"
        [ -d /usr/share/icons/Pop ] && _ico_theme="Pop"
        [ -d /usr/share/icons/Papirus ] && _ico_theme="Papirus"
        [ -d /usr/share/icons/Papirus-Dark ] && _ico_theme="Papirus-Dark"
        [ "$_st_tier" = "fat" ] && [ -d /usr/share/icons/Yaru ] && _ico_theme="Yaru"
    fi

    # Determine UI font
    if [ -n "$_st_font_override" ]; then
        _font_name="$_st_font_override"
    else
        _font_name="Sans 10"
        if command -v fc-list >/dev/null 2>&1; then
            if [ "$_st_tier" = "fat" ] && fc-list : family 2>/dev/null | grep -qi '^Ubuntu$'; then
                _font_name="Ubuntu 11"
            elif fc-list : family 2>/dev/null | grep -qi '^Inter$'; then
                _font_name="Inter 10"
            elif fc-list : family 2>/dev/null | grep -qi '^Liberation Sans$'; then
                _font_name="Liberation Sans 10"
            elif fc-list : family 2>/dev/null | grep -qi '^DejaVu Sans$'; then
                _font_name="DejaVu Sans 10"
            fi
        fi
    fi

    # 1. Update GTK3 & GTK4 settings.ini in-place (preserving user keys)
    for _gd in "${_st_home}/.config/gtk-3.0" "${_st_home}/.config/gtk-4.0"; do
        mkdir -p "$_gd" 2>/dev/null || true
        datum_set_ini_key "${_gd}/settings.ini" "Settings" "gtk-theme-name" "$_gtk_theme"
        datum_set_ini_key "${_gd}/settings.ini" "Settings" "gtk-icon-theme-name" "$_ico_theme"
        datum_set_ini_key "${_gd}/settings.ini" "Settings" "gtk-font-name" "$_font_name"
        datum_set_ini_key "${_gd}/settings.ini" "Settings" "gtk-application-prefer-dark-theme" "$_prefer_dark"
    done

    # 2. Update GTK3 managed CSS block (never destroys user CSS below managed markers)
    _gtk3_managed=""
    if [ "$_datum_on" = "1" ] && [ -f "${DATUM_ROOT}/share/themes/${_datum_theme_dir}/gtk-3.0/gtk.css" ]; then
        _gtk3_managed="@import url(\"${DATUM_ROOT}/share/themes/${_datum_theme_dir}/gtk-3.0/gtk.css\");"
        if [ "$_st_de" = "xfce" ]; then
            _gtk3_managed="${_gtk3_managed}
.xfce4-panel { background-color: @datum_ground; color: @datum_ink; border-bottom: 1px solid @datum_rule; }
.xfce4-panel button { background-color: transparent; color: @datum_ink; border: 1px solid transparent; border-radius: 2px; padding: 2px 8px; }
.xfce4-panel button:hover { background-color: @datum_plate_hover; color: @datum_ink; }
.xfce4-panel button:checked { background-color: @datum_signal_wash; color: @datum_ink; border-bottom: 2px solid @datum_signal; }"
        fi
    fi
    if [ -n "$_st_extra_gtk3_css" ]; then
        if [ -n "$_gtk3_managed" ]; then
            _gtk3_managed="${_gtk3_managed}
${_st_extra_gtk3_css}"
        else
            _gtk3_managed="$_st_extra_gtk3_css"
        fi
    fi
    datum_write_managed_css "${_st_home}/.config/gtk-3.0/gtk.css" "$_gtk3_managed"

    # 3. Update GTK4 / libadwaita managed CSS block (Part C §2)
    _gtk4_managed=""
    if [ "$_datum_on" = "1" ] && [ -f "${DATUM_ROOT}/share/themes/${_datum_theme_dir}/gtk-4.0/gtk.css" ]; then
        _gtk4_managed="@import url(\"${DATUM_ROOT}/share/themes/${_datum_theme_dir}/gtk-4.0/gtk.css\");"
    fi
    datum_write_managed_css "${_st_home}/.config/gtk-4.0/gtk.css" "$_gtk4_managed"

    # 4. Sync XFCE XSETTINGS cleanly if XFCE is configured
    if [ "$_st_de" = "xfce" ]; then
        datum_sync_xfce_xsettings "$_st_home" "$_gtk_theme" "$_ico_theme" "$_font_name"
    fi

    # 5. Sync Qt6/qt6ct & Qt5/qt5ct palette + QSS
    datum_sync_qtct "$_st_home" "$_datum_on" "$_st_variant" "$_ico_theme"

    # 6. Sync foot terminal managed include
    datum_sync_foot "$_st_home" "$_datum_on" "$_st_variant"
}

# Execute directly when invoked as a script (not when sourced)
case "${0##*/}" in
    entropic-theme-sync.sh)
        entropic_sync_theme "$@"
        ;;
esac
