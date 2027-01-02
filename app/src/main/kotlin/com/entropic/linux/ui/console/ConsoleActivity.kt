package com.entropic.linux.ui.console

import com.entropic.linux.runtime.setAdaptiveMenuTrigger

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.entropic.linux.EntropicContracts
import com.entropic.linux.R
import com.entropic.linux.conduit.ConduitAdapterStore
import com.entropic.linux.conduit.ConduitCubeCompiler
import com.entropic.linux.conduit.EliminationChamberRunner
import com.entropic.linux.conduit.EliminationChamberStore
import com.entropic.linux.conduit.GloveboxBits
import com.entropic.linux.conduit.GloveboxIo
import com.entropic.linux.data.DesktopFlavor
import com.entropic.linux.data.DisplayDriver
import com.entropic.linux.data.DistroCatalog
import com.entropic.linux.data.DistroDefinition
import com.entropic.linux.data.GpuPipe
import com.entropic.linux.data.GuiTier
import com.entropic.linux.data.LaunchMode
import com.entropic.linux.data.GlobalSettings
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.data.RegistryResolver
import com.entropic.linux.data.RuntimeEngine
import com.entropic.linux.deploy.AliasManager
import com.entropic.linux.deploy.PermissionGate
import com.entropic.linux.deploy.PermissionGateId
import com.entropic.linux.deploy.RootfsManager
import com.entropic.linux.runtime.AutoHealEngine
import com.entropic.linux.runtime.EntropicUiCompanion
import com.entropic.linux.ui.SystemsQuickSwitcher
import com.entropic.linux.runtime.ContainerSupervisor
import com.entropic.linux.runtime.DeviceCaps
import com.entropic.linux.runtime.DiagRunResult
import com.entropic.linux.runtime.DiagScope
import com.entropic.linux.runtime.DistroStateHub
import com.entropic.linux.runtime.AppUiSnapshot
import com.entropic.linux.runtime.EntropicSessionService
import com.entropic.linux.runtime.ForensicsSelfHealResult
import com.entropic.linux.runtime.HardwareProbe
import com.entropic.linux.runtime.HealAssessment
import com.entropic.linux.runtime.HealVerdictType
import com.entropic.linux.runtime.RenderForensicsRunner
import com.entropic.linux.runtime.SynthProcGenerator
import com.entropic.linux.runtime.SystemDiagnosticsRunner
import com.entropic.linux.runtime.UprootBinaryRole
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import com.entropic.linux.data.FolderMountRule
import com.entropic.linux.data.MountTargetRoot
import com.entropic.linux.runtime.HostRadioBridge
import com.entropic.linux.runtime.InteractionStore
import com.entropic.linux.runtime.TouchControlMode
import com.entropic.linux.ui.desktop.DesktopActivity
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import com.entropic.linux.ui.datum.DatumTokens

class ConsoleActivity : AppCompatActivity() {

