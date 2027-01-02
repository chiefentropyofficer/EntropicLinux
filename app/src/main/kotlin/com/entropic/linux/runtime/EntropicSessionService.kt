package com.entropic.linux.runtime

import android.Manifest
import android.app.ActivityManager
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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import android.widget.Toast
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.PrintWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Multi-Node Stop Valve Session Supervisor (:session process).
 *
 * Each deployed Linux distro runs as an isolated Hydrant (dedicated /tmp, /dev/shm, and X11
 * display slot :10..:31, one unique slot per catalog distro). Exactly ONE hydrant holds the active Android hardware hose at a time
 * (ASurfaceControl display, AAudio, Camera2, MediaCodec VA-API, Wi-Fi/BT radio). Switching
 * distros closes the Stop Valve on the outgoing hydrant (SIGSTOP freeze + unplug hardware hoses)
 * and opens it onto the target hydrant (hot SIGCONT resume in <150ms or cold boot).
 */
class EntropicSessionService : Service() {

    private data class DistroNode(
        val distroId: String,
        @Volatile var displayLabel: String,
        val runtimeDir: File,
        val shmDir: File,
        val displayNum: Int,
        @Volatile var phase: String = PHASE_BOOTING,
        @Volatile var process: Process? = null,
        @Volatile var sessionJob: Job? = null,
        @Volatile var shutdownJob: Job? = null,
        @Volatile var pausedPids: Set<Int> = emptySet(),
        @Volatile var pipe: GpuPipe = GpuPipe.SOFTWARE,
        @Volatile var rendererSummary: String = "Adreno GPU",
        @Volatile var launchMode: LaunchMode = LaunchMode.DESKTOP,
        @Volatile var engine: RuntimeEngine = RuntimeEngine.PROOT,
        @Volatile var vaapiOn: Boolean = false,
        @Volatile var lowSpec720p: Boolean = false,
        @Volatile var audioBufferMs: Int = 50,
        @Volatile var vaapiEnabled: Boolean = true,
        @Volatile var lastActiveMs: Long = System.currentTimeMillis(),
        @Volatile var lastAttachReqMs: Long = System.currentTimeMillis(),
        @Volatile var lastSuspendMs: Long = 0L, /* R14 (audit M-44/UI-5): id-less Continue resumes the most-recently-suspended node */
        @Volatile var suspendPending: Boolean = false,
        /* R15 (audit F-3): the M-1 attach-grace deferral re-dispatches the auto-suspend
         * after the window remainder; a NEW attach inside that window must cancel it or
         * the stale job re-freezes the freshly re-attached RUNNING node. */
        @Volatile var deferredSuspendJob: Job? = null,
        @Volatile var cachedPidCount: Int = 0,
        @Volatile var cachedRssMb: Long = 0L,
        val token: AtomicLong = AtomicLong(0L),
        val shutdownRequested: AtomicBoolean = AtomicBoolean(false)
    )

