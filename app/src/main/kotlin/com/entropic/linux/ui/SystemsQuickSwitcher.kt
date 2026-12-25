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

    fun isShowing(): Boolean = activePopup?.isShowing == true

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
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F50D141F"))
                cornerRadius = dpF(14f)
                setStroke(dp(1), Color.parseColor("#24364D"))
            }
            elevation = dpF(18f)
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
            text = "LINUX SYSTEMS"
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
            setTextColor(Color.parseColor("#00E5FF"))
        })
        titleCol.addView(TextView(activity).apply {
            val parts = buildList {
                add("${installed.size} installed")
                if (liveCount > 0) add("$liveCount live")
                if (suspendedCount > 0) add("$suspendedCount suspended")
            }
            text = parts.joinToString(" • ")
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
        })
        header.addView(titleCol)

        if (uiInstalled) {
            header.addView(TextView(activity).apply {
                text = "EntropicUI"
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#22C55E"))
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1A22C55E"))
                    cornerRadius = dpF(8f)
                    setStroke(dp(1), Color.parseColor("#6622C55E"))
                }
            })
        }
        card.addView(header)

        // Installed Distros List
        if (installed.isEmpty()) {
            card.addView(TextView(activity).apply {
                text = "No Linux distributions installed yet. Open Systems to deploy your first workstation."
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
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

                val rowIdle = GradientDrawable().apply {
                    setColor(Color.parseColor(if (isCurrent) "#162436" else "#101926"))
                    cornerRadius = dpF(10f)
                    setStroke(
                        dp(1),
                        Color.parseColor(
                            when {
                                isRunning -> "#22C55E"
                                isPaused -> "#F59E0B"
                                isCurrent -> "#00E5FF"
                                else -> "#1E2D40"
                            }
                        )
                    )
                }
                val rowHover = GradientDrawable().apply {
                    setColor(Color.parseColor("#182A40"))
                    cornerRadius = dpF(10f)
                    setStroke(dp(1), Color.parseColor("#00E5FF"))
                }

                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(9), dp(8), dp(9))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(7) }
                    setOnClickListener {
                        dismiss()
                        onLaunch(def.id, false)
                    }
                }
                EntropicUiCompanion.attachDesktopHover(row, rowIdle, rowHover)

                // Status dot
                row.addView(View(activity).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(
                            Color.parseColor(
                                when {
                                    isRunning -> "#22C55E"
                                    isPaused -> "#F59E0B"
                                    else -> "#475569"
                                }
                            )
                        )
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(9) }
                })

                // Info column
                val infoCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                infoCol.addView(TextView(activity).apply {
                    text = displayName
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#F1F5F9"))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                val metaParts = buildList {
                    when {
                        isRunning -> add("LIVE")
                        isPaused -> add("SUSPENDED")
                        else -> add("READY")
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
                                isRunning -> "#86EFAC"
                                isPaused -> "#FCD34D"
                                else -> "#94A3B8"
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
                        row.addView(makeMiniBtn(activity, "Pause", "#1E293B", "#FCD34D", "#78531A") {
                            dismiss()
                            onSuspend(def.id)
                        }.apply {
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { marginStart = dp(5) }
                        })
                    }
                    row.addView(makeMiniBtn(activity, "Stop", "#2A1218", "#FB7185", "#7F1D32") {
                        dismiss()
                        onStop(def.id)
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginStart = dp(5) }
                    })
                } else {
                    row.addView(makeMiniBtn(activity, "2D", "#152030", "#94A3B8", "#2B3D54") {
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
                        "#0D3542",
                        "#00E5FF",
                        "#00B4D8"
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
        footer.addView(makeMiniBtn(activity, "Manage Systems", "#152030", "#E2E8F0", "#2A3B52") {
            dismiss()
            onOpenManage(currentDistroId)
        }.apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(7), dp(12), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })

        if (uiInstalled) {
            footer.addView(makeMiniBtn(activity, "EntropicUI Home", "#0F2922", "#34D399", "#10B981") {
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
            setOnDismissListener {
                if (activePopup === this) activePopup = null
            }
        }
        activePopup = popup

        val loc = IntArray(2)
        anchor.getLocationOnScreen(loc)
        val xOff = (loc[0] + anchor.width - popupW).coerceIn(dp(8), (dm.widthPixels - popupW - dp(8)).coerceAtLeast(dp(8)))
        val yOff = (loc[1] + anchor.height + dp(6)).coerceAtMost((dm.heightPixels - dp(120)).coerceAtLeast(dp(8)))
        popup.showAtLocation(activity.window.decorView, Gravity.NO_GRAVITY, xOff, yOff)
    }

    fun updateSystemsChip(
        chip: TextView,
        installedCount: Int,
        liveCount: Int
    ) {
        val d = chip.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        fun dpF(v: Float): Float = v * d

        val hasLive = liveCount > 0
        val label = when {
            hasLive -> "● Systems ($liveCount Live) ▾"
            installedCount > 0 -> "Systems ($installedCount) ▾"
            else -> "Systems ▾"
        }
        val idleBg = GradientDrawable().apply {
            setColor(Color.parseColor(if (hasLive) "#1A22C55E" else "#121C2A"))
            cornerRadius = dpF(8f)
            setStroke(dp(1), Color.parseColor(if (hasLive) "#22C55E" else "#26384E"))
        }
        val hoverBg = GradientDrawable().apply {
            setColor(Color.parseColor("#24354B"))
            cornerRadius = dpF(8f)
            setStroke(dp(1), Color.parseColor("#00E5FF"))
        }
        chip.text = label
        chip.setTextColor(Color.parseColor(if (hasLive) "#4ADE80" else "#CBD5E1"))
        EntropicUiCompanion.attachDesktopHover(chip, idleBg, hoverBg)
    }

    fun createSystemsChip(
        context: Context,
        installedCount: Int,
        liveCount: Int,
        onClick: (View) -> Unit
    ): TextView {
        val d = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()

        return TextView(context).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            updateSystemsChip(this, installedCount, liveCount)
            setOnClickListener { onClick(it) }
        }
    }

    fun createEntropicHomeChip(context: Context, onClick: () -> Unit): TextView {
        val d = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        fun dpF(v: Float): Float = v * d

        val idleBg = GradientDrawable().apply {
            setColor(Color.parseColor("#0F242B"))
            cornerRadius = dpF(8f)
            setStroke(dp(1), Color.parseColor("#1D5C6B"))
        }
        val hoverBg = GradientDrawable().apply {
            setColor(Color.parseColor("#143B47"))
            cornerRadius = dpF(8f)
            setStroke(dp(1), Color.parseColor("#00E5FF"))
        }
        return TextView(context).apply {
            text = "EntropicUI"
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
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
            cornerRadius = dpF(7f)
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
        val hover = GradientDrawable().apply {
            setColor(Color.parseColor("#21344A"))
            cornerRadius = dpF(7f)
            setStroke(dp(1), Color.parseColor("#00E5FF"))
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
