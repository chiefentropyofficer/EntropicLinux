package com.entropic.linux.ui.console

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.entropic.linux.EntropicContracts
import com.entropic.linux.conduit.AdapterBuildOutcome
import com.entropic.linux.conduit.BuilderCallbacks
import com.entropic.linux.conduit.ConduitAdapterStore
import com.entropic.linux.conduit.ConduitCubeCompiler
import com.entropic.linux.conduit.ConduitRecipeRegistry
import com.entropic.linux.conduit.CtorRecipe
import com.entropic.linux.conduit.CtorSlot
import com.entropic.linux.conduit.EliminationChamberReport
import com.entropic.linux.conduit.EliminationChamberRunner
import com.entropic.linux.conduit.GloveboxBits
import com.entropic.linux.conduit.GloveboxEntryRecord
import com.entropic.linux.conduit.GloveboxIo
import com.entropic.linux.conduit.PreviewFrameUpdate
import com.entropic.linux.conduit.ResolvedConduitAdapter
import com.entropic.linux.conduit.SiliconVector
import com.entropic.linux.conduit.SlotBuildUpdate
import java.io.File
import com.entropic.linux.data.DistroCatalog
import com.entropic.linux.data.DistroDefinition
import com.entropic.linux.data.DistroRuntimeConfig
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.runtime.ContainerSupervisor
import com.entropic.linux.runtime.DeviceCaps
import com.entropic.linux.runtime.SynthProcGenerator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import com.entropic.linux.ui.datum.DatumTokens

/**
 * Interactive Hardware Conduit Adapter Builder UI:
 *  - Quick Build / First-Launch Mode: Live 320x180 GPU GFX test display + 9-slot status strip +
 *    live Constructor Shell + Potential-vs-Actual Capability Scorecard.
 *  - Advanced Build Workbench: Runs Tier P1+P2+P3 read-only silicon probe first, allows inspecting,
 *    pinning, or removing constructors per slot and configuring Bi-Directional Glovebox entries with
 *    real-time conflict validation, then builds, tests, and seals Primary.
 */
object AdapterBuilderDialog {

