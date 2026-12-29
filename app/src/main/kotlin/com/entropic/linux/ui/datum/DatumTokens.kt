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

    // Graphite Matte (default dark)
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

    // Pinned dark-locked HUD tokens (never invert pale over live Wayland canvases)
    const val HEX_HUD_GROUND = "#111214"
    const val HEX_HUD_RULE = "#2A2D32"
    const val HEX_HUD_INK = "#ECEAE4"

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
    val PROVEN: Int = Color.parseColor(HEX_PROVEN)
    val CAUTION: Int = Color.parseColor(HEX_CAUTION)
    val STOP: Int = Color.parseColor(HEX_STOP)

    val HUD_GROUND: Int = Color.parseColor(HEX_HUD_GROUND)
    val HUD_RULE: Int = Color.parseColor(HEX_HUD_RULE)
    val HUD_INK: Int = Color.parseColor(HEX_HUD_INK)

    // Spatial constants (dp)
    const val RAIL_HEIGHT_PHONE_DP = 40
    const val RAIL_HEIGHT_TV_DP = 54
    const val DOCK_HEIGHT_PHONE_DP = 44
    const val DOCK_HEIGHT_TV_DP = 58
    const val HUD_HEIGHT_DP = 32
    const val RADIUS_SEAM_DP = 0f
    const val RADIUS_WELL_DP = 2f
    const val RADIUS_BUTTON_DP = 4f
    const val RULE_STROKE_DP = 1f
    const val TICK_STROKE_DP = 2f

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
