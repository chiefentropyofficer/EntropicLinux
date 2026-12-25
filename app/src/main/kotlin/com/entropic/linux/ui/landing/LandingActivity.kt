package com.entropic.linux.ui.landing

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.entropic.linux.EntropicContracts
import com.entropic.linux.conduit.ConduitAdapterStore
import com.entropic.linux.conduit.ConduitCubeCompiler
import com.entropic.linux.data.DistroCatalog
import com.entropic.linux.data.DistroDefinition
import com.entropic.linux.data.GuiTier
import com.entropic.linux.data.LaunchMode
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.deploy.AliasManager
import com.entropic.linux.runtime.AppUiSnapshot
import com.entropic.linux.runtime.ContainerSupervisor
import com.entropic.linux.runtime.DistroStateHub
import com.entropic.linux.runtime.EntropicSessionService
import com.entropic.linux.runtime.EntropicUiCompanion
import com.entropic.linux.runtime.HardwareProbe
import com.entropic.linux.runtime.InteractionStore
import com.entropic.linux.runtime.PhantomProcessGate
import com.entropic.linux.runtime.SynthProcGenerator
import com.entropic.linux.runtime.setAdaptiveMenuTrigger
import com.entropic.linux.ui.SystemsQuickSwitcher
import com.entropic.linux.ui.console.ConsoleActivity
import com.entropic.linux.ui.console.DistroIconCustomizer
import com.entropic.linux.ui.desktop.DesktopActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

class LandingActivity : AppCompatActivity() {

    private lateinit var prefs: PrefsStore
    private lateinit var catalog: DistroCatalog
    private lateinit var aliasManager: AliasManager
    private lateinit var hardwareProbe: HardwareProbe

    private lateinit var rootLayout: LinearLayout
    private lateinit var bodyHost: LinearLayout
    private lateinit var tvTelemetry: TextView
    private lateinit var headerQuickHost: LinearLayout
    private lateinit var sessionBarHost: LinearLayout
    private lateinit var utilityBarHost: LinearLayout
    private var latestSnapshot: AppUiSnapshot = AppUiSnapshot()

    private var receiverRegistered = false
    private val sessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            lifecycleScope.launch(Dispatchers.IO) {
                DistroStateHub.refreshNow(this@LandingActivity)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        prefs = PrefsStore(this)
        catalog = DistroCatalog(this)
        aliasManager = AliasManager(this, catalog, prefs)
        hardwareProbe = HardwareProbe(this)

        if (!prefs.getGlobalSettings().onboardingComplete) {
            startActivity(Intent(this, OnboardingActivity::class.java))
            finish()
            return
        }

        buildShell()
        handleIncomingShareIntent(intent)
        DistroStateHub.observeLive(this, this, pollIntervalMs = 1500L) { snap ->
            latestSnapshot = snap
            renderLaunchpad()
        }
        lifecycleScope.launch(Dispatchers.IO) {
            DistroStateHub.refreshNow(this@LandingActivity)
        }
        renderLaunchpad()
        maybePromptFirstLaunchAdapterSetup()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
        lifecycleScope.launch(Dispatchers.IO) {
            DistroStateHub.refreshNow(this@LandingActivity)
        }
        renderLaunchpad()
        maybePromptFirstLaunchAdapterSetup()
    }

    private fun allocateUniqueInboxFile(inboxDir: File, rawName: String?): File {
        val cleaned = rawName.orEmpty()
        .replace(Regex("[^A-Za-z0-9._-]"), "_")
        .trimStart('.')
        .take(96)
        val safeBase = if (cleaned.isBlank() || cleaned == "." || cleaned == "..") {
            "shared_${System.currentTimeMillis()}"
        } else {
            cleaned
        }
        var candidate = File(inboxDir, safeBase)
        if (!candidate.exists()) return candidate
        val dot = safeBase.lastIndexOf('.')
        val stem = if (dot > 0) safeBase.substring(0, dot) else safeBase
        val ext = if (dot > 0) safeBase.substring(dot) else ""
        var idx = 1
        while (candidate.exists() && idx < 1000) {
            candidate = File(inboxDir, "${stem}_${idx}${ext}")
            idx++
        }
        return candidate
    }

