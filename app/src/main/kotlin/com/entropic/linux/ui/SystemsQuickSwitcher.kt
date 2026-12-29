package com.entropic.linux.ui

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.entropic.linux.EntropicContracts
import com.entropic.linux.data.DistroCatalog
import com.entropic.linux.data.GuiTier
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.runtime.EntropicSessionService
import com.entropic.linux.runtime.EntropicUiCompanion
import com.entropic.linux.runtime.LiveHydrantSnapshot
import kotlin.math.min

/**
 * Desktop-first anchored Live Systems Quick-Switcher Dropdown.
 * Shared across LandingActivity, ConsoleActivity, and DesktopActivity HUD so users can inspect
 * all installed & running Linux distros, launch/resume/suspend/stop in 1 click, or hop directly
 * to the EntropicUI desktop shell when installed.
 */
object SystemsQuickSwitcher {

    private var activePopup: PopupWindow? = null

    fun dismiss() {
        runCatching { activePopup?.dismiss() }
        activePopup = null
    }

    fun showDropdown(
        activity: Activity,
        anchor: View,
        catalog: DistroCatalog,
        prefs: PrefsStore,
        liveHydrants: List<LiveHydrantSnapshot>,
        currentDistroId: String? = null,
        onLaunch: (distroId: String, safe2d: Boolean) -> Unit,
        onSuspend: (distroId: String) -> Unit,
        onStop: (distroId: String) -> Unit,
        onOpenManage: (distroId: String?) -> Unit
    ) {
        dismiss()
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        fun dpF(v: Float): Float = v * d

        val hydrantById = liveHydrants.associateBy { it.distroId }
        val installed = catalog.allDistros().filter { def ->
            val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
            cfg.isDeployed && EntropicContracts.isDistroFilesystemReady(activity, def.id)
        }.sortedWith(
            compareByDescending<com.entropic.linux.data.DistroDefinition> { hydrantById.containsKey(it.id) }
                .thenByDescending { it.id == currentDistroId }
                .thenBy { it.displayName }
        )

        val liveCount = liveHydrants.count {
            it.phase != EntropicSessionService.PHASE_STOPPED && it.phase != EntropicSessionService.PHASE_PAUSED
        }
        val suspendedCount = liveHydrants.count { it.phase == EntropicSessionService.PHASE_PAUSED }
        val uiInstalled = EntropicUiCompanion.isInstalled(activity)

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = com.entropic.linux.ui.datum.DatumDrawables.hairlineBorder(
                context = activity,
                bgColor = com.entropic.linux.ui.datum.DatumTokens.PLATE,
                top = false,
                bottom = true,
                left = true,
                right = true,
                ruleColor = com.entropic.linux.ui.datum.DatumTokens.RULE_ACTIVE,
                freeCornerBottomLeftDp = com.entropic.linux.ui.datum.DatumTokens.RADIUS_WELL_DP,
                freeCornerBottomRightDp = com.entropic.linux.ui.datum.DatumTokens.RADIUS_WELL_DP
            )
            elevation = 0f
        }

