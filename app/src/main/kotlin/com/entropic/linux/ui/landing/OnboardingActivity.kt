package com.entropic.linux.ui.landing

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

class OnboardingActivity : AppCompatActivity() {

    private lateinit var prefs: PrefsStore
    private lateinit var permissionGate: PermissionGate
    private lateinit var hardwareProbe: HardwareProbe

    private lateinit var rootContainer: LinearLayout
    private lateinit var stepHost: LinearLayout
    private lateinit var tvStepPill: TextView
    private lateinit var stepDotsRow: LinearLayout

    private var step: Int = 0 // 0=Mode, 1=DeepConfig, 2=Permissions, 3=Logs, 4=Hardware
    private var deepMode: Boolean = false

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
        WindowCompat.setDecorFitsSystemWindows(window, false)
        prefs = PrefsStore(this)
        permissionGate = PermissionGate(this, prefs)
        hardwareProbe = HardwareProbe(this)

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#090D12"))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(8))
        }
        topBar.addView(TextView(this).apply {
            text = "ENTROPIC // SETUP"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#00E5FF"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        tvStepPill = TextView(this).apply {
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#CBD5E1"))
            background = pillBg("#111720", "#233042", 8)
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
        stepHost.removeAllViews()
        val activeDot = when (step) { 0, 1 -> 0; 2 -> 1; 3 -> 2; else -> 3 }
        stepDotsRow.removeAllViews()
        for (i in 0 until 4) {
            val dot = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(
                        Color.parseColor(
                            when {
                                i < activeDot -> "#10B981"
                                i == activeDot -> "#00E5FF"
                                else -> "#233042"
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
                badge = "DEFAULT",
                badgeColor = "#10B981",
                title = "Quick",
                detail = "Trackpad • Direct HWC • /sdcard",
                accentHex = "#00E5FF"
            ) {
                deepMode = false
                step = 2
                renderStep()
            },
            choiceCard(
                badge = "CUSTOM",
                badgeColor = "#38BDF8",
                title = "Custom",
                detail = "Pointer mode • Camera lens",
                accentHex = "#233042"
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
                background = pillBg(if (selected) "#0E2A38" else "#0C121C", if (selected) "#00E5FF" else "#1E293B", 14)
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
                setTextColor(Color.parseColor(if (selected) "#00E5FF" else "#F1F5F9"))
            })
            row.addView(TextView(this).apply {
                text = mode.summary
                textSize = 11.5f
                setTextColor(Color.parseColor("#94A3B8"))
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
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor(if (item.granted) "#10B981" else if (item.required) "#F59E0B" else "#38BDF8"))
                }
                layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) }
            })
            hdr.addView(TextView(this).apply {
                text = item.title
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(if (item.granted) "#10B981" else "#F8FAFC"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (item.granted) {
                hdr.addView(TextView(this).apply {
                    text = "OK"
                    textSize = 10.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(Color.parseColor("#10B981"))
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
            badge = "EXPORT",
            badgeColor = "#00E5FF",
            title = "Save to Folder",
            detail = "Export session logs to shared storage",
            accentHex = "#00E5FF"
        ) {
            runCatching { logFolderLauncher.launch(null) }
                .onFailure {
                    prefs.updateGlobalSettings { g -> g.copy(saveLogsEnabled = true, logFolderPath = "/storage/emulated/0/Download") }
                    step = 4
                    renderStep()
                }
        })

        stepHost.addView(choiceCard(
            badge = "INTERNAL",
            badgeColor = "#94A3B8",
            title = "App Storage Only",
            detail = "Minimal rolling internal log",
            accentHex = "#334155"
        ) {
            prefs.updateGlobalSettings { it.copy(saveLogsEnabled = false, logFolderUri = "", logFolderPath = "") }
            step = 4
            renderStep()
        })

        stepHost.addView(navRow("Back", "Skip", onBack = { step = 2; renderStep() }, onNext = { step = 4; renderStep() }))
    }

    private fun renderHardwareStep() {
        val caps = hardwareProbe.probe()
        val gpuText = when {
            caps.kgslRw -> "Qualcomm Adreno (Direct KGSL + Turnip Vulkan)"
            caps.maliRw -> "ARM Mali (PanVK Vulkan)"
            else -> "Compatibility 2D"
        }
        val summary = "${caps.manufacturer} ${caps.model} • ${String.format(Locale.US, "%.1f", caps.totalRamGb)}GB RAM • $gpuText"
        prefs.updateGlobalSettings { it.copy(hardwareBaselineSummary = summary) }

        stepHost.addView(titleText("Ready"))

        val card = cardBox()
        fun addRow(k: String, v: String, accent: String = "#F1F5F9") {
            card.addView(TextView(this).apply {
                text = "$k: $v"
                textSize = 13f
                setTextColor(Color.parseColor(accent))
                setPadding(0, dp(4), 0, dp(4))
            })
        }
        addRow("Device", "${caps.manufacturer} ${caps.model} (Android ${Build.VERSION.RELEASE})")
        addRow("Graphics", gpuText, "#00E5FF")
        addRow("Memory & Storage", String.format(Locale.US, "%.1f GB RAM • %.1f GB free", caps.totalRamGb, caps.freeStorageGb))
        addRow("Perf Cores", caps.perfCoreMask.ifBlank { "Auto" })
        val g = prefs.getGlobalSettings()
        addRow("Log Saving", if (g.saveLogsEnabled) "On (${g.logFolderPath.ifBlank { "Selected Folder" }})" else "Off (Internal only)", "#10B981")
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
            docId.startsWith("primary:") -> "/storage/emulated/0/" + docId.removePrefix("primary:").trim('/')
            docId.isNotBlank() -> docId
            else -> uri.toString()
        }
    }

    private fun titleText(t: String) = TextView(this).apply {
        text = t; textSize = 22f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor("#F8FAFC"))
        setPadding(0, dp(4), 0, dp(6))
    }

    private fun subText(t: String) = TextView(this).apply {
        text = t; textSize = 13.5f; setTextColor(Color.parseColor("#94A3B8"))
        setPadding(0, 0, 0, dp(16))
    }

    private fun labelText(t: String) = TextView(this).apply {
        text = t; textSize = 13.5f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor("#00E5FF"))
        setPadding(0, 0, 0, dp(6))
    }

    private fun cardBox() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = pillBg("#111824", "#1E2D42", 18)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) }
    }

    private fun choiceCard(badge: String, badgeColor: String, title: String, detail: String, accentHex: String, onClick: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillBg("#111824", accentHex, 18)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) }
            setOnClickListener { onClick() }
            addView(TextView(context).apply {
                text = badge; textSize = 10.5f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor(badgeColor))
            })
            addView(TextView(context).apply {
                text = title; textSize = 17f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor("#F8FAFC"))
                setPadding(0, dp(4), 0, dp(4))
            })
            addView(TextView(context).apply {
                text = detail; textSize = 12.5f; setTextColor(Color.parseColor("#94A3B8"))
            })
        }
    }

    private fun actionPill(label: String, primary: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        textSize = 13.5f
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.parseColor(if (primary) "#080C12" else "#E2E8F0"))
        background = pillBg(if (primary) "#00E5FF" else "#1A2536", if (primary) "#00E5FF" else "#2C3F5A", 14)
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
        cornerRadius = dp(radiusDp).toFloat()
        setColor(Color.parseColor(fillHex))
        setStroke(dp(1), Color.parseColor(strokeHex))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
