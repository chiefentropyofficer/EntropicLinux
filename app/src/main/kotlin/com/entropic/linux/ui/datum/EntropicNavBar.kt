package com.entropic.linux.ui.datum

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.entropic.linux.R

/**
 * Canonical 6-slot navigation bar shared by LandingActivity and ConsoleActivity
 * in BOTH portrait and landscape.
 *
 * Guarantees:
 * - Identical slot order, labels, and ic_nav_* icons on every screen.
 * - Setup is always VISIBLE (never hidden conditionally).
 * - Home is INVISIBLE (not GONE) on LandingActivity so the other 5 slots never shift.
 */
enum class EntropicNavSlot(
    val label: String,
    val iconRes: Int
) {
    HOME("Home", R.drawable.ic_nav_home),
    SETUP("Setup", R.drawable.ic_nav_permissions),
    SYSTEMS("Systems", R.drawable.ic_nav_distros),
    TERMINAL("Terminal", R.drawable.ic_nav_shell),
    CHECK("Check", R.drawable.ic_nav_hardware),
    SETTINGS("Settings", R.drawable.ic_nav_settings)
}

object EntropicNavBar {

    const val BAR_HEIGHT_DP = 56

    fun build(
        context: Context,
        activeSlot: EntropicNavSlot,
        isHomeScreen: Boolean,
        onSelect: (EntropicNavSlot) -> Unit
    ): LinearLayout {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = DatumDrawables.hairlineBorder(
                context = context,
                bgColor = DatumTokens.PLATE,
                top = true,
                ruleColor = DatumTokens.RULE
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                DatumTokens.dp(context, BAR_HEIGHT_DP)
            )
        }

        val tickPx = DatumTokens.dpF(context, DatumTokens.TICK_STROKE_DP).toInt().coerceAtLeast(2)

        for (slot in EntropicNavSlot.entries) {
            val isHiddenHome = isHomeScreen && slot == EntropicNavSlot.HOME
            val isActive = !isHomeScreen && slot == activeSlot
            val tint = if (isActive) DatumTokens.SIGNAL else DatumTokens.INK_SECONDARY

            val cell = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)

                if (isHiddenHome) {
                    // Occupies exact same 1/6 slot width as Home on Console so nothing shifts
                    visibility = View.INVISIBLE
                    isClickable = false
                    isFocusable = false
                } else {
                    isClickable = true
                    isFocusable = true
                    if (isActive) {
                        val wash = GradientDrawable().apply { setColor(DatumTokens.SIGNAL_WASH) }
                        val tick = GradientDrawable().apply { setColor(DatumTokens.SIGNAL) }
                        background = LayerDrawable(arrayOf(wash, tick)).apply {
                            setLayerGravity(1, Gravity.TOP or Gravity.FILL_HORIZONTAL)
                            setLayerHeight(1, tickPx)
                        }
                    } else {
                        setBackgroundColor(Color.TRANSPARENT)
                    }
                    setOnClickListener { onSelect(slot) }
                }
            }

            val icon = ImageView(context).apply {
                setImageResource(slot.iconRes)
                imageTintList = ColorStateList.valueOf(tint)
                contentDescription = slot.label
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            cell.addView(
                icon,
                LinearLayout.LayoutParams(DatumTokens.dp(context, 19), DatumTokens.dp(context, 19))
            )

            val tv = TextView(context).apply {
                text = slot.label
                textSize = 10f
                maxLines = 1
                setTextColor(tint)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = DatumTokens.dp(context, 2) }
            }
            cell.addView(tv)

            bar.addView(cell)
        }

        return bar
    }
}