    private lateinit var rootConsole: LinearLayout
    private lateinit var topTelemetryBar: LinearLayout
    private lateinit var btnRailToggle: ImageButton
    private lateinit var tvTelemetryStatus: TextView
    private lateinit var btnStopActiveSession: MaterialButton
    private var btnPauseActiveSession: MaterialButton? = null
    private var topQuickControlsHost: LinearLayout? = null
    // R7-11 (F18): last rendered systems-chip signature — see renderTopQuickControls.
    private var lastSysChipInstalled = -1
    private var lastSysChipLive = -1
    private var sessionReceiverRegistered = false
    private var activeConsoleAlert: AlertDialog? = null
    private val sessionStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == EntropicContracts.ACTION_SELF_HEAL_EVENT) {
                val severity = intent.getStringExtra(EntropicContracts.EXTRA_HEAL_SEVERITY).orEmpty()
                val title = intent.getStringExtra(EntropicContracts.EXTRA_HEAL_TITLE).orEmpty()
                val message = intent.getStringExtra(EntropicContracts.EXTRA_HEAL_MESSAGE).orEmpty()
                val action = intent.getStringExtra(EntropicContracts.EXTRA_HEAL_ACTION).orEmpty()
                val logTail = intent.getStringExtra(EntropicContracts.EXTRA_HEAL_LOG_TAIL).orEmpty()
                val exitCode = intent.getIntExtra(EntropicContracts.EXTRA_HEAL_EXIT_CODE, -1)
                showVerboseSystemPopup(severity, title, message, action, logTail, exitCode)
            }
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                DistroStateHub.refreshNow(this@ConsoleActivity)
            }
            // R7-9: this receiver fired refreshAllUi() unconditionally — recreating the
            // Settings EditTexts empty and dropping IME focus mid-typing (the 1.5 s poll
            // path guards exactly this at observeLive; the broadcast and config-change
            // paths must guard too, or a partially typed registry URL / archive path is
            // lost whenever any session-state/self-heal event lands).
            if (activeTab == NavTab.SETTINGS && currentFocus is EditText) return
            refreshAllUi()
        }
    }

    private lateinit var navIconRail: LinearLayout
    private lateinit var navRailDivider: View
    private lateinit var btnRailPermissions: LinearLayout
    private lateinit var btnRailDistros: LinearLayout
    private lateinit var btnRailShell: LinearLayout
    private lateinit var btnRailHardware: LinearLayout
    private lateinit var btnRailSettings: LinearLayout
    private lateinit var ivRailPermissions: ImageView
    private lateinit var ivRailDistros: ImageView
    private lateinit var ivRailShell: ImageView
    private lateinit var ivRailHardware: ImageView
    private lateinit var ivRailSettings: ImageView
    private lateinit var tvRailPermissions: TextView
    private lateinit var tvRailDistros: TextView
    private lateinit var tvRailShell: TextView
    private lateinit var tvRailHardware: TextView
    private lateinit var tvRailSettings: TextView
    private lateinit var viewGateLed: View
    private lateinit var tvGateMini: TextView
    private lateinit var tvSidebarAdapterMeta: TextView
    private lateinit var tvActiveSection: TextView
    private var forensicsTargetDistroId: String? = null
    private var chamberInProgress = false

    private lateinit var navBottomDivider: View
    private lateinit var navBottomBar: LinearLayout

    private var latestSnapshot: AppUiSnapshot = AppUiSnapshot()

    private lateinit var drawerScrim: View
    private lateinit var navOverlayDrawer: LinearLayout
    private lateinit var btnDrawerClose: ImageButton
    private lateinit var btnDrawerPermissions: MaterialButton
    private lateinit var btnDrawerDistros: MaterialButton
    private lateinit var btnDrawerShell: MaterialButton
    private lateinit var btnDrawerHardware: MaterialButton
    private lateinit var btnDrawerSettings: MaterialButton
    private lateinit var tvReadinessBadge: TextView

    private lateinit var panePermissions: View
    private lateinit var containerPermissions: LinearLayout
    private lateinit var paneDistros: View
    private lateinit var containerDistros: LinearLayout
    private lateinit var paneShell: View
    private lateinit var tvShellStage: TextView
    private lateinit var btnFilterAll: MaterialButton
    private lateinit var btnFilterWarn: MaterialButton
    private lateinit var btnFilterErr: MaterialButton
    private lateinit var btnClearLog: MaterialButton
    private lateinit var btnExportLog: MaterialButton
    private lateinit var pbDeployStage: ProgressBar
    private lateinit var rvShellLogs: RecyclerView
    private lateinit var etRecoveryCmd: EditText
    private lateinit var btnRunRecoveryCmd: MaterialButton
    private lateinit var paneHardware: View
    private lateinit var tvHardwareReport: TextView
    private lateinit var btnRefreshHardware: MaterialButton
    private lateinit var btnLoadSessionLog: MaterialButton
    private lateinit var paneSettings: View
    private lateinit var containerSettings: LinearLayout

    private lateinit var prefs: PrefsStore
    private lateinit var catalog: DistroCatalog
    private lateinit var resolver: RegistryResolver
    private lateinit var permissionGate: PermissionGate
    private lateinit var aliasManager: AliasManager
    private lateinit var supervisor: ContainerSupervisor
    private lateinit var hardwareProbe: HardwareProbe
    private lateinit var synthGenerator: SynthProcGenerator
    private lateinit var rootfsManager: RootfsManager
    private lateinit var autoHealEngine: AutoHealEngine
    private lateinit var forensicsRunner: RenderForensicsRunner
    private var forensicsInProgress = false

    private val shellAdapter = ShellLogAdapter()
    private val expandedPermissionIds = mutableSetOf<PermissionGateId>()
    private var activeTab = NavTab.DISTROS
    private var drawerOpen = false
    private var showTechDetails = false
    private var deployInProgress = false
    private var vaultPullInProgress = false
    private var diagInProgress = false
    private val poppingOutDistroIds = mutableSetOf<String>()

    private enum class NavTab { PERMISSIONS, DISTROS, SHELL, HARDWARE, SETTINGS }
    private enum class BtnTone { PRIMARY, TONAL, OUTLINED, DANGER }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshAllUi() }

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri -> if (uri != null) handlePickedFolderUri(uri) }

    private val hwPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refreshAllUi() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_console)
        bindViews()
        applyEdgeToEdgeInsets()

        prefs = PrefsStore(this)
        catalog = DistroCatalog(this)
        resolver = RegistryResolver(this, catalog, prefs)
        // R6: surface installed-but-uncataloged distro data (e.g. pruned by the
        // capability-tier overhaul on upgrade). The catalog no longer lists these,
        // so without this they are invisible multi-GB installs with no uninstall
        // path — log the exact location so the user can reclaim the space manually.
        runCatching {
            DistroCatalog.installedUncatalogedIds(this, catalog.allDistros().map { it.id }.toSet()).forEach { orphanId ->
                android.util.Log.w(
                    "EntropicCatalog",
                    "Installed distro '$orphanId' is no longer in the catalog (its data occupies " +
                        "${EntropicContracts.distrosDir(this).resolve(orphanId)} and " +
                        "${EntropicContracts.nodeBaseDir(this, orphanId)}). " +
                        "Delete those folders (or use Settings > Storage) to reclaim the space."
                )
            }
        }
        permissionGate = PermissionGate(this, prefs)
        aliasManager = AliasManager(this, catalog, prefs)
        supervisor = ContainerSupervisor(this)
        hardwareProbe = supervisor.hardwareProbe
        synthGenerator = SynthProcGenerator(this)
        rootfsManager = RootfsManager(
            this, catalog, prefs, resolver, supervisor, synthGenerator, aliasManager
        )
        autoHealEngine = AutoHealEngine(this, supervisor, prefs, rootfsManager, synthGenerator)
        forensicsRunner = RenderForensicsRunner(this, supervisor, prefs, synthGenerator)

        setupShellRecycler()
        setupNavControls()
        setupShellControls()
        setupHardwareControls()
        applyOrientationChrome()

        DistroStateHub.observeLive(this, this, pollIntervalMs = 1500L) { snap ->
            latestSnapshot = snap
            // Avoid stealing IME focus if user is typing in Settings path EditTexts
            if (activeTab == NavTab.SETTINGS && currentFocus is EditText) return@observeLive
            refreshAllUi()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (drawerOpen) {
                    setDrawerOpen(false)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        // Prefetch the uproot engine role on a background coroutine: the Settings pane
        // render calls detectUprootRole synchronously, and the first call forks
        // `uproot --help` and waits up to 1.5s — previously ON the UI thread.
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { supervisor.detectUprootRole() }
        }

        handleLaunchExtras(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchExtras(intent)
        refreshAllUi()
    }

    private fun handleLaunchExtras(launchIntent: Intent?) {
        val src = launchIntent ?: return
        src.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID)?.takeIf { it.isNotBlank() }?.let { id ->
            prefs.updateGlobalSettings { it.copy(activeDistroId = id) }
        }

        val requestedTab = src.getStringExtra(EntropicContracts.EXTRA_START_TAB)?.uppercase()
        val readiness = permissionGate.evaluate()
        when {
            requestedTab == "SETTINGS" -> switchTab(NavTab.SETTINGS)
            requestedTab == "HARDWARE" -> switchTab(NavTab.HARDWARE)
            requestedTab == "SHELL" -> switchTab(NavTab.SHELL)
            requestedTab == "PERMISSIONS" -> switchTab(NavTab.PERMISSIONS)
            requestedTab == "DISTROS" -> switchTab(NavTab.DISTROS)
            // F10: an explicit recovery request outranks the permission redirect — the
            // trampoline sets EXTRA_OPEN_RECOVERY when a deployed rootfs needs checking,
            // and the not-yet-granted arm used to swallow that routing completely.
            src.getBooleanExtra(EntropicContracts.EXTRA_OPEN_RECOVERY, false) -> {
                switchTab(NavTab.HARDWARE)
                appendShellLine("[RECOVERY] System needs checking before opening.")
            }
            !readiness.allRequiredGranted -> switchTab(NavTab.PERMISSIONS)
            else -> switchTab(NavTab.DISTROS)
        }

        val autoForensicsId = src.getStringExtra(EXTRA_RUN_FORENSICS_DISTRO)
        if (!autoForensicsId.isNullOrBlank()) {
            src.removeExtra(EXTRA_RUN_FORENSICS_DISTRO)
            catalog.findById(autoForensicsId)?.let { def ->
                forensicsTargetDistroId = def.id
                rootConsole.post { runSelfHealForensics(def) }
            }
        }

        val applyGuiTier = src.getStringExtra(EXTRA_APPLY_GUI_TIER)
        if (!applyGuiTier.isNullOrBlank()) {
            src.removeExtra(EXTRA_APPLY_GUI_TIER)
            val targetId = src.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID)
                ?.takeIf { it.isNotBlank() }
                ?: globalSettingsCached().activeDistroId
            val targetDef = catalog.findById(targetId)
            val tier = GuiTier.fromWire(applyGuiTier)
            if (targetDef != null) {
                rootConsole.post { applyGuiTierForDistro(targetDef, tier) }
            }
        }

        val openAdapterMode = src.getStringExtra(EXTRA_OPEN_ADAPTER_BUILDER)
        if (!openAdapterMode.isNullOrBlank()) {
            src.removeExtra(EXTRA_OPEN_ADAPTER_BUILDER)
            firstLaunchAdapterPrompted = true
            val targetId = src.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID)
                ?.takeIf { it.isNotBlank() }
                ?: globalSettingsCached().activeDistroId
            val targetDef = catalog.findById(targetId)
                ?: catalog.allDistros().firstOrNull { def ->
                    val c = prefs.getDistroConfig(def.id, def.defaultDe)
                    c.isDeployed && EntropicContracts.isDistroFilesystemReady(this, def.id)
                }
            if (targetDef != null) {
                rootConsole.post {
                    if (openAdapterMode.equals("advanced", ignoreCase = true)) {
                        openAdvancedAdapterBuilder(targetDef)
                    } else {
                        openQuickAdapterBuilder(targetDef, buildMode = openAdapterMode.lowercase(Locale.US))
                    }
                }
            }
        }
    }

    private fun bindViews() {
        rootConsole = findViewById(R.id.rootConsole)
        topTelemetryBar = findViewById(R.id.topTelemetryBar)
        btnRailToggle = findViewById(R.id.btnRailToggle)
        btnRailToggle.setImageResource(android.R.drawable.ic_menu_revert)
        btnRailToggle.contentDescription = "Back to Landing"
        tvTelemetryStatus = findViewById(R.id.tvTelemetryStatus)
        btnStopActiveSession = findViewById(R.id.btnStopActiveSession)

        // Mount desktop Live Systems Quick-Dropdown + optional EntropicUI Home chip in workstation titlebar
        val quickHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val stopIdx = topTelemetryBar.indexOfChild(btnStopActiveSession).coerceAtLeast(0)
        topTelemetryBar.addView(
            quickHost,
            stopIdx,
            LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
        )
        topQuickControlsHost = quickHost

        navIconRail = findViewById(R.id.navIconRail)
        navRailDivider = findViewById(R.id.navRailDivider)
        btnRailPermissions = findViewById(R.id.btnRailPermissions)
        btnRailDistros = findViewById(R.id.btnRailDistros)
        btnRailShell = findViewById(R.id.btnRailShell)
        btnRailHardware = findViewById(R.id.btnRailHardware)
        btnRailSettings = findViewById(R.id.btnRailSettings)
        ivRailPermissions = findViewById(R.id.ivRailPermissions)
        ivRailDistros = findViewById(R.id.ivRailDistros)
        ivRailShell = findViewById(R.id.ivRailShell)
        ivRailHardware = findViewById(R.id.ivRailHardware)
        ivRailSettings = findViewById(R.id.ivRailSettings)
        tvRailPermissions = findViewById(R.id.tvRailPermissions)
        tvRailDistros = findViewById(R.id.tvRailDistros)
        tvRailShell = findViewById(R.id.tvRailShell)
        tvRailHardware = findViewById(R.id.tvRailHardware)
        tvRailSettings = findViewById(R.id.tvRailSettings)
        viewGateLed = findViewById(R.id.viewGateLed)
        tvGateMini = findViewById(R.id.tvGateMini)
        tvSidebarAdapterMeta = findViewById(R.id.tvSidebarAdapterMeta)
        tvActiveSection = findViewById(R.id.tvActiveSection)

        navBottomDivider = findViewById(R.id.navBottomDivider)
        navBottomBar = findViewById(R.id.navBottomBar)

        drawerScrim = findViewById(R.id.drawerScrim)
        navOverlayDrawer = findViewById(R.id.navOverlayDrawer)
        btnDrawerClose = findViewById(R.id.btnDrawerClose)
        btnDrawerPermissions = findViewById(R.id.btnDrawerPermissions)
        btnDrawerDistros = findViewById(R.id.btnDrawerDistros)
        btnDrawerShell = findViewById(R.id.btnDrawerShell)
        btnDrawerHardware = findViewById(R.id.btnDrawerHardware)
        btnDrawerSettings = findViewById(R.id.btnDrawerSettings)
        tvReadinessBadge = findViewById(R.id.tvReadinessBadge)

        panePermissions = findViewById(R.id.panePermissions)
        containerPermissions = findViewById(R.id.containerPermissions)
        paneDistros = findViewById(R.id.paneDistros)
        containerDistros = findViewById(R.id.containerDistros)
        paneShell = findViewById(R.id.paneShell)
        tvShellStage = findViewById(R.id.tvShellStage)
        btnFilterAll = findViewById(R.id.btnFilterAll)
        btnFilterWarn = findViewById(R.id.btnFilterWarn)
        btnFilterErr = findViewById(R.id.btnFilterErr)
        btnClearLog = findViewById(R.id.btnClearLog)
        btnExportLog = findViewById(R.id.btnExportLog)
        pbDeployStage = findViewById(R.id.pbDeployStage)
        rvShellLogs = findViewById(R.id.rvShellLogs)
        etRecoveryCmd = findViewById(R.id.etRecoveryCmd)
        btnRunRecoveryCmd = findViewById(R.id.btnRunRecoveryCmd)
        paneHardware = findViewById(R.id.paneHardware)
        tvHardwareReport = findViewById(R.id.tvHardwareReport)
        btnRefreshHardware = findViewById(R.id.btnRefreshHardware)
        btnLoadSessionLog = findViewById(R.id.btnLoadSessionLog)
        paneSettings = findViewById(R.id.paneSettings)
        containerSettings = findViewById(R.id.containerSettings)
    }

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(rootConsole) { view, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val bottomInset = maxOf(sysBars.bottom, imeBottom)
            val land = isLandscape()
            val barPadH = dp(8)
            val barPadV = if (land) dp(3) else dp(6)

            topTelemetryBar.setPaddingRelative(
                barPadH + sysBars.left,
                barPadV + sysBars.top,
                barPadH + sysBars.right,
                barPadV
            )
            view.setPadding(0, 0, 0, bottomInset)
            insets
        }
        ViewCompat.requestApplyInsets(rootConsole)
    }

    override fun onResume() {
        super.onResume()
        if (!sessionReceiverRegistered) {
            runCatching {
                val filter = IntentFilter().apply {
                    addAction(EntropicContracts.ACTION_SESSION_STATE_CHANGED)
                    addAction(EntropicContracts.ACTION_SELF_HEAL_EVENT)
                }
                ContextCompat.registerReceiver(
                    this,
                    sessionStateReceiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                sessionReceiverRegistered = true
            }
        }
        if (globalSettingsCached().pendingAliasSync && !EntropicContracts.isSessionLive(this)) {
            aliasManager.syncAllAliases()
        }
        if (!deployInProgress) {
            // Failed deploys keep .staging around "for recovery"; sweep orphaned staging trees
            // for distros with no deploy in flight so one abandoned 3-5 GB attempt can no longer
            // permanently occupy the space the next deploy needs.
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                rootfsManager.reclaimOrphanStagingDirs()
            }
        }
        checkCrashTombstone()
        applyOrientationChrome()
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            DistroStateHub.refreshNow(this@ConsoleActivity)
        }
        refreshAllUi()
        maybePromptFirstLaunchAdapterSetup()
    }

    override fun onPause() {
        SystemsQuickSwitcher.dismiss()
        if (sessionReceiverRegistered) {
            runCatching { unregisterReceiver(sessionStateReceiver) }
            sessionReceiverRegistered = false
        }
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientationChrome()
        // R7-9: same guard as the poll/receiver paths — a rotation mid-typing must not
        // rebuild the Settings pane and wipe the focused EditText.
        if (activeTab == NavTab.SETTINGS && currentFocus is EditText) return
        refreshAllUi()
    }

    // R7-14: a UI-process death (LMKD killing the :manager/:display process while the
    // :session FGS stays alive) previously dropped activeTab, catalogFilter, the expanded
    // Settings sections, expanded permission cards, and showTechDetails on the floor; the
    // user returned via Recents to a fully-reset Console. Save/restore them all.
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("savedTab", activeTab.name)
        outState.putBoolean("savedShowTechDetails", showTechDetails)
        outState.putStringArrayList("savedSettingsSections", ArrayList(expandedSettingsSections))
        outState.putStringArrayList("savedPermissionIds", ArrayList(expandedPermissionIds.map { it.name }))
        outState.putString("savedInstallFilter", catalogFilter.installFilter.name)
        outState.putString("savedInitFilter", catalogFilter.initFilter.name)
        outState.putString("savedGuiFilter", catalogFilter.guiFilter.name)
        outState.putString("savedFamilyFilter", catalogFilter.familyFilter.name)
        outState.putString("savedStabilityFilter", catalogFilter.stabilityFilter.name)
        outState.putBoolean("savedWaylandOnly", catalogFilter.waylandOnly)
        outState.putString("savedSortMode", catalogFilter.sortMode.name)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        savedInstanceState.getString("savedTab")?.let { name ->
            NavTab.entries.firstOrNull { it.name == name }?.let { activeTab = it }
        }
        showTechDetails = savedInstanceState.getBoolean("savedShowTechDetails", showTechDetails)
        savedInstanceState.getStringArrayList("savedSettingsSections")?.let { list ->
            expandedSettingsSections.clear()
            expandedSettingsSections.addAll(list)
        }
        savedInstanceState.getStringArrayList("savedPermissionIds")?.let { list ->
            val ids = list.mapNotNull { name ->
                com.entropic.linux.deploy.PermissionGateId.entries.firstOrNull { it.name == name }
            }
            expandedPermissionIds.clear()
            expandedPermissionIds.addAll(ids)
        }
        catalogFilter = com.entropic.linux.data.DistroCatalogFilterState(
            installFilter = savedInstanceState.getString("savedInstallFilter")
                ?.let { n -> com.entropic.linux.data.InstallFilter.entries.firstOrNull { it.name == n } }
                ?: catalogFilter.installFilter,
            initFilter = savedInstanceState.getString("savedInitFilter")
                ?.let { n -> com.entropic.linux.data.InitFilter.entries.firstOrNull { it.name == n } }
                ?: catalogFilter.initFilter,
            guiFilter = savedInstanceState.getString("savedGuiFilter")
                ?.let { n -> com.entropic.linux.data.GuiFilter.entries.firstOrNull { it.name == n } }
                ?: catalogFilter.guiFilter,
            familyFilter = savedInstanceState.getString("savedFamilyFilter")
                ?.let { n -> com.entropic.linux.data.FamilyFilter.entries.firstOrNull { it.name == n } }
                ?: catalogFilter.familyFilter,
            stabilityFilter = savedInstanceState.getString("savedStabilityFilter")
                ?.let { n -> com.entropic.linux.data.StabilityFilter.entries.firstOrNull { it.name == n } }
                ?: catalogFilter.stabilityFilter,
            waylandOnly = savedInstanceState.getBoolean("savedWaylandOnly", catalogFilter.waylandOnly),
            sortMode = savedInstanceState.getString("savedSortMode")
                ?.let { n -> com.entropic.linux.data.CatalogSortMode.entries.firstOrNull { it.name == n } }
                ?: catalogFilter.sortMode
        )
    }

    // Tracked dialogs: a backgrounded-then-destroyed activity leaked every open
    // AlertDialog window (and posted runnables could .show() on a finishing activity ->
    // BadTokenException). All tracked dialogs are dismissed in onDestroy.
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
        // F7: release the held modal's window before the activity goes away —
        // activeConsoleAlert otherwise leaks its Window on every destroy.
        runCatching { activeConsoleAlert?.dismiss() }
        activeConsoleAlert = null
        super.onDestroy()
    }

    private fun isLandscape(): Boolean =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
            resources.configuration.screenWidthDp >= 600

    private fun desktopColumnCount(): Int {
        val wDp = resources.configuration.screenWidthDp
        return when {
            wDp >= 1120 -> 3
            isLandscape() -> 2
            else -> 1
        }
    }

    private fun renderSharedBottomNav() {
        val activeSlot = when (activeTab) {
            NavTab.PERMISSIONS -> com.entropic.linux.ui.datum.EntropicNavSlot.SETUP
            NavTab.DISTROS -> com.entropic.linux.ui.datum.EntropicNavSlot.SYSTEMS
            NavTab.SHELL -> com.entropic.linux.ui.datum.EntropicNavSlot.TERMINAL
            NavTab.HARDWARE -> com.entropic.linux.ui.datum.EntropicNavSlot.CHECK
            NavTab.SETTINGS -> com.entropic.linux.ui.datum.EntropicNavSlot.SETTINGS
        }
        navBottomBar.setPadding(0, 0, 0, 0)
        val lp = navBottomBar.layoutParams
        val targetH = dp(com.entropic.linux.ui.datum.EntropicNavBar.BAR_HEIGHT_DP)
        if (lp != null && lp.height != targetH) {
            lp.height = targetH
            navBottomBar.layoutParams = lp
        }
        navBottomBar.removeAllViews()
        navBottomBar.addView(
            com.entropic.linux.ui.datum.EntropicNavBar.build(
                context = this,
                activeSlot = activeSlot,
                isHomeScreen = false
            ) { slot ->
                when (slot) {
                    com.entropic.linux.ui.datum.EntropicNavSlot.HOME -> finish()
                    com.entropic.linux.ui.datum.EntropicNavSlot.SETUP -> switchTab(NavTab.PERMISSIONS)
                    com.entropic.linux.ui.datum.EntropicNavSlot.SYSTEMS -> switchTab(NavTab.DISTROS)
                    com.entropic.linux.ui.datum.EntropicNavSlot.TERMINAL -> switchTab(NavTab.SHELL)
                    com.entropic.linux.ui.datum.EntropicNavSlot.CHECK -> switchTab(NavTab.HARDWARE)
                    com.entropic.linux.ui.datum.EntropicNavSlot.SETTINGS -> switchTab(NavTab.SETTINGS)
                }
            }
        )
    }

    private fun applyOrientationChrome() {
        val desktopMode = isLandscape()
        topTelemetryBar.minimumHeight = dp(40)
        // Enforce identical 6-slot icon+text bottom strip across BOTH portrait and landscape
        navIconRail.visibility = View.GONE
        navRailDivider.visibility = View.GONE
        navBottomBar.visibility = View.VISIBLE
        navBottomDivider.visibility = View.GONE
        renderSharedBottomNav()

        // Desktop Casting breathing room: center content inside a calm workstation measure (<=1080dp) on wide displays
        val screenDp = resources.configuration.screenWidthDp
        val contentAvailDp = screenDp
        val maxMeasureDp = 1080
        val extraSideDp = ((contentAvailDp - maxMeasureDp) / 2).coerceAtLeast(0)
        val padH = dp((if (desktopMode) 28 else 14) + extraSideDp)
        val padV = dp(if (desktopMode) 20 else 14)
        listOf(panePermissions, paneDistros, paneHardware, paneSettings).forEach { pane ->
            pane.setPadding(padH, padV, padH, padV + dp(12))
        }
        paneShell.setPadding(dp(if (desktopMode) 22 else 10) + dp(extraSideDp), dp(12), dp(if (desktopMode) 22 else 10) + dp(extraSideDp), dp(10))
        ViewCompat.requestApplyInsets(rootConsole)
    }

    private fun addResponsiveCards(container: LinearLayout, cards: List<View>) {
        val cols = desktopColumnCount()
        if (cols <= 1 || cards.size <= 1) {
            cards.forEach { container.addView(it) }
            return
        }
        var i = 0
        while (i < cards.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            for (c in 0 until cols) {
                val idx = i + c
                if (idx < cards.size) {
                    val card = cards[idx]
                    val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        bottomMargin = dp(12)
                        if (c < cols - 1) marginEnd = dp(12)
                    }
                    row.addView(card, lp)
                } else {
                    row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply {
                        if (c < cols - 1) marginEnd = dp(12)
                    })
                }
            }
            container.addView(row)
            i += cols
        }
    }

    private fun setupShellRecycler() {
        rvShellLogs.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        rvShellLogs.adapter = shellAdapter
    }

    private fun setupNavControls() {
        btnRailToggle.setOnClickListener {
            if (drawerOpen) {
                setDrawerOpen(false)
            } else {
                startActivity(Intent(this, com.entropic.linux.ui.landing.LandingActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                })
                finish()
            }
        }
        btnDrawerClose.setOnClickListener { setDrawerOpen(false) }
        drawerScrim.setOnClickListener { setDrawerOpen(false) }

        btnRailPermissions.setOnClickListener { switchTab(NavTab.PERMISSIONS) }
        viewGateLed.setOnClickListener { switchTab(NavTab.PERMISSIONS) }
        tvGateMini.setOnClickListener { switchTab(NavTab.PERMISSIONS) }
        btnRailDistros.setOnClickListener { switchTab(NavTab.DISTROS) }
        btnRailShell.setOnClickListener { switchTab(NavTab.SHELL) }
        btnRailHardware.setOnClickListener { switchTab(NavTab.HARDWARE) }
        btnRailSettings.setOnClickListener { switchTab(NavTab.SETTINGS) }


        btnDrawerPermissions.setOnClickListener { switchTab(NavTab.PERMISSIONS); setDrawerOpen(false) }
        btnDrawerDistros.setOnClickListener { switchTab(NavTab.DISTROS); setDrawerOpen(false) }
        btnDrawerShell.setOnClickListener { switchTab(NavTab.SHELL); setDrawerOpen(false) }
        btnDrawerHardware.setOnClickListener { switchTab(NavTab.HARDWARE); setDrawerOpen(false) }
        btnDrawerSettings.setOnClickListener { switchTab(NavTab.SETTINGS); setDrawerOpen(false) }

        btnStopActiveSession.text = "Shutdown"
        btnStopActiveSession.setOnClickListener {
            // R14 (audit F-18/UI-2): confirm + always attach the target id. This lane was
            // an id-less, unconfirmed one-tap: after a suspend detached the node, the
            // service's id-less fallback ran shutdownAllNodes() and discarded unsaved
            // work in EVERY suspended hydrant — the exact R7-13 invariant this dialog
            // exists to enforce.
            val targetId = latestSnapshot.liveHydrants
                .firstOrNull { it.distroId == globalSettingsCached().activeDistroId }?.distroId
                ?: latestSnapshot.liveHydrants.firstOrNull()?.distroId
            confirmShutdownFromConsole("Shut Down Linux") { sendGracefulShutdownFromConsole(targetId) }
        }
        val stopIdx = topTelemetryBar.indexOfChild(btnStopActiveSession).coerceAtLeast(0)
        val pBtn = makeActionButton("Pause", BtnTone.OUTLINED) { togglePauseFromConsole() }.apply {
            minHeight = dp(32)
            minimumHeight = dp(32)
            textSize = 11.5f
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
        }
        topTelemetryBar.addView(pBtn, stopIdx)
        btnPauseActiveSession = pBtn
    }

    private fun setDrawerOpen(open: Boolean) {
        drawerOpen = open
        val vis = if (open) View.VISIBLE else View.GONE
        drawerScrim.visibility = vis
        navOverlayDrawer.visibility = vis
    }

    private fun updateNavSelectionHighlight() {
        val railTriples = listOf(
            Triple(NavTab.PERMISSIONS, btnRailPermissions, ivRailPermissions to tvRailPermissions),
            Triple(NavTab.DISTROS, btnRailDistros, ivRailDistros to tvRailDistros),
            Triple(NavTab.SHELL, btnRailShell, ivRailShell to tvRailShell),
            Triple(NavTab.HARDWARE, btnRailHardware, ivRailHardware to tvRailHardware),
            Triple(NavTab.SETTINGS, btnRailSettings, ivRailSettings to tvRailSettings)
        )
        val cyan = ContextCompat.getColor(this, R.color.entropic_cyan)
        val muted = ContextCompat.getColor(this, R.color.entropic_text_secondary)
        val primaryTxt = ContextCompat.getColor(this, R.color.entropic_text_primary)
        val cyanDim = ContextCompat.getColor(this, R.color.entropic_cyan_dim)

        tvActiveSection.text = when (activeTab) {
            NavTab.PERMISSIONS -> "/ Setup"
            NavTab.DISTROS -> "/ Systems"
            NavTab.SHELL -> "/ Terminal"
            NavTab.HARDWARE -> "/ System Check"
            NavTab.SETTINGS -> "/ Settings"
        }

        for ((tab, row, iconAndLabel) in railTriples) {
            val selected = (tab == activeTab)
            row.setBackgroundResource(if (selected) R.drawable.bg_rail_active else 0)
            iconAndLabel.first.imageTintList = ColorStateList.valueOf(if (selected) cyan else muted)
            iconAndLabel.second.setTextColor(if (selected) cyan else primaryTxt)
            iconAndLabel.second.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }

        val drawerPairs = listOf(
            NavTab.PERMISSIONS to btnDrawerPermissions,
            NavTab.DISTROS to btnDrawerDistros,
            NavTab.SHELL to btnDrawerShell,
            NavTab.HARDWARE to btnDrawerHardware,
            NavTab.SETTINGS to btnDrawerSettings
        )
        for ((tab, btn) in drawerPairs) {
            val selected = (tab == activeTab)
            btn.backgroundTintList = ColorStateList.valueOf(if (selected) cyanDim else Color.TRANSPARENT)
            btn.setTextColor(if (selected) cyan else ContextCompat.getColor(this, R.color.entropic_text_primary))
            btn.iconTint = ColorStateList.valueOf(if (selected) cyan else muted)
        }

        renderSharedBottomNav()
    }

    private fun setupShellControls() {
        btnFilterAll.setOnClickListener { shellAdapter.setFilter(LogFilter.ALL) }
        btnFilterWarn.setOnClickListener { shellAdapter.setFilter(LogFilter.WARN_AND_ERR) }
        btnFilterErr.setOnClickListener { shellAdapter.setFilter(LogFilter.ERR_ONLY) }
        btnClearLog.setOnClickListener { shellAdapter.clear() }

        btnExportLog.setOnClickListener {
            // dumpPlainText() iterates the Main-confined adapter: snapshot it ON MAIN
            // (iterating it on IO raced appendShellLine -> ConcurrentModificationException),
            // then only the file write happens on IO.
            val text = shellAdapter.dumpPlainText()
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val targetDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val file = File(targetDir, "entropic-log-${System.currentTimeMillis()}.txt")
                runCatching {
                    file.writeText(text)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        Toast.makeText(this@ConsoleActivity, "Saved to Downloads/${file.name}", Toast.LENGTH_LONG).show()
                    }
                }.onFailure { err ->
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        Toast.makeText(this@ConsoleActivity, "Could not save log: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        btnRunRecoveryCmd.setOnClickListener {
            val cmd = etRecoveryCmd.text?.toString()?.trim().orEmpty()
            if (cmd.isBlank()) return@setOnClickListener
            etRecoveryCmd.setText("")
            runInteractiveDiagnosticCommand(cmd)
        }
    }

    private fun setupHardwareControls() {
        btnRefreshHardware.setOnClickListener { renderHardwarePane() }
        btnLoadSessionLog.setOnClickListener {
            val logFile = File(EntropicContracts.logsDir(this), EntropicContracts.FILE_SESSION_LOG)
            switchTab(NavTab.SHELL)
            if (!logFile.isFile) {
                appendShellLine("[INFO] No desktop session has run yet.")
            } else {
                lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val tail = readLogTail(logFile, 120)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        // Header + tail land together: the old split (header sync, tail
                        // async) let live deploy lines interleave between them.
                        appendShellLine("--- Recent Session Log ---")
                        tail.forEach { appendShellLine(it) }
                        appendShellLine("--- End Session Log ---")
                    }
                }
            }
        }
    }

    private fun switchTab(tab: NavTab) {
        activeTab = tab
        panePermissions.visibility = if (tab == NavTab.PERMISSIONS) View.VISIBLE else View.GONE
        paneDistros.visibility = if (tab == NavTab.DISTROS) View.VISIBLE else View.GONE
        paneShell.visibility = if (tab == NavTab.SHELL) View.VISIBLE else View.GONE
        paneHardware.visibility = if (tab == NavTab.HARDWARE) View.VISIBLE else View.GONE
        paneSettings.visibility = if (tab == NavTab.SETTINGS) View.VISIBLE else View.GONE
        updateNavSelectionHighlight()
        refreshAllUi()
    }

    private fun activeDistroDef(): DistroDefinition {
        val activeId = globalSettingsCached().activeDistroId
        return catalog.findById(activeId) ?: catalog.allDistros().first()
    }

    private fun renderTopQuickControls() {
        val host = topQuickControlsHost ?: return
        val snap = latestSnapshot
        val installedCount = if (snap.revision > 0L) {
            snap.installedIds.size
        } else {
            catalog.allDistros().count { def ->
                val c = prefs.getDistroConfig(def.id, def.defaultDe)
                c.isDeployed && EntropicContracts.isDistroFilesystemReady(this, def.id)
            }
        }
        val liveCount = snap.liveHydrants.count {
            it.phase != EntropicSessionService.PHASE_STOPPED && it.phase != EntropicSessionService.PHASE_PAUSED
        }
        // R7-11 (F18): the systems chip was rebuilt on every 1.5 s tick without a diff.
        // Its visible state is exactly (installedCount, liveCount) — rebuild only when
        // that pair changes; the dropdown payload is read fresh at click time below.
        if (lastSysChipInstalled == installedCount && lastSysChipLive == liveCount) return
        lastSysChipInstalled = installedCount
        lastSysChipLive = liveCount
        host.removeAllViews()
        val sysChip = SystemsQuickSwitcher.createSystemsChip(this, installedCount, liveCount) { anchor ->
            SystemsQuickSwitcher.showDropdown(
                activity = this,
                anchor = anchor,
                catalog = catalog,
                prefs = prefs,
                liveHydrants = latestSnapshot.liveHydrants,
                currentDistroId = globalSettingsCached().activeDistroId,
                onLaunch = { id, safe2d ->
                    catalog.findById(id)?.let { def ->
                        val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
                        // R14 (audit UI-7): safe2d now forces the proven proot engine and
                        // DESKTOP mode like every dedicated Safe-2D lane — the old lane
                        // kept the cfg engine, so a uProot-configured distro launched its
                        // "safe 2D" session on the fast engine (not what "safe" promises).
                        if (safe2d) {
                            launchDistro(def, safeGraphics = true, forceProot = true, mode = LaunchMode.DESKTOP)
                        } else {
                            launchDistro(def, safeGraphics = false, forceProot = false, mode = cfg.launchMode)
                        }
                    }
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
                onOpenManage = { id ->
                    if (!id.isNullOrBlank()) {
                        prefs.updateGlobalSettings { it.copy(activeDistroId = id) }
                    }
                    switchTab(NavTab.DISTROS)
                }
            )
        }
        host.addView(sysChip)

        if (EntropicUiCompanion.isInstalled(this)) {
            val homeChip = SystemsQuickSwitcher.createEntropicHomeChip(this) {
                if (!EntropicUiCompanion.openEntropicUiDesktop(this)) {
                    Toast.makeText(this, "Unable to open EntropicUI", Toast.LENGTH_SHORT).show()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(6) }
            }
            host.addView(homeChip)
        }
    }

    // F8a: refreshAllUi() fires on every DistroStateHub poll and used to run two full
    // hardware probes per tick (one direct, one buried inside PermissionGate.evaluate()).
    // Serve render ticks from a short-TTL cache and refresh it off the main thread.
    @Volatile private var cachedCaps: DeviceCaps? = null
    @Volatile private var cachedCapsAtMs: Long = 0L
    @Volatile private var capsRefreshInFlight: Boolean = false

    /**
     * Per-tick render caches: the 1.5s refreshAllUi poll previously re-read and re-parsed
     * adapter/chamber/global-settings JSON and re-decoded every custom icon on the UI thread
     * each tick. Each cached value is keyed to its backing file's (mtime*31+length) stamp so
     * any writer (this process or :session) invalidates it immediately.
     */
    private val renderFileStampCache = HashMap<String, Pair<Long, Any?>>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> cachedByFileStamp(key: String, file: File?, loader: () -> T): T {
        val stamp = if (file != null && file.isFile) {
            // (mtime, length) packed as one long: the previous mtime*31+length arithmetic
            // could alias distinct states (same-ms write with equal length, or 1ms+31B).
            runCatching { (file.lastModified() shl 32) or (file.length() and 0xFFFFFFFFL) }.getOrDefault(0L)
        } else 0L
        val cached = renderFileStampCache[key]
        if (cached != null && cached.first == stamp) return cached.second as T
        val fresh = loader()
        renderFileStampCache[key] = stamp to fresh
        return fresh
    }

    /** Stamp-cached global settings: a stat call per tick instead of a locked cross-process file read. */
    private fun globalSettingsCached(): GlobalSettings =
        cachedByFileStamp(
            "global:settings",
            File(EntropicContracts.configDir(this), EntropicContracts.FILE_STATE_JSON)
        ) { prefs.getGlobalSettings() }

    /** Bounded tail read (last [maxBytes] window) — never materializes a multi-MB log in memory. */
    private fun readLogTail(file: File, maxLines: Int): List<String> {
        if (!file.isFile) return emptyList()
        return runCatching {
            java.io.RandomAccessFile(file, "r").use { raf ->
                val window = 256L * 1024L
                val len = raf.length()
                val start = if (len > window) len - window else 0L
                raf.seek(start)
                val buf = ByteArray((len - start).toInt())
                raf.readFully(buf)
                val text = String(buf, Charsets.UTF_8)
                text.split('\n').filter { it.isNotBlank() }.takeLast(maxLines)
            }
        }.getOrDefault(emptyList())
    }

    private fun currentCaps(): DeviceCaps {
        val now = android.os.SystemClock.elapsedRealtime()
        val cached = cachedCaps
        if (cached == null) {
            // First frame has nothing to serve yet — pay one synchronous probe, then keep warm.
            val fresh = hardwareProbe.probe()
            cachedCaps = fresh
            cachedCapsAtMs = now
            return fresh
        }
        if (now - cachedCapsAtMs >= CAPS_CACHE_TTL_MS && !capsRefreshInFlight) {
            capsRefreshInFlight = true
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { hardwareProbe.probe() }.onSuccess { fresh ->
                    cachedCaps = fresh
                    cachedCapsAtMs = android.os.SystemClock.elapsedRealtime()
                }
                capsRefreshInFlight = false
            }
        }
        return cached
    }

    private fun refreshAllUi() {
        val caps = currentCaps()
        val readiness = permissionGate.evaluate(caps)
        val sessionRunning = EntropicContracts.isSessionLive(this)
        val sessionPhase = if (sessionRunning) EntropicContracts.readSessionPhase(this) else EntropicSessionService.PHASE_STOPPED
        val showControls = sessionRunning && sessionPhase != EntropicSessionService.PHASE_STOPPED
        btnStopActiveSession.visibility = if (showControls) View.VISIBLE else View.GONE
        btnPauseActiveSession?.visibility = if (showControls) View.VISIBLE else View.GONE
        btnPauseActiveSession?.text = if (sessionPhase == EntropicSessionService.PHASE_PAUSED) "Continue" else "Suspend"
        renderTopQuickControls()

        val gateOk = readiness.allRequiredGranted && caps.canDeploy
        val gateColor = ContextCompat.getColor(
            this,
            if (gateOk) R.color.entropic_emerald else R.color.entropic_amber
        )
        tvReadinessBadge.text = when {
            !caps.canDeploy -> "Hardware limit"
            readiness.allRequiredGranted -> "Setup: Complete"
            else -> "Setup: ${readiness.missingRequiredCount} left"
        }
        tvReadinessBadge.setTextColor(gateColor)
        viewGateLed.backgroundTintList = ColorStateList.valueOf(gateColor)
        tvGateMini.text = when {
            !caps.canDeploy -> "HW"
            readiness.allRequiredGranted -> "OK"
            else -> "${readiness.missingRequiredCount}M"
        }
        tvGateMini.setTextColor(gateColor)
        btnRailPermissions.visibility = View.VISIBLE
        btnDrawerPermissions.visibility = View.VISIBLE

        val gpuBrief = when {
            caps.kgslRw -> "Adreno GPU"
            caps.maliRw -> "Mali GPU"
            else -> "2D Mode"
        }
        val stateWord = when {
            !sessionRunning -> "Ready"
            sessionPhase == EntropicSessionService.PHASE_PAUSED -> "Paused"
            sessionPhase == EntropicSessionService.PHASE_STOPPING -> "Stopping"
            sessionPhase == EntropicSessionService.PHASE_BOOTING -> "Starting"
            else -> "Running"
        }
        tvTelemetryStatus.text = "$stateWord • $gpuBrief • ${readBatteryOrSocTempC()}"
        val activeDefForMeta = activeDistroDef()
        val adapterMeta = cachedByFileStamp(
            "adapter:${activeDefForMeta.id}",
            ConduitAdapterStore.primaryFile(this, activeDefForMeta.id)
        ) { ConduitAdapterStore.loadPrimary(this, activeDefForMeta.id) }
        val chamberMeta = cachedByFileStamp(
            "chamber:${activeDefForMeta.id}",
            EliminationChamberStore.distroFile(this, activeDefForMeta.id)
        ) { EliminationChamberStore.load(this, activeDefForMeta.id) }
        tvSidebarAdapterMeta.text = when {
            adapterMeta != null && chamberMeta != null -> {
                val okDrvs = DisplayDriver.entries.count { it != DisplayDriver.AUTO && chamberMeta.isDriverSupported(it) }
                "CUBE ${adapterMeta.scorecard.percentage}% • ${okDrvs}D"
            }
            adapterMeta != null -> "CUBE ${adapterMeta.scorecard.percentage}%"
            else -> ""
        }

        when (activeTab) {
            NavTab.PERMISSIONS -> renderPermissionsPane()
            NavTab.DISTROS -> renderDistrosPane(readiness.allRequiredGranted, caps)
            NavTab.HARDWARE -> renderHardwarePane()
            NavTab.SETTINGS -> renderSettingsPane(caps)
            NavTab.SHELL -> Unit
        }
    }

    private fun renderPermissionsPane() {
        val container = containerPermissions
        container.removeAllViews()
        container.addView(sectionHeader("Phone Setup Checklist"))
        container.addView(TextView(this).apply {
            text = "Finish the required steps below once so Linux can access your files and stay running smoothly."
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_secondary))
            textSize = 12.5f
            setPadding(0, 0, 0, dp(10))
        })

        val report = permissionGate.evaluate(currentCaps())
        val permCards = mutableListOf<View>()
        for (item in report.items) {
            val card = makeCardLayout()
            val isExpanded = !item.granted || item.id in expandedPermissionIds

            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleTv = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                val badge = when {
                    item.granted -> "✓ "
                    item.required -> "• "
                    else -> "Optional: "
                }
                text = "$badge${item.title}"
                setTextColor(
                    ContextCompat.getColor(
                        context,
                        if (item.granted) R.color.entropic_emerald else R.color.entropic_amber
                    )
                )
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
            }
            headerRow.addView(titleTv)

            if (item.granted) {
                headerRow.addView(TextView(this).apply {
                    text = if (isExpanded) "▴" else "▾"
                    setTextColor(ContextCompat.getColor(context, R.color.entropic_text_muted))
                    textSize = 14f
                    setPadding(dp(8), 0, dp(2), 0)
                })
                headerRow.setOnClickListener {
                    if (item.id in expandedPermissionIds) expandedPermissionIds.remove(item.id)
                    else expandedPermissionIds.add(item.id)
                    renderPermissionsPane()
                }
            }
            card.addView(headerRow)

            if (isExpanded) {
                card.addView(TextView(this).apply {
                    text = item.rationale
                    setTextColor(ContextCompat.getColor(context, R.color.entropic_text_secondary))
                    textSize = 12.5f
                    setPadding(0, dp(6), 0, dp(10))
                })

                val actions = mutableListOf<View>()
                actions += makeActionButton(
                    item.actionLabel,
                    if (item.granted) BtnTone.OUTLINED else BtnTone.PRIMARY
                ) { handlePermissionAction(item.id) }

                if (item.supportsManualAck) {
                    actions += makeActionButton(
                        if (item.granted) "Undo" else "Done",
                        BtnTone.TONAL
                    ) {
                        prefs.updateGlobalSettings { g ->
                            if (item.id == PermissionGateId.MAGICOS_APP_LAUNCH) {
                                g.copy(magicOsBatteryAck = !item.granted)
                            } else {
                                g.copy(childProcessGuardAck = !item.granted)
                            }
                        }
                        if (!item.granted) expandedPermissionIds.remove(item.id)
                        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            DistroStateHub.refreshNow(this@ConsoleActivity)
                        }
                        refreshAllUi()
                    }
                }
                card.addView(makeScrollableButtonRow(actions))
            }
            permCards += card
        }
        addResponsiveCards(container, permCards)
    }

    private fun handlePermissionAction(id: PermissionGateId) {
        if (id == PermissionGateId.NOTIFICATIONS && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        runCatching { startActivity(permissionGate.buildSettingsIntent(id)) }
            .onFailure { Toast.makeText(this, "Could not open phone settings: ${it.message}", Toast.LENGTH_LONG).show() }
    }

    private var catalogFilter = com.entropic.linux.data.DistroCatalogFilterState()

    private fun makeFilterChip(label: String, active: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11.5f
            setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(
                ContextCompat.getColor(
                    context,
                    if (active) R.color.entropic_cyan else R.color.entropic_text_secondary
                )
            )
            val bg = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor(if (active) DatumTokens.HEX_PLATE else DatumTokens.HEX_PLATE))
                setStroke(dp(1), android.graphics.Color.parseColor(if (active) DatumTokens.HEX_SIGNAL else DatumTokens.HEX_RULE))
                cornerRadius = dp(2).toFloat()
            }
            background = bg
            setPadding(dp(10), dp(5), dp(10), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener { onClick() }
        }
    }

    private fun renderDistrosPane(gateReady: Boolean, caps: DeviceCaps) {
        if (poppingOutDistroIds.isNotEmpty()) return
        val container = containerDistros
        container.removeAllViews()

        // Running & suspended hydrants stay pinned above filter bar
        addLiveSessionBar(container)
        if (!caps.canDeploy) {
            container.addView(bannerText("Cannot install: ${caps.hardBlockReason}", R.color.entropic_crimson))
        } else if (!caps.canRunGui) {
            container.addView(bannerText("Note: ${caps.guiBlockReason}", R.color.entropic_amber))
        } else if (!gateReady) {
            container.addView(bannerText("Finish the Setup checklist first to install or open Linux.", R.color.entropic_amber))
        }

        val global = globalSettingsCached()
        val snap = latestSnapshot.takeIf { it.revision > 0L } ?: DistroStateHub.refreshNow(this)
        val installedIds = snap.installedIds
        val runningIds = snap.runningIds
        // F4: the Settings "extended systems" gate applies unconditionally — previously ANY
        // active filter chip (!catalogFilter.isDefault) widened the pool to allDistros(),
        // silently unhiding every experimental-tier distro past the gate.
        val sourcePool = if (global.showExpandableDistros) {
            catalog.allDistros()
        } else {
            catalog.visibleDistros(includeExpandable = false)
        }
        val fatHwReady = (caps.totalRamBytes / (1024L * 1024L)) >= 3800L && caps.canRunGui
        val distros = catalogFilter.apply(
            distros = sourcePool,
            fatHardwareReady = fatHwReady,
            installedIds = installedIds + snap.uninstallingIds,
            runningIds = runningIds
        )

        // Row 0: Primary Install/Live Status Toggles (All / Installed / Running) + secondary labels
        val filterStrip = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(8))
        }
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6))
        }
        val totalVisibleCount = if (global.showExpandableDistros) catalog.allDistros().size else sourcePool.size
        statusRow.addView(makeFilterChip("All ($totalVisibleCount)", catalogFilter.installFilter == com.entropic.linux.data.InstallFilter.ALL) {
            catalogFilter = catalogFilter.copy(installFilter = com.entropic.linux.data.InstallFilter.ALL)
            refreshAllUi()
        })
        statusRow.addView(makeFilterChip("Installed (${installedIds.size})", catalogFilter.installFilter == com.entropic.linux.data.InstallFilter.INSTALLED) {
            val nxt = if (catalogFilter.installFilter == com.entropic.linux.data.InstallFilter.INSTALLED) {
                com.entropic.linux.data.InstallFilter.ALL
            } else {
                com.entropic.linux.data.InstallFilter.INSTALLED
            }
            catalogFilter = catalogFilter.copy(installFilter = nxt)
            refreshAllUi()
        })
        statusRow.addView(makeFilterChip("Running (${runningIds.size})", catalogFilter.installFilter == com.entropic.linux.data.InstallFilter.RUNNING) {
            val nxt = if (catalogFilter.installFilter == com.entropic.linux.data.InstallFilter.RUNNING) {
                com.entropic.linux.data.InstallFilter.ALL
            } else {
                com.entropic.linux.data.InstallFilter.RUNNING
            }
            catalogFilter = catalogFilter.copy(installFilter = nxt)
            refreshAllUi()
        })
        filterStrip.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(statusRow)
        })

        // Row 1: Single-line horizontal multi-facet quick filter strip
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        chipRow.addView(makeFilterChip("No-systemd", catalogFilter.initFilter == com.entropic.linux.data.InitFilter.NO_SYSTEMD) {
            val nxt = if (catalogFilter.initFilter == com.entropic.linux.data.InitFilter.NO_SYSTEMD) com.entropic.linux.data.InitFilter.ALL else com.entropic.linux.data.InitFilter.NO_SYSTEMD
            catalogFilter = catalogFilter.copy(initFilter = nxt)
            refreshAllUi()
        })
        chipRow.addView(makeFilterChip("systemd", catalogFilter.initFilter == com.entropic.linux.data.InitFilter.SYSTEMD) {
            val nxt = if (catalogFilter.initFilter == com.entropic.linux.data.InitFilter.SYSTEMD) com.entropic.linux.data.InitFilter.ALL else com.entropic.linux.data.InitFilter.SYSTEMD
            catalogFilter = catalogFilter.copy(initFilter = nxt)
            refreshAllUi()
        })
        chipRow.addView(makeFilterChip("OpenRC", catalogFilter.initFilter == com.entropic.linux.data.InitFilter.OPENRC) {
            val nxt = if (catalogFilter.initFilter == com.entropic.linux.data.InitFilter.OPENRC) com.entropic.linux.data.InitFilter.ALL else com.entropic.linux.data.InitFilter.OPENRC
            catalogFilter = catalogFilter.copy(initFilter = nxt)
            refreshAllUi()
        })
        chipRow.addView(makeFilterChip("runit", catalogFilter.initFilter == com.entropic.linux.data.InitFilter.RUNIT) {
            val nxt = if (catalogFilter.initFilter == com.entropic.linux.data.InitFilter.RUNIT) com.entropic.linux.data.InitFilter.ALL else com.entropic.linux.data.InitFilter.RUNIT
            catalogFilter = catalogFilter.copy(initFilter = nxt)
            refreshAllUi()
        })
        chipRow.addView(makeFilterChip("dinit", catalogFilter.initFilter == com.entropic.linux.data.InitFilter.DINIT) {
            val nxt = if (catalogFilter.initFilter == com.entropic.linux.data.InitFilter.DINIT) com.entropic.linux.data.InitFilter.ALL else com.entropic.linux.data.InitFilter.DINIT
            catalogFilter = catalogFilter.copy(initFilter = nxt)
            refreshAllUi()
        })
        chipRow.addView(makeFilterChip("Fat + Thin", catalogFilter.guiFilter == com.entropic.linux.data.GuiFilter.FAT_READY) {
            val nxt = if (catalogFilter.guiFilter == com.entropic.linux.data.GuiFilter.FAT_READY) com.entropic.linux.data.GuiFilter.ALL else com.entropic.linux.data.GuiFilter.FAT_READY
            catalogFilter = catalogFilter.copy(guiFilter = nxt)
            refreshAllUi()
        })
        chipRow.addView(makeFilterChip("Thin Only", catalogFilter.guiFilter == com.entropic.linux.data.GuiFilter.THIN_ONLY) {
            val nxt = if (catalogFilter.guiFilter == com.entropic.linux.data.GuiFilter.THIN_ONLY) com.entropic.linux.data.GuiFilter.ALL else com.entropic.linux.data.GuiFilter.THIN_ONLY
            catalogFilter = catalogFilter.copy(guiFilter = nxt)
            refreshAllUi()
        })
        chipRow.addView(makeFilterChip("Debian/APT", catalogFilter.familyFilter == com.entropic.linux.data.FamilyFilter.DEBIAN_APT) {
            val nxt = if (catalogFilter.familyFilter == com.entropic.linux.data.FamilyFilter.DEBIAN_APT) com.entropic.linux.data.FamilyFilter.ALL else com.entropic.linux.data.FamilyFilter.DEBIAN_APT
            catalogFilter = catalogFilter.copy(familyFilter = nxt)
            refreshAllUi()
        })
        chipRow.addView(makeFilterChip("Arch", catalogFilter.familyFilter == com.entropic.linux.data.FamilyFilter.ARCH_PACMAN) {
            val nxt = if (catalogFilter.familyFilter == com.entropic.linux.data.FamilyFilter.ARCH_PACMAN) com.entropic.linux.data.FamilyFilter.ALL else com.entropic.linux.data.FamilyFilter.ARCH_PACMAN
            catalogFilter = catalogFilter.copy(familyFilter = nxt)
            refreshAllUi()
        })
        chipRow.addView(makeFilterChip("APK", catalogFilter.familyFilter == com.entropic.linux.data.FamilyFilter.ALPINE_CHIMERA_APK) {
            val nxt = if (catalogFilter.familyFilter == com.entropic.linux.data.FamilyFilter.ALPINE_CHIMERA_APK) com.entropic.linux.data.FamilyFilter.ALL else com.entropic.linux.data.FamilyFilter.ALPINE_CHIMERA_APK
            catalogFilter = catalogFilter.copy(familyFilter = nxt)
            refreshAllUi()
        })
        chipRow.addView(makeFilterChip("RPM/DNF", catalogFilter.familyFilter == com.entropic.linux.data.FamilyFilter.RPM_DNF) {
            val nxt = if (catalogFilter.familyFilter == com.entropic.linux.data.FamilyFilter.RPM_DNF) com.entropic.linux.data.FamilyFilter.ALL else com.entropic.linux.data.FamilyFilter.RPM_DNF
            catalogFilter = catalogFilter.copy(familyFilter = nxt)
            refreshAllUi()
        })
        chipRow.addView(makeFilterChip("Guaranteed", catalogFilter.stabilityFilter == com.entropic.linux.data.StabilityFilter.GUARANTEED) {
            val nxt = if (catalogFilter.stabilityFilter == com.entropic.linux.data.StabilityFilter.GUARANTEED) com.entropic.linux.data.StabilityFilter.ALL else com.entropic.linux.data.StabilityFilter.GUARANTEED
            catalogFilter = catalogFilter.copy(stabilityFilter = nxt)
            refreshAllUi()
        })
        chipRow.addView(makeFilterChip("Experimental", catalogFilter.stabilityFilter == com.entropic.linux.data.StabilityFilter.EXPERIMENTAL) {
            val nxt = if (catalogFilter.stabilityFilter == com.entropic.linux.data.StabilityFilter.EXPERIMENTAL) com.entropic.linux.data.StabilityFilter.ALL else com.entropic.linux.data.StabilityFilter.EXPERIMENTAL
            catalogFilter = catalogFilter.copy(stabilityFilter = nxt)
            refreshAllUi()
        })
        filterStrip.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
        })

        // Row 2: 1-tap Sort selector + live count + Reset pill
        val sortRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        sortRow.addView(makeFilterChip("Sort: ${catalogFilter.sortMode.label} ▾", catalogFilter.sortMode != com.entropic.linux.data.CatalogSortMode.RECOMMENDED) {
            val modes = com.entropic.linux.data.CatalogSortMode.entries.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Sort Linux Systems")
                .setSingleChoiceItems(modes.map { it.label }.toTypedArray(), modes.indexOf(catalogFilter.sortMode)) { dlg, idx ->
                    catalogFilter = catalogFilter.copy(sortMode = modes[idx])
                    dlg.dismiss()
                    refreshAllUi()
                }
                .setNegativeButton("Close", null)
                .show().also { trackDialog(it) }
        })
        sortRow.addView(TextView(this).apply {
            text = "Showing ${distros.size} of ${catalog.allDistros().size}"
            textSize = 11.5f
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_muted))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
            }
        })
        if (!catalogFilter.isDefault) {
            sortRow.addView(makeFilterChip("Reset", false) {
                catalogFilter = com.entropic.linux.data.DistroCatalogFilterState()
                refreshAllUi()
            })
        }
        filterStrip.addView(sortRow)
        container.addView(filterStrip)

        val distroCards = mutableListOf<View>()

        if (distros.isEmpty()) {
            val emptyHint = when (catalogFilter.installFilter) {
                com.entropic.linux.data.InstallFilter.INSTALLED -> "No installed Linux systems yet. Switch to All to install one."
                com.entropic.linux.data.InstallFilter.RUNNING -> "No Linux systems are currently running or suspended."
                else -> "No systems match the active filters."
            }
            container.addView(bannerText(emptyHint, R.color.entropic_text_secondary))
        }

        for (def in distros) {
            val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
            val st = snap.distros[def.id]
            val fsReady = EntropicContracts.isDistroFilesystemReady(this, def.id)
            val deployed = st?.installed ?: (cfg.isDeployed && fsReady)
            val isUninstalling = st?.uninstalling == true || DistroStateHub.isUninstalling(def.id)
            val isLiveNode = st?.isLive == true
            val isPausedNode = st?.isSuspended == true
            val activePipe = cfg.latchedPipe ?: cfg.gpuPipe

            val card = makeCardLayout().apply {
                tag = "distro_card:${def.id}"
                if (isUninstalling) {
                    alpha = 0.78f
                }
            }
            val topRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            topRow.addView(ImageView(this).apply {
                val customIcon = AliasManager.customIconFile(this@ConsoleActivity, def.id)
                val bmp = if (customIcon.isFile) cachedByFileStamp("icon:${customIcon.absolutePath}", customIcon) {
                    runCatching { BitmapFactory.decodeFile(customIcon.absolutePath) }.getOrNull()
                } else null
                if (bmp != null) setImageBitmap(bmp) else setImageResource(def.iconResId)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginEnd = dp(12) }
                setOnClickListener { if (!isUninstalling) openDistroCustomizer(def) }
            })

            val metaCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val titleRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val dotColor = when {
                isUninstalling -> DatumTokens.HEX_CAUTION
                isLiveNode && !isPausedNode -> DatumTokens.HEX_SIGNAL
                isPausedNode -> DatumTokens.HEX_CAUTION
                deployed -> DatumTokens.HEX_PROVEN
                else -> DatumTokens.HEX_RULE_ACTIVE
            }
            titleRow.addView(View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dp(1).toFloat()
                    setColor(Color.parseColor(dotColor))
                }
                layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(6) }
            })
            titleRow.addView(TextView(this).apply {
                val tierTag = if (def.stabilityTier == "guaranteed") "GUARANTEED" else "EXPERIMENTAL"
                text = "${cfg.customLabel.ifBlank { def.displayName }}  [$tierTag]"
                setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
                textSize = 14.5f
                setTypeface(null, Typeface.BOLD)
            })
            metaCol.addView(titleRow)
            metaCol.addView(TextView(this).apply {
                val guiTag = if (deployed) cfg.guiTier.wireValue.replaceFirstChar { it.uppercase() } else if (def.supportsFatGui) "Fat+Thin" else "Thin"
                val stackTag = "${def.initSystem} • ${def.pkgManager} • ${def.libc} • $guiTag"
                text = when {
                    isUninstalling -> "Uninstalling ${def.displayName}… removing rootfs & runtime state"
                    isLiveNode && !isPausedNode -> "Running • ${cfg.deFlavor.displayLabel} • ${activePipe.displayLabel} • $stackTag"
                    isPausedNode -> "Suspended • ${cfg.deFlavor.displayLabel} • ${activePipe.displayLabel} • $stackTag"
                    deployed -> "Ready • ${cfg.deFlavor.displayLabel} • ${activePipe.displayLabel} • $stackTag"
                    else -> "Not installed • ~${def.estThinRamMb}MB RAM • $stackTag"
                }
                setTextColor(
                    ContextCompat.getColor(
                        context,
                        when {
                            isUninstalling || isPausedNode -> R.color.entropic_amber
                            isLiveNode -> R.color.entropic_cyan
                            deployed -> R.color.entropic_emerald
                            def.stabilityTier != "guaranteed" -> R.color.entropic_amber
                            else -> R.color.entropic_text_secondary
                        }
                    )
                )
                textSize = 11.5f
            })
            if (isUninstalling) {
                metaCol.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    isIndeterminate = true
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(6)).apply {
                        topMargin = dp(6)
                        bottomMargin = dp(4)
                    }
                })
            }
            metaCol.addView(TextView(this).apply {
                text = def.summary
                setTextColor(ContextCompat.getColor(context, R.color.entropic_text_muted))
                textSize = 12f
                setPadding(0, dp(4), 0, dp(6))
            })

            if (cfg.lastError.isNotBlank()) {
                metaCol.addView(TextView(this).apply {
                    text = "Last issue: ${cfg.lastError}"
                    setTextColor(ContextCompat.getColor(context, R.color.entropic_crimson))
                    textSize = 12f
                    setPadding(0, 0, 0, dp(6))
                })
            }

            topRow.addView(metaCol)
            card.addView(topRow)

            val buttons = mutableListOf<View>()
            if (isUninstalling) {
                buttons += makeActionButton("Uninstalling…", BtnTone.DANGER, enabled = false) {}
            } else if (deployed) {
                val primaryLabel = when {
                    !caps.canRunGui -> "Open Browser Mode"
                    cfg.launchMode == LaunchMode.HEADLESS_WEB -> "Open Browser Mode"
                    cfg.launchMode == LaunchMode.OFFLOAD -> "Open Remote Link"
                    else -> "Open Desktop"
                }
                val targetMode = if (!caps.canRunGui) LaunchMode.HEADLESS_WEB else cfg.launchMode
                val openManage: () -> Unit = {
                    val hasSnap = rootfsManager.snapshotFileFor(def.id).isFile
                    val actions = mutableListOf<Pair<String, () -> Unit>>()
                    if (cfg.guiTier != GuiTier.ENTROPIC) {
                        actions += "Switch to Entropic Datum" to { applyGuiTierForDistro(def, GuiTier.ENTROPIC) }
                    }
                    if (cfg.guiTier != GuiTier.THIN) {
                        actions += "Switch to Thin GUI (Fast lightweight)" to { applyGuiTierForDistro(def, GuiTier.THIN) }
                    }
                    if (def.supportsFatGui) {
                        if (cfg.guiTier == GuiTier.FAT) {
                            actions += "Rebuild full Fat GUI" to { applyGuiTierForDistro(def, GuiTier.FAT) }
                        } else {
                            actions += "Switch to Fat GUI (Full native desktop)" to { applyGuiTierForDistro(def, GuiTier.FAT) }
                        }
                    }
                    actions += "Build Hardware Adapter (Quick)" to { openQuickAdapterBuilder(def, buildMode = "quick") }
                    actions += "Check & Fix" to { if (!diagInProgress) runGuidedSystemCheck(def, DiagScope.FULL_ALL) }
                    actions += "Install Work Apps" to { if (!deployInProgress) confirmInstallWorkstationSuite(def) }
                    if (caps.canRunGui) {
                        actions += "Safe 2D Mode" to { if (gateReady) launchDistro(def, safeGraphics = true, forceProot = true, mode = LaunchMode.DESKTOP) }
                    }
                    actions += "Icon & Name" to { openDistroCustomizer(def) }
                    actions += "Backup Snapshot" to { if (!deployInProgress) confirmBackupSnapshot(def) }
                    if (hasSnap) {
                        actions += "Restore Snapshot" to { if (!deployInProgress) confirmRestoreSnapshot(def) }
                    }
                    actions += "Reset to Deploy State" to { confirmResetToDeployState(def) }
                    actions += "Uninstall ${def.displayName}" to { confirmWipe(def) }
                    AlertDialog.Builder(this)
                        .setTitle(cfg.customLabel.ifBlank { def.displayName })
                        .setItems(actions.map { it.first }.toTypedArray()) { _, idx -> actions[idx].second() }
                        .setNegativeButton("Close", null)
                        .show().also { trackDialog(it) }
                }
                buttons += makeActionButton(primaryLabel, BtnTone.PRIMARY, enabled = gateReady && caps.canDeploy) {
                    launchDistro(def, safeGraphics = false, forceProot = false, mode = targetMode)
                }
                buttons += makeActionButton("Manage ▾", BtnTone.TONAL, enabled = !deployInProgress) { openManage() }
                card.setAdaptiveMenuTrigger(openManage)
            } else {
                buttons += makeActionButton(
                    if (deployInProgress) "Installing..." else "Install System",
                    BtnTone.PRIMARY,
                    enabled = gateReady && caps.canDeploy && !deployInProgress
                ) { beginGuidedDeploy(def, caps) }
                if (rootfsManager.snapshotFileFor(def.id).isFile) {
                    buttons += makeActionButton("Restore Backup", BtnTone.TONAL, enabled = gateReady && !deployInProgress) {
                        confirmRestoreSnapshot(def)
                    }
                }
            }
            card.addView(makeScrollableButtonRow(buttons))
            distroCards += card
        }
        addResponsiveCards(container, distroCards)
    }

    private fun beginGuidedDeploy(def: DistroDefinition, caps: DeviceCaps) {
        if (deployInProgress) return
        val elig = com.entropic.linux.runtime.GuiTierSelector.evaluate(caps, def)
        val fatLabel = def.fatDeLabel.ifBlank { "Beautified full desktop" }
        val tierOptions = mutableListOf<Pair<String, GuiTier>>()
        tierOptions += "Entropic Datum (on ${def.defaultDe.displayLabel}, Auto ${elig.defaultEntropicVramMb} MB VRAM)" to GuiTier.ENTROPIC
        tierOptions += "Thin GUI (Fast lightweight ${def.defaultDe.displayLabel}, Auto ${elig.defaultThinVramMb} MB VRAM)" to GuiTier.THIN
        if (elig.fatClassAEligible) {
            val classTag = if (elig.fatClassBEligible) "Class B" else "Class A safe"
            tierOptions += "Fat GUI ($fatLabel · $classTag, ~${def.estFatDiskGb} GB disk, Auto ${elig.defaultFatVramMb} MB VRAM)" to GuiTier.FAT
        }
        var selectedIdx = 0
        AlertDialog.Builder(this)
            .setTitle("Install ${def.displayName} — GUI tier")
            .setSingleChoiceItems(tierOptions.map { it.first }.toTypedArray(), 0) { _, which ->
                selectedIdx = which
            }
            .setPositiveButton("Install") { dlg, _ ->
                dlg.dismiss()
                val chosenTier = tierOptions.getOrNull(selectedIdx)?.second ?: GuiTier.ENTROPIC
                val wmSafe = (chosenTier != GuiTier.FAT) || !elig.fatClassBEligible
                prefs.updateDistroConfig(def.id, def.defaultDe) {
                    it.copy(
                        guiTier = chosenTier,
                        guiWmSafe = wmSafe,
                        vramBudgetMb = 0
                    )
                }
                if (chosenTier != GuiTier.FAT && elig.autoThinReason.isNotBlank()) {
                    appendShellLine("[GUI:GATE] ${elig.autoThinReason}")
                }
                checkStorageAndDeploy(def, caps, chosenTier)
            }
            .setNegativeButton("Cancel", null)
            .show().also { trackDialog(it) }
    }

    private var storageAuditInFlight = false

    private fun checkStorageAndDeploy(def: DistroDefinition, caps: DeviceCaps, tier: com.entropic.linux.data.GuiTier) {
        // The audit walks the whole cache/distros tree recursively and can delete gigabytes
        // in the reclaim path — it must never run on the click thread (multi-second freeze
        // / ANR exactly while the user waits mid-install). Audit off-main, then decide.
        if (storageAuditInFlight) return // double-tap guard: one audit per click cycle
        storageAuditInFlight = true
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val audit = com.entropic.linux.runtime.StorageGate.audit(this@ConsoleActivity, caps, def, tier)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                storageAuditInFlight = false
                if (isFinishing || isDestroyed) return@withContext
                if (!audit.isSufficientNow && audit.reclaimableBytes > 32L * 1024L * 1024L) {
                    showStorageDeficitDialog(def, tier, audit, caps)
                    return@withContext
                }
                if (audit.isSufficientNow) {
                    startDeployment(def)
                } else if (tier == com.entropic.linux.data.GuiTier.FAT) {
                    showFatFallbackDialog(def, caps, tier, audit)
                } else {
                    showStorageDeficitDialog(def, tier, audit, caps)
                }
            }
        }
    }

    private fun showStorageDeficitDialog(
        def: DistroDefinition,
        tier: com.entropic.linux.data.GuiTier,
        audit: com.entropic.linux.runtime.StorageAudit,
        caps: DeviceCaps
    ) {
        val b = AlertDialog.Builder(this)
            .setTitle("Free Up Storage Space")
            .setMessage(
                "${def.displayName} (${tier.shortBadge}) requires ${audit.formatGb(audit.requiredBytes)}, " +
                    "but only ${audit.formatGb(audit.freeBytes)} is free (short by ${audit.formatGb(audit.deficitBytes)}).\n\n" +
                    "Reclaimable EntropicLinux package/download caches: ${audit.formatGb(audit.reclaimableBytes)}."
            )
        if (audit.reclaimableBytes > 32L * 1024L * 1024L) {
            b.setPositiveButton("Reclaim ${audit.formatGb(audit.reclaimableBytes)} & Retry") { dlg, _ ->
                dlg.dismiss()
                // GB-scale deletion + re-audit + re-probe stay off the UI thread; only the
                // Toast and the retry decision come back to Main.
                lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val freed = com.entropic.linux.runtime.StorageGate.reclaimInternalCaches(this@ConsoleActivity)
                    val freshCaps = hardwareProbe.probe()
                    val after = com.entropic.linux.runtime.StorageGate.audit(this@ConsoleActivity, freshCaps, def, tier)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        Toast.makeText(this@ConsoleActivity, "Reclaimed ${audit.formatGb(freed)} of internal caches.", Toast.LENGTH_SHORT).show()
                        if (after.isSufficientNow) startDeployment(def) else checkStorageAndDeploy(def, freshCaps, tier)
                    }
                }
            }
        } else if (tier == com.entropic.linux.data.GuiTier.FAT) {
            b.setPositiveButton("Use Entropic GUI instead") { dlg, _ ->
                dlg.dismiss()
                prefs.updateDistroConfig(def.id, def.defaultDe) {
                    it.copy(guiTier = com.entropic.linux.data.GuiTier.ENTROPIC, guiWmSafe = true)
                }
                checkStorageAndDeploy(def, caps, com.entropic.linux.data.GuiTier.ENTROPIC)
            }
        }
        b.setNeutralButton("Open Android Storage") { _, _ ->
            runCatching { startActivity(Intent(android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS)) }
                .onFailure { runCatching { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) } }
        }
        b.setNegativeButton("Cancel", null)
        b.show().also { trackDialog(it) }
    }

    private fun showFatFallbackDialog(
        def: DistroDefinition,
        caps: DeviceCaps,
        tier: com.entropic.linux.data.GuiTier,
        audit: com.entropic.linux.runtime.StorageAudit
    ) {
        val b = AlertDialog.Builder(this)
            .setTitle("Free Up Storage Space")
            .setMessage(
                "${def.displayName} (${tier.shortBadge}) requires ${audit.formatGb(audit.requiredBytes)}, " +
                    "but only ${audit.formatGb(audit.freeBytes)} is free (short by ${audit.formatGb(audit.deficitBytes)}).\n\n" +
                    "Reclaimable EntropicLinux package/download caches: ${audit.formatGb(audit.reclaimableBytes)}."
            )
        b.setPositiveButton("Use Entropic GUI instead") { dlg, _ ->
            dlg.dismiss()
            prefs.updateDistroConfig(def.id, def.defaultDe) {
                it.copy(guiTier = com.entropic.linux.data.GuiTier.ENTROPIC, guiWmSafe = true)
            }
            checkStorageAndDeploy(def, caps, com.entropic.linux.data.GuiTier.ENTROPIC)
        }
        b.setNeutralButton("Open Android Storage") { _, _ ->
            runCatching { startActivity(Intent(android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS)) }
                .onFailure { runCatching { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) } }
        }
        b.setNegativeButton("Cancel", null)
        b.show().also { trackDialog(it) }
    }


    private fun startDeployment(def: DistroDefinition) {
        if (deployInProgress) return
        deployInProgress = true
        DistroStateHub.markDeploying(this, def.id, true)
        prefs.updateGlobalSettings { it.copy(activeDistroId = def.id) }
        switchTab(NavTab.SHELL)
        shellAdapter.clear()
        appendShellLine("[INSTALL] Setting up ${def.displayName}...")

        lifecycleScope.launch {
            try {
                val outcome = rootfsManager.deployDistro(
                    distro = def,
                    onLog = { line -> runOnUiThread { appendShellLine(line) } },
                    onStageProgress = { cur, total, label ->
                        runOnUiThread {
                            pbDeployStage.max = total
                            pbDeployStage.progress = cur
                            tvShellStage.text = "Step $cur of $total — $label"
                        }
                    }
                )
                deployInProgress = false
                DistroStateHub.markDeploying(this@ConsoleActivity, def.id, false)
                tvShellStage.text = if (outcome.success) "Installed — ${def.displayName} is ready" else "Install stopped — see details below"
                refreshAllUi()
                if (outcome.success) {
                    runGuidedSystemCheck(def, DiagScope.FULL_ALL)
                } else {
                    showVerboseSystemPopup(
                        severity = "fatal",
                        title = "Install Interrupted — ${def.displayName}",
                        message = outcome.summary,
                        actionTaken = "Check your network connection or free storage, then tap Retry Install to resume cleanly from cache.",
                        logTail = "",
                        exitCode = 1,
                        retryDef = def
                    )
                }
            } finally {
                // R15 (audit F-23): r14's M-37 made RootfsManager.deployDistro RETHROW
                // CancellationException — backing out of the Console mid-deploy (rotation,
                // back -> lifecycleScope cancelled) unwound past the old bare completion
                // line, leaving deployInProgress latched true and the process-wide
                // DistroStateHub.activeDeployingId pinned for the whole process lifetime.
                // The uninstall site got its finally in r14 (F-17/UI-1); this one did not.
                if (deployInProgress) {
                    deployInProgress = false
                    DistroStateHub.markDeploying(this@ConsoleActivity, def.id, false)
                }
            }
        }
    }

    private fun showVerboseSystemPopup(
        severity: String = "WARNING",
        title: String,
        message: String,
        actionTaken: String,
        logTail: String = "",
        exitCode: Int = 0,
        retryDef: DistroDefinition? = null
    ) {
        if (isFinishing || isDestroyed) return
        runCatching { activeConsoleAlert?.dismiss() }
        val body = buildString {
            append(message)
            if (actionTaken.isNotBlank()) {
                append("\n\nAction: ")
                append(actionTaken)
            }
            if (logTail.isNotBlank()) {
                append("\n\n--- Technical Trace (exit ")
                append(exitCode)
                append(") ---\n")
                append(logTail)
            }
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(title.ifBlank { if (severity == "fatal") "EntropicLinux Notice" else "Self-Healing Active" })
            .setMessage(body)
        if (retryDef != null) {
            builder.setPositiveButton("Retry Install") { dlg, _ ->
                dlg.dismiss()
                startDeployment(retryDef)
            }
        } else if (exitCode == 137) {
            builder.setPositiveButton("Developer Options") { dlg, _ ->
                dlg.dismiss()
                runCatching {
                    startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                }.onFailure {
                    runCatching { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }
                }
            }
        } else {
            builder.setPositiveButton("OK") { dlg, _ -> dlg.dismiss() }
        }
        builder.setNeutralButton("Copy Details") { _, _ ->
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("EntropicLinux Trace", body))
            Toast.makeText(this, "Details copied to clipboard.", Toast.LENGTH_SHORT).show()
        }
        if (retryDef != null || exitCode == 137) {
            builder.setNegativeButton("Dismiss") { dlg, _ -> dlg.dismiss() }
        }
        activeConsoleAlert = builder.show()
    }

    private fun runGuidedSystemCheck(def: DistroDefinition, scope: DiagScope) {
        if (diagInProgress) return
        diagInProgress = true
        prefs.updateGlobalSettings { it.copy(activeDistroId = def.id) }
        switchTab(NavTab.SHELL)
        pbDeployStage.isIndeterminate = true
        tvShellStage.text = "Checking ${scope.label}..."
        appendShellLine("[DIAG:SECTION] Starting ${scope.label} for ${def.displayName}...")

        lifecycleScope.launch {
            val runner = SystemDiagnosticsRunner(this@ConsoleActivity, supervisor, prefs)
            val result = runCatching {
                runner.run(scope, def) { line -> runOnUiThread { appendShellLine(line) } }
            }.getOrElse { err ->
                diagInProgress = false
                pbDeployStage.isIndeterminate = false
                tvShellStage.text = "Check failed"
                appendShellLine("[DIAG:FAIL] ${err.message}")
                refreshAllUi()
                return@launch
            }
            diagInProgress = false
            pbDeployStage.isIndeterminate = false
            tvShellStage.text = "${scope.label} finished — ${result.passCount} passed, ${result.failCount} issue(s)"
            refreshAllUi()

            // R6-19: analyze() reads JSON/config state after each probe — keep the Main
            // thread free; the popup shows once the coroutine resumes on Main.
            val assessment = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                autoHealEngine.analyze(def, result)
            }
            showHealPopup(def, result, assessment)
        }
    }

    private fun runRecursiveAutoFixFlow(def: DistroDefinition, initialDiag: DiagRunResult) {
        if (diagInProgress) return
        diagInProgress = true
        switchTab(NavTab.SHELL)
        pbDeployStage.isIndeterminate = true
        tvShellStage.text = "Fixing issues automatically..."

        lifecycleScope.launch {
            // R6-19: the recursive heal is probe + file I/O all the way down; run it on IO
            // (its onProgress/onLog callbacks already marshal through runOnUiThread).
            val outcome = runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    autoHealEngine.runRecursiveAutoHeal(
                        distro = def,
                        initialDiag = initialDiag,
                        onProgress = { msg -> runOnUiThread { tvShellStage.text = msg } },
                        onLog = { line -> runOnUiThread { appendShellLine(line) } }
                    )
                }
            }.getOrElse { err ->
                diagInProgress = false
                pbDeployStage.isIndeterminate = false
                tvShellStage.text = "Auto-Fix stopped"
                appendShellLine("[DIAG:FAIL] Auto-Fix error: ${err.message}")
                refreshAllUi()
                return@launch
            }

            diagInProgress = false
            pbDeployStage.isIndeterminate = false
            tvShellStage.text = "Optimization finished (${outcome.cyclesRun} pass(es))"
            refreshAllUi()
            showHealPopup(def, outcome.finalDiag, outcome.assessment)
        }
    }

    private fun showHealPopup(
        def: DistroDefinition,
        diag: DiagRunResult,
        assessment: HealAssessment
    ) {
        val builder = AlertDialog.Builder(this)
            .setTitle(assessment.title)
            .setMessage(assessment.message)

        when (assessment.verdict) {
            HealVerdictType.NOT_INSTALLED -> {
                builder.setPositiveButton("Go to Systems") { _, _ -> switchTab(NavTab.DISTROS) }
                if (assessment.guidedSteps.any { it.permissionTarget != null }) {
                    builder.setNeutralButton("Open Setup") { _, _ -> switchTab(NavTab.PERMISSIONS) }
                }
                builder.setNegativeButton("Close", null)
            }
            HealVerdictType.FIXES_AVAILABLE -> {
                builder.setPositiveButton("Fix Automatically") { _, _ ->
                    runRecursiveAutoFixFlow(def, diag)
                }
                builder.setNegativeButton("Not Now", null)
            }
            HealVerdictType.OPTIMAL_READY -> {
                val setup = assessment.proposedSetup
                if (setup != null) {
                    builder.setPositiveButton("Apply Setup") { _, _ ->
                        // R6-19: applyProposedSetup is probe + atomic writes — keep it off Main.
                        lifecycleScope.launch {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                autoHealEngine.applyProposedSetup(def, setup)
                            }
                            Toast.makeText(this@ConsoleActivity, "Applied: ${setup.tierHeadline}", Toast.LENGTH_LONG).show()
                            refreshAllUi()
                        }
                    }
                    if (EntropicContracts.isDistroFilesystemReady(this, def.id) && permissionGate.evaluate().allRequiredGranted) {
                        builder.setNeutralButton("Apply & Open") { _, _ ->
                            lifecycleScope.launch {
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    autoHealEngine.applyProposedSetup(def, setup)
                                }
                                refreshAllUi()
                                launchDistro(def, safeGraphics = (setup.gpuPipe == GpuPipe.SOFTWARE), forceProot = false, mode = setup.launchMode)
                            }
                        }
                    }
                } else {
                    builder.setPositiveButton("OK", null)
                }
                val snap = assessment.snapshotBefore
                if (snap != null && assessment.appliedSummary.isNotEmpty()) {
                    builder.setNegativeButton("Undo Changes") { _, _ ->
                        prefs.restoreDistroConfig(def.id, snap)
                        Toast.makeText(this, "Previous settings restored.", Toast.LENGTH_SHORT).show()
                        refreshAllUi()
                    }
                } else {
                    builder.setNegativeButton("Close", null)
                }
            }
            HealVerdictType.ACTION_NEEDED -> {
                val firstTarget = assessment.guidedSteps.firstOrNull { it.permissionTarget != null }?.permissionTarget
                if (firstTarget != null) {
                    builder.setPositiveButton("Open Phone Setting") { _, _ ->
                        handlePermissionAction(firstTarget)
                    }
                } else {
                    builder.setPositiveButton("OK", null)
                }
                val setup = assessment.proposedSetup
                if (setup != null) {
                    builder.setNeutralButton("Apply Working Setup") { _, _ ->
                        // R6-19: probe + atomic writes stay off the Main thread.
                        lifecycleScope.launch {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                autoHealEngine.applyProposedSetup(def, setup)
                            }
                            Toast.makeText(this@ConsoleActivity, "Applied: ${setup.tierHeadline}", Toast.LENGTH_LONG).show()
                            refreshAllUi()
                        }
                    }
                }
                builder.setNegativeButton("Close", null)
            }
        }
        // Register in activeConsoleAlert (same single-alert slot as every other modal here) so
        // the heal popup cannot stack invisibly below the adapter-setup/crash-tombstone dialogs.
        // R7-12: showVerboseSystemPopup dismisses the slot's previous occupant first (:1759);
        // this site only ASSIGNED, so a heal popup triggered while the crash tombstone was
        // still open (self-heal broadcast, "Check & Fix") stacked on top of it and dismissing
        // the heal popup revealed the stale tombstone underneath. Dismiss before occupying.
        runCatching { activeConsoleAlert?.dismiss() }
        activeConsoleAlert = builder.show()
    }

    private fun triggerVaultPull(def: DistroDefinition, vaultId: String) {
        if (vaultPullInProgress) return
        vaultPullInProgress = true
        prefs.updateGlobalSettings { it.copy(activeDistroId = def.id) }
        switchTab(NavTab.SHELL)
        tvShellStage.text = "Downloading ${if (vaultId == "kgsl") "Adreno" else "Mali"} graphics drivers..."

        lifecycleScope.launch {
            val res = rootfsManager.pullAndInstallVault(def, vaultId) { line ->
                runOnUiThread { appendShellLine(line) }
            }
            vaultPullInProgress = false
            tvShellStage.text = if (res.success) "Graphics drivers installed" else "Driver download failed"
            Toast.makeText(this@ConsoleActivity, res.summary, Toast.LENGTH_LONG).show()
            refreshAllUi()
        }
    }

    private fun launchDistro(
        def: DistroDefinition,
        safeGraphics: Boolean,
        forceProot: Boolean,
        mode: LaunchMode
    ) {
        prefs.updateGlobalSettings { it.copy(activeDistroId = def.id) }
        EntropicContracts.writeTextAtomic(
            File(EntropicContracts.entropicRuntimeDir(this), EntropicContracts.FILE_SESSION_PHASE),
            "${EntropicSessionService.PHASE_BOOTING}\n"
        )
        // R7-7: when this distro already has a LIVE node, stamp ITS actual mode, not the
        // cfg-derived one this lane was opened with. The service only hot-attaches when the
        // mode override matches the existing node — a cfg-derived override on a live node
        // running in another mode (e.g. a Safe-2D DESKTOP node on a browser-mode distro)
        // tore the node down and cold-booted it. No live node -> the caller's mode stands.
        val effectiveMode = EntropicContracts.liveNodeLaunchModeWire(this, def.id)
            ?.let { LaunchMode.fromWire(it) } ?: mode
        val svcIntent = Intent(this, EntropicSessionService::class.java).apply {
            action = EntropicContracts.ACTION_START_SESSION
            putExtra(EntropicContracts.EXTRA_DISTRO_ID, def.id)
            putExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, safeGraphics)
            putExtra(EntropicContracts.EXTRA_FORCE_PROOT, forceProot)
            putExtra(EntropicSessionService.EXTRA_LAUNCH_MODE, effectiveMode.wireValue)
        }
        ContextCompat.startForegroundService(this, svcIntent)

        val desktopIntent = Intent(this, DesktopActivity::class.java).apply {
            putExtra(EntropicContracts.EXTRA_DISTRO_ID, def.id)
            putExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, safeGraphics)
            putExtra(EntropicSessionService.EXTRA_LAUNCH_MODE, effectiveMode.wireValue)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(desktopIntent)
    }

    private fun confirmInstallWorkstationSuite(def: DistroDefinition) {
        if (deployInProgress) return
        if (EntropicContracts.isDistroLive(this, def.id)) {
            Toast.makeText(this, "Stop ${def.displayName} before installing Workstation Apps.", Toast.LENGTH_LONG).show()
            return
        }
        val browserNote = if (def.id.startsWith("ubuntu_")) {
            "Falkon (Chromium engine) + non-Snap Firefox (.deb)"
        } else {
            "Native ARM64 Chromium (PRoot-wrapped)"
        }
        AlertDialog.Builder(this)
            .setTitle("Install Workstation Apps in ${def.displayName}?")
            .setMessage(
                "Installs distro-tailored desktop work apps (~700 MB):\n" +
                    "• Terminal & Dev: Tilix, tmux, btop, Neovim, Geany, Git\n" +
                    "• Browser: $browserNote\n" +
                    "• Office: LibreOffice Writer, Calc & Impress\n" +
                    "• PDF & Media: Evince/Qpdfview, GIMP, VLC\n\n" +
                    "Unpacking through PRoot takes 3–8 min on first run; .deb caches are cleaned after each stage. Stop any running desktop session first."
            )
            .setPositiveButton("Install") { _, _ ->
                deployInProgress = true
                prefs.updateGlobalSettings { it.copy(activeDistroId = def.id) }
                switchTab(NavTab.SHELL)
                shellAdapter.clear()
                appendShellLine("[WORKSUITE] Installing Workstation Apps for ${def.displayName}...")
                lifecycleScope.launch {
                    // A mid-suite disk-full escape previously crashed the UI process from
                    // this launch block; degrade to an explicit failure toast instead.
                    val outcome = runCatching {
                        rootfsManager.installWorkstationSuite(
                            distro = def,
                            onLog = { line -> runOnUiThread { appendShellLine(line) } },
                            onStageProgress = { cur, total, label ->
                                runOnUiThread {
                                    pbDeployStage.max = total
                                    pbDeployStage.progress = cur
                                    tvShellStage.text = "Work Apps $cur/$total — $label"
                                }
                            }
                        )
                    }.getOrElse { err ->
                        if (err is kotlinx.coroutines.CancellationException) throw err /* R9-20: navigation is not a failure */
                        com.entropic.linux.deploy.DeployOutcome(
                            success = false, distroId = def.id, summary = "Workstation Suite failed: ${err.message}"
                        )
                    }
                    deployInProgress = false
                    tvShellStage.text = outcome.summary
                    Toast.makeText(this@ConsoleActivity, outcome.summary, Toast.LENGTH_LONG).show()
                    refreshAllUi()
                }
            }
            .setNegativeButton("Cancel", null)
            .show().also { trackDialog(it) }
    }

    private fun confirmBackupSnapshot(def: DistroDefinition) {
        if (deployInProgress) return
        if (EntropicContracts.isDistroLive(this, def.id)) {
            Toast.makeText(this, "Stop ${def.displayName} before creating a backup.", Toast.LENGTH_LONG).show()
            return
        }
        val dest = rootfsManager.snapshotFileFor(def.id)
        AlertDialog.Builder(this)
            .setTitle("Backup ${def.displayName}?")
            .setMessage("Creates a compressed rootfs snapshot (including installed Work Apps & dotfiles) at:\n${dest.absolutePath}")
            .setPositiveButton("Backup") { _, _ ->
                deployInProgress = true
                switchTab(NavTab.SHELL)
                shellAdapter.clear()
                appendShellLine("[SNAPSHOT] Starting backup of ${def.displayName}...")
                lifecycleScope.launch {
                    val out = rootfsManager.exportDistroSnapshot(def) { line -> runOnUiThread { appendShellLine(line) } }
                    deployInProgress = false
                    Toast.makeText(
                        this@ConsoleActivity,
                        if (out != null) "Backup saved: ${out.name}" else "Backup failed — check Shell log",
                        Toast.LENGTH_LONG
                    ).show()
                    refreshAllUi()
                }
            }
            .setNegativeButton("Cancel", null)
            .show().also { trackDialog(it) }
    }

    private fun confirmRestoreSnapshot(def: DistroDefinition) {
        if (deployInProgress) return
        if (EntropicContracts.isDistroLive(this, def.id)) {
            Toast.makeText(this, "Stop ${def.displayName} before restoring a backup.", Toast.LENGTH_LONG).show()
            return
        }
        val src = rootfsManager.snapshotFileFor(def.id)
        AlertDialog.Builder(this)
            .setTitle("Restore ${def.displayName}?")
            .setMessage("Replaces ${def.displayName}'s rootfs with:\n${src.absolutePath}")
            .setPositiveButton("Restore") { _, _ ->
                deployInProgress = true
                switchTab(NavTab.SHELL)
                shellAdapter.clear()
                appendShellLine("[SNAPSHOT] Restoring ${def.displayName} from ${src.name}...")
                lifecycleScope.launch {
                    val ok = rootfsManager.importDistroSnapshot(def) { line -> runOnUiThread { appendShellLine(line) } }
                    deployInProgress = false
                    Toast.makeText(
                        this@ConsoleActivity,
                        if (ok) "Restored ${def.displayName} cleanly" else "Restore failed — check Shell log",
                        Toast.LENGTH_LONG
                    ).show()
                    refreshAllUi()
                }
            }
            .setNegativeButton("Cancel", null)
            .show().also { trackDialog(it) }
    }

    private fun confirmWipe(def: DistroDefinition) {
        if (deployInProgress || DistroStateHub.isUninstalling(def.id)) return
        if (EntropicContracts.isDistroLive(this, def.id)) {
            Toast.makeText(this, "Stop ${def.displayName} before uninstalling it.", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Uninstall ${def.displayName}?")
            .setMessage("This removes ${def.displayName} from the app. Your photos, videos, and Downloads on the phone are not touched.")
            .setPositiveButton("Uninstall") { _, _ ->
                // Immediately transition the card to Uninstalling... in-place with progress indicator
                DistroStateHub.markUninstalling(this, def.id, true)
                refreshAllUi()
                lifecycleScope.launch {
                    // R14 (audit F-17/UI-1): backing out of the Console mid-wipe cancels
                    // this coroutine at wipeDistro's suspension boundary — the old code
                    // only cleared the marker on normal completion, so the id stayed in
                    // the process-wide uninstalling set for the whole process lifetime
                    // (card locked at "Uninstalling…", confirmWipe refused to retry).
                    try {
                    val wiped = rootfsManager.wipeDistro(def) { line -> runOnUiThread { appendShellLine(line) } }
                    val cardView = containerDistros.findViewWithTag<View>("distro_card:${def.id}")
                    if (wiped && cardView != null && activeTab == NavTab.DISTROS) {
                        poppingOutDistroIds += def.id
                        var popOutFinished = false
                        val finishPopOut = {
                            if (!popOutFinished) {
                                popOutFinished = true
                                poppingOutDistroIds -= def.id
                                DistroStateHub.markUninstalling(this@ConsoleActivity, def.id, false)
                                if (!isDestroyed && !isFinishing) {
                                    Toast.makeText(this@ConsoleActivity, "Uninstalled ${def.displayName}.", Toast.LENGTH_SHORT).show()
                                    refreshAllUi()
                                }
                            }
                        }
                        cardView.animate()
                            .alpha(0f)
                            .scaleX(0.92f)
                            .scaleY(0.80f)
                            .setDuration(220L)
                            .withEndAction { finishPopOut() }
                            .start()
                        // Failsafe: the ~1.5s DistroStateHub poll can rebuild containerDistros
                        // inside the 220ms pop-out window and detach the card mid-animation — a
                        // ViewPropertyAnimator on a detached view never fires its end action, the
                        // id would stay in poppingOutDistroIds forever, and renderDistrosPane()
                        // would early-return on a non-empty set (permanently frozen Systems pane).
                        // The unconditional postDelayed removal guarantees the set drains.
                        containerDistros.postDelayed({ finishPopOut() }, 800L)
                    } else {
                        poppingOutDistroIds -= def.id
                        DistroStateHub.markUninstalling(this@ConsoleActivity, def.id, false)
                        if (wiped) {
                            Toast.makeText(this@ConsoleActivity, "Uninstalled ${def.displayName}.", Toast.LENGTH_SHORT).show()
                        }
                    }
                    } finally {
                        DistroStateHub.markUninstalling(this@ConsoleActivity, def.id, false) /* R14 (F-17): idempotent clear on cancellation too */
                        refreshAllUi()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show().also { trackDialog(it) }
    }

    private fun confirmResetToDeployState(def: DistroDefinition) {
        if (deployInProgress || DistroStateHub.isUninstalling(def.id)) return
        if (EntropicContracts.isDistroLive(this, def.id)) {
            Toast.makeText(this, "Stop ${def.displayName} before resetting it.", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Reset ${def.displayName} to Deploy State?")
            .setMessage(
                "This clears all runtime state created since install so ${def.displayName} behaves as if it has not been run yet:\n\n" +
                    "• Overlay changes (upper/)\n" +
                    "• Runtime scratch & session sockets\n" +
                    "• Conduit / adapter / chamber cache\n" +
                    "• Latched drivers, demotions & crash history\n\n" +
                    "The deployed base system, shared GPU vaults, and your Android folders are not touched."
            )
            .setPositiveButton("Reset") { _, _ ->
                lifecycleScope.launch {
                    val ok = rootfsManager.resetDistroToDeployState(def) { line ->
                        runOnUiThread { appendShellLine(line) }
                    }
                    if (ok) {
                        Toast.makeText(
                            this@ConsoleActivity,
                            "${def.displayName} reset to deploy state.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    refreshAllUi()
                }
            }
            .setNegativeButton("Cancel", null)
            .show().also { trackDialog(it) }
    }

    private fun runInteractiveDiagnosticCommand(commandLine: String) {
        val def = activeDistroDef()
        val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
        val rootfs = if (EntropicContracts.isDistroFilesystemReady(this, def.id)) {
            EntropicContracts.distroBaseDir(this, def.id)
        } else {
            EntropicContracts.distroStagingDir(this, def.id)
        }
        if (!rootfs.isDirectory) {
            appendShellLine("[INFO] Install ${def.displayName} first before running commands.")
            return
        }

        appendShellLine("$ $commandLine")
        lifecycleScope.launch {
            // The whole command flow runs under one runCatching: generateAll's runtime-file
            // writes throw loudly on ENOSPC/EACCES, and an unguarded throw here previously
            // crashed the UI process from a shell-command box tap on a full disk.
            val result = runCatching {
                // R15 (audit F-27): probe() (ActivityManager/StatFs/sysfs reads) and
                // generateAll() (multiple atomic runtime-file writes) are disk+system IO —
                // this one-shot click path ran them on the Main dispatcher; the F8a/R6-19
                // convention moves exactly this class onto IO. runHeadlessCommand is
                // already suspend + Dispatchers.IO internally.
                withContext(Dispatchers.IO) {
                    val caps = hardwareProbe.probe()
                    val pipe = cfg.latchedPipe ?: cfg.gpuPipe
                    val synth = synthGenerator.generateAll(
                        config = cfg,
                        safeGraphicsOverride = (pipe == GpuPipe.SOFTWARE),
                        activePipe = pipe,
                        abiKey = def.mesaAbiKey,
                        caps = caps,
                        ladderResolver = supervisor.ladderResolver
                    )
                    supervisor.runHeadlessCommand(
                        distroId = def.id,
                        rootfsDir = rootfs,
                        engine = RuntimeEngine.PROOT,
                        synth = synth,
                        extraEnv = emptyMap(),
                        command = listOf("/bin/sh", "-c", "[ -f /etc/profile.d/entropic-hw.sh ] && . /etc/profile.d/entropic-hw.sh; $commandLine"),
                        workDir = "/root",
                        activePipe = pipe,
                        abiKey = def.mesaAbiKey,
                        prootNoSeccomp = cfg.prootNoSeccomp
                    ) { line -> runOnUiThread { appendShellLine(line) } }
                }
            }.getOrElse { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err /* R9-20 */
                appendShellLine("[ERR] ${err.message}")
                return@launch
            }
            appendShellLine("[DONE] exit=${result.exitCode}")
        }
    }

    private fun renderHardwarePane() {
        val def = activeDistroDef()
        val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
        val caps = currentCaps()

        if (showTechDetails) {
            tvHardwareReport.typeface = Typeface.MONOSPACE
            tvHardwareReport.textSize = 11.5f
            tvHardwareReport.text = hardwareProbe.formatReport(caps, def.mesaAbiKey, supervisor.vaultManager, def.gpuVaultSupported)
        } else {
            tvHardwareReport.typeface = Typeface.SANS_SERIF
            tvHardwareReport.textSize = 13f
            val activePipe = cfg.latchedPipe ?: cfg.gpuPipe
            val gpuDesc = if (cfg.lastProbeRenderer.isNotBlank()) {
                "${activePipe.displayLabel} (${cfg.lastProbeRenderer})"
            } else {
                activePipe.displayLabel
            }
            tvHardwareReport.text = buildString {
                appendLine("Phone: ${caps.manufacturer} ${caps.model} (Android ${Build.VERSION.RELEASE})")
                appendLine(String.format(Locale.US, "Memory: %.1f GB total • Storage: %.1f GB free", caps.totalRamGb, caps.freeStorageGb))
                appendLine("Active System: ${def.displayName}")
                appendLine("Graphics: $gpuDesc")
                append("Video & Sound: Hardware video ${if (cfg.vaapiEnabled) "On" else "Off"} • Standard audio ready")
            }
        }

        val parent = tvHardwareReport.parent as? LinearLayout ?: return
        parent.findViewWithTag<View>("hw_extra_actions")?.let { parent.removeView(it) }
        parent.findViewWithTag<View>("hw_diag_panel")?.let { parent.removeView(it) }

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = "hw_diag_panel"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }

        val checkCard = makeCardLayout()
        checkCard.addView(sectionHeader("Automatic Optimizer"))
        checkCard.addView(TextView(this).apply {
            text = "Tests your phone, repairs common issues automatically, and picks the fastest stable graphics and sound settings."
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_secondary))
            textSize = 12.5f
            setPadding(0, 0, 0, dp(10))
        })

        val masterBtn = makeActionButton(
            if (diagInProgress) "Checking System..." else "Check & Optimize System",
            BtnTone.PRIMARY,
            enabled = !diagInProgress
        ) { runGuidedSystemCheck(def, DiagScope.FULL_ALL) }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        checkCard.addView(masterBtn)

        checkCard.addView(makeScrollableButtonRow(listOf(
            makeActionButton(
                if (showTechDetails) "Simple View" else "Technical Details",
                BtnTone.OUTLINED
            ) {
                showTechDetails = !showTechDetails
                renderHardwarePane()
            },
            makeActionButton("Save Report", BtnTone.TONAL) { exportLastDiagFile() }
        )))
        panel.addView(checkCard)

        val singleCard = makeCardLayout()
        singleCard.addView(sectionHeader("Check One Area"))
        singleCard.addView(TextView(this).apply {
            text = "Tap any single item below if you only want to test or fix one feature."
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_secondary))
            textSize = 12f
            setPadding(0, 0, 0, dp(10))
        })

        val standaloneButtons = listOf(
            makeActionButton("Phone Hardware", BtnTone.TONAL, enabled = !diagInProgress) { runGuidedSystemCheck(def, DiagScope.HOST_HW) },
            makeActionButton("Linux Engine", BtnTone.TONAL, enabled = !diagInProgress) { runGuidedSystemCheck(def, DiagScope.PROOT) },
            makeActionButton("Installed System", BtnTone.TONAL, enabled = !diagInProgress) { runGuidedSystemCheck(def, DiagScope.ROOTFS_DE) },
            makeActionButton("Graphics", BtnTone.OUTLINED, enabled = !diagInProgress) { runGuidedSystemCheck(def, DiagScope.GPU) },
            makeActionButton("Sound", BtnTone.OUTLINED, enabled = !diagInProgress) { runGuidedSystemCheck(def, DiagScope.AUDIO) },
            makeActionButton("Video Hardware", BtnTone.OUTLINED, enabled = !diagInProgress) { runGuidedSystemCheck(def, DiagScope.VAAPI_VIDEO) },
            makeActionButton("Display Bridge", BtnTone.OUTLINED, enabled = !diagInProgress) { runGuidedSystemCheck(def, DiagScope.X11_DISPLAY) },
            makeActionButton("Internet & DNS", BtnTone.OUTLINED, enabled = !diagInProgress) { runGuidedSystemCheck(def, DiagScope.NET_IPC) }
        )
        singleCard.addView(makeTwoColumnGrid(standaloneButtons))
        panel.addView(singleCard)
        parent.addView(panel)
    }

    private fun exportLastDiagFile() {
        val src = File(EntropicContracts.logsDir(this), SystemDiagnosticsRunner.LATEST_DIAG_FILE)
        if (!src.isFile) {
            Toast.makeText(this, "Run a system check first to save a report.", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val dst = File(dlDir, "entropic-report-${System.currentTimeMillis()}.txt")
            runCatching {
                src.copyTo(dst, overwrite = true)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    Toast.makeText(this@ConsoleActivity, "Saved to Downloads/${dst.name}", Toast.LENGTH_LONG).show()
                }
            }.onFailure { err ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    Toast.makeText(this@ConsoleActivity, "Could not save report: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val expandedSettingsSections = hashSetOf<String>()

    private fun addCollapsibleSettingsSection(
        parent: LinearLayout,
        key: String,
        title: String,
        subtitle: String,
        content: View
    ) {
        val isOpen = expandedSettingsSections.contains(key)
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = com.entropic.linux.ui.datum.DatumDrawables.hairlineBorder(
                context = this@ConsoleActivity,
                bgColor = if (isOpen) com.entropic.linux.ui.datum.DatumTokens.GROUND else android.graphics.Color.TRANSPARENT,
                bottom = true,
                ruleColor = com.entropic.linux.ui.datum.DatumTokens.RULE
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(11), dp(14), dp(11))
            if (isOpen) {
                background = com.entropic.linux.ui.datum.DatumDrawables.selectionRow(
                    context = this@ConsoleActivity,
                    bgColor = com.entropic.linux.ui.datum.DatumTokens.GROUND,
                    signalWash = com.entropic.linux.ui.datum.DatumTokens.SIGNAL_WASH,
                    signalColor = com.entropic.linux.ui.datum.DatumTokens.SIGNAL,
                    bottomRuleColor = com.entropic.linux.ui.datum.DatumTokens.RULE
                )
            }
        }
        val arrowTv = TextView(this).apply {
            text = if (isOpen) "▾" else "▸"
            textSize = 13f
            setTextColor(
                if (isOpen) com.entropic.linux.ui.datum.DatumTokens.INK
                else com.entropic.linux.ui.datum.DatumTokens.INK_SECONDARY
            )
            setPadding(0, 0, dp(10), 0)
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = title
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(
                if (isOpen) com.entropic.linux.ui.datum.DatumTokens.INK
                else com.entropic.linux.ui.datum.DatumTokens.INK_SECONDARY
            )
        })
        if (subtitle.isNotBlank()) {
            textCol.addView(TextView(this).apply {
                text = subtitle
                textSize = 11f
                setTextColor(com.entropic.linux.ui.datum.DatumTokens.INK_MUTED)
                maxLines = 1
            })
        }
        headerRow.addView(arrowTv)
        headerRow.addView(textCol)
        content.visibility = if (isOpen) View.VISIBLE else View.GONE
        headerRow.setOnClickListener {
            val nowOpen = if (expandedSettingsSections.contains(key)) {
                expandedSettingsSections.remove(key)
                false
            } else {
                expandedSettingsSections.add(key)
                true
            }
            content.visibility = if (nowOpen) View.VISIBLE else View.GONE
            arrowTv.text = if (nowOpen) "▾" else "▸"
            arrowTv.setTextColor(
                if (nowOpen) com.entropic.linux.ui.datum.DatumTokens.INK
                else com.entropic.linux.ui.datum.DatumTokens.INK_SECONDARY
            )
            headerRow.background = if (nowOpen) {
                com.entropic.linux.ui.datum.DatumDrawables.selectionRow(
                    context = this@ConsoleActivity,
                    bgColor = com.entropic.linux.ui.datum.DatumTokens.GROUND,
                    signalWash = com.entropic.linux.ui.datum.DatumTokens.SIGNAL_WASH,
                    signalColor = com.entropic.linux.ui.datum.DatumTokens.SIGNAL,
                    bottomRuleColor = com.entropic.linux.ui.datum.DatumTokens.RULE
                )
            } else null
            if (nowOpen) {
                val sv = paneSettings as? ScrollView
                if (sv != null) {
                    wrapper.post {
                        val availH = sv.height - sv.paddingTop - sv.paddingBottom
                        if (wrapper.height <= availH) {
                            val bottomTarget = (sv.paddingTop + wrapper.bottom + sv.paddingBottom - sv.height).coerceAtLeast(0)
                            if (bottomTarget > sv.scrollY) {
                                sv.smoothScrollTo(0, bottomTarget)
                            }
                        } else {
                            sv.smoothScrollTo(0, wrapper.top.coerceAtLeast(0))
                        }
                    }
                }
            }
        }
        wrapper.addView(headerRow)
        wrapper.addView(content)
        parent.addView(wrapper)
    }

    private fun renderSettingsPane(caps: DeviceCaps) {
        val container = containerSettings
        // R15 (audit F-22): snapshot any unsaved typed input BEFORE the rebuild — the
        // R7-9 focus guards only cover the automatic refresh paths while an EditText
        // HOLDS focus; tapping an in-pane control (checkbox, pointer-mode button, pipe
        // card, driver row) moves focus away, the guard stops matching, and the
        // removeAllViews() below destroyed a partially typed registry URL / archive
        // path. Drafts are restored after the rebuild.
        snapshotSettingsInputDrafts(container)
        container.removeAllViews()

        val global = globalSettingsCached()
        val activeDef = activeDistroDef()
        val activeCfg = prefs.getDistroConfig(activeDef.id, activeDef.defaultDe)
        val gates = hardwareProbe.evaluateGpuGates(caps, activeDef.mesaAbiKey, supervisor.vaultManager, activeDef.gpuVaultSupported)
        val canUseUproot = supervisor.detectUprootRole() == UprootBinaryRole.CONTAINER_ENGINE

        val interactionHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        addInteractionAndRadioCard(interactionHost, caps)
        addCollapsibleSettingsSection(container, "interaction", "Controls & switches", "Touch mode, camera lens, wireless toggles", interactionHost)

        val mountsHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        addFolderMountsCard(mountsHost, activeDef, caps)
        addCollapsibleSettingsSection(container, "mounts", "Folder mounts", "Shared Android folders and log export path", mountsHost)

        val chamber = cachedByFileStamp(
            "chamber:${activeDef.id}",
            EliminationChamberStore.distroFile(this, activeDef.id)
        ) { EliminationChamberStore.load(this, activeDef.id) }
        val nativeProf = hardwareProbe.queryNativeDisplayProfile()

        val gpuCard = makeCardLayout()
        gpuCard.addView(sectionHeader("Graphics Mode (${activeDef.displayName})"))
        if (chamber != null) {
            gpuCard.addView(TextView(this).apply {
                text = "Elimination Chamber: ${chamber.compactSummary()}"
                setTextColor(ContextCompat.getColor(context, R.color.entropic_cyan))
                textSize = 11.5f
                setPadding(0, 0, 0, dp(4))
            })
        }
        gpuCard.addView(CheckBox(this).apply {
            text = "Pick the fastest verified graphics pipeline automatically"
            isChecked = activeCfg.gpuAutoSelect
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            textSize = 13f
            setOnCheckedChangeListener { _, checked ->
                prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) { it.copy(gpuAutoSelect = checked) }
                renderSettingsPane(caps)
            }
        })

        for (gate in gates) {
            val chEntry = chamber?.pipeEntry(gate.pipe)
            val chamberEliminated = chEntry != null && !chEntry.supported
            val chamberVerified = chEntry != null && chEntry.supported
            val selectable = gate.unlocked && !chamberEliminated
            val isDemoted = gate.pipe in activeCfg.demotedPipes
            val isLatched = activeCfg.latchedPipe == gate.pipe
            val isSelected = activeCfg.gpuPipe == gate.pipe
            val pipeCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(ContextCompat.getColor(context, R.color.entropic_bg))
                setPadding(dp(10), dp(8), dp(10), dp(8))
                alpha = if (selectable) 1.0f else 0.38f
                isEnabled = selectable
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }
            val badge = when {
                chamberEliminated -> "ELIMINATED"
                !gate.unlocked -> "Unavailable"
                isLatched -> "Active"
                isSelected && !activeCfg.gpuAutoSelect -> "Selected"
                chamberVerified -> "Verified"
                isDemoted -> "Skipped"
                else -> "Available"
            }
            pipeCard.addView(TextView(this).apply {
                text = "${gate.pipe.displayLabel}  •  $badge"
                setTextColor(
                    ContextCompat.getColor(
                        context,
                        when {
                            chamberEliminated -> R.color.entropic_crimson
                            !gate.unlocked -> R.color.entropic_text_muted
                            isLatched || (isSelected && selectable) -> R.color.entropic_cyan
                            isDemoted -> R.color.entropic_amber
                            else -> R.color.entropic_emerald
                        }
                    )
                )
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
            })
            val chRenderer = chEntry?.renderer.orEmpty()
            val chReason = chEntry?.reason.orEmpty()
            val subText = when {
                chamberEliminated -> "Eliminated on-device: $chReason"
                !gate.unlocked -> gate.blockerReason ?: "Not supported on this device"
                chamberVerified && chRenderer.isNotBlank() ->
                    "$chRenderer${if (chReason.isNotBlank()) " • $chReason" else ""}"
                chamberVerified && chReason.isNotBlank() -> chReason
                isLatched && activeCfg.lastProbeRenderer.isNotBlank() -> activeCfg.lastProbeRenderer
                isDemoted -> "Had an issue earlier. Re-run Elimination Chamber to re-test."
                else -> "Tap to select this verified graphics pipeline."
            }
            pipeCard.addView(TextView(this).apply {
                text = subText
                setTextColor(ContextCompat.getColor(context, R.color.entropic_text_secondary))
                textSize = 11.5f
            })
            if (selectable) {
                pipeCard.setOnClickListener {
                    prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) {
                        it.copy(gpuPipe = gate.pipe, gpuAutoSelect = false, latchedPipe = null)
                    }
                    Toast.makeText(this, "Selected: ${gate.pipe.displayLabel}", Toast.LENGTH_SHORT).show()
                    renderSettingsPane(caps)
                }
            }
            gpuCard.addView(pipeCard)
        }

        gpuCard.addView(makeScrollableButtonRow(listOf(
            makeActionButton(if (chamberInProgress) "Testing..." else "Re-run Chamber", BtnTone.PRIMARY, enabled = !chamberInProgress && !forensicsInProgress) {
                runEliminationChamberStandalone(activeDef)
            },
            makeActionButton("Test Graphics", BtnTone.TONAL, enabled = !diagInProgress) {
                runGuidedSystemCheck(activeDef, DiagScope.GPU)
            },
            makeActionButton("Adreno Drivers", BtnTone.OUTLINED, enabled = !vaultPullInProgress) {
                triggerVaultPull(activeDef, "kgsl")
            },
            makeActionButton("Mali Drivers", BtnTone.OUTLINED, enabled = !vaultPullInProgress) {
                triggerVaultPull(activeDef, "panvk")
            }
        )))
        addCollapsibleSettingsSection(container, "gpu", "Graphics mode", "Pipeline auto-select, Adreno & Mali drivers", gpuCard)

        val tuneCard = makeCardLayout()
        tuneCard.addView(sectionHeader("Display & Casting Viewport"))
        tuneCard.addView(TextView(this).apply {
            text = "Active: ${activeCfg.displayWidth}×${activeCfg.displayHeight} @ ${activeCfg.displayDpi} DPI  •  " +
                "Device Panel: ${nativeProf.physicalWidth}×${nativeProf.physicalHeight} (HWC-Safe Native: ${nativeProf.safeWidth}×${nativeProf.safeHeight})"
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_secondary))
            textSize = 11.5f
            setPadding(0, 0, 0, dp(6))
        })

        tuneCard.addView(makeScrollableButtonRow(LaunchMode.entries.map { mode ->
            val allowed = mode != LaunchMode.DESKTOP || caps.canRunGui
            val selected = activeCfg.launchMode == mode
            makeActionButton(
                mode.displayLabel,
                if (selected) BtnTone.PRIMARY else BtnTone.OUTLINED,
                enabled = allowed
            ) {
                prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) { it.copy(launchMode = mode) }
                renderSettingsPane(caps)
            }
        }))

        val is720 = activeCfg.displayWidth == 1280 && activeCfg.displayHeight == 720
        val is1080 = activeCfg.displayWidth == 1920 && activeCfg.displayHeight == 1080
        val isCast1610 = activeCfg.displayWidth == 1920 && activeCfg.displayHeight == 1200
        val isNative = activeCfg.displayWidth == nativeProf.safeWidth && activeCfg.displayHeight == nativeProf.safeHeight
        tuneCard.addView(makeScrollableButtonRow(listOf(
            makeActionButton("Desktop: ${activeCfg.deFlavor.wireValue}", BtnTone.TONAL) {
                val values = DesktopFlavor.entries
                val next = values[(values.indexOf(activeCfg.deFlavor) + 1) % values.size]
                prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) { it.copy(deFlavor = next) }
                renderSettingsPane(caps)
            },
            makeActionButton("720p (1280×720)", if (is720) BtnTone.PRIMARY else BtnTone.OUTLINED) {
                prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) {
                    it.copy(displayWidth = 1280, displayHeight = 720, displayDpi = 96)
                }
                Toast.makeText(this, "Resolution set to 1280×720 @ 96 DPI", Toast.LENGTH_SHORT).show()
                renderSettingsPane(caps)
            },
            makeActionButton("1080p (1920×1080)", if (is1080) BtnTone.PRIMARY else BtnTone.OUTLINED) {
                prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) {
                    it.copy(displayWidth = 1920, displayHeight = 1080, displayDpi = 120)
                }
                Toast.makeText(this, "Resolution set to 1920×1080 @ 120 DPI", Toast.LENGTH_SHORT).show()
                renderSettingsPane(caps)
            },
            makeActionButton("Cast 16:10 (1920×1200)", if (isCast1610) BtnTone.PRIMARY else BtnTone.OUTLINED) {
                prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) {
                    it.copy(displayWidth = 1920, displayHeight = 1200, displayDpi = 120)
                }
                Toast.makeText(this, "Cast resolution set to 1920×1200 @ 120 DPI", Toast.LENGTH_SHORT).show()
                renderSettingsPane(caps)
            },
            makeActionButton("Native (${nativeProf.safeWidth}×${nativeProf.safeHeight})", if (isNative) BtnTone.PRIMARY else BtnTone.OUTLINED) {
                prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) {
                    it.copy(
                        displayWidth = nativeProf.safeWidth,
                        displayHeight = nativeProf.safeHeight,
                        displayDpi = nativeProf.recommendedDpi
                    )
                }
                Toast.makeText(this, "Native HWC-safe resolution set: ${nativeProf.safeWidth}×${nativeProf.safeHeight} @ ${nativeProf.recommendedDpi} DPI", Toast.LENGTH_SHORT).show()
                renderSettingsPane(caps)
            }
        )))

        if (canUseUproot) {
            tuneCard.addView(CheckBox(this).apply {
                text = "Use Fast Engine (automatically falls back if unsupported)"
                isChecked = activeCfg.runtimeEngine == RuntimeEngine.UPROOT
                setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
                textSize = 12.5f
                setOnCheckedChangeListener { _, checked ->
                    prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) {
                        it.copy(runtimeEngine = if (checked) RuntimeEngine.UPROOT else RuntimeEngine.PROOT)
                    }
                }
            })
        }

        tuneCard.addView(CheckBox(this).apply {
            text = "Hardware video playback & encoding"
            isChecked = activeCfg.vaapiEnabled
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            textSize = 12.5f
            setOnCheckedChangeListener { _, checked ->
                prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) { it.copy(vaapiEnabled = checked) }
            }
        })
        tuneCard.addView(CheckBox(this).apply {
            text = "Run desktop on fastest CPU cores"
            isChecked = activeCfg.pinPerfCores
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            textSize = 12.5f
            setOnCheckedChangeListener { _, checked ->
                prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) { it.copy(pinPerfCores = checked) }
            }
        })
        tuneCard.addView(CheckBox(this).apply {
            text = "Smoother screen updates (disable frame wait fence)"
            isChecked = activeCfg.dri3DisablePresentWaitFence
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            textSize = 12.5f
            setOnCheckedChangeListener { _, checked ->
                prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) { it.copy(dri3DisablePresentWaitFence = checked) }
            }
        })
        tuneCard.addView(CheckBox(this).apply {
            text = "Safe Vulkan screen presentation (if screen stays black)"
            isChecked = activeCfg.vkWsiSoftwarePresent
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            textSize = 12.5f
            setOnCheckedChangeListener { _, checked ->
                prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) { it.copy(vkWsiSoftwarePresent = checked) }
            }
        })
        tuneCard.addView(CheckBox(this).apply {
            text = "Android seccomp compatibility bypass (only if engine fails)"
            isChecked = activeCfg.prootNoSeccomp
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            textSize = 12.5f
            setOnCheckedChangeListener { _, checked ->
                prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) { it.copy(prootNoSeccomp = checked) }
            }
        })
        tuneCard.addView(CheckBox(this).apply {
            text = "Keep full resolution in 2D Compatibility Mode"
            isChecked = activeCfg.forceNativeResOnSoftware
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            textSize = 12.5f
            setOnCheckedChangeListener { _, checked ->
                prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) { it.copy(forceNativeResOnSoftware = checked) }
            }
        })
        addCollapsibleSettingsSection(container, "tune", "Display & viewport", "Resolution, DPI, orientation, cast scale", tuneCard)

        val adapterCard = makeCardLayout()
        adapterCard.addView(sectionHeader("Hardware Conduit Adapter (Rubik's Cube)"))
        // E4: renderSettingsPane runs from refreshAllUi() on every ~1.5s tick — these
        // JSON parses must go through the stamp cache like the sidebar meta above. (The
        // glovebox SHM read below stays LIVE: its content mutates in place without any
        // mtime/length change, so a stamp cache would serve stale quarantine data.)
        val savedAdapter = cachedByFileStamp(
            "adapter:${activeDef.id}",
            ConduitAdapterStore.primaryFile(this, activeDef.id)
        ) { ConduitAdapterStore.loadPrimary(this, activeDef.id) }
        val hwSig = ConduitAdapterStore.computeHardwareSignature(caps)
        val masterBlueprint = cachedByFileStamp(
            "blueprint",
            ConduitAdapterStore.blueprintFile(this)
        ) { ConduitAdapterStore.loadBlueprint(this, hwSig) }
        val liveGbPath = File(EntropicContracts.nodeRuntimeDir(this, activeDef.id), EntropicContracts.FILE_GLOVEBOX_SHM)
        val liveGb = GloveboxIo.readShm(liveGbPath)
        val adapterStatusText = if (savedAdapter != null) {
            val sc = savedAdapter.scorecard
            val gbCount = (savedAdapter.gloveboxEntries.map { it.commName } + (liveGb?.entries?.map { it.commName }.orEmpty())).distinct().size
            val gbSummary = when {
                savedAdapter.gloveboxGlobalMask != 0 -> "Global: ${GloveboxBits.describeMask(savedAdapter.gloveboxGlobalMask)}"
                gbCount > 0 -> "$gbCount scoped app(s) quarantined"
                else -> "Clean (zero quarantines)"
            }
            val originTag = when {
                savedAdapter.buildMode.startsWith("cloned_from:") ->
                    "Blueprint Clone (from ${savedAdapter.buildMode.removePrefix("cloned_from:")})"
                masterBlueprint?.distroId == activeDef.id -> "Master Silicon Blueprint"
                else -> "Primary (${savedAdapter.buildMode})"
            }
            "$originTag: ${sc.actualTotal}/${sc.potentialTotal} (${sc.percentage}% of Silicon Potential)\n" +
                "Renderer: ${savedAdapter.verifiedRenderer}\n" +
                "Silicon: ${savedAdapter.silicon.compactSummary()}\n" +
                "Glovebox: $gbSummary"
        } else if (masterBlueprint != null) {
            "Master Blueprint Ready (${masterBlueprint.scorecard.percentage}% from ${masterBlueprint.distroId}) — Tap 'Clone to Installed' or launch to auto-assign without re-probing."
        } else {
            "Not Built Yet — Run Quick Build once to probe your silicon, seal the Master Blueprint, and auto-clone it onto every installed & future distro."
        }
        adapterCard.addView(TextView(this).apply {
            text = adapterStatusText
            setTextColor(
                ContextCompat.getColor(
                    context,
                    if (savedAdapter != null) R.color.entropic_text_secondary else R.color.entropic_amber
                )
            )
            textSize = 12f
            setPadding(0, dp(2), 0, dp(8))
        })
        val adapterBtns = mutableListOf<View>()
        val isDistroInstalled = activeCfg.isDeployed && EntropicContracts.isDistroFilesystemReady(this, activeDef.id)
        adapterBtns += makeActionButton("Quick Build Adapter", BtnTone.PRIMARY, enabled = isDistroInstalled && !deployInProgress) {
            openQuickAdapterBuilder(activeDef, buildMode = "quick")
        }
        adapterBtns += makeActionButton("Advanced Build", BtnTone.TONAL, enabled = isDistroInstalled && !deployInProgress) {
            openAdvancedAdapterBuilder(activeDef)
        }
        val syncSource = savedAdapter ?: masterBlueprint
        if (syncSource != null) {
            adapterBtns += makeActionButton("Clone to Installed", BtnTone.OUTLINED, enabled = !deployInProgress) {
                lifecycleScope.launch {
                    val count = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        val compiler = ConduitCubeCompiler(this@ConsoleActivity, supervisor, synthGenerator)
                        ConduitAdapterStore.saveAsBlueprint(this@ConsoleActivity, syncSource, hwSig)
                        var n = 0
                        if (savedAdapter == null && isDistroInstalled) {
                            if (compiler.cloneFromBlueprint(syncSource, activeDef, activeCfg, caps, prefs, overwriteAdvanced = false) != null) n++
                        }
                        n + compiler.cloneBlueprintToInstalledDistros(
                            blueprint = syncSource,
                            catalog = catalog,
                            prefs = prefs,
                            caps = caps,
                            overwriteAdvanced = false /* R14 (audit M-43/UI-4): the SAME tap used overwrite=false for the active distro but true for every other installed one — silently destroying per-distro Advanced Workbench overrides the README promises persist. Every automatic lane uses false; a bulk clone must not be the one clobbering path. */
                        ) { line -> runOnUiThread { appendShellLine(line) } }
                    }
                    Toast.makeText(
                        this@ConsoleActivity,
                        if (count > 0) "Cloned Master Blueprint to $count installed distro(s)." else "All installed distros already match Master Blueprint.",
                        Toast.LENGTH_LONG
                    ).show()
                    refreshAllUi()
                }
            }
        }
        if (ConduitAdapterStore.hasPrevious(this, activeDef.id)) {
            adapterBtns += makeActionButton("Rollback Previous", BtnTone.OUTLINED, enabled = isDistroInstalled && !deployInProgress) {
                // copy+rename, runtime compile, vault fingerprint scan and prefs writes all
                // leave the click thread.
                lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val restored = ConduitAdapterStore.rollbackToPrevious(this@ConsoleActivity, activeDef.id)
                    if (restored != null) {
                        // The runtime compile, vault fingerprint scan and prefs writes are
                        // ALL background work — they previously ran on Main, the exact
                        // multi-second freeze this button's fix claimed to remove.
                        val compiler = ConduitCubeCompiler(this@ConsoleActivity, supervisor, synthGenerator)
                        compiler.compileAdapterIntoRuntime(restored, EntropicContracts.nodeRuntimeDir(this@ConsoleActivity, activeDef.id))
                        val fp = hardwareProbe.computeFingerprint(activeDef.mesaAbiKey, supervisor.vaultManager)
                        prefs.latchResolvedPipe(activeDef.id, restored.resolvedGpuPipe, restored.verifiedRenderer, fp, activeDef.defaultDe)
                        prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) {
                            it.copy(
                                latchedDisplayDriver = restored.resolvedDisplayDriver,
                                displayDriverSummary = "Rolled back: ${restored.scorecard.percentage}% (${restored.verifiedRenderer.take(28)})"
                            )
                        }
                    }
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        if (restored != null) {
                            Toast.makeText(this@ConsoleActivity, "Restored previous Primary Adapter (${restored.scorecard.percentage}%).", Toast.LENGTH_LONG).show()
                            refreshAllUi()
                        } else {
                            Toast.makeText(this@ConsoleActivity, "No previous adapter backup available.", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        adapterCard.addView(makeScrollableButtonRow(adapterBtns))
        addCollapsibleSettingsSection(container, "adapter", "Hardware adapter", "Quick & advanced Conduit Cube calibration", adapterCard)

        val driverCard = makeCardLayout()
        driverCard.addView(sectionHeader("Display Driver & Elimination Chamber"))
        val activeDrv = if (activeCfg.displayDriver != DisplayDriver.AUTO) {
            activeCfg.displayDriver
        } else {
            activeCfg.latchedDisplayDriver ?: DisplayDriver.X11_ZINK_HWC
        }
        driverCard.addView(TextView(this).apply {
            val chamberLine = if (chamber != null) {
                "Chamber Verified: ${chamber.compactSummary()}"
            } else {
                "Run Adapter Build or Elimination Chamber to test & filter unsupported drivers on this device."
            }
            text = "Policy: ${activeCfg.displayDriver.displayLabel}  •  Active: ${activeDrv.displayLabel}\n$chamberLine"
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_secondary))
            textSize = 11.5f
            setPadding(0, dp(2), 0, dp(6))
        })

        for (drv in DisplayDriver.entries) {
            val chEntry = if (drv == DisplayDriver.AUTO) null else chamber?.driverEntry(drv)
            val eliminated = chEntry != null && !chEntry.supported
            val verified = chEntry != null && chEntry.supported
            val isPolicySelected = activeCfg.displayDriver == drv
            val isActiveDriver = activeDrv == drv && activeCfg.displayDriver == DisplayDriver.AUTO
            val rowCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(ContextCompat.getColor(context, R.color.entropic_bg))
                setPadding(dp(10), dp(8), dp(10), dp(8))
                alpha = if (eliminated) 0.38f else 1.0f
                isEnabled = !eliminated
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(5) }
            }
            val badge = when {
                eliminated -> "ELIMINATED"
                isPolicySelected -> "SELECTED"
                isActiveDriver -> "ACTIVE (AUTO)"
                verified -> "VERIFIED"
                drv == DisplayDriver.AUTO -> "RECOMMENDED"
                else -> "UNTESTED"
            }
            rowCard.addView(TextView(this).apply {
                text = "${drv.displayLabel}  •  $badge"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(
                    ContextCompat.getColor(
                        context,
                        when {
                            eliminated -> R.color.entropic_crimson
                            isPolicySelected || isActiveDriver -> R.color.entropic_cyan
                            verified || drv == DisplayDriver.AUTO -> R.color.entropic_emerald
                            else -> R.color.entropic_text_secondary
                        }
                    )
                )
            })
            val drvRenderer = chEntry?.renderer.orEmpty()
            val drvReason = chEntry?.reason.orEmpty()
            val subLine = when {
                eliminated -> "Blocked by on-device test: $drvReason"
                verified && drvRenderer.isNotBlank() ->
                    "$drvRenderer${if (drvReason.isNotBlank()) " • $drvReason" else ""}"
                verified && drvReason.isNotBlank() -> drvReason
                drv == DisplayDriver.AUTO -> "Automatically chooses the highest-ranked surviving driver."
                else -> "Tap to force this display transport."
            }
            rowCard.addView(TextView(this).apply {
                text = subLine
                textSize = 11f
                setTextColor(ContextCompat.getColor(context, R.color.entropic_text_secondary))
            })
            if (!eliminated) {
                rowCard.setOnClickListener {
                    prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) {
                        it.copy(
                            displayDriver = drv,
                            latchedDisplayDriver = if (drv == DisplayDriver.AUTO) it.latchedDisplayDriver else drv
                        )
                    }
                    Toast.makeText(this, "Display Driver: ${drv.displayLabel}", Toast.LENGTH_SHORT).show()
                    renderSettingsPane(caps)
                }
            }
            driverCard.addView(rowCard)
        }

        val drvBtns = mutableListOf<View>()
        drvBtns += makeActionButton(
            if (chamberInProgress) "Testing Chamber..." else "Run Elimination Chamber",
            BtnTone.PRIMARY,
            enabled = isDistroInstalled && !chamberInProgress && !forensicsInProgress
        ) {
            runEliminationChamberStandalone(activeDef)
        }
        drvBtns += makeActionButton("Run Staging Probe", BtnTone.TONAL) {
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val sc = com.entropic.linux.runtime.DisplayDriverSelector.probeAndSelect(
                    context = this@ConsoleActivity,
                    distro = activeDef,
                    cfg = activeCfg.copy(displayDriver = DisplayDriver.AUTO),
                    caps = caps,
                    effectivePipe = activeCfg.latchedPipe ?: activeCfg.gpuPipe,
                    // The probe runs on IO: route its per-driver diagnostics back to the
                    // shell log on Main (the adapter is Main-confined).
                    onLog = { line -> runOnUiThread { appendShellLine(line) } }
                )
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) {
                        it.copy(
                            displayDriver = DisplayDriver.AUTO,
                            latchedDisplayDriver = sc.selected,
                            displayDriverSummary = sc.summary
                        )
                    }
                    Toast.makeText(this@ConsoleActivity, "Selected: ${sc.selected.displayLabel}", Toast.LENGTH_LONG).show()
                    refreshAllUi()
                }
            }
        }
        driverCard.addView(makeScrollableButtonRow(drvBtns))
        addCollapsibleSettingsSection(container, "driver", "Display driver", "Wayland/X11 transport & Elimination Chamber", driverCard)

        // Dedicated Forensics & Self-Healing Engine tucked cleanly inside Settings (targetable per distro, Kdenlive-agnostic)
        val installedDistros = catalog.allDistros().filter { def ->
            val c = prefs.getDistroConfig(def.id, def.defaultDe)
            c.isDeployed && EntropicContracts.isDistroFilesystemReady(this, def.id)
        }
        val forensicsTarget = installedDistros.firstOrNull { it.id == forensicsTargetDistroId }
            ?: installedDistros.firstOrNull { it.id == activeDef.id }
            ?: installedDistros.firstOrNull()
            ?: activeDef
        forensicsTargetDistroId = forensicsTarget.id

        val forensicsCard = makeCardLayout()
        forensicsCard.addView(sectionHeader("Diagnostics, Forensics & Self-Healing"))
        forensicsCard.addView(TextView(this).apply {
            text = "Target System: ${forensicsTarget.displayName}\n" +
                "Kdenlive-agnostic full-stack self-healer: synthetically tests Audio ALSA, VA-API, SHM, EGL Proxy, " +
                "Vulkan VRAM Layer, Qt6/OpenGL XCB/EGL, Pixel Readback, Primary Adapter & Elimination Chamber, " +
                "automatically repairing faults in-place."
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_secondary))
            textSize = 11.5f
            setPadding(0, dp(2), 0, dp(8))
        })
        val forensicsBtns = mutableListOf<View>()
        forensicsBtns += makeActionButton(
            if (forensicsInProgress) "Self-Healing..." else "Run Self-Healing Forensics",
            BtnTone.PRIMARY,
            enabled = installedDistros.isNotEmpty() && !forensicsInProgress && !chamberInProgress && !deployInProgress
        ) {
            runSelfHealForensics(forensicsTarget)
        }
        if (installedDistros.size > 1) {
            forensicsBtns += makeActionButton("Target: ${forensicsTarget.displayName}", BtnTone.TONAL) {
                val names = installedDistros.map { it.displayName }.toTypedArray()
                val curIdx = installedDistros.indexOfFirst { it.id == forensicsTarget.id }.coerceAtLeast(0)
                AlertDialog.Builder(this)
                    .setTitle("Select Forensics Target System")
                    .setSingleChoiceItems(names, curIdx) { dlg, which ->
                        forensicsTargetDistroId = installedDistros[which].id
                        dlg.dismiss()
                        renderSettingsPane(caps)
                    }
                    .setNegativeButton("Close", null)
                    .show().also { trackDialog(it) }
            }
        }
        forensicsBtns += makeActionButton("Export Session Snapshot", BtnTone.OUTLINED) {
            exportSessionSnapshot(forensicsTarget)
        }
        forensicsCard.addView(makeScrollableButtonRow(forensicsBtns))
        addCollapsibleSettingsSection(container, "forensics", "Diagnostics & logs", "Capture traces, reports, health exports", forensicsCard)

        val vramCard = makeCardLayout()
        vramCard.addView(sectionHeader("Graphics Memory (VRAM) & GUI Skin"))
        val activeDrvForVram = if (activeCfg.displayDriver != com.entropic.linux.data.DisplayDriver.AUTO) {
            activeCfg.displayDriver
        } else {
            activeCfg.latchedDisplayDriver ?: com.entropic.linux.data.DisplayDriver.X11_ZINK_HWC
        }
        val vramPlan = com.entropic.linux.runtime.VramBudgetPolicy.resolvePlan(
            caps = caps,
            distro = activeDef,
            cfg = activeCfg,
            activePipe = activeCfg.latchedPipe ?: activeCfg.gpuPipe,
            activeDriver = activeDrvForVram
        )
        vramCard.addView(TextView(this).apply {
            val skinTag = when (activeCfg.guiTier) {
                com.entropic.linux.data.GuiTier.ENTROPIC -> "Entropic Datum"
                com.entropic.linux.data.GuiTier.FAT -> "Fat GUI (${if (activeCfg.guiWmSafe) "Class A Safe" else "Class B Accelerated"})"
                com.entropic.linux.data.GuiTier.THIN -> "Thin GUI (Fast lightweight)"
            }
            text = "${vramPlan.summary}\nEnforcement: ${activeCfg.vramEnforcement.displayLabel}\nGUI tier: $skinTag"
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_secondary))
            textSize = 12f
            setPadding(0, dp(2), 0, dp(8))
        })
        val vramBtns = mutableListOf<View>()
        vramBtns += makeActionButton("Pick VRAM (${vramPlan.resolvedVramMb} MB)", BtnTone.PRIMARY) {
            val choices = mutableListOf<Pair<String, Int>>()
            choices += "Auto (Recommended: ${vramPlan.algorithmicDefaultMb} MB)" to 0
            for (rung in com.entropic.linux.runtime.VramBudgetPolicy.RUNGS_MB) {
                val tag = when {
                    rung > vramPlan.maxSafeVramMb -> "$rung MB  [Locked — exceeds safe RAM cap]"
                    rung < vramPlan.guiFloorMb -> "$rung MB  [Below ${activeCfg.guiTier.shortBadge} floor]"
                    else -> "$rung MB"
                }
                choices += tag to rung
            }
            val currentIdx = choices.indexOfFirst { it.second == activeCfg.vramBudgetMb }.coerceAtLeast(0)
            AlertDialog.Builder(this)
                .setTitle("VRAM Allocation (${activeDef.displayName})")
                .setSingleChoiceItems(choices.map { it.first }.toTypedArray(), currentIdx) { dlg, idx ->
                    val chosenMb = choices[idx].second
                    if (chosenMb > vramPlan.maxSafeVramMb) {
                        Toast.makeText(this, "Locked above ${vramPlan.maxSafeVramMb} MB to prevent Android LMKD kills.", Toast.LENGTH_LONG).show()
                        return@setSingleChoiceItems
                    }
                    if (chosenMb > 0 && chosenMb < vramPlan.guiFloorMb) {
                        Toast.makeText(this, "Minimum for ${activeCfg.guiTier.shortBadge} is ${vramPlan.guiFloorMb} MB.", Toast.LENGTH_LONG).show()
                        return@setSingleChoiceItems
                    }
                    prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) { it.copy(vramBudgetMb = chosenMb) }
                    dlg.dismiss()
                    Toast.makeText(
                        this,
                        if (chosenMb == 0) "VRAM set to Auto (${vramPlan.algorithmicDefaultMb} MB)." else "VRAM set to $chosenMb MB (applies on next launch).",
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshAllUi()
                }
                .setNegativeButton("Close", null)
                .show().also { trackDialog(it) }
        }
        vramBtns += makeActionButton(
            if (activeCfg.vramEnforcement == com.entropic.linux.data.VramEnforcement.STRICT) "Wall: Strict" else "Wall: Advisory",
            BtnTone.TONAL
        ) {
            val next = if (activeCfg.vramEnforcement == com.entropic.linux.data.VramEnforcement.STRICT) {
                com.entropic.linux.data.VramEnforcement.ADVISORY
            } else {
                com.entropic.linux.data.VramEnforcement.STRICT
            }
            prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) { it.copy(vramEnforcement = next) }
            Toast.makeText(this, "VRAM Enforcement: ${next.displayLabel}", Toast.LENGTH_SHORT).show()
            refreshAllUi()
        }
        vramBtns += makeActionButton("GUI tier: ${activeCfg.guiTier.shortBadge}", BtnTone.OUTLINED) {
            val options = mutableListOf<Pair<String, GuiTier>>()
            options += GuiTier.ENTROPIC.displayLabel to GuiTier.ENTROPIC
            options += GuiTier.THIN.displayLabel to GuiTier.THIN
            if (activeDef.supportsFatGui) {
                options += GuiTier.FAT.displayLabel to GuiTier.FAT
            }
            val currentIdx = options.indexOfFirst { it.second == activeCfg.guiTier }.coerceAtLeast(0)
            AlertDialog.Builder(this)
                .setTitle("GUI tier — ${activeDef.displayName}")
                .setSingleChoiceItems(options.map { it.first }.toTypedArray(), currentIdx) { dlg, idx ->
                    dlg.dismiss()
                    val chosen = options[idx].second
                    if (chosen != activeCfg.guiTier || chosen == GuiTier.FAT) {
                        applyGuiTierForDistro(activeDef, chosen)
                    }
                }
                .setNegativeButton("Close", null)
                .show().also { trackDialog(it) }
        }
        if (activeDef.supportsFatGui &&
            activeCfg.guiTier == GuiTier.FAT &&
            activeCfg.isDeployed &&
            EntropicContracts.isDistroFilesystemReady(this, activeDef.id)
        ) {
            vramBtns += makeActionButton("Rebuild full Fat GUI", BtnTone.TONAL) {
                applyGuiTierForDistro(activeDef, GuiTier.FAT)
            }
        }
        vramCard.addView(makeScrollableButtonRow(vramBtns))
        addCollapsibleSettingsSection(container, "vram", "Memory & VRAM", "UMA limits, shader cache, process caps", vramCard)

        val catalogCard = makeCardLayout()
        catalogCard.addView(sectionHeader("More Systems & Offline Files"))
        catalogCard.addView(CheckBox(this).apply {
            text = "Show all 3 extended-tier Linux systems (Alpine, Chimera, Gentoo) — software-only musl desktops and the Gentoo toolchain sandbox"
            isChecked = global.showExpandableDistros
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            textSize = 12.5f
            setOnCheckedChangeListener { _, checked ->
                prefs.updateGlobalSettings { it.copy(showExpandableDistros = checked) }
                refreshAllUi()
            }
        })
        val regInput = EditText(this).apply {
            hint = "Custom catalog URL (optional)"
            setText(global.customRegistryUrl)
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.entropic_text_muted))
            textSize = 12f
            tag = SK_REG_URL /* R15 (audit F-22) */
            settingsInputSeeds[SK_REG_URL] = global.customRegistryUrl
        }
        val localRootfsInput = EditText(this).apply {
            hint = "Offline system archive path (optional)"
            setText(activeCfg.localRootfsPath)
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.entropic_text_muted))
            textSize = 12f
            tag = SK_LOCAL_ROOTFS /* R15 (audit F-22) */
            settingsInputSeeds[SK_LOCAL_ROOTFS] = activeCfg.localRootfsPath
        }
        val localMesaInput = EditText(this).apply {
            hint = "Offline Adreno driver archive path (optional)"
            setText(activeCfg.localMesaPath)
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.entropic_text_muted))
            textSize = 12f
            tag = SK_LOCAL_MESA /* R15 (audit F-22) */
            settingsInputSeeds[SK_LOCAL_MESA] = activeCfg.localMesaPath
        }
        val localPanvkInput = EditText(this).apply {
            hint = "Offline Mali driver archive path (optional)"
            setText(activeCfg.localPanvkPath)
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.entropic_text_muted))
            textSize = 12f
            tag = SK_LOCAL_PANVK /* R15 (audit F-22) */
            settingsInputSeeds[SK_LOCAL_PANVK] = activeCfg.localPanvkPath
        }
        catalogCard.addView(regInput)
        catalogCard.addView(localRootfsInput)
        catalogCard.addView(localMesaInput)
        catalogCard.addView(localPanvkInput)
        catalogCard.addView(makeScrollableButtonRow(listOf(
            makeActionButton("Save Paths", BtnTone.TONAL) {
                prefs.updateGlobalSettings { it.copy(customRegistryUrl = regInput.text.toString().trim()) }
                prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) {
                    it.copy(
                        localRootfsPath = localRootfsInput.text.toString().trim(),
                        localMesaPath = localMesaInput.text.toString().trim(),
                        localPanvkPath = localPanvkInput.text.toString().trim()
                    )
                }
                Toast.makeText(this, "Saved.", Toast.LENGTH_SHORT).show()
            },
            makeActionButton("Re-run Setup Wizard", BtnTone.OUTLINED) {
                prefs.updateGlobalSettings { it.copy(onboardingComplete = false) }
                startActivity(Intent(this, com.entropic.linux.ui.landing.OnboardingActivity::class.java))
                finish()
            },
            makeActionButton("Refresh Catalog", BtnTone.OUTLINED) {
                prefs.updateGlobalSettings { it.copy(customRegistryUrl = regInput.text.toString().trim()) }
                lifecycleScope.launch {
                    val res = resolver.refreshRemoteRegistry { line -> runOnUiThread { appendShellLine(line) } }
                    Toast.makeText(this@ConsoleActivity, res.getOrElse { "Update failed: ${it.message}" }, Toast.LENGTH_LONG).show()
                }
            }
        )))
        addCollapsibleSettingsSection(container, "catalog", "Catalog & updates", "Distro registry, mirror sync, app updates", catalogCard)

        // R15 (audit F-22): restore the drafts snapshotted above the rebuild.
        restoreSettingsInputDrafts(container)
    }

    /**
     * R15 (audit F-22): unsaved-draft preservation for the Settings pane's tagged text
     * inputs. Every "sk:"-tagged EditText registers its seed (the prefs value it was
     * created with) at creation time; a rebuild snapshots inputs whose text drifted from
     * the seed and re-applies them after the pane is re-rendered. A draft whose text now
     * equals the fresh seed (the user pressed Save in between) is consumed.
     */
    private val settingsInputSeeds = HashMap<String, String>()
    private val settingsInputDrafts = HashMap<String, String>()

    private fun snapshotSettingsInputDrafts(container: ViewGroup) {
        for (i in 0 until container.childCount) {
            val c = container.getChildAt(i) ?: continue
            when (c) {
                is EditText -> {
                    val key = c.tag as? String ?: continue
                    if (!key.startsWith("sk:")) continue
                    val seed = settingsInputSeeds[key] ?: continue
                    if (c.text.toString() != seed) settingsInputDrafts[key] = c.text.toString()
                    else settingsInputDrafts.remove(key)
                }
                is ViewGroup -> snapshotSettingsInputDrafts(c)
            }
        }
    }

    private fun restoreSettingsInputDrafts(container: ViewGroup) {
        for (i in 0 until container.childCount) {
            val c = container.getChildAt(i) ?: continue
            when (c) {
                is EditText -> {
                    val key = c.tag as? String ?: continue
                    if (!key.startsWith("sk:")) continue
                    val draft = settingsInputDrafts[key] ?: continue
                    if (c.text.toString() != draft) {
                        c.setText(draft)
                        c.setSelection(draft.length)
                    } else {
                        settingsInputDrafts.remove(key)
                    }
                }
                is ViewGroup -> restoreSettingsInputDrafts(c)
            }
        }
    }

    private fun checkCrashTombstone() {
        val tombstone = prefs.consumeCrashTombstone() ?: return
        val distroId = tombstone.optString("distro_id")
        val code = tombstone.optInt("exit_code")
        val curPhase = EntropicContracts.readSessionPhase(this)
        if (code == 0 || curPhase == EntropicSessionService.PHASE_STOPPING || curPhase == EntropicSessionService.PHASE_PAUSED) return
        val tail = tombstone.optString("stderr_tail")
        val def = catalog.findById(distroId)

        appendShellLine("[NOTICE] Desktop closed unexpectedly (code $code)")
        tail.lines().takeLast(12).forEach { appendShellLine(it) }

        // Register in activeConsoleAlert so maybePromptFirstLaunchAdapterSetup() and every other
        // single-alert guard see it: previously this dialog stacked invisibly below the
        // adapter-setup popup and dismissing one revealed the other with stale state.
        // R7-12: take over the slot the same way showVerboseSystemPopup does — dismiss the
        // previous occupant before assigning, so the tombstone can never land on top of a
        // live heal popup (or vice versa).
        runCatching { activeConsoleAlert?.dismiss() }
        activeConsoleAlert = AlertDialog.Builder(this)
            .setTitle("Linux Closed Unexpectedly")
            .setMessage("The last desktop session stopped early (code $code). Run System Check to find and fix the issue automatically, or open in Safe Mode.")
            .setPositiveButton("Check & Fix") { _, _ ->
                def?.let { runGuidedSystemCheck(it, DiagScope.FULL_ALL) }
            }
            .setNeutralButton("Open Safe Mode") { _, _ ->
                def?.let { launchDistro(it, safeGraphics = true, forceProot = true, mode = LaunchMode.DESKTOP) }
            }
            .setNegativeButton("Dismiss", null)
            .show().also { trackDialog(it) }
    }

    private fun appendShellLine(line: String) {
        shellAdapter.appendLine(line)
        val count = shellAdapter.itemCount
        if (count > 0) rvShellLogs.scrollToPosition(count - 1)
    }

    private fun bannerText(msg: String, colorRes: Int): TextView = TextView(this).apply {
        text = msg
        setTextColor(ContextCompat.getColor(context, colorRes))
        setBackgroundResource(R.drawable.bg_card_surface)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        textSize = 12.5f
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) }
    }

    private fun makeActionButton(
        label: String,
        tone: BtnTone,
        enabled: Boolean = true,
        onClick: () -> Unit
    ): MaterialButton {
        val cyan = ContextCompat.getColor(this, R.color.entropic_cyan)
        val bgDark = ContextCompat.getColor(this, R.color.entropic_bg)
        val surfaceHigh = ContextCompat.getColor(this, R.color.entropic_surface_elevated)
        val border = ContextCompat.getColor(this, R.color.entropic_border)
        val primaryText = ContextCompat.getColor(this, R.color.entropic_text_primary)
        val crimson = ContextCompat.getColor(this, R.color.entropic_crimson)

        return MaterialButton(this).apply {
            text = label
            isAllCaps = false
            isEnabled = enabled
            textSize = 12.5f
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(38)
            minimumHeight = dp(38)
            cornerRadius = dp(2)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            when (tone) {
                BtnTone.PRIMARY -> {
                    backgroundTintList = ColorStateList.valueOf(cyan)
                    setTextColor(bgDark)
                    strokeWidth = 0
                }
                BtnTone.TONAL -> {
                    backgroundTintList = ColorStateList.valueOf(surfaceHigh)
                    setTextColor(primaryText)
                    strokeColor = ColorStateList.valueOf(border)
                    strokeWidth = dp(1)
                }
                BtnTone.OUTLINED -> {
                    backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                    setTextColor(cyan)
                    strokeColor = ColorStateList.valueOf(border)
                    strokeWidth = dp(1)
                }
                BtnTone.DANGER -> {
                    backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                    setTextColor(crimson)
                    strokeColor = ColorStateList.valueOf(crimson)
                    strokeWidth = dp(1)
                }
            }
            if (!enabled) alpha = 0.45f
            setOnClickListener { onClick() }
        }
    }

    private fun makeScrollableButtonRow(buttons: List<View>): HorizontalScrollView {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        buttons.forEachIndexed { idx, btn ->
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { if (idx < buttons.lastIndex) marginEnd = dp(8) }
            row.addView(btn, lp)
        }
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            addView(row)
        }
    }

    private fun makeTwoColumnGrid(buttons: List<View>): LinearLayout {
        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        var i = 0
        while (i < buttons.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            row.addView(buttons[i], LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4)
            })
            if (i + 1 < buttons.size) {
                row.addView(buttons[i + 1], LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(4)
                })
            } else {
                row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply {
                    marginStart = dp(4)
                })
            }
            grid.addView(row)
            i += 2
        }
        return grid
    }

    private fun makeCardLayout(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.bg_card_surface)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) }
    }

    private fun sectionHeader(label: String): TextView = TextView(this).apply {
        text = label
        setTextColor(ContextCompat.getColor(context, R.color.entropic_cyan))
        textSize = 14.5f
        setTypeface(null, Typeface.BOLD)
        setPadding(0, 0, 0, dp(8))
    }

    private fun openDistroCustomizer(def: DistroDefinition) {
        DistroIconCustomizer.show(
            activity = this,
            scope = lifecycleScope,
            def = def,
            prefs = prefs,
            aliasManager = aliasManager,
            onUpdated = { refreshAllUi() }
        )
    }

    private fun addInteractionAndRadioCard(container: LinearLayout, caps: DeviceCaps) {
        val s = InteractionStore.load(this)
        val card = makeCardLayout()
        card.addView(sectionHeader("Interaction, Camera & Radio Pass-Through"))
        card.addView(TextView(this).apply {
            text = "Pointer: ${s.touchMode.label} • Speed: ${String.format(Locale.US, "%.2fx", s.trackpadSensitivity)} • Webcam: ${s.cameraLens.replaceFirstChar { it.uppercase(Locale.US) }}"
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_secondary))
            textSize = 12f
            setPadding(0, 0, 0, dp(6))
        })
        card.addView(TextView(this).apply {
            text = s.touchMode.summary
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_muted))
            textSize = 11.5f
            setPadding(0, 0, 0, dp(8))
        })

        card.addView(makeScrollableButtonRow(TouchControlMode.entries.map { mode ->
            makeActionButton(mode.label, if (s.touchMode == mode) BtnTone.PRIMARY else BtnTone.OUTLINED) {
                InteractionStore.save(this, s.copy(touchMode = mode))
                renderSettingsPane(caps)
            }
        }))

        card.addView(makeScrollableButtonRow(listOf(
            makeActionButton("Speed: ${String.format(Locale.US, "%.2fx", s.trackpadSensitivity)}", BtnTone.TONAL) {
                val next = when {
                    s.trackpadSensitivity < 1.1f -> 1.35f
                    s.trackpadSensitivity < 1.5f -> 1.65f
                    s.trackpadSensitivity < 2.0f -> 2.20f
                    s.trackpadSensitivity < 2.7f -> 2.85f
                    else -> 0.95f
                }
                InteractionStore.save(this, s.copy(trackpadSensitivity = next))
                renderSettingsPane(caps)
            },
            makeActionButton("Cam: ${s.cameraLens.replaceFirstChar { it.uppercase(Locale.US) }}", BtnTone.TONAL) {
                val nextLens = when (s.cameraLens) { "front" -> "back"; "back" -> "off"; else -> "front" }
                InteractionStore.save(this, s.copy(cameraLens = nextLens))
                val activeId = globalSettingsCached().activeDistroId
                EntropicContracts.writeTextAtomic(File(EntropicContracts.nodeRuntimeDir(this, activeId), "cam.cfg"), "$nextLens\n")
                EntropicContracts.writeTextAtomic(File(EntropicContracts.entropicRuntimeDir(this), "cam.cfg"), "$nextLens\n")
                if (EntropicContracts.isDistroLive(this, activeId)) {
                    startService(Intent(this, EntropicSessionService::class.java).apply {
                        action = EntropicContracts.ACTION_UPDATE_CAMERA
                        putExtra(EntropicContracts.EXTRA_DISTRO_ID, activeId)
                        putExtra(EntropicContracts.EXTRA_CAMERA_LENS, nextLens)
                    })
                }
                renderSettingsPane(caps)
            },
            makeActionButton("Grant Cam/Wi-Fi/BT", BtnTone.OUTLINED) { requestHardwarePermissions() },
            makeActionButton("Wi-Fi Sheet", BtnTone.OUTLINED) { HostRadioBridge.openWifiPanel(this) },
            makeActionButton("Bluetooth", BtnTone.OUTLINED) { HostRadioBridge.openBluetoothSettings(this) }
        )))

        card.addView(CheckBox(this).apply {
            text = "4-finger bonk toggles keyboard (never auto-pops on text boxes)"
            isChecked = s.fourFingerKeyboard
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            textSize = 12.5f
            setOnCheckedChangeListener { _, checked ->
                InteractionStore.save(this@ConsoleActivity, InteractionStore.load(this@ConsoleActivity).copy(fourFingerKeyboard = checked))
            }
        })
        card.addView(CheckBox(this).apply {
            text = "Show ESC / TAB / CTRL / ALT / Arrow strip above keyboard"
            isChecked = s.showModifierStrip
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            textSize = 12.5f
            setOnCheckedChangeListener { _, checked ->
                InteractionStore.save(this@ConsoleActivity, InteractionStore.load(this@ConsoleActivity).copy(showModifierStrip = checked))
            }
        })
        card.addView(CheckBox(this).apply {
            text = "Natural 2-finger scrolling"
            isChecked = s.naturalScroll
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            textSize = 12.5f
            setOnCheckedChangeListener { _, checked ->
                InteractionStore.save(this@ConsoleActivity, InteractionStore.load(this@ConsoleActivity).copy(naturalScroll = checked))
            }
        })
        card.addView(CheckBox(this).apply {
            text = "Single-finger tap to click"
            isChecked = s.tapToClick
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            textSize = 12.5f
            setOnCheckedChangeListener { _, checked ->
                InteractionStore.save(this@ConsoleActivity, InteractionStore.load(this@ConsoleActivity).copy(tapToClick = checked))
            }
        })
        container.addView(card)
    }

    private fun addFolderMountsCard(container: LinearLayout, activeDef: DistroDefinition, caps: DeviceCaps) {
        val cfg = prefs.getDistroConfig(activeDef.id, activeDef.defaultDe)
        val card = makeCardLayout()
        card.addView(sectionHeader("Android Folder Mounts (${cfg.customLabel.ifBlank { activeDef.displayName }})"))
        card.addView(TextView(this).apply {
            text = "Expose specific Android folders straight into Home (/home/entropic) or /mnt via PRoot bind mounts. Changes apply on next desktop start."
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_secondary))
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        })

        if (cfg.customMounts.isEmpty()) {
            card.addView(TextView(this).apply {
                text = "No custom folders added yet (default /sdcard mount remains active)."
                setTextColor(ContextCompat.getColor(context, R.color.entropic_text_muted))
                textSize = 12f
                setPadding(0, 0, 0, dp(8))
            })
        } else {
            cfg.customMounts.forEachIndexed { idx, rule ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundColor(ContextCompat.getColor(context, R.color.entropic_bg))
                    setPadding(dp(10), dp(6), dp(8), dp(6))
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) }
                }
                row.addView(TextView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    text = "${rule.hostPath}\n  -> ${rule.guestPath()}"
                    setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
                    textSize = 11.5f
                })
                row.addView(makeActionButton("Remove", BtnTone.DANGER) {
                    prefs.updateDistroConfig(activeDef.id, activeDef.defaultDe) { cur ->
                        cur.copy(customMounts = cur.customMounts.filterIndexed { i, _ -> i != idx })
                    }
                    renderSettingsPane(caps)
                })
                card.addView(row)
            }
        }

        card.addView(makeScrollableButtonRow(listOf(
            makeActionButton("Pick Android Folder", BtnTone.PRIMARY) {
                runCatching { folderPickerLauncher.launch(null) }
                    .onFailure { promptManualFolderPath() }
            },
            makeActionButton("Type Path", BtnTone.OUTLINED) { promptManualFolderPath() }
        )))
        container.addView(card)
    }

    private fun handlePickedFolderUri(uri: Uri) {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull().orEmpty()
        val resolvedPath = when {
            docId.startsWith("primary:") -> {
                val sub = docId.removePrefix("primary:").trim('/')
                if (sub.isEmpty()) "/storage/emulated/0" else "/storage/emulated/0/$sub"
            }
            docId.contains(":") -> {
                val vol = docId.substringBefore(':')
                val sub = docId.substringAfter(':').trim('/')
                if (sub.isEmpty()) "/storage/$vol" else "/storage/$vol/$sub"
            }
            else -> ""
        }
        if (resolvedPath.isBlank() || !File(resolvedPath).isDirectory) {
            Toast.makeText(this, "Could not map folder URI directly; enter path manually.", Toast.LENGTH_LONG).show()
            promptManualFolderPath(resolvedPath)
            return
        }
        promptMountDestination(resolvedPath)
    }

    private fun promptManualFolderPath(prefill: String = "/storage/emulated/0/Download") {
        val input = EditText(this).apply {
            setText(prefill)
            hint = "/storage/emulated/0/Projects"
        }
        AlertDialog.Builder(this)
            .setTitle("Android Folder Path")
            .setView(input)
            .setPositiveButton("Next") { _, _ ->
                val p = input.text.toString().trim()
                if (p.isNotBlank() && File(p).isDirectory) {
                    promptMountDestination(p)
                } else {
                    Toast.makeText(this, "Folder not found: $p", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show().also { trackDialog(it) }
    }

    private fun promptMountDestination(hostPath: String) {
        val activeDef = activeDistroDef()
        val defaultName = File(hostPath).name.ifBlank { "android" }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        layout.addView(TextView(this).apply {
            text = "Source: $hostPath"
            textSize = 12f
        })
        val nameInput = EditText(this).apply {
            hint = "Folder name inside Linux"
            setText(defaultName)
        }
        layout.addView(nameInput)
        AlertDialog.Builder(this)
            .setTitle("Where Should This Mount?")
            .setView(layout)
            .setPositiveButton("Mount in Home") { _, _ ->
                saveFolderMount(activeDef, hostPath, MountTargetRoot.HOME, nameInput.text.toString())
            }
            .setNeutralButton("Mount in /mnt") { _, _ ->
                saveFolderMount(activeDef, hostPath, MountTargetRoot.MNT, nameInput.text.toString())
            }
            .setNegativeButton("Cancel", null)
            .show().also { trackDialog(it) }
    }

    private fun saveFolderMount(def: DistroDefinition, hostPath: String, root: MountTargetRoot, rawName: String) {
        val rule = FolderMountRule(hostPath = hostPath, targetRoot = root, mountName = rawName.ifBlank { File(hostPath).name })
        prefs.updateDistroConfig(def.id, def.defaultDe) { cur ->
            val filtered = cur.customMounts.filterNot { it.hostPath == rule.hostPath && it.targetRoot == rule.targetRoot }
            cur.copy(customMounts = filtered + rule)
        }
        Toast.makeText(this, "Added mount -> ${rule.guestPath()}", Toast.LENGTH_LONG).show()
        refreshAllUi()
    }

    private fun requestHardwarePermissions() {
        val perms = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_CONNECT
            perms += Manifest.permission.BLUETOOTH_SCAN
        }
        hwPermLauncher.launch(perms.toTypedArray())
    }

    private fun togglePauseFromConsole(targetDistroId: String? = null) {
        val phase = EntropicContracts.readSessionPhase(this)
        val isPaused = (phase == EntropicSessionService.PHASE_PAUSED)
        startService(Intent(this, EntropicSessionService::class.java).apply {
            action = if (isPaused) EntropicContracts.ACTION_RESUME_SESSION else EntropicContracts.ACTION_PAUSE_SESSION
            if (!targetDistroId.isNullOrBlank()) putExtra(EntropicContracts.EXTRA_DISTRO_ID, targetDistroId)
        })
        appendShellLine(if (isPaused) "[SYSTEM] Resuming Linux hydrant..." else "[SYSTEM] Suspending Linux hydrant (RAM preserved, 0% CPU)...")
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.delay(350L)
            DistroStateHub.refreshNow(this@ConsoleActivity)
            kotlinx.coroutines.delay(750L)
            DistroStateHub.refreshNow(this@ConsoleActivity)
        }
    }

    /** R7-13: one confirmation before any shutdown lane loses a live/paused node's state. */
    private fun confirmShutdownFromConsole(title: String, onConfirmed: () -> Unit) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage("Shutting down syncs the guest filesystem and closes the session — any unsaved work inside Linux is lost. Continue?")
            .setPositiveButton("Shut Down") { _, _ -> onConfirmed() }
            .setNegativeButton("Cancel", null)
            .show().also { trackDialog(it) }
    }

    private fun sendGracefulShutdownFromConsole(targetDistroId: String? = null, stopAll: Boolean = false) {
        startService(Intent(this, EntropicSessionService::class.java).apply {
            action = if (stopAll) EntropicContracts.ACTION_SHUTDOWN_ALL else EntropicContracts.ACTION_GRACEFUL_SHUTDOWN
            if (!stopAll && !targetDistroId.isNullOrBlank()) putExtra(EntropicContracts.EXTRA_DISTRO_ID, targetDistroId)
        })
        appendShellLine(if (stopAll) "[SYSTEM] Stopping all Linux hydrants safely..." else "[SYSTEM] Graceful shutdown initiated (syncing guest filesystem)...")
        Toast.makeText(this, if (stopAll) "Stopping all Linux nodes..." else "Shutting down Linux safely...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.delay(450L)
            DistroStateHub.refreshNow(this@ConsoleActivity)
            kotlinx.coroutines.delay(1000L)
            DistroStateHub.refreshNow(this@ConsoleActivity)
        }
    }

    private fun addLiveSessionBar(container: LinearLayout) {
        // R7-10 (F8c): this bar ran two whole-file reads + JSONObject parses on the MAIN
        // thread every 1.5 s tick (ACTIVE_STATE_FILE + FILE_NODES_STATE). The 1.5 s
        // DistroStateHub poll already carries the same data off the IO dispatcher in
        // latestSnapshot.liveHydrants — render from that. The one-shot refreshNow below
        // only fires before the first poll lands (same pattern as renderDistrosPane).
        if (!EntropicContracts.isSessionLive(this)) return
        val hydrants = (latestSnapshot.takeIf { it.revision > 0L } ?: DistroStateHub.refreshNow(this)).liveHydrants
        if (hydrants.isEmpty()) return
        val activeHydrant = hydrants.firstOrNull { it.distroId == globalSettingsCached().activeDistroId }
            ?: hydrants.first()
        val phase = activeHydrant.phase
        if (phase == EntropicSessionService.PHASE_STOPPED) return
        val distroId = activeHydrant.distroId
        val def = catalog.findById(distroId)
        val cfg = def?.let { prefs.getDistroConfig(it.id, it.defaultDe) }
        val label = cfg?.customLabel?.ifBlank { def.displayName } ?: activeHydrant.distroName.ifBlank { distroId }
        val isPaused = (phase == EntropicSessionService.PHASE_PAUSED)
        val nodeCount = hydrants.size

        val bar = makeCardLayout()
        val extraNodes = if (nodeCount > 1) " • $nodeCount hydrants live" else ""
        bar.addView(TextView(this).apply {
            text = "$label • ${phase.lowercase().replaceFirstChar { it.uppercase() }}$extraNodes"
            setTextColor(ContextCompat.getColor(context, if (isPaused) R.color.entropic_amber else R.color.entropic_emerald))
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
        })
        val buttons = mutableListOf(
            makeActionButton("Open Window", BtnTone.PRIMARY) {
                startActivity(Intent(this, DesktopActivity::class.java).apply {
                    putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                    // R7-7: forward the LIVE node's actual mode — without it DesktopActivity
                    // derives the cfg mode and its service re-issue cold-boots a live node
                    // that happens to run in a different mode.
                    EntropicContracts.liveNodeLaunchModeWire(this@ConsoleActivity, distroId)
                        ?.let { putExtra(EntropicSessionService.EXTRA_LAUNCH_MODE, it) }
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                })
            },
            makeActionButton(if (isPaused) "Continue" else "Suspend", BtnTone.TONAL) { togglePauseFromConsole(distroId) },
            // R7-13: shutdown loses unsaved guest work — it was a single tap here (the
            // worst case being a fat-finger on the button row); gate it behind the same
            // kind of confirmation uninstall/reset use.
            makeActionButton("Stop", BtnTone.DANGER) {
                confirmShutdownFromConsole("Shut Down Linux") { sendGracefulShutdownFromConsole(distroId) }
            }
        )
        if (nodeCount > 1) {
            buttons += makeActionButton("Stop All", BtnTone.DANGER) {
                confirmShutdownFromConsole("Stop All Linux Nodes") { sendGracefulShutdownFromConsole(stopAll = true) }
            }
        }
        bar.addView(makeScrollableButtonRow(buttons))
        container.addView(bar)
    }

    private fun applyGuiTierForDistro(def: DistroDefinition, targetTier: GuiTier) {
        if (deployInProgress) {
            Toast.makeText(this, "Wait for the current operation to finish first.", Toast.LENGTH_SHORT).show()
            return
        }
        val caps = hardwareProbe.probe()
        val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
        val elig = com.entropic.linux.runtime.GuiTierSelector.evaluate(caps, def)
        if (targetTier == GuiTier.FAT && !elig.fatClassAEligible) {
            Toast.makeText(this, elig.autoThinReason, Toast.LENGTH_LONG).show()
            return
        }
        prefs.updateGlobalSettings { it.copy(activeDistroId = def.id) }
        if (cfg.isDeployed && EntropicContracts.isDistroFilesystemReady(this, def.id)) {
            if (EntropicContracts.isDistroLive(this, def.id)) {
                showVerboseSystemPopup(
                    title = "Stop ${def.displayName} First",
                    message = "Stop ${def.displayName} before applying ${targetTier.displayLabel} in-place.",
                    actionTaken = "Other suspended distros can stay running; all files in /home/entropic remain untouched."
                )
                return
            }
            deployInProgress = true
            switchTab(NavTab.SHELL)
            shellAdapter.clear()
            appendShellLine("[GUI] Applying ${targetTier.displayLabel} to ${def.displayName} in-place...")
            lifecycleScope.launch {
                val outcome = runCatching {
                    rootfsManager.applyGuiTierInPlace(
                        distro = def,
                        targetTier = targetTier,
                        onLog = { line -> runOnUiThread { appendShellLine(line) } },
                        onStageProgress = { cur, total, label ->
                            runOnUiThread {
                                pbDeployStage.max = total
                                pbDeployStage.progress = cur
                                tvShellStage.text = "GUI Skin $cur/$total — $label"
                            }
                        }
                    )
                }.getOrElse { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err // R14 (audit M-42/UI-3): the R9-20 rethrow every sibling lane has — cancellation (user left the Console mid-apply) must not surface as a scary "GUI tier switch failed: … was cancelled" popup
                    
                    com.entropic.linux.deploy.DeployOutcome(
                        success = false, distroId = def.id, summary = "GUI tier switch failed: ${err.message}"
                    )
                }
                deployInProgress = false
                tvShellStage.text = outcome.summary
                Toast.makeText(this@ConsoleActivity, outcome.summary, Toast.LENGTH_LONG).show()
                if (!outcome.success) {
                    showVerboseSystemPopup(
                        title = "GUI Skin Switch Warning",
                        message = outcome.summary,
                        actionTaken = "Your existing rootfs and /home/entropic were preserved cleanly."
                    )
                }
                refreshAllUi()
            }
        } else {
            prefs.updateDistroConfig(def.id, def.defaultDe) {
                it.copy(
                    guiTier = targetTier,
                    guiWmSafe = (targetTier != GuiTier.FAT) || !elig.fatClassBEligible
                )
            }
            Toast.makeText(this, "GUI Skin set to ${targetTier.displayLabel} (will apply on deploy).", Toast.LENGTH_LONG).show()
            refreshAllUi()
        }
    }

    private fun runEliminationChamberStandalone(def: DistroDefinition) {
        if (chamberInProgress || forensicsInProgress) return
        val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
        if (!cfg.isDeployed || !EntropicContracts.isDistroFilesystemReady(this, def.id)) {
            Toast.makeText(this, "Install ${def.displayName} first before running the Elimination Chamber.", Toast.LENGTH_LONG).show()
            return
        }
        chamberInProgress = true
        prefs.updateGlobalSettings { it.copy(activeDistroId = def.id) }
        switchTab(NavTab.SHELL)
        appendShellLine("[CHAMBER] Running on-device compatibility Elimination Chamber for ${def.displayName}...")
        refreshAllUi()
        lifecycleScope.launch {
            try {
                val caps = hardwareProbe.probe()
                val sealedAd = ConduitAdapterStore.loadPrimary(this@ConsoleActivity, def.id)
                val runner = EliminationChamberRunner(this@ConsoleActivity, supervisor, synthGenerator)
                val report = runner.runChamber(
                    distro = def,
                    cfg = cfg,
                    caps = caps,
                    sealedAdapter = sealedAd,
                    prefs = prefs
                ) { line -> runOnUiThread { appendShellLine(line) } }
                DistroStateHub.refreshNow(this@ConsoleActivity)
                Toast.makeText(
                    this@ConsoleActivity,
                    "Chamber complete: ${report.compactSummary()}",
                    Toast.LENGTH_LONG
                ).show()
                switchTab(NavTab.SETTINGS)
            } catch (err: Throwable) {
                /* R9-20: leaving the screen cancels the job — that is not a failure. */
                if (err is kotlinx.coroutines.CancellationException) throw err
                appendShellLine("[CHAMBER:ERR] ${err.message}")
                Toast.makeText(this@ConsoleActivity, "Chamber failed: ${err.message}", Toast.LENGTH_LONG).show()
            } finally {
                chamberInProgress = false
                refreshAllUi()
            }
        }
    }

    private fun runSelfHealForensics(def: DistroDefinition) {
        if (forensicsInProgress) {
            Toast.makeText(this, "Self-healing forensics already running...", Toast.LENGTH_SHORT).show()
            return
        }
        forensicsInProgress = true
        prefs.updateGlobalSettings { it.copy(activeDistroId = def.id) }
        switchTab(NavTab.SHELL)
        appendShellLine("[FORENSICS] Starting Kdenlive-agnostic full-stack diagnostics & self-healing for ${def.displayName}...")
        refreshAllUi()

        lifecycleScope.launch {
            try {
                val result = forensicsRunner.runSelfHeal(def) { line ->
                    runOnUiThread { appendShellLine(line) }
                }
                Toast.makeText(this@ConsoleActivity, result.headline, Toast.LENGTH_LONG).show()
                showSelfHealOutcomeDialog(def, result)
            } catch (err: Throwable) {
                if (err is kotlinx.coroutines.CancellationException) throw err /* R9-20 */
                appendShellLine("[FORENSICS:ERR] ${err.message}")
                Toast.makeText(this@ConsoleActivity, "Self-healing failed: ${err.message}", Toast.LENGTH_LONG).show()
            } finally {
                forensicsInProgress = false
                refreshAllUi()
            }
        }
    }

    private fun showSelfHealOutcomeDialog(def: DistroDefinition, result: ForensicsSelfHealResult) {
        if (isFinishing || isDestroyed) return
        val scroll = ScrollView(this).apply {
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(TextView(this).apply {
            text = result.headline
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(
                ContextCompat.getColor(
                    context,
                    if (result.healthy) R.color.entropic_emerald else R.color.entropic_amber
                )
            )
        })
        if (result.verifiedRenderer.isNotBlank()) {
            body.addView(TextView(this).apply {
                text = "Renderer: ${result.verifiedRenderer}"
                typeface = Typeface.MONOSPACE
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(context, R.color.entropic_cyan))
                setPadding(0, dp(4), 0, dp(8))
            })
        }
        if (result.actionsApplied.isNotEmpty()) {
            body.addView(TextView(this).apply {
                text = "AUTOMATIC REPAIRS APPLIED"
                typeface = Typeface.MONOSPACE
                textSize = 11f
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(context, R.color.entropic_emerald))
                setPadding(0, dp(6), 0, dp(4))
            })
            body.addView(TextView(this).apply {
                text = result.actionsApplied.joinToString("\n") { "✓ $it" }
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.entropic_text_primary))
            })
        }
        body.addView(TextView(this).apply {
            text = "SUBSYSTEM VERIFICATION"
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.entropic_text_muted))
            setPadding(0, dp(10), 0, dp(4))
        })
        for (chk in result.checks) {
            val mark = if (chk.passed) "✓" else "✗"
            body.addView(TextView(this).apply {
                text = "$mark ${chk.subsystem} — ${chk.summary}"
                textSize = 11.5f
                setTextColor(
                    ContextCompat.getColor(
                        context,
                        if (chk.passed) R.color.entropic_text_primary else R.color.entropic_crimson
                    )
                )
                setPadding(0, dp(2), 0, dp(2))
            })
        }
        result.chamberReport?.let { ch ->
            body.addView(TextView(this).apply {
                text = "Elimination Chamber: ${ch.compactSummary()}"
                typeface = Typeface.MONOSPACE
                textSize = 11f
                setTextColor(ContextCompat.getColor(context, R.color.entropic_cyan))
                setPadding(0, dp(10), 0, 0)
            })
        }
        scroll.addView(body)
        AlertDialog.Builder(this)
            .setTitle("Self-Healing Forensics — ${def.displayName}")
            .setView(scroll)
            .setPositiveButton("Done") { _, _ -> switchTab(NavTab.SETTINGS) }
            .setNeutralButton("Copy Trace") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                runCatching {
                    cm?.setPrimaryClip(ClipData.newPlainText("Entropic Self-Heal Trace", result.technicalTrace))
                    Toast.makeText(this, "Copied diagnostic trace to clipboard.", Toast.LENGTH_SHORT).show()
                }
            }
            .show().also { trackDialog(it) }
    }

    private fun exportSessionSnapshot(def: DistroDefinition) {
        // Full-file log reads + the external-storage write run off the click thread; only
        // the result Toast comes back to Main.
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val out = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "entropic-session-${def.id}.txt")
            val rtDir = EntropicContracts.nodeRuntimeDir(this@ConsoleActivity, def.id)
            val sessionLog = File(EntropicContracts.logsDir(this@ConsoleActivity), EntropicContracts.FILE_SESSION_LOG)
            val text = buildString {
                appendLine("=== ENTROPIC SESSION SNAPSHOT (${def.displayName}) ===")
                appendLine("Phase=${EntropicContracts.readSessionPhase(this@ConsoleActivity)} Live=${EntropicContracts.isDistroLive(this@ConsoleActivity, def.id)}")
                for (name in listOf("hwc-trace.log", "presentd.log", "xvfb.log", "desktop.log", "wl-presentd.log", "panel-rescue.log")) {
                    val f = File(rtDir, name)
                    if (f.isFile && f.length() > 0L) {
                        appendLine("--- $name ---")
                        readLogTail(f, 35).forEach { appendLine(it) }
                    }
                }
                if (sessionLog.isFile) {
                    appendLine("--- session.log ---")
                    readLogTail(sessionLog, 60).forEach { appendLine(it) }
                }
            }
            runCatching {
                out.writeText(text)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    Toast.makeText(this@ConsoleActivity, "Saved Downloads/${out.name}", Toast.LENGTH_LONG).show()
                }
            }.onFailure {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    runCatching { cm?.setPrimaryClip(ClipData.newPlainText("Entropic Snapshot", text)) }
                    Toast.makeText(this@ConsoleActivity, "Copied snapshot to clipboard.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun readBatteryOrSocTempC(): String = runCatching {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        if (tenths > 0) "${tenths / 10.0}°C" else "N/A"
    }.getOrDefault("N/A")

    private fun openQuickAdapterBuilder(def: DistroDefinition, buildMode: String = "quick") {
        val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
        if (!cfg.isDeployed || !EntropicContracts.isDistroFilesystemReady(this, def.id)) {
            Toast.makeText(this, "Install ${def.displayName} first before building a Hardware Adapter.", Toast.LENGTH_LONG).show()
            return
        }
        prefs.updateGlobalSettings { it.copy(activeDistroId = def.id) }
        val caps = hardwareProbe.probe()
        AdapterBuilderDialog.showQuickBuild(
            activity = this,
            distro = def,
            cfg = cfg,
            caps = caps,
            prefs = prefs,
            supervisor = supervisor,
            synthGenerator = synthGenerator,
            buildMode = buildMode
        ) { sealed ->
            if (sealed != null) {
                appendShellLine("[ADAPTER] Sealed Primary for ${def.displayName}: ${sealed.scorecard.percentage}% (${sealed.verifiedRenderer})")
            }
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                DistroStateHub.refreshNow(this@ConsoleActivity)
            }
            refreshAllUi()
        }
    }

    private fun openAdvancedAdapterBuilder(def: DistroDefinition) {
        val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
        if (!cfg.isDeployed || !EntropicContracts.isDistroFilesystemReady(this, def.id)) {
            Toast.makeText(this, "Install ${def.displayName} first before opening the Advanced Adapter Workbench.", Toast.LENGTH_LONG).show()
            return
        }
        prefs.updateGlobalSettings { it.copy(activeDistroId = def.id) }
        val caps = hardwareProbe.probe()
        AdapterBuilderDialog.showAdvancedBuild(
            activity = this,
            distro = def,
            cfg = cfg,
            caps = caps,
            prefs = prefs,
            supervisor = supervisor,
            synthGenerator = synthGenerator
        ) { sealed ->
            if (sealed != null) {
                appendShellLine("[ADAPTER] Sealed Advanced Primary for ${def.displayName}: ${sealed.scorecard.percentage}% (${sealed.verifiedRenderer})")
            }
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                DistroStateHub.refreshNow(this@ConsoleActivity)
            }
            refreshAllUi()
        }
    }

    private fun maybePromptFirstLaunchAdapterSetup() {
        if (firstLaunchAdapterPrompted || deployInProgress || forensicsInProgress) return
        if (isFinishing || isDestroyed) return
        if (activeConsoleAlert?.isShowing == true) return
        val activeId = globalSettingsCached().activeDistroId
        val installed = catalog.allDistros().filter { def ->
            val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
            cfg.isDeployed && EntropicContracts.isDistroFilesystemReady(this, def.id)
        }
        val target = installed.firstOrNull { it.id == activeId && ConduitAdapterStore.needsBuild(this, it.id) }
            ?: installed.firstOrNull { ConduitAdapterStore.needsBuild(this, it.id) }
            ?: return

        // Flutter-style build-once: if a Master Silicon Blueprint already exists for this phone's silicon,
        // clone & assign it silently to all installed distros needing an adapter — zero repeat popups!
        val caps = hardwareProbe.probe()
        val hwSig = ConduitAdapterStore.computeHardwareSignature(caps)
        val existingBlueprint = ConduitAdapterStore.loadBlueprint(this, hwSig)
            ?: installed.firstNotNullOfOrNull { def ->
                ConduitAdapterStore.loadPrimary(this, def.id)?.takeIf { it.scorecard.pixelGatePassed }
            }?.also { existingPrimary ->
                ConduitAdapterStore.saveAsBlueprint(this, existingPrimary, hwSig)
            }
        if (existingBlueprint != null) {
            firstLaunchAdapterPrompted = true
            lifecycleScope.launch {
                val cloned = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val compiler = ConduitCubeCompiler(this@ConsoleActivity, supervisor, synthGenerator)
                    compiler.cloneBlueprintToInstalledDistros(
                        blueprint = existingBlueprint,
                        catalog = catalog,
                        prefs = prefs,
                        caps = caps,
                        overwriteAdvanced = false
                    ) { line -> runOnUiThread { appendShellLine(line) } }
                }
                if (cloned > 0) {
                    appendShellLine("[BLUEPRINT] Auto-cloned Master Silicon Adapter (${existingBlueprint.scorecard.percentage}%) -> $cloned distro(s).")
                    refreshAllUi()
                }
            }
            return
        }

        firstLaunchAdapterPrompted = true
        activeConsoleAlert = AlertDialog.Builder(this)
            .setTitle("Hardware Conduit Adapter Setup")
            .setMessage(
                "No sealed Primary Hardware Adapter was found for ${target.displayName} " +
                    "(first run or app update).\n\n" +
                    "Quick Build automatically probes your GPU silicon, tests constructors with live pixel verification, " +
                    "quarantines per-app quirks in the Glovebox, and seals the optimal Primary Adapter."
            )
            .setPositiveButton("Quick Build Now") { _, _ ->
                openQuickAdapterBuilder(target, buildMode = "first_launch")
            }
            .setNeutralButton("Advanced Build") { _, _ ->
                openAdvancedAdapterBuilder(target)
            }
            .setNegativeButton("Later", null)
            .show().also { trackDialog(it) }
    }

    companion object {
        const val EXTRA_RUN_FORENSICS_DISTRO = "com.entropic.linux.EXTRA_RUN_FORENSICS_DISTRO"
        const val EXTRA_OPEN_ADAPTER_BUILDER = "com.entropic.linux.EXTRA_OPEN_ADAPTER_BUILDER"
        const val EXTRA_APPLY_GUI_TIER = "com.entropic.linux.EXTRA_APPLY_GUI_TIER"
        private const val CAPS_CACHE_TTL_MS = 3000L
        /* R15 (audit F-22): stable keys for the Settings pane's draft-preserved inputs. */
        private const val SK_REG_URL = "sk:registry_url"
        private const val SK_LOCAL_ROOTFS = "sk:local_rootfs"
        private const val SK_LOCAL_MESA = "sk:local_mesa"
        private const val SK_LOCAL_PANVK = "sk:local_panvk"
        @Volatile
        private var firstLaunchAdapterPrompted: Boolean = false
    }
}