        // Header
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "Linux systems"
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0f
            setTextColor(Color.parseColor("#E05A2B"))
        })
        titleCol.addView(TextView(activity).apply {
            val parts = buildList {
                add("${installed.size} installed")
                if (liveCount > 0) add("$liveCount live")
                if (suspendedCount > 0) add("$suspendedCount suspended")
            }
            text = parts.joinToString(" • ")
            textSize = 11f
            setTextColor(Color.parseColor("#9E9C94"))
        })
        header.addView(titleCol)

        if (uiInstalled) {
            header.addView(TextView(activity).apply {
                text = "EntropicUI"
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#7DA678"))
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#247DA678"))
                    cornerRadius = dpF(2f)
                    setStroke(dp(1), Color.parseColor("#667DA678"))
                }
            })
        }
        card.addView(header)

        // Installed Distros List
        if (installed.isEmpty()) {
            card.addView(TextView(activity).apply {
                text = "No Linux distributions installed yet. Open Systems to deploy your first workstation."
                textSize = 12f
                setTextColor(Color.parseColor("#9E9C94"))
                setPadding(0, dp(14), 0, dp(12))
            })
        } else {
            val listCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            for (def in installed) {
                val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
                val hyd = hydrantById[def.id]
                val isRunning = hyd != null && hyd.phase != EntropicSessionService.PHASE_PAUSED &&
                    hyd.phase != EntropicSessionService.PHASE_STOPPED
                val isPaused = hyd != null && hyd.phase == EntropicSessionService.PHASE_PAUSED
                val isCurrent = def.id == currentDistroId
                val displayName = cfg.customLabel.ifBlank { def.displayName }

                val statusTick = when {
                    isRunning -> com.entropic.linux.ui.datum.DatumTokens.PROVEN
                    isPaused -> com.entropic.linux.ui.datum.DatumTokens.CAUTION
                    isCurrent -> com.entropic.linux.ui.datum.DatumTokens.SIGNAL
                    else -> Color.TRANSPARENT
                }
                val rowIdle = if (statusTick != Color.TRANSPARENT) {
                    com.entropic.linux.ui.datum.DatumDrawables.selectionRow(
                        context = activity,
                        bgColor = com.entropic.linux.ui.datum.DatumTokens.PLATE,
                        signalWash = if (isCurrent) com.entropic.linux.ui.datum.DatumTokens.SIGNAL_WASH else Color.TRANSPARENT,
                        signalColor = statusTick,
                        bottomRuleColor = com.entropic.linux.ui.datum.DatumTokens.RULE
                    )
                } else {
                    com.entropic.linux.ui.datum.DatumDrawables.hairlineBorder(
                        context = activity,
                        bgColor = Color.TRANSPARENT,
                        bottom = true,
                        ruleColor = com.entropic.linux.ui.datum.DatumTokens.RULE
                    )
                }
                val rowHover = com.entropic.linux.ui.datum.DatumDrawables.selectionRow(
                    context = activity,
                    bgColor = com.entropic.linux.ui.datum.DatumTokens.PLATE_HOVER,
                    signalWash = com.entropic.linux.ui.datum.DatumTokens.SIGNAL_WASH,
                    signalColor = if (statusTick != Color.TRANSPARENT) statusTick else com.entropic.linux.ui.datum.DatumTokens.SIGNAL,
                    bottomRuleColor = com.entropic.linux.ui.datum.DatumTokens.RULE
                )

                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(10), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    setOnClickListener {
                        dismiss()
                        onLaunch(def.id, false)
                    }
                }
                EntropicUiCompanion.attachDesktopHover(row, rowIdle, rowHover)

                // Info column
                val infoCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                infoCol.addView(TextView(activity).apply {
                    text = displayName
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#ECEAE4"))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                val metaParts = buildList {
                    when {
                        isRunning -> add("Live")
                        isPaused -> add("Suspended")
                        else -> add("Ready")
                    }
                    add(if (cfg.guiTier == GuiTier.FAT) "FatGUI" else "ThinGUI")
                    if (hyd != null && hyd.rssMb > 0L) add("${hyd.rssMb} MB")
                    if (hyd != null && hyd.pidCount > 0) add("${hyd.pidCount} PIDs")
                }
                infoCol.addView(TextView(activity).apply {
                    text = metaParts.joinToString(" • ")
                    textSize = 10.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(
                        Color.parseColor(
                            when {
                                isRunning -> "#7DA678"
                                isPaused -> "#D4A14A"
                                else -> "#9E9C94"
                            }
                        )
                    )
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                row.addView(infoCol)

                // Quick actions
                if (isRunning || isPaused) {
                    if (isRunning) {
                        row.addView(makeMiniBtn(activity, "Pause", "#22252A", "#D4A14A", "#D4A14A") {
                            dismiss()
                            onSuspend(def.id)
                        }.apply {
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { marginStart = dp(5) }
                        })
                    }
                    row.addView(makeMiniBtn(activity, "Stop", "#0A0B0C", "#C94A4A", "#C94A4A") {
                        dismiss()
                        onStop(def.id)
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginStart = dp(5) }
                    })
                } else {
                    row.addView(makeMiniBtn(activity, "2D", "#22252A", "#9E9C94", "#474C54") {
                        dismiss()
                        onLaunch(def.id, true)
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginStart = dp(5) }
                    })
                }

                row.addView(
                    makeMiniBtn(
                        activity,
                        if (isRunning || isPaused) "Open" else "Launch",
                        "#22252A",
                        "#E05A2B",
                        "#E05A2B"
                    ) {
                        dismiss()
                        onLaunch(def.id, false)
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginStart = dp(5) }
                    }
                )

                listCol.addView(row)
            }

            val maxListH = (activity.resources.displayMetrics.heightPixels * 0.50f).toInt().coerceAtMost(dp(340))
            val scroll = ScrollView(activity).apply {
                addView(listCol)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            }
            // Clamp height nicely when many distros are installed
            listCol.measure(
                View.MeasureSpec.makeMeasureSpec(dp(360), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            if (listCol.measuredHeight > maxListH) {
                scroll.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, maxListH
                ).apply { topMargin = dp(4) }
            }
            card.addView(scroll)
        }

        // Footer bar
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        footer.addView(makeMiniBtn(activity, "Manage Systems", "#22252A", "#ECEAE4", "#2A2D32") {
            dismiss()
            onOpenManage(currentDistroId)
        }.apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(7), dp(12), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })

        if (uiInstalled) {
            footer.addView(makeMiniBtn(activity, "EntropicUI Home", "#191B1E", "#7DA678", "#7DA678") {
                dismiss()
                if (!EntropicUiCompanion.openEntropicUiDesktop(activity)) {
                    Toast.makeText(activity, "Unable to open EntropicUI", Toast.LENGTH_SHORT).show()
                }
            }.apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(7), dp(12), dp(7))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(8)
                }
            })
        }
        card.addView(footer)

        val dm = activity.resources.displayMetrics
        val popupW = min(dp(390), (dm.widthPixels * 0.90f).toInt())
        val popup = PopupWindow(card, popupW, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        activePopup = popup

        val loc = IntArray(2)
        anchor.getLocationOnScreen(loc)
        val xOff = (loc[0] + anchor.width - popupW).coerceIn(0, (dm.widthPixels - popupW).coerceAtLeast(0))
        val yOff = (loc[1] + anchor.height + dp(1)).coerceAtMost((dm.heightPixels - dp(120)).coerceAtLeast(0))
        popup.showAtLocation(activity.window.decorView, Gravity.NO_GRAVITY, xOff, yOff)
    }

    fun createSystemsChip(
        context: Context,
        installedCount: Int,
        liveCount: Int,
        onClick: (View) -> Unit
    ): TextView {
        val d = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        fun dpF(v: Float): Float = v * d

        val hasLive = liveCount > 0
        val label = when {
            hasLive -> "● Systems ($liveCount Live) ▾"
            installedCount > 0 -> "Systems ($installedCount) ▾"
            else -> "Systems ▾"
        }
        val idleBg = GradientDrawable().apply {
            setColor(Color.parseColor(if (hasLive) "#247DA678" else "#191B1E"))
            cornerRadius = dpF(2f)
            setStroke(dp(1), Color.parseColor(if (hasLive) "#7DA678" else "#2A2D32"))
        }
        val hoverBg = GradientDrawable().apply {
            setColor(Color.parseColor("#2A2D32"))
            cornerRadius = dpF(2f)
            setStroke(dp(1), Color.parseColor("#E05A2B"))
        }
        return TextView(context).apply {
            text = label
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor(if (hasLive) "#7DA678" else "#ECEAE4"))
            setPadding(dp(10), dp(5), dp(10), dp(5))
            EntropicUiCompanion.attachDesktopHover(this, idleBg, hoverBg)
            setOnClickListener { onClick(it) }
        }
    }

    fun createEntropicHomeChip(context: Context, onClick: () -> Unit): TextView {
        val d = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        fun dpF(v: Float): Float = v * d

        val idleBg = GradientDrawable().apply {
            setColor(Color.parseColor("#191B1E"))
            cornerRadius = dpF(2f)
            setStroke(dp(1), Color.parseColor("#474C54"))
        }
        val hoverBg = GradientDrawable().apply {
            setColor(Color.parseColor("#2A2D32"))
            cornerRadius = dpF(2f)
            setStroke(dp(1), Color.parseColor("#E05A2B"))
        }
        return TextView(context).apply {
            text = "EntropicUI"
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#E05A2B"))
            setPadding(dp(10), dp(5), dp(10), dp(5))
            EntropicUiCompanion.attachDesktopHover(this, idleBg, hoverBg)
            setOnClickListener { onClick() }
        }
    }

    private fun makeMiniBtn(
        context: Context,
        label: String,
        bgHex: String,
        fgHex: String,
        strokeHex: String,
        onClick: () -> Unit
    ): TextView {
        val d = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        fun dpF(v: Float): Float = v * d

        val idle = GradientDrawable().apply {
            setColor(Color.parseColor(bgHex))
            cornerRadius = dpF(2f)
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
        val hover = GradientDrawable().apply {
            setColor(Color.parseColor("#2A2D32"))
            cornerRadius = dpF(2f)
            setStroke(dp(1), Color.parseColor("#E05A2B"))
        }
        return TextView(context).apply {
            text = label
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(fgHex))
            setPadding(dp(8), dp(5), dp(8), dp(5))
            EntropicUiCompanion.attachDesktopHover(this, idle, hover)
            setOnClickListener { onClick() }
        }
    }
}
