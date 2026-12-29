package com.entropic.linux.ui.datum

import android.app.Dialog
import android.content.Context
import android.view.Gravity
import android.view.ViewGroup

/**
 * Centralized spatial lattice calculator for EntropicLinux DATUM sheets and dialogs.
 */
data class DatumAnchors(
    val viewportWidthPx: Int,
    val viewportHeightPx: Int,
    val topRailHeightPx: Int,
    val bottomDockHeightPx: Int,
    val oneThirdWidthPx: Int,
    val twoThirdWidthPx: Int,
    val isCompactWidth: Boolean
) {
    companion object {
        fun compute(
            context: Context,
            viewportWidthPx: Int,
            viewportHeightPx: Int,
            isTvDisplay: Boolean = false
        ): DatumAnchors {
            val safeW = viewportWidthPx.coerceAtLeast(DatumTokens.dp(context, 320))
            val safeH = viewportHeightPx.coerceAtLeast(DatumTokens.dp(context, 240))
            val compact = safeW < DatumTokens.dp(context, 600)
            val railH = DatumTokens.dp(context, if (isTvDisplay) DatumTokens.RAIL_HEIGHT_TV_DP else DatumTokens.RAIL_HEIGHT_PHONE_DP)
            val dockH = DatumTokens.dp(context, if (isTvDisplay) DatumTokens.DOCK_HEIGHT_TV_DP else DatumTokens.DOCK_HEIGHT_PHONE_DP)
            val oneThird = if (compact) safeW else (safeW / 3).coerceIn(DatumTokens.dp(context, 320), DatumTokens.dp(context, 420))
            val twoThird = if (compact) safeW else (safeW * 2) / 3
            return DatumAnchors(safeW, safeH, railH, dockH, oneThird, twoThird, compact)
        }

        /**
         * Anchors a dialog strictly below Band 1 (Top Spine) with zero dim over Band 1.
         * widthMode: 0 = 1/3 sheet, 1 = 2/3 sheet, 2 = full Band 2 workbench.
         */
        fun anchorDialogBelowSpine(
            dialog: Dialog,
            context: Context,
            isTv: Boolean = false,
            widthMode: Int = 1,
            gravityHorizontal: Int = Gravity.CENTER_HORIZONTAL,
            wrapHeight: Boolean = false
        ) {
            val dm = context.resources.displayMetrics
            val anchors = compute(context, dm.widthPixels, dm.heightPixels, isTv)
            val targetW = when (widthMode) {
                0 -> anchors.oneThirdWidthPx
                1 -> anchors.twoThirdWidthPx
                else -> ViewGroup.LayoutParams.MATCH_PARENT
            }
            val maxH = (dm.heightPixels - anchors.topRailHeightPx - DatumTokens.dp(context, 1))
                .coerceAtLeast(DatumTokens.dp(context, 240))
            dialog.window?.let { win ->
                win.setGravity(Gravity.BOTTOM or gravityHorizontal)
                win.setDimAmount(0f)
                win.setLayout(targetW, if (wrapHeight) ViewGroup.LayoutParams.WRAP_CONTENT else maxH)
            }
        }
    }
}