    // CoroutineExceptionHandler installed: an uncaught throw inside any sessionJob (e.g. a
    // disk-full ENOSPC escaping an atomic runtime-file write during distro B's boot) was
    // delivered to Android's default KillApplicationHandler — FATAL crash of the whole
    // :session process, taking every RUNNING sibling distro, all bridges and the
    // foreground service down with it. Failures now land here: logged, node torn down.
    private val serviceScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
                logLine("[SESSION:ERR] Uncaught coroutine failure: ${t.stackTraceToString().take(400)}")
            }
    )

    /**
     * R9-12: serial valve dispatcher. Every Stop-Valve command (START/RESUME/
     * SUSPEND/PAUSE and the sticky-restart orphan sweep) runs here, in arrival
     * order, OFF the :session main thread. The old synchronous lanes ran /proc
     * walks, SIGSTOP sweeps and bridge joins (up to ~700ms) inside onStartCommand
     * — the D1/R6-8 ANR class the cold-boot lane already escaped in R8-5.
     * limitedParallelism(1) preserves strict FIFO ordering between valve
     * commands, so suspend/resume/start sequences cannot interleave.
     */
    private val valveScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO.limitedParallelism(1) +
            kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
                logLine("[SESSION:ERR] Valve lane failure: ${t.stackTraceToString().take(400)}")
            }
    )

    private lateinit var prefs: PrefsStore
    private lateinit var catalog: DistroCatalog
    private lateinit var synthGenerator: SynthProcGenerator
    private lateinit var supervisor: ContainerSupervisor
    private lateinit var audioBridge: AudioBridgeServer
    private lateinit var vaServer: MediaCodecVaServer
    private lateinit var cameraBridge: CameraBridgeServer
    private lateinit var radioBridge: HostRadioBridge
    private lateinit var xlorieBridge: XlorieBridge

    private val nodes = ConcurrentHashMap<String, DistroNode>()
    @Volatile private var attachedDistroId: String? = null
    /** R9-14: newest startId seen by onStartCommand — stopSelf(lastStartId) only
     * stops when nothing newer arrived, so a launch dispatched while the final
     * teardown block runs is no longer silently discarded by a bare stopSelf(). */
    @Volatile private var lastStartId: Int = 0
    @Volatile private var hosesAttachedDistroId: String? = null
    @Volatile private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var wakeLockAcquiredAtMs: Long = 0L
    private val wakeLockLock = Any()
    @Volatile private var telemetryJob: Job? = null
    private var logWriter: PrintWriter? = null
    private val valveLock = Any()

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

    // R7-P6a: the old XlorieBridge binder protocol had no transacting client — it was the
    // legacy pre-per-node-host handoff surface. Binding remains supported (clients use the
    // connection for lifecycle visibility only), served by a plain no-protocol Binder.
    private val localBinder = android.os.Binder()

    override fun onBind(intent: Intent?): IBinder = localBinder

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Intentionally keep :session running in Notification Shade when a task card is swiped.
        super.onTaskRemoved(rootIntent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            EntropicContracts.ACTION_SHUTDOWN_ALL -> {
                // R15 (audit F-4): the STOP lanes ran shutdownNode() synchronously on the
                // :session MAIN thread, and shutdownNode held valveLock across an
                // updateNotification() binder call — the exact M-5 ANR class the r14 fix
                // closed on every OTHER lane. Serialize on the FIFO valve dispatcher like
                // START/RESUME/SUSPEND; the sticky decision stays node-population-based
                // (state only reaches empty after the async shutdown completes, and
                // finalizeServiceStopped* then stopSelf(lastStartId) — R9-14 keeps that
                // race-safe).
                valveScope.launch { shutdownAllNodes() }
                // R14 (audit F-7/KR-1): restart-after-kill follows the MOST RECENT
                // onStartCommand return; stay sticky while any node remains.
                return if (nodes.isEmpty()) START_NOT_STICKY else START_STICKY
            }
            EntropicContracts.ACTION_STOP_SESSION,
            EntropicContracts.ACTION_GRACEFUL_SHUTDOWN -> {
                val targetId = intent.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID)
                    ?.takeIf { it.isNotBlank() }
                    ?: attachedDistroId
                // R15 (audit F-4): off MAIN, FIFO with the other valve commands.
                if (!targetId.isNullOrBlank()) {
                    valveScope.launch { shutdownNode(targetId) }
                } else {
                    valveScope.launch { shutdownAllNodes() }
                }
                // R14 (audit F-7/KR-1): returning NOT_STICKY after stopping ONE distro
                // while siblings stayed RUNNING made an LMKD kill permanent: the sticky
                // restart (and with it the null-intent orphan reconciliation sweep —
                // orphan guest trees, lock scrub, state-file truth) never ran, and the
                // next START cold-booted against an orphaned Xvfb still holding the
                // node's abstract display socket (bind failure -> wrongful demotion
                // cascade). Sticky exactly while nodes remain.
                return if (nodes.isEmpty()) START_NOT_STICKY else START_STICKY
            }
            EntropicContracts.ACTION_SUSPEND_NODE,
            EntropicContracts.ACTION_PAUSE_SESSION -> {
                val targetId = intent.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID)
                    ?.takeIf { it.isNotBlank() }
                    ?: attachedDistroId
                val explicit = intent.getBooleanExtra(EXTRA_EXPLICIT_SUSPEND, intent.action == EntropicContracts.ACTION_PAUSE_SESSION)
                if (!targetId.isNullOrBlank()) {
                    // R9-12: the suspend lane's /proc walks, SIGSTOP sweep and bridge
                    // joins no longer block :session's main thread; FIFO on valveScope.
                    valveScope.launch {
                        closeValveAndSuspend(
                            distroId = targetId,
                            keepAttachedSlot = (intent.action == EntropicContracts.ACTION_PAUSE_SESSION),
                            explicit = explicit
                        )
                    }
                } else if (nodes.isEmpty()) {
                    // R14 (audit M-8/KR-8): a no-op SUSPEND with zero live nodes used to
                    // return START_STICKY and idle the :session process in the
                    // background until the system killed it. Nothing to do -> stop.
                    stopSelf(lastStartId)
                    return START_NOT_STICKY
                }
                return START_STICKY
            }
            EntropicContracts.ACTION_RESUME_SESSION -> {
                val targetId = intent.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID)
                    ?.takeIf { it.isNotBlank() }
                    ?: attachedDistroId
                    // R14 (audit M-44/UI-5): id-less Continue used to resume
                    // nodes.keys.firstOrNull() — a ConcurrentHashMap hash-bucket pick.
                    // With several suspended-and-detached hydrants, Pause+Continue could
                    // round-trip to a DIFFERENT distro than was paused. Resume the most
                    // recently suspended node instead.
                    // R15 (audit F-1): maxByOrNull returns a nullable entry — the bare
                    // `.key` was a compile error (the module has not built since a95738b).
                    ?: nodes.maxByOrNull { it.value.lastSuspendMs }?.key
                if (!targetId.isNullOrBlank()) {
                    valveScope.launch { /* R9-12: off MAIN, FIFO with other valve commands */
                        openValveAndAttach(targetId, safeGraphics = false, forceProot = false, modeOverride = null)
                    }
                } else if (nodes.isEmpty()) {
                    stopSelf(lastStartId) /* R14 (audit M-8/KR-8): idle no-op lane */
                    return START_NOT_STICKY
                }
                return START_STICKY
            }
            EntropicContracts.ACTION_UPDATE_CAMERA -> {
                val lens = intent.getStringExtra(EntropicContracts.EXTRA_CAMERA_LENS).orEmpty().ifBlank { "front" }
                val active = attachedDistroId
                if (!active.isNullOrBlank()) {
                    bootForeground(active, buildCurrentNotifText())
                } else {
                    // R9-10: the caller uses startForegroundService(), which obligates a
                    // startForeground() call within the system deadline even when no
                    // session is attached yet (LMKD-killed :session while :display stays
                    // alive and the user toggles the camera lens). Skipping it crashed the
                    // freshly restarted :session with ForegroundServiceDidNotStartInTime —
                    // taking every running distro down with it. Promote to a standby
                    // notification instead; the next real START attaches a session node.
                    val standbyId = intent.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID).orEmpty()
                        .ifBlank { "session" }
                    bootForeground(standbyId, "Session standby — camera lens updated")
                }
                cameraBridge.setPreferredLens(lens, ::logLine)
                return START_STICKY
            }
            EntropicContracts.ACTION_UPDATE_DISPLAY -> {
                val id = intent.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID)
                    ?.takeIf { it.isNotBlank() }
                    ?: attachedDistroId
                val restartNow = intent.getBooleanExtra(EntropicContracts.EXTRA_RESTART_NOW, false)
                if (!id.isNullOrBlank()) {
                    val node = nodes[id]
                    val def = catalog.findById(id)
                    val cfg = prefs.getDistroConfig(id, def?.defaultDe ?: DesktopFlavor.XFCE)
                    val caps = supervisor.hardwareProbe.probe()
                    val pipe = node?.pipe ?: GpuPipe.SOFTWARE
                    // R6-7: writeDisplayEnvOnly throws loudly by contract (ENOSPC/EACCES) —
                    // an uncaught throw here killed the WHOLE :session process and every
                    // running distro with it. Contain it, record the failure, skip restart.
                    val envWrite = runCatching {
                        synthGenerator.writeDisplayEnvOnly(
                            config = cfg,
                            safeGraphicsOverride = (pipe == GpuPipe.SOFTWARE),
                            activePipe = pipe,
                            abiKey = def?.mesaAbiKey.orEmpty(),
                            caps = caps,
                            ladderResolver = supervisor.ladderResolver,
                            distroId = id,
                            // The node is live during an in-place display update — do not
                            // re-zero its VRAM ledger or glovebox fault quarantines.
                            preserveLiveState = (node != null)
                        )
                    }
                    if (envWrite.isFailure) {
                        val err = envWrite.exceptionOrNull()?.message ?: "unknown error"
                        logLine("[SESSION:ERR] Could not apply display settings for $id: $err")
                        prefs.updateDistroConfig(id, def?.defaultDe ?: DesktopFlavor.XFCE) {
                            it.copy(lastError = "Could not apply display settings: $err")
                        }
                        return START_STICKY
                    }
                    logLine("[SESSION] Updated display settings for $id (${cfg.displayWidth}x${cfg.displayHeight} @ ${cfg.displayDpi}dpi, restart=$restartNow)")
                    if (restartNow && node != null) {
                        val mode = node.launchMode
                        val safeGfx = (pipe == GpuPipe.SOFTWARE)
                        // D1: teardownNodeProcessOnly can sleep up to 600ms in its
                        // destroy-wait loop plus /proc walks in scrubHydrantLocks — running
                        // that under onStartCommand blocked the MAIN thread (ANR risk on the
                        // in-place display-restart path). Orchestrate off the main thread.
                        // R14 (audit F-9/KR-3): valveScope, NOT serviceScope — every other
                        // valve command (START/RESUME/SUSPEND/…) is serialized on the FIFO
                        // dispatcher; this lane running on a free scope meant a START
                        // dispatched in the same window interleaved with the restart's
                        // teardown, and the stale teardown's pid-file sweep could SIGKILL
                        // the freshly spawned tree via the shared session.pids.
                        valveScope.launch {
                            synchronized(valveLock) {
                                // R6-8: only act on the SAME node observed at intent time,
                                // and never while a shutdown is in flight — a STOP/START
                                // interleaving in the dispatch window must not let this
                                // block tear down a graceful shutdown mid-flush (editors
                                // lose unsaved data) or resurrect a distro the user just
                                // stopped, nor kill a newer node with the stale mode/safeGfx.
                                val liveNode = nodes[id]
                                if (liveNode !== node || node.shutdownRequested.get()) return@launch
                                teardownNodeProcessOnly(liveNode)
                                nodes.remove(id, liveNode)
                                scrubHydrantLocks(id)
                                if (attachedDistroId == id) {
                                    unplugHosesLocked()
                                    attachedDistroId = null
                                }
                            }
                            openValveAndAttach(id, safeGraphics = safeGfx, forceProot = false, modeOverride = mode)
                        }
                    }
                }
                return START_STICKY
            }
            EntropicContracts.ACTION_RESTART_SAFE_MODE -> {
                val distroId = intent.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID)
                    ?: attachedDistroId
                    ?: prefs.getGlobalSettings().activeDistroId
                val def = catalog.findById(distroId)
                val existingPipe = nodes[distroId]?.pipe
                if (def != null && existingPipe != null && existingPipe != GpuPipe.SOFTWARE) {
                    prefs.recordPipeDemotion(
                        distroId = distroId,
                        pipe = existingPipe,
                        reason = "Safe 2D Mode requested while running ${existingPipe.displayLabel}",
                        defaultDe = def.defaultDe
                    )
                }
                valveScope.launch { /* R9-12: off MAIN, FIFO with other valve commands */
                    openValveAndAttach(distroId, safeGraphics = true, forceProot = true, modeOverride = LaunchMode.DESKTOP)
                }
                return START_STICKY
            }
            EntropicContracts.ACTION_START_SESSION -> {
                val distroId = intent.getStringExtra(EntropicContracts.EXTRA_DISTRO_ID)
                    ?: prefs.getGlobalSettings().activeDistroId
                val safeGraphics = intent.getBooleanExtra(EntropicContracts.EXTRA_SAFE_GRAPHICS, false)
                val forceProot = intent.getBooleanExtra(EntropicContracts.EXTRA_FORCE_PROOT, false)
                val modeOverride = intent.getStringExtra(EXTRA_LAUNCH_MODE)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { LaunchMode.fromWire(it) }
                valveScope.launch { /* R9-12: off MAIN, FIFO with other valve commands */
                    openValveAndAttach(distroId, safeGraphics, forceProot, modeOverride)
                }
                return START_STICKY
            }
            null -> {
                // OS restarted :session via START_STICKY after an OOM kill — never cold-boot a
                // ghost desktop in background. The previous instance's guest process tree
                // SURVIVED its death (children of a killed process are reparented, not killed),
                // so before declaring the world STOPPED, sweep every recorded guest pid and any
                // same-UID non-app orphan, then scrub their hydrant locks.
                // R14 (audit M-7/KR-7): promote to a standby notification FIRST — several
                // Android 12+ OEM builds enforce the FGS promotion deadline even on sticky
                // restarts of services that were foreground before the kill. The sweep's
                // stopSelf below clears the notification when it finds nothing to keep.
                runCatching { bootForeground("session", "Restoring Linux session state…") }
                // R9-12: the OOM-restart reconciliation sweep (thousands of /proc
                // stat + cmdline reads) ran synchronously on MAIN right when the
                // user was reopening the app. Serial on valveScope like the lanes above.
                valveScope.launch {
                    sweepOrphanedGuestTreesOnRestart()
                    if (nodes.isEmpty()) {
                        writeGlobalPhase(PHASE_STOPPED)
                        clearActiveSessionState()
                        stopSelf(lastStartId) /* R9-14 */
                    }
                }
                return if (nodes.isEmpty()) START_NOT_STICKY else START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun resolveDisplayLabel(distroId: String): String {
        val def = catalog.findById(distroId) ?: return distroId
        val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
        return cfg.customLabel.ifBlank { def.displayName }
    }

    /**
     * Opens the Stop Valve onto [distroId]:
     *   1. If another hydrant currently holds the Android hardware hose, freezes it (SIGSTOP)
     *      and unplugs all Android bridges from it without killing its process tree.
     *   2. If [distroId] is already booting, running, or suspended, keeps/resumes it (<150ms hot switch).
     *   3. Otherwise enforces RAM + Android child-process admission guard and cold-boots [distroId].
     */
    private fun openValveAndAttach(
        distroId: String,
        safeGraphics: Boolean,
        forceProot: Boolean,
        modeOverride: LaunchMode?
    ) {
        if (logWriter == null) openSessionLog()
        val requestedMode = modeOverride ?: LaunchMode.DESKTOP
        val nowMs = System.currentTimeMillis()

        // R14 (audit F-10/KB-2): the virgl/vtest daemon is a process-global singleton
        // shared by every hydrant. While THIS node sat suspended, a sibling's ladder
        // could stop it (SOFTWARE latch) or restart it in the other mode (Venus vs
        // classic) — and the hot-attach resume path never re-ensured it, so the
        // resumed hydrant woke with open GL contexts pointed at a dead/wrong-mode
        // unix socket (silent hangs / ECONNRESET with nothing pointing at the daemon).
        // Peek the node (lock-free ConcurrentHashMap read) and re-ensure BEFORE the
        // valve lock — ensureVirglDaemonReady blocks up to ~1.2s on the socket.
        runCatching {
            nodes[distroId]?.let { peek ->
                if (peek.phase == PHASE_PAUSED && peek.pipe.requiresVirglDaemon) {
                    val ok = supervisor.ladderResolver.ensureVirglDaemonReady(
                        venusMode = (peek.pipe == GpuPipe.VENUS_ZINK),
                        timeoutMs = 1200L,
                        onLog = ::logLine
                    )
                    if (!ok) logLine("[VALVE:WARN] virgl daemon unavailable for resume of '$distroId' (${peek.pipe.displayLabel}).")
                }
            }
        }

        // R14 (audit M-5): the hot-attach lane used to call bootForeground() (binder +
        // notification build) and broadcastState() from INSIDE the synchronized block;
        // the state mutations stay under the lock, the binder work moves after it.
        var hotAttachPhase: String? = null
        val staleNode: DistroNode? = synchronized(valveLock) {
            // 1. Suspend outgoing hydrant cleanly so Android hardware hoses are freed
            val outgoingId = attachedDistroId
            if (!outgoingId.isNullOrBlank() && outgoingId != distroId) {
                val outNode = nodes[outgoingId]
                if (outNode != null && !outNode.shutdownRequested.get() &&
                    (outNode.process?.isAlive == true || (outNode.phase == PHASE_BOOTING && outNode.sessionJob?.isActive == true))
                ) {
                    closeValveAndSuspendLocked(outNode, keepAttachedSlot = false)
                } else {
                    unplugHosesLocked()
                    attachedDistroId = null
                }
            }

            // 2. Check if target hydrant is already booting, alive, or suspended -> HOT ATTACH (never kill mid-boot!)
            val existing = nodes[distroId]
            val procAlive = existing?.process?.isAlive == true
            val midBootAlive = existing != null &&
                (existing.phase == PHASE_BOOTING ||
                    existing.phase == PHASE_RUNNING ||
                    (existing.phase == PHASE_PAUSED && existing.suspendPending)) &&
                existing.sessionJob?.isActive == true &&
                !existing.shutdownRequested.get()
            val sockHealthy = existing != null && (
                existing.launchMode != LaunchMode.DESKTOP ||
                    existing.phase == PHASE_BOOTING ||
                    midBootAlive ||
                    File(existing.runtimeDir, XlorieBridge.SOCKET_FILE_NAME).exists()
                )
            val canHotAttach = existing != null &&
                (procAlive || midBootAlive) &&
                sockHealthy &&
                !existing.shutdownRequested.get() &&
                (existing.phase == PHASE_BOOTING || existing.phase == PHASE_RUNNING || existing.phase == PHASE_PAUSED) &&
                (modeOverride == null || existing.launchMode == requestedMode || existing.phase == PHASE_PAUSED) &&
                !safeGraphics &&
                !forceProot

            if (canHotAttach && existing != null) {
                attachedDistroId = distroId
                existing.suspendPending = false
                // R15 (audit F-3): this attach wins the grace race — a deferred
                // auto-suspend still pending from the pre-attach onStop would otherwise
                // fire after the window and re-freeze the node we are resuming here.
                existing.deferredSuspendJob?.cancel()
                existing.deferredSuspendJob = null
                existing.lastActiveMs = nowMs
                existing.lastAttachReqMs = nowMs
                acquireWakeLock()
                if (procAlive) {
                    plugHosesLocked(existing)
                }
                if (existing.phase == PHASE_PAUSED) {
                    if (procAlive) {
                        wakeNodeProcessesLocked(existing)
                        existing.phase = PHASE_RUNNING
                        logLine("[VALVE] Hot-attached hoses & continued hydrant '$distroId' (SIGCONT, DISPLAY=:${existing.displayNum}).")
                    } else {
                        existing.phase = PHASE_BOOTING
                        logLine("[VALVE] Cleared pending suspend on booting hydrant '$distroId'.")
                    }
                } else {
                    logLine("[VALVE] Re-attached hydrant '$distroId' (phase=${existing.phase}, midBoot=$midBootAlive).")
                }
                writeGlobalPhase(existing.phase)
                writeAllStateFiles()
                hotAttachPhase = existing.phase
                null
            } else {
                // 3. Cold hydrant boot: cancel any lingering shutdown/dead instance of this distro.
                // R8-5: the node is DETACHED from `nodes` here (under the lock); its process
                // teardown (up to 600ms of destroy-wait plus the R7-29 kill re-sweeps and /proc
                // walks) is deferred to the IO scope below — running it under valveLock inside
                // onStartCommand blocked the :session MAIN thread, the R6-8/D1 ANR class in
                // the cold-boot lane R6-8 did not cover.
                val stale = nodes[distroId]
                if (stale != null) {
                    stale.shutdownJob?.cancel()
                    stale.shutdownJob = null
                    stale.deferredSuspendJob?.cancel() /* R15 (audit F-3) */
                    stale.deferredSuspendJob = null
                    stale.shutdownRequested.set(false)
                    nodes.remove(distroId)
                }
                stale
            }
        }

        // R14 (audit M-5): the hot-attach lane's binder + notification work runs AFTER
        // the valve lock is released (state mutations stayed under the lock above).
        if (hotAttachPhase != null) {
            bootForeground(distroId, buildCurrentNotifText())
            broadcastState(hotAttachPhase!!, distroId)
            return
        }

        // R8-5: the cold boot continues on the IO scope. Ordering is preserved exactly as
        // the old synchronous flow: stale teardown completes BEFORE the new node is
        // created and launched (launchHydrantNode's scrubHydrantLocks runs under the same
        // lock hold, after the teardown). A racing second START during the teardown window
        // is arbitrated by the nodes[distroId] re-check below (and the spawn-time stale
        // checks in the session job remain the final arbiter for any narrower window).
        serviceScope.launch {
            if (staleNode != null) {
                teardownNodeProcessOnly(staleNode)
            }
            var guardEvent: AdmissionGuardEvent? = null
            synchronized(valveLock) {
                if (nodes[distroId] != null) return@launch
                // RAM + Android Phantom Process (32-child cap) admission guard
                guardEvent = enforceResourceAdmissionGuardLocked(distroId)

                val node = DistroNode(
                    distroId = distroId,
                    displayLabel = resolveDisplayLabel(distroId),
                    runtimeDir = EntropicContracts.nodeRuntimeDir(this@EntropicSessionService, distroId),
                    shmDir = EntropicContracts.nodeShmDir(this@EntropicSessionService, distroId),
                    displayNum = EntropicContracts.displaySlotFor(this@EntropicSessionService, distroId),
                    phase = PHASE_BOOTING,
                    launchMode = requestedMode,
                    lastActiveMs = nowMs,
                    lastAttachReqMs = nowMs,
                    suspendPending = false
                )
                nodes[distroId] = node
                attachedDistroId = distroId
                writeGlobalPhase(PHASE_BOOTING)
                writeAllStateFiles()
                bootForeground(distroId, "Starting ${node.displayLabel}...")
                broadcastState(PHASE_BOOTING, distroId)
                launchHydrantNode(node, safeGraphics, forceProot, modeOverride)
            }
            // R8-9: the admission guard's self-heal broadcast is emitted OUTSIDE valveLock —
            // it previously fired while the lock (and, pre-R8-5, the MAIN thread) was held,
            // extending every START lane's lock hold.
            guardEvent?.let { ev ->
                broadcastSelfHealEvent(
                    distroId = ev.distroId,
                    severity = "warning",
                    title = "Memory & Process Guard Active",
                    message = ev.message,
                    actionTaken = ev.actionTaken,
                    logTail = ev.logTail,
                    exitCode = 0
                )
            }
        }
    }

    private fun closeValveAndSuspend(distroId: String, keepAttachedSlot: Boolean, explicit: Boolean = false, deferred: Boolean = false) {
        // R14 (audit M-5): notification build + binder calls (NotificationManager /
        // broadcast) moved OUTSIDE valveLock — this lane is reachable from MAIN-thread
        // callers and used to hold the lock across BitmapFactory + binder transactions.
        var pendingNotifDistro: String? = null
        var pendingPhase: String? = null
        synchronized(valveLock) {
            val node = nodes[distroId] ?: return
            // Late/stale automatic onStop() suspend intents that race immediately behind an
            // attach are not DROPped (R14, audit M-1/KR-4): a user who enters the desktop and
            // leaves within the window (Home button, incoming call) had their suspend
            // silently discarded — the node kept RUNNING headless with a forever-renewed
            // wakelock. Defer by the window remainder (once; a re-defer needs a genuinely
            // NEW attach) and re-enter the valve lane after it.
            if (!explicit && !deferred && (System.currentTimeMillis() - node.lastAttachReqMs) < 550L) {
                val waitMs = (550L - (System.currentTimeMillis() - node.lastAttachReqMs)).coerceIn(1L, 550L)
                logLine("[VALVE] Auto-suspend for '$distroId' inside attach grace window — deferring ${waitMs}ms instead of dropping it.")
                // R15 (audit F-3): supersede any earlier deferral for THIS node and record
                // the job so a winning re-attach (openValveAndAttach) can cancel it — the
                // deferred=true re-entry bypasses the grace check, so an uncancelled stale
                // job froze a freshly re-attached RUNNING node behind the live activity.
                // The identity re-check also stops the job from suspending a NEWER node
                // spawned for the same distro id after this one was torn down.
                node.deferredSuspendJob?.cancel()
                node.deferredSuspendJob = valveScope.launch {
                    kotlinx.coroutines.delay(waitMs)
                    if (nodes[distroId] !== node) return@launch
                    node.deferredSuspendJob = null
                    closeValveAndSuspend(distroId, keepAttachedSlot, explicit = false, deferred = true)
                }
                return
            }
            closeValveAndSuspendLocked(node, keepAttachedSlot)
            writeAllStateFiles()
            pendingNotifDistro = attachedDistroId ?: distroId
            pendingPhase = if (keepAttachedSlot) PHASE_PAUSED else computeGlobalPhase()
        }
        pendingNotifDistro?.let { nd ->
            val text = buildCurrentNotifText()
            updateNotification(nd, text)
            broadcastState(pendingPhase ?: PHASE_PAUSED, nd)
        }
    }

    private fun closeValveAndSuspendLocked(node: DistroNode, keepAttachedSlot: Boolean) {
        val deferredBootFreeze = (node.phase == PHASE_PAUSED && node.suspendPending)
        if (node.phase != PHASE_RUNNING && node.phase != PHASE_BOOTING && !deferredBootFreeze) return
        val proc = node.process
        if (proc == null || !proc.isAlive) {
            // Process is still in pre-exec setup inside launchHydrantNode; defer SIGSTOP until spawn completes
            if (node.sessionJob?.isActive == true) {
                node.suspendPending = true
                node.phase = PHASE_PAUSED
                if (attachedDistroId == node.distroId) {
                    unplugHosesLocked()
                    if (!keepAttachedSlot) attachedDistroId = null
                }
                if (keepAttachedSlot || nodes.values.none { it.phase == PHASE_RUNNING || it.phase == PHASE_BOOTING }) {
                    writeGlobalPhase(PHASE_PAUSED)
                }
                logLine("[VALVE] Marked booting hydrant '${node.distroId}' for deferred suspend on spawn.")
            } else {
                logLine("[VALVE:WARN] Suspend skipped for ${node.distroId} — no live process.")
            }
            return
        }
        node.suspendPending = false
        node.phase = PHASE_PAUSED
        node.lastSuspendMs = System.currentTimeMillis() /* R14 (audit M-44/UI-5) */

        // Sever Android hardware hoses first (Camera2, Audio, VA-API, Radio)
        if (attachedDistroId == node.distroId) {
            unplugHosesLocked()
            if (!keepAttachedSlot) {
                attachedDistroId = null
            }
        }

        // Signal GPU ledger quiesce (pressure=2, dynamic_budget=0) so Zink/Chromium shed pooled VRAM before freeze
        updateNodeVramLedgerPressure(node.runtimeDir, pressureLevel = 2, dynamicBudgetBytes = 0L, shadowBytes = -1L)

        // Freeze guest leaf processes first, then PRoot tracer last (0% CPU, 0% GPU, RAM intact)
        val prootPid = extractProcessPid(proc)
        val children = collectDescendantPids(prootPid)
        // R14 (audit F-8/KR-2): file-derived pids are hydrant-screened (see helper).
        val guestFilePids = readGuestPidFile(node.runtimeDir).filterTo(LinkedHashSet()) { isLikelyHydrantGuestPid(it, node) }
        val allTargets = LinkedHashSet<Int>()
        allTargets.addAll(children)
        allTargets.addAll(guestFilePids)
        val myPid = android.os.Process.myPid()
        allTargets.remove(myPid)
        if (prootPid != null) allTargets.remove(prootPid)

        val frozen = LinkedHashSet<Int>()
        for (pid in allTargets) {
            if (sendPosixSignal(pid, OsConstants.SIGSTOP)) frozen += pid
        }
        if (prootPid != null && prootPid > 1 && prootPid != myPid) {
            if (sendPosixSignal(prootPid, OsConstants.SIGSTOP)) frozen += prootPid
        }
        node.pausedPids = frozen

        // ChromeOS-style zRAM cold-swap balloon (compresses suspended anonymous/SHM pages 3:1 into zRAM)
        if (frozen.isNotEmpty() && EntropicHwcNative.ensureLoaded()) {
            val pidArr = frozen.toIntArray()
            val guestTargets = allTargets.toList()
            serviceScope.launch {
                val kb = runCatching { EntropicHwcNative.nativeBalloonPidsToZram(pidArr) }.getOrDefault(-1)
                if (kb > 0) {
                    logLine("[VALVE:zRAM] Ballooned ${kb / 1024} MB of suspended '${node.distroId}' pages into kernel zRAM.")
                } else if (kb < 0 && guestTargets.isNotEmpty() && node.phase == PHASE_PAUSED) {
                    // Kernel seccomp blocked SYS_process_madvise: wake briefly, fire SIGURG (23 — default IGNORE
                    // on unshimmed processes and ABI-identical across glibc/musl/Bionic) so guest entropic-shm-shim.c
                    // runs in-process madvise(MADV_PAGEOUT), then re-freeze if still paused.
                    synchronized(valveLock) {
                        if (node.phase != PHASE_PAUSED) return@launch
                        if (prootPid != null && prootPid > 1 && prootPid != myPid) sendPosixSignal(prootPid, OsConstants.SIGCONT)
                        for (p in guestTargets) sendPosixSignal(p, OsConstants.SIGCONT)
                        for (p in guestTargets) sendPosixSignal(p, SIGURG_BALLOON)
                    }
                    delay(140L)
                    synchronized(valveLock) {
                        if (node.phase == PHASE_PAUSED) {
                            for (p in guestTargets) sendPosixSignal(p, OsConstants.SIGSTOP)
                            if (prootPid != null && prootPid > 1 && prootPid != myPid) sendPosixSignal(prootPid, OsConstants.SIGSTOP)
                        }
                    }
                    logLine("[VALVE:zRAM] Triggered guest SIGURG self-balloon fallback for '${node.distroId}' (${guestTargets.size} procs).")
                }
            }
        }

        if (keepAttachedSlot || nodes.values.none { it.phase == PHASE_RUNNING || it.phase == PHASE_BOOTING }) {
            writeGlobalPhase(PHASE_PAUSED)
        }
        if (nodes.values.none { it.phase == PHASE_RUNNING || it.phase == PHASE_BOOTING }) {
            releaseWakeLock()
        }
        logLine("[VALVE] Closed valve & suspended '${node.distroId}' (${frozen.size} proc frozen, Android hoses unplugged).")
    }

    private fun wakeNodeProcessesLocked(node: DistroNode) {
        val proc = node.process
        val prootPid = proc?.let { extractProcessPid(it) }
        val myPid = android.os.Process.myPid()
        val saved = LinkedHashSet<Int>(node.pausedPids)
        saved.addAll(readGuestPidFile(node.runtimeDir).filter { isLikelyHydrantGuestPid(it, node) }) /* R14 (audit F-8) */
        saved.remove(myPid)

        // Wake PRoot tracer first, then guest child processes
        if (prootPid != null && prootPid > 1 && prootPid != myPid) {
            sendPosixSignal(prootPid, OsConstants.SIGCONT)
            saved.remove(prootPid)
        }
        for (pid in saved) {
            // A hydrant can stay PAUSED for hours: a frozen guest pid that died while
            // suspended may have been recycled to an unrelated Android process — verify
            // ownership (our UID, not one of our own app processes) before SIGCONT.
            if (isLikelyGuestPid(pid)) sendPosixSignal(pid, OsConstants.SIGCONT)
        }
        node.pausedPids = emptySet()
    }

    private fun plugHosesLocked(node: DistroNode) {
        if (hosesAttachedDistroId == node.distroId) return
        audioBridge.start(serviceScope, node.audioBufferMs, ::logLine, targetRuntimeDir = node.runtimeDir)
        if (node.vaapiEnabled) {
            vaServer.start(serviceScope, ::logLine, targetRuntimeDir = node.runtimeDir)
        } else {
            vaServer.stop()
        }
        node.vaapiOn = vaServer.isRunning()
        cameraBridge.start(::logLine, targetRuntimeDir = node.runtimeDir)
        radioBridge.start(::logLine, targetRuntimeDir = node.runtimeDir)
        hosesAttachedDistroId = node.distroId
    }

    private fun unplugHosesLocked() {
        audioBridge.stop()
        vaServer.stop()
        cameraBridge.stop()
        radioBridge.stop()
        hosesAttachedDistroId = null
    }

    private fun isPhantomProcessMonitorDisabled(): Boolean =
        PhantomProcessGate.isUnlocked(this, prefs)

    /** R8-9: the admission guard's self-heal payload — returned to the caller (openValveAndAttach),
     *  which emits the broadcast AFTER valveLock is released instead of while holding it. */
    private data class AdmissionGuardEvent(
        val distroId: String,
        val message: String,
        val actionTaken: String,
        val logTail: String
    )

    private fun enforceResourceAdmissionGuardLocked(incomingDistroId: String): AdmissionGuardEvent? {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val availMb = if (am != null) memInfo.availMem / (1024L * 1024L) else 2048L
        // R14 (audit M-6/KR-13): count descendants of EVERY app process, not only
        // :session — deploy trees (proot + dpkg/pacman) are children of the MAIN
        // process and Android's 32-phantom cap counts them identically (same UID).
        // The old guard undercounted exactly when a deploy coincided with a launch.
        val ourPids = runCatching {
            (getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
                ?.runningAppProcesses
                .orEmpty()
                .filter { it.processName == packageName || it.processName.startsWith("$packageName:") }
                .map { it.pid }
        }.getOrDefault(emptyList()) + android.os.Process.myPid()
        val childCount = ourPids.toSet().sumOf { collectDescendantPids(it, excludeDefunct = true).size }
        val phantomDisabled = isPhantomProcessMonitorDisabled()
        val childCap = if (phantomDisabled) MAX_UNRESTRICTED_CHILDREN else MAX_PHANTOM_SAFE_CHILDREN

        val lowRam = availMb < MIN_AVAIL_RAM_MB
        val hitProcCap = childCount >= childCap
        if (!lowRam && !hitProcCap) return null

        val lruSuspended = nodes.values
            .filter { it.distroId != incomingDistroId && it.phase == PHASE_PAUSED && !it.shutdownRequested.get() }
            .minByOrNull { it.lastActiveMs }
            ?: return null

        val reason = if (lowRam) {
            "low free RAM (${availMb}MB)"
        } else {
            "Android 32-child cap ($childCount/$childCap) — enable 'Disable child process restrictions' in Developer Options for 3+ concurrent distros"
        }
        logLine("[VALVE:GUARD] FreeRAM=${availMb}MB ChildProcs=$childCount/$childCap (phantomDisabled=$phantomDisabled) — gracefully saving & closing oldest suspended hydrant '${lruSuspended.distroId}' ($reason).")
        shutdownNode(lruSuspended.distroId)
        return AdmissionGuardEvent(
            distroId = incomingDistroId,
            message = "Saved & closed oldest suspended system (${lruSuspended.displayLabel}) to protect your active desktop from Android LMKD / Phantom Process kills ($reason).",
            actionTaken = "Continuing launch of your selected desktop cleanly.",
            logTail = "FreeRAM=${availMb}MB | ChildProcs=$childCount/$childCap | phantomMonitorDisabled=$phantomDisabled"
        )
    }

    private fun shutdownNode(distroId: String) {
        val node = nodes[distroId]
        if (node == null) {
            if (nodes.isEmpty()) finalizeServiceStopped()
            return
        }
        val myToken: Long
        val procToStop: Process?
        val previouslyPaused: Set<Int>
        var pendingStopNotif = false
        synchronized(valveLock) {
            if (!node.shutdownRequested.compareAndSet(false, true)) {
                if (node.shutdownJob?.isActive != true) {
                    nodes.remove(distroId)
                    if (attachedDistroId == distroId) {
                        unplugHosesLocked()
                        attachedDistroId = null
                    }
                    if (nodes.isEmpty()) finalizeServiceStoppedFromLocked()
                }
                return
            }
            myToken = node.token.incrementAndGet()
            node.phase = PHASE_STOPPING
            node.deferredSuspendJob?.cancel() /* R15 (audit F-3): no stale auto-suspend may fire mid-shutdown */
            node.deferredSuspendJob = null
            procToStop = node.process
            previouslyPaused = node.pausedPids
            if (attachedDistroId == distroId) {
                writeGlobalPhase(PHASE_STOPPING)
                // R15 (audit F-4): binder tail — NotificationManager transactions never
                // run under valveLock (the M-5 rule the r14 fix missed on this lane).
                pendingStopNotif = true
            }
            writeAllStateFiles()
        }
        if (pendingStopNotif) updateNotification(distroId, "Shutting down ${node.displayLabel}...")
        broadcastState(PHASE_STOPPING, distroId)
        logLine("[SESSION] Graceful shutdown requested for hydrant '$distroId' — flushing apps before display teardown...")

        node.shutdownJob?.cancel()
        node.shutdownJob = serviceScope.launch {
            val prootPid = procToStop?.let { extractProcessPid(it) }
            val myPid = android.os.Process.myPid()
            if (previouslyPaused.isNotEmpty() || node.phase == PHASE_PAUSED) {
                if (prootPid != null && prootPid > 1 && prootPid != myPid) {
                    sendPosixSignal(prootPid, OsConstants.SIGCONT)
                }
                // Identity-checked resume: only wake pids that still belong to this app's
                // guest tree (recycled pids of unrelated processes must never be signaled).
                previouslyPaused.filter { isLikelyGuestPid(it) }.forEach { pid ->
                    sendPosixSignal(pid, OsConstants.SIGCONT)
                }
                node.pausedPids = emptySet()
                delay(80L)
            }

            EntropicContracts.writeTextAtomic(File(node.runtimeDir, EntropicContracts.FILE_SHUTDOWN_FLAG), "1\n")

            // Phase 1: Signal user GUI applications FIRST while Xvfb & D-Bus remain alive so
            // editors/browsers/office apps flush recovery & autosave buffers instead of crashing on XIOError.
            // R14 (audit F-8/KR-2): file-derived pids are hydrant-screened — a recycled
            // pid from a SIBLING distro's tree must never receive this node's signals.
            val infraPids = readGuestPidFile(node.runtimeDir).filterTo(LinkedHashSet()) { isLikelyHydrantGuestPid(it, node) }
            val allDescendants = collectDescendantPids(prootPid)
            // R14 (audit M-2/KR-5): the DESKTOP session manager (xfce4-session & co)
            // RESPAWNS crashed clients — leaving it in the infra set meant Phase 1
            // fought it for the whole flush window while it re-launched the apps we
            // had just TERMed. The entry script exposes it in desktop.pid; TERM it
            // together with the apps.
            val desktopPid = runCatching {
                File(node.runtimeDir, "desktop.pid").readText().trim().toIntOrNull()
            }.getOrNull()
            val appPids = allDescendants.filter { it != myPid && it !in infraPids }.toMutableSet()
            // R15 (audit F-5): desktop.pid is file-derived like session.pids — the F-8
            // hydrant screen applies here too (a recycled pid belonging to a SIBLING
            // hydrant's live tree must never receive this node's Phase-1 TERM).
            if (desktopPid != null && desktopPid > 1 && desktopPid != myPid &&
                isLikelyHydrantGuestPid(desktopPid, node)
            ) {
                appPids.add(desktopPid)
            }
            if (appPids.isNotEmpty()) {
                for (pid in appPids) sendPosixSignal(pid, OsConstants.SIGTERM)
                val appDeadline = System.currentTimeMillis() + 750L
                while (System.currentTimeMillis() < appDeadline) {
                    if (node.token.get() != myToken) return@launch
                    val stillUp = collectDescendantPids(prootPid, excludeDefunct = true).any { it in appPids }
                    if (!stillUp) break
                    delay(75L)
                }
            }

            // Phase 2: Tear down display infrastructure (Xvfb, presentd, dbus-daemon) + PRoot cleanly
            val guestPids = LinkedHashSet<Int>()
            guestPids.addAll(infraPids)
            guestPids.addAll(collectDescendantPids(prootPid))
            guestPids.remove(myPid)

            for (pid in guestPids) sendPosixSignal(pid, OsConstants.SIGTERM)
            if (prootPid != null && prootPid > 1 && prootPid != myPid) {
                sendPosixSignal(prootPid, OsConstants.SIGTERM)
            } else {
                runCatching { procToStop?.destroy() }
            }

            val deadline = System.currentTimeMillis() + GRACEFUL_WAIT_MS
            while (procToStop != null && procToStop.isAlive && System.currentTimeMillis() < deadline) {
                if (node.token.get() != myToken) return@launch
                delay(100L)
            }
            if (procToStop != null && procToStop.isAlive) {
                logLine("[SESSION:WARN] Hydrant '$distroId' did not exit within 2.0s; escalating to SIGKILL.")
                killProcessTreeForcibly(procToStop, node)
            } else {
                logLine("[SESSION] Hydrant '$distroId' exited cleanly after app flush & filesystem sync.")
            }

            if (node.token.get() != myToken) return@launch

            synchronized(valveLock) {
                if (node.token.get() != myToken) return@launch
                node.sessionJob?.cancel()
                node.sessionJob = null
                val lateProc = node.process
                node.process = null
                if (lateProc != null && lateProc !== procToStop && lateProc.isAlive) {
                    killProcessTreeForcibly(lateProc, node)
                }
                node.pausedPids = emptySet()
                node.shutdownRequested.set(false)
                nodes.remove(distroId, node)
                scrubHydrantLocks(distroId)
                xlorieBridge.cleanupHydrant(distroId, ::logLine)

                if (attachedDistroId == distroId) {
                    unplugHosesLocked()
                    attachedDistroId = null
                }

                if (nodes.isEmpty()) {
                    supervisor.ladderResolver.stopVirglDaemon()
                    finalizeServiceStoppedFromLocked()
                } else {
                    // Other hydrants remain. Only stand down to the low-power suspended state
                    // when NONE of them is actively running — the attached desktop (e.g. while
                    // a background suspended sibling is being removed) must keep its wake lock
                    // and its RUNNING global phase; dropping either mid-session corrupts the
                    // UI/provider view of a live desktop.
                    // Only a genuinely-live node keeps the wake lock and global phase:
                    // RUNNING always counts; BOOTING counts only while its sessionJob is
                    // actually active (a node whose job died silently — e.g. an IOException
                    // escaping the coroutine — must not pin BOOTING + a partial wake lock
                    // forever; the pre-fix code's unconditional PAUSED write was right).
                    val liveNode = nodes.values.firstOrNull { it.phase == PHASE_RUNNING }
                        ?: nodes.values.firstOrNull {
                            it.phase == PHASE_BOOTING && it.sessionJob?.isActive == true
                        }
                    if (liveNode != null) {
                        acquireWakeLock()
                        writeGlobalPhase(liveNode.phase)
                    } else {
                        releaseWakeLock()
                        writeGlobalPhase(PHASE_PAUSED)
                    }
                    val fallbackId = nodes.keys.first()
                    writeAllStateFiles()
                    updateNotification(fallbackId, buildCurrentNotifText())
                    broadcastState(PHASE_STOPPED, distroId)
                }
            }
        }
    }

    private fun shutdownAllNodes() {
        val ids = nodes.keys.toList()
        if (ids.isEmpty()) {
            finalizeServiceStopped()
            return
        }
        ids.forEach { shutdownNode(it) }
    }

    private fun finalizeServiceStopped() {
        // R14 (audit M-5): only the guarded-state mutations hold valveLock here. The
        // binder calls (broadcastState / stopForeground / stopSelf) and the log-file
        // close moved OUT of the lock — this lane is reachable from the :session MAIN
        // thread, which must never hold valveLock across an AMS/NotificationManager
        // transaction.
        synchronized(valveLock) { finalizeServiceStoppedLocked() }
        finalizeStoppedBinderTail()
    }

    /**
     * Full finalize for callers that ALREADY hold valveLock: mutations under the current
     * hold, binder tail deferred to the IO scope (R14, audit M-5). The tail re-checks
     * that no new hydrant won the lock in between — stopSelf(lastStartId) is race-safe
     * by R9-14 regardless, but a stale STOPPED broadcast after a fresh attach is avoided.
     */
    private fun finalizeServiceStoppedFromLocked() {
        finalizeServiceStoppedLocked()
        serviceScope.launch { finalizeStoppedBinderTail() }
    }

    private fun finalizeStoppedBinderTail() {
        synchronized(valveLock) {
            if (nodes.isNotEmpty()) return
        }
        closeSessionLog()
        broadcastState(PHASE_STOPPED, "")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId) /* R9-14: never kill a start that raced the teardown */
    }

    /** State mutations only — callers must already hold valveLock; no binder calls here (M-5). */
    private fun finalizeServiceStoppedLocked() {
        telemetryJob?.cancel()
        telemetryJob = null
        unplugHosesLocked()
        attachedDistroId = null
        clearActiveSessionState()
        writeNodesStateJson()
        writeGlobalPhase(PHASE_STOPPED)
        releaseWakeLock()
    }

    private fun launchHydrantNode(
        node: DistroNode,
        safeGraphics: Boolean,
        forceProot: Boolean,
        modeOverride: LaunchMode?
    ) {
        scrubHydrantLocks(node.distroId)
        val myToken = node.token.incrementAndGet()

        node.sessionJob = serviceScope.launch {
            val def = catalog.findById(node.distroId)
            if (def == null) {
                logLine("[SESSION:ERR] Unknown distro ID: ${node.distroId}")
                handleNodeTerminated(node, myToken)
                return@launch
            }
            val caps = supervisor.hardwareProbe.probe()
            if (!caps.canDeploy) {
                logLine("[SESSION:ERR] Hardware requirement not met: ${caps.hardBlockReason}")
                handleNodeTerminated(node, myToken)
                return@launch
            }
            if (!EntropicContracts.isDistroFilesystemReady(this@EntropicSessionService, def.id)) {
                logLine("[SESSION:ERR] System files for ${def.displayName} are missing.")
                handleNodeTerminated(node, myToken)
                return@launch
            }

            var cfg = prefs.getDistroConfig(def.id, def.defaultDe)
            node.displayLabel = cfg.customLabel.ifBlank { def.displayName }
            node.audioBufferMs = cfg.audioBufferMs
            node.vaapiEnabled = cfg.vaapiEnabled

            val fingerprint = supervisor.hardwareProbe.computeFingerprint(def.mesaAbiKey, supervisor.vaultManager)
            if (cfg.probeFingerprint != fingerprint) {
                cfg = prefs.clearPipeDemotions(def.id, fingerprint, def.defaultDe)
            }

            val resolvedDriver = cfg.displayDriver
            val requestedMode = when {
                modeOverride != null -> modeOverride
                resolvedDriver == com.entropic.linux.data.DisplayDriver.WEBVIEW_FLOOR -> LaunchMode.HEADLESS_WEB
                else -> cfg.launchMode
            }
            val effectiveMode = if (requestedMode == LaunchMode.DESKTOP && !caps.canRunGui) {
                logLine("[SESSION:WARN] Routing to Browser Mode (${caps.guiBlockReason})")
                LaunchMode.HEADLESS_WEB
            } else {
                requestedMode
            }
            node.launchMode = effectiveMode
            val rootfsBase = EntropicContracts.distroBaseDir(this@EntropicSessionService, def.id)

            val forceSafe2D = safeGraphics ||
                resolvedDriver == com.entropic.linux.data.DisplayDriver.X11_SW_HWC ||
                resolvedDriver == com.entropic.linux.data.DisplayDriver.WEBVIEW_FLOOR

            var effectivePipe = GpuPipe.SOFTWARE
            var rendererSummary = if (resolvedDriver == com.entropic.linux.data.DisplayDriver.X11_SW_HWC) {
                "Safe 2D + HWC (llvmpipe)"
            } else {
                "Compatibility 2D"
            }

            if (effectiveMode == LaunchMode.DESKTOP && !forceSafe2D) {
                var sealedAdapter = com.entropic.linux.conduit.ConduitAdapterStore.loadPrimary(this@EntropicSessionService, def.id)
                if (sealedAdapter == null) {
                    val hwSig = com.entropic.linux.conduit.ConduitAdapterStore.computeHardwareSignature(caps)
                    val bp = com.entropic.linux.conduit.ConduitAdapterStore.loadBlueprint(this@EntropicSessionService, hwSig)
                    if (bp != null) {
                        val compiler = com.entropic.linux.conduit.ConduitCubeCompiler(
                            this@EntropicSessionService,
                            supervisor,
                            synthGenerator
                        )
                        sealedAdapter = compiler.cloneFromBlueprint(bp, def, cfg, caps, prefs, overwriteAdvanced = false)
                        if (sealedAdapter != null) {
                            logLine("[BLUEPRINT] Auto-cloned Master Silicon Adapter (${sealedAdapter.scorecard.percentage}%) -> ${def.displayName}")
                        }
                    }
                }
                val gates = supervisor.hardwareProbe.evaluateGpuGates(caps, def.mesaAbiKey, supervisor.vaultManager, def.gpuVaultSupported)
                    .associateBy { it.pipe }
                val latchedPipe = cfg.latchedPipe
                if (sealedAdapter != null &&
                    sealedAdapter.scorecard.pixelGatePassed &&
                    sealedAdapter.resolvedGpuPipe !in cfg.demotedPipes &&
                    gates[sealedAdapter.resolvedGpuPipe]?.unlocked == true &&
                    (cfg.gpuAutoSelect || sealedAdapter.resolvedGpuPipe == cfg.gpuPipe)
                ) {
                    effectivePipe = sealedAdapter.resolvedGpuPipe
                    rendererSummary = sealedAdapter.verifiedRenderer.ifBlank { effectivePipe.displayLabel }
                    logLine("[ADAPTER] Using Sealed Primary Adapter (${sealedAdapter.scorecard.percentage}%): ${effectivePipe.displayLabel} ($rendererSummary)")
                } else if (latchedPipe != null &&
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
                        vaultSupported = def.gpuVaultSupported,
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

            if (effectiveMode == LaunchMode.DESKTOP && !safeGraphics && cfg.guiTier == com.entropic.linux.data.GuiTier.ENTROPIC) {
                val datumBackend = DisplayDriverSelector.selectDatumBackend(
                    context = this@EntropicSessionService,
                    distro = def,
                    caps = caps,
                    effectivePipe = effectivePipe,
                    onLog = ::logLine
                )
                activeDatumDrivers[def.id] = datumBackend
                // R9-17: the companion map lives in :session — DesktopActivity (:display)
                // always saw it EMPTY, so its Wayland/X11 status line and log tail
                // reported the wrong lane. Persist the selection into the node runtime
                // dir (same pattern as cam.cfg) so the reader process can see it.
                EntropicContracts.writeTextAtomic(
                    File(EntropicContracts.nodeRuntimeDir(this@EntropicSessionService, def.id), "datum_driver"),
                    datumBackend.wireValue + "\n"
                )
                // Apply strictly in-memory for this DATUM GUI launch; leave Display Driver settings/picker untouched.
                cfg = cfg.copy(
                    displayDriver = datumBackend,
                    latchedDisplayDriver = datumBackend
                )
            } else {
                activeDatumDrivers.remove(def.id)
                runCatching { File(EntropicContracts.nodeRuntimeDir(this@EntropicSessionService, def.id), "datum_driver").delete() }
            }

            if (node.token.get() != myToken || node.shutdownRequested.get()) return@launch

            if (effectiveMode == LaunchMode.DESKTOP) {
                xlorieBridge.prepareHydrant(def.id, ::logLine)
            }
            synchronized(valveLock) {
                if (attachedDistroId == def.id) {
                    plugHosesLocked(node)
                }
            }

            val effectiveEngine = supervisor.resolveEffectiveEngine(
                requested = cfg.runtimeEngine,
                uprootVerified = cfg.uprootVerified,
                forceProot = forceProot
            )
            node.engine = effectiveEngine
            node.rendererSummary = rendererSummary

            var activeMode = effectiveMode
            var attempt = 0
            while (attempt < 5) {
                attempt++
                if (node.token.get() != myToken || node.shutdownRequested.get()) break
                node.pipe = effectivePipe
                node.launchMode = activeMode
                val isLowSpec2D = effectivePipe == GpuPipe.SOFTWARE && !cfg.forceNativeResOnSoftware && activeMode == LaunchMode.DESKTOP
                node.vaapiOn = vaServer.isRunning()
                node.lowSpec720p = isLowSpec2D

                val synth = synthGenerator.generateAll(
                    config = cfg,
                    safeGraphicsOverride = (effectivePipe == GpuPipe.SOFTWARE),
                    activePipe = effectivePipe,
                    abiKey = def.mesaAbiKey,
                    caps = caps,
                    ladderResolver = supervisor.ladderResolver,
                    launchModeOverride = activeMode,
                    distroId = def.id
                )

                var abortedBeforeSpawn = false
                synchronized(valveLock) {
                    // Guard only against a stale/superseded launch here — the RUNNING phase is
                    // written AFTER the spawn actually succeeds, so a spawn failure can never
                    // leave a phantom RUNNING phase (or a RUNNING broadcast) behind.
                    if (node.token.get() != myToken || node.shutdownRequested.get() || nodes[def.id] !== node) {
                        abortedBeforeSpawn = true
                    }
                }
                if (abortedBeforeSpawn) break
                logLine("[SESSION] Starting hydrant ${node.displayLabel} (attempt $attempt/5, DISPLAY=:${node.displayNum}, ${buildCurrentNotifText()})")

                val bootMs = System.currentTimeMillis()
                val tail = ArrayDeque<String>(60)
                var exitCode = -1
                var spawnedProc: Process? = null
                try {
                    val proc = supervisor.startDesktopSession(
                        distroId = def.id,
                        abiKey = def.mesaAbiKey,
                        config = cfg,
                        engine = effectiveEngine,
                        synth = synth,
                        activePipe = effectivePipe,
                        launchMode = activeMode,
                        safeGraphics = (effectivePipe == GpuPipe.SOFTWARE)
                    )
                    spawnedProc = proc

                    var orphanedOnSpawn = false
                    synchronized(valveLock) {
                        if (node.token.get() != myToken ||
                            node.shutdownRequested.get() ||
                            nodes[def.id] !== node
                        ) {
                            orphanedOnSpawn = true
                        } else {
                            node.process = proc
                            if (node.suspendPending || attachedDistroId != def.id) {
                                closeValveAndSuspendLocked(node, keepAttachedSlot = false)
                                writeAllStateFiles()
                                val notifDistro = attachedDistroId ?: def.id
                                updateNotification(notifDistro, buildCurrentNotifText())
                                broadcastState(computeGlobalPhase(), notifDistro)
                            } else {
                                // The guest process now demonstrably exists: transition to
                                // RUNNING here (not before the spawn), then plug the hoses.
                                node.phase = PHASE_RUNNING
                                node.lastActiveMs = System.currentTimeMillis()
                                plugHosesLocked(node)
                                writeGlobalPhase(PHASE_RUNNING)
                                writeAllStateFiles()
                                updateNotification(def.id, buildCurrentNotifText())
                                broadcastState(PHASE_RUNNING, def.id)
                            }
                        }
                    }
                    if (orphanedOnSpawn) {
                        logLine("[SESSION] Hydrant '${def.id}' stopped or superseded during spawn — terminating orphaned process immediately.")
                        killProcessTreeForcibly(proc, node)
                        break
                    }

                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            val text = line ?: continue
                            if (tail.size >= 60) tail.removeFirst()
                            tail.addLast(text)
                            logLine("[${def.id}] $text")
                        }
                    }
                    exitCode = proc.waitFor()
                } catch (err: Throwable) {
                    if (node.token.get() == myToken && !node.shutdownRequested.get()) {
                        logLine("[SESSION:ERR] Hydrant '${def.id}' exception: ${err.message}")
                        tail.addLast(err.stackTraceToString())
                    }
                } finally {
                    val p = spawnedProc
                    synchronized(valveLock) {
                        if (p != null && node.process === p) {
                            node.process = null
                        }
                    }
                    if (p != null && p.isAlive &&
                        node.shutdownJob?.isActive != true &&
                        (node.token.get() != myToken || node.shutdownRequested.get() || nodes[def.id] !== node)
                    ) {
                        killProcessTreeForcibly(p, node)
                    }
                }

                val survivedMs = System.currentTimeMillis() - bootMs
                val tailSnippet = tail.toList().takeLast(14).joinToString("\n")
                logLine("[SESSION] Hydrant '${def.id}' exited code=$exitCode after ${survivedMs}ms (attempt=$attempt, phase=${node.phase})")

                if (node.token.get() != myToken || node.shutdownRequested.get() || node.phase == PHASE_STOPPING || node.phase == PHASE_STOPPED) {
                    logLine("[SESSION] Ignoring intentional/superseded exit for '${def.id}' (code=$exitCode).")
                    break
                }

                if (exitCode == 0) {
                    prefs.clearRecentSigkills(def.id)
                    break
                }

                if (exitCode == 137) {
                    val kills = prefs.recordRecentSigkill(def.id, 60_000L)
                    val curDrv = if (cfg.displayDriver != com.entropic.linux.data.DisplayDriver.AUTO) {
                        cfg.displayDriver
                    } else {
                        cfg.latchedDisplayDriver ?: com.entropic.linux.data.DisplayDriver.X11_ZINK_HWC
                    }
                    val curPlan = VramBudgetPolicy.resolvePlan(caps, def, cfg, effectivePipe, curDrv)
                    val steppedMb = VramBudgetPolicy.stepDownOneRung(curPlan.resolvedVramMb)
                    if (kills == 1 && attempt < 5 && steppedMb < curPlan.resolvedVramMb) {
                        val action = "Automatically stepping VRAM down from ${curPlan.resolvedVramMb} MB -> $steppedMb MB and retrying cleanly..."
                        logLine("[VRAM:HEAL] SIGKILL 137 on '${def.id}' — $action")
                        cfg = prefs.updateDistroConfig(def.id, def.defaultDe) {
                            it.copy(vramBudgetMb = steppedMb, lastError = "Code 137: $action")
                        }
                        prefs.recordCrashTombstone(def.id, effectiveEngine, exitCode, tail.joinToString("\n"))
                        broadcastSelfHealEvent(
                            distroId = def.id,
                            severity = "healing",
                            title = "VRAM Auto-Step-Down (Code 137)",
                            message = "Android terminated ${node.displayLabel} due to memory pressure at ${curPlan.resolvedVramMb} MB VRAM.",
                            actionTaken = action,
                            logTail = tailSnippet,
                            exitCode = exitCode
                        )
                        scrubHydrantLocks(def.id)
                        continue
                    }
                    val msg = if (kills >= 2) {
                        "Android terminated ${node.displayLabel} $kills times (SIGKILL 137 — Phantom Process / LMKD limit). Disable 'Child process restrictions' in Android Developer Options."
                    } else {
                        "Android closed ${node.displayLabel} (SIGKILL 137). Usually caused by Android's 32-child process cap or battery/RAM restrictions."
                    }
                    prefs.updateDistroConfig(def.id, def.defaultDe) { it.copy(lastError = msg) }
                    prefs.recordCrashTombstone(def.id, effectiveEngine, exitCode, tail.joinToString("\n"))
                    broadcastSelfHealEvent(
                        distroId = def.id,
                        severity = "fatal",
                        title = "Android Process Limit Hit (Code 137)",
                        message = msg,
                        actionTaken = "Open Developer Options to disable child process restrictions, or retry in Safe 2D.",
                        logTail = tailSnippet,
                        exitCode = exitCode
                    )
                    break
                }

                val activeDriver = if (cfg.displayDriver != com.entropic.linux.data.DisplayDriver.AUTO) {
                    cfg.displayDriver
                } else {
                    cfg.latchedDisplayDriver ?: if (cfg.guiTier == com.entropic.linux.data.GuiTier.ENTROPIC) {
                        com.entropic.linux.data.DisplayDriver.WAYLAND_SHM
                    } else {
                        com.entropic.linux.data.DisplayDriver.X11_ZINK_HWC
                    }
                }

                // 0. Fat Class B compositor rapid-exit -> auto-demote to Class A Safe Shell (xfwm4/openbox) and preserve Fat theme/dock
                if (survivedMs <= SURVIVAL_WINDOW_MS && cfg.guiTier == com.entropic.linux.data.GuiTier.FAT && !cfg.guiWmSafe) {
                    val reason = "Fat Class B compositor exited rapidly (code $exitCode after ${survivedMs}ms)."
                    val action = "Falling back to Class A Safe Shell (preserving your Fat theme, icons & dock) and restarting..."
                    logLine("[GUI:FAILOVER] $reason $action")
                    cfg = prefs.updateDistroConfig(def.id, def.defaultDe) {
                        it.copy(guiWmSafe = true, lastError = "$reason $action")
                    }
                    prefs.recordCrashTombstone(def.id, effectiveEngine, exitCode, tail.joinToString("\n"))
                    broadcastSelfHealEvent(
                        distroId = def.id,
                        severity = "healing",
                        title = "Fat Compositor Self-Healing",
                        message = reason,
                        actionTaken = action,
                        logTail = tailSnippet,
                        exitCode = exitCode
                    )
                    scrubHydrantLocks(def.id)
                    continue
                }

                // 0b. Entropic GUI early crash -> fall back to Thin GUI (preserving DATUM visual tokens & /home/entropic)
                if (survivedMs <= SURVIVAL_WINDOW_MS &&
                    cfg.guiTier == com.entropic.linux.data.GuiTier.ENTROPIC &&
                    activeDriver != com.entropic.linux.data.DisplayDriver.WAYLAND_DMABUF
                ) {
                    val fallbackDriver = if (effectivePipe == GpuPipe.SOFTWARE) {
                        com.entropic.linux.data.DisplayDriver.X11_SW_HWC
                    } else {
                        com.entropic.linux.data.DisplayDriver.X11_ZINK_HWC
                    }
                    val reason = "Entropic GUI exited rapidly (code $exitCode after ${survivedMs}ms on ${activeDriver.displayLabel})."
                    val action = "Falling back to Thin GUI (${fallbackDriver.displayLabel}) for this session while keeping DATUM theme and /home/entropic intact..."
                    logLine("[GUI:FAILOVER] $reason $action")
                    cfg = cfg.copy(
                        guiTier = com.entropic.linux.data.GuiTier.THIN,
                        guiWmSafe = true,
                        displayDriver = if (cfg.displayDriver.isWayland) fallbackDriver else cfg.displayDriver,
                        latchedDisplayDriver = fallbackDriver,
                        displayDriverSummary = "In-session fallback Entropic -> Thin GUI (${fallbackDriver.displayLabel}, exit $exitCode)",
                        lastError = "$reason $action"
                    )
                    prefs.updateDistroConfig(def.id, def.defaultDe) {
                        it.copy(
                            displayDriverSummary = "Last attempt fell back Entropic -> Thin GUI (exit $exitCode)",
                            lastError = "$reason $action"
                        )
                    }
                    prefs.recordCrashTombstone(def.id, effectiveEngine, exitCode, tail.joinToString("\n"))
                    broadcastSelfHealEvent(
                        distroId = def.id,
                        severity = "healing",
                        title = "Entropic GUI Fallback",
                        message = reason,
                        actionTaken = action,
                        logTail = tailSnippet,
                        exitCode = exitCode
                    )
                    scrubHydrantLocks(def.id)
                    continue
                }

                // 1. Wayland rapid-exit -> auto-demote one rung and continue automatically
                if (activeDriver.isWayland && survivedMs <= SURVIVAL_WINDOW_MS) {
                    val demoted = com.entropic.linux.data.DisplayDriver.demoteOneRung(activeDriver)
                    val reason = "${activeDriver.displayLabel} exited rapidly (code $exitCode after ${survivedMs}ms)."
                    val action = "Automatically switching to ${demoted.displayLabel} and retrying..."
                    logLine("[DRIVER:DEMOTE] $reason $action")
                    cfg = prefs.updateDistroConfig(def.id, def.defaultDe) {
                        it.copy(
                            displayDriver = demoted,
                            latchedDisplayDriver = demoted,
                            displayDriverSummary = "Auto-demoted ${activeDriver.displayLabel} -> ${demoted.displayLabel} (exit $exitCode)",
                            lastError = "$reason $action"
                        )
                    }
                    prefs.recordCrashTombstone(def.id, effectiveEngine, exitCode, tail.joinToString("\n"))
                    if (demoted == com.entropic.linux.data.DisplayDriver.WEBVIEW_FLOOR) {
                        activeMode = LaunchMode.HEADLESS_WEB
                    }
                    broadcastSelfHealEvent(
                        distroId = def.id,
                        severity = "healing",
                        title = "Display Driver Self-Healing",
                        message = reason,
                        actionTaken = action,
                        logTail = tailSnippet,
                        exitCode = exitCode
                    )
                    scrubHydrantLocks(def.id)
                    continue
                }

                // 2. GPU / accelerated pipe rapid-exit -> first restore .prev adapter if available, then relax VRAM/fence, then step down
                val isGpuFaultExit = exitCode == 134 || exitCode == 139 || exitCode == 159
                if (survivedMs <= SURVIVAL_WINDOW_MS && effectivePipe != GpuPipe.SOFTWARE) {
                    if (attempt == 1 && com.entropic.linux.conduit.ConduitAdapterStore.hasPrevious(this@EntropicSessionService, def.id)) {
                        val prevAd = com.entropic.linux.conduit.ConduitAdapterStore.rollbackToPrevious(this@EntropicSessionService, def.id)
                        if (prevAd != null) {
                            val action = "Restored previous verified Conduit Adapter (${prevAd.scorecard.percentage}%) and retrying..."
                            logLine("[ADAPTER:ROLLBACK] $action")
                            effectivePipe = prevAd.resolvedGpuPipe
                            rendererSummary = prevAd.verifiedRenderer.ifBlank { effectivePipe.displayLabel }
                            node.rendererSummary = rendererSummary
                            scrubHydrantLocks(def.id)
                            continue
                        }
                    }
                    if (isGpuFaultExit && cfg.vramEnforcement == com.entropic.linux.data.VramEnforcement.STRICT) {
                        val action = "Relaxing Vulkan VRAM Wall from Strict -> Advisory on ${effectivePipe.displayLabel} and retrying..."
                        logLine("[VRAM:RELAX] $action")
                        cfg = prefs.updateDistroConfig(def.id, def.defaultDe) {
                            it.copy(vramEnforcement = com.entropic.linux.data.VramEnforcement.ADVISORY, lastError = action)
                        }
                        broadcastSelfHealEvent(
                            distroId = def.id,
                            severity = "healing",
                            title = "VRAM Wall Auto-Relaxed",
                            message = "${effectivePipe.displayLabel} hit a strict Vulkan memory fault (code $exitCode after ${survivedMs}ms).",
                            actionTaken = action,
                            logTail = tailSnippet,
                            exitCode = exitCode
                        )
                        scrubHydrantLocks(def.id)
                        continue
                    }
                    val canFenceRetry = isGpuFaultExit &&
                        !cfg.dri3DisablePresentWaitFence &&
                        (effectivePipe == GpuPipe.FREEDRENO || effectivePipe == GpuPipe.TURNIP_ZINK || effectivePipe == GpuPipe.PANVK_ZINK)
                    if (canFenceRetry) {
                        val action = "Disabling DRI3 present-wait fence on ${effectivePipe.displayLabel} and restarting automatically..."
                        logLine("[LATCH] $action")
                        cfg = prefs.updateDistroConfig(def.id, def.defaultDe) {
                            it.copy(dri3DisablePresentWaitFence = true, lastError = action)
                        }
                        broadcastSelfHealEvent(
                            distroId = def.id,
                            severity = "healing",
                            title = "GPU Sync Self-Healing",
                            message = "${effectivePipe.displayLabel} faulted during frame sync (code $exitCode after ${survivedMs}ms).",
                            actionTaken = action,
                            logTail = tailSnippet,
                            exitCode = exitCode
                        )
                        scrubHydrantLocks(def.id)
                        continue
                    } else {
                        val failedPipe = effectivePipe
                        val nextPipe = when (failedPipe) {
                            GpuPipe.TURNIP_ZINK -> if (caps.kgslRw) GpuPipe.FREEDRENO else GpuPipe.SOFTWARE
                            GpuPipe.FREEDRENO, GpuPipe.PANVK_ZINK -> if (caps.hasVirglServer) GpuPipe.VIRGL else GpuPipe.SOFTWARE
                            GpuPipe.VENUS_ZINK -> if (caps.hasVirglServer) GpuPipe.VIRGL else GpuPipe.SOFTWARE
                            GpuPipe.VIRGL, GpuPipe.SOFTWARE -> GpuPipe.SOFTWARE
                        }
                        val reason = "${failedPipe.displayLabel} exited rapidly (code $exitCode after ${survivedMs}ms)."
                        val action = "Automatically stepping down to ${nextPipe.displayLabel} and retrying boot..."
                        logLine("[LATCH:DEMOTE] $reason $action")
                        cfg = prefs.recordPipeDemotion(def.id, failedPipe, "$reason $action", def.defaultDe)
                        prefs.recordCrashTombstone(def.id, effectiveEngine, exitCode, tail.joinToString("\n"))

                        if (nextPipe.requiresVirglDaemon) {
                            val daemonOk = supervisor.ladderResolver.ensureVirglDaemonReady(
                                venusMode = (nextPipe == GpuPipe.VENUS_ZINK),
                                timeoutMs = 1500L,
                                onLog = ::logLine
                            )
                            effectivePipe = if (daemonOk) nextPipe else GpuPipe.SOFTWARE
                        } else {
                            supervisor.ladderResolver.stopVirglDaemon()
                            effectivePipe = nextPipe
                        }
                        rendererSummary = effectivePipe.displayLabel
                        node.rendererSummary = rendererSummary
                        broadcastSelfHealEvent(
                            distroId = def.id,
                            severity = "healing",
                            title = "GPU Pipeline Auto-Fallback",
                            message = reason,
                            actionTaken = "Automatically switching to ${effectivePipe.displayLabel} and restarting...",
                            logTail = tailSnippet,
                            exitCode = exitCode
                        )
                        scrubHydrantLocks(def.id)
                        continue
                    }
                }

                // 3. Already on Safe 2D Desktop & still exiting rapidly -> step down to WebView Floor GUI
                if (survivedMs <= SURVIVAL_WINDOW_MS && activeMode == LaunchMode.DESKTOP) {
                    val reason = "Desktop X11 floor exited rapidly (code $exitCode after ${survivedMs}ms)."
                    val action = "Activating Hardware WebView GUI Floor automatically so you still have a working session..."
                    logLine("[FLOOR:DEMOTE] $reason $action")
                    activeMode = LaunchMode.HEADLESS_WEB
                    cfg = prefs.updateDistroConfig(def.id, def.defaultDe) {
                        it.copy(
                            displayDriver = com.entropic.linux.data.DisplayDriver.WEBVIEW_FLOOR,
                            latchedDisplayDriver = com.entropic.linux.data.DisplayDriver.WEBVIEW_FLOOR,
                            lastError = "$reason $action"
                        )
                    }
                    prefs.recordCrashTombstone(def.id, effectiveEngine, exitCode, tail.joinToString("\n"))
                    broadcastSelfHealEvent(
                        distroId = def.id,
                        severity = "healing",
                        title = "Emergency GUI Floor Activated",
                        message = reason,
                        actionTaken = action,
                        logTail = tailSnippet,
                        exitCode = exitCode
                    )
                    scrubHydrantLocks(def.id)
                    continue
                }

                // 4. Exhausted all automatic rungs or late crash -> surface verbose recovery popup
                val fatalMsg = "${node.displayLabel} stopped unexpectedly (exit code $exitCode after ${survivedMs}ms)."
                prefs.updateDistroConfig(def.id, def.defaultDe) { it.copy(lastError = fatalMsg) }
                prefs.recordCrashTombstone(def.id, effectiveEngine, exitCode, tail.joinToString("\n"))
                broadcastSelfHealEvent(
                    distroId = def.id,
                    severity = "fatal",
                    title = "Desktop Session Interrupted (Code $exitCode)",
                    message = fatalMsg,
                    actionTaken = "All automatic fallback tiers were tried. Review the technical log below or retry in Safe 2D.",
                    logTail = tailSnippet,
                    exitCode = exitCode
                )
                break
            }

            handleNodeTerminated(node, myToken)
        }
    }

    private fun handleNodeTerminated(node: DistroNode, myToken: Long) {
        if (node.token.get() != myToken || node.shutdownRequested.get()) return
        synchronized(valveLock) {
            if (node.token.get() != myToken) return
            nodes.remove(node.distroId, node)
            activeDatumDrivers.remove(node.distroId)
            scrubHydrantLocks(node.distroId)
            xlorieBridge.cleanupHydrant(node.distroId, ::logLine)
            if (attachedDistroId == node.distroId) {
                unplugHosesLocked()
                attachedDistroId = null
            }
            if (nodes.isEmpty()) {
                finalizeServiceStoppedFromLocked()
            } else {
                // Same rule as shutdownNode: only genuinely-live nodes (RUNNING, or
                // BOOTING with an active sessionJob) keep the wake lock and global phase.
                val liveNode = nodes.values.firstOrNull { it.phase == PHASE_RUNNING }
                    ?: nodes.values.firstOrNull {
                        it.phase == PHASE_BOOTING && it.sessionJob?.isActive == true
                    }
                if (liveNode != null) {
                    acquireWakeLock()
                    writeGlobalPhase(liveNode.phase)
                } else {
                    releaseWakeLock()
                    writeGlobalPhase(PHASE_PAUSED)
                }
                val remainingId = nodes.keys.first()
                writeAllStateFiles()
                updateNotification(remainingId, buildCurrentNotifText())
                broadcastState(PHASE_STOPPED, node.distroId)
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

    private fun computeGlobalPhase(): String {
        val active = attachedDistroId?.let { nodes[it] }
        if (active != null) return active.phase
        return if (nodes.isNotEmpty()) PHASE_PAUSED else PHASE_STOPPED
    }

    private fun writeGlobalPhase(phase: String) {
        val f = File(EntropicContracts.entropicRuntimeDir(this), EntropicContracts.FILE_SESSION_PHASE)
        EntropicContracts.writeTextAtomic(f, "$phase\n")
    }

    private fun broadcastState(phase: String, distroId: String) {
        sendBroadcast(
            Intent(EntropicContracts.ACTION_SESSION_STATE_CHANGED)
                .setPackage(packageName)
                .putExtra(EntropicContracts.EXTRA_SESSION_PHASE, phase)
                .putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
        )
        EntropicUiCompanion.notifyProviderChanged(this)
    }

    private fun broadcastSelfHealEvent(
        distroId: String,
        severity: String,
        title: String,
        message: String,
        actionTaken: String,
        logTail: String,
        exitCode: Int
    ) {
        sendBroadcast(
            Intent(EntropicContracts.ACTION_SELF_HEAL_EVENT)
                .setPackage(packageName)
                .putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
                .putExtra(EntropicContracts.EXTRA_HEAL_SEVERITY, severity)
                .putExtra(EntropicContracts.EXTRA_HEAL_TITLE, title)
                .putExtra(EntropicContracts.EXTRA_HEAL_MESSAGE, message)
                .putExtra(EntropicContracts.EXTRA_HEAL_ACTION, actionTaken)
                .putExtra(EntropicContracts.EXTRA_HEAL_LOG_TAIL, logTail)
                .putExtra(EntropicContracts.EXTRA_HEAL_EXIT_CODE, exitCode)
        )
    }

    private fun buildCurrentNotifText(): String {
        val suspendedCount = nodes.values.count { it.phase == PHASE_PAUSED && it.distroId != attachedDistroId }
        val active = attachedDistroId?.let { nodes[it] }
        if (active == null) {
            val totalSuspended = nodes.values.count { it.phase == PHASE_PAUSED }
            return if (totalSuspended > 0) "$totalSuspended suspended system(s) • 0% CPU" else "Ready"
        }
        if (active.phase == PHASE_PAUSED) return "Paused • Memory preserved • 0% CPU"
        if (active.phase == PHASE_STOPPING) return "Shutting down safely..."
        val modeLabel = when {
            active.launchMode == LaunchMode.HEADLESS_WEB -> "Browser Mode"
            active.launchMode == LaunchMode.OFFLOAD -> "Remote Link"
            active.lowSpec720p -> "2D 720p"
            else -> active.pipe.displayLabel
        }
        val suspSuffix = if (suspendedCount > 0) " • +$suspendedCount suspended" else ""
        return "$modeLabel • Video HW: ${if (active.vaapiOn) "On" else "Off"}$suspSuffix"
    }

    private fun writeAllStateFiles() {
        writeCurrentSessionJson()
        writeNodesStateJson()
    }

    private fun atomicWriteJson(file: File, payload: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp.${android.os.Process.myPid()}")
            tmp.writeText(payload)
            if (!tmp.renameTo(file)) {
                file.writeText(payload)
                tmp.delete()
            }
        }
    }

    private fun ensureTelemetryLoopLocked() {
        if (telemetryJob?.isActive == true) return
        telemetryJob = serviceScope.launch {
            var tick = 0
            while (nodes.isNotEmpty()) {
                pollGuestPowerRequests()
                updateAllVramLedgersHostPressure()
                if (tick % 2 == 0) {
                    refreshAllNodeResourcesOnce()
                    writeNodesStateJson()
                }
                if (tick % 30 == 0) {
                    renewWakeLockIfActive()
                }
                tick++
                delay(2_000L)
            }
        }
    }

    private fun readProcessShadowPssBytes(pid: Int): Long {
        if (pid <= 1) return 0L
        return runCatching {
            val rollup = File("/proc/$pid/smaps_rollup")
            if (!rollup.isFile) return@runCatching 0L
            var pssKb = 0L
            var dirtyKb = 0L
            rollup.forEachLine { line ->
                when {
                    line.startsWith("Pss:") -> {
                        pssKb = line.substringAfter(':').trim().substringBefore(' ').toLongOrNull() ?: 0L
                    }
                    line.startsWith("Private_Dirty:") -> {
                        dirtyKb = line.substringAfter(':').trim().substringBefore(' ').toLongOrNull() ?: 0L
                    }
                }
            }
            (if (pssKb > 0L) pssKb else dirtyKb) * 1024L
        }.getOrDefault(0L)
    }

    private fun readHostVirglShadowBytes(): Long {
        var total = 0L
        val myPid = android.os.Process.myPid()
        runCatching {
            val kids = collectDescendantPids(myPid, excludeDefunct = true)
            for (pid in kids) {
                val cmdline = runCatching { File("/proc/$pid/cmdline").readText() }.getOrNull().orEmpty()
                if (cmdline.contains("virgl_test_server") || cmdline.contains("libvirgl_test_server")) {
                    total += readProcessShadowPssBytes(pid)
                }
            }
        }
        return total
    }

    private fun updateAllVramLedgersHostPressure() {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val availBytes = memInfo.availMem.coerceAtLeast(0L)
        val pressure = when {
            memInfo.lowMemory || availBytes < 900L * 1024L * 1024L -> 2
            availBytes < 1800L * 1024L * 1024L -> 1
            else -> 0
        }
        val dynamicBudget = (availBytes - 1024L * 1024L * 1024L).coerceAtLeast(64L * 1024L * 1024L)
        val virglShadowBytes = readHostVirglShadowBytes()
        for (node in nodes.values.toList()) {
            if (node.phase == PHASE_RUNNING) {
                val shadowForNode = if (node.pipe.requiresVirglDaemon) virglShadowBytes else 0L
                updateNodeVramLedgerPressure(node.runtimeDir, pressure, dynamicBudget, shadowForNode)
            }
        }
    }

    private fun updateNodeVramLedgerPressure(
        runtimeDir: File,
        pressureLevel: Int,
        dynamicBudgetBytes: Long,
        shadowBytes: Long
    ) {
        val ledger = File(runtimeDir, "vram_ledger.shm")
        if (!ledger.isFile || ledger.length() < 64L) return
        runCatching {
            java.io.RandomAccessFile(ledger, "rw").use { raf ->
                val hdr = ByteArray(4)
                raf.seek(0)
                if (raf.read(hdr) != 4) return@use
                val magic = java.nio.ByteBuffer.wrap(hdr).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(0)
                if (magic != 0x45565231) return@use
                // Write ONLY host-owned slices (offset 4: pressure_level, offset 32: host_shadow_bytes,
                // offset 40: host_dynamic_budget) — never overwrite guest atomic counters at offsets 16..31.
                val pBuf = java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .putInt(pressureLevel).array()
                raf.seek(4)
                raf.write(pBuf)
                if (shadowBytes >= 0L) {
                    val sBuf = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .putLong(shadowBytes)
                        .putLong(dynamicBudgetBytes.coerceAtLeast(0L))
                        .array()
                    raf.seek(32)
                    raf.write(sBuf)
                } else {
                    val dBuf = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .putLong(dynamicBudgetBytes.coerceAtLeast(0L))
                        .array()
                    raf.seek(40)
                    raf.write(dBuf)
                }
            }
        }
    }

    private fun pollGuestPowerRequests() {
        val snapshot = nodes.values.toList()
        for (node in snapshot) {
            if (node.shutdownRequested.get()) continue
            val reqFile = File(node.runtimeDir, "host-power.req")
            if (!reqFile.isFile) continue
            val cmd = runCatching { reqFile.readText().trim().lowercase() }.getOrNull().orEmpty()
            runCatching { reqFile.delete() }
            when (cmd) {
                "poweroff", "halt", "shutdown" -> {
                    logLine("[POWER] Guest '${node.distroId}' requested '$cmd' via systemd shadow -> shutting down hydrant.")
                    shutdownNode(node.distroId)
                }
                "reboot" -> {
                    logLine("[POWER] Guest '${node.distroId}' requested reboot via systemd shadow -> graceful stop, then relaunch.")
                    shutdownNode(node.distroId)
                    // R14 (audit M-9/KR-11): 'reboot' was implemented as a plain shutdown
                    // (systemctl reboot inside the guest silently became stop-forever).
                    // Relaunch the same hydrant in its previous launch mode once the
                    // graceful stop job completes. Serialized on the FIFO valve lane.
                    val mode = node.launchMode
                    val stopJob = node.shutdownJob
                    valveScope.launch {
                        stopJob?.join()
                        if (nodes[node.distroId] == null) {
                            openValveAndAttach(node.distroId, safeGraphics = false, forceProot = false, modeOverride = mode)
                        }
                    }
                }
                "suspend", "hibernate", "hybrid-sleep", "suspend-then-hibernate" -> {
                    logLine("[POWER] Guest '${node.distroId}' requested '$cmd' via systemd shadow -> closing valve & suspending hydrant.")
                    closeValveAndSuspend(node.distroId, keepAttachedSlot = false, explicit = true)
                }
            }

            val openReqFile = File(node.runtimeDir, "android-open.req")
            if (openReqFile.isFile) {
                val targetPkg = runCatching { openReqFile.readText().trim() }.getOrNull().orEmpty()
                runCatching { openReqFile.delete() }
                if (targetPkg.isNotBlank()) {
                    logLine("[NOTIFY] Guest '${node.distroId}' requested opening Android package '$targetPkg'.")
                    // R8-3: this loop runs in the background :session service — a bare
                    // startActivity here is a background-activity launch that Android 10+
                    // silently drops whenever no Entropic activity is visible (the same
                    // restriction HostRadioBridge's proxy exists for). Proxy the launch to
                    // the foreground :display process over the ACTION_OPEN_HOST_SETTINGS
                    // channel instead; report honestly when no display is up to launch it.
                    if (!HostRadioBridge.proxyOpenAndroidApp(this, targetPkg)) {
                        logLine("[NOTIFY] Cannot open '$targetPkg' from background — no foreground Entropic display (Android background-activity restriction). Open the desktop first, then retry.")
                    }
                }
            }
        }
    }

    private fun refreshAllNodeResourcesOnce() {
        val snapshot = nodes.values.toList()
        if (snapshot.isEmpty()) return
        val childrenMap = HashMap<Int, MutableList<Int>>()
        val livePids = HashSet<Int>()
        val rssPagesMap = HashMap<Int, Long>()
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
                val state = tailParts.getOrNull(0) ?: ""
                val ppid = tailParts.getOrNull(1)?.toIntOrNull() ?: return@forEach
                childrenMap.getOrPut(ppid) { mutableListOf() }.add(pid)
                if (state != "Z" && state != "X") {
                    livePids.add(pid)
                    val rssPages = tailParts.getOrNull(21)?.toLongOrNull() ?: 0L
                    if (rssPages > 0L) rssPagesMap[pid] = rssPages
                }
            }
        }
        val pageSizeBytes = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(4096L).coerceAtLeast(4096L)
        for (node in snapshot) {
            val rootPid = node.process?.let { extractProcessPid(it) }
            if (rootPid == null || rootPid <= 1) {
                node.cachedPidCount = 0
                node.cachedRssMb = 0L
                continue
            }
            val visited = HashSet<Int>()
            val queue = ArrayDeque<Int>()
            visited.add(rootPid)
            queue.addLast(rootPid)
            var count = if (rootPid in livePids) 1 else 0
            var rssPagesTotal = rssPagesMap[rootPid] ?: 0L
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                val kids = childrenMap[cur] ?: continue
                for (k in kids) {
                    if (visited.add(k)) {
                        if (k in livePids) {
                            count++
                            rssPagesTotal += rssPagesMap[k] ?: 0L
                        }
                        queue.addLast(k)
                    }
                }
            }
            node.cachedPidCount = count
            node.cachedRssMb = (rssPagesTotal * pageSizeBytes) / (1024L * 1024L)
        }
    }

    private fun writeCurrentSessionJson() {
        val active = attachedDistroId?.let { nodes[it] } ?: nodes.values.firstOrNull()
        val file = File(EntropicContracts.entropicRuntimeDir(this), ACTIVE_STATE_FILE)
        if (active == null) {
            runCatching { file.delete() }
            return
        }
        val json = JSONObject().apply {
            put("distro_id", active.distroId)
            put("distro_name", active.displayLabel)
            put("display", ":${active.displayNum}")
            put("pipe", active.pipe.wireValue)
            put("renderer", active.rendererSummary)
            put("launch_mode", active.launchMode.wireValue)
            put("engine", active.engine.wireValue)
            put("vaapi_on", active.vaapiOn)
            put("low_spec_720p", active.lowSpec720p)
            put("session_phase", active.phase)
            put("suspended_count", nodes.values.count { it.phase == PHASE_PAUSED && it.distroId != active.distroId })
            put("updated_ms", System.currentTimeMillis())
        }
        atomicWriteJson(file, json.toString(2))
    }

    private fun writeNodesStateJson() {
        val file = File(EntropicContracts.entropicRuntimeDir(this), EntropicContracts.FILE_NODES_STATE)
        val arr = JSONArray()
        nodes.values.sortedByDescending { it.lastActiveMs }.forEach { n ->
            arr.put(JSONObject().apply {
                put("distro_id", n.distroId)
                put("distro_name", n.displayLabel)
                put("phase", n.phase)
                put("attached", n.distroId == attachedDistroId)
                put("display", ":${n.displayNum}")
                put("pipe", n.pipe.wireValue)
                put("renderer", n.rendererSummary)
                put("launch_mode", n.launchMode.wireValue)
                put("pid_count", n.cachedPidCount)
                put("rss_mb", n.cachedRssMb)
                put("last_active_ms", n.lastActiveMs)
            })
        }
        val root = JSONObject().apply {
            put("attached_distro_id", attachedDistroId.orEmpty())
            put("nodes", arr)
            put("updated_ms", System.currentTimeMillis())
        }
        atomicWriteJson(file, root.toString(2))
        if (nodes.isNotEmpty() && telemetryJob?.isActive != true) {
            ensureTelemetryLoopLocked()
        }
    }

    private fun clearActiveSessionState() {
        runCatching { File(EntropicContracts.entropicRuntimeDir(this), ACTIVE_STATE_FILE).delete() }
    }

    private fun scrubHydrantLocks(distroId: String) {
        val tmp = EntropicContracts.nodeTmpDir(this, distroId)
        val rt = EntropicContracts.nodeRuntimeDir(this, distroId)
        val shm = EntropicContracts.nodeShmDir(this, distroId)
        val dispNum = EntropicContracts.displaySlotFor(this, distroId)
        runCatching { File(tmp, ".X$dispNum-lock").delete() }
        runCatching { File(File(tmp, ".X11-unix"), "X$dispNum").delete() }
        runCatching { File(rt, EntropicContracts.FILE_SESSION_PIDS).delete() }
        runCatching { File(rt, EntropicContracts.FILE_SHUTDOWN_FLAG).delete() }
        runCatching { File(rt, EntropicContracts.FILE_WEB_AUTH_TOKEN).delete() }
        runCatching { File(rt, XlorieBridge.STATE_HDR_FILE_NAME).delete() }
        runCatching { File(rt, XlorieBridge.DMABUF_SOCKET_FILE_NAME).delete() }
        runCatching { File(rt, "wayland-0").delete() }
        runCatching { File(rt, "host-power.req").delete() }
        runCatching { File(rt, "vram_ledger.shm").delete() }
        runCatching { EntropicContracts.deleteTreeSafely(File(rt, "driconf"), filesDir) }
        runCatching { EntropicContracts.deleteTreeSafely(File(rt, "vk_layers"), filesDir) }
        runCatching { EntropicContracts.deleteTreeSafely(File(rt, ".presentd-build.lock"), filesDir) }
        runCatching { EntropicContracts.deleteTreeSafely(File(rt, ".shm-build.lock"), filesDir) }
        runCatching { EntropicContracts.deleteTreeSafely(File(rt, ".v4l2-build.lock"), filesDir) }
        runCatching { File(shm, ".entropic_sysv_v2").delete() }
        runCatching { File(shm, ".entropic_sysv_v3").delete() }
        runCatching { shm.listFiles()?.forEach { if (it.name.startsWith("entropic_seg_")) it.delete() } }
    }

    private fun buildNotification(distroId: String, detail: String): Notification {
        val label = resolveDisplayLabel(distroId)
        val activeNode = nodes[distroId]
        val openDesktopIntent = Intent(this, DesktopActivity::class.java).apply {
            putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
            activeNode?.launchMode?.let { putExtra(EXTRA_LAUNCH_MODE, it.wireValue) }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val contentPending = PendingIntent.getActivity(
            this, 10, openDesktopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isPaused = (activeNode?.phase == PHASE_PAUSED)
        val toggleIntent = Intent(this, EntropicSessionService::class.java).apply {
            action = if (isPaused) EntropicContracts.ACTION_RESUME_SESSION else EntropicContracts.ACTION_PAUSE_SESSION
            putExtra(EntropicContracts.EXTRA_DISTRO_ID, distroId)
        }
        val togglePending = PendingIntent.getService(
            this, if (isPaused) 13 else 12, toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val shutdownIntent = Intent(this, EntropicSessionService::class.java).apply {
            action = EntropicContracts.ACTION_SHUTDOWN_ALL
        }
        val shutdownPending = PendingIntent.getService(
            this, 11, shutdownIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (nodes.size > 1) {
            "Entropic Linux • $label (${nodes.size} nodes)"
        } else {
            "Entropic Linux • $label"
        }

        val builder = NotificationCompat.Builder(this, EntropicContracts.CHANNEL_SESSION)
            .setSmallIcon(R.drawable.ic_distro_devuan)
            .setContentTitle(title)
            .setContentText(detail)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(contentPending)
            .addAction(0, if (isPaused) "Continue" else "Suspend", togglePending)
            .addAction(0, if (nodes.size > 1) "Stop All" else "Shutdown", shutdownPending)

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
        synchronized(wakeLockLock) {
            val existing = wakeLock
            if (existing != null) {
                // Non-reference-counted WakeLock: calling acquire(timeout) extends the expiry window cleanly.
                runCatching {
                    existing.acquire(WAKE_LOCK_TIMEOUT_MS)
                    wakeLockAcquiredAtMs = System.currentTimeMillis()
                }
                return
            }
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EntropicLinux:SessionLock").apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
            wakeLockAcquiredAtMs = System.currentTimeMillis()
        }
    }

    private fun renewWakeLockIfActive() {
        // Genuinely-live predicate (close to, but deliberately NOT identical to, the
        // termination branches): RUNNING always counts; BOOTING counts only while its
        // sessionJob is alive — PLUS while the job is not yet assigned, which covers the
        // short pre-launch window between node insertion and launchHydrantNode's job
        // assignment (the termination branches see no such window: they run after the
        // node is fully torn down). A zombie BOOTING node — sessionJob completed after an
        // exception escaped the coroutine — previously kept this renew path re-acquiring
        // the partial wake lock (and the telemetry loop) forever: silent battery drain.
        val hasActiveSession = nodes.values.any {
            !it.shutdownRequested.get() && (
                it.phase == PHASE_RUNNING ||
                    (it.phase == PHASE_BOOTING && (it.sessionJob == null || it.sessionJob?.isActive == true))
                )
        }
        if (!hasActiveSession) {
            releaseWakeLock()
            return
        }
        val now = System.currentTimeMillis()
        val needsRenew = synchronized(wakeLockLock) {
            val wl = wakeLock
            wl == null || !wl.isHeld || (now - wakeLockAcquiredAtMs) >= WAKE_LOCK_RENEW_INTERVAL_MS
        }
        if (needsRenew) {
            acquireWakeLock()
            logLine("[SESSION] Renewed partial wake lock for active Linux hydrant session.")
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockLock) {
            runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
            wakeLock = null
            wakeLockAcquiredAtMs = 0L
        }
    }

    private fun killProcessTreeForcibly(proc: Process, node: DistroNode) {
        val prootPid = extractProcessPid(proc)
        val myPid = android.os.Process.myPid()
        val remaining = LinkedHashSet<Int>()
        // R14 (audit F-8/KR-2): hydrant-screened file pids (see isLikelyHydrantGuestPid).
        remaining.addAll(readGuestPidFile(node.runtimeDir).filter { isLikelyHydrantGuestPid(it, node) })
        remaining.addAll(collectDescendantPids(prootPid))
        remaining.remove(myPid)
        remaining.forEach { pid -> sendPosixSignal(pid, OsConstants.SIGKILL) }
        if (prootPid != null && prootPid > 1 && prootPid != myPid) {
            sendPosixSignal(prootPid, OsConstants.SIGKILL)
        }
        runCatching { proc.destroyForcibly() }
        runCatching { proc.inputStream.close() }
        runCatching { proc.outputStream.close() }
        runCatching { proc.errorStream.close() }
    }

    private fun extractProcessPid(proc: Process): Int? = runCatching {
        // Android's java.lang.Process never gained the OpenJDK 9+ pid() getter — it is NOT
        // public API even at SDK 36 (nor is java.lang.ProcessHandle shipped), so reflecting
        // into ART-internal ProcessImpl.pid is the only way to learn a child's pid. Hidden-API
        // policy may block it — fail soft to null (callers already handle a null pid).
        val f = proc.javaClass.getDeclaredField("pid")
        f.isAccessible = true
        val p = f.getInt(proc)
        if (p > 1) p else null
    }.getOrNull()

    private fun readGuestPidFile(runtimeDir: File): Set<Int> {
        val f = File(runtimeDir, EntropicContracts.FILE_SESSION_PIDS)
        if (!f.isFile) return emptySet()
        val out = LinkedHashSet<Int>()
        runCatching {
            f.readLines().forEach { line ->
                val pid = line.trim().toIntOrNull()
                if (pid != null && pid > 1) out += pid
            }
        }
        // R9-11: the pid file accumulates pids of guest processes that already exited;
        // a recycled pid can belong to an unrelated same-UID Android process. Every
        // consumer of this set sends a signal (SIGSTOP/SIGTERM/SIGCONT/SIGKILL), so the
        // identity screen the wake path already applied downstream is enforced HERE —
        // one guard for the freeze, graceful-stop and forcible-kill paths alike. Live
        // guest processes pass it (our UID, non-app cmdline); dead pids and pids
        // recycled into our own app processes do not.
        return out.filterTo(LinkedHashSet()) { isLikelyGuestPid(it) }
    }

    private fun collectDescendantPids(rootPid: Int?, excludeDefunct: Boolean = false): Set<Int> {
        if (rootPid == null || rootPid <= 1) return emptySet()
        val childrenMap = HashMap<Int, MutableList<Int>>()
        val livePids = HashSet<Int>()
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
                val state = tailParts.getOrNull(0) ?: ""
                val ppid = tailParts.getOrNull(1)?.toIntOrNull() ?: return@forEach
                childrenMap.getOrPut(ppid) { mutableListOf() }.add(pid)
                if (!excludeDefunct || (state != "Z" && state != "X")) {
                    livePids.add(pid)
                }
            }
        }
        val result = LinkedHashSet<Int>()
        val visited = HashSet<Int>()
        val queue = ArrayDeque<Int>()
        visited.add(rootPid)
        queue.addLast(rootPid)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            val kids = childrenMap[cur] ?: continue
            for (k in kids) {
                if (visited.add(k)) {
                    if (!excludeDefunct || k in livePids) {
                        result.add(k)
                    }
                    queue.addLast(k)
                }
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

    private fun teardownNodeProcessOnly(node: DistroNode) {
        node.token.incrementAndGet()
        node.sessionJob?.cancel()
        node.sessionJob = null
        val p = node.process
        node.process = null
        node.pausedPids = emptySet()
        if (p != null && p.isAlive) {
            runCatching { p.destroy() }
            val deadline = System.currentTimeMillis() + 600L
            while (p.isAlive && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(50L) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
            }
            if (p.isAlive) {
                // SIGKILL of the wrapper alone leaves the guest tree (Xvfb, dbus, WMs, apps)
                // reparented and running headless forever — always take the whole tree down.
                killProcessTreeForcibly(p, node)
            } else {
                // Wrapper exited on SIGTERM, but guest children that outlived the tracer are
                // reparented orphans now: sweep everything the node recorded.
                sweepOrphanedGuestProcesses(node.runtimeDir)
            }
        }
    }

    /**
     * Guest leaf processes (Xvfb, dbus-daemon, presentd, WMs, user apps) survive the death
     * of their PRoot wrapper because the kernel reparents them instead of killing them.
     * Kill anything the node recorded in session.pids — each pid is identity-checked first
     * (same app UID and not one of our own app processes) so a recycled PID is never
     * signaled.
     */
    private fun sweepOrphanedGuestProcesses(runtimeDir: File) {
        val candidates = readGuestPidFile(runtimeDir)
        for (pid in candidates) {
            // Same managed-vs-orphan discriminator as the restart sweep: a recorded pid
            // that died and was recycled into a sibling distro's live tree (or any live
            // supervised child) must never be killed; only init-reparented true orphans go.
            if (isLikelyGuestPid(pid) && !isDescendantOfOurApp(pid)) {
                if (sendPosixSignal(pid, OsConstants.SIGKILL)) {
                    logLine("[SESSION] Swept orphaned guest pid $pid after wrapper teardown.")
                }
            }
        }
    }

    /**
     * OOM-kill reconciliation for the STICKY restart path: the previous :session instance's
     * whole guest tree survived its death (reparented orphans still owned by our UID). Sweep
     * every pid recorded in any node's session.pids plus any same-UID non-app process, then
     * scrub the stale hydrant locks so the next cold boot does not collide with ghost X
     * sockets on the same DISPLAY slot.
     */
    private fun sweepOrphanedGuestTreesOnRestart() {
        if (nodes.isNotEmpty()) return
        val myPid = android.os.Process.myPid()
        val candidates = LinkedHashSet<Int>()
        val nodeDirs = runCatching {
            File(filesDir, "nodes").listFiles { f -> f.isDirectory }?.toList()
        }.getOrNull().orEmpty()
        for (d in nodeDirs) {
            val runtimeDir = File(File(d, "tmp"), EntropicContracts.REL_ENTROPIC_TMP)
            candidates.addAll(readGuestPidFile(runtimeDir))
        }
        runCatching {
            File("/proc").listFiles()?.forEach { entry ->
                val name = entry.name
                if (name.isEmpty() || !name.all { it.isDigit() }) return@forEach
                val pid = name.toIntOrNull() ?: return@forEach
                if (pid > 1 && pid != myPid) {
                    if (isLikelyGuestPid(pid)) candidates += pid
                }
            }
        }
        var swept = 0
        for (pid in candidates) {
            // Managed-vs-orphan discriminator: a process still DESCENDS from one of our
            // live package-named processes (main process running an in-flight deploy's
            // proot+dpkg, :display, or a sibling distro's proot under :session) — it is
            // being managed RIGHT NOW and must never be swept. A TRUE orphan (its proot
            // wrapper died) has been reparented to init: the whole PPid chain contains
            // no live package-named process, so only those are killed.
            if (isLikelyGuestPid(pid) && !isDescendantOfOurApp(pid) &&
                sendPosixSignal(pid, OsConstants.SIGKILL)
            ) swept++
        }
        for (d in nodeDirs) {
            // Only scrub node dirs that HAD a session.pids file: a never-run distro has
            // no locks to scrub, and a distro mid-deploy from the main process is having
            // its node runtime files (display.env/ledger/driconf) written right now —
            // deleting those under the writer corrupts the deploy.
            val runtimeDir = File(File(d, "tmp"), EntropicContracts.REL_ENTROPIC_TMP)
            if (File(runtimeDir, EntropicContracts.FILE_SESSION_PIDS).isFile) {
                scrubHydrantLocks(d.name)
            }
        }
        if (swept > 0) {
            logLine("[SESSION] OOM-restart reconciliation: swept $swept orphaned guest process(es) left by the previous instance.")
        }
    }

    /**
     * True when [pid]'s PPid ancestor chain (up to init) contains any live process of ours
     * whose cmdline starts with the package name (main/:session/:display/...). Such a
     * process is being supervised by a live component (in-flight deploy command, sibling
     * distro's tree) — NOT an orphan to sweep.
     */
    private fun isDescendantOfOurApp(pid: Int): Boolean {
        var cur = pid
        var hops = 0
        while (cur > 1 && hops < 128) {
            val ppid = runCatching {
                File("/proc/$cur/status").readLines()
                    .firstOrNull { it.startsWith("PPid:") }
                    ?.substringAfter("PPid:")
                    ?.trim()
                    ?.toIntOrNull()
            }.getOrNull() ?: return false
            if (ppid != null && ppid > 1) {
                val cmd = runCatching {
                    File("/proc/$ppid/cmdline").readText().replace('\u0000', ' ').trim()
                }.getOrNull().orEmpty()
                // Boundary-exact match: "com.entropic.linux" or "com.entropic.linux:session"
                // style process names — a same-prefix foreign package must not count (it
                // only ever over-protected orphans from sweeping, but keep it unambiguous).
                if (cmd == packageName || cmd.startsWith("$packageName:")) return true
                cur = ppid
            } else {
                return false
            }
            hops++
        }
        return false
    }

    /** Ownership check for a pid before signaling it: our UID, not one of our app processes. */
    /**
     * R14 (audit F-8/KR-2): the uid+cmdline screen above cannot tell two sibling
     * hydrants apart — every guest process shares our UID and a non-app cmdline — so a
     * pid that died inside distro A and was recycled by distro B's live tree was still
     * on A's stale pid-file list, and A's shutdown/suspend then TERM/STOP/KILL-ed B's
     * processes. Bind file-derived pids to THIS hydrant before signaling them:
     * (1) the pid's environ still carries this node's unique DISPLAY slot, or
     * (2) its working directory resolves under this node's runtime dir / rootfs
     *     (proot keeps guest cwd inside the bound tree).
     * Fails CLOSED — an unreadable pid is skipped (the descendant sweep still reaps
     * the real tree); never signal across hydrants on a guess.
     */
    private fun isLikelyHydrantGuestPid(pid: Int, node: DistroNode): Boolean {
        if (!isLikelyGuestPid(pid)) return false
        runCatching {
            val env = File("/proc/$pid/environ").readBytes().toString(Charsets.ISO_8859_1)
            if (env.contains("DISPLAY=:${node.displayNum}\u0000")) return true
        }
        return runCatching {
            val cwd = File("/proc/$pid/cwd").canonicalPath
            val rt = node.runtimeDir.canonicalPath
            if (cwd == rt || cwd.startsWith("$rt/")) return@runCatching true
            val base = EntropicContracts.distroBaseDir(this, node.distroId).canonicalPath
            cwd == base || cwd.startsWith("$base/")
        }.getOrDefault(false)
    }

    private fun isLikelyGuestPid(pid: Int): Boolean {
        if (pid <= 1 || pid == android.os.Process.myPid()) return false
        return runCatching {
            val st = Os.stat("/proc/$pid")
            if (st.st_uid != android.os.Process.myUid()) return@runCatching false
            val cmd = File("/proc/$pid/cmdline").readText().replace('\u0000', ' ').trim()
            // App processes (main, :session, :display, sandboxed) run under the package
            // name as their cmdline nice-name; guest processes never do.
            cmd.isNotEmpty() && !cmd.startsWith(packageName)
        }.getOrDefault(false)
    }

    override fun onDestroy() {
        telemetryJob?.cancel()
        telemetryJob = null
        nodes.values.forEach { node ->
            node.shutdownJob?.cancel()
            node.shutdownRequested.set(false)
            teardownNodeProcessOnly(node)
        }
        nodes.clear()
        unplugHosesLocked()
        attachedDistroId = null
        clearActiveSessionState()
        writeNodesStateJson()
        releaseWakeLock()
        closeSessionLog()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        val activeDatumDrivers = ConcurrentHashMap<String, com.entropic.linux.data.DisplayDriver>()
        const val EXTRA_LAUNCH_MODE = "com.entropic.linux.LAUNCH_MODE"
        const val EXTRA_EXPLICIT_SUSPEND = "com.entropic.linux.EXPLICIT_SUSPEND"
        const val ACTIVE_STATE_FILE = "active_session.json"
        const val PHASE_STOPPED = "STOPPED"
        const val PHASE_BOOTING = "BOOTING"
        const val PHASE_RUNNING = "RUNNING"
        const val PHASE_PAUSED = "PAUSED"
        const val PHASE_STOPPING = "STOPPING"
        private const val SURVIVAL_WINDOW_MS = 15_000L
        private const val GRACEFUL_WAIT_MS = 2_000L
        private const val WAKE_LOCK_TIMEOUT_MS = 6L * 60L * 60L * 1000L
        private const val WAKE_LOCK_RENEW_INTERVAL_MS = 4L * 60L * 60L * 1000L
        private const val MIN_AVAIL_RAM_MB = 650L
        private const val MAX_PHANTOM_SAFE_CHILDREN = 24
        private const val MAX_UNRESTRICTED_CHILDREN = 96
        private const val SIGURG_BALLOON = 23
    }
}