    private fun handleIncomingShareIntent(srcIntent: Intent?) {
        val action = srcIntent?.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return

        val uris = mutableListOf<Uri>()
        if (action == Intent.ACTION_SEND) {
            val single: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                srcIntent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                srcIntent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (single != null) uris += single
        } else {
            val list: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                srcIntent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                srcIntent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            if (list != null) uris.addAll(list)
        }
        val plainText = srcIntent.getStringExtra(Intent.EXTRA_TEXT)
        if (uris.isEmpty() && plainText.isNullOrBlank()) return

        val targetDistro = catalog.allDistros().firstOrNull { def ->
            val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
            def.id == prefs.getGlobalSettings().activeDistroId && cfg.isDeployed && EntropicContracts.isDistroFilesystemReady(this, def.id)
        } ?: catalog.allDistros().firstOrNull { def ->
            val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
            cfg.isDeployed && EntropicContracts.isDistroFilesystemReady(this, def.id)
        }
        if (targetDistro == null) {
            Toast.makeText(this, "Install a Linux system first to receive shared files.", Toast.LENGTH_LONG).show()
            return
        }
        srcIntent.action = Intent.ACTION_MAIN

        lifecycleScope.launch {
            val savedNames = withContext(Dispatchers.IO) {
                val inboxDir = File(EntropicContracts.distroBaseDir(this@LandingActivity, targetDistro.id), "home/entropic/Inbox")
                inboxDir.mkdirs()
                val outList = mutableListOf<String>()
                if (uris.isNotEmpty()) {
                    for (uri in uris) {
                        val rawName = runCatching {
                            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                                if (c.moveToFirst()) c.getString(0) else null
                            }
                        }.getOrNull()
                        val dest = allocateUniqueInboxFile(inboxDir, rawName)
                        val ok = runCatching {
                            contentResolver.openInputStream(uri)?.use { inp ->
                                dest.outputStream().use { out -> inp.copyTo(out) }
                            } != null
                        }.getOrDefault(false)
                        if (ok) outList += dest.name else dest.delete()
                    }
                } else {
                    val dest = allocateUniqueInboxFile(inboxDir, "shared_note_${System.currentTimeMillis()}.txt")
                    if (runCatching { dest.writeText(plainText.orEmpty(), Charsets.UTF_8); true }.getOrDefault(false)) {
                        outList += dest.name
                    }
                }
                outList
            }
            val msg = when {
                savedNames.size == 1 -> "Saved to ${targetDistro.displayName}: ~/Inbox/${savedNames.first()}"
                savedNames.size > 1 -> "Saved ${savedNames.size} files to ${targetDistro.displayName}: ~/Inbox/"
                else -> "Could not copy shared file(s) into ${targetDistro.displayName}."
            }
            Toast.makeText(this@LandingActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun isPhantomCapUnlocked(): Boolean =
    PhantomProcessGate.isUnlocked(this, prefs)

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        lifecycleScope.launch(Dispatchers.IO) {
            DistroStateHub.refreshNow(this@LandingActivity)
        }
        renderLaunchpad()
        maybePromptFirstLaunchAdapterSetup()
    }

    override fun onResume() {
        super.onResume()
        if (!receiverRegistered) {
            runCatching {
                ContextCompat.registerReceiver(
                    this, sessionReceiver,
                    IntentFilter(EntropicContracts.ACTION_SESSION_STATE_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                receiverRegistered = true
            }
        }
        lifecycleScope.launch(Dispatchers.IO) {
            DistroStateHub.refreshNow(this@LandingActivity)
        }
        renderLaunchpad()
        maybePromptFirstLaunchAdapterSetup()
    }

    override fun onPause() {
        SystemsQuickSwitcher.dismiss()
        if (receiverRegistered) {
            runCatching { unregisterReceiver(sessionReceiver) }
            receiverRegistered = false
        }
        super.onPause()
    }

    private fun buildShell() {
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#070B11"))
        }

        // Slim Desktop OS Top Status Bar (feels like a workstation hypervisor, never a mobile header)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0C121B"))
            setPadding(dp(20), dp(10), dp(20), dp(10))
        }
        header.addView(TextView(this).apply {
                text = "ENTROPIC WORKSTATION"
                textSize = 13f
                typeface = Typeface.MONOSPACE
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                letterSpacing = 0.08f
                setTextColor(Color.parseColor("#F8FAFC"))
        })
        headerQuickHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(12) }
        }
        header.addView(headerQuickHost)
        header.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        tvTelemetry = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#00E5FF"))
            setOnClickListener {
                if (isPhantomCapUnlocked()) {
                    Toast.makeText(this@LandingActivity, "Child process restrictions disabled (96-process cap active)", Toast.LENGTH_SHORT).show()
                } else {
                    AlertDialog.Builder(this@LandingActivity)
                    .setTitle("Unlock 3+ Concurrent Linux Distros")
                    .setMessage(
                        "Android limits background child processes to 32 by default (Entropic safe cap: 24).\n\n" +
                        "Enable 'Disable child process restrictions' in Developer Options to automatically unlock 96 concurrent child processes."
                    )
                    .setPositiveButton("Open Developer Options") { _, _ ->
                        runCatching {
                            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                        }.onFailure {
                            Toast.makeText(this@LandingActivity, "Enable Developer Options in Android Settings -> About Phone first.", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton("Close", null)
                    .show()
                }
            }
        }
        header.addView(tvTelemetry)
        rootLayout.addView(header)
        rootLayout.addView(View(this).apply {
                setBackgroundColor(Color.parseColor("#1B2838"))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        })

        sessionBarHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        bodyHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val stageWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(sessionBarHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(bodyHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(stageWrapper)
        }
        rootLayout.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Floating Desktop Taskbar Dock centered at bottom (breathing room on casting/external monitors)
        rootLayout.addView(View(this).apply {
                setBackgroundColor(Color.parseColor("#182434"))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        })
        utilityBarHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0A0F17"))
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(buildFlatUtilityBar())
        }
        rootLayout.addView(utilityBarHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(rootLayout)
    }

    private fun applyDesktopStagePadding() {
        val screenDp = resources.configuration.screenWidthDp
        val desktopWide = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE || screenDp >= 600
        val maxMeasureDp = 1080
        val extraSideDp = ((screenDp - maxMeasureDp) / 2).coerceAtLeast(0)
        val padH = dp((if (desktopWide) 32 else 18) + extraSideDp)
        sessionBarHost.setPadding(padH, dp(if (desktopWide) 18 else 12), padH, dp(4))
        bodyHost.setPadding(padH, dp(if (desktopWide) 12 else 8), padH, dp(28))
        utilityBarHost.removeAllViews()
        utilityBarHost.addView(buildFlatUtilityBar())
    }

    private data class LiveHydrantInfo(
        val distroId: String,
        val distroName: String,
        val phase: String,
        val attached: Boolean,
        val display: String,
        val renderer: String,
        val pidCount: Int = 0,
        val rssMb: Long = 0L
    )

    private fun readLiveHydrants(): List<LiveHydrantInfo> {
        if (!EntropicContracts.isSessionLive(this)) return emptyList()
        val f = File(EntropicContracts.entropicRuntimeDir(this), EntropicContracts.FILE_NODES_STATE)
        if (!f.isFile) {
            val active = readActiveSessionJson() ?: return emptyList()
            val id = active.optString("distro_id").orEmpty()
            val ph = active.optString("session_phase").orEmpty()
            if (id.isBlank() || ph == EntropicSessionService.PHASE_STOPPED) return emptyList()
            return listOf(
                LiveHydrantInfo(
                    distroId = id,
                    distroName = active.optString("distro_name").ifBlank { id },
                    phase = ph,
                    attached = true,
                    display = active.optString("display").ifBlank { EntropicContracts.nodeDisplayString(id) },
                    renderer = active.optString("renderer").orEmpty()
                )
            )
        }
        return runCatching {
            val root = JSONObject(f.readText())
            val arr = root.optJSONArray("nodes") ?: return@runCatching emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("distro_id").orEmpty()
                    val ph = o.optString("phase").orEmpty()
                    if (id.isBlank() || ph == EntropicSessionService.PHASE_STOPPED) continue
                    add(
                        LiveHydrantInfo(
                            distroId = id,
                            distroName = o.optString("distro_name").ifBlank { id },
                            phase = ph,
                            attached = o.optBoolean("attached", false),
                            display = o.optString("display").ifBlank { EntropicContracts.nodeDisplayString(id) },
                            renderer = o.optString("renderer").orEmpty(),
                            pidCount = o.optInt("pid_count", 0),
                            rssMb = o.optLong("rss_mb", 0L)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun renderLaunchpad() {
        val caps = hardwareProbe.probe()
        val gpuTag = when { caps.kgslRw -> "Adreno GPU"; caps.maliRw -> "Mali GPU"; else -> "2D Mode" }
        val snap = latestSnapshot
        val sessionLive = if (snap.revision > 0L) snap.sessionLive else EntropicContracts.isSessionLive(this)
        val liveHydrants = if (snap.revision > 0L) {
            snap.liveHydrants.map { h ->
                LiveHydrantInfo(
                    distroId = h.distroId,
                    distroName = h.distroName,
                    phase = h.phase,
                    attached = h.attached,
                    display = h.display,
                    renderer = h.renderer,
                    pidCount = h.pidCount,
                    rssMb = h.rssMb
                )
            }
        } else {
            readLiveHydrants()
        }
        val activeCount = liveHydrants.count { it.attached && it.phase != EntropicSessionService.PHASE_PAUSED }
        val suspendedCount = liveHydrants.count { it.phase == EntropicSessionService.PHASE_PAUSED }
        val phase = if (snap.revision > 0L) snap.sessionPhase else {
            if (sessionLive) EntropicContracts.readSessionPhase(this) else EntropicSessionService.PHASE_STOPPED
        }
        val stateWord = when {
            liveHydrants.isEmpty() || phase == EntropicSessionService.PHASE_STOPPED -> "Ready"
            activeCount > 0 && suspendedCount > 0 -> "Running (+$suspendedCount Suspended)"
            activeCount > 0 -> "Running"
            suspendedCount > 0 -> "$suspendedCount Suspended"
            phase == EntropicSessionService.PHASE_STOPPING -> "Stopping"
            else -> "Running"
        }
        val capTag = if (isPhantomCapUnlocked()) "Cap:96" else "Cap:24"
        val natProf = hardwareProbe.queryNativeDisplayProfile()
        tvTelemetry.text = "$stateWord • $gpuTag • ${natProf.safeWidth}×${natProf.safeHeight} • $capTag • ${readTempC()}"

        renderHeaderQuickControls(snap, liveHydrants)
        applyDesktopStagePadding()
        renderLiveSessionBar(liveHydrants)

        bodyHost.removeAllViews()
        val unbuiltDistros = findInstalledDistrosNeedingAdapter()
        if (unbuiltDistros.isNotEmpty()) {
            bodyHost.addView(
                buildAdapterSetupBanner(unbuiltDistros),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(12)
                }
            )
        }
        val distrosSection = buildInstalledDistrosSection(liveHydrants)
        bodyHost.addView(
            distrosSection,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        )
    }

    private fun renderLiveSessionBar(liveHydrants: List<LiveHydrantInfo>) {
        sessionBarHost.removeAllViews()
        if (liveHydrants.isEmpty()) return

        val primary = liveHydrants.firstOrNull { it.attached && it.phase != EntropicSessionService.PHASE_PAUSED }
        ?: liveHydrants.first()
        val isPaused = primary.phase == EntropicSessionService.PHASE_PAUSED
        val def = catalog.findById(primary.distroId)
        val cfg = def?.let { prefs.getDistroConfig(it.id, it.defaultDe) }

        // Desktop Casting / Active Session Viewport Card
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardDrawable("#101824", if (isPaused) "#F59E0B" else "#00E5FF", 10)
            setPadding(dp(16), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val resTag = if (cfg != null) "${cfg.displayWidth}×${cfg.displayHeight}" else ""
        val badge = if (isPaused) "SUSPENDED DESKTOP" else "LIVE DESKTOP VIEWPORT"
        infoCol.addView(TextView(this).apply {
                text = "$badge  •  ${primary.distroName} (${primary.display})"
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(if (isPaused) "#F59E0B" else "#00E5FF"))
        })
        val totalPids = liveHydrants.sumOf { it.pidCount }
        val totalMb = liveHydrants.sumOf { it.rssMb }
        val statsPart = if (totalPids > 0) " • ${totalPids} procs / ${totalMb} MB" else ""
        val rendPart = primary.renderer.takeIf { it.isNotBlank() }?.let { " • ${it.take(36)}" }.orEmpty()
        infoCol.addView(TextView(this).apply {
                text = "$resTag$rendPart$statsPart" + if (liveHydrants.size > 1) " • ${liveHydrants.size} nodes active" else ""
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, dp(3), 0, 0)
        })
        card.addView(infoCol)

        if (def != null) {
            card.addView(miniBtn(if (isPaused) "Resume" else "Open Display", "#00E5FF", "#071018") {
                    launchDistroDirect(def)
            })
        }
        if (!isPaused) {
            card.addView(miniBtn("Suspend", "#182436", "#F59E0B") {
                    startService(Intent(this, EntropicSessionService::class.java).apply {
                            action = EntropicContracts.ACTION_SUSPEND_NODE
                            putExtra(EntropicContracts.EXTRA_DISTRO_ID, primary.distroId)
                            putExtra(EntropicSessionService.EXTRA_EXPLICIT_SUSPEND, true)
                    })
                    lifecycleScope.launch(Dispatchers.IO) {
                        kotlinx.coroutines.delay(450L)
                        DistroStateHub.refreshNow(this@LandingActivity)
                    }
            })
        }
        card.addView(miniBtn(if (liveHydrants.size > 1) "Stop All" else "Stop", "#2A1218", "#EF4444") {
                startService(Intent(this, EntropicSessionService::class.java).apply {
                        if (liveHydrants.size > 1) {
                            action = EntropicContracts.ACTION_SHUTDOWN_ALL
                        } else {
                            action = EntropicContracts.ACTION_GRACEFUL_SHUTDOWN
                            putExtra(EntropicContracts.EXTRA_DISTRO_ID, primary.distroId)
                        }
                })
                Toast.makeText(this, "Stopping desktop session safely...", Toast.LENGTH_SHORT).show()
                lifecycleScope.launch(Dispatchers.IO) {
                    kotlinx.coroutines.delay(450L)
                    DistroStateHub.refreshNow(this@LandingActivity)
                    kotlinx.coroutines.delay(1000L)
                    DistroStateHub.refreshNow(this@LandingActivity)
                }
        })
        sessionBarHost.addView(card)
    }

    private fun buildInstalledDistrosSection(liveHydrants: List<LiveHydrantInfo>): LinearLayout {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        headerRow.addView(TextView(this).apply {
                text = "SYSTEMS"
                textSize = 11f
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(Color.parseColor("#55657A"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        // Minimal visual indicator dots only — zero coaching text or hold tooltips
        val legend = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        listOf("#00E5FF", "#F59E0B", "#10B981").forEachIndexed { idx, hex ->
            legend.addView(View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor(hex))
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                        if (idx < 2) marginEnd = dp(5)
                    }
            })
        }
        headerRow.addView(legend)
        section.addView(headerRow)

        val installed = catalog.allDistros().filter { def ->
            val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
            (cfg.isDeployed && EntropicContracts.isDistroFilesystemReady(this, def.id)) ||
            DistroStateHub.isUninstalling(def.id)
        }

        if (installed.isEmpty()) {
            val emptyCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = cardDrawable("#111720", "#233042", 8)
                setPadding(dp(20), dp(22), dp(20), dp(22))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setOnClickListener { openConsole("DISTROS") }
            }
            emptyCard.addView(TextView(this).apply {
                    text = "No Linux System Installed"
                    textSize = 14.5f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor("#F1F5F9")); gravity = Gravity.CENTER
            })
            emptyCard.addView(TextView(this).apply {
                    text = "Tap to open Systems and deploy Devuan, Debian, Ubuntu, or Kali."
                    textSize = 12f; setTextColor(Color.parseColor("#8B9BB0")); gravity = Gravity.CENTER; setPadding(0, dp(4), 0, 0)
            })
            section.addView(emptyCard)
            return section
        }

        val hydrantMap = liveHydrants.associateBy { it.distroId }
        val screenDp = resources.configuration.screenWidthDp
        val cols = when {
            screenDp >= 1060 -> 4
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE || screenDp >= 640 -> 3
            else -> 2
        }
        var i = 0
        while (i < installed.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }
            for (c in 0 until cols) {
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (c < cols - 1) marginEnd = dp(8)
                }
                if (i + c < installed.size) {
                    val def = installed[i + c]
                    row.addView(buildDistroTile(def, hydrantMap[def.id]), lp)
                } else {
                    row.addView(View(this), lp)
                }
            }
            section.addView(row)
            i += cols
        }
        return section
    }

    private fun openDistroContextMenu(def: DistroDefinition, hydrant: LiveHydrantInfo?) {
        val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
        val label = cfg.customLabel.ifBlank { def.displayName }
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (hydrant != null) {
            items += (if (hydrant.phase == EntropicSessionService.PHASE_PAUSED) "Continue Session" else "Open Display") to {
                launchDistroDirect(def)
            }
            if (hydrant.phase != EntropicSessionService.PHASE_PAUSED) {
                items += "Suspend (0% CPU)" to {
                    startService(Intent(this, EntropicSessionService::class.java).apply {
                            action = EntropicContracts.ACTION_SUSPEND_NODE
                            putExtra(EntropicContracts.EXTRA_DISTRO_ID, def.id)
                            putExtra(EntropicSessionService.EXTRA_EXPLICIT_SUSPEND, true)
                    })
                }
            }
            items += "Stop Safely" to {
                startService(Intent(this, EntropicSessionService::class.java).apply {
                        action = EntropicContracts.ACTION_GRACEFUL_SHUTDOWN
                        putExtra(EntropicContracts.EXTRA_DISTRO_ID, def.id)
                })
                Toast.makeText(this, "Stopping $label safely...", Toast.LENGTH_SHORT).show()
            }
        } else {
            items += "Launch Desktop" to { launchDistroDirect(def) }
        }
        items += "Safe 2D Mode" to {
            prefs.updateGlobalSettings { it.copy(activeDistroId = def.id) }
            val svc = Intent(this, EntropicSessionService::class.java).apply {
                action = EntropicContracts.ACTION_START_SESSION
                putExtra(EntropicContracts.EXTRA_DISTRO_ID, def.id)
                putExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, true)
                putExtra(EntropicContracts.EXTRA_FORCE_PROOT, true)
                putExtra(EntropicSessionService.EXTRA_LAUNCH_MODE, LaunchMode.DESKTOP.wireValue)
            }
            ContextCompat.startForegroundService(this, svc)
            startActivity(Intent(this, DesktopActivity::class.java).apply {
                    putExtra(EntropicContracts.EXTRA_DISTRO_ID, def.id)
                    putExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, true)
                    putExtra(EntropicSessionService.EXTRA_LAUNCH_MODE, LaunchMode.DESKTOP.wireValue)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
        }
        if (def.supportsFatGui) {
            if (cfg.guiTier == GuiTier.FAT) {
                items += "Rebuild / Apply Full Fat GUI" to {
                    openApplyGuiTierInConsole(def.id, "fat")
                }
                items += "Switch to Thin GUI (Fast Floor)" to {
                    openApplyGuiTierInConsole(def.id, "thin")
                }
            } else {
                items += "Switch to Fat GUI (Full Native Desktop)" to {
                    openApplyGuiTierInConsole(def.id, "fat")
                }
            }
        }
        items += "Build Hardware Adapter (Quick)" to {
            openAdapterBuilderInConsole(def.id, "quick")
        }
        items += "Advanced Adapter Workbench" to {
            openAdapterBuilderInConsole(def.id, "advanced")
        }
        items += "Open in Terminal" to {
            prefs.updateGlobalSettings { it.copy(activeDistroId = def.id) }
            openConsole("SHELL")
        }
        items += "Icon & Name" to {
            DistroIconCustomizer.show(this, lifecycleScope, def, prefs, aliasManager) { renderLaunchpad() }
        }
        items += "Work Apps / Backup / Manage" to {
            prefs.updateGlobalSettings { it.copy(activeDistroId = def.id) }
            openConsole("DISTROS")
        }
        AlertDialog.Builder(this)
        .setTitle(label)
        .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
        .setNegativeButton("Close", null)
        .show()
    }

    private fun buildDistroTile(def: DistroDefinition, hydrant: LiveHydrantInfo?): LinearLayout {
        val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
        val label = cfg.customLabel.ifBlank { def.displayName }
        val isUninstalling = DistroStateHub.isUninstalling(def.id)
        val isPaused = hydrant?.phase == EntropicSessionService.PHASE_PAUSED
        val isRunning = hydrant != null && !isPaused
        val railColor = when {
            isUninstalling -> "#F59E0B"
            isRunning -> "#00E5FF"
            isPaused -> "#F59E0B"
            else -> "#233042"
        }

        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = cardDrawable("#111720", railColor, 8)
            if (isUninstalling) alpha = 0.65f
            setOnClickListener { if (!isUninstalling) handleDistroTileTap(def) }
            setAdaptiveMenuTrigger { if (!isUninstalling) openDistroContextMenu(def, hydrant) }
        }

        // 3dp solid matte status edge rail
        outer.addView(View(this).apply {
                setBackgroundColor(Color.parseColor(railColor))
                layoutParams = LinearLayout.LayoutParams(dp(3), ViewGroup.LayoutParams.MATCH_PARENT)
        })

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(ImageView(this).apply {
                val customIcon = AliasManager.customIconFile(context, def.id)
                val bmp = if (customIcon.isFile) runCatching { BitmapFactory.decodeFile(customIcon.absolutePath) }.getOrNull() else null
                if (bmp != null) setImageBitmap(bmp) else setImageResource(def.iconResId)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(8) }
        })
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#F1F5F9"))
                maxLines = 1
        })
        val savedAdapter = ConduitAdapterStore.loadPrimary(this, def.id)
        val guiLabel = cfg.guiTier.wireValue.uppercase()
        val metaText = when {
            isUninstalling -> "UNINSTALLING…"
            hydrant != null && hydrant.pidCount > 0 ->
            "${if (isRunning) "LIVE" else "SUSP"} ${hydrant.display} • ${hydrant.pidCount}p/${hydrant.rssMb}M"
            isRunning -> "LIVE ${hydrant?.display.orEmpty()} • $guiLabel"
            isPaused -> "SUSPENDED ${hydrant?.display.orEmpty()}"
            savedAdapter != null -> {
                val gbTag = if (savedAdapter.gloveboxEntries.isNotEmpty() || savedAdapter.gloveboxGlobalMask != 0) " ⛨" else ""
                "CUBE ${savedAdapter.scorecard.percentage}%$gbTag • $guiLabel • ${cfg.displayWidth}×${cfg.displayHeight}"
            }
            else -> "$guiLabel • ${cfg.deFlavor.wireValue.uppercase()} • ${cfg.displayWidth}×${cfg.displayHeight}"
        }
        titleCol.addView(TextView(this).apply {
                text = metaText
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor(when {
                            isUninstalling || isPaused -> "#F59E0B"
                            isRunning -> "#00E5FF"
                            else -> "#8B9BB0"
                }))
                maxLines = 1
        })
        topRow.addView(titleCol)
        topRow.addView(TextView(this).apply {
                text = "⋮"
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#8B9BB0"))
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(2), dp(2), dp(2))
                setOnClickListener { openDistroContextMenu(def, hydrant) }
        })
        content.addView(topRow)

        if (hydrant != null && !isUninstalling) {
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(8), 0, 0)
            }
            if (isRunning) {
                actions.addView(miniBtn("Suspend", "#18212E", "#F59E0B") {
                        startService(Intent(this, EntropicSessionService::class.java).apply {
                                action = EntropicContracts.ACTION_SUSPEND_NODE
                                putExtra(EntropicContracts.EXTRA_DISTRO_ID, def.id)
                                putExtra(EntropicSessionService.EXTRA_EXPLICIT_SUSPEND, true)
                        })
                        lifecycleScope.launch(Dispatchers.IO) {
                            kotlinx.coroutines.delay(400L)
                            DistroStateHub.refreshNow(this@LandingActivity)
                        }
                })
            }
            actions.addView(miniBtn("Stop", "#2A1218", "#EF4444") {
                    startService(Intent(this, EntropicSessionService::class.java).apply {
                            action = EntropicContracts.ACTION_GRACEFUL_SHUTDOWN
                            putExtra(EntropicContracts.EXTRA_DISTRO_ID, def.id)
                    })
                    Toast.makeText(this, "Stopping $label safely...", Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch(Dispatchers.IO) {
                        kotlinx.coroutines.delay(450L)
                        DistroStateHub.refreshNow(this@LandingActivity)
                        kotlinx.coroutines.delay(1000L)
                        DistroStateHub.refreshNow(this@LandingActivity)
                    }
            })
            content.addView(actions)
        }

        outer.addView(content)
        return outer
    }

    private fun buildFlatUtilityBar(): LinearLayout {
        val screenDp = resources.configuration.screenWidthDp
        val wideDock = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE || screenDp >= 600
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = cardDrawable("#111824", "#24354C", 10)
            setPadding(dp(6), dp(5), dp(6), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                if (wideDock) dp(520) else ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val tabs = listOf(
            "Systems" to "DISTROS",
            "Terminal" to "SHELL",
            "Health" to "HARDWARE",
            "Settings" to "SETTINGS"
        )
        tabs.forEachIndexed { idx, (title, target) ->
            bar.addView(TextView(this).apply {
                    text = title
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#E2E8F0"))
                    gravity = Gravity.CENTER
                    background = cardDrawable("#182231", "#25364C", 7)
                    setPadding(dp(8), dp(9), dp(8), dp(9))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx < tabs.lastIndex) marginEnd = dp(6)
                    }
                    setOnClickListener { openConsole(target) }
            })
        }
        return bar
    }

    private fun handleDistroTileTap(def: DistroDefinition) {
        // Multi-Node Stop Valve: tapping any distro suspends the outgoing hydrant (SIGSTOP + unplug hoses)
        // and hot-attaches or cold-boots the tapped distro without killing other running distros.
        launchDistroDirect(def)
    }

    private var cachedHeaderSysChip: TextView? = null
    private var cachedHeaderUiInstalled: Boolean? = null
    private var cachedHeaderBadgeSig: String? = null
    private var latestHeaderLiveSnaps: List<com.entropic.linux.runtime.LiveHydrantSnapshot> = emptyList()

    private fun renderHeaderQuickControls(snap: AppUiSnapshot, liveHydrants: List<LiveHydrantInfo>) {
        val installedCount = if (snap.revision > 0L) {
            snap.installedIds.size
        } else {
            catalog.allDistros().count { def ->
                val c = prefs.getDistroConfig(def.id, def.defaultDe)
                c.isDeployed && EntropicContracts.isDistroFilesystemReady(this, def.id)
            }
        }
        val liveCount = liveHydrants.count {
            it.phase != EntropicSessionService.PHASE_STOPPED && it.phase != EntropicSessionService.PHASE_PAUSED
        }
        latestHeaderLiveSnaps = liveHydrants.map { h ->
            com.entropic.linux.runtime.LiveHydrantSnapshot(
                distroId = h.distroId,
                distroName = h.distroName,
                phase = h.phase,
                attached = h.attached,
                display = h.display,
                renderer = h.renderer,
                pidCount = h.pidCount,
                rssMb = h.rssMb
            )
        }
        val uiInstalled = EntropicUiCompanion.isInstalled(this)
        val badgeSig = "$installedCount|$liveCount|$uiInstalled"

        val existingChip = cachedHeaderSysChip
        if (existingChip != null && cachedHeaderUiInstalled == uiInstalled && headerQuickHost.childCount > 0) {
            if (cachedHeaderBadgeSig != badgeSig) {
                SystemsQuickSwitcher.updateSystemsChip(existingChip, installedCount, liveCount)
                cachedHeaderBadgeSig = badgeSig
            }
            return
        }
        if (SystemsQuickSwitcher.isShowing() && existingChip != null) {
            SystemsQuickSwitcher.updateSystemsChip(existingChip, installedCount, liveCount)
            cachedHeaderBadgeSig = badgeSig
            return
        }

        headerQuickHost.removeAllViews()
        val sysChip = SystemsQuickSwitcher.createSystemsChip(this, installedCount, liveCount) { anchor ->
            SystemsQuickSwitcher.showDropdown(
                activity = this,
                anchor = anchor,
                catalog = catalog,
                prefs = prefs,
                liveHydrants = latestHeaderLiveSnaps,
                currentDistroId = prefs.getGlobalSettings().activeDistroId,
                onLaunch = { id, safe2d ->
                    catalog.findById(id)?.let { def -> launchDistroDirect(def, safe2d = safe2d) }
                },
                onSuspend = { id ->
                    runCatching {
                        startService(Intent(this, EntropicSessionService::class.java).apply {
                            action = EntropicContracts.ACTION_PAUSE_SESSION
                            putExtra(EntropicContracts.EXTRA_DISTRO_ID, id)
                        })
                    }
                },
                onStop = { id ->
                    runCatching {
                        startService(Intent(this, EntropicSessionService::class.java).apply {
                            action = EntropicContracts.ACTION_GRACEFUL_SHUTDOWN
                            putExtra(EntropicContracts.EXTRA_DISTRO_ID, id)
                        })
                    }
                },
                onOpenManage = { id -> openConsole("DISTROS", id) }
            )
        }
        cachedHeaderSysChip = sysChip
        cachedHeaderUiInstalled = uiInstalled
        cachedHeaderBadgeSig = badgeSig
        headerQuickHost.addView(sysChip)

        if (uiInstalled) {
            val homeChip = SystemsQuickSwitcher.createEntropicHomeChip(this) {
                if (!EntropicUiCompanion.openEntropicUiDesktop(this)) {
                    Toast.makeText(this, "Unable to switch to EntropicUI", Toast.LENGTH_SHORT).show()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
            }
            headerQuickHost.addView(homeChip)
        }
    }

    private fun launchDistroDirect(def: DistroDefinition, safe2d: Boolean = false) {
        prefs.updateGlobalSettings { it.copy(activeDistroId = def.id) }
        // Seed BOOTING atomically before starting DesktopActivity so :display never races against a stale STOPPED phase
        EntropicContracts.writeTextAtomic(
            File(EntropicContracts.entropicRuntimeDir(this), EntropicContracts.FILE_SESSION_PHASE),
            "${EntropicSessionService.PHASE_BOOTING}\n"
        )
        ContextCompat.startForegroundService(this, Intent(this, EntropicSessionService::class.java).apply {
            action = EntropicContracts.ACTION_START_SESSION
            putExtra(EntropicContracts.EXTRA_DISTRO_ID, def.id)
            putExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, safe2d)
            putExtra(EntropicSessionService.EXTRA_LAUNCH_MODE, LaunchMode.DESKTOP.wireValue)
        })
        openDesktopWindow(def.id)
    }

    private fun openDesktopWindow(distroId: String) {
        startActivity(Intent(this, DesktopActivity::class.java).apply {
                putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
    }

    private fun findInstalledDistrosNeedingAdapter(): List<DistroDefinition> {
        if (latestSnapshot.hasMasterBlueprint) return emptyList()
        val caps = hardwareProbe.probe()
        val hwSig = ConduitAdapterStore.computeHardwareSignature(caps)
        if (ConduitAdapterStore.hasValidBlueprint(this, hwSig)) return emptyList()
        val installed = catalog.allDistros().filter { def ->
            val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
            (cfg.isDeployed && EntropicContracts.isDistroFilesystemReady(this, def.id)) ||
            DistroStateHub.isUninstalling(def.id)
        }
        // If any installed distro already has a verified Primary, promote it to Master Blueprint silently
        val existingPrimary = installed.firstNotNullOfOrNull { def ->
            ConduitAdapterStore.loadPrimary(this, def.id)?.takeIf { it.scorecard.pixelGatePassed }
        }
        if (existingPrimary != null) {
            ConduitAdapterStore.saveAsBlueprint(this, existingPrimary, hwSig)
            if (!blueprintPromotionStarted) {
                blueprintPromotionStarted = true
                lifecycleScope.launch(Dispatchers.IO) {
                    val compiler = ConduitCubeCompiler(
                        this@LandingActivity,
                        ContainerSupervisor(this@LandingActivity),
                        SynthProcGenerator(this@LandingActivity)
                    )
                    compiler.cloneBlueprintToInstalledDistros(existingPrimary, catalog, prefs, caps, overwriteAdvanced = false)
                    DistroStateHub.refreshNow(this@LandingActivity)
                }
            }
            return emptyList()
        }
        return installed.filter { ConduitAdapterStore.needsBuild(this, it.id) }
    }

    private fun buildAdapterSetupBanner(unbuilt: List<DistroDefinition>): LinearLayout {
        val primary = unbuilt.firstOrNull { it.id == prefs.getGlobalSettings().activeDistroId } ?: unbuilt.first()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable("#151C28", "#00E5FF", 10)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        card.addView(TextView(this).apply {
                text = "FIRST-LAUNCH HARDWARE ADAPTER SETUP"
                textSize = 11.5f
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(Color.parseColor("#00E5FF"))
        })
        val names = unbuilt.joinToString(", ") { it.displayName }
        card.addView(TextView(this).apply {
                text = "Build a silicon-verified Primary Conduit Adapter for $names to unlock peak GPU speed & Glovebox quirk isolation."
                textSize = 12f
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(0, dp(4), 0, dp(10))
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(miniBtn("Advanced Build", "#162436", "#CBD5E1") {
                openAdapterBuilderInConsole(primary.id, "advanced")
        })
        row.addView(miniBtn("Quick Build", "#00E5FF", "#081018") {
                openAdapterBuilderInConsole(primary.id, "first_launch")
        })
        card.addView(row)
        return card
    }

    private fun maybePromptFirstLaunchAdapterSetup() {
        if (firstLaunchAdapterPromptShown || isFinishing || isDestroyed) return
        val unbuilt = findInstalledDistrosNeedingAdapter()
        if (unbuilt.isEmpty()) return
        val target = unbuilt.firstOrNull { it.id == prefs.getGlobalSettings().activeDistroId } ?: unbuilt.first()
        firstLaunchAdapterPromptShown = true
        AlertDialog.Builder(this)
        .setTitle("Build Hardware Conduit Adapter")
        .setMessage(
            "Entropic detected ${target.displayName} does not have a sealed Hardware Conduit Adapter yet " +
            "(fresh setup or app update).\n\n" +
            "Run Quick Build to probe your GPU hardware, verify real rendered pixels, isolate quirks in the Glovebox, and seal your Primary Adapter."
        )
        .setPositiveButton("Quick Build") { _, _ ->
            openAdapterBuilderInConsole(target.id, "first_launch")
        }
        .setNeutralButton("Advanced Build") { _, _ ->
            openAdapterBuilderInConsole(target.id, "advanced")
        }
        .setNegativeButton("Later", null)
        .show()
    }

    private fun openAdapterBuilderInConsole(distroId: String, mode: String) {
        prefs.updateGlobalSettings { it.copy(activeDistroId = distroId) }
        startActivity(Intent(this, ConsoleActivity::class.java).apply {
                putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                putExtra(EntropicContracts.EXTRA_START_TAB, "SETTINGS")
                putExtra(ConsoleActivity.EXTRA_OPEN_ADAPTER_BUILDER, mode)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
    }

    private fun openApplyGuiTierInConsole(distroId: String, tierWire: String) {
        prefs.updateGlobalSettings { it.copy(activeDistroId = distroId) }
        startActivity(Intent(this, ConsoleActivity::class.java).apply {
                putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                putExtra(EntropicContracts.EXTRA_START_TAB, "SHELL")
                putExtra(ConsoleActivity.EXTRA_APPLY_GUI_TIER, tierWire)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
    }

    private fun openConsole(startTab: String, distroId: String? = null) {
        startActivity(Intent(this, ConsoleActivity::class.java).apply {
                putExtra(EntropicContracts.EXTRA_START_TAB, startTab)
                if (!distroId.isNullOrBlank()) putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
    }
    private fun readActiveSessionJson(): JSONObject? {
        val f = File(EntropicContracts.entropicRuntimeDir(this), EntropicSessionService.ACTIVE_STATE_FILE)
        if (!f.isFile) return null
        return runCatching { JSONObject(f.readText()) }.getOrNull()
    }

    private fun miniBtn(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label; textSize = 11.5f; setTypeface(null, Typeface.BOLD)
        setTextColor(Color.parseColor(fgHex))
        background = cardDrawable(bgHex, bgHex, 10)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) }
        setOnClickListener { onClick() }
    }

    private fun cardDrawable(fillHex: String, strokeHex: String, radiusDp: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(Color.parseColor(fillHex))
        setStroke(dp(1), Color.parseColor(strokeHex))
    }

    private fun readTempC(): String = runCatching {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        if (tenths > 0) "${tenths / 10.0}°C" else "N/A"
    }.getOrDefault("N/A")

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        @Volatile
        private var firstLaunchAdapterPromptShown: Boolean = false
        @Volatile
        private var blueprintPromotionStarted: Boolean = false
    }
}
