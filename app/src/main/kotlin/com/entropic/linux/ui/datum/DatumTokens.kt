package com.entropic.linux.ui.datum

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/**
 * Canonical ENTROPIC // DATUM design language tokens for EntropicLinux.
 *
 * Shared verbatim with EntropicUI and EntropicCast:
 * - Flat matte grounds, zero blur, zero glow, zero decorative gradients.
 * - 1dp hairline rules divide open fields; machined 0-4dp corners only.
 * - Single signal accent (#E05A2B vermilion) reserved for live/active state.
 * - Pinned dark HUD tokens keep live Wayland desktop overlays glare-free.
 */
object DatumTokens {

    // Graphite Matte (default dark) — synced with datum/datum-tokens.json
    const val HEX_GROUND = "#111214"
    const val HEX_WELL = "#0A0B0C"
    const val HEX_PLATE = "#191B1E"
    const val HEX_PLATE_HOVER = "#22252A"
    const val HEX_RULE = "#2A2D32"
    const val HEX_RULE_ACTIVE = "#474C54"
    const val HEX_INK = "#ECEAE4"
    const val HEX_INK_SECONDARY = "#9E9C94"
    const val HEX_INK_MUTED = "#63615A"
    const val HEX_SIGNAL = "#E05A2B"
    const val HEX_SIGNAL_WASH = "#24E05A2B"
    const val HEX_PROVEN = "#7DA678"
    const val HEX_CAUTION = "#D4A14A"
    const val HEX_STOP = "#C94A4A"
    const val HEX_SCRIM = "#8A000000"

    // R14 (audit F-23): ground at 90% alpha — the drawer-overlay scrim over the live
    // desktop. Previously a raw literal in DesktopActivity, invisible to the parity gate.
    const val HEX_GROUND_WASH = "#E6111214"

    // Drafting Paper (optional light) — synced with datum/datum-tokens.json
    const val HEX_PAPER_GROUND = "#ECE9E2"
    const val HEX_PAPER_WELL = "#E1DDD4"
    const val HEX_PAPER_PLATE = "#F6F4EF"
    const val HEX_PAPER_PLATE_HOVER = "#E5E1D7"
    const val HEX_PAPER_RULE = "#C8C3B8"
    const val HEX_PAPER_RULE_ACTIVE = "#8F8A7E"
    const val HEX_PAPER_INK = "#17181A"
    const val HEX_PAPER_INK_SECONDARY = "#52504A"
    const val HEX_PAPER_INK_MUTED = "#8A867C"
    const val HEX_PAPER_SIGNAL = "#C43E17" // R14 (F-19): darkened from #C8431A to lift plate-on-signal to 4.72:1 (>= 4.5 AA)
    const val HEX_PAPER_SIGNAL_WASH = "#1FC43E17"
    const val HEX_PAPER_PROVEN = "#4B7546"
    const val HEX_PAPER_CAUTION = "#9E6E1A"
    const val HEX_PAPER_STOP = "#A62E2E"
    const val HEX_PAPER_SCRIM = "#6617181A"

    // Pinned dark-locked HUD tokens (never invert pale over live Wayland canvases)
    const val HEX_HUD_GROUND = "#111214"
    const val HEX_HUD_RULE = "#2A2D32"
    const val HEX_HUD_INK = "#ECEAE4"
    const val HEX_HUD_INK_SECONDARY = "#9E9C94"

    // Graphite Matte resolved colors
    val GROUND: Int = Color.parseColor(HEX_GROUND)
    val WELL: Int = Color.parseColor(HEX_WELL)
    val PLATE: Int = Color.parseColor(HEX_PLATE)
    val PLATE_HOVER: Int = Color.parseColor(HEX_PLATE_HOVER)
    val RULE: Int = Color.parseColor(HEX_RULE)
    val RULE_ACTIVE: Int = Color.parseColor(HEX_RULE_ACTIVE)
    val INK: Int = Color.parseColor(HEX_INK)
    val INK_SECONDARY: Int = Color.parseColor(HEX_INK_SECONDARY)
    val INK_MUTED: Int = Color.parseColor(HEX_INK_MUTED)
    val SIGNAL: Int = Color.parseColor(HEX_SIGNAL)
    val SIGNAL_WASH: Int = Color.parseColor(HEX_SIGNAL_WASH)
    val SIGNAL_FG: Int = GROUND // Part B5: ground on signal fill (5.06:1 contrast)
    val PROVEN: Int = Color.parseColor(HEX_PROVEN)
    val CAUTION: Int = Color.parseColor(HEX_CAUTION)
    val STOP: Int = Color.parseColor(HEX_STOP)
    val SCRIM: Int = Color.parseColor(HEX_SCRIM)

