package com.entropic.linux.ui.desktop

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewDatabase
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.entropic.linux.EntropicContracts
import com.entropic.linux.R
import com.entropic.linux.data.DesktopFlavor
import com.entropic.linux.data.DistroCatalog
import com.entropic.linux.data.GpuPipe
import com.entropic.linux.data.LaunchMode
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.deploy.AliasManager
import com.entropic.linux.runtime.EntropicDisplayBridge
import com.entropic.linux.runtime.EntropicGlRenderer
import com.entropic.linux.runtime.EntropicImeSinkView
import com.entropic.linux.runtime.EntropicPointerEngine
import com.entropic.linux.runtime.EntropicSessionService
import com.entropic.linux.runtime.EntropicUiCompanion
import com.entropic.linux.runtime.HardwareProbe
import com.entropic.linux.runtime.HostRadioBridge
import com.entropic.linux.runtime.InteractionSettings
import com.entropic.linux.runtime.InteractionStore
import com.entropic.linux.runtime.LiveHydrantSnapshot
import com.entropic.linux.runtime.setAdaptiveMenuTrigger
import com.entropic.linux.runtime.MouseMenuPolicy
import com.entropic.linux.runtime.TouchControlMode
import com.entropic.linux.runtime.X11KeyTranslator
import com.entropic.linux.ui.SystemsQuickSwitcher
import com.entropic.linux.ui.console.ConsoleActivity
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import com.entropic.linux.ui.datum.DatumTokens

class DesktopActivity : AppCompatActivity() {

    private lateinit var desktopSurfaceHost: FrameLayout
    private lateinit var desktopFallbackOverlay: LinearLayout
    private lateinit var tvFallbackTitle: TextView
    private lateinit var tvFallbackDetail: TextView
    private lateinit var hudTriggerZone: View
    private lateinit var desktopHudBar: LinearLayout
    private lateinit var desktopHudPrimaryRow: LinearLayout
    private lateinit var desktopHudSecondaryScroll: View
    private lateinit var desktopHudSecondaryRow: LinearLayout
    private lateinit var tvHudDistro: TextView
    private lateinit var btnHudDpiCycle: Button
    private lateinit var btnHudSafeReboot: Button
    private lateinit var btnHudConsole: Button
    private lateinit var btnHudShutdown: Button
    private var hudNodesStrip: LinearLayout? = null
    private var lastClipOutSeenMs: Long = 0L

    private lateinit var prefs: PrefsStore
    private lateinit var catalog: DistroCatalog
    private lateinit var displayBridge: EntropicDisplayBridge
    private lateinit var glRenderer: EntropicGlRenderer
    private lateinit var pointerEngine: EntropicPointerEngine
    private lateinit var imeSink: EntropicImeSinkView

    private var interaction: InteractionSettings = InteractionSettings()
    private var surfaceView: SurfaceView? = null
    private var hardwareWebView: WebView? = null
    private var activeWebUrl: String = ""
    private var webProbeRunning: Boolean = false
    // R7-15: when neither ttyd nor code-server ever answers, the boot overlay used to
    // say "Probing..." forever — the actionable hint lived only in the guest session log
    // a web user cannot see. After ~10 s of failed probes we surface the install hint.
    private var webProbeNoEndpointSinceMs = 0L
    @Volatile private var webProbeHintText: String? = null
    private var activeLaunchMode: LaunchMode = LaunchMode.DESKTOP
    private var displayManager: DisplayManager? = null
    private var displayListenerRegistered: Boolean = false
    private var btnHudInput: Button? = null
    private var btnHudCam: Button? = null
    private var btnHudRes: Button? = null
    private var btnHudOrient: Button? = null
    private var btnHudKb: Button? = null
    private var btnHudNodes: Button? = null
    private var btnHudPause: Button? = null
    private var pausedOverlay: LinearLayout? = null
    private var tvPausedTitle: TextView? = null
    private var tvPausedDetail: TextView? = null
    private var imeModifierBar: LinearLayout? = null
    private var oneHandPill: LinearLayout? = null
    private var btnModCtrl: Button? = null
    private var btnModAlt: Button? = null

    private var stickyCtrl = false
    private var stickyAlt = false
    private var imeCurrentlyVisible = false
    private var serviceBound = false
    private var stateReceiverRegistered = false
    private var distroId: String = "devuan_excalibur"
    private var lastTriggerTapMs: Long = 0L
    private var liveFramesReceived = false
    private var lastFrameSeq: Long = 0L
    private var currentPhase: String = EntropicSessionService.PHASE_BOOTING

    // Probe/icon caches: launch, resume and self-heal popups each used to run a fresh
    // synchronous HardwareProbe on the UI thread, and every onResume re-decoded the
    // 512px custom icon uncapped. Cache the probe (TTL) and the icon (file stamp).
    private var cachedCapsProbe: com.entropic.linux.runtime.DeviceCaps? = null
    private var cachedCapsProbeAtMs = 0L
    private var cachedIconStamp = Long.MIN_VALUE
    private var cachedIconBitmap: android.graphics.Bitmap? = null

    private fun cachedCaps(): com.entropic.linux.runtime.DeviceCaps {
        val now = android.os.SystemClock.elapsedRealtime()
        val cached = cachedCapsProbe
        if (cached != null && now - cachedCapsProbeAtMs < 10_000L) return cached
        val fresh = HardwareProbe(this).probe()
        cachedCapsProbe = fresh
        cachedCapsProbeAtMs = now
        return fresh
    }

    private fun cachedTaskIcon(customIcon: File, fallbackRes: Int): android.graphics.Bitmap {
        val stamp = if (customIcon.isFile) {
            runCatching { customIcon.lastModified() * 31L + customIcon.length() }.getOrDefault(0L)
        } else -1L
        if (stamp != -1L && cachedIconBitmap != null && cachedIconStamp == stamp) return cachedIconBitmap!!
        val bmp = if (customIcon.isFile) {
            runCatching { decodeCappedBitmap(customIcon, 192) }.getOrNull()
        } else {
            drawableToBitmap(fallbackRes)
        }
        if (stamp != -1L) {
            cachedIconBitmap = bmp
            cachedIconStamp = stamp
        }
        return bmp ?: drawableToBitmap(fallbackRes)
            ?: android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
    }

    private fun decodeCappedBitmap(file: File, maxDim: Int): android.graphics.Bitmap? {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sample = 1
        while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
        return android.graphics.BitmapFactory.decodeFile(
            file.absolutePath,
            android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        )
    }
    private var launchRequestedAtMs: Long = 0L
    private var sawLivePhaseThisLaunch: Boolean = false
    private var userExplicitlyPaused: Boolean = false
    private var shuttingDownThisDistro: Boolean = false

    /** E2: one-shot safe-graphics request forwarded from the HUD Systems quick switcher
     *  ("2D" button) — singleTask means the request lands in onNewIntent; not reading it
     *  made the "2D" launch boot the normal GPU mode and crash again. */
    private var pendingSafeGraphics: Boolean = false
    private var pendingAttachUntilMs: Long = 0L
    /* R15 (audit F-26): 'Flip View Only (Keep Apps)' rotates the view WITHOUT touching
     * cfg.displayOrientation — the 1 Hz refreshStatus then rewrote the HUD button label
     * from cfg (saying 'Land' while the screen sat portrait) and the next resume
     * re-locked the view back. The transient records the view-only flip so the label
     * tracks what the user actually sees; cleared whenever the cfg lock is (re)applied. */
    private var transientOrientation: String? = null
    private var lastStartDispatchMs: Long = 0L
    private var lastStartDispatchDistro: String = ""
    private var activeSelfHealDialog: AlertDialog? = null
    private var holdingFatalRecoveryPopup: Boolean = false
    private var pendingCameraCycleAfterGrant: Boolean = false
    private var lastHudChipsSignature: String = ""

    private val uiHandler = Handler(Looper.getMainLooper())

    /** Immutable session-file snapshot published by the status I/O executor (F8c).
     *  [forDistro] records which hydrant the per-distro fields (node) were read for,
     *  so a mid-tick hydrant switch never renders the previous distro's state. */
    private data class SessionFilesSnapshot(
        val node: JSONObject?,
        val activeSession: JSONObject?,
        val phase: String,
        val allLiveNodes: Map<String, JSONObject>,
        val forDistro: String = "",
        // R7-11: the boot-overlay tail lines, read on the status I/O executor instead of
        // two 64 KB blocking tail reads on the UI thread at every 1 Hz tick.
        val hwcTraceLast: String? = null,
        val presLast: String? = null,
        // R8-7: the live node's launch-mode wire value for `forDistro`, computed on the
        // same I/O executor (from allLiveNodes + the active-session fallback) so the
        // resume-frequency START re-issue (ensureDesktopSessionRunning) reads the SNAPSHOT
        // instead of a synchronous state-file parse on the UI thread at every resume.
        val liveLaunchModeWire: String? = null
    )

