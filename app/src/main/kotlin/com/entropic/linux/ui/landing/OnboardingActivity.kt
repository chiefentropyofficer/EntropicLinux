package com.entropic.linux.ui.landing
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

import android.Manifest
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.deploy.PermissionGate
import com.entropic.linux.deploy.PermissionGateId
import com.entropic.linux.runtime.HardwareProbe
import com.entropic.linux.runtime.InteractionStore
import com.entropic.linux.runtime.TouchControlMode
import java.util.Locale
import com.entropic.linux.ui.datum.DatumTokens

class OnboardingActivity : AppCompatActivity() {

    private lateinit var prefs: PrefsStore
    private lateinit var permissionGate: PermissionGate
    private lateinit var hardwareProbe: HardwareProbe

    private lateinit var rootContainer: LinearLayout
    private lateinit var stepHost: LinearLayout
    private lateinit var tvStepPill: TextView
    private lateinit var stepDotsRow: LinearLayout

    private companion object {
        const val STATE_STEP = "entropic.onboarding.step"
        const val STATE_DEEP_MODE = "entropic.onboarding.deep_mode"
    }

    /** Bumped on every renderStep(): async step renderers must render only the current step. */
    private var stepRenderSeq = 0

    private var step: Int = 0 // 0=Mode, 1=DeepConfig, 2=Permissions, 3=Logs, 4=Hardware
    private var deepMode: Boolean = false

