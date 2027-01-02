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
import com.entropic.linux.deploy.PermissionGate
import com.entropic.linux.runtime.EntropicSessionService
import com.entropic.linux.runtime.EntropicUiCompanion
import com.entropic.linux.runtime.DeviceCaps
import com.entropic.linux.runtime.HardwareProbe
import com.entropic.linux.runtime.LiveHydrantSnapshot
import com.entropic.linux.ui.datum.DatumDrawables
import com.entropic.linux.ui.datum.DatumTokens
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

        // F11: the console disables Launch/Open until the setup gate clears (required
        // permissions + deployable hardware); a quick-switcher tap must not bypass it.
        // F11b: the sysfs probe is cached process-wide for a short TTL — every dropdown
        // open used to pay a fresh synchronous HardwareProbe on the UI thread.
        val gateCaps = cachedGateCaps(activity)
        val launchGateReady = PermissionGate(activity, prefs).evaluate(gateCaps).allRequiredGranted &&
            gateCaps.canDeploy

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = DatumDrawables.hairlineBorder(
                context = activity,
                bgColor = DatumTokens.PLATE,
                top = false,
                bottom = true,
                left = true,
                right = true,
                ruleColor = DatumTokens.RULE_ACTIVE,
                freeCornerBottomLeftDp = DatumTokens.RADIUS_WELL_DP,
                freeCornerBottomRightDp = DatumTokens.RADIUS_WELL_DP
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
            setTextColor(DatumTokens.INK)
        })
        titleCol.addView(TextView(activity).apply {
            val parts = buildList {
                add("${installed.size} installed")
                if (liveCount > 0) add("$liveCount live")
                if (suspendedCount > 0) add("$suspendedCount suspended")
            }
            text = parts.joinToString(" • ")
            textSize = 11f
            setTextColor(DatumTokens.INK_SECONDARY)
        })
        header.addView(titleCol)

        if (uiInstalled) {
            header.addView(TextView(activity).apply {
                text = "EntropicUI"
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                setTextColor(DatumTokens.PROVEN)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = GradientDrawable().apply {
                    setColor(DatumTokens.withAlpha(DatumTokens.PROVEN, 0x24))
                    cornerRadius = dpF(DatumTokens.RADIUS_WELL_DP)
                    setStroke(dp(1), DatumTokens.withAlpha(DatumTokens.PROVEN, 0x66))
                }
            })
        }
        card.addView(header)

        // Installed Distros List
        if (installed.isEmpty()) {
            card.addView(TextView(activity).apply {
                text = "No Linux distributions installed yet. Open Systems to deploy your first workstation."
                textSize = 12f
                setTextColor(DatumTokens.INK_SECONDARY)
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
                    isRunning -> DatumTokens.PROVEN
                    isPaused -> DatumTokens.CAUTION
                    isCurrent -> DatumTokens.SIGNAL
                    else -> Color.TRANSPARENT
                }
                val rowIdle = if (statusTick != Color.TRANSPARENT) {
                    DatumDrawables.selectionRow(
                        context = activity,
                        bgColor = DatumTokens.PLATE,
                        signalWash = if (isCurrent) DatumTokens.SIGNAL_WASH else Color.TRANSPARENT,
                        signalColor = statusTick,
                        bottomRuleColor = DatumTokens.RULE
                    )
                } else {
                    DatumDrawables.hairlineBorder(
                        context = activity,
                        bgColor = Color.TRANSPARENT,
                        bottom = true,
                        ruleColor = DatumTokens.RULE
                    )
                }
                val rowHover = DatumDrawables.selectionRow(
                    context = activity,
                    bgColor = DatumTokens.PLATE_HOVER,
                    signalWash = DatumTokens.SIGNAL_WASH,
                    signalColor = if (statusTick != Color.TRANSPARENT) statusTick else DatumTokens.SIGNAL,
                    bottomRuleColor = DatumTokens.RULE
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
                        if (launchGateReady) {
                            onLaunch(def.id, false)
                        } else {
                            Toast.makeText(activity, "Finish the Setup checklist before launching.", Toast.LENGTH_SHORT).show()
                            onOpenManage(def.id)
                        }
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
                    setTextColor(DatumTokens.INK)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                val metaParts = buildList {
                    when {
                        isRunning -> add("Live")
                        isPaused -> add("Suspended")
                        else -> add("Ready")
                    }
                    add(cfg.guiTier.shortBadge)
                    if (hyd != null && hyd.rssMb > 0L) add("${hyd.rssMb} MB")
                    if (hyd != null && hyd.pidCount > 0) add("${hyd.pidCount} PIDs")
                }
                infoCol.addView(TextView(activity).apply {
                    text = metaParts.joinToString(" • ")
                    textSize = 10.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(
                        when {
                            isRunning -> DatumTokens.PROVEN
                            isPaused -> DatumTokens.CAUTION
                            else -> DatumTokens.INK_SECONDARY
                        }
                    )
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                row.addView(infoCol)

                // Quick actions
                if (isRunning || isPaused) {
                    if (isRunning) {
                        row.addView(makeMiniBtn(activity, "Pause", DatumTokens.PLATE_HOVER, DatumTokens.CAUTION, DatumTokens.CAUTION) {
                            dismiss()
                            onSuspend(def.id)
                        }.apply {
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { marginStart = dp(5) }
                        })
                    }
                    row.addView(makeMiniBtn(activity, "Stop", DatumTokens.WELL, DatumTokens.STOP, DatumTokens.STOP) {
                        // R7-13: this ~30dp mini Stop sits directly next to Open/Launch — a
                        // fat-finger killed a RUNNING node's unsaved guest work in one tap.
                        // Confirm before the teardown (same as uninstall/reset/restore).
                        dismiss()
                        // R9-19: this was the only untracked modal in the switcher — a destroy
                        // while open leaked the window on the dead host activity. The host's
                        // trackDialog is activity-private, so mirror the destroy-dismiss via a
                        // safe LifecycleOwner cast (plain Activity is NOT a LifecycleOwner —
                        // the R7-1 gate class).
                        val stopDlg = androidx.appcompat.app.AlertDialog.Builder(activity)
                            .setTitle("Shut Down Linux")
                            .setMessage("Shutting down syncs the guest filesystem and closes the session — any unsaved work inside Linux is lost. Continue?")
                            .setPositiveButton("Shut Down") { _, _ -> onStop(def.id) }
                            .setNegativeButton("Cancel", null)
                            .create()
                        (activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.let { lc ->
                            val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
                                if (e == androidx.lifecycle.Lifecycle.Event.ON_DESTROY) {
                                    runCatching { stopDlg.dismiss() }
                                }
                            }
                            runCatching { lc.addObserver(obs) }
                            stopDlg.setOnDismissListener { runCatching { lc.removeObserver(obs) } }
                        }
                        stopDlg.show()
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginStart = dp(5) }
                    })
                } else {
                    row.addView(makeMiniBtn(activity, "2D", DatumTokens.PLATE_HOVER, DatumTokens.INK_SECONDARY, DatumTokens.RULE_ACTIVE) {
                        dismiss()
                        if (launchGateReady) {
                            onLaunch(def.id, true)
                        } else {
                            Toast.makeText(activity, "Finish the Setup checklist before launching.", Toast.LENGTH_SHORT).show()
                            onOpenManage(def.id)
                        }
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
                        DatumTokens.SIGNAL,
                        DatumTokens.SIGNAL_FG,
                        DatumTokens.SIGNAL
                    ) {
                        dismiss()
                        if (launchGateReady) {
                            onLaunch(def.id, false)
                        } else {
                            Toast.makeText(activity, "Finish the Setup checklist before launching.", Toast.LENGTH_SHORT).show()
                            onOpenManage(def.id)
                        }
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
        footer.addView(makeMiniBtn(activity, "Manage systems", DatumTokens.PLATE_HOVER, DatumTokens.INK, DatumTokens.RULE) {
            dismiss()
            onOpenManage(currentDistroId)
        }.apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(7), dp(12), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })

        if (uiInstalled) {
            footer.addView(makeMiniBtn(activity, "EntropicUI home", DatumTokens.PLATE, DatumTokens.PROVEN, DatumTokens.PROVEN) {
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
            hasLive -> "Systems ($liveCount live)"
            installedCount > 0 -> "Systems ($installedCount)"
            else -> "Systems"
        }
        val idleBg = GradientDrawable().apply {
            setColor(if (hasLive) DatumTokens.withAlpha(DatumTokens.PROVEN, 0x24) else DatumTokens.PLATE)
            cornerRadius = dpF(DatumTokens.RADIUS_WELL_DP)
            setStroke(dp(1), if (hasLive) DatumTokens.PROVEN else DatumTokens.RULE)
        }
        val hoverBg = GradientDrawable().apply {
            setColor(DatumTokens.PLATE_HOVER)
            cornerRadius = dpF(DatumTokens.RADIUS_WELL_DP)
            setStroke(dp(1), DatumTokens.RULE_ACTIVE)
        }
        return TextView(context).apply {
            text = label
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(if (hasLive) DatumTokens.PROVEN else DatumTokens.INK)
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
            setColor(DatumTokens.PLATE)
            cornerRadius = dpF(DatumTokens.RADIUS_WELL_DP)
            setStroke(dp(1), DatumTokens.RULE_ACTIVE)
        }
        val hoverBg = GradientDrawable().apply {
            setColor(DatumTokens.PLATE_HOVER)
            cornerRadius = dpF(DatumTokens.RADIUS_WELL_DP)
            setStroke(dp(1), DatumTokens.RULE_ACTIVE)
        }
        return TextView(context).apply {
            text = "EntropicUI"
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(DatumTokens.INK)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            EntropicUiCompanion.attachDesktopHover(this, idleBg, hoverBg)
            setOnClickListener { onClick() }
        }
    }

    private fun makeMiniBtn(
        context: Context,
        label: String,
        bgColor: Int,
        fgColor: Int,
        strokeColor: Int,
        onClick: () -> Unit
    ): TextView {
        val d = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        fun dpF(v: Float): Float = v * d

        val idle = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dpF(DatumTokens.RADIUS_WELL_DP)
            setStroke(dp(1), strokeColor)
        }
        val hover = GradientDrawable().apply {
            setColor(DatumTokens.PLATE_HOVER)
            cornerRadius = dpF(DatumTokens.RADIUS_WELL_DP)
            setStroke(dp(1), DatumTokens.RULE_ACTIVE)
        }
        return TextView(context).apply {
            text = label
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(fgColor)
            setPadding(dp(8), dp(5), dp(8), dp(5))
            EntropicUiCompanion.attachDesktopHover(this, idle, hover)
            setOnClickListener { onClick() }
        }
    }

    @Volatile
    private var cachedCaps: DeviceCaps? = null
    @Volatile
    private var cachedCapsAtMs = 0L

    private fun cachedGateCaps(activity: android.app.Activity): DeviceCaps {
        val now = android.os.SystemClock.elapsedRealtime()
        val c = cachedCaps
        if (c != null && now - cachedCapsAtMs < 3_000L) return c
        val fresh = HardwareProbe(activity).probe()
        cachedCaps = fresh
        cachedCapsAtMs = now
        return fresh
    }
}