    private val statusIoExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "entropic-status-io").apply { isDaemon = true }
    }
    @Volatile private var sessionFiles = SessionFilesSnapshot(null, null, "", emptyMap())

    private val refreshTask = object : Runnable {
        override fun run() {
            refreshStatus()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY || displayId == (display?.displayId ?: Display.DEFAULT_DISPLAY)) {
                glRenderer.setRefreshHz(queryPanelRefreshHz())
            }
        }
    }

    private val sessionStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == EntropicContracts.ACTION_SELF_HEAL_EVENT) {
                val evDistro = intent.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID).orEmpty()
                if (evDistro.isBlank() || evDistro == distroId) {
                    val severity = intent.getStringExtra(EntropicContracts.EXTRA_HEAL_SEVERITY).orEmpty()
                    val title = intent.getStringExtra(EntropicContracts.EXTRA_HEAL_TITLE).orEmpty()
                    val message = intent.getStringExtra(EntropicContracts.EXTRA_HEAL_MESSAGE).orEmpty()
                    val action = intent.getStringExtra(EntropicContracts.EXTRA_HEAL_ACTION).orEmpty()
                    val logTail = intent.getStringExtra(EntropicContracts.EXTRA_HEAL_LOG_TAIL).orEmpty()
                    val exitCode = intent.getIntExtra(EntropicContracts.EXTRA_HEAL_EXIT_CODE, -1)
                    showSelfHealPopup(severity, title, message, action, logTail, exitCode)
                }
                return
            }
            if (intent?.action == EntropicContracts.ACTION_OPEN_HOST_SETTINGS) {
                when (intent.getStringExtra(EntropicContracts.EXTRA_HOST_SETTINGS_ACTION)) {
                    "wifi_panel" -> HostRadioBridge.openWifiPanel(this@DesktopActivity)
                    "bt_settings" -> HostRadioBridge.openBluetoothSettings(this@DesktopActivity)
                    "wifi_add" -> HostRadioBridge.openWifiAddSheet(
                        this@DesktopActivity,
                        intent.getStringExtra(EntropicContracts.EXTRA_WIFI_SSID).orEmpty(),
                        intent.getStringExtra(EntropicContracts.EXTRA_WIFI_PASS).orEmpty()
                    )
                    // R8-3: the guest's "open this app in Android" request (android-open.req
                    // from entropic-x11-shell.c / entropic-wl-presentd.c), proxied here by
                    // the :session service because its own background startActivity is
                    // BAL-blocked on Android 10+. :display is the foreground process — the
                    // launch is legal here.
                    "open_app" -> {
                        val pkg = intent.getStringExtra(EntropicContracts.EXTRA_HOST_OPEN_PACKAGE).orEmpty()
                        if (pkg.isNotBlank()) {
                            runCatching {
                                val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
                                if (launchIntent != null) {
                                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    startActivity(launchIntent)
                                }
                            }
                        }
                    }
                }
                return
            }
            val eventDistroId = intent?.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID).orEmpty()
            val phase = intent?.getStringExtra(EntropicContracts.EXTRA_SESSION_PHASE).orEmpty()
            if (eventDistroId.isBlank() || eventDistroId == distroId) {
                if (phase == EntropicSessionService.PHASE_RUNNING) {
                    pendingAttachUntilMs = 0L
                    userExplicitlyPaused = false
                    holdingFatalRecoveryPopup = false
                }
                if (phase.isNotBlank()) applyPhaseUi(phase, fromBroadcast = true)
            }
            refreshStatus()
        }
    }

    private val sessionConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            refreshStatus()
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            refreshStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val now = android.os.SystemClock.elapsedRealtime()
        launchRequestedAtMs = now
        pendingAttachUntilMs = now + 2200L
        sawLivePhaseThisLaunch = false
        userExplicitlyPaused = false
        shuttingDownThisDistro = false
        window.decorView.setBackgroundColor(Color.parseColor(DatumTokens.HEX_GROUND))
        setContentView(R.layout.activity_desktop)

        desktopSurfaceHost = findViewById(R.id.desktopSurfaceHost)
        desktopFallbackOverlay = findViewById(R.id.desktopFallbackOverlay)
        tvFallbackTitle = findViewById(R.id.tvFallbackTitle)
        tvFallbackDetail = findViewById(R.id.tvFallbackDetail)
        hudTriggerZone = findViewById(R.id.hudTriggerZone)
        desktopHudBar = findViewById(R.id.desktopHudBar)
        desktopHudPrimaryRow = findViewById(R.id.desktopHudPrimaryRow)
        desktopHudSecondaryScroll = findViewById(R.id.desktopHudSecondaryScroll)
        desktopHudSecondaryRow = findViewById(R.id.desktopHudSecondaryRow)
        tvHudDistro = findViewById(R.id.tvHudDistro)
        btnHudDpiCycle = findViewById(R.id.btnHudDpiCycle)
        btnHudSafeReboot = findViewById(R.id.btnHudSafeReboot)
        btnHudConsole = findViewById(R.id.btnHudConsole)
        btnHudShutdown = findViewById(R.id.btnHudShutdown)

        prefs = PrefsStore(this)
        catalog = DistroCatalog(this)
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        interaction = InteractionStore.load(this)
        distroId = intent.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID)
            ?.takeIf { it.isNotBlank() }
            ?: prefs.getGlobalSettings().activeDistroId
        activeLaunchMode = resolveLaunchMode(intent)
        // R7-6: after UI-process death Android recreates this activity WITH THE ORIGINAL
        // LAUNCH INTENT. Re-deriving safe-graphics from it re-issues ACTION_START_SESSION
        // with SAFE=true — and a safe=true START can never hot-attach (the service guard
        // contains !safeGraphics), so the LIVE Safe-2D node gets torn down and cold-booted,
        // destroying unsaved guest work merely for backgrounding and returning via Recents.
        // On recreation we therefore do NOT re-derive the extra: the running node keeps its
        // own graphics mode, and a bare START hot-attaches to it.
        pendingSafeGraphics = if (savedInstanceState != null) {
            false
        } else {
            intent.getBooleanExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, false)
        }

        updateTaskDescription()

        displayBridge = EntropicDisplayBridge(this)
        syncDisplayBridgeVram(distroId)
        displayBridge.setTargetDistro(distroId, isWaylandSelected(distroId))
        glRenderer = EntropicGlRenderer(
            bridge = displayBridge,
            onFirstFrame = { w, h ->
                uiHandler.post {
                    liveFramesReceived = true
                    if (currentPhase != EntropicSessionService.PHASE_PAUSED && currentPhase != EntropicSessionService.PHASE_STOPPING) {
                        desktopFallbackOverlay.visibility = View.GONE
                        if (!holdingFatalRecoveryPopup) {
                            runCatching { activeSelfHealDialog?.dismiss() }
                        }
                    }
                    tvHudDistro.text = "${displayDistroName()} • ${w}x${h} • ${glRenderer.activeTransportBadge} ${glRenderer.refreshHz}Hz"
                }
            },
            onStats = { seq, _, _ -> lastFrameSeq = seq }
        )

        pointerEngine = EntropicPointerEngine(this, object : EntropicPointerEngine.Callbacks {
            override fun mapViewToFb(vx: Float, vy: Float): Pair<Int, Int> =
                glRenderer.mapViewToFramebuffer(vx, vy)
            override fun getViewSize(): Pair<Float, Float> =
                glRenderer.viewWidth to glRenderer.viewHeight
            override fun getFbSize(): Pair<Int, Int> =
                glRenderer.lastFbWidth to glRenderer.lastFbHeight
            override fun getCursorPos(): Pair<Float, Float> =
                glRenderer.pointerX to glRenderer.pointerY
            override fun onCursorMove(fx: Int, fy: Int) {
                glRenderer.moveCursor(fx, fy)
            }
            override fun onMouseButton(button: Int, down: Boolean) {
                displayBridge.sendMouseButton(button, down)
            }
            override fun onFourFingerBonk() {
                uiHandler.post { toggleSoftKeyboard() }
            }
            override fun onThreeFingerSwipeUp() {
                // Part B3: three-finger swipe up triggers Pantheon Multitasking View (Super+Down)
                displayBridge.sendKeyEvent(133, true)  // LWIN (Super_L)
                displayBridge.sendKeyEvent(116, true)  // DOWN
                displayBridge.sendKeyEvent(116, false)
                displayBridge.sendKeyEvent(133, false)
            }
            override fun onOneHandActionMenu(viewX: Float, viewY: Float) {
                uiHandler.post { showOneHandPill(viewX, viewY) }
            }
        }).apply { settings = interaction }

        applyOrientationLockFromPrefs()
        enterImmersiveDesktopMode()
        mountDisplaySurface()
        mountImeSinkAndOverlays()
        setupHudControls()
        registerBackHandler()
        registerSessionReceiverIfNeeded()
        ensureDesktopSessionRunning()
        serviceBound = bindService(
            Intent(this, EntropicSessionService::class.java),
            sessionConnection,
            Context.BIND_AUTO_CREATE
        )
        applyPhaseUi(EntropicContracts.readSessionPhase(this), fromBroadcast = false)
        refreshStatus()
    }

    private fun registerBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (desktopHudBar.visibility == View.VISIBLE) {
                    toggleHud(forceHide = true)
                    return
                }
                if (imeCurrentlyVisible || imeSink.imeArmed) {
                    hideSoftKeyboard()
                    return
                }
                // Swiping Back out of a distro suspends its Stop Valve cleanly and returns to LandingActivity
                // WITHOUT destroying DesktopActivity/libentropic_hwc.so so swapping to another distro is instant.
                suspendAndReturnToLaunchpad()
            }
        })
    }

    private fun suspendAndReturnToLaunchpad() {
        if (!shuttingDownThisDistro &&
            currentPhase != EntropicSessionService.PHASE_STOPPING &&
            currentPhase != EntropicSessionService.PHASE_STOPPED
        ) {
            glRenderer.setPaused(true)
            startService(Intent(this, EntropicSessionService::class.java).apply {
                action = EntropicContracts.ACTION_SUSPEND_NODE
                putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                putExtra(EntropicSessionService.EXTRA_EXPLICIT_SUSPEND, true)
            })
        }
        startActivity(Intent(this, com.entropic.linux.ui.landing.LandingActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
    }

    private fun registerSessionReceiverIfNeeded() {
        if (stateReceiverRegistered) return
        runCatching {
            val filter = IntentFilter().apply {
                addAction(EntropicContracts.ACTION_SESSION_STATE_CHANGED)
                addAction(EntropicContracts.ACTION_OPEN_HOST_SETTINGS)
                addAction(EntropicContracts.ACTION_SELF_HEAL_EVENT)
            }
            ContextCompat.registerReceiver(
                this,
                sessionStateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            stateReceiverRegistered = true
        }
    }

    private fun resolveLaunchMode(sourceIntent: Intent?): LaunchMode {
        val extra = sourceIntent?.getStringExtra(EntropicSessionService.EXTRA_LAUNCH_MODE)
        if (!extra.isNullOrBlank()) return LaunchMode.fromWire(extra)
        val def = catalog.findById(distroId)
        val cfg = prefs.getDistroConfig(distroId, def?.defaultDe ?: DesktopFlavor.XFCE)
        val effectiveDriver = if (cfg.displayDriver != com.entropic.linux.data.DisplayDriver.AUTO) {
            cfg.displayDriver
        } else {
            cfg.latchedDisplayDriver ?: com.entropic.linux.data.DisplayDriver.X11_ZINK_HWC
        }
        if (effectiveDriver == com.entropic.linux.data.DisplayDriver.WEBVIEW_FLOOR) {
            return LaunchMode.HEADLESS_WEB
        }
        val caps = cachedCaps()
        return if (!caps.canRunGui) LaunchMode.HEADLESS_WEB else cfg.launchMode
    }

    private fun showSelfHealPopup(
        severity: String,
        title: String,
        message: String,
        actionTaken: String,
        logTail: String,
        exitCode: Int
    ) {
        if (isFinishing || isDestroyed) return
        val isFatal = severity.equals("fatal", ignoreCase = true)
        if (isFatal) {
            holdingFatalRecoveryPopup = true
        } else {
            // Re-sync display lane immediately when self-healing steps down Wayland -> X11 -> WebView Floor
            val nextMode = resolveLaunchMode(null)
            if (nextMode != activeLaunchMode) {
                activeLaunchMode = nextMode
                mountDisplaySurface()
                if (nextMode == LaunchMode.HEADLESS_WEB) {
                    probeLocalWebEndpoints()
                }
            } else if (activeLaunchMode == LaunchMode.DESKTOP) {
                runCatching {
                    syncDisplayBridgeVram(distroId)
                    displayBridge.setTargetDistro(distroId, isWaylandSelected(distroId))
                }
            }
        }
        runCatching { activeSelfHealDialog?.dismiss() }

        val fullReport = buildString {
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
            .setTitle(title.ifBlank { if (isFatal) "Desktop Recovery Required" else "Self-Healing Active" })
            .setMessage(fullReport)
            .setCancelable(!isFatal)

        if (isFatal) {
            builder.setPositiveButton("Retry in Safe 2D") { dlg, _ ->
                dlg.dismiss()
                holdingFatalRecoveryPopup = false
                liveFramesReceived = false
                glRenderer.resetFrameGate()
                currentPhase = EntropicSessionService.PHASE_BOOTING
                launchRequestedAtMs = android.os.SystemClock.elapsedRealtime()
                displayBridge.setTargetDistro(distroId)
                ContextCompat.startForegroundService(this, Intent(this, EntropicSessionService::class.java).apply {
                    action = EntropicContracts.ACTION_START_SESSION
                    putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                    putExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, true)
                    // R15 (audit F-20): UI-7's Safe-2D contract — the Console and Landing
                    // lanes pass forceProot + DESKTOP; this recovery lane (and the HUD
                    // quick-switcher below) stamped neither, so a UPROOT-configured or
                    // HEADLESS_WEB distro "retried safely" into the fast engine / browser
                    // lane instead of a Safe 2D desktop.
                    putExtra(EntropicContracts.EXTRA_FORCE_PROOT, true)
                    putExtra(EntropicSessionService.EXTRA_LAUNCH_MODE, LaunchMode.DESKTOP.wireValue)
                })
            }
            if (exitCode == 137) {
                builder.setNeutralButton("Developer Options") { _, _ ->
                    runCatching {
                        startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                    }.onFailure {
                        runCatching { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }
                    }
                }
            } else {
                builder.setNeutralButton("Copy Log") { _, _ ->
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("EntropicLinux Recovery Log", fullReport))
                    Toast.makeText(this, "Recovery trace copied to clipboard.", Toast.LENGTH_SHORT).show()
                }
            }
            builder.setNegativeButton("Back to Console") { dlg, _ ->
                dlg.dismiss()
                holdingFatalRecoveryPopup = false
                if (isTaskRoot) finishAndRemoveTask() else finish()
            }
        } else {
            builder.setPositiveButton("Continue Watching") { dlg, _ -> dlg.dismiss() }
            builder.setNeutralButton("Copy Trace") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("EntropicLinux Self-Heal Trace", fullReport))
                Toast.makeText(this, "Self-heal trace copied.", Toast.LENGTH_SHORT).show()
            }
        }

        activeSelfHealDialog = builder.show()
    }

    private fun queryPanelRefreshHz(): Int = runCatching {
        val hz = display?.mode?.refreshRate
            ?: displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.mode?.refreshRate
            ?: 60f
        hz.toInt().coerceIn(30, 240)
    }.getOrDefault(60)

    private fun displayDistroName(): String {
        val def = catalog.findById(distroId) ?: return distroId
        return prefs.getDistroConfig(def.id, def.defaultDe).customLabel.ifBlank { def.displayName }
    }

    private fun updateTaskDescription() {
        val def = catalog.findById(distroId)
        val label = displayDistroName()
        val customIcon = AliasManager.customIconFile(this, distroId)
        val bmp = cachedTaskIcon(customIcon, def?.iconResId ?: R.drawable.ic_distro_devuan)
        val bg = Color.parseColor(DatumTokens.HEX_GROUND)
        @Suppress("DEPRECATION")
        val desc = ActivityManager.TaskDescription(label, bmp, bg)
        setTaskDescription(desc)
    }

    private fun drawableToBitmap(resId: Int): Bitmap? = runCatching {
        val dr = ContextCompat.getDrawable(this, resId) ?: return null
        val w = dr.intrinsicWidth.coerceAtLeast(128)
        val h = dr.intrinsicHeight.coerceAtLeast(128)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        dr.setBounds(0, 0, canvas.width, canvas.height)
        dr.draw(canvas)
        bmp
    }.getOrNull()

    private fun ensureDesktopSessionRunning(force: Boolean = false) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && lastStartDispatchDistro == distroId && (now - lastStartDispatchMs) < 600L) {
            return
        }
        lastStartDispatchMs = now
        lastStartDispatchDistro = distroId
        launchRequestedAtMs = now
        pendingAttachUntilMs = now + 2200L
        shuttingDownThisDistro = false
        val sessionLive = EntropicContracts.isSessionLive(this)
        val phase = EntropicContracts.readSessionPhase(this)
        // Always seed BOOTING atomically when starting fresh or superseding a stopping/stopped session
        if (!sessionLive || phase == EntropicSessionService.PHASE_STOPPED || phase == EntropicSessionService.PHASE_STOPPING) {
            EntropicContracts.writeTextAtomic(
                File(EntropicContracts.entropicRuntimeDir(this), EntropicContracts.FILE_SESSION_PHASE),
                "${EntropicSessionService.PHASE_BOOTING}\n"
            )
        }
        val def = catalog.findById(distroId)
        val cfg = prefs.getDistroConfig(distroId, def?.defaultDe ?: DesktopFlavor.XFCE)
        val rootfsBase = EntropicContracts.distroBaseDir(this, distroId)
        val fixDe = cfg.deFlavor == DesktopFlavor.LXQT &&
            !File(rootfsBase, "usr/bin/startlxqt").exists() &&
            File(rootfsBase, "usr/bin/startxfce4").exists()
        if (fixDe) {
            prefs.updateDistroConfig(distroId, def?.defaultDe ?: DesktopFlavor.XFCE) {
                it.copy(deFlavor = DesktopFlavor.XFCE)
            }
        }
        ContextCompat.startForegroundService(this, Intent(this, EntropicSessionService::class.java).apply {
            action = EntropicContracts.ACTION_START_SESSION
            putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
            // R7-7: when opened WITHOUT an explicit mode extra (the "Open Window" /
            // quick-switcher lanes), activeLaunchMode is cfg-derived — stamping it
            // cold-boots a live node running in a different mode (the service only
            // hot-attaches on a mode match). Stamp the LIVE node's actual mode instead;
            // with no live node the cfg-derived mode stands.
            // R8-7: this fires on EVERY resume — take the live mode from the 1 Hz
            // statusIoExecutor snapshot when it already covers this distro (the ordinary
            // resume case, no synchronous state-file parse on the UI thread); a freshly
            // (re)created activity has no snapshot yet and takes ONE fresh synchronous
            // read, preserving R7-7's recreation semantics exactly.
            val snapshot = sessionFiles
            val modeWire = if (snapshot.forDistro == distroId) {
                snapshot.liveLaunchModeWire
            } else {
                EntropicContracts.liveNodeLaunchModeWire(this@DesktopActivity, distroId)
            }
            val modeToStamp = if (pendingSafeGraphics) {
                // R15 (audit F-20): UI-7's Safe-2D contract — "safe" always means the
                // DESKTOP lane; stamping a live node's HEADLESS_WEB mode (or the cfg mode)
                // cold-booted "safe" into the browser lane instead of a 2D desktop.
                LaunchMode.DESKTOP
            } else {
                modeWire?.let { LaunchMode.fromWire(it) } ?: activeLaunchMode
            }
            putExtra(EntropicSessionService.EXTRA_LAUNCH_MODE, modeToStamp.wireValue)
            if (pendingSafeGraphics) {
                putExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, true)
                // R15 (audit F-20): same contract as the Console/Landing UI-7 lanes — the
                // standard engine (PRoot), never a cfg-pinned fast engine.
                putExtra(EntropicContracts.EXTRA_FORCE_PROOT, true)
            }
        })
        pendingSafeGraphics = false
    }

    private fun scheduleValveRefreshPulses() {
        if (activeLaunchMode != LaunchMode.DESKTOP) return
        uiHandler.postDelayed({ if (!userExplicitlyPaused && !shuttingDownThisDistro) displayBridge.requestFullRefresh() }, 120L)
        uiHandler.postDelayed({ if (!userExplicitlyPaused && !shuttingDownThisDistro) displayBridge.requestFullRefresh() }, 360L)
    }

    private fun applyPhaseUi(phase: String, fromBroadcast: Boolean = false) {
        if (phase == EntropicSessionService.PHASE_BOOTING ||
            phase == EntropicSessionService.PHASE_RUNNING ||
            phase == EntropicSessionService.PHASE_PAUSED
        ) {
            sawLivePhaseThisLaunch = true
        }
        when (phase) {
            EntropicSessionService.PHASE_PAUSED -> {
                // Ignore stale PAUSED snapshots while a seamless valve switch or auto-continue is in flight
                if (!userExplicitlyPaused && android.os.SystemClock.elapsedRealtime() < pendingAttachUntilMs) {
                    return
                }
                currentPhase = phase
                glRenderer.setPaused(true)
                btnHudPause?.text = "Continue"
                tvPausedTitle?.text = "${displayDistroName()} Suspended"
                tvPausedDetail?.text = "Open apps & RAM state are preserved at 0% CPU."
                pausedOverlay?.visibility = View.VISIBLE
                desktopFallbackOverlay.visibility = View.GONE
            }
            EntropicSessionService.PHASE_STOPPING -> {
                currentPhase = phase
                glRenderer.setPaused(true)
                tvPausedTitle?.text = "Shutting Down Safely..."
                tvPausedDetail?.text = "Flushing filesystem buffers before exit."
                pausedOverlay?.visibility = View.VISIBLE
                desktopFallbackOverlay.visibility = View.GONE
            }
            EntropicSessionService.PHASE_STOPPED -> {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now < pendingAttachUntilMs || holdingFatalRecoveryPopup) {
                    currentPhase = if (holdingFatalRecoveryPopup) phase else EntropicSessionService.PHASE_BOOTING
                    return
                }
                val elapsedMs = now - launchRequestedAtMs
                val shouldClose = (fromBroadcast && (sawLivePhaseThisLaunch || elapsedMs > 5_000L)) ||
                    (!fromBroadcast && sawLivePhaseThisLaunch && elapsedMs > 5_000L && !EntropicContracts.isSessionLive(this))
                if (shouldClose) {
                    currentPhase = phase
                    if (isTaskRoot) finishAndRemoveTask() else finish()
                } else {
                    currentPhase = EntropicSessionService.PHASE_BOOTING
                }
            }
            else -> {
                currentPhase = phase
                glRenderer.setPaused(false)
                btnHudPause?.text = "Suspend"
                pausedOverlay?.visibility = View.GONE
                if (activeLaunchMode == LaunchMode.DESKTOP) {
                    displayBridge.requestFullRefresh()
                }
                if (liveFramesReceived) {
                    desktopFallbackOverlay.visibility = View.GONE
                    if (!holdingFatalRecoveryPopup) {
                        runCatching { activeSelfHealDialog?.dismiss() }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val prevDistro = distroId
        val now = android.os.SystemClock.elapsedRealtime()
        launchRequestedAtMs = now
        pendingAttachUntilMs = now + 2200L
        sawLivePhaseThisLaunch = false
        userExplicitlyPaused = false
        shuttingDownThisDistro = false
        intent.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID)
            ?.takeIf { it.isNotBlank() }
            ?.let { distroId = it }
        pendingSafeGraphics = intent.getBooleanExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, pendingSafeGraphics)
        val newMode = resolveLaunchMode(intent)
        val modeChanged = (newMode != activeLaunchMode)
        val switchingOrRestarting = (distroId != prevDistro) ||
            modeChanged ||
            currentPhase == EntropicSessionService.PHASE_STOPPED ||
            currentPhase == EntropicSessionService.PHASE_STOPPING
        if (distroId != prevDistro) {
            syncDisplayBridgeVram(distroId)
            displayBridge.setTargetDistro(distroId, isWaylandSelected(distroId))
        }
        if (switchingOrRestarting) {
            activeLaunchMode = newMode
            liveFramesReceived = false
            lastFrameSeq = 0L
            glRenderer.resetFrameGate()
            currentPhase = EntropicSessionService.PHASE_BOOTING
            glRenderer.setPaused(false)
            pausedOverlay?.visibility = View.GONE
            desktopFallbackOverlay.visibility = View.VISIBLE
            if (modeChanged || (newMode == LaunchMode.DESKTOP && surfaceView == null) || (newMode == LaunchMode.HEADLESS_WEB && hardwareWebView == null)) {
                mountDisplaySurface()
            }
        }
        applyOrientationLockFromPrefs()
        updateTaskDescription()
        ensureDesktopSessionRunning(force = true)
        scheduleValveRefreshPulses()
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        interaction = InteractionStore.load(this)
        pointerEngine.settings = interaction
        btnHudInput?.text = if (interaction.touchMode == TouchControlMode.TRACKPAD) "Pad" else "Touch"
        btnHudCam?.text = formatCamLabel(interaction.cameraLens)
        updateTaskDescription()
        registerSessionReceiverIfNeeded()
        if (!displayListenerRegistered) {
            runCatching {
                displayManager?.registerDisplayListener(displayListener, uiHandler)
                displayListenerRegistered = true
            }
        }
        if (activeLaunchMode == LaunchMode.HEADLESS_WEB) {
            hardwareWebView?.onResume()
            probeLocalWebEndpoints()
        } else {
            syncDisplayBridgeVram(distroId)
            displayBridge.setTargetDistro(distroId, isWaylandSelected(distroId))
            displayBridge.start(queryPanelRefreshHz())
            glRenderer.setRefreshHz(queryPanelRefreshHz())
        }
        if (!userExplicitlyPaused && !shuttingDownThisDistro) {
            // Seamlessly re-open the Stop Valve whenever the user returns to this display
            pendingAttachUntilMs = android.os.SystemClock.elapsedRealtime() + 2200L
            glRenderer.setPaused(false)
            pausedOverlay?.visibility = View.GONE
            ensureDesktopSessionRunning()
            scheduleValveRefreshPulses()
        } else {
            applyPhaseUi(EntropicContracts.readSessionPhase(this), fromBroadcast = false)
        }
        uiHandler.post(refreshTask)
    }

    override fun onPause() {
        SystemsQuickSwitcher.dismiss()
        uiHandler.removeCallbacks(refreshTask)
        // Intentionally keep sessionStateReceiver registered until onDestroy() so a Shutdown
        // triggered from LandingActivity/Notification immediately closes & unbinds DesktopActivity.
        if (displayListenerRegistered) {
            runCatching { displayManager?.unregisterDisplayListener(displayListener) }
            displayListenerRegistered = false
        }
        hardwareWebView?.onPause()
        pointerEngine.releaseAllButtons()
        hideSoftKeyboard()
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        // Auto-suspend when the display cuts / leaves the foreground (Home, Recents, Landing, Screen Off)
        // so the hydrant immediately drops to 0% CPU and Android hardware hoses are freed cleanly.
        if (!isChangingConfigurations &&
            !shuttingDownThisDistro &&
            currentPhase != EntropicSessionService.PHASE_STOPPING &&
            currentPhase != EntropicSessionService.PHASE_STOPPED &&
            EntropicContracts.isSessionProcessRunning(this)
        ) {
            glRenderer.setPaused(true)
            runCatching {
                startService(Intent(this, EntropicSessionService::class.java).apply {
                    action = EntropicContracts.ACTION_SUSPEND_NODE
                    putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                })
            }
        }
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
        SystemsQuickSwitcher.dismiss()
        // F7: release the self-heal dialog's window before the activity goes away.
        runCatching { activeSelfHealDialog?.dismiss() }
        activeSelfHealDialog = null
        uiHandler.removeCallbacksAndMessages(null)
        if (stateReceiverRegistered) {
            runCatching { unregisterReceiver(sessionStateReceiver) }
            stateReceiverRegistered = false
        }
        if (displayListenerRegistered) {
            runCatching { displayManager?.unregisterDisplayListener(displayListener) }
            displayListenerRegistered = false
        }
        pointerEngine.releaseAllButtons()
        glRenderer.detach()
        displayBridge.stop()
        hardwareWebView?.let { wv ->
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.destroy()
        }
        hardwareWebView = null
        if (serviceBound) {
            runCatching { unbindService(sessionConnection) }
            serviceBound = false
        }
        statusIoExecutor.shutdownNow()
        super.onDestroy()
    }

    private var lastPushedClipboard: String = ""
    @Volatile private var suppressClipboardAutoPushUntilMs: Long = 0L

    private fun pushAndroidClipboardToLinux(showToast: Boolean = false) {
        if (activeLaunchMode == LaunchMode.HEADLESS_WEB) return
        if (!showToast && android.os.SystemClock.elapsedRealtime() < suppressClipboardAutoPushUntilMs) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isBlank()) {
            if (showToast) Toast.makeText(this, "Android clipboard is empty", Toast.LENGTH_SHORT).show()
            return
        }
        if (!showToast && text == lastPushedClipboard) return
        lastPushedClipboard = text
        displayBridge.pushClipboardToLinux(text)
        if (showToast) Toast.makeText(this, "Sent clipboard to Linux (${text.length} chars)", Toast.LENGTH_SHORT).show()
    }

    private fun pullLinuxClipboardToAndroid() {
        if (activeLaunchMode == LaunchMode.HEADLESS_WEB) return
        suppressClipboardAutoPushUntilMs = android.os.SystemClock.elapsedRealtime() + 1200L
        displayBridge.requestClipboardFromLinux()
        uiHandler.postDelayed({
            // The up-to-256KB clipboard.out read runs on the status IO executor; the clip
            // set + Toast come back to the UI thread.
            statusIoExecutor.execute {
                val txt = displayBridge.readLinuxClipboardText()
                uiHandler.post {
                    if (txt.isNullOrEmpty()) {
                        Toast.makeText(this, "No Linux clipboard selection yet", Toast.LENGTH_SHORT).show()
                    } else {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("EntropicLinux", txt))
                        lastPushedClipboard = txt
                        Toast.makeText(this, "Copied Linux clipboard to Android (${txt.length} chars)", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }, 160L)
    }

    private fun openClipboardDialog() {
        toggleHud(forceHide = true)
        suppressClipboardAutoPushUntilMs = android.os.SystemClock.elapsedRealtime() + 1200L
        AlertDialog.Builder(this)
            .setTitle("Clipboard Sync (Android ↔ Linux)")
            .setItems(arrayOf("Send Android Clipboard → Linux", "Pull Linux Clipboard → Android")) { _, which ->
                if (which == 0) pushAndroidClipboardToLinux(showToast = true) else pullLinuxClipboardToAndroid()
            }
            .setNegativeButton("Close", null)
            .show().also { trackDialog(it) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            if (!imeCurrentlyVisible) enterImmersiveDesktopMode()
            uiHandler.postDelayed({ pushAndroidClipboardToLinux(showToast = false) }, 220L)
        }
    }

    private fun enterImmersiveDesktopMode() {
        window.insetsController?.let { controller ->
            controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun mountDisplaySurface() {
        glRenderer.detach()
        hardwareWebView?.let { wv ->
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.destroy()
        }
        hardwareWebView = null
        surfaceView = null
        desktopSurfaceHost.removeAllViews()

        if (activeLaunchMode == LaunchMode.HEADLESS_WEB) {
            runCatching { WebViewDatabase.getInstance(this).clearHttpAuthUsernamePassword() }
            runCatching { CookieManager.getInstance().removeSessionCookies(null) }
            var authAttempts = 0
            val wv = WebView(this).apply {
                setLayerType(View.LAYER_TYPE_HARDWARE, null)
                setBackgroundColor(Color.parseColor(DatumTokens.HEX_GROUND))
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    builtInZoomControls = false
                    allowFileAccess = false
                    allowContentAccess = false
                    cacheMode = WebSettings.LOAD_NO_CACHE
                }
                webChromeClient = WebChromeClient()
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val u = request?.url ?: return true
                        val allowed = u.scheme == "http" &&
                            u.host == "127.0.0.1" &&
                            (u.port == 8080 || u.port == 7681)
                        return !allowed
                    }

                    override fun onReceivedHttpAuthRequest(
                        view: WebView?,
                        handler: HttpAuthHandler?,
                        host: String?,
                        realm: String?
                    ) {
                        if (handler == null || host != "127.0.0.1" || authAttempts >= 2) {
                            handler?.cancel()
                            return
                        }
                        val token = readBrowserSessionToken()
                        if (token.isNullOrBlank()) {
                            handler.cancel()
                            return
                        }
                        authAttempts++
                        handler.proceed(EntropicContracts.WEB_AUTH_USER, token)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (!url.isNullOrBlank() && url.startsWith("http://127.0.0.1:")) {
                            authAttempts = 0
                            liveFramesReceived = true
                            if (currentPhase != EntropicSessionService.PHASE_PAUSED && currentPhase != EntropicSessionService.PHASE_STOPPING) {
                                desktopFallbackOverlay.visibility = View.GONE
                            }
                        }
                    }
                }
            }
            hardwareWebView = wv
            desktopSurfaceHost.addView(
                wv,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            )
            desktopFallbackOverlay.visibility = if (liveFramesReceived) View.GONE else View.VISIBLE
            probeLocalWebEndpoints()
            return
        }

        val sv = SurfaceView(this).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            holder.setFormat(PixelFormat.RGBA_8888)
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    val r = holder.surfaceFrame
                    val sc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) surfaceControl else null
                    glRenderer.attach(
                        surface = holder.surface,
                        width = r.width().coerceAtLeast(1),
                        height = r.height().coerceAtLeast(1),
                        surfaceControl = sc,
                        panelRefreshHz = queryPanelRefreshHz()
                    )
                }
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    glRenderer.resize(width, height, queryPanelRefreshHz())
                }
                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    glRenderer.detach()
                }
            })
            setOnTouchListener { _, ev ->
                hideOneHandPill()
                pointerEngine.handleTouchEvent(ev)
            }
            setOnGenericMotionListener { _, ev -> pointerEngine.handleGenericMotion(ev) }
            setOnContextClickListener { true }
        }
        surfaceView = sv
        desktopSurfaceHost.addView(
            sv,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        desktopFallbackOverlay.visibility = if (liveFramesReceived) View.GONE else View.VISIBLE
    }

    private fun readBrowserSessionToken(): String? {
        val tokenFile = File(EntropicContracts.nodeRuntimeDir(this, distroId), EntropicContracts.FILE_WEB_AUTH_TOKEN)
        if (!tokenFile.isFile) return null
        return runCatching { tokenFile.readText().trim() }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun seedCodeServerSessionCookie(token: String) {
        runCatching {
            val conn = (java.net.URL("http://127.0.0.1:8080/login").openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                instanceFollowRedirects = false
                connectTimeout = 1000
                readTimeout = 1500
                doOutput = true
                setRequestProperty("Origin", "http://127.0.0.1:8080")
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            try {
                val formBody = "password=${java.net.URLEncoder.encode(token, "UTF-8")}"
                conn.outputStream.use { it.write(formBody.toByteArray(Charsets.UTF_8)) }
                val setCookies = conn.headerFields.entries
                    .filter { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
                    .flatMap { it.value.orEmpty() }
                if (setCookies.isNotEmpty()) {
                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    for (cookie in setCookies) {
                        cm.setCookie("http://127.0.0.1:8080", cookie)
                    }
                    cm.flush()
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun probeLocalWebEndpoints(forceReload: Boolean = false) {
        if (activeLaunchMode != LaunchMode.HEADLESS_WEB || webProbeRunning) return
        if (!forceReload && liveFramesReceived && activeWebUrl.isNotBlank()) return
        webProbeRunning = true
        Thread({
            try {
                val ports = listOf(8080, 7681)
                var chosenPort = -1
                for (p in ports) {
                    val ok = runCatching {
                        Socket().use { s ->
                            s.connect(InetSocketAddress("127.0.0.1", p), 180)
                            true
                        }
                    }.getOrDefault(false)
                    if (ok) {
                        chosenPort = p
                        break
                    }
                }
                if (chosenPort > 0) {
                    webProbeNoEndpointSinceMs = 0L
                    webProbeHintText = null
                    val token = readBrowserSessionToken()
                    if (token.isNullOrBlank()) return@Thread
                    if (chosenPort == 8080) {
                        seedCodeServerSessionCookie(token)
                    }
                    val url = "http://127.0.0.1:$chosenPort/"
                    uiHandler.post {
                        if (activeLaunchMode == LaunchMode.HEADLESS_WEB && hardwareWebView != null) {
                            if (forceReload || activeWebUrl != url) {
                                activeWebUrl = url
                                hardwareWebView?.loadUrl(url)
                            }
                        }
                    }
                } else {
                    // R7-15: no endpoint answered. Retry (bounded to a 10 s window) and
                    // then swap the eternal "Probing..." overlay for the install hint —
                    // the guest contract's actionable line previously went only to the
                    // session log, which a Browser-mode user never sees.
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (webProbeNoEndpointSinceMs == 0L) webProbeNoEndpointSinceMs = now
                    if (now - webProbeNoEndpointSinceMs >= 10_000L) {
                        uiHandler.post {
                            if (activeLaunchMode == LaunchMode.HEADLESS_WEB && activeWebUrl.isBlank()) {
                                webProbeHintText = buildString {
                                    appendLine("Neither code-server (:8080) nor ttyd (:7681) answered yet.")
                                    appendLine("This distro has no web terminal installed.")
                                    appendLine("Install one inside Linux (SSH/terminal session), then reopen this window:")
                                    appendLine("  Debian/Ubuntu: sudo apt install ttyd")
                                    appendLine("  Arch: sudo pacman -S ttyd   •   Void: xbps-install ttyd")
                                    appendLine("The probe retries automatically whenever you reopen or switch here.")
                                }.trimEnd()
                            }
                        }
                    } else {
                        uiHandler.postDelayed({
                            if (activeLaunchMode == LaunchMode.HEADLESS_WEB && activeWebUrl.isBlank()) {
                                probeLocalWebEndpoints()
                            }
                        }, 2_000L)
                    }
                }
            } finally {
                webProbeRunning = false
            }
        }, "entropic-web-probe").apply { isDaemon = true; start() }
    }

    private fun mountImeSinkAndOverlays() {
        imeSink = EntropicImeSinkView(
            context = this,
            onCommitString = { text -> sendCommittedText(text) },
            onBackspaceCount = { count -> repeat(count) { pulseEvdev(X11KeyTranslator.EVDEV_BACKSPACE) } },
            onImeKeyEvent = { ev -> forwardKeyEventToX11(ev) }
        )
        // F1: the IME sink must live OUTSIDE desktopSurfaceHost — mountDisplaySurface() calls
        // removeAllViews() on that host for every remount (mode switch, safe reboot, hydrant
        // switch), which would permanently detach the once-added sink and kill Linux text
        // input for the activity's lifetime. Same 1x1 LayoutParams, sibling container.
        val rootFrame = desktopSurfaceHost.parent as? FrameLayout ?: return
        rootFrame.addView(imeSink, FrameLayout.LayoutParams(1, 1))
        val d = resources.displayMetrics.density

        // Translucent Paused / Shutting-down overlay with 1-tap Resume & Shutdown
        val pOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor(com.entropic.linux.ui.datum.DatumTokens.HEX_GROUND_WASH))
            setPadding((28 * d).toInt(), (24 * d).toInt(), (28 * d).toInt(), (24 * d).toInt())
            visibility = View.GONE
            isClickable = true
            isFocusable = true
        }
        val pTitle = TextView(this).apply {
            text = "${displayDistroName()} Suspended"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(DatumTokens.HEX_INK))
            gravity = Gravity.CENTER
        }
        val pDetail = TextView(this).apply {
            text = "Open apps & RAM state are preserved at 0% CPU."
            textSize = 13f
            setTextColor(Color.parseColor(DatumTokens.HEX_INK))
            gravity = Gravity.CENTER
            setPadding(0, (8 * d).toInt(), 0, (18 * d).toInt())
        }
        val pBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun makeOverlayBtn(label: String, bgHex: String, fgHex: String, act: () -> Unit): Button = Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            setBackgroundColor(Color.parseColor(bgHex))
            setTextColor(Color.parseColor(fgHex))
            setPadding((18 * d).toInt(), (8 * d).toInt(), (18 * d).toInt(), (8 * d).toInt())
            setOnClickListener { act() }
        }
        pBtns.addView(makeOverlayBtn("Continue", DatumTokens.HEX_SIGNAL, DatumTokens.HEX_GROUND) { sendResume() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = (12 * d).toInt() })
        pBtns.addView(makeOverlayBtn("Manager", DatumTokens.HEX_PLATE_HOVER, DatumTokens.HEX_INK) { openManager() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = (12 * d).toInt() })
        if (EntropicUiCompanion.isInstalled(this)) {
            pBtns.addView(makeOverlayBtn("EntropicUI", DatumTokens.HEX_PLATE, DatumTokens.HEX_PROVEN) {
                EntropicUiCompanion.openEntropicUiDesktop(this)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = (12 * d).toInt() })
        }
        pBtns.addView(makeOverlayBtn("Shutdown", DatumTokens.HEX_PLATE, DatumTokens.HEX_STOP) { confirmShutdown("Shut Down Linux") { sendGracefulShutdown() } })
        pOverlay.addView(pTitle)
        pOverlay.addView(pDetail)
        pOverlay.addView(pBtns)
        rootFrame.addView(pOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        pausedOverlay = pOverlay
        tvPausedTitle = pTitle
        tvPausedDetail = pDetail

        // Floating IME modifier strip above soft keyboard
        val modBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor(DatumTokens.HEX_PLATE))
            setPadding((6 * d).toInt(), (4 * d).toInt(), (6 * d).toInt(), (4 * d).toInt())
            visibility = View.GONE
        }
        fun makeModBtn(label: String, onClick: () -> Unit): Button = Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setTextColor(Color.parseColor(DatumTokens.HEX_INK))
            setBackgroundColor(Color.parseColor(DatumTokens.HEX_RULE))
            setPadding((10 * d).toInt(), (2 * d).toInt(), (10 * d).toInt(), (2 * d).toInt())
            setOnClickListener { onClick() }
        }
        val btnLp = { LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (32 * d).toInt()).apply { marginEnd = (5 * d).toInt() } }

        modBar.addView(makeModBtn("ESC") { pulseEvdev(X11KeyTranslator.EVDEV_ESC) }, btnLp())
        modBar.addView(makeModBtn("TAB") { pulseEvdev(X11KeyTranslator.EVDEV_TAB) }, btnLp())
        val ctrlB = makeModBtn("CTRL") {
            stickyCtrl = !stickyCtrl
            refreshModifierColors()
        }
        btnModCtrl = ctrlB
        modBar.addView(ctrlB, btnLp())
        val altB = makeModBtn("ALT") {
            stickyAlt = !stickyAlt
            refreshModifierColors()
        }
        btnModAlt = altB
        modBar.addView(altB, btnLp())
        modBar.addView(makeModBtn("←") { pulseEvdev(X11KeyTranslator.EVDEV_LEFT) }, btnLp())
        modBar.addView(makeModBtn("↓") { pulseEvdev(X11KeyTranslator.EVDEV_DOWN) }, btnLp())
        modBar.addView(makeModBtn("↑") { pulseEvdev(X11KeyTranslator.EVDEV_UP) }, btnLp())
        modBar.addView(makeModBtn("→") { pulseEvdev(X11KeyTranslator.EVDEV_RIGHT) }, btnLp())
        modBar.addView(makeModBtn("HIDE") { hideSoftKeyboard() }, btnLp())

        val modLp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        }
        rootFrame.addView(modBar, modLp)
        imeModifierBar = modBar

        window.decorView.setOnApplyWindowInsetsListener { v, insets ->
            val cutout = insets.displayCutout
            val safeTop = cutout?.safeInsetTop ?: 0
            val safeRight = cutout?.safeInsetRight ?: 0
            val safeLeft = cutout?.safeInsetLeft ?: 0
            applyHudSpineClearance(safeTop, safeLeft, safeRight)
            val imeVisible = insets.isVisible(WindowInsets.Type.ime())
            val imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom
            if (imeVisible) {
                imeCurrentlyVisible = true
                if (interaction.showModifierStrip) {
                    val lp = modBar.layoutParams as FrameLayout.LayoutParams
                    lp.bottomMargin = imeBottom + (6 * d).toInt()
                    modBar.layoutParams = lp
                    modBar.visibility = View.VISIBLE
                }
            } else if (imeCurrentlyVisible) {
                imeCurrentlyVisible = false
                imeSink.imeArmed = false
                imeSink.clearFocus()
                clearStickyModifiers()
                modBar.visibility = View.GONE
                enterImmersiveDesktopMode()
            }
            v.onApplyWindowInsets(insets)
        }
    }

    private fun sendPause() {
        toggleHud(forceHide = true)
        userExplicitlyPaused = true
        pendingAttachUntilMs = 0L
        startService(Intent(this, EntropicSessionService::class.java).apply {
            action = EntropicContracts.ACTION_PAUSE_SESSION
            putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
        })
    }

    private fun sendResume() {
        toggleHud(forceHide = true)
        userExplicitlyPaused = false
        pendingAttachUntilMs = android.os.SystemClock.elapsedRealtime() + 2200L
        glRenderer.setPaused(false)
        pausedOverlay?.visibility = View.GONE
        startService(Intent(this, EntropicSessionService::class.java).apply {
            action = EntropicContracts.ACTION_RESUME_SESSION
            putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
        })
        scheduleValveRefreshPulses()
    }

    // R7-13: shutdown loses unsaved guest work, but every lane that stopped a node was a
    // single tap (HUD button, paused-overlay button, quick-switcher mini-Stop next to
    // Open, node-switcher "Stop All Nodes"). Uninstall/reset/restore all gate behind
    // confirmations — shutdown now does too, for any live node.
    private fun confirmShutdown(title: String, onConfirmed: () -> Unit) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage("Shutting down syncs the guest filesystem and closes the session — any unsaved work inside Linux is lost. Continue?")
            .setPositiveButton("Shut Down") { _, _ -> onConfirmed() }
            .setNegativeButton("Cancel", null)
            .show().also { trackDialog(it) }
    }

    private fun sendGracefulShutdown() {
        toggleHud(forceHide = true)
        shuttingDownThisDistro = true
        userExplicitlyPaused = false
        applyPhaseUi(EntropicSessionService.PHASE_STOPPING)
        if (serviceBound) {
            runCatching { unbindService(sessionConnection) }
            serviceBound = false
        }
        startService(Intent(this, EntropicSessionService::class.java).apply {
            action = EntropicContracts.ACTION_GRACEFUL_SHUTDOWN
            putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
        })
        uiHandler.postDelayed({
            if (isTaskRoot) finishAndRemoveTask() else finish()
        }, 450L)
    }

    private fun openManager() {
        toggleHud(forceHide = true)
        startActivity(Intent(this, ConsoleActivity::class.java).apply {
                putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
    }

    private fun toggleSoftKeyboard() {
        if (imeCurrentlyVisible || imeSink.imeArmed) hideSoftKeyboard() else showSoftKeyboard()
    }

    private fun showSoftKeyboard() {
        imeSink.imeArmed = true
        imeSink.requestFocus()
        uiHandler.postDelayed({
                if (!imeSink.imeArmed) return@postDelayed
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(imeSink, InputMethodManager.SHOW_IMPLICIT)
                window.insetsController?.show(WindowInsets.Type.ime())
            }, 40L)
    }

    private fun hideSoftKeyboard() {
        imeSink.imeArmed = false
        imeCurrentlyVisible = false
        imeSink.clearFocus()
        clearStickyModifiers()
        imeModifierBar?.visibility = View.GONE
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(imeSink.windowToken, 0)
        window.insetsController?.hide(WindowInsets.Type.ime())
        enterImmersiveDesktopMode()
    }

    private fun refreshModifierColors() {
        btnModCtrl?.setBackgroundColor(Color.parseColor(if (stickyCtrl) DatumTokens.HEX_SIGNAL else DatumTokens.HEX_RULE))
        btnModAlt?.setBackgroundColor(Color.parseColor(if (stickyAlt) DatumTokens.HEX_SIGNAL else DatumTokens.HEX_RULE))
    }

    private fun clearStickyModifiers() {
        stickyCtrl = false
        stickyAlt = false
        refreshModifierColors()
    }

    private fun sendCommittedText(text: String) {
        // R14 (audit F-11/KB-3): chars with no evdev mapping used to be silently
        // discarded (`?: continue`) — a Gboard user typing CJK/emoji/accented Latin got
        // ZERO keystrokes into the guest. Batch them through the typetext.in channel;
        // the guest presentd types each codepoint via XKB direct-Unicode keysyms.
        val unmapped = StringBuilder()
        for (ch in text) {
            val mapped = X11KeyTranslator.charToEvdev(ch)
            if (mapped == null) {
                unmapped.append(ch)
                continue
            }
            val (needShift, evdev) = mapped
            val useCtrl = stickyCtrl
            val useAlt = stickyAlt
            if (useCtrl) displayBridge.sendKeyEvent(X11KeyTranslator.EVDEV_CTRL_L + 8, true)
            if (useAlt) displayBridge.sendKeyEvent(X11KeyTranslator.EVDEV_ALT_L + 8, true)
            if (needShift) displayBridge.sendKeyEvent(X11KeyTranslator.EVDEV_SHIFT_L + 8, true)
            displayBridge.sendKeyEvent(evdev + 8, true)
            displayBridge.sendKeyEvent(evdev + 8, false)
            if (needShift) displayBridge.sendKeyEvent(X11KeyTranslator.EVDEV_SHIFT_L + 8, false)
            if (useAlt) displayBridge.sendKeyEvent(X11KeyTranslator.EVDEV_ALT_L + 8, false)
            if (useCtrl) displayBridge.sendKeyEvent(X11KeyTranslator.EVDEV_CTRL_L + 8, false)
            if (useCtrl || useAlt) uiHandler.post { clearStickyModifiers() }
        }
        if (unmapped.isNotEmpty()) {
            displayBridge.typeTextUtf8(unmapped.toString())
        }
    }

    private fun pulseEvdev(evdev: Int) {
        val useCtrl = stickyCtrl
        val useAlt = stickyAlt
        if (useCtrl) displayBridge.sendKeyEvent(X11KeyTranslator.EVDEV_CTRL_L + 8, true)
        if (useAlt) displayBridge.sendKeyEvent(X11KeyTranslator.EVDEV_ALT_L + 8, true)
        displayBridge.sendKeyEvent(evdev + 8, true)
        displayBridge.sendKeyEvent(evdev + 8, false)
        if (useAlt) displayBridge.sendKeyEvent(X11KeyTranslator.EVDEV_ALT_L + 8, false)
        if (useCtrl) displayBridge.sendKeyEvent(X11KeyTranslator.EVDEV_CTRL_L + 8, false)
        if (useCtrl || useAlt) uiHandler.post { clearStickyModifiers() }
    }

    private fun showOneHandPill(viewX: Float, viewY: Float) {
        hideOneHandPill()
        val rootFrame = desktopSurfaceHost.parent as? FrameLayout ?: return
        val d = resources.displayMetrics.density
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor(DatumTokens.HEX_PLATE))
            setPadding((8 * d).toInt(), (6 * d).toInt(), (8 * d).toInt(), (6 * d).toInt())
        }
        fun addPillBtn(text: String, act: () -> Unit) {
            val b = Button(this).apply {
                this.text = text
                textSize = 11f
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                setTextColor(Color.parseColor(DatumTokens.HEX_INK))
                setBackgroundColor(Color.parseColor(DatumTokens.HEX_PLATE_HOVER))
                setPadding((10 * d).toInt(), (4 * d).toInt(), (10 * d).toInt(), (4 * d).toInt())
                setOnClickListener { hideOneHandPill(); act() }
            }
            pill.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (34 * d).toInt()).apply {
                    marginEnd = (6 * d).toInt()
            })
        }
        addPillBtn(if (pointerEngine.dragLockActive) "Drop" else "Drag") { pointerEngine.toggleDragLock() }
        addPillBtn("Right") { displayBridge.sendMouseButton(3, true); displayBridge.sendMouseButton(3, false) }
        addPillBtn("Mid") { displayBridge.sendMouseButton(2, true); displayBridge.sendMouseButton(2, false) }
        addPillBtn("KB") { toggleSoftKeyboard() }
        addPillBtn("✕") {}

        val lp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = (viewX - 110 * d).toInt().coerceIn((12 * d).toInt(), (rootFrame.width - 260 * d).toInt().coerceAtLeast(12))
            topMargin = (viewY - 96 * d).toInt().coerceIn((16 * d).toInt(), (rootFrame.height - 80 * d).toInt().coerceAtLeast(16))
        }
        rootFrame.addView(pill, lp)
        oneHandPill = pill
    }

    private fun hideOneHandPill() {
        val pill = oneHandPill ?: return
        (pill.parent as? ViewGroup)?.removeView(pill)
        oneHandPill = null
    }

    private fun openInteractionDialog() {
        toggleHud(forceHide = true)
        val s = interaction
        val modes = TouchControlMode.entries.toTypedArray()
        val items = arrayOf(
            "Pointer Mode: ${s.touchMode.label}",
            "Trackpad Speed: ${String.format(java.util.Locale.US, "%.2fx", s.trackpadSensitivity)}",
            "Natural 2-Finger Scroll: ${if (s.naturalScroll) "On" else "Off"}",
            "4-Finger Bonk Keyboard: ${if (s.fourFingerKeyboard) "On" else "Off"}",
            "Keyboard Modifier Strip (ESC/CTRL/ALT): ${if (s.showModifierStrip) "On" else "Off"}",
            "Tap-to-Click: ${if (s.tapToClick) "On" else "Off"}",
            "Webcam Lens: ${formatCamLabel(s.cameraLens)}",
            "Mouse Right-Click Policy: ${s.mouseMenuPolicy.label}",
            "Toggle Keyboard Now",
            "Wi-Fi Network Sheet",
            "Bluetooth Devices"
        )
        AlertDialog.Builder(this)
        .setTitle("Interaction & Controls")
        .setItems(items) { _, which ->
            when (which) {
                0 -> {
                    val labels = modes.map { "${it.label} — ${it.summary}" }.toTypedArray()
                    AlertDialog.Builder(this)
                    .setTitle("Select Pointer Control Style")
                    .setSingleChoiceItems(labels, modes.indexOf(s.touchMode)) { dlg, idx ->
                        updateInteraction(s.copy(touchMode = modes[idx]))
                        dlg.dismiss()
                        Toast.makeText(this, "Pointer: ${modes[idx].label}", Toast.LENGTH_SHORT).show()
                    }
                    .show().also { trackDialog(it) }
                }
                1 -> {
                    val next = when {
                        s.trackpadSensitivity < 1.1f -> 1.35f
                        s.trackpadSensitivity < 1.5f -> 1.65f
                        s.trackpadSensitivity < 2.0f -> 2.20f
                        s.trackpadSensitivity < 2.7f -> 2.85f
                        else -> 0.95f
                    }
                    updateInteraction(s.copy(trackpadSensitivity = next))
                    openInteractionDialog()
                }
                2 -> { updateInteraction(s.copy(naturalScroll = !s.naturalScroll)); openInteractionDialog() }
                3 -> { updateInteraction(s.copy(fourFingerKeyboard = !s.fourFingerKeyboard)); openInteractionDialog() }
                4 -> { updateInteraction(s.copy(showModifierStrip = !s.showModifierStrip)); openInteractionDialog() }
                5 -> { updateInteraction(s.copy(tapToClick = !s.tapToClick)); openInteractionDialog() }
                6 -> { cycleCameraLens() }
                7 -> {
                    val nextPolicy = when (s.mouseMenuPolicy) {
                        MouseMenuPolicy.AUTO -> MouseMenuPolicy.FORCE_MOUSE
                        MouseMenuPolicy.FORCE_MOUSE -> MouseMenuPolicy.TOUCH_ONLY
                        MouseMenuPolicy.TOUCH_ONLY -> MouseMenuPolicy.AUTO
                    }
                    updateInteraction(s.copy(mouseMenuPolicy = nextPolicy))
                    openInteractionDialog()
                }
                8 -> { toggleSoftKeyboard() }
                9 -> { HostRadioBridge.openWifiPanel(this) }
                10 -> { HostRadioBridge.openBluetoothSettings(this) }
            }
        }
        .setNegativeButton("Close", null)
        .show().also { trackDialog(it) }
    }

    private fun updateInteraction(next: InteractionSettings) {
        interaction = next
        pointerEngine.settings = next
        InteractionStore.save(this, next)
        btnHudInput?.text = if (next.touchMode == TouchControlMode.TRACKPAD) "Pad" else "Touch"
        btnHudCam?.text = formatCamLabel(next.cameraLens)
    }

    private fun readActiveSessionJson(): JSONObject? {
        val file = File(EntropicContracts.entropicRuntimeDir(this), EntropicSessionService.ACTIVE_STATE_FILE)
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText()) }.getOrNull()
    }

    private fun readNodeJson(targetId: String): JSONObject? {
        val file = File(EntropicContracts.entropicRuntimeDir(this), EntropicContracts.FILE_NODES_STATE)
        if (!file.isFile) return null
        return runCatching {
            val arr = JSONObject(file.readText()).optJSONArray("nodes") ?: return@runCatching null
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("distro_id") == targetId) return@runCatching o
            }
            null
        }.getOrNull()
    }

    private fun readAllLiveNodes(): Map<String, JSONObject> {
        val file = File(EntropicContracts.entropicRuntimeDir(this), EntropicContracts.FILE_NODES_STATE)
        if (!file.isFile || !EntropicContracts.isSessionLive(this)) return emptyMap()
        return runCatching {
            val arr = JSONObject(file.readText()).optJSONArray("nodes") ?: return@runCatching emptyMap()
            val out = LinkedHashMap<String, JSONObject>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("distro_id").orEmpty()
                if (id.isNotBlank()) out[id] = o
            }
            out
        }.getOrDefault(emptyMap())
    }

    // Boot logs grow to megabytes during a 30-60s desktop boot while refreshStatus() ticks at 1Hz;
    // only the LAST non-blank line is displayed, so read a bounded 64KB tail instead of
    // readLines()-ing the whole file on the UI thread every second.
    private fun readLastNonBlankLine(file: File): String? = runCatching {
        if (!file.isFile) return@runCatching null
        val len = file.length()
        if (len <= 0L) return@runCatching null
        val window = minOf(len, 64L * 1024L).toInt()
        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(len - window)
            val buf = ByteArray(window)
            raf.readFully(buf)
            String(buf, Charsets.UTF_8)
                .split('\n')
                .lastOrNull { it.isNotBlank() }
        }
    }.getOrNull()

    /** True when the session phase file was written within [ms] (a live/starting :session). */
    private fun phaseFileLastWrittenWithinMs(ms: Long): Boolean = runCatching {
        val f = File(EntropicContracts.entropicRuntimeDir(this), EntropicContracts.FILE_SESSION_PHASE)
        f.isFile && (System.currentTimeMillis() - f.lastModified()) < ms
    }.getOrDefault(false)

    private fun refreshStatus() {
        // F8c: the 1 Hz tick no longer reads the session JSON files on the main thread — the
        // status I/O executor publishes an immutable snapshot that the UI renders from.
        statusIoExecutor.execute {
            // Resolve the target at execution time so a mid-flight hydrant switch is picked
            // up by the very next published snapshot.
            val nowId = distroId
            // R7-11: the boot-overlay tail lines (hwc-trace + presentd logs, two 64 KB
            // blocking tail reads) are part of this snapshot now instead of running on the
            // UI thread at every tick while the overlay animates.
            val wlNow = isWaylandSelected(nowId)
            val hydrantRt = EntropicContracts.nodeRuntimeDir(this@DesktopActivity, nowId)
            val rtDirNow = if (hydrantRt.listFiles()?.isNotEmpty() == true) hydrantRt
                else EntropicContracts.entropicRuntimeDir(this@DesktopActivity)
            val hwcTraceLast = readLastNonBlankLine(File(rtDirNow, "hwc-trace.log"))
            val presLast = runCatching {
                val primaryLog = if (wlNow) File(rtDirNow, "wl-presentd.log") else File(rtDirNow, "presentd.log")
                val fallbackLog = File(rtDirNow, "presentd.log")
                val chosen = if (primaryLog.isFile) primaryLog else fallbackLog
                readLastNonBlankLine(chosen)
            }.getOrNull()
            val nodeJsonNow = readNodeJson(nowId)
            val activeJsonNow = readActiveSessionJson()
            val allLiveNow = readAllLiveNodes()
            // R8-7: the live node's launch mode for THIS distro, resolved on the executor
            // (nodes_state first, active_session fallback — the same lookup order as
            // EntropicContracts.liveNodeLaunchModeWire) so the resume-frequency START
            // re-issue reads it from the snapshot instead of the file on the UI thread.
            val liveModeWire = allLiveNow[nowId]
                ?.takeIf { o -> o.optString("phase", EntropicSessionService.PHASE_STOPPED).uppercase() != EntropicSessionService.PHASE_STOPPED }
                ?.optString("launch_mode")
                ?.takeIf { it.isNotBlank() }
                ?: activeJsonNow?.takeIf { o ->
                    o.optString("distro_id") == nowId &&
                        o.optString("session_phase", EntropicSessionService.PHASE_STOPPED).uppercase() != EntropicSessionService.PHASE_STOPPED
                }?.optString("launch_mode")?.takeIf { it.isNotBlank() }
            sessionFiles = SessionFilesSnapshot(
                node = nodeJsonNow,
                activeSession = activeJsonNow,
                phase = EntropicContracts.readSessionPhase(this@DesktopActivity),
                allLiveNodes = allLiveNow,
                forDistro = nowId,
                hwcTraceLast = hwcTraceLast,
                presLast = presLast,
                liveLaunchModeWire = liveModeWire
            )
        }
        val def = catalog.findById(distroId)
        val cfg = prefs.getDistroConfig(distroId, def?.defaultDe ?: DesktopFlavor.XFCE)
        val files = sessionFiles
        // F8c (rev 3): gate the node JSON on the snapshot's distro — a hydrant switch
        // mid-tick must never render the previous distro's node state for one pulse.
        val nodeState = files.node?.takeIf { files.forDistro == distroId }
        val activeState = files.activeSession?.takeIf { it.optString("distro_id") == distroId }
        val phase = nodeState?.optString("phase")?.takeIf { it.isNotBlank() }
            ?: activeState?.optString("session_phase")?.takeIf { it.isNotBlank() }
            ?: if (files.phase.isNotBlank()) files.phase else EntropicContracts.readSessionPhase(this)
        // R14 (audit UI-8): never let a stale RUNNING read (pre-shutdown node JSON, up
        // to ~1s old) un-pause the renderer or clear the "Shutting Down…" overlay while
        // our own graceful shutdown is in flight.
        if (!shuttingDownThisDistro &&
            phase != currentPhase && (phase == EntropicSessionService.PHASE_PAUSED || phase == EntropicSessionService.PHASE_RUNNING || phase == EntropicSessionService.PHASE_STOPPING)) {
            applyPhaseUi(phase)
        } else if ((phase == EntropicSessionService.PHASE_STOPPED || phase == EntropicSessionService.PHASE_BOOTING) &&
            currentPhase == EntropicSessionService.PHASE_BOOTING &&
            !EntropicContracts.isSessionProcessRunning(this) &&
            android.os.SystemClock.elapsedRealtime() - launchRequestedAtMs > 12_000L &&
            phaseFileLastWrittenWithinMs(12_000L).not()
        ) {
            // The tick deliberately never applies STOPPED (transient phases during restarts),
            // but a :session process that died WITHOUT a final broadcast (LMKD kill, native
            // crash) would otherwise leave the BOOTING overlay spinning forever at 1 Hz.
            // The phase file itself can be left at either STOPPED (post-stop write landed)
            // or stuck at BOOTING (killed mid-boot, before any transition) — both dead
            // states now recover. Two gates absorb restart races: the 12s age since the
            // activity-tracked launch (process-list lag while a STICKY-restarted :session
            // boots), and the phase FILE's own write recency — an externally-dispatched
            // START_SESSION (companion CONTROL path, service-direct intent) resets nothing
            // in this activity, but its freshly-written phase file suppresses recovery
            // until the new :session has had time to appear in the process list.
            applyPhaseUi(EntropicSessionService.PHASE_STOPPED)
        }
        val name = displayDistroName()
        btnHudDpiCycle.text = "DPI: ${cfg.displayDpi}"
        btnHudRes?.text = "${cfg.displayWidth}×${cfg.displayHeight}"
        // R15 (audit F-26): a view-only flip does not touch cfg — the label must track
        // what the user actually sees, not what the config says.
        btnHudOrient?.text = if ((transientOrientation ?: cfg.displayOrientation) == "portrait") "Port" else "Land"
        refreshHudNodeChips()

        if (activeLaunchMode == LaunchMode.HEADLESS_WEB) {
            probeLocalWebEndpoints()
            tvHudDistro.text = "$name • Hardware WebView • ${if (activeWebUrl.isNotBlank()) activeWebUrl.removePrefix("http://") else "Probing..."}"
            if (!liveFramesReceived && currentPhase != EntropicSessionService.PHASE_PAUSED && currentPhase != EntropicSessionService.PHASE_STOPPING) {
                // R7-15: once the probe has failed for ~10 s, show the install hint instead
                // of the eternal "Probing..." text.
                tvFallbackTitle.text = if (webProbeHintText != null) {
                    "$name Hardware WebView — No Web Terminal Yet"
                } else {
                    "$name Hardware WebView Starting..."
                }
                tvFallbackDetail.text = webProbeHintText ?: buildString {
                    appendLine("Zero-X11 Browser Floor (Chromium Skia/Vulkan WebView)")
                    appendLine("Probing http://127.0.0.1:8080 (code-server) and :7681 (ttyd)...")
                    appendLine("Tap the top-right bezel notch for toolbar.")
                }.trimEnd()
            }
            return
        }

        val pipeWire = nodeState?.optString("pipe")?.takeIf { it.isNotBlank() }
            ?: activeState?.optString("pipe")?.takeIf { it.isNotBlank() }
        val pipe = pipeWire?.let { GpuPipe.fromWire(it) } ?: (cfg.latchedPipe ?: cfg.gpuPipe)
        val renderer = nodeState?.optString("renderer").orEmpty()
            .ifBlank { activeState?.optString("renderer").orEmpty() }
            .ifBlank { pipe.displayLabel }
        val st = glRenderer.syncFromNative()
        val hasFrames = st.frameSeq > 0L
        if (hasFrames && !liveFramesReceived) {
            liveFramesReceived = true
            if (currentPhase != EntropicSessionService.PHASE_PAUSED && currentPhase != EntropicSessionService.PHASE_STOPPING) {
                desktopFallbackOverlay.visibility = View.GONE
                if (!holdingFatalRecoveryPopup) {
                    runCatching { activeSelfHealDialog?.dismiss() }
                }
            }
        }

        val dispTag = EntropicContracts.nodeDisplayString(distroId)
        tvHudDistro.text = "$name ($dispTag) • $renderer • ${st.transportBadge()} ${st.refreshHz}Hz"
        if (!liveFramesReceived && currentPhase != EntropicSessionService.PHASE_PAUSED && currentPhase != EntropicSessionService.PHASE_STOPPING) {
            // R7-11: tail lines come from the statusIoExecutor snapshot (files), not from
            // two 64 KB blocking tail reads on the UI thread at every 1 Hz tick.
            val hwcLast = files.hwcTraceLast
            val isWl = displayBridge.isWaylandActive()
            val presLast = files.presLast
            tvFallbackTitle.text = "$name Direct HWC Display Starting..."
            tvFallbackDetail.text = buildString {
                appendLine("Hydrant: $distroId (${if (isWl) "wayland-0" else dispTag}) • Graphics: $renderer")
                appendLine("Display: ${st.transportBadge()} @ ${st.refreshHz}Hz (${if (isWl) "Wayland + ASurfaceControl" else "MIT-SHM + ASurfaceControl"})")
                appendLine("Pointer: ${interaction.touchMode.label} • 4-Finger Bonk = Keyboard")
                appendLine("Socket: ${if (st.socketConnected) "Connected" else "Connecting"} • Seq: ${st.frameSeq.coerceAtLeast(lastFrameSeq)}")
                if (!hwcLast.isNullOrBlank()) appendLine("HWC: ${hwcLast.take(86)}")
                if (!presLast.isNullOrBlank()) appendLine("Guest: ${presLast.take(86)}")
                appendLine("Double-tap top center for toolbar.")
            }.trimEnd()
        }
    }

    private fun openNodeSwitcherDialog() {
        toggleHud(forceHide = true)
        val installed = catalog.allDistros().filter { def ->
            val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
            cfg.isDeployed && EntropicContracts.isDistroFilesystemReady(this, def.id)
        }
        if (installed.isEmpty()) return
        // R7-10: this one-shot readAllLiveNodes() ran on the Main thread — the 1 Hz
        // statusIoExecutor snapshot (F8c) already publishes the identical map; render from
        // it (<= 1 s stale) instead of re-reading nodes_state.json at click time.
        val liveMap = sessionFiles.allLiveNodes
        val labels = installed.map { def ->
            val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
            val name = cfg.customLabel.ifBlank { def.displayName }
            val node = liveMap[def.id]
            val disp = EntropicContracts.nodeDisplayString(def.id)
            val pids = node?.optInt("pid_count", 0) ?: 0
            val rss = node?.optLong("rss_mb", 0L) ?: 0L
            val resTag = if (pids > 0) " • ${pids}p/${rss}MB" else ""
            when {
                // R14 (audit UI-6): require a LIVE node for the "Active" label — when the
                // node is absent (boot died), `null != PAUSED` is true and a dead distro
                // was labeled "Active" instead of "Launch".
                def.id == distroId && node != null && node.optString("phase") == EntropicSessionService.PHASE_RUNNING -> "● $name ($disp)$resTag — Active"
                node?.optString("phase") == EntropicSessionService.PHASE_PAUSED -> "◐ $name ($disp)$resTag — Suspended (Continue)"
                node != null -> "● $name ($disp)$resTag — Live"
                else -> "○ $name ($disp) — Launch"
            }
        }.toTypedArray()

        val builder = AlertDialog.Builder(this)
            .setTitle("Switch Linux System")
            .setItems(labels) { _, which ->
                val target = installed[which]
                if (target.id == distroId) {
                    if (currentPhase == EntropicSessionService.PHASE_PAUSED) sendResume()
                    return@setItems
                }
                switchToHydrantInPlace(target.id)
            }
            .setNegativeButton("Close", null)
        if (liveMap.size > 1) {
            builder.setNeutralButton("Stop All Nodes") { _, _ ->
                // R7-13: destructive, single-tap, and un-confirmable — same guard as the
                // other shutdown lanes.
                confirmShutdown("Stop All Linux Nodes") {
                    shuttingDownThisDistro = true
                    userExplicitlyPaused = false
                    applyPhaseUi(EntropicSessionService.PHASE_STOPPING)
                    if (serviceBound) {
                        runCatching { unbindService(sessionConnection) }
                        serviceBound = false
                    }
                    startService(Intent(this, EntropicSessionService::class.java).apply {
                        action = EntropicContracts.ACTION_SHUTDOWN_ALL
                    })
                    uiHandler.postDelayed({ if (isTaskRoot) finishAndRemoveTask() else finish() }, 450L)
                }
            }
        }
        // R7-8: this was the only untracked dialog in the file — a destroy-while-open
        // (shutdown triggered from Landing/notification) leaked its window.
        builder.show().also { trackDialog(it) }
    }

    private fun switchToHydrantInPlace(targetDistroId: String) {
        distroId = targetDistroId
        prefs.updateGlobalSettings { it.copy(activeDistroId = targetDistroId) }
        val newMode = resolveLaunchMode(null)
        val modeChanged = (newMode != activeLaunchMode)
        activeLaunchMode = newMode
        val now = android.os.SystemClock.elapsedRealtime()
        launchRequestedAtMs = now
        pendingAttachUntilMs = now + 2200L
        sawLivePhaseThisLaunch = false
        userExplicitlyPaused = false
        shuttingDownThisDistro = false
        liveFramesReceived = false
        lastFrameSeq = 0L
        glRenderer.resetFrameGate()
        currentPhase = EntropicSessionService.PHASE_BOOTING
        glRenderer.setPaused(false)
        pausedOverlay?.visibility = View.GONE
        desktopFallbackOverlay.visibility = View.VISIBLE
        syncDisplayBridgeVram(targetDistroId)
        displayBridge.setTargetDistro(targetDistroId, isWaylandSelected(targetDistroId))
        if (modeChanged || (newMode == LaunchMode.DESKTOP && surfaceView == null) || (newMode == LaunchMode.HEADLESS_WEB && hardwareWebView == null)) {
            mountDisplaySurface()
        }
        updateTaskDescription()
        ensureDesktopSessionRunning()
        scheduleValveRefreshPulses()
        refreshStatus()
        Toast.makeText(this, "Switching to ${displayDistroName()}...", Toast.LENGTH_SHORT).show()
    }

    private fun syncDisplayBridgeVram(targetId: String) {
        val def = catalog.findById(targetId)
        val cfg = prefs.getDistroConfig(targetId, def?.defaultDe ?: DesktopFlavor.XFCE)
        val drv = if (cfg.displayDriver != com.entropic.linux.data.DisplayDriver.AUTO) {
            cfg.displayDriver
        } else {
            cfg.latchedDisplayDriver ?: com.entropic.linux.data.DisplayDriver.X11_ZINK_HWC
        }
        val vramMb = com.entropic.linux.runtime.VramBudgetPolicy.resolvePlan(
            caps = cachedCaps(),
            distro = def,
            cfg = cfg,
            activePipe = cfg.latchedPipe ?: cfg.gpuPipe,
            activeDriver = drv
        ).resolvedVramMb
        displayBridge.setVramBudgetMb(vramMb)
    }

    private fun flatHudDrawable(fillHex: String, strokeHex: String = DatumTokens.HEX_RULE, radiusDp: Int = 2): GradientDrawable {
        val d = resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp.coerceIn(0, 2) * d
            setColor(Color.parseColor(fillHex))
            setStroke((1 * d).toInt().coerceAtLeast(1), Color.parseColor(strokeHex))
        }
    }

    private fun smartSyncClipboard() {
        val outFile = displayBridge.clipboardOutFile
        val outMod = if (outFile.isFile) outFile.lastModified() else 0L
        if (outMod > lastClipOutSeenMs && outFile.length() > 0L) {
            lastClipOutSeenMs = outMod
            pullLinuxClipboardToAndroid()
        } else {
            pushAndroidClipboardToLinux(showToast = true)
        }
    }

    private fun togglePrimaryTouchMode() {
        val nextMode = if (interaction.touchMode == TouchControlMode.TRACKPAD) {
            TouchControlMode.DIRECT_TOUCH
        } else {
            TouchControlMode.TRACKPAD
        }
        interaction = interaction.copy(touchMode = nextMode)
        InteractionStore.save(this, interaction)
        pointerEngine.settings = interaction
        btnHudInput?.text = if (nextMode == TouchControlMode.TRACKPAD) "Pad" else "Touch"
        Toast.makeText(this, "Input: ${nextMode.label} (Right-click / Hold for all modes)", Toast.LENGTH_SHORT).show()
    }

    private fun refreshHudNodeChips() {
        val strip = hudNodesStrip ?: return
        val d = resources.displayMetrics.density
        val liveMap = sessionFiles.allLiveNodes
        val ordered = liveMap.values.sortedByDescending { it.optString("distro_id") == distroId }
        val shown = ordered.take(2)
        val extraCount = (liveMap.size - shown.size).coerceAtLeast(0)
        // F18: diff-based strip — the 1 Hz tick only rebuilds the chips when the live set,
        // phases, or overflow count actually changed, instead of removeAllViews() every second.
        val signature = buildString {
            shown.forEach { n ->
                append(n.optString("distro_id")).append('|').append(n.optString("phase")).append(';')
            }
            append('#').append(extraCount).append('@').append(distroId)
        }
        if (signature == lastHudChipsSignature && strip.childCount > 0) return
        lastHudChipsSignature = signature
        strip.removeAllViews()
        shown.forEach { node ->
            val id = node.optString("distro_id")
            val def = catalog.findById(id)
            val fullName = def?.let { prefs.getDistroConfig(it.id, it.defaultDe).customLabel.ifBlank { it.displayName } }
                ?: node.optString("distro_name", id)
            val shortName = fullName.substringBefore(" ").take(9)
            // R15 (audit F-25): '!= PAUSED' styled a STOPPING node as ● active while it
            // spun down; aligned with UI-6's switcher test (RUNNING), with BOOTING still
            // counting as active for the current distro.
            val nodePhase = node.optString("phase")
            val isActive = (id == distroId &&
                (nodePhase == EntropicSessionService.PHASE_RUNNING || nodePhase == EntropicSessionService.PHASE_BOOTING))
            val fill = DatumTokens.HEX_PLATE
            val stroke = if (isActive) DatumTokens.HEX_SIGNAL else DatumTokens.HEX_CAUTION
            val txt = if (isActive) DatumTokens.HEX_SIGNAL else DatumTokens.HEX_CAUTION
            strip.addView(Button(this).apply {
                text = "${if (isActive) "●" else "◐"} $shortName"
                textSize = 11f
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                setTextColor(Color.parseColor(txt))
                background = flatHudDrawable(fill, stroke, 2)
                setPadding((9 * d).toInt(), 0, (9 * d).toInt(), 0)
                setOnClickListener {
                    toggleHud(forceHide = true)
                    if (id == distroId) {
                        if (currentPhase == EntropicSessionService.PHASE_PAUSED) sendResume()
                    } else {
                        switchToHydrantInPlace(id)
                    }
                }
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (32 * d).toInt()).apply {
                    marginEnd = (5 * d).toInt()
                }
            })
        }
        val plusBtn = Button(this).apply {
            text = if (extraCount > 0) "+$extraCount" else "+"
            textSize = 11f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setTextColor(Color.parseColor(DatumTokens.HEX_INK_SECONDARY))
            background = flatHudDrawable(DatumTokens.HEX_PLATE, DatumTokens.HEX_RULE, 2)
            setPadding((9 * d).toInt(), 0, (9 * d).toInt(), 0)
            setOnClickListener { openNodeSwitcherDialog() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (32 * d).toInt()).apply {
                marginEnd = (6 * d).toInt()
            }
        }
        strip.addView(plusBtn)
        btnHudNodes = plusBtn
    }

    private fun setupHudControls() {
        val d = resources.displayMetrics.density
        desktopHudBar.background = flatHudDrawable(DatumTokens.HEX_GROUND, DatumTokens.HEX_RULE, 2)
        btnHudDpiCycle.background = flatHudDrawable(DatumTokens.HEX_PLATE, DatumTokens.HEX_RULE, 2)
        btnHudSafeReboot.background = flatHudDrawable(DatumTokens.HEX_PLATE, DatumTokens.HEX_CAUTION, 2)
        btnHudConsole.background = flatHudDrawable(DatumTokens.HEX_PLATE, DatumTokens.HEX_RULE, 2)
        btnHudShutdown.background = flatHudDrawable(DatumTokens.HEX_WELL, DatumTokens.HEX_STOP, 2)

        fun makeHudBtn(
            label: String,
            colorHex: String,
            strokeHex: String = DatumTokens.HEX_RULE,
            onMenu: (() -> Unit)? = null,
            onClick: () -> Unit
        ): Button = Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setTextColor(Color.parseColor(colorHex))
            val idleBg = flatHudDrawable(DatumTokens.HEX_PLATE, strokeHex, 2)
            val hoverBg = flatHudDrawable(DatumTokens.HEX_PLATE_HOVER, DatumTokens.HEX_SIGNAL, 2)
            if (onMenu != null) {
                // F17: compose the hover background swap INTO the adaptive menu trigger's hover
                // listener; attaching a second setOnHoverListener afterwards would clobber its
                // mouse-hover stroke tint (the previous bug on the Pad/Touch + Clip buttons).
                setAdaptiveMenuTrigger(onMenu) { v, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_HOVER_ENTER -> v.background = hoverBg
                        MotionEvent.ACTION_HOVER_EXIT -> v.background = idleBg
                    }
                }
            } else {
                EntropicUiCompanion.attachDesktopHover(this, idleBg, hoverBg)
            }
            setPadding((10 * d).toInt(), 0, (10 * d).toInt(), 0)
            setOnClickListener { onClick() }
        }
        val hudLp = { LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (32 * d).toInt()).apply { marginEnd = (5 * d).toInt() } }

        // Tier 1: Direct inline live hydrant chips + 1-tap hotkeys (KB, Pad/Touch, Smart Clip, Suspend, Home*, More)
        desktopHudPrimaryRow.removeAllViews()
        val nodesStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hudNodesStrip = nodesStrip
        desktopHudPrimaryRow.addView(nodesStrip)
        refreshHudNodeChips()

        val kbBtn = makeHudBtn("KB", DatumTokens.HEX_INK) { toggleHud(forceHide = true); toggleSoftKeyboard() }
        desktopHudPrimaryRow.addView(kbBtn, hudLp())
        btnHudKb = kbBtn

        val inLabel = if (interaction.touchMode == TouchControlMode.TRACKPAD) "Pad" else "Touch"
        val inBtn = makeHudBtn(inLabel, DatumTokens.HEX_SIGNAL, onMenu = { openInteractionDialog() }) { togglePrimaryTouchMode() }
        desktopHudPrimaryRow.addView(inBtn, hudLp())
        btnHudInput = inBtn

        val clipBtn = makeHudBtn("Clip ⇄", DatumTokens.HEX_PROVEN, onMenu = { openClipboardDialog() }) { toggleHud(forceHide = true); smartSyncClipboard() }
        desktopHudPrimaryRow.addView(clipBtn, hudLp())

        val pauseBtn = makeHudBtn("Suspend", DatumTokens.HEX_CAUTION, DatumTokens.HEX_CAUTION) {
            if (currentPhase == EntropicSessionService.PHASE_PAUSED) sendResume() else sendPause()
        }
        desktopHudPrimaryRow.addView(pauseBtn, hudLp())
        btnHudPause = pauseBtn

        if (EntropicUiCompanion.isInstalled(this)) {
            val homeBtn = makeHudBtn("Home", DatumTokens.HEX_SIGNAL, DatumTokens.HEX_RULE_ACTIVE) {
                toggleHud(forceHide = true)
                EntropicUiCompanion.openEntropicUiDesktop(this)
            }
            desktopHudPrimaryRow.addView(homeBtn, hudLp())
        }

        val moreBtn = makeHudBtn("⋯", DatumTokens.HEX_INK_SECONDARY) {
            desktopHudSecondaryScroll.visibility =
                if (desktopHudSecondaryScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        desktopHudPrimaryRow.addView(moreBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (32 * d).toInt()))

        // Tier 2: Secondary controls (Res + Orient + Cam inserted before DPI; Shutdown isolated on the right)
        val def0 = catalog.findById(distroId)
        val cfg0 = prefs.getDistroConfig(distroId, def0?.defaultDe ?: DesktopFlavor.XFCE)
        val resBtn = makeHudBtn("${cfg0.displayWidth}×${cfg0.displayHeight}", DatumTokens.HEX_SIGNAL) {
            promptResolutionPicker()
        }
        val orientBtn = makeHudBtn(if (cfg0.displayOrientation == "portrait") "Port" else "Land", DatumTokens.HEX_SIGNAL) {
            promptOrientationToggle()
        }
        val camBtn = makeHudBtn(formatCamLabel(interaction.cameraLens), DatumTokens.HEX_INK_SECONDARY) { cycleCameraLens() }
        val dpiIdx = desktopHudSecondaryRow.indexOfChild(btnHudDpiCycle).coerceAtLeast(1)
        desktopHudSecondaryRow.addView(resBtn, dpiIdx, hudLp())
        desktopHudSecondaryRow.addView(orientBtn, dpiIdx + 1, hudLp())
        desktopHudSecondaryRow.addView(camBtn, dpiIdx + 2, hudLp())
        btnHudRes = resBtn
        btnHudOrient = orientBtn
        btnHudCam = camBtn

        // 1-tap bezel notch toggles HUD immediately (zero secret double-tap)
        hudTriggerZone.setOnClickListener {
            toggleHud()
        }
        tvHudDistro.setOnClickListener { anchor ->
            // R7-10: one-shot Main-thread read -> the F8c statusIoExecutor snapshot.
            val liveMap = sessionFiles.allLiveNodes
            val liveSnaps = liveMap.values.mapNotNull { o ->
                val id = o.optString("distro_id").orEmpty()
                if (id.isBlank()) null else LiveHydrantSnapshot(
                    distroId = id,
                    distroName = o.optString("distro_name").ifBlank { id },
                    phase = o.optString("phase", EntropicSessionService.PHASE_STOPPED),
                    attached = o.optBoolean("attached", false),
                    display = o.optString("display").ifBlank { EntropicContracts.nodeDisplayString(id) },
                    renderer = o.optString("renderer").orEmpty(),
                    pidCount = o.optInt("pid_count", 0),
                    rssMb = o.optLong("rss_mb", 0L)
                )
            }
            SystemsQuickSwitcher.showDropdown(
                activity = this,
                anchor = anchor,
                catalog = catalog,
                prefs = prefs,
                liveHydrants = liveSnaps,
                currentDistroId = distroId,
                onLaunch = { targetId, safe2d ->
                    toggleHud(forceHide = true)
                    if (targetId == distroId && !safe2d) {
                        if (activeLaunchMode == LaunchMode.HEADLESS_WEB) {
                            probeLocalWebEndpoints(forceReload = true)
                        } else {
                            displayBridge.requestFullRefresh()
                        }
                        refreshStatus()
                    } else {
                        startActivity(Intent(this, DesktopActivity::class.java).apply {
                            putExtra(EntropicContracts.EXTRA_DISTRO_ID, targetId)
                            putExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, safe2d)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        })
                    }
                },
                onSuspend = { targetId ->
                    if (targetId == distroId) {
                        sendPause()
                    } else {
                        runCatching {
                            startService(Intent(this, EntropicSessionService::class.java).apply {
                                action = EntropicContracts.ACTION_PAUSE_SESSION
                                putExtra(EntropicContracts.EXTRA_DISTRO_ID, targetId)
                            })
                        }
                    }
                },
                onStop = { targetId ->
                    if (targetId == distroId) {
                        confirmShutdown("Shut Down Linux") { sendGracefulShutdown() }
                    } else {
                        confirmShutdown("Shut Down ${targetId.replace('_', ' ')}") {
                            runCatching {
                                startService(Intent(this, EntropicSessionService::class.java).apply {
                                    action = EntropicContracts.ACTION_GRACEFUL_SHUTDOWN
                                    putExtra(EntropicContracts.EXTRA_DISTRO_ID, targetId)
                                })
                            }
                        }
                    }
                },
                onOpenManage = { openManager() }
            )
        }
        btnHudDpiCycle.setOnClickListener {
            val def = catalog.findById(distroId)
            val cfg = prefs.getDistroConfig(distroId, def?.defaultDe ?: DesktopFlavor.XFCE)
            val nextDpi = when (cfg.displayDpi) { 96 -> 120; 120 -> 144; 144 -> 168; else -> 96 }
            prefs.updateDistroConfig(distroId, def?.defaultDe ?: DesktopFlavor.XFCE) { it.copy(displayDpi = nextDpi) }
            refreshStatus()
            AlertDialog.Builder(this)
                .setTitle("Display DPI Set to $nextDpi")
                .setMessage("Apply immediately by restarting this desktop display, or wait until next launch?")
                .setPositiveButton("Apply & Restart Now") { _, _ ->
                    toggleHud(forceHide = true)
                    val now = android.os.SystemClock.elapsedRealtime()
                    launchRequestedAtMs = now
                    pendingAttachUntilMs = now + 4500L
                    sawLivePhaseThisLaunch = false
                    liveFramesReceived = false
                    lastFrameSeq = 0L
                    currentPhase = EntropicSessionService.PHASE_BOOTING
                    desktopFallbackOverlay.visibility = View.VISIBLE
                    startService(Intent(this, EntropicSessionService::class.java).apply {
                        action = EntropicContracts.ACTION_UPDATE_DISPLAY
                        putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                        putExtra(EntropicContracts.EXTRA_RESTART_NOW, true)
                    })
                    scheduleValveRefreshPulses()
                }
                .setNegativeButton("Next Launch") { _, _ ->
                    startService(Intent(this, EntropicSessionService::class.java).apply {
                        action = EntropicContracts.ACTION_UPDATE_DISPLAY
                        putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                    })
                }
                .show().also { trackDialog(it) }
        }
        btnHudSafeReboot.setOnClickListener {
            toggleHud(forceHide = true)
            liveFramesReceived = false
            desktopFallbackOverlay.visibility = View.VISIBLE
            ContextCompat.startForegroundService(this, Intent(this, EntropicSessionService::class.java).apply {
                action = EntropicContracts.ACTION_RESTART_SAFE_MODE
                putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
            })
        }
        btnHudConsole.setOnClickListener { openManager() }
        btnHudShutdown.setOnClickListener { confirmShutdown("Shut Down Linux") { sendGracefulShutdown() } }
        applyHudSpineClearance()
        toggleHud(forceHide = true)
    }

    private fun promptResolutionPicker() {
        val def = catalog.findById(distroId)
        val cfg = prefs.getDistroConfig(distroId, def?.defaultDe ?: DesktopFlavor.XFCE)
        val nat = com.entropic.linux.runtime.HardwareProbe(this).queryNativeDisplayProfile()
        val options = listOf(
            Triple("720p Fast (1280×720 @ 96 DPI)", 1280 to 720, 96),
            Triple("1080p Cast / Monitor (1920×1080 @ 120 DPI)", 1920 to 1080, 120),
            Triple("Cast 16:10 Workstation (1920×1200 @ 120 DPI)", 1920 to 1200, 120),
            Triple("Device Native HWC-Safe (${nat.safeWidth}×${nat.safeHeight} @ ${nat.recommendedDpi} DPI)", nat.safeWidth to nat.safeHeight, nat.recommendedDpi)
        )
        val labels = options.map { it.first }.toTypedArray()
        val curIdx = options.indexOfFirst { it.second.first == cfg.displayWidth && it.second.second == cfg.displayHeight }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Desktop / Cast Viewport Resolution")
            .setSingleChoiceItems(labels, curIdx) { dlg, which ->
                val (_, wh, dpi) = options[which]
                prefs.updateDistroConfig(distroId, def?.defaultDe ?: DesktopFlavor.XFCE) {
                    it.copy(displayWidth = wh.first, displayHeight = wh.second, displayDpi = dpi)
                }
                refreshStatus()
                dlg.dismiss()
                AlertDialog.Builder(this)
                    .setTitle("Resolution Set to ${wh.first}×${wh.second}")
                    .setMessage("Restart this desktop display now to apply immediately, or keep until next launch?")
                    .setPositiveButton("Apply & Restart Now") { _, _ ->
                        toggleHud(forceHide = true)
                        val now = android.os.SystemClock.elapsedRealtime()
                        launchRequestedAtMs = now
                        pendingAttachUntilMs = now + 4500L
                        sawLivePhaseThisLaunch = false
                        liveFramesReceived = false
                        lastFrameSeq = 0L
                        currentPhase = EntropicSessionService.PHASE_BOOTING
                        desktopFallbackOverlay.visibility = View.VISIBLE
                        startService(Intent(this, EntropicSessionService::class.java).apply {
                            action = EntropicContracts.ACTION_UPDATE_DISPLAY
                            putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                            putExtra(EntropicContracts.EXTRA_RESTART_NOW, true)
                        })
                        scheduleValveRefreshPulses()
                    }
                    .setNegativeButton("Next Launch") { _, _ ->
                        startService(Intent(this, EntropicSessionService::class.java).apply {
                            action = EntropicContracts.ACTION_UPDATE_DISPLAY
                            putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                        })
                    }
                    .show().also { trackDialog(it) }
            }
            .setNegativeButton("Close", null)
            .show().also { trackDialog(it) }
    }

    private fun isEntropicTierActive(targetId: String = distroId): Boolean {
        val def = catalog.findById(targetId)
        val cfg = prefs.getDistroConfig(targetId, def?.defaultDe ?: DesktopFlavor.XFCE)
        return cfg.guiTier == com.entropic.linux.data.GuiTier.ENTROPIC
    }

    private fun isTvUiMode(): Boolean {
        val uiMode = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK
        if (uiMode == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION) return true
        return runCatching { packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) }.getOrDefault(false)
    }

    private fun applyHudSpineClearance(safeTop: Int = 0, safeLeft: Int = 0, safeRight: Int = 0) {
        val d = resources.displayMetrics.density
        val entropic = isEntropicTierActive()
        val spinePx = if (entropic) {
            val railDp = if (isTvUiMode()) {
                com.entropic.linux.ui.datum.DatumTokens.RAIL_HEIGHT_TV_DP
            } else {
                com.entropic.linux.ui.datum.DatumTokens.RAIL_HEIGHT_PHONE_DP
            }
            com.entropic.linux.ui.datum.DatumTokens.dp(this, railDp)
        } else {
            (26 * d).toInt()
        }
        (hudTriggerZone.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            val newEnd = (if (entropic) (4 * d).toInt() else (14 * d).toInt()) + safeRight
            val newTop = safeTop
            if (lp.marginEnd != newEnd || lp.topMargin != newTop) {
                lp.marginEnd = newEnd
                lp.topMargin = newTop
                hudTriggerZone.layoutParams = lp
            }
        }
        (desktopHudBar.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            val newTop = spinePx + safeTop
            val newStart = if (entropic) safeLeft else (8 * d).toInt() + safeLeft
            val newEnd = if (entropic) safeRight else (8 * d).toInt() + safeRight
            if (lp.topMargin != newTop || lp.marginStart != newStart || lp.marginEnd != newEnd) {
                lp.topMargin = newTop
                lp.marginStart = newStart
                lp.marginEnd = newEnd
                desktopHudBar.layoutParams = lp
            }
        }
    }

    private fun toggleHud(forceHide: Boolean = false) {
        val show = !forceHide && desktopHudBar.visibility != View.VISIBLE
        if (show) {
            val cutout = window.decorView.rootWindowInsets?.displayCutout
            applyHudSpineClearance(
                safeTop = cutout?.safeInsetTop ?: 0,
                safeLeft = cutout?.safeInsetLeft ?: 0,
                safeRight = cutout?.safeInsetRight ?: 0
            )
            refreshHudNodeChips()
        } else {
            desktopHudSecondaryScroll.visibility = View.GONE
        }
        desktopHudBar.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun isWaylandSelected(targetId: String = distroId): Boolean {
        /* R9-17: activeDatumDrivers is written by :session — in :display it is always
         * empty. The node-runtime file is the cross-process source of truth. */
        File(EntropicContracts.nodeRuntimeDir(this, targetId), "datum_driver")
            .takeIf { it.isFile }
            ?.let { f ->
                runCatching { f.readText().trim() }.getOrNull()
                    ?.let { com.entropic.linux.data.DisplayDriver.fromWire(it).isWayland }
                    ?.let { return it }
            }
        EntropicSessionService.activeDatumDrivers[targetId]?.let { return it.isWayland }
        val def = catalog.findById(targetId)
        val cfg = prefs.getDistroConfig(targetId, def?.defaultDe ?: DesktopFlavor.XFCE)
        val effective = if (cfg.displayDriver != com.entropic.linux.data.DisplayDriver.AUTO) {
            cfg.displayDriver
        } else {
            cfg.latchedDisplayDriver ?: if (cfg.guiTier == com.entropic.linux.data.GuiTier.ENTROPIC) {
                com.entropic.linux.data.DisplayDriver.WAYLAND_SHM
            } else {
                com.entropic.linux.data.DisplayDriver.X11_ZINK_HWC
            }
        }
        return effective.isWayland
    }

    private fun applyOrientationLockFromPrefs() {
        val def = catalog.findById(distroId)
        val cfg = prefs.getDistroConfig(distroId, def?.defaultDe ?: DesktopFlavor.XFCE)
        transientOrientation = null /* R15 (audit F-26): the cfg lock is re-applied — the label follows cfg again */
        val target = if (cfg.displayOrientation == "portrait") {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        if (requestedOrientation != target) {
            requestedOrientation = target
        }
    }

    private fun promptOrientationToggle() {
        val def = catalog.findById(distroId)
        val cfg = prefs.getDistroConfig(distroId, def?.defaultDe ?: DesktopFlavor.XFCE)
        val nextOrient = if (cfg.displayOrientation == "portrait") "landscape" else "portrait"
        val label = if (nextOrient == "portrait") "Portrait" else "Landscape"
        AlertDialog.Builder(this)
            .setTitle("Switch Display to $label")
            .setMessage("Apply Native $label swaps Xvfb resolution 1:1 (restarts desktop panels cleanly). Flip View Only rotates immediately without closing running apps.")
            .setPositiveButton("Apply Native (Restart Display)") { _, _ ->
                prefs.updateDistroConfig(distroId, def?.defaultDe ?: DesktopFlavor.XFCE) {
                    it.copy(displayOrientation = nextOrient)
                }
                applyOrientationLockFromPrefs()
                toggleHud(forceHide = true)
                val now = android.os.SystemClock.elapsedRealtime()
                launchRequestedAtMs = now
                pendingAttachUntilMs = now + 4500L
                sawLivePhaseThisLaunch = false
                liveFramesReceived = false
                lastFrameSeq = 0L
                currentPhase = EntropicSessionService.PHASE_BOOTING
                desktopFallbackOverlay.visibility = View.VISIBLE
                startService(Intent(this, EntropicSessionService::class.java).apply {
                    action = EntropicContracts.ACTION_UPDATE_DISPLAY
                    putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                    putExtra(EntropicContracts.EXTRA_RESTART_NOW, true)
                })
                scheduleValveRefreshPulses()
                refreshStatus()
            }
            .setNeutralButton("Flip View Only (Keep Apps)") { _, _ ->
                requestedOrientation = if (nextOrient == "portrait") {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                }
                transientOrientation = nextOrient /* R15 (audit F-26): keep the 1 Hz label in sync with the flipped view */
                btnHudOrient?.text = if (nextOrient == "portrait") "Port" else "Land"
                toggleHud(forceHide = true)
            }
            .setNegativeButton("Cancel", null)
            .show().also { trackDialog(it) }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_E && event.isCtrlPressed && event.isAltPressed && event.isShiftPressed) {
            toggleHud()
            return true
        }
        if (activeLaunchMode == LaunchMode.HEADLESS_WEB) {
            return super.dispatchKeyEvent(event)
        }
        if (forwardKeyEventToX11(event)) return true
        return super.dispatchKeyEvent(event)
    }

    private fun forwardKeyEventToX11(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_MULTIPLE) {
            val chars = event.characters
            if (!chars.isNullOrEmpty()) {
                sendCommittedText(chars)
                return true
            }
            return false
        }
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        if (event.scanCode > 0) {
            displayBridge.sendKeyEvent(event.scanCode + 8, down)
            return true
        }
        val evdev = X11KeyTranslator.androidKeyToEvdev(event.keyCode)
        if (evdev > 0) {
            if (down && (stickyCtrl || stickyAlt)) {
                pulseEvdev(evdev)
                return true
            }
            displayBridge.sendKeyEvent(evdev + 8, down)
            return true
        }
        if (down && event.unicodeChar > 0) {
            sendCommittedText(event.unicodeChar.toChar().toString())
            return true
        }
        return false
    }

    private fun formatCamLabel(lens: String): String = when (lens) {
        "back" -> "Cam: Rear"
        "off" -> "Cam: Off"
        else -> "Cam: Front"
    }

    private fun cycleCameraLens() {
        val hasPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            // F12: remember the tap so the grant callback performs the pending cycle in the
            // same interaction instead of leaving the user to tap the camera button twice.
            pendingCameraCycleAfterGrant = true
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 9104)
            return
        }
        applyCameraLensCycle()
    }

    private fun applyCameraLensCycle() {
        val nextLens = when (interaction.cameraLens) {
            "front" -> "back"
            "back" -> "off"
            else -> "front"
        }
        updateInteraction(interaction.copy(cameraLens = nextLens))
        applyCameraLens(nextLens)
    }

    private fun applyCameraLens(lens: String) {
        EntropicContracts.writeTextAtomic(File(EntropicContracts.nodeRuntimeDir(this, distroId), "cam.cfg"), "$lens\n")
        EntropicContracts.writeTextAtomic(File(EntropicContracts.entropicRuntimeDir(this), "cam.cfg"), "$lens\n")
        btnHudCam?.text = formatCamLabel(lens)
        ContextCompat.startForegroundService(this, Intent(this, EntropicSessionService::class.java).apply {
            action = EntropicContracts.ACTION_UPDATE_CAMERA
            putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
            putExtra(EntropicContracts.EXTRA_CAMERA_LENS, lens)
        })
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 9104 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            // F12: finish the camera cycle the tap was asking for instead of re-applying the
            // current lens (which forced a second tap after every fresh grant).
            if (pendingCameraCycleAfterGrant) applyCameraLensCycle() else applyCameraLens(interaction.cameraLens)
        }
        pendingCameraCycleAfterGrant = false
    }
}
