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
import com.entropic.linux.ui.datum.DatumTokens // R14 (audit F-21/DT-3)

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
        // R15 (audit F-28): after process death, Recents recreates the activity from the
        // ORIGINAL ACTION_SEND base intent (the in-memory srcIntent.action = ACTION_MAIN
        // neutralization at the end of the share handler never persisted) and the same
        // files were copied into ~/Inbox a second time (name_1.ext duplicates). Skip the
        // replay when the restored state says this exact intent was already ingested.
        if (savedInstanceState?.getString(STATE_LAST_SHARE_KEY) != shareIntentKey(intent)) {
            handleIncomingShareIntent(intent)
        }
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

    /** R15 (audit F-28): stable identity of a share intent (action + payload refs). */
    private fun shareIntentKey(srcIntent: Intent?): String? {
        val action = srcIntent?.action ?: return null
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return null
        val sb = StringBuilder(action)
        srcIntent.getStringExtra(Intent.EXTRA_TEXT)?.let { sb.append("|t:").append(it) }
        if (action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            srcIntent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { sb.append("|s:").append(it) }
        } else {
            @Suppress("DEPRECATION")
            srcIntent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.forEach { sb.append("|s:").append(it) }
        }
        return sb.toString()
    }

    private var lastIngestedShareKey: String? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // R15 (audit F-28): survives process death — Recents replays the original
        // ACTION_SEND base intent on recreation; the key lets onCreate recognize and
        // skip the already-ingested share instead of duplicating the files.
        lastIngestedShareKey?.let { outState.putString(STATE_LAST_SHARE_KEY, it) }
    }

    private fun handleIncomingShareIntent(srcIntent: Intent?) {
        val action = srcIntent?.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        lastIngestedShareKey = shareIntentKey(srcIntent) /* R15 (audit F-28) */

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
        // Drain deferred alias toggles here too: previously only ConsoleActivity.onResume synced
        // them, so a toggle deferred during a live session stayed pending forever for users who
        // only revisited Landing/Desktop afterwards (manifest icon missing while prefs said
        // enabled, self-healing only on the next Console visit).
        if (prefs.getGlobalSettings().pendingAliasSync && !EntropicContracts.isSessionLive(this)) {
            aliasManager.syncAllAliases()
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
            setBackgroundColor(Color.parseColor(DatumTokens.HEX_GROUND))
        }

        // Band 1: Fixed-height flush edge-to-edge DATUM Top Spine (40dp)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor(DatumTokens.HEX_GROUND))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40))
        }
        headerQuickHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        header.addView(headerQuickHost)
        header.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        header.addView(View(this).apply {
                setBackgroundColor(Color.parseColor(DatumTokens.HEX_RULE))
        }, LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), ViewGroup.LayoutParams.MATCH_PARENT))
        tvTelemetry = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
            // Neutral ink_secondary when idle (never vermilion signal inflation)
            setTextColor(Color.parseColor(DatumTokens.HEX_INK_SECONDARY))
            setOnClickListener {
                if (isPhantomCapUnlocked()) {
                    Toast.makeText(this@LandingActivity, "Child process restrictions disabled (96-process cap active)", Toast.LENGTH_SHORT).show()
                } else {
                    AlertDialog.Builder(this@LandingActivity)
                    .setTitle("Unlock 3+ concurrent Linux distros")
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
                    .show().also { trackDialog(it) }
                }
            }
        }
        header.addView(tvTelemetry, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        rootLayout.addView(header)
        rootLayout.addView(View(this).apply {
                setBackgroundColor(Color.parseColor(DatumTokens.HEX_RULE))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
        })

        // Band 2: Compartmentalized 2:1 Rule-of-Thirds Stage (left 2/3 distros : right 1/3 active session inspector)
        sessionBarHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            setBackgroundColor(Color.parseColor(DatumTokens.HEX_PLATE))
        }

        bodyHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
        }

        val isWideStage = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
            resources.configuration.screenWidthDp >= 600

        val bodyScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(bodyHost)
        }
        val sessionScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(sessionBarHost)
        }

        val stageWrapper = LinearLayout(this).apply {
            orientation = if (isWideStage) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            if (isWideStage) {
                addView(bodyScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 2f))
                addView(View(this@LandingActivity).apply {
                    setBackgroundColor(Color.parseColor(DatumTokens.HEX_RULE))
                }, LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), ViewGroup.LayoutParams.MATCH_PARENT))
                addView(sessionScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            } else {
                addView(sessionScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(View(this@LandingActivity).apply {
                    setBackgroundColor(Color.parseColor(DatumTokens.HEX_RULE))
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)))
                addView(bodyScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            }
        }
        rootLayout.addView(stageWrapper, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Band 3: Shared 6-slot icon+text EntropicNavBar (identical across Home/Console, portrait/landscape)
        utilityBarHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor(DatumTokens.HEX_PLATE))
            addView(buildFlatUtilityBar())
        }
        rootLayout.addView(utilityBarHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))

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
        val padH = dp(if (desktopWide) 20 else 14)
        sessionBarHost.setPadding(dp(16), dp(14), dp(16), dp(20))
        bodyHost.setPadding(padH, dp(14), padH, dp(24))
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

    // 1.5s launchpad poll caches: every tick used to run a FRESH HardwareProbe (sysfs +
    // node access tests) plus a native-display profile query, re-probe inside
    // findInstalledDistrosNeedingAdapter, re-parse adapter/blueprint JSON per installed
    // distro (2x each), and re-decode each custom icon PNG — all on the UI thread.
    private var landingCapsCache: com.entropic.linux.runtime.DeviceCaps? = null
    private var landingCapsAtMs = 0L
    private var natProfileCache: String? = null
    private var natProfileAtMs = 0L
    private var needsAdapterCache: List<com.entropic.linux.data.DistroDefinition> = emptyList()
    private var needsAdapterAtMs = 0L
    private val landingIconCache = HashMap<String, Pair<Long, android.graphics.Bitmap?>>()

    private fun landingCaps(): com.entropic.linux.runtime.DeviceCaps {
        val now = android.os.SystemClock.elapsedRealtime()
        val cached = landingCapsCache
        if (cached != null && now - landingCapsAtMs < 5_000L) return cached
        val fresh = hardwareProbe.probe()
        landingCapsCache = fresh
        landingCapsAtMs = now
        return fresh
    }

    private fun landingNatProfile(): String {
        val now = android.os.SystemClock.elapsedRealtime()
        val cached = natProfileCache
        if (cached != null && now - natProfileAtMs < 5_000L) return cached
        val prof = hardwareProbe.queryNativeDisplayProfile()
        val txt = "${prof.safeWidth}×${prof.safeHeight}"
        natProfileCache = txt
        natProfileAtMs = now
        return txt
    }

    private fun landingIcon(customIcon: java.io.File): android.graphics.Bitmap? {
        if (!customIcon.isFile) return null
        val stamp = runCatching { customIcon.lastModified() * 31L + customIcon.length() }.getOrDefault(0L)
        landingIconCache[customIcon.absolutePath]?.let { (s, b) -> if (s == stamp) return b }
        val bmp = runCatching { BitmapFactory.decodeFile(customIcon.absolutePath) }.getOrNull()
        landingIconCache[customIcon.absolutePath] = stamp to bmp
        return bmp
    }

    private fun renderLaunchpad() {
        val caps = landingCaps()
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
        val activeCount = liveHydrants.count {
            // F13: a hydrant in Stopping is not actively Running — exclude it so the
            // telemetry word and tile rails never label a shutting-down distro "Running".
            it.attached && it.phase != EntropicSessionService.PHASE_PAUSED &&
                it.phase != EntropicSessionService.PHASE_STOPPING &&
                it.phase != EntropicSessionService.PHASE_STOPPED
        }
        val suspendedCount = liveHydrants.count { it.phase == EntropicSessionService.PHASE_PAUSED }
        val phase = if (snap.revision > 0L) snap.sessionPhase else {
            if (sessionLive) EntropicContracts.readSessionPhase(this) else EntropicSessionService.PHASE_STOPPED
        }
        val stateWord = when {
            liveHydrants.isEmpty() || phase == EntropicSessionService.PHASE_STOPPED -> "Ready"
            activeCount > 0 && suspendedCount > 0 -> "Running (+$suspendedCount Suspended)"
            activeCount > 0 -> "Running"
            suspendedCount > 0 -> "$suspendedCount Suspended"
            // F13: hydrants spinning down are neither Running nor Ready — say so instead of
            // falling through to the "Running" default.
            liveHydrants.any { it.phase == EntropicSessionService.PHASE_STOPPING } ||
                phase == EntropicSessionService.PHASE_STOPPING -> "Stopping"
            else -> "Running"
        }
        val capTag = if (isPhantomCapUnlocked()) "Cap:96" else "Cap:24"
        tvTelemetry.text = "$stateWord • $gpuTag • ${landingNatProfile()} • $capTag • ${readTempC()}"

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
            background = cardDrawable(DatumTokens.HEX_PLATE, if (isPaused) DatumTokens.HEX_CAUTION else DatumTokens.HEX_SIGNAL, 2)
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
        val badge = if (isPaused) "Suspended desktop" else "Live desktop viewport"
        infoCol.addView(TextView(this).apply {
                text = "$badge  •  ${primary.distroName} (${primary.display})"
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(if (isPaused) DatumTokens.HEX_CAUTION else DatumTokens.HEX_SIGNAL))
        })
        val totalPids = liveHydrants.sumOf { it.pidCount }
        val totalMb = liveHydrants.sumOf { it.rssMb }
        val statsPart = if (totalPids > 0) " • ${totalPids} procs / ${totalMb} MB" else ""
        val rendPart = primary.renderer.takeIf { it.isNotBlank() }?.let { " • ${it.take(36)}" }.orEmpty()
        infoCol.addView(TextView(this).apply {
                text = "$resTag$rendPart$statsPart" + if (liveHydrants.size > 1) " • ${liveHydrants.size} nodes active" else ""
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor(DatumTokens.HEX_INK_SECONDARY))
                setPadding(0, dp(3), 0, 0)
        })
        card.addView(infoCol)

        if (def != null) {
            card.addView(miniBtn(if (isPaused) "Resume" else "Open Display", DatumTokens.HEX_SIGNAL, DatumTokens.HEX_WELL) {
                    launchDistroDirect(def)
            })
        }
        if (!isPaused) {
            card.addView(miniBtn("Suspend", DatumTokens.HEX_PLATE, DatumTokens.HEX_CAUTION) {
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
        card.addView(miniBtn(if (liveHydrants.size > 1) "Stop All" else "Stop", DatumTokens.HEX_WELL, DatumTokens.HEX_STOP) {
                /* R15 (audit F-21): confirmed before dispatch */
                confirmStopSafely(if (liveHydrants.size > 1) "Shut Down All Systems" else "Shut Down Linux") {
                    startService(Intent(this@LandingActivity, EntropicSessionService::class.java).apply {
                            if (liveHydrants.size > 1) {
                                action = EntropicContracts.ACTION_SHUTDOWN_ALL
                            } else {
                                action = EntropicContracts.ACTION_GRACEFUL_SHUTDOWN
                                putExtra(EntropicContracts.EXTRA_DISTRO_ID, primary.distroId)
                            }
                    })
                    Toast.makeText(this@LandingActivity, "Stopping desktop session safely...", Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch(Dispatchers.IO) {
                        kotlinx.coroutines.delay(450L)
                        DistroStateHub.refreshNow(this@LandingActivity)
                        kotlinx.coroutines.delay(1000L)
                        DistroStateHub.refreshNow(this@LandingActivity)
                    }
                }
        })
        sessionBarHost.addView(card)
    }

    /**
     * R15 (audit F-21): the R7-13 invariant — every lane that stops a live node requires
     * confirmation — was missing on all three LandingActivity stop lanes (live-session
     * bar, per-tile Stop, context-menu "Stop Safely"); one tap discarded unsaved guest
     * work. Same lifecycle-tracked dialog the SystemsQuickSwitcher and DesktopActivity use.
     */
    private fun confirmStopSafely(title: String, onConfirmed: () -> Unit) {
        val dlg = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage("Shutting down syncs the guest filesystem and closes the session — any unsaved work inside Linux is lost. Continue?")
            .setPositiveButton("Shut Down") { _, _ -> onConfirmed() }
            .setNegativeButton("Cancel", null)
            .create()
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_DESTROY) {
                runCatching { dlg.dismiss() }
            }
        }
        runCatching { lifecycle.addObserver(obs) }
        dlg.setOnDismissListener { runCatching { lifecycle.removeObserver(obs) } }
        dlg.show()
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
                text = "Systems"
                textSize = 11f
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                // R14 (audit F-21/DT-3): ink_muted is restricted to :disabled by the
                // DATUM laws (this is a live section header) — ink_secondary it is.
                setTextColor(DatumTokens.INK_SECONDARY)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        // Minimal visual indicator dots only — zero coaching text or hold tooltips
        val legend = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        listOf(DatumTokens.HEX_SIGNAL, DatumTokens.HEX_CAUTION, DatumTokens.HEX_PROVEN).forEachIndexed { idx, hex ->
            legend.addView(View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(1).toFloat()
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
                background = cardDrawable(DatumTokens.HEX_PLATE, DatumTokens.HEX_RULE, 2)
                setPadding(dp(20), dp(22), dp(20), dp(22))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setOnClickListener { openConsole("DISTROS") }
            }
            emptyCard.addView(TextView(this).apply {
                    text = "No Linux System Installed"
                    textSize = 14.5f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor(DatumTokens.HEX_INK)); gravity = Gravity.CENTER
            })
            emptyCard.addView(TextView(this).apply {
                    text = "Tap to open Systems and deploy Devuan, Debian, Ubuntu, or Kali."
                    textSize = 12f; setTextColor(Color.parseColor(DatumTokens.HEX_INK_SECONDARY)); gravity = Gravity.CENTER; setPadding(0, dp(4), 0, 0)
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
                /* R15 (audit F-21): confirmed before dispatch */
                confirmStopSafely("Shut Down Linux") {
                    startService(Intent(this@LandingActivity, EntropicSessionService::class.java).apply {
                            action = EntropicContracts.ACTION_GRACEFUL_SHUTDOWN
                            putExtra(EntropicContracts.EXTRA_DISTRO_ID, def.id)
                    })
                    Toast.makeText(this@LandingActivity, "Stopping $label safely...", Toast.LENGTH_SHORT).show()
                }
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
        if (cfg.guiTier != GuiTier.ENTROPIC) {
            items += "Switch to Entropic Datum" to {
                openApplyGuiTierInConsole(def.id, GuiTier.ENTROPIC.wireValue)
            }
        }
        if (cfg.guiTier != GuiTier.THIN) {
            items += "Switch to Thin GUI (Fast lightweight)" to {
                openApplyGuiTierInConsole(def.id, GuiTier.THIN.wireValue)
            }
        }
        if (def.supportsFatGui) {
            if (cfg.guiTier == GuiTier.FAT) {
                items += "Rebuild full Fat GUI" to {
                    openApplyGuiTierInConsole(def.id, GuiTier.FAT.wireValue)
                }
            } else {
                items += "Switch to Fat GUI (Full native desktop)" to {
                    openApplyGuiTierInConsole(def.id, GuiTier.FAT.wireValue)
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
        .show().also { trackDialog(it) }
    }

    /** E4: stamp cache — renderLaunchpad rebuilds every tile on each DistroStateHub tick
     *  (~1.5s while a session is live); the per-tile adapter JSON re-parse janked the UI
     *  thread. Same (mtime,length) pattern as ConsoleActivity's cachedByFileStamp. */
    private val renderFileStampCache = HashMap<String, Pair<Long, Any?>>()

    private fun <T> cachedByFileStamp(key: String, file: File?, loader: () -> T): T {
        val stamp = if (file != null && file.isFile) {
            runCatching { (file.lastModified() shl 32) or (file.length() and 0xFFFFFFFFL) }.getOrDefault(0L)
        } else 0L
        val cached = renderFileStampCache[key]
        if (cached != null && cached.first == stamp) return cached.second as T
        val fresh = loader()
        renderFileStampCache[key] = stamp to fresh
        return fresh
    }

    private fun buildDistroTile(def: DistroDefinition, hydrant: LiveHydrantInfo?): LinearLayout {
        val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
        val label = cfg.customLabel.ifBlank { def.displayName }
        val isUninstalling = DistroStateHub.isUninstalling(def.id)
        val isPaused = hydrant?.phase == EntropicSessionService.PHASE_PAUSED
        // F13: Stopping is its own state — neither Live nor Paused.
        val isStopping = hydrant?.phase == EntropicSessionService.PHASE_STOPPING
        val isRunning = hydrant != null && !isPaused && !isStopping
        val railColor = when {
            isUninstalling -> DatumTokens.HEX_CAUTION
            isStopping -> DatumTokens.HEX_CAUTION
            isRunning -> DatumTokens.HEX_SIGNAL
            isPaused -> DatumTokens.HEX_CAUTION
            else -> DatumTokens.HEX_RULE
        }

        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = cardDrawable(DatumTokens.HEX_PLATE, railColor, 2)
            if (isUninstalling) alpha = 0.65f
            setOnClickListener { if (!isUninstalling) handleDistroTileTap(def) }
            // F17: named arg — the trigger now takes an optional second hover hook, so the
            // menu lambda can no longer ride in as a bare trailing lambda.
            setAdaptiveMenuTrigger(onMenu = { if (!isUninstalling) openDistroContextMenu(def, hydrant) })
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
                val bmp = if (customIcon.isFile) landingIcon(customIcon) else null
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
                setTextColor(Color.parseColor(DatumTokens.HEX_INK))
                maxLines = 1
        })
        val savedAdapter = cachedByFileStamp(
            "adapter:${def.id}",
            ConduitAdapterStore.primaryFile(this, def.id)
        ) { ConduitAdapterStore.loadPrimary(this, def.id) }
        val guiLabel = cfg.guiTier.wireValue.replaceFirstChar { it.uppercase() }
        val metaText = when {
            isUninstalling -> "Uninstalling…"
            isStopping -> "Stopping ${hydrant?.display.orEmpty()}"
            hydrant != null && hydrant.pidCount > 0 ->
            "${if (isRunning) "Live" else "Paused"} ${hydrant.display} • ${hydrant.pidCount}p/${hydrant.rssMb}M"
            isRunning -> "Live ${hydrant?.display.orEmpty()} • $guiLabel"
            isPaused -> "Paused ${hydrant?.display.orEmpty()}"
            savedAdapter != null -> {
                val gbTag = if (savedAdapter.gloveboxEntries.isNotEmpty() || savedAdapter.gloveboxGlobalMask != 0) " ⛨" else ""
                "Cube ${savedAdapter.scorecard.percentage}%$gbTag • $guiLabel • ${cfg.displayWidth}×${cfg.displayHeight}"
            }
            else -> "$guiLabel • ${cfg.deFlavor.wireValue} • ${cfg.displayWidth}×${cfg.displayHeight}"
        }
        titleCol.addView(TextView(this).apply {
                text = metaText
                fontFeatureSettings = "tnum"
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor(when {
                            isUninstalling || isStopping || isPaused -> DatumTokens.HEX_CAUTION
                            isRunning -> DatumTokens.HEX_SIGNAL
                            else -> DatumTokens.HEX_INK_SECONDARY
                }))
                maxLines = 1
        })
        topRow.addView(titleCol)
        topRow.addView(TextView(this).apply {
                text = "⋮"
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(DatumTokens.HEX_INK_SECONDARY))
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
                actions.addView(miniBtn("Suspend", DatumTokens.HEX_PLATE, DatumTokens.HEX_CAUTION) {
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
            actions.addView(miniBtn("Stop", DatumTokens.HEX_WELL, DatumTokens.HEX_STOP) {
                    /* R15 (audit F-21): confirmed before dispatch */
                    confirmStopSafely("Shut Down Linux") {
                        startService(Intent(this@LandingActivity, EntropicSessionService::class.java).apply {
                                action = EntropicContracts.ACTION_GRACEFUL_SHUTDOWN
                                putExtra(EntropicContracts.EXTRA_DISTRO_ID, def.id)
                        })
                        Toast.makeText(this@LandingActivity, "Stopping $label safely...", Toast.LENGTH_SHORT).show()
                        lifecycleScope.launch(Dispatchers.IO) {
                            kotlinx.coroutines.delay(450L)
                            DistroStateHub.refreshNow(this@LandingActivity)
                            kotlinx.coroutines.delay(1000L)
                            DistroStateHub.refreshNow(this@LandingActivity)
                        }
                    }
            })
            content.addView(actions)
        }

        outer.addView(content)
        return outer
    }

    private fun buildFlatUtilityBar(): LinearLayout {
        return com.entropic.linux.ui.datum.EntropicNavBar.build(
            context = this,
            activeSlot = com.entropic.linux.ui.datum.EntropicNavSlot.HOME,
            isHomeScreen = true
        ) { slot ->
            when (slot) {
                com.entropic.linux.ui.datum.EntropicNavSlot.HOME -> Unit
                com.entropic.linux.ui.datum.EntropicNavSlot.SETUP -> openConsole("PERMISSIONS")
                com.entropic.linux.ui.datum.EntropicNavSlot.SYSTEMS -> openConsole("DISTROS")
                com.entropic.linux.ui.datum.EntropicNavSlot.TERMINAL -> openConsole("SHELL")
                com.entropic.linux.ui.datum.EntropicNavSlot.CHECK -> openConsole("HARDWARE")
                com.entropic.linux.ui.datum.EntropicNavSlot.SETTINGS -> openConsole("SETTINGS")
            }
        }
    }

    private fun handleDistroTileTap(def: DistroDefinition) {
        // Multi-Node Stop Valve: tapping any distro suspends the outgoing hydrant (SIGSTOP + unplug hoses)
        // and hot-attaches or cold-boots the tapped distro without killing other running distros.
        launchDistroDirect(def)
    }

    private fun renderHeaderQuickControls(snap: AppUiSnapshot, liveHydrants: List<LiveHydrantInfo>) {
        headerQuickHost.removeAllViews()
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
        val liveSnaps = liveHydrants.map { h ->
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
        val sysChip = SystemsQuickSwitcher.createSystemsChip(this, installedCount, liveCount) { anchor ->
            SystemsQuickSwitcher.showDropdown(
                activity = this,
                anchor = anchor,
                catalog = catalog,
                prefs = prefs,
                liveHydrants = liveSnaps,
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
                onOpenManage = { _ -> openConsole("DISTROS") }
            )

        }
        headerQuickHost.addView(sysChip)

        if (EntropicUiCompanion.isInstalled(this)) {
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
        // F3: honor the distro's configured launch mode (Browser / Remote Link) instead of
        // forcing Full Desktop — the service and DesktopActivity disagreed on the lane.
        // PrefsStore already falls back to DESKTOP when the mode is unset.
        // R7-7: if this distro already has a LIVE node (e.g. a Safe-2D DESKTOP node on a
        // browser-mode distro), stamp the NODE's actual mode instead — the cfg-derived
        // override cold-boots it. No live node -> the cfg mode stands.
        val targetMode = EntropicContracts.liveNodeLaunchModeWire(this, def.id)
            ?.let { LaunchMode.fromWire(it) }
            ?: prefs.getDistroConfig(def.id, def.defaultDe).launchMode
        // Seed BOOTING atomically before starting DesktopActivity so :display never races against a stale STOPPED phase
        EntropicContracts.writeTextAtomic(
            File(EntropicContracts.entropicRuntimeDir(this), EntropicContracts.FILE_SESSION_PHASE),
            "${EntropicSessionService.PHASE_BOOTING}\n"
        )
        ContextCompat.startForegroundService(this, Intent(this, EntropicSessionService::class.java).apply {
                action = EntropicContracts.ACTION_START_SESSION
                putExtra(EntropicContracts.EXTRA_DISTRO_ID, def.id)
                putExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, safe2d)
                // R14 (audit UI-7): the dropdown's "2D" button now carries the full
                // safe-mode contract (forceProot + DESKTOP) like the dedicated lanes.
                putExtra(EntropicContracts.EXTRA_FORCE_PROOT, safe2d)
                putExtra(EntropicSessionService.EXTRA_LAUNCH_MODE, if (safe2d) LaunchMode.DESKTOP.wireValue else targetMode.wireValue)
        })
        openDesktopWindow(def.id, safe2d)
    }

    private fun openDesktopWindow(distroId: String, safe2d: Boolean = false) {
        startActivity(Intent(this, DesktopActivity::class.java).apply {
                putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                // R6-5: forward the 2D-only lane so DesktopActivity's first frame agrees with
                // the service's graphics decision instead of silently re-defaulting to 3D.
                putExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, safe2d)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
    }

    private fun findInstalledDistrosNeedingAdapter(): List<DistroDefinition> {
        if (latestSnapshot.hasMasterBlueprint) return emptyList()
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - needsAdapterAtMs < 3_000L) return needsAdapterCache
        val caps = landingCaps()
        val hwSig = ConduitAdapterStore.computeHardwareSignature(caps)
        if (ConduitAdapterStore.hasValidBlueprint(this, hwSig)) {
            needsAdapterCache = emptyList()
            needsAdapterAtMs = now
            return emptyList()
        }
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
        val result = installed.filter { ConduitAdapterStore.needsBuild(this, it.id) }
        needsAdapterCache = result
        needsAdapterAtMs = now
        return result
    }

    private fun buildAdapterSetupBanner(unbuilt: List<DistroDefinition>): LinearLayout {
        val primary = unbuilt.firstOrNull { it.id == prefs.getGlobalSettings().activeDistroId } ?: unbuilt.first()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(DatumTokens.HEX_PLATE, DatumTokens.HEX_SIGNAL, 2)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        card.addView(TextView(this).apply {
                text = "First-launch hardware adapter setup"
                textSize = 11.5f
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(Color.parseColor(DatumTokens.HEX_SIGNAL))
        })
        val names = unbuilt.joinToString(", ") { it.displayName }
        card.addView(TextView(this).apply {
                text = "Build a silicon-verified Primary Conduit Adapter for $names to unlock peak GPU speed & Glovebox quirk isolation."
                textSize = 12f
                setTextColor(Color.parseColor(DatumTokens.HEX_INK))
                setPadding(0, dp(4), 0, dp(10))
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(miniBtn("Advanced Build", DatumTokens.HEX_PLATE, DatumTokens.HEX_INK) {
                openAdapterBuilderInConsole(primary.id, "advanced")
        })
        row.addView(miniBtn("Quick Build", DatumTokens.HEX_SIGNAL, DatumTokens.HEX_WELL) {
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
        .show().also { trackDialog(it) }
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

    private fun openConsole(startTab: String) {
        startActivity(Intent(this, ConsoleActivity::class.java).apply {
                putExtra(EntropicContracts.EXTRA_START_TAB, startTab)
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
        background = cardDrawable(bgHex, bgHex, 2)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) }
        setOnClickListener { onClick() }
    }

    private fun cardDrawable(fillHex: String, strokeHex: String, radiusDp: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp.coerceIn(0, 2)).toFloat()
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
        /* R15 (audit F-28) */
        private const val STATE_LAST_SHARE_KEY = "entropic.last_share_key"
        @Volatile
        private var firstLaunchAdapterPromptShown: Boolean = false
        @Volatile
        private var blueprintPromotionStarted: Boolean = false
    }

    // Tracked dialogs: any backgrounded-then-destroyed activity leaked every open
    // AlertDialog window (and posted runnables could .show() on a finishing activity ->
    // BadTokenException). Dismiss-all happens in onDestroy.
    private val trackedDialogs = java.util.concurrent.CopyOnWriteArrayList<android.app.Dialog>()

    private fun trackDialog(d: android.app.Dialog) {
        trackedDialogs.add(d)
        d.setOnDismissListener { trackedDialogs.remove(d) }
    }

    private fun dismissAllTrackedDialogs() {
        while (trackedDialogs.isNotEmpty()) {
            runCatching { trackedDialogs.removeAt(0).dismiss() }
        }
    }

    override fun onDestroy() {
        dismissAllTrackedDialogs()
        super.onDestroy()
    }
}
