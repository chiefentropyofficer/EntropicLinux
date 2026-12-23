package com.entropic.linux.runtime

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.system.Os
import android.system.OsConstants
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.entropic.linux.EntropicContracts
import com.entropic.linux.R
import com.entropic.linux.data.DesktopFlavor
import com.entropic.linux.data.DistroCatalog
import com.entropic.linux.data.GpuPipe
import com.entropic.linux.data.LaunchMode
import com.entropic.linux.data.PrefsStore
import com.entropic.linux.data.RuntimeEngine
import com.entropic.linux.deploy.AliasManager
import com.entropic.linux.ui.desktop.DesktopActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.PrintWriter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class EntropicSessionService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var prefs: PrefsStore
    private lateinit var catalog: DistroCatalog
    private lateinit var synthGenerator: SynthProcGenerator
    private lateinit var supervisor: ContainerSupervisor
    private lateinit var audioBridge: AudioBridgeServer
    private lateinit var vaServer: MediaCodecVaServer
    private lateinit var cameraBridge: CameraBridgeServer
    private lateinit var radioBridge: HostRadioBridge
    private lateinit var xlorieBridge: XlorieBridge

    private var wakeLock: PowerManager.WakeLock? = null
    private var sessionJob: Job? = null
    private var shutdownJob: Job? = null
    @Volatile private var activeProcess: Process? = null
    @Volatile private var activeDistroId: String? = null
    @Volatile private var activeDistroLabel: String = "Linux"
    @Volatile private var activeRendererSummary: String = "Adreno GPU"
    @Volatile private var activePipeInFlight: GpuPipe = GpuPipe.SOFTWARE
    @Volatile private var activeModeInFlight: LaunchMode? = null
    @Volatile private var activeEngineInFlight: RuntimeEngine = RuntimeEngine.PROOT
    @Volatile private var activeVaapiOn: Boolean = false
    @Volatile private var activeLowSpec720p: Boolean = false
    @Volatile private var sessionPhase: String = PHASE_STOPPED
    @Volatile private var pausedPids: Set<Int> = emptySet()
    private val shutdownRequested = AtomicBoolean(false)
    private val sessionToken = AtomicLong(0L)
    private var logWriter: PrintWriter? = null

    override fun onCreate() {
        super.onCreate()
        prefs = PrefsStore(this)
        catalog = DistroCatalog(this)
        synthGenerator = SynthProcGenerator(this)
        supervisor = ContainerSupervisor(this)
        audioBridge = AudioBridgeServer(this, supervisor)
        vaServer = MediaCodecVaServer(this)
        cameraBridge = CameraBridgeServer(this)
        radioBridge = HostRadioBridge(this)
        xlorieBridge = XlorieBridge(this)
    }

    override fun onBind(intent: Intent?): IBinder = xlorieBridge.binder

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Intentionally keep :session running in Notification Shade when a task card is swiped.
        super.onTaskRemoved(rootIntent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            EntropicContracts.ACTION_STOP_SESSION,
            EntropicContracts.ACTION_GRACEFUL_SHUTDOWN -> {
                initiateGracefulShutdown()
                return START_NOT_STICKY
            }
            EntropicContracts.ACTION_PAUSE_SESSION -> {
                pauseActiveSession()
                return START_STICKY
            }
            EntropicContracts.ACTION_RESUME_SESSION -> {
                resumeActiveSession()
                return START_STICKY
            }
            EntropicContracts.ACTION_UPDATE_CAMERA -> {
                val lens = intent.getStringExtra(EntropicContracts.EXTRA_CAMERA_LENS).orEmpty().ifBlank { "front" }
                if (activeDistroId != null) {
                    bootForeground(activeDistroId!!, buildCurrentNotifText())
                }
                cameraBridge.setPreferredLens(lens, ::logLine)
                return START_STICKY
            }
            EntropicContracts.ACTION_UPDATE_DISPLAY -> {
                val id = activeDistroId ?: intent.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID)
                if (!id.isNullOrBlank()) {
                    val def = catalog.findById(id)
                    val cfg = prefs.getDistroConfig(id, def?.defaultDe ?: DesktopFlavor.XFCE)
                    val caps = supervisor.hardwareProbe.probe()
                    synthGenerator.writeDisplayEnvOnly(
                        config = cfg,
                        safeGraphicsOverride = (activePipeInFlight == GpuPipe.SOFTWARE),
                        activePipe = activePipeInFlight,
                        abiKey = def?.mesaAbiKey.orEmpty(),
                        caps = caps,
                        ladderResolver = supervisor.ladderResolver
                    )
                    logLine("[SESSION] Updated display settings (${cfg.displayWidth}x${cfg.displayHeight} @ ${cfg.displayDpi}dpi)")
                }
                return START_STICKY
            }
            EntropicContracts.ACTION_RESTART_SAFE_MODE -> {
                val distroId = intent.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID)
                    ?: activeDistroId
                    ?: prefs.getGlobalSettings().activeDistroId
                val def = catalog.findById(distroId)
                if (def != null && activePipeInFlight != GpuPipe.SOFTWARE) {
                    prefs.recordPipeDemotion(
                        distroId = distroId,
                        pipe = activePipeInFlight,
                        reason = "Safe 2D Mode requested while running ${activePipeInFlight.displayLabel}",
                        defaultDe = def.defaultDe
                    )
                }
                shutdownRequested.set(false)
                bootForeground(distroId, "Starting Safe 2D Mode...")
                launchDistroSession(distroId, safeGraphics = true, forceProot = true, modeOverride = LaunchMode.DESKTOP)
                return START_STICKY
            }
            EntropicContracts.ACTION_START_SESSION, null -> {
                val distroId = intent?.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID)
                    ?: prefs.getGlobalSettings().activeDistroId
                val safeGraphics = intent?.getBooleanExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, false) ?: false
                val forceProot = intent?.getBooleanExtra(EntropicContracts.EXTRA_FORCE_PROOT, false) ?: false
                val modeOverride = intent?.getStringExtra(EXTRA_LAUNCH_MODE)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { LaunchMode.fromWire(it) }
                val requestedMode = modeOverride ?: LaunchMode.DESKTOP
                val procAlive = (activeProcess?.isAlive == true)
                val displayHealthy = (requestedMode != LaunchMode.DESKTOP) ||
                    (sessionPhase == PHASE_BOOTING) ||
                    xlorieBridge.socketFile.exists()
                val reusingLiveSession = activeDistroId == distroId &&
                    procAlive &&
                    displayHealthy &&
                    !shutdownRequested.get() &&
                    (sessionPhase == PHASE_BOOTING || sessionPhase == PHASE_RUNNING || sessionPhase == PHASE_PAUSED) &&
                    (activeModeInFlight == requestedMode || sessionPhase == PHASE_PAUSED) &&
                    !safeGraphics &&
                    !forceProot
                if (reusingLiveSession) {
                    // Mandatory on Android 14-17: startForegroundService() MUST always call startForeground()
                    // so a user-dismissed notification is immediately restored without FGS crash.
                    bootForeground(distroId, buildCurrentNotifText())
                    if (sessionPhase == PHASE_PAUSED) {
                        resumeActiveSession()
                    } else {
                        writeCurrentSessionJson()
                        broadcastState()
                    }
                    logLine("[SESSION] Reusing active $distroId session (phase=$sessionPhase, notification restored).")
                    return START_STICKY
                }
                shutdownJob?.cancel()
                shutdownJob = null
                shutdownRequested.set(false)
                activeDistroId = distroId
                activeModeInFlight = requestedMode
                activeDistroLabel = resolveDisplayLabel(distroId)
                setSessionPhase(PHASE_BOOTING)
                bootForeground(distroId, "Starting Linux desktop...")
                launchDistroSession(distroId, safeGraphics, forceProot, modeOverride)
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun resolveDisplayLabel(distroId: String): String {
        val def = catalog.findById(distroId) ?: return distroId
        val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
        return cfg.customLabel.ifBlank { def.displayName }
    }

    private fun pauseActiveSession() {
        if (sessionPhase != PHASE_RUNNING && sessionPhase != PHASE_BOOTING) return
        val proc = activeProcess
        if (proc == null || !proc.isAlive) {
            logLine("[SESSION:WARN] Pause skipped — no live container process.")
            return
        }
        setSessionPhase(PHASE_PAUSED)
        cameraBridge.releaseForPause()

        val prootPid = extractProcessPid(proc)
        val children = collectDescendantPids(prootPid)
        val guestFilePids = readGuestPidFile()
        val allTargets = LinkedHashSet<Int>()
        allTargets.addAll(children)
        allTargets.addAll(guestFilePids)
        val myPid = android.os.Process.myPid()
        allTargets.remove(myPid)
        if (prootPid != null) allTargets.remove(prootPid)

        // Freeze guest leaf processes first, then PRoot tracer last
        val frozen = LinkedHashSet<Int>()
        for (pid in allTargets) {
            if (sendPosixSignal(pid, OsConstants.SIGSTOP)) frozen += pid
        }
        if (prootPid != null && prootPid > 1 && prootPid != myPid) {
            if (sendPosixSignal(prootPid, OsConstants.SIGSTOP)) frozen += prootPid
        }
        pausedPids = frozen
        releaseWakeLock()
        writeCurrentSessionJson()
        activeDistroId?.let { updateNotification(it, buildCurrentNotifText()) }
        logLine("[SESSION] Paused ${activeDistroLabel} (${frozen.size} process(es) frozen with SIGSTOP).")
    }

    private fun resumeActiveSession() {
        if (sessionPhase != PHASE_PAUSED) return
        val proc = activeProcess
        val prootPid = proc?.let { extractProcessPid(it) }
        val myPid = android.os.Process.myPid()
        val saved = LinkedHashSet<Int>(pausedPids)
        saved.addAll(readGuestPidFile())
        saved.remove(myPid)

        acquireWakeLock()
        // Wake PRoot tracer first, then guest processes
        if (prootPid != null && prootPid > 1 && prootPid != myPid) {
            sendPosixSignal(prootPid, OsConstants.SIGCONT)
            saved.remove(prootPid)
        }
        for (pid in saved) {
            sendPosixSignal(pid, OsConstants.SIGCONT)
        }
        pausedPids = emptySet()
        cameraBridge.resumeFromPause()
        setSessionPhase(PHASE_RUNNING)
        writeCurrentSessionJson()
        activeDistroId?.let { updateNotification(it, buildCurrentNotifText()) }
        logLine("[SESSION] Resumed ${activeDistroLabel} (SIGCONT delivered).")
    }

    private fun initiateGracefulShutdown() {
        if (!shutdownRequested.compareAndSet(false, true)) return
        val myToken = sessionToken.incrementAndGet()
        setSessionPhase(PHASE_STOPPING)
        writeCurrentSessionJson()
        activeDistroId?.let { updateNotification(it, "Shutting down safely...") }
        logLine("[SESSION] Graceful shutdown requested — flushing guest filesystem...")

        val procToStop = activeProcess
        val previouslyPaused = pausedPids
        shutdownJob?.cancel()
        shutdownJob = serviceScope.launch {
            // Wake paused processes first so SIGTERM + sync can execute
            val prootPid = procToStop?.let { extractProcessPid(it) }
            val myPid = android.os.Process.myPid()
            if (previouslyPaused.isNotEmpty() || sessionPhase == PHASE_PAUSED) {
                if (prootPid != null && prootPid > 1 && prootPid != myPid) {
                    sendPosixSignal(prootPid, OsConstants.SIGCONT)
                }
                previouslyPaused.forEach { pid -> sendPosixSignal(pid, OsConstants.SIGCONT) }
                pausedPids = emptySet()
            }

            // Signal entropic-session-entry.sh trap to exit 0 cleanly after sync
            val runtimeDir = EntropicContracts.entropicRuntimeDir(this@EntropicSessionService)
            runCatching { File(runtimeDir, EntropicContracts.FILE_SHUTDOWN_FLAG).writeText("1\n") }

            val guestPids = LinkedHashSet<Int>()
            guestPids.addAll(readGuestPidFile())
            guestPids.addAll(collectDescendantPids(prootPid))
            guestPids.remove(myPid)

            for (pid in guestPids) {
                sendPosixSignal(pid, OsConstants.SIGTERM)
            }
            if (prootPid != null && prootPid > 1 && prootPid != myPid) {
                sendPosixSignal(prootPid, OsConstants.SIGTERM)
            } else {
                runCatching { procToStop?.destroy() }
            }

            // 4.5s cooperative drain watchdog before escalating to SIGKILL
            val deadline = System.currentTimeMillis() + GRACEFUL_WAIT_MS
            while (procToStop != null && procToStop.isAlive && System.currentTimeMillis() < deadline) {
                runCatching { Thread.sleep(100L) }
            }
            if (procToStop != null && procToStop.isAlive) {
                logLine("[SESSION:WARN] Guest did not exit within 4.5s; escalating to SIGKILL.")
                val remaining = LinkedHashSet<Int>()
                remaining.addAll(readGuestPidFile())
                remaining.addAll(collectDescendantPids(prootPid))
                remaining.remove(myPid)
                remaining.forEach { pid -> sendPosixSignal(pid, OsConstants.SIGKILL) }
                runCatching { procToStop.destroyForcibly() }
            } else {
                logLine("[SESSION] Guest exited cleanly after filesystem sync.")
            }

            sessionJob?.cancel()
            sessionJob = null
            activeProcess = null
            activeModeInFlight = null
            pausedPids = emptySet()
            scrubTransientLocks()
            teardownBridgesOnly()
            setSessionPhase(PHASE_STOPPED)
            if (sessionToken.get() == myToken) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun bootForeground(distroId: String, statusText: String) {
        val notification = buildNotification(distroId, statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val hasCamPerm = ContextCompat.checkSelfPermission(
                this, Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
            val fgsType = if (hasCamPerm) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            runCatching {
                startForeground(EntropicContracts.NOTIF_ID_SESSION, notification, fgsType)
            }.onFailure {
                startForeground(EntropicContracts.NOTIF_ID_SESSION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            }
        } else {
            startForeground(EntropicContracts.NOTIF_ID_SESSION, notification)
        }
        acquireWakeLock()
    }

    private fun launchDistroSession(
        distroId: String,
        safeGraphics: Boolean,
        forceProot: Boolean,
        modeOverride: LaunchMode?
    ) {
        teardownContainerOnly()
        scrubTransientLocks()
        val myToken = sessionToken.incrementAndGet()
        openSessionLog()
        activeDistroId = distroId
        activeDistroLabel = resolveDisplayLabel(distroId)

        sessionJob = serviceScope.launch {
            val def = catalog.findById(distroId)
            if (def == null) {
                logLine("[SESSION:ERR] Unknown distro ID: $distroId")
                if (sessionToken.get() == myToken) { setSessionPhase(PHASE_STOPPED); stopSelf() }
                return@launch
            }
            val caps = supervisor.hardwareProbe.probe()
            if (!caps.canDeploy) {
                logLine("[SESSION:ERR] Hardware requirement not met: ${caps.hardBlockReason}")
                if (sessionToken.get() == myToken) { setSessionPhase(PHASE_STOPPED); stopSelf() }
                return@launch
            }
            if (!EntropicContracts.isDistroFilesystemReady(this@EntropicSessionService, def.id)) {
                logLine("[SESSION:ERR] System files for ${def.displayName} are missing.")
                if (sessionToken.get() == myToken) { setSessionPhase(PHASE_STOPPED); stopSelf() }
                return@launch
            }

            var cfg = prefs.getDistroConfig(def.id, def.defaultDe)
            activeDistroLabel = cfg.customLabel.ifBlank { def.displayName }
            val fingerprint = supervisor.hardwareProbe.computeFingerprint(def.mesaAbiKey, supervisor.vaultManager)
            if (cfg.probeFingerprint != fingerprint) {
                cfg = prefs.clearPipeDemotions(def.id, fingerprint, def.defaultDe)
            }

            val requestedMode = modeOverride ?: cfg.launchMode
            val effectiveMode = if (requestedMode == LaunchMode.DESKTOP && !caps.canRunGui) {
                logLine("[SESSION:WARN] Routing to Browser Mode (${caps.guiBlockReason})")
                LaunchMode.HEADLESS_WEB
            } else {
                requestedMode
            }
            activeModeInFlight = effectiveMode
            val rootfsBase = EntropicContracts.distroBaseDir(this@EntropicSessionService, def.id)

            var effectivePipe = GpuPipe.SOFTWARE
            var rendererSummary = "Compatibility 2D"

            if (effectiveMode == LaunchMode.DESKTOP && !safeGraphics) {
                val gates = supervisor.hardwareProbe.evaluateGpuGates(caps, def.mesaAbiKey, supervisor.vaultManager)
                    .associateBy { it.pipe }
                val latchedPipe = cfg.latchedPipe
                if (latchedPipe != null &&
                    latchedPipe !in cfg.demotedPipes &&
                    gates[latchedPipe]?.unlocked == true &&
                    (cfg.gpuAutoSelect || latchedPipe == cfg.gpuPipe)
                ) {
                    effectivePipe = latchedPipe
                    rendererSummary = cfg.lastProbeRenderer.ifBlank { effectivePipe.displayLabel }
                    logLine("[LADDER] Using verified ${effectivePipe.displayLabel} ($rendererSummary)")
                } else {
                    val preferred = if (!cfg.gpuAutoSelect) cfg.gpuPipe else null
                    val res = supervisor.ladderResolver.resolveAndLatch(
                        distroId = def.id,
                        abiKey = def.mesaAbiKey,
                        rootfsDir = rootfsBase,
                        cfg = cfg,
                        caps = caps,
                        blacklist = cfg.demotedPipes,
                        preferredPipe = preferred,
                        onLog = ::logLine
                    )
                    effectivePipe = res.held.pipe
                    rendererSummary = res.held.renderer
                    cfg = prefs.latchResolvedPipe(def.id, effectivePipe, rendererSummary, fingerprint, def.defaultDe)
                }

                if (effectivePipe.requiresVirglDaemon) {
                    val daemonOk = supervisor.ladderResolver.ensureVirglDaemonReady(
                        venusMode = (effectivePipe == GpuPipe.VENUS_ZINK),
                        timeoutMs = 1500L,
                        onLog = ::logLine
                    )
                    if (!daemonOk) {
                        effectivePipe = GpuPipe.SOFTWARE
                        rendererSummary = "Compatibility 2D"
                    }
                } else {
                    supervisor.ladderResolver.stopVirglDaemon()
                }
            } else {
                supervisor.ladderResolver.stopVirglDaemon()
                rendererSummary = if (effectiveMode == LaunchMode.DESKTOP) "Compatibility 2D" else effectiveMode.displayLabel
            }

            if (effectiveMode == LaunchMode.DESKTOP) {
                xlorieBridge.startXServerIfAvailable(::logLine, rootfsBase)
            }
            audioBridge.start(serviceScope, cfg.audioBufferMs, ::logLine)
            if (cfg.vaapiEnabled) {
                vaServer.start(serviceScope, ::logLine)
            } else {
                vaServer.stop()
            }
            cameraBridge.start(::logLine)
            radioBridge.start(::logLine)

            val effectiveEngine = supervisor.resolveEffectiveEngine(
                requested = cfg.runtimeEngine,
                uprootVerified = cfg.uprootVerified,
                forceProot = forceProot
            )
            activeEngineInFlight = effectiveEngine
            activeRendererSummary = rendererSummary

            var attempt = 0
            while (attempt < 2) {
                attempt++
                if (sessionToken.get() != myToken || shutdownRequested.get()) break
                activePipeInFlight = effectivePipe
                val isLowSpec2D = effectivePipe == GpuPipe.SOFTWARE && !cfg.forceNativeResOnSoftware && effectiveMode == LaunchMode.DESKTOP
                activeVaapiOn = vaServer.isRunning()
                activeLowSpec720p = isLowSpec2D
                val synth = synthGenerator.generateAll(
                    config = cfg,
                    safeGraphicsOverride = (effectivePipe == GpuPipe.SOFTWARE),
                    activePipe = effectivePipe,
                    abiKey = def.mesaAbiKey,
                    caps = caps,
                    ladderResolver = supervisor.ladderResolver,
                    launchModeOverride = effectiveMode
                )

                setSessionPhase(PHASE_RUNNING)
                writeCurrentSessionJson()
                updateNotification(def.id, buildCurrentNotifText())
                logLine("[SESSION] Starting $activeDistroLabel (${buildCurrentNotifText()})")

                val bootMs = System.currentTimeMillis()
                val tail = ArrayDeque<String>(60)
                var exitCode = -1
                try {
                    val proc = supervisor.startDesktopSession(
                        distroId = def.id,
                        abiKey = def.mesaAbiKey,
                        config = cfg,
                        engine = effectiveEngine,
                        synth = synth,
                        activePipe = effectivePipe,
                        launchMode = effectiveMode,
                        safeGraphics = (effectivePipe == GpuPipe.SOFTWARE)
                    )
                    activeProcess = proc

                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            val text = line ?: continue
                            if (tail.size >= 60) tail.removeFirst()
                            tail.addLast(text)
                            logLine(text)
                        }
                    }
                    exitCode = proc.waitFor()
                } catch (err: Throwable) {
                    if (sessionToken.get() == myToken && !shutdownRequested.get()) {
                        logLine("[SESSION:ERR] Container process exception: ${err.message}")
                        tail.addLast(err.stackTraceToString())
                    }
                } finally {
                    activeProcess = null
                }

                val survivedMs = System.currentTimeMillis() - bootMs
                logLine("[SESSION] Exited code=$exitCode after ${survivedMs}ms (phase=$sessionPhase)")

                if (sessionToken.get() != myToken || shutdownRequested.get() || sessionPhase == PHASE_STOPPING || sessionPhase == PHASE_STOPPED) {
                    logLine("[SESSION] Ignoring intentional/superseded session exit (code=$exitCode).")
                    break
                }

                if (exitCode == 0) {
                    prefs.clearRecentSigkills(def.id)
                    break
                }

                if (exitCode == 137) {
                    val kills = prefs.recordRecentSigkill(def.id, 60_000L)
                    val msg = if (kills >= 2) {
                        "Android stopped the desktop $kills times. Open Setup and disable child process restrictions."
                    } else {
                        "Desktop was closed by Android (code 137). Check battery and process settings."
                    }
                    prefs.updateDistroConfig(def.id, def.defaultDe) { it.copy(lastError = msg) }
                    prefs.recordCrashTombstone(def.id, effectiveEngine, exitCode, tail.joinToString("\n"))
                    break
                }

                val isGpuFaultExit = exitCode == 134 || exitCode == 139 || exitCode == 159
                if (isGpuFaultExit && survivedMs <= SURVIVAL_WINDOW_MS && effectivePipe != GpuPipe.SOFTWARE) {
                    val canFenceRetry = attempt == 1 &&
                        !cfg.dri3DisablePresentWaitFence &&
                        (effectivePipe == GpuPipe.FREEDRENO || effectivePipe == GpuPipe.TURNIP_ZINK || effectivePipe == GpuPipe.PANVK_ZINK)
                    if (canFenceRetry) {
                        logLine("[LATCH] Retrying ${effectivePipe.displayLabel} with present fence disabled...")
                        cfg = prefs.updateDistroConfig(def.id, def.defaultDe) {
                            it.copy(dri3DisablePresentWaitFence = true)
                        }
                        continue
                    } else {
                        val reason = "${effectivePipe.displayLabel} stopped quickly (code $exitCode); stepping to next graphics mode."
                        prefs.recordPipeDemotion(def.id, effectivePipe, reason, def.defaultDe)
                        prefs.recordCrashTombstone(def.id, effectiveEngine, exitCode, tail.joinToString("\n"))
                        break
                    }
                }

                prefs.recordCrashTombstone(def.id, effectiveEngine, exitCode, tail.joinToString("\n"))
                break
            }

            if (sessionToken.get() == myToken && !shutdownRequested.get()) {
                scrubTransientLocks()
                teardownBridgesOnly()
                setSessionPhase(PHASE_STOPPED)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun setSessionPhase(phase: String) {
        sessionPhase = phase
        val f = File(EntropicContracts.entropicRuntimeDir(this), EntropicContracts.FILE_SESSION_PHASE)
        runCatching { f.writeText("$phase\n") }
        broadcastState()
    }

    private fun broadcastState() {
        val id = activeDistroId.orEmpty()
        sendBroadcast(
            Intent(EntropicContracts.ACTION_SESSION_STATE_CHANGED)
                .setPackage(packageName)
                .putExtra(EntropicContracts.EXTRA_SESSION_PHASE, sessionPhase)
                .putExtra(EntropicContracts.EXTRA_DISTRO_ID, id)
        )
    }

    private fun buildCurrentNotifText(): String {
        if (sessionPhase == PHASE_PAUSED) return "Paused • Memory preserved • 0% CPU"
        if (sessionPhase == PHASE_STOPPING) return "Shutting down safely..."
        val mode = activeModeInFlight ?: LaunchMode.DESKTOP
        val modeLabel = when {
            mode == LaunchMode.HEADLESS_WEB -> "Browser Mode"
            mode == LaunchMode.OFFLOAD -> "Remote Link"
            activeLowSpec720p -> "2D 720p"
            else -> activePipeInFlight.displayLabel
        }
        return "$modeLabel • Video HW: ${if (activeVaapiOn) "On" else "Off"}"
    }

    private fun writeCurrentSessionJson() {
        val id = activeDistroId ?: return
        val file = File(EntropicContracts.entropicRuntimeDir(this), ACTIVE_STATE_FILE)
        val json = JSONObject().apply {
            put("distro_id", id)
            put("distro_name", activeDistroLabel)
            put("pipe", activePipeInFlight.wireValue)
            put("renderer", activeRendererSummary)
            put("launch_mode", (activeModeInFlight ?: LaunchMode.DESKTOP).wireValue)
            put("engine", activeEngineInFlight.wireValue)
            put("vaapi_on", activeVaapiOn)
            put("low_spec_720p", activeLowSpec720p)
            put("session_phase", sessionPhase)
            put("updated_ms", System.currentTimeMillis())
        }
        runCatching { file.writeText(json.toString(2)) }
    }

    private fun clearActiveSessionState() {
        runCatching { File(EntropicContracts.entropicRuntimeDir(this), ACTIVE_STATE_FILE).delete() }
    }

    private fun scrubTransientLocks() {
        val rt = EntropicContracts.entropicRuntimeDir(this)
        val tmp = EntropicContracts.sharedTmpDir(this)
        val shm = File(filesDir, "runtime_shm")
        runCatching { File(tmp, ".X0-lock").delete() }
        runCatching { File(File(tmp, ".X11-unix"), "X0").delete() }
        runCatching { File(rt, EntropicContracts.FILE_SESSION_PIDS).delete() }
        runCatching { File(rt, EntropicContracts.FILE_SHUTDOWN_FLAG).delete() }
        runCatching { File(rt, XlorieBridge.STATE_HDR_FILE_NAME).delete() }
        runCatching { File(rt, XlorieBridge.DMABUF_SOCKET_FILE_NAME).delete() }
        runCatching { File(rt, ".presentd-build.lock").deleteRecursively() }
        runCatching { File(rt, ".shm-build.lock").deleteRecursively() }
        runCatching { File(rt, ".v4l2-build.lock").deleteRecursively() }
        runCatching { File(shm, ".entropic_sysv_v2").delete() }
        runCatching { shm.listFiles()?.forEach { if (it.name.startsWith("entropic_seg_")) it.delete() } }
    }

    private fun buildNotification(distroId: String, detail: String): Notification {
        val label = resolveDisplayLabel(distroId)
        val openDesktopIntent = Intent(this, DesktopActivity::class.java).apply {
            putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
            activeModeInFlight?.let { putExtra(EXTRA_LAUNCH_MODE, it.wireValue) }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val contentPending = PendingIntent.getActivity(
            this, 10, openDesktopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isPaused = (sessionPhase == PHASE_PAUSED)
        val toggleIntent = Intent(this, EntropicSessionService::class.java).apply {
            action = if (isPaused) EntropicContracts.ACTION_RESUME_SESSION else EntropicContracts.ACTION_PAUSE_SESSION
        }
        val togglePending = PendingIntent.getService(
            this, if (isPaused) 13 else 12, toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val shutdownIntent = Intent(this, EntropicSessionService::class.java).apply {
            action = EntropicContracts.ACTION_GRACEFUL_SHUTDOWN
        }
        val shutdownPending = PendingIntent.getService(
            this, 11, shutdownIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, EntropicContracts.CHANNEL_SESSION)
            .setSmallIcon(R.drawable.ic_distro_devuan)
            .setContentTitle("Entropic Linux • $label")
            .setContentText(detail)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(contentPending)
            .addAction(0, if (isPaused) "Resume" else "Pause", togglePending)
            .addAction(0, "Shutdown", shutdownPending)

        val customIcon = AliasManager.customIconFile(this, distroId)
        if (customIcon.isFile) {
            runCatching { BitmapFactory.decodeFile(customIcon.absolutePath) }.getOrNull()?.let {
                builder.setLargeIcon(it)
            }
        }
        return builder.build()
    }

    private fun updateNotification(distroId: String, detail: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(EntropicContracts.NOTIF_ID_SESSION, buildNotification(distroId, detail))
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EntropicLinux:SessionLock").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun extractProcessPid(proc: Process): Int? = runCatching {
        val f = proc.javaClass.getDeclaredField("pid")
        f.isAccessible = true
        val p = f.getInt(proc)
        if (p > 1) p else null
    }.getOrNull()

    private fun readGuestPidFile(): Set<Int> {
        val f = File(EntropicContracts.entropicRuntimeDir(this), EntropicContracts.FILE_SESSION_PIDS)
        if (!f.isFile) return emptySet()
        val out = LinkedHashSet<Int>()
        runCatching {
            f.readLines().forEach { line ->
                val pid = line.trim().toIntOrNull()
                if (pid != null && pid > 1) out += pid
            }
        }
        return out
    }

    private fun collectDescendantPids(rootPid: Int?): Set<Int> {
        if (rootPid == null || rootPid <= 1) return emptySet()
        val childrenMap = HashMap<Int, MutableList<Int>>()
        runCatching {
            val procDir = File("/proc")
            procDir.listFiles()?.forEach { entry ->
                val name = entry.name
                if (name.isEmpty() || !name.all { it.isDigit() }) return@forEach
                val pid = name.toIntOrNull() ?: return@forEach
                val stat = runCatching { File(entry, "stat").readText() }.getOrNull() ?: return@forEach
                val rp = stat.lastIndexOf(')')
                if (rp <= 0 || rp + 2 >= stat.length) return@forEach
                val tailParts = stat.substring(rp + 2).trim().split(Regex("\\s+"))
                val ppid = tailParts.getOrNull(1)?.toIntOrNull() ?: return@forEach
                childrenMap.getOrPut(ppid) { mutableListOf() }.add(pid)
            }
        }
        val result = LinkedHashSet<Int>()
        val queue = ArrayDeque<Int>()
        queue.addLast(rootPid)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            val kids = childrenMap[cur] ?: continue
            for (k in kids) {
                if (result.add(k)) queue.addLast(k)
            }
        }
        return result
    }

    private fun sendPosixSignal(pid: Int, sig: Int): Boolean {
        if (pid <= 1 || pid == android.os.Process.myPid()) return false
        return runCatching { Os.kill(pid, sig); true }.getOrDefault(false)
    }

    private fun openSessionLog() {
        closeSessionLog()
        val logFile = File(EntropicContracts.logsDir(this), EntropicContracts.FILE_SESSION_LOG)
        runCatching { logWriter = PrintWriter(FileOutputStream(logFile, false), true) }
    }

    private fun closeSessionLog() {
        runCatching { logWriter?.close() }
        logWriter = null
    }

    private fun logLine(line: String) {
        logWriter?.println(line)
    }

    private fun teardownContainerOnly() {
        sessionToken.incrementAndGet()
        sessionJob?.cancel()
        sessionJob = null
        val p = activeProcess
        activeProcess = null
        activeModeInFlight = null
        pausedPids = emptySet()
        if (p != null && p.isAlive) {
            runCatching { p.destroy() }
            val deadline = System.currentTimeMillis() + 800L
            while (p.isAlive && System.currentTimeMillis() < deadline) {
                runCatching { Thread.sleep(50L) }
            }
            if (p.isAlive) runCatching { p.destroyForcibly() }
        }
    }

    private fun teardownBridgesOnly() {
        xlorieBridge.stopServer(::logLine)
        audioBridge.stop()
        vaServer.stop()
        cameraBridge.stop()
        radioBridge.stop()
        supervisor.ladderResolver.stopVirglDaemon()
        clearActiveSessionState()
        releaseWakeLock()
        closeSessionLog()
    }

    override fun onDestroy() {
        shutdownJob?.cancel()
        teardownContainerOnly()
        teardownBridgesOnly()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_LAUNCH_MODE = "com.entropic.linux.LAUNCH_MODE"
        const val ACTIVE_STATE_FILE = "active_session.json"
        const val PHASE_STOPPED = "STOPPED"
        const val PHASE_BOOTING = "BOOTING"
        const val PHASE_RUNNING = "RUNNING"
        const val PHASE_PAUSED = "PAUSED"
        const val PHASE_STOPPING = "STOPPING"
        private const val SURVIVAL_WINDOW_MS = 15_000L
        private const val GRACEFUL_WAIT_MS = 4_500L
    }
}