    // Drafting Paper resolved colors
    val PAPER_GROUND: Int = Color.parseColor(HEX_PAPER_GROUND)
    val PAPER_WELL: Int = Color.parseColor(HEX_PAPER_WELL)
    val PAPER_PLATE: Int = Color.parseColor(HEX_PAPER_PLATE)
    val PAPER_PLATE_HOVER: Int = Color.parseColor(HEX_PAPER_PLATE_HOVER)
    val PAPER_RULE: Int = Color.parseColor(HEX_PAPER_RULE)
    val PAPER_RULE_ACTIVE: Int = Color.parseColor(HEX_PAPER_RULE_ACTIVE)
    val PAPER_INK: Int = Color.parseColor(HEX_PAPER_INK)
    val PAPER_INK_SECONDARY: Int = Color.parseColor(HEX_PAPER_INK_SECONDARY)
    val PAPER_INK_MUTED: Int = Color.parseColor(HEX_PAPER_INK_MUTED)
    val PAPER_SIGNAL: Int = Color.parseColor(HEX_PAPER_SIGNAL)
    val PAPER_SIGNAL_WASH: Int = Color.parseColor(HEX_PAPER_SIGNAL_WASH)
    val PAPER_SIGNAL_FG: Int = PAPER_PLATE // Highest-contrast Paper token on signal (4.72:1, R14/F-19)
    val PAPER_PROVEN: Int = Color.parseColor(HEX_PAPER_PROVEN)
    val PAPER_CAUTION: Int = Color.parseColor(HEX_PAPER_CAUTION)
    val PAPER_STOP: Int = Color.parseColor(HEX_PAPER_STOP)
    val PAPER_SCRIM: Int = Color.parseColor(HEX_PAPER_SCRIM)

    val HUD_GROUND: Int = Color.parseColor(HEX_HUD_GROUND)
    val HUD_RULE: Int = Color.parseColor(HEX_HUD_RULE)
    val HUD_INK: Int = Color.parseColor(HEX_HUD_INK)
    val HUD_INK_SECONDARY: Int = Color.parseColor(HEX_HUD_INK_SECONDARY)

    // Spatial constants (dp) — synced with datum/datum-tokens.json
    const val RAIL_HEIGHT_PHONE_DP = 40
    const val RAIL_HEIGHT_TV_DP = 54
    const val DOCK_HEIGHT_PHONE_DP = 44
    const val DOCK_HEIGHT_TV_DP = 58
    const val HUD_HEIGHT_DP = 32
    const val WINDOW_TITLEBAR_PHONE_DP = 32
    const val WINDOW_TITLEBAR_TV_DP = 40
    const val OUTER_MARGIN_X_PHONE_DP = 32
    const val OUTER_MARGIN_X_TV_DP = 44
    const val OUTER_MARGIN_Y_PHONE_DP = 24
    const val OUTER_MARGIN_Y_TV_DP = 32
    const val MAX_MEASURE_CAP_DP = 440
    const val COMPACT_WIDTH_BREAKPOINT_DP = 600
    const val TV_SAFE_INSET_DP = 16
    const val RADIUS_SEAM_DP = 0f
    const val RADIUS_WELL_DP = 2f
    const val RADIUS_BUTTON_DP = 4f
    const val RULE_STROKE_DP = 1f
    const val TICK_STROKE_DP = 2f
    const val MOTION_SHEET_MS = 120L
    const val TV_SCALE_MULTIPLIER = 1.35f

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun dpF(context: Context, value: Float): Float =
        value * context.resources.displayMetrics.density

    fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    fun signalWashFor(accentColor: Int, alpha: Int = 0x24): Int =
        withAlpha(accentColor, alpha)

    fun flatRect(
        context: Context,
        fillColor: Int,
        strokeColor: Int = Color.TRANSPARENT,
        strokeDp: Float = 0f,
        radiusDp: Float = RADIUS_SEAM_DP
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fillColor)
        cornerRadius = dpF(context, radiusDp.coerceIn(RADIUS_SEAM_DP, RADIUS_BUTTON_DP))
        if (strokeDp > 0f && strokeColor != Color.TRANSPARENT) {
            setStroke(dpF(context, strokeDp).toInt().coerceAtLeast(1), strokeColor)
        }
    }
}