    fun showQuickBuild(
        activity: AppCompatActivity,
        distro: DistroDefinition,
        cfg: DistroRuntimeConfig,
        caps: DeviceCaps,
        prefs: PrefsStore,
        supervisor: ContainerSupervisor,
        synthGenerator: SynthProcGenerator,
        buildMode: String = "quick",
        pinnedByUser: Map<CtorSlot, String> = emptyMap(),
        bannedByUser: Set<String> = emptySet(),
        extraGloveboxEntries: List<GloveboxEntryRecord> = emptyList(),
        onFinished: (ResolvedConduitAdapter?) -> Unit = {}
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(DatumTokens.HEX_GROUND))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        // Header
        val hdrRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "Adapter builder"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(DatumTokens.HEX_SIGNAL))
        })
        titleCol.addView(TextView(activity).apply {
            text = "${distro.displayName} • ${buildMode.replaceFirstChar { it.uppercase(Locale.US) }}"
            textSize = 11.5f
            setTextColor(Color.parseColor(DatumTokens.HEX_INK_SECONDARY))
        })
        hdrRow.addView(titleCol)
        val badgeTv = TextView(activity).apply {
            text = "Probing"
            textSize = 10.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(DatumTokens.HEX_GROUND))
            background = pill(activity, DatumTokens.HEX_SIGNAL, DatumTokens.HEX_SIGNAL, 2)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        hdrRow.addView(badgeTv)
        root.addView(hdrRow)

        // Live 320x180 GPU GFX Test Display Panel
        val gfxCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(activity, DatumTokens.HEX_WELL, DatumTokens.HEX_PLATE_HOVER, 2)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        val ivGfx = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.parseColor(DatumTokens.HEX_WELL))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(136))
        }
        val tvGfxMeta = TextView(activity).apply {
            text = "Waiting for live GPU micro-kernel frame (320×180)..."
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(DatumTokens.HEX_INK))
            setPadding(dp(4), dp(4), dp(4), 0)
        }
        gfxCard.addView(ivGfx)
        gfxCard.addView(tvGfxMeta)
        root.addView(gfxCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // 9-Slot Live Rubik's Cube Status Grid (Row 1: 5 slots, Row 2: 4 slots)
        val slotPills = LinkedHashMap<CtorSlot, TextView>()
        val row1 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val row2 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        CtorSlot.ordered.forEachIndexed { idx, slot ->
            val tv = TextView(activity).apply {
                text = slot.shortTag
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor(DatumTokens.HEX_INK_SECONDARY))
                background = pill(activity, DatumTokens.HEX_PLATE, DatumTokens.HEX_RULE, 2)
                setPadding(dp(7), dp(4), dp(7), dp(4))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                }
            }
            slotPills[slot] = tv
            if (idx < 5) row1.addView(tv) else row2.addView(tv)
        }
        root.addView(row1, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(4)
        })
        root.addView(row2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        // Live Constructor Shell Console
        val shellScroll = ScrollView(activity).apply {
            background = pill(activity, DatumTokens.HEX_WELL, DatumTokens.HEX_PLATE_HOVER, 2)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(132)).apply {
                bottomMargin = dp(8)
            }
        }
        val tvShell = TextView(activity).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(DatumTokens.HEX_INK))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            text = "[INIT] Preparing reductionist hardware probe...\n"
        }
        shellScroll.addView(tvShell)
        root.addView(shellScroll)

        // Outcome Evaluation Scorecard (hidden until completion)
        val scorePanel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(activity, DatumTokens.HEX_GROUND, DatumTokens.HEX_RULE, 2)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            visibility = View.GONE
        }
        val tvScoreHeadline = TextView(activity).apply {
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(DatumTokens.HEX_PROVEN))
        }
        val pbScore = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10)).apply {
                topMargin = dp(4)
                bottomMargin = dp(6)
            }
        }
        val tvScoreBreakdown = TextView(activity).apply {
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(DatumTokens.HEX_INK))
        }
        scorePanel.addView(tvScoreHeadline)
        scorePanel.addView(pbScore)
        scorePanel.addView(tvScoreBreakdown)
        root.addView(scorePanel)

        val outerScroll = ScrollView(activity).apply { addView(root) }

        var buildJob: Job? = null
        var builtAdapter: ResolvedConduitAdapter? = null
        var fullLogText = ""

        val dlg = AlertDialog.Builder(activity)
            .setView(outerScroll)
            .setCancelable(false)
            .setPositiveButton("Running...", null)
            .setNeutralButton("Copy Log", null)
            .create()

        dlg.setOnShowListener {
            val posBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
            val neuBtn = dlg.getButton(AlertDialog.BUTTON_NEUTRAL)
            posBtn.isEnabled = false
            neuBtn.setOnClickListener {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Entropic Adapter Build", fullLogText))
                Toast.makeText(activity, "Build trace copied to clipboard.", Toast.LENGTH_SHORT).show()
            }
            posBtn.setOnClickListener {
                dlg.dismiss()
                onFinished(builtAdapter)
            }

            val compiler = ConduitCubeCompiler(activity, supervisor, synthGenerator)
            val shellBuf = StringBuilder()

            buildJob = activity.lifecycleScope.launch {
                // F5: solveAndBuild shells out, reads files, and parses JSON stores — any
                // throw here used to trap the user in this non-cancelable modal with a
                // permanently disabled button. Cancellation (dialog dismissed) is rethrown.
                try {
                val outcome: AdapterBuildOutcome = compiler.solveAndBuild(
                    distro = distro,
                    cfg = cfg,
                    caps = caps,
                    buildMode = buildMode,
                    pinnedByUser = pinnedByUser,
                    bannedByUser = bannedByUser,
                    extraGloveboxEntries = extraGloveboxEntries,
                    callbacks = BuilderCallbacks(
                        onShell = { line ->
                            activity.runOnUiThread {
                                if (activity.isFinishing || activity.isDestroyed || !dlg.isShowing) return@runOnUiThread
                                shellBuf.append(line).append('\n')
                                tvShell.text = shellBuf.toString()
                                shellScroll.post { shellScroll.fullScroll(View.FOCUS_DOWN) }
                            }
                        },
                        onSlot = { upd: SlotBuildUpdate ->
                            activity.runOnUiThread {
                                if (activity.isFinishing || activity.isDestroyed || !dlg.isShowing) return@runOnUiThread
                                val pillView = slotPills[upd.slot] ?: return@runOnUiThread
                                when (upd.state) {
                                    "testing" -> {
                                        pillView.text = "${upd.slot.shortTag}…"
                                        pillView.setTextColor(Color.parseColor(DatumTokens.HEX_SIGNAL))
                                        pillView.background = pill(activity, DatumTokens.HEX_PLATE, DatumTokens.HEX_SIGNAL, 2)
                                    }
                                    "passed" -> {
                                        pillView.text = "${upd.slot.shortTag} ✓"
                                        pillView.setTextColor(Color.parseColor(DatumTokens.HEX_PROVEN))
                                        pillView.background = pill(activity, DatumTokens.HEX_PLATE, DatumTokens.HEX_PROVEN, 2)
                                    }
                                    "quarantined" -> {
                                        pillView.text = "${upd.slot.shortTag} ⛨"
                                        pillView.setTextColor(Color.parseColor(DatumTokens.HEX_CAUTION))
                                        pillView.background = pill(activity, DatumTokens.HEX_PLATE, DatumTokens.HEX_CAUTION, 2)
                                    }
                                    "backtrack" -> {
                                        pillView.text = "${upd.slot.shortTag} ↺"
                                        pillView.setTextColor(Color.parseColor(DatumTokens.HEX_CAUTION))
                                        pillView.background = pill(activity, DatumTokens.HEX_PLATE, DatumTokens.HEX_CAUTION, 2)
                                    }
                                    else -> {
                                        pillView.text = "${upd.slot.shortTag} ✕"
                                        pillView.setTextColor(Color.parseColor(DatumTokens.HEX_STOP))
                                        pillView.background = pill(activity, DatumTokens.HEX_WELL, DatumTokens.HEX_STOP, 2)
                                    }
                                }
                            }
                        },
                        onPreview = { frame: PreviewFrameUpdate ->
                            activity.runOnUiThread {
                                if (activity.isFinishing || activity.isDestroyed || !dlg.isShowing) return@runOnUiThread
                                ivGfx.setImageBitmap(frame.bitmap)
                                val tag = if (frame.passed) "PASS" else "FAIL"
                                tvGfxMeta.setTextColor(Color.parseColor(if (frame.passed) DatumTokens.HEX_PROVEN else DatumTokens.HEX_STOP))
                                tvGfxMeta.text = "${frame.kernelId} • ${frame.renderer.take(36)} • ${frame.latencyMs}ms • CRC ${frame.crcHex} • $tag"
                            }
                        }
                    )
                )

                if (activity.isFinishing || activity.isDestroyed || !dlg.isShowing) return@launch
                fullLogText = outcome.logLines.joinToString("\n")
                builtAdapter = outcome.adapter

                if (outcome.success && outcome.adapter != null) {
                    val ad = outcome.adapter
                    // Sync PrefsStore latched pipe & display summary cleanly with sealed Primary adapter
                    val fp = supervisor.hardwareProbe.computeFingerprint(distro.mesaAbiKey, supervisor.vaultManager)
                    prefs.latchResolvedPipe(distro.id, ad.resolvedGpuPipe, ad.verifiedRenderer, fp, distro.defaultDe)
                    prefs.updateDistroConfig(distro.id, distro.defaultDe) { cur ->
                        cur.copy(
                            latchedDisplayDriver = ad.resolvedDisplayDriver,
                            displayDriverSummary = "Adapter ${ad.scorecard.percentage}% (${ad.verifiedRenderer.take(32)})"
                        )
                    }
                    // Phase 3: Automatically run Post-Adapter Elimination Chamber to verify surviving pipes/drivers/native-res
                    badgeTv.text = "Chamber"
                    badgeTv.background = pill(activity, DatumTokens.HEX_CAUTION, DatumTokens.HEX_CAUTION, 2)
                    val chamberReport: EliminationChamberReport? = runCatching {
                        val runner = EliminationChamberRunner(activity, supervisor, synthGenerator)
                        runner.runChamber(
                            distro = distro,
                            cfg = prefs.getDistroConfig(distro.id, distro.defaultDe),
                            caps = caps,
                            sealedAdapter = ad,
                            prefs = prefs
                        ) { line ->
                            activity.runOnUiThread {
                                if (activity.isFinishing || activity.isDestroyed || !dlg.isShowing) return@runOnUiThread
                                shellBuf.append(line).append('\n')
                                tvShell.text = shellBuf.toString()
                                shellScroll.post { shellScroll.fullScroll(View.FOCUS_DOWN) }
                            }
                        }
                    }.getOrNull()
                    fullLogText = shellBuf.toString()

                    // Clone the Master Blueprint + Elimination Chamber automatically into any other installed distros
                    val clonedCount = withContext(Dispatchers.IO) {
                        compiler.cloneBlueprintToInstalledDistros(
                            blueprint = ad,
                            catalog = DistroCatalog(activity),
                            prefs = prefs,
                            caps = caps,
                            overwriteAdvanced = false
                        )
                    }

                    badgeTv.text = "Sealed ${ad.scorecard.percentage}%"
                    badgeTv.background = pill(activity, DatumTokens.HEX_PROVEN, DatumTokens.HEX_PROVEN, 2)
                    scorePanel.visibility = View.VISIBLE
                    tvScoreHeadline.setTextColor(Color.parseColor(if (ad.scorecard.percentage >= 75) DatumTokens.HEX_PROVEN else DatumTokens.HEX_CAUTION))
                    tvScoreHeadline.text = "Score: ${ad.scorecard.actualTotal} / ${ad.scorecard.potentialTotal} (${ad.scorecard.percentage}% of Silicon Potential)"
                    pbScore.progress = ad.scorecard.percentage
                    tvScoreBreakdown.text = buildString {
                        ad.scorecard.entries.forEach { e ->
                            appendLine(String.format(Locale.US, "%-4s %2d/%-2d [%-8s] %s", e.slot.shortTag, e.actualPoints, e.potentialPoints, e.status, e.recipeTitle))
                        }
                        if (ad.gloveboxEntries.isNotEmpty() || ad.gloveboxGlobalMask != 0) {
                            appendLine("Glovebox: global=${GloveboxBits.describeMask(ad.gloveboxGlobalMask)}")
                            ad.gloveboxEntries.forEach { g ->
                                appendLine("  ⛨ ${g.commName}: ${GloveboxBits.describeMask(g.policyMask)}")
                            }
                        }
                        if (chamberReport != null) {
                            appendLine("Chamber: ${chamberReport.compactSummary()}")
                        }
                        appendLine("Blueprint: Master saved" + if (clonedCount > 0) " • cloned to $clonedCount other distro(s)" else " • auto-clones on future distro deploys")
                    }.trimEnd()
                    posBtn.text = "Done (Blueprint + Chamber Saved)"
                    posBtn.isEnabled = true
                } else {
                    badgeTv.text = "Failed"
                    badgeTv.setTextColor(Color.WHITE)
                    badgeTv.background = pill(activity, DatumTokens.HEX_STOP, DatumTokens.HEX_STOP, 2)
                    scorePanel.visibility = View.VISIBLE
                    tvScoreHeadline.setTextColor(Color.parseColor(DatumTokens.HEX_STOP))
                    tvScoreHeadline.text = "Build Unsuccessful — Prior Primary Preserved"
                    pbScore.progress = 0
                    tvScoreBreakdown.text = outcome.summary
                    posBtn.text = "Close"
                    posBtn.isEnabled = true
                }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    // F5: an exception must never trap the user in the non-cancelable modal.
                    if (activity.isFinishing || activity.isDestroyed || !dlg.isShowing) return@launch
                    fullLogText = "Build failed: ${t.message ?: t.javaClass.simpleName}"
                    badgeTv.text = "Failed"
                    badgeTv.setTextColor(Color.WHITE)
                    badgeTv.background = pill(activity, DatumTokens.HEX_STOP, DatumTokens.HEX_STOP, 2)
                    scorePanel.visibility = View.VISIBLE
                    tvScoreHeadline.setTextColor(Color.parseColor(DatumTokens.HEX_STOP))
                    tvScoreHeadline.text = "Build Error"
                    pbScore.progress = 0
                    tvScoreBreakdown.text = t.stackTraceToString().take(1500)
                    posBtn.text = "Close"
                    posBtn.isEnabled = true
                    dlg.setCancelable(true)
                }
            }
        }
        // A destroyed activity must release this non-cancelable modal: it previously stayed
        // on screen with a disabled button on a dead window (leak + trap).
        val quickDestroyObserver = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_DESTROY) {
                runCatching { dlg.dismiss() }
            }
        }
        runCatching { activity.lifecycle.addObserver(quickDestroyObserver) }
        dlg.setOnDismissListener {
            buildJob?.cancel()
            runCatching { activity.lifecycle.removeObserver(quickDestroyObserver) }
        }
        com.entropic.linux.ui.datum.DatumAnchors.anchorDialogBelowSpine(dlg, activity, widthMode = 2)
        dlg.show()
    }

    /**
     * Advanced Build Workbench:
     *  1. Runs read-only Tier P1+P2+P3 silicon probe first.
     *  2. Displays interactive 9-slot constructor list (pin/auto/ban) + Bi-Directional Glovebox
     *     entries with real-time conflict verification.
     *  3. Launches the live GFX + Shell test runner and seals the verified Primary adapter.
     */
    fun showAdvancedBuild(
        activity: AppCompatActivity,
        distro: DistroDefinition,
        cfg: DistroRuntimeConfig,
        caps: DeviceCaps,
        prefs: PrefsStore,
        supervisor: ContainerSupervisor,
        synthGenerator: SynthProcGenerator,
        onFinished: (ResolvedConduitAdapter?) -> Unit = {}
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()

        val progressDlg = AlertDialog.Builder(activity)
            .setTitle("Probing Silicon Hardware...")
            .setMessage("Reading KGSL/Mali kernel ABI, ARM64 ISA, cache topology, Vulkan limits, and HW codecs...")
            .setCancelable(false)
            .show()

        val compiler = ConduitCubeCompiler(activity, supervisor, synthGenerator)
        // Dismiss the non-cancelable modal if the activity dies mid-probe: a cancelled
        // coroutine used to skip the dismiss() line entirely, leaking the window (and
        // leaving a dead modal on screen).
        val destroyObserver = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_DESTROY) {
                runCatching { progressDlg.dismiss() }
            }
        }
        runCatching { activity.lifecycle.addObserver(destroyObserver) }
        activity.lifecycleScope.launch {
            try {
                val vec: SiliconVector = withContext(Dispatchers.IO) {
                    compiler.probeSiliconOnly(distro, cfg, caps)
                }
                if (activity.isFinishing || activity.isDestroyed) return@launch
                openWorkbenchDialog(activity, distro, cfg, caps, prefs, supervisor, synthGenerator, vec, onFinished)
            } finally {
                runCatching { progressDlg.dismiss() }
                runCatching { activity.lifecycle.removeObserver(destroyObserver) }
            }
        }
    }

    private fun openWorkbenchDialog(
        activity: AppCompatActivity,
        distro: DistroDefinition,
        cfg: DistroRuntimeConfig,
        caps: DeviceCaps,
        prefs: PrefsStore,
        supervisor: ContainerSupervisor,
        synthGenerator: SynthProcGenerator,
        vec: SiliconVector,
        onFinished: (ResolvedConduitAdapter?) -> Unit
    ) {
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()

        val pinned = LinkedHashMap<CtorSlot, String>()
        val banned = LinkedHashSet<String>()
        val existingPrimary = ConduitAdapterStore.loadPrimary(activity, distro.id)
        val liveGbSnap = GloveboxIo.readShm(File(EntropicContracts.nodeRuntimeDir(activity, distro.id), EntropicContracts.FILE_GLOVEBOX_SHM))
        val customGloveboxMap = LinkedHashMap<String, GloveboxEntryRecord>()
        existingPrimary?.gloveboxEntries?.forEach { customGloveboxMap[it.commName] = it }
        liveGbSnap?.entries?.forEach { e ->
            val cur = customGloveboxMap[e.commName]
            customGloveboxMap[e.commName] = if (cur == null) e else cur.copy(
                policyMask = cur.policyMask or e.policyMask,
                faultMask = cur.faultMask or e.faultMask,
                faultCount = maxOf(cur.faultCount, e.faultCount)
            )
        }
        val customGlovebox = customGloveboxMap.values.toMutableList()
        val recipesBySlot = ConduitRecipeRegistry.allRecipesForWorkbench(vec)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(DatumTokens.HEX_GROUND))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        root.addView(TextView(activity).apply {
            text = "Advanced workbench"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(DatumTokens.HEX_SIGNAL))
        })
        root.addView(TextView(activity).apply {
            text = vec.compactSummary() + "\nARM64 HWCAP=${vec.arm64HwcapHex} • L1d=${vec.l1dKb}KB L2=${vec.l2Kb}KB L3=${vec.l3Kb}KB • VK=${vec.vkApiHex}"
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(DatumTokens.HEX_INK_SECONDARY))
            background = pill(activity, DatumTokens.HEX_PLATE, DatumTokens.HEX_RULE, 2)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
                bottomMargin = dp(8)
            }
        })

        val tvConflict = TextView(activity).apply {
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        root.addView(tvConflict)

        val slotsHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        root.addView(slotsHost)

        // Bi-Directional Glovebox Quarantine Editor Section
        root.addView(TextView(activity).apply {
            text = "Bi-Directional Glovebox Quarantine (Per-Executable)"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(DatumTokens.HEX_CAUTION))
            setPadding(0, dp(10), 0, dp(4))
        })
        val gloveboxHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        root.addView(gloveboxHost)

        var buildBtnRef: Button? = null

        fun refreshConflictStatus() {
            val activePreview = LinkedHashMap<CtorSlot, CtorRecipe>()
            for (slot in CtorSlot.ordered) {
                val pin = pinned[slot]
                val list = recipesBySlot[slot].orEmpty().filter { it.id !in banned }
                val pick = if (pin != null) list.firstOrNull { it.id == pin } else list.firstOrNull()
                if (pick != null) activePreview[slot] = pick
            }
            // Only enforce hard conflict check on explicitly pinned constructors; Auto slots resolve dynamically
            val explicitErrors = mutableListOf<String>()
            val pinnedList = pinned.entries.mapNotNull { (s, id) -> recipesBySlot[s]?.firstOrNull { it.id == id } }
            for (i in pinnedList.indices) {
                for (j in i + 1 until pinnedList.size) {
                    val a = pinnedList[i]; val b = pinnedList[j]
                    if (b.id in a.conflictsWith || a.id in b.conflictsWith) {
                        explicitErrors += "Conflict: ${a.title} ↔ ${b.title}"
                    }
                }
            }
            for (slot in CtorSlot.ordered) {
                if (recipesBySlot[slot].orEmpty().none { it.id !in banned }) {
                    explicitErrors += "All constructors removed for ${slot.label}"
                }
            }
            if (explicitErrors.isEmpty()) {
                tvConflict.text = "✓ Constructors aligned — Auto-Builder will test & verify pixels"
                tvConflict.setTextColor(Color.parseColor(DatumTokens.HEX_PROVEN))
                tvConflict.background = pill(activity, DatumTokens.HEX_PLATE, DatumTokens.HEX_PROVEN, 2)
                buildBtnRef?.isEnabled = true
            } else {
                tvConflict.text = "✕ " + explicitErrors.joinToString("\n✕ ")
                tvConflict.setTextColor(Color.parseColor(DatumTokens.HEX_STOP))
                tvConflict.background = pill(activity, DatumTokens.HEX_WELL, DatumTokens.HEX_STOP, 2)
                buildBtnRef?.isEnabled = false
            }
        }

        fun renderSlots() {
            slotsHost.removeAllViews()
            for (slot in CtorSlot.ordered) {
                val cands = recipesBySlot[slot].orEmpty()
                val pinId = pinned[slot]
                val activeCount = cands.count { it.id !in banned }
                val primaryId = existingPrimary?.chosenRecipeIds?.get(slot)
                val currentLabel = when {
                    pinId != null -> "PINNED: ${cands.firstOrNull { it.id == pinId }?.title ?: pinId}"
                    primaryId != null -> "AUTO ($activeCount/${cands.size}) • Current: $primaryId"
                    else -> "AUTO ($activeCount/${cands.size} constructors enabled)"
                }

                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = pill(activity, DatumTokens.HEX_PLATE, DatumTokens.HEX_RULE, 2)
                    setPadding(dp(10), dp(7), dp(8), dp(7))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(5)
                    }
                }
                val info = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                info.addView(TextView(activity).apply {
                    text = "[${slot.index}] ${slot.label}"
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(DatumTokens.HEX_INK))
                })
                info.addView(TextView(activity).apply {
                    text = currentLabel
                    textSize = 10.5f
                    setTextColor(Color.parseColor(if (pinId != null) DatumTokens.HEX_SIGNAL else DatumTokens.HEX_INK_SECONDARY))
                })
                row.addView(info)

                val btnEdit = Button(activity).apply {
                    text = "Edit"
                    isAllCaps = false
                    textSize = 11f
                    minWidth = 0
                    minimumWidth = 0
                    setTextColor(Color.parseColor(DatumTokens.HEX_SIGNAL))
                    background = pill(activity, DatumTokens.HEX_PLATE_HOVER, DatumTokens.HEX_RULE_ACTIVE, 2)
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                    setOnClickListener {
                        openSlotEditor(activity, slot, cands, pinned, banned) {
                            renderSlots()
                            refreshConflictStatus()
                        }
                    }
                }
                row.addView(btnEdit)
                slotsHost.addView(row)
            }
        }

        fun renderGlovebox() {
            gloveboxHost.removeAllViews()
            customGlovebox.forEachIndexed { idx, entry ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = pill(activity, DatumTokens.HEX_PLATE, DatumTokens.HEX_RULE_ACTIVE, 2)
                    setPadding(dp(8), dp(5), dp(8), dp(5))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(4)
                    }
                }
                row.addView(TextView(activity).apply {
                    val faultTag = if (entry.faultCount > 0) " (${entry.faultCount} live fault${if (entry.faultCount == 1) "" else "s"})" else ""
                    text = "⛨ ${entry.commName} → ${GloveboxBits.describeMask(entry.policyMask)}$faultTag"
                    textSize = 10.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(Color.parseColor(DatumTokens.HEX_CAUTION))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(Button(activity).apply {
                    text = "✕"
                    textSize = 10.5f
                    minWidth = 0; minimumWidth = 0
                    setTextColor(Color.parseColor(DatumTokens.HEX_STOP))
                    background = pill(activity, DatumTokens.HEX_WELL, DatumTokens.HEX_STOP, 2)
                    setPadding(dp(8), dp(2), dp(8), dp(2))
                    setOnClickListener {
                        customGlovebox.removeAt(idx)
                        renderGlovebox()
                    }
                })
                gloveboxHost.addView(row)
            }
            gloveboxHost.addView(Button(activity).apply {
                text = "+ Add Scoped Glovebox Rule"
                isAllCaps = false
                textSize = 11f
                setTextColor(Color.parseColor(DatumTokens.HEX_CAUTION))
                background = pill(activity, DatumTokens.HEX_PLATE, DatumTokens.HEX_RULE_ACTIVE, 2)
                setOnClickListener {
                    openAddGloveboxRuleDialog(activity) { rule ->
                        customGlovebox.removeAll { it.commName == rule.commName }
                        customGlovebox += rule
                        renderGlovebox()
                    }
                }
            })
        }

        renderSlots()
        renderGlovebox()
        refreshConflictStatus()

        val scroll = ScrollView(activity).apply { addView(root) }
        val dlg = AlertDialog.Builder(activity)
            .setView(scroll)
            .setPositiveButton("Build, Test & Save Primary", null)
            .setNegativeButton("Cancel", null)
            .create()

        dlg.setOnShowListener {
            val pos = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
            buildBtnRef = pos
            refreshConflictStatus()
            pos.setOnClickListener {
                dlg.dismiss()
                showQuickBuild(
                    activity = activity,
                    distro = distro,
                    cfg = cfg,
                    caps = caps,
                    prefs = prefs,
                    supervisor = supervisor,
                    synthGenerator = synthGenerator,
                    buildMode = "advanced",
                    pinnedByUser = HashMap(pinned),
                    bannedByUser = HashSet(banned),
                    extraGloveboxEntries = customGlovebox.toList(),
                    onFinished = onFinished
                )
            }
        }
        attachDestroyDismiss(activity, dlg)
        com.entropic.linux.ui.datum.DatumAnchors.anchorDialogBelowSpine(dlg, activity, widthMode = 2)
        dlg.show()
    }

    private fun openSlotEditor(
        activity: AppCompatActivity,
        slot: CtorSlot,
        cands: List<CtorRecipe>,
        pinned: MutableMap<CtorSlot, String>,
        banned: MutableSet<String>,
        onChanged: () -> Unit
    ) {
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(6))
        }
        box.addView(TextView(activity).apply {
            text = "Uncheck constructors to remove them from the Auto-Builder pool, or tap Pin to force a specific constructor."
            textSize = 11.5f
            setTextColor(Color.parseColor(DatumTokens.HEX_INK_SECONDARY))
            setPadding(0, 0, 0, dp(8))
        })

        var subDlg: AlertDialog? = null
        cands.forEach { r ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(3), 0, dp(3))
            }
            val cb = CheckBox(activity).apply {
                text = "${r.title}\n${r.description}"
                textSize = 11.5f
                isChecked = r.id !in banned
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnCheckedChangeListener { _, checked ->
                    if (checked) banned.remove(r.id) else {
                        banned.add(r.id)
                        if (pinned[slot] == r.id) pinned.remove(slot)
                    }
                    onChanged()
                }
            }
            row.addView(cb)
            val isPinned = pinned[slot] == r.id
            row.addView(Button(activity).apply {
                text = if (isPinned) "Unpin" else "Pin"
                isAllCaps = false
                textSize = 10.5f
                minWidth = 0; minimumWidth = 0
                setOnClickListener {
                    if (pinned[slot] == r.id) {
                        pinned.remove(slot)
                    } else {
                        banned.remove(r.id)
                        pinned[slot] = r.id
                    }
                    onChanged()
                    subDlg?.dismiss()
                }
            })
            box.addView(row)
        }
        subDlg = AlertDialog.Builder(activity)
            .setTitle("[${slot.index}] ${slot.label}")
            .setView(ScrollView(activity).apply { addView(box) })
            .setPositiveButton("Done", null)
            .setNeutralButton("Reset to Auto") { _, _ ->
                pinned.remove(slot)
                cands.forEach { banned.remove(it.id) }
                onChanged()
            }
            .create()
        attachDestroyDismiss(activity, subDlg ?: return)
        subDlg?.show()
    }

    /**
     * R9-18: the workbench dialog and its two sub-dialogs lacked the ON_DESTROY dismissal
     * every sibling in this file has — destroy-while-open leaked the window and pinned the
     * dead AppCompatActivity (the R6-23/R7-8 defect class fixed for every other dialog).
     */
    private fun attachDestroyDismiss(activity: AppCompatActivity, dialog: android.app.Dialog) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_DESTROY) {
                runCatching { dialog.dismiss() }
            }
        }
        runCatching { activity.lifecycle.addObserver(observer) }
        dialog.setOnDismissListener { runCatching { activity.lifecycle.removeObserver(observer) } }
    }

    private fun openAddGloveboxRuleDialog(
        activity: AppCompatActivity,
        onAdd: (GloveboxEntryRecord) -> Unit
    ) {
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(6))
        }
        val etComm = EditText(activity).apply {
            hint = "Executable name (e.g. kdenlive, blender, firefox)"
            setSingleLine(true)
        }
        box.addView(etComm)
        val cbSysmem = CheckBox(activity).apply { text = "SYSMEM — Isolate tile passes in sysmem"; isChecked = true }
        val cbNoUbwc = CheckBox(activity).apply { text = "NOUBWC — Disable UBWC compression" }
        val cbUbwcHint = CheckBox(activity).apply { text = "UBWC_HINT — Force enable_tp_ubwc_flag_hint=1" }
        val cbNoGlThread = CheckBox(activity).apply { text = "NO_GLTHREAD — Single-thread Mesa GL" }
        val cbSyncRead = CheckBox(activity).apply { text = "SYNC_READBACK — Bypass PBO readback" }
        listOf(cbSysmem, cbNoUbwc, cbUbwcHint, cbNoGlThread, cbSyncRead).forEach { box.addView(it) }

        val gDlg = AlertDialog.Builder(activity)
            .setTitle("Add Glovebox Quarantine Rule")
            .setView(box)
            .setPositiveButton("Add Rule") { _, _ ->
                val name = etComm.text?.toString()?.trim().orEmpty().take(15)
                if (name.isBlank()) return@setPositiveButton
                var mask = 0
                if (cbSysmem.isChecked) mask = mask or GloveboxBits.SYSMEM
                if (cbNoUbwc.isChecked) mask = mask or GloveboxBits.NOUBWC
                if (cbUbwcHint.isChecked) mask = mask or GloveboxBits.UBWC_HINT
                if (cbNoGlThread.isChecked) mask = mask or GloveboxBits.NO_GLTHREAD
                if (cbSyncRead.isChecked) mask = mask or GloveboxBits.SYNC_READBACK
                if (mask != 0) onAdd(GloveboxEntryRecord(name, mask))
            }
            .setNegativeButton("Cancel", null)
            .create()
        attachDestroyDismiss(activity, gDlg)
        gDlg.show()
    }

    private fun pill(context: Context, fillHex: String, strokeHex: String, radiusDp: Int): GradientDrawable {
        val d = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp.coerceIn(0, 2) * d
            setColor(Color.parseColor(fillHex))
            setStroke((1 * d).toInt().coerceAtLeast(1), Color.parseColor(strokeHex))
        }
    }
}
