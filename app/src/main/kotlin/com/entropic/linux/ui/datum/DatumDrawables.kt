package com.entropic.linux.ui.datum

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable

/**
 * Pure Android SDK drawable factory implementing ENTROPIC // DATUM primitives.
 */
object DatumDrawables {

    fun clampRadiusDp(radiusDp: Float): Float =
        radiusDp.coerceIn(DatumTokens.RADIUS_SEAM_DP, DatumTokens.RADIUS_BUTTON_DP)

    fun flatPlate(
        context: Context,
        bgColor: Int,
        strokeColor: Int = Color.TRANSPARENT,
        strokeDp: Float = 0f,
        radiusDp: Float = DatumTokens.RADIUS_SEAM_DP
    ): GradientDrawable = DatumTokens.flatRect(context, bgColor, strokeColor, strokeDp, radiusDp)

    fun hairlineBorder(
        context: Context,
        bgColor: Int,
        top: Boolean = false,
        bottom: Boolean = false,
        left: Boolean = false,
        right: Boolean = false,
        ruleColor: Int = DatumTokens.RULE,
        freeCornerTopLeftDp: Float = 0f,
        freeCornerTopRightDp: Float = 0f,
        freeCornerBottomRightDp: Float = 0f,
        freeCornerBottomLeftDp: Float = 0f
    ): Drawable {
        val strokePx = DatumTokens.dpF(context, DatumTokens.RULE_STROKE_DP).toInt().coerceAtLeast(1)
        val radii = floatArrayOf(
            DatumTokens.dpF(context, clampRadiusDp(freeCornerTopLeftDp)), DatumTokens.dpF(context, clampRadiusDp(freeCornerTopLeftDp)),
            DatumTokens.dpF(context, clampRadiusDp(freeCornerTopRightDp)), DatumTokens.dpF(context, clampRadiusDp(freeCornerTopRightDp)),
            DatumTokens.dpF(context, clampRadiusDp(freeCornerBottomRightDp)), DatumTokens.dpF(context, clampRadiusDp(freeCornerBottomRightDp)),
            DatumTokens.dpF(context, clampRadiusDp(freeCornerBottomLeftDp)), DatumTokens.dpF(context, clampRadiusDp(freeCornerBottomLeftDp))
        )
        val ruleLayer = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(ruleColor)
            cornerRadii = radii
        }
        val fillLayer = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(bgColor)
            cornerRadii = radii
        }
        return LayerDrawable(arrayOf(ruleLayer, fillLayer)).apply {
            setLayerInset(
                1,
                if (left) strokePx else 0,
                if (top) strokePx else 0,
                if (right) strokePx else 0,
                if (bottom) strokePx else 0
            )
        }
    }

    fun selectionRow(
        context: Context,
        bgColor: Int = Color.TRANSPARENT,
        signalWash: Int = DatumTokens.SIGNAL_WASH,
        signalColor: Int = DatumTokens.SIGNAL,
        bottomRuleColor: Int = DatumTokens.RULE
    ): Drawable {
        val tickPx = DatumTokens.dpF(context, DatumTokens.TICK_STROKE_DP).toInt().coerceAtLeast(2)
        val rulePx = if (bottomRuleColor != Color.TRANSPARENT) {
            DatumTokens.dpF(context, DatumTokens.RULE_STROKE_DP).toInt().coerceAtLeast(1)
        } else 0
        val base = GradientDrawable().apply { setColor(if (bottomRuleColor != Color.TRANSPARENT) bottomRuleColor else bgColor) }
        val tick = GradientDrawable().apply { setColor(signalColor) }
        val wash = GradientDrawable().apply { setColor(signalWash) }
        return LayerDrawable(arrayOf(base, tick, wash)).apply {
            setLayerInset(1, 0, 0, 0, rulePx)
            setLayerInset(2, tickPx, 0, 0, rulePx)
        }
    }

    fun recessedWell(
        context: Context,
        wellColor: Int = DatumTokens.WELL,
        ruleColor: Int = DatumTokens.RULE
    ): GradientDrawable = flatPlate(
        context = context,
        bgColor = wellColor,
        strokeColor = ruleColor,
        strokeDp = DatumTokens.RULE_STROKE_DP,
        radiusDp = DatumTokens.RADIUS_WELL_DP
    )
}