    override fun onSaveInstanceState(outState: android.os.Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_STEP, step)
        outState.putBoolean(STATE_DEEP_MODE, deepMode)
    }

    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { renderStep() }

    private val logFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            val path = resolveTreePath(uri)
            prefs.updateGlobalSettings {
                it.copy(saveLogsEnabled = true, logFolderUri = uri.toString(), logFolderPath = path)
            }
            Toast.makeText(this, "Logs folder set: $path", Toast.LENGTH_SHORT).show()
            step = 4
            renderStep()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Process death mid-wizard previously restarted at step 0 every time.
        savedInstanceState?.let { ss ->
            step = ss.getInt(STATE_STEP, 0).coerceIn(0, 4)
            deepMode = ss.getBoolean(STATE_DEEP_MODE, false)
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        prefs = PrefsStore(this)
        permissionGate = PermissionGate(this, prefs)
        hardwareProbe = HardwareProbe(this)

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(DatumTokens.HEX_GROUND))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(8))
        }
        topBar.addView(TextView(this).apply {
            text = "EntropicLinux setup"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(DatumTokens.HEX_SIGNAL))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        tvStepPill = TextView(this).apply {
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(DatumTokens.HEX_INK))
            background = pillBg(DatumTokens.HEX_PLATE, DatumTokens.HEX_RULE, 2)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        stepDotsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, dp(10), 0)
        }
        topBar.addView(stepDotsRow)
        topBar.addView(tvStepPill)
        rootContainer.addView(topBar)

        stepHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), dp(18))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(stepHost)
        }
        rootContainer.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        setContentView(rootContainer)
        renderStep()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        renderStep()
    }

    private fun isLandscape(): Boolean =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun addResponsiveCards(cards: List<View>) {
        if (!isLandscape() || cards.size <= 1) {
            cards.forEach { stepHost.addView(it) }
            return
        }
        var i = 0
        while (i < cards.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            for (c in 0 until 2) {
                val idx = i + c
                if (idx < cards.size) {
                    val card = cards[idx]
                    val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        topMargin = dp(8)
                        if (c == 0) marginEnd = dp(10)
                    }
                    row.addView(card, lp)
                } else {
                    row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                }
            }
            stepHost.addView(row)
            i += 2
        }
    }

    override fun onResume() {
        super.onResume()
        if (step == 2) renderStep()
    }

    private fun renderStep() {
        stepRenderSeq++
        stepHost.removeAllViews()
        val activeDot = when (step) { 0, 1 -> 0; 2 -> 1; 3 -> 2; else -> 3 }
        stepDotsRow.removeAllViews()
        for (i in 0 until 4) {
            val dot = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(1).toFloat()
                    setColor(
                        Color.parseColor(
                            when {
                                i < activeDot -> DatumTokens.HEX_PROVEN
                                i == activeDot -> DatumTokens.HEX_SIGNAL
                                else -> DatumTokens.HEX_RULE
                            }
                        )
                    )
                }
                layoutParams = LinearLayout.LayoutParams(
                    dp(if (i == activeDot) 9 else 7),
                    dp(if (i == activeDot) 9 else 7)
                ).apply { if (i < 3) marginEnd = dp(6) }
            }
            stepDotsRow.addView(dot)
        }
        tvStepPill.text = "${activeDot + 1}/4"
        when (step) {
            0 -> renderModeChoice()
            1 -> renderDeepConfig()
            2 -> renderPermissionsStep()
            3 -> renderLogsStep()
            else -> renderHardwareStep()
        }
    }

    private fun renderModeChoice() {
        stepHost.addView(titleText("Setup"))

        addResponsiveCards(listOf(
            choiceCard(
                badge = "Default",
                badgeColor = DatumTokens.HEX_PROVEN,
                title = "Quick",
                detail = "Trackpad • Direct HWC • /sdcard",
                accentHex = DatumTokens.HEX_SIGNAL
            ) {
                deepMode = false
                step = 2
                renderStep()
            },
            choiceCard(
                badge = "Custom",
                badgeColor = DatumTokens.HEX_SIGNAL,
                title = "Custom",
                detail = "Pointer mode • Camera lens",
                accentHex = DatumTokens.HEX_RULE
            ) {
                deepMode = true
                step = 1
                renderStep()
            }
        ))
    }

    private fun renderDeepConfig() {
        val s = InteractionStore.load(this)
        stepHost.addView(titleText("Controls"))

        val modeCard = cardBox()
        modeCard.addView(labelText("Pointer Control Style"))
        for (mode in TouchControlMode.entries) {
            val selected = (s.touchMode == mode)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = pillBg(if (selected) DatumTokens.HEX_PLATE_HOVER else DatumTokens.HEX_GROUND, if (selected) DatumTokens.HEX_SIGNAL else DatumTokens.HEX_PLATE_HOVER, 2)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
                setOnClickListener {
                    InteractionStore.save(this@OnboardingActivity, s.copy(touchMode = mode))
                    renderStep()
                }
            }
            row.addView(TextView(this).apply {
                text = if (selected) "● ${mode.label}" else mode.label
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(if (selected) DatumTokens.HEX_SIGNAL else DatumTokens.HEX_INK))
            })
            row.addView(TextView(this).apply {
                text = mode.summary
                textSize = 11.5f
                setTextColor(Color.parseColor(DatumTokens.HEX_INK_SECONDARY))
            })
            modeCard.addView(row)
        }
        stepHost.addView(modeCard)

        val camCard = cardBox()
        camCard.addView(labelText("Default Linux Webcam (/dev/video0)"))
        val camRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (lens in listOf("front" to "Front", "back" to "Rear", "off" to "Off")) {
            val sel = s.cameraLens == lens.first
            camRow.addView(actionPill(lens.second, sel) {
                InteractionStore.save(this, s.copy(cameraLens = lens.first))
                renderStep()
            }, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) })
        }
        camCard.addView(camRow)
        stepHost.addView(camCard)

        stepHost.addView(navRow("Back", "Continue", onBack = { step = 0; renderStep() }, onNext = { step = 2; renderStep() }))
    }

    private fun renderPermissionsStep() {
        val report = permissionGate.evaluate()
        stepHost.addView(titleText("Permissions"))

        val permCards = mutableListOf<View>()
        for (item in report.items) {
            val c = cardBox()
            val hdr = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            hdr.addView(View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(1).toFloat()
                    setColor(Color.parseColor(if (item.granted) DatumTokens.HEX_PROVEN else if (item.required) DatumTokens.HEX_CAUTION else DatumTokens.HEX_SIGNAL))
                }
                layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) }
            })
            hdr.addView(TextView(this).apply {
                text = item.title
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(if (item.granted) DatumTokens.HEX_PROVEN else DatumTokens.HEX_INK))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (item.granted) {
                hdr.addView(TextView(this).apply {
                    text = "OK"
                    textSize = 10.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(Color.parseColor(DatumTokens.HEX_PROVEN))
                })
            }
            c.addView(hdr)
            if (!item.granted) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(10), 0, 0)
                }
                row.addView(actionPill(item.actionLabel, true) {
                    if (item.id == PermissionGateId.NOTIFICATIONS && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        runCatching { startActivity(permissionGate.buildSettingsIntent(item.id)) }
                    }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)).apply { marginEnd = dp(8) })
                if (item.supportsManualAck) {
                    row.addView(actionPill("Done", false) {
                        prefs.updateGlobalSettings { g ->
                            if (item.id == PermissionGateId.MAGICOS_APP_LAUNCH) g.copy(magicOsBatteryAck = true)
                            else g.copy(childProcessGuardAck = true)
                        }
                        renderStep()
                    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)))
                }
                c.addView(row)
            }
            permCards += c
        }
        addResponsiveCards(permCards)

        stepHost.addView(navRow(
            "Back",
            if (report.allRequiredGranted) "Continue" else "Skip",
            onBack = { step = if (deepMode) 1 else 0; renderStep() },
            onNext = { step = 3; renderStep() }
        ))
    }

    private fun renderLogsStep() {
        stepHost.addView(titleText("Logs"))

        stepHost.addView(choiceCard(
            badge = "Export",
            badgeColor = DatumTokens.HEX_SIGNAL,
            title = "Save to Folder",
            detail = "Export session logs to shared storage",
            accentHex = DatumTokens.HEX_SIGNAL
        ) {
            runCatching { logFolderLauncher.launch(null) }
                .onFailure {
                    prefs.updateGlobalSettings { g -> g.copy(saveLogsEnabled = true, logFolderPath = "/storage/emulated/0/Download") }
                    step = 4
                    renderStep()
                }
        })

        stepHost.addView(choiceCard(
            badge = "Internal",
            badgeColor = DatumTokens.HEX_INK_SECONDARY,
            title = "App Storage Only",
            detail = "Minimal rolling internal log",
            accentHex = DatumTokens.HEX_RULE_ACTIVE
        ) {
            prefs.updateGlobalSettings { it.copy(saveLogsEnabled = false, logFolderUri = "", logFolderPath = "") }
            step = 4
            renderStep()
        })

        stepHost.addView(navRow("Back", "Skip", onBack = { step = 2; renderStep() }, onNext = { step = 4; renderStep() }))
    }

    private fun renderHardwareStep() {
        val myRender = ++stepRenderSeq
        // Probe + prefs write on IO (sysfs reads + fsync/cross-process-lock write), then
        // render on Main — the final onboarding step previously blocked the UI thread.
        lifecycleScope.launch(Dispatchers.IO) {
            val caps = hardwareProbe.probe()
            val gpuText = when {
                caps.kgslRw -> "Qualcomm Adreno (Direct KGSL + Turnip Vulkan)"
                caps.maliRw -> "ARM Mali (PanVK Vulkan)"
                else -> "Compatibility 2D"
            }
            val summary = "${caps.manufacturer} ${caps.model} • ${String.format(Locale.US, "%.1f", caps.totalRamGb)}GB RAM • $gpuText"
            prefs.updateGlobalSettings { it.copy(hardwareBaselineSummary = summary) }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                // The probe is async: the user may have navigated to another step (or
                // re-entered step 4) while it ran — a stale completion previously
                // appended the Ready panel onto the WRONG step's content.
                if (stepRenderSeq == myRender && step == 4 && !isFinishing) {
                    renderHardwareStepUi(caps, gpuText)
                }
            }
        }
    }

    private fun renderHardwareStepUi(caps: com.entropic.linux.runtime.DeviceCaps, gpuText: String) {
        stepHost.addView(titleText("Ready"))

        val card = cardBox()
        fun addRow(k: String, v: String, accent: String = DatumTokens.HEX_INK) {
            card.addView(TextView(this).apply {
                text = "$k: $v"
                textSize = 13f
                setTextColor(Color.parseColor(accent))
                setPadding(0, dp(4), 0, dp(4))
            })
        }
        addRow("Device", "${caps.manufacturer} ${caps.model} (Android ${Build.VERSION.RELEASE})")
        addRow("Graphics", gpuText, DatumTokens.HEX_SIGNAL)
        addRow("Memory & Storage", String.format(Locale.US, "%.1f GB RAM • %.1f GB free", caps.totalRamGb, caps.freeStorageGb))
        addRow("Perf Cores", caps.perfCoreMask.ifBlank { "Auto" })
        val g = prefs.getGlobalSettings()
        addRow("Log Saving", if (g.saveLogsEnabled) "On (${g.logFolderPath.ifBlank { "Selected Folder" }})" else "Off (Internal only)", DatumTokens.HEX_PROVEN)
        // (The async split of this renderer previously dropped this attach: the hardware
        // summary card was built but never shown on the final onboarding screen.)
        stepHost.addView(card)

        val finishBtn = actionPill("Enter Launchpad", true) {
            prefs.updateGlobalSettings { it.copy(onboardingComplete = true) }
            startActivity(Intent(this, LandingActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
            finish()
        }
        stepHost.addView(finishBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(12) })
    }

    private fun resolveTreePath(uri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull().orEmpty()
        return when {
            docId.startsWith("primary:") -> {
                val sub = docId.removePrefix("primary:").trim('/')
                if (sub.isEmpty()) "/storage/emulated/0" else "/storage/emulated/0/$sub"
            }
            // F14: secondary volumes (SD / USB OTG) use "<volume-uuid>:<sub>" doc-ids — map
            // them to the real /storage/<volume-uuid> mount instead of returning the raw
            // doc-id (which is not a filesystem path at all).
            docId.contains(":") -> {
                val vol = docId.substringBefore(':')
                val sub = docId.substringAfter(':').trim('/')
                if (sub.isEmpty()) "/storage/$vol" else "/storage/$vol/$sub"
            }
            // Unresolvable doc-id shape: show the URI itself rather than a bogus path.
            else -> uri.toString()
        }
    }

    private fun titleText(t: String) = TextView(this).apply {
        text = t; textSize = 22f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor(DatumTokens.HEX_INK))
        setPadding(0, dp(4), 0, dp(6))
    }

    private fun subText(t: String) = TextView(this).apply {
        text = t; textSize = 13.5f; setTextColor(Color.parseColor(DatumTokens.HEX_INK_SECONDARY))
        setPadding(0, 0, 0, dp(16))
    }

    private fun labelText(t: String) = TextView(this).apply {
        text = t; textSize = 13.5f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor(DatumTokens.HEX_SIGNAL))
        setPadding(0, 0, 0, dp(6))
    }

    private fun cardBox() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = pillBg(DatumTokens.HEX_PLATE, DatumTokens.HEX_PLATE_HOVER, 2)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) }
    }

    private fun choiceCard(badge: String, badgeColor: String, title: String, detail: String, accentHex: String, onClick: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillBg(DatumTokens.HEX_PLATE, accentHex, 2)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) }
            setOnClickListener { onClick() }
            addView(TextView(context).apply {
                text = badge; textSize = 10.5f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor(badgeColor))
            })
            addView(TextView(context).apply {
                text = title; textSize = 17f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor(DatumTokens.HEX_INK))
                setPadding(0, dp(4), 0, dp(4))
            })
            addView(TextView(context).apply {
                text = detail; textSize = 12.5f; setTextColor(Color.parseColor(DatumTokens.HEX_INK_SECONDARY))
            })
        }
    }

    private fun actionPill(label: String, primary: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        textSize = 13.5f
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.parseColor(if (primary) DatumTokens.HEX_WELL else DatumTokens.HEX_INK))
        background = pillBg(if (primary) DatumTokens.HEX_SIGNAL else DatumTokens.HEX_PLATE_HOVER, if (primary) DatumTokens.HEX_SIGNAL else DatumTokens.HEX_RULE_ACTIVE, 2)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        setOnClickListener { onClick() }
    }

    private fun navRow(backLabel: String, nextLabel: String, onBack: () -> Unit, onNext: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
            addView(actionPill(backLabel, false, onBack), LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(10) })
            addView(actionPill(nextLabel, true, onNext), LinearLayout.LayoutParams(0, dp(46), 1.4f))
        }
    }

    private fun pillBg(fillHex: String, strokeHex: String, radiusDp: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp.coerceIn(0, 2)).toFloat()
        setColor(Color.parseColor(fillHex))
        setStroke(dp(1), Color.parseColor(strokeHex))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
