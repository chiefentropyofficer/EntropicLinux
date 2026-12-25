package com.entropic.linux.runtime

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.entropic.linux.EntropicContracts
import com.entropic.linux.conduit.ConduitAdapterStore
import com.entropic.linux.data.DesktopFlavor
import com.entropic.linux.data.DisplayDriver
import com.entropic.linux.data.DistroCatalog
import com.entropic.linux.data.GpuPipe
import com.entropic.linux.data.GuiTier
import com.entropic.linux.data.PrefsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicLong

data class LiveHydrantSnapshot(
    val distroId: String,
    val distroName: String,
    val phase: String,
    val attached: Boolean,
    val display: String,
    val renderer: String,
    val pidCount: Int = 0,
    val rssMb: Long = 0L
)

data class DistroUiStatus(
    val distroId: String,
    val installed: Boolean,
    val deploying: Boolean,
    val uninstalling: Boolean,
    val liveHydrant: LiveHydrantSnapshot?,
    val adapterPct: Int?,
    val adapterHasGlovebox: Boolean,
    val adapterOrigin: String,
    val guiTier: GuiTier,
    val deFlavor: DesktopFlavor,
    val activePipe: GpuPipe,
    val displayDriver: DisplayDriver,
    val customLabel: String,
    val lastError: String
) {
    val isRunning: Boolean
        get() = liveHydrant != null && liveHydrant.phase != EntropicSessionService.PHASE_PAUSED &&
            liveHydrant.phase != EntropicSessionService.PHASE_STOPPED

    val isSuspended: Boolean
        get() = liveHydrant != null && liveHydrant.phase == EntropicSessionService.PHASE_PAUSED

    val isLive: Boolean
        get() = liveHydrant != null && liveHydrant.phase != EntropicSessionService.PHASE_STOPPED
}

data class AppUiSnapshot(
    val revision: Long = 0L,
    val sessionLive: Boolean = false,
    val sessionPhase: String = EntropicSessionService.PHASE_STOPPED,
    val phantomUnlocked: Boolean = false,
    val activeDistroId: String = "devuan_excalibur",
    val liveHydrants: List<LiveHydrantSnapshot> = emptyList(),
    val distros: Map<String, DistroUiStatus> = emptyMap(),
    val deployingId: String? = null,
    val uninstallingIds: Set<String> = emptySet(),
    val hasMasterBlueprint: Boolean = false
) {
    val installedIds: Set<String>
        get() = distros.values.filter { it.installed }.map { it.distroId }.toSet()

    val runningIds: Set<String>
        get() = distros.values.filter { it.isLive }.map { it.distroId }.toSet()

    fun contentEquals(other: AppUiSnapshot): Boolean =
        sessionLive == other.sessionLive &&
            sessionPhase == other.sessionPhase &&
            phantomUnlocked == other.phantomUnlocked &&
            activeDistroId == other.activeDistroId &&
            liveHydrants == other.liveHydrants &&
            distros == other.distros &&
            deployingId == other.deployingId &&
            uninstallingIds == other.uninstallingIds &&
            hasMasterBlueprint == other.hasMasterBlueprint
}

/**
 * Reactive single source of truth for all distro install/deploy/uninstall/live/suspended state.
 * Keeps LandingActivity and ConsoleActivity continuously synchronized with disk, PrefsStore,
 * RootfsManager, and the cross-process :session service without navigating away to refresh.
 */
object DistroStateHub {

    private val revGen = AtomicLong(0L)
    private val _state = MutableStateFlow(AppUiSnapshot())
    val state: StateFlow<AppUiSnapshot> = _state.asStateFlow()

    @Volatile
    private var activeDeployingId: String? = null

    private val activeUninstallingLock = Any()
    private val activeUninstalling = LinkedHashSet<String>()

    fun isUninstalling(distroId: String): Boolean = synchronized(activeUninstallingLock) {
        distroId in activeUninstalling
    }

    fun markDeploying(context: Context, distroId: String, active: Boolean) {
        activeDeployingId = if (active) distroId else if (activeDeployingId == distroId) null else activeDeployingId
        refreshNow(context.applicationContext)
    }

    fun markUninstalling(context: Context, distroId: String, active: Boolean) {
        synchronized(activeUninstallingLock) {
            if (active) activeUninstalling += distroId else activeUninstalling -= distroId
        }
        refreshNow(context.applicationContext)
    }

    fun refreshNow(context: Context): AppUiSnapshot {
        val appCtx = context.applicationContext
        val prefs = PrefsStore(appCtx)
        val catalog = DistroCatalog(appCtx)
        val global = prefs.getGlobalSettings()

        val sessionLive = EntropicContracts.isSessionLive(appCtx)
        if (!sessionLive) {
            val rtDir = EntropicContracts.entropicRuntimeDir(appCtx)
            val phaseFile = File(rtDir, EntropicContracts.FILE_SESSION_PHASE)
            // Guard against boot-window race: if Launch just wrote BOOTING within 3.5s while
            // :session process is still spinning up, never clobber the state files mid-boot.
            val phaseAgeMs = if (phaseFile.isFile) (System.currentTimeMillis() - phaseFile.lastModified()) else Long.MAX_VALUE
            val currentPhaseRaw = if (phaseFile.isFile) runCatching { phaseFile.readText().trim().uppercase() }.getOrDefault("") else ""
            val inBootGrace = currentPhaseRaw == EntropicSessionService.PHASE_BOOTING && phaseAgeMs in 0L..3_500L
            if (!inBootGrace) {
                runCatching { File(rtDir, EntropicSessionService.ACTIVE_STATE_FILE).delete() }
                runCatching { File(rtDir, EntropicContracts.FILE_NODES_STATE).delete() }
                if (currentPhaseRaw != EntropicSessionService.PHASE_STOPPED) {
                    EntropicContracts.writeTextAtomic(phaseFile, "${EntropicSessionService.PHASE_STOPPED}\n")
                }
            }
        }
        val sessionPhase = if (sessionLive) EntropicContracts.readSessionPhase(appCtx) else EntropicSessionService.PHASE_STOPPED
        val liveHydrants = if (sessionLive) readLiveHydrants(appCtx) else emptyList()
        val hydrantById = liveHydrants.associateBy { it.distroId }

        val phantomUnlocked = PhantomProcessGate.isUnlocked(appCtx, prefs)
        val hasBlueprint = ConduitAdapterStore.hasValidBlueprint(appCtx)
        val curDeploying = activeDeployingId
        val curUninstalling = synchronized(activeUninstallingLock) { activeUninstalling.toSet() }

        val distroMap = LinkedHashMap<String, DistroUiStatus>()
        for (def in catalog.allDistros()) {
            val cfg = prefs.getDistroConfig(def.id, def.defaultDe)
            val fsReady = EntropicContracts.isDistroFilesystemReady(appCtx, def.id)
            val installed = cfg.isDeployed && fsReady
            val ad = if (installed) ConduitAdapterStore.loadPrimary(appCtx, def.id) else null
            val activePipe = cfg.latchedPipe ?: cfg.gpuPipe
            val activeDriver = if (cfg.displayDriver != DisplayDriver.AUTO) {
                cfg.displayDriver
            } else {
                cfg.latchedDisplayDriver ?: DisplayDriver.X11_ZINK_HWC
            }
            distroMap[def.id] = DistroUiStatus(
                distroId = def.id,
                installed = installed,
                deploying = (curDeploying == def.id),
                uninstalling = (def.id in curUninstalling),
                liveHydrant = hydrantById[def.id],
                adapterPct = ad?.scorecard?.percentage,
                adapterHasGlovebox = ad != null && (ad.gloveboxEntries.isNotEmpty() || ad.gloveboxGlobalMask != 0),
                adapterOrigin = ad?.buildMode.orEmpty(),
                guiTier = cfg.guiTier,
                deFlavor = cfg.deFlavor,
                activePipe = activePipe,
                displayDriver = activeDriver,
                customLabel = cfg.customLabel,
                lastError = cfg.lastError
            )
        }

        val candidate = AppUiSnapshot(
            revision = _state.value.revision,
            sessionLive = sessionLive,
            sessionPhase = sessionPhase,
            phantomUnlocked = phantomUnlocked,
            activeDistroId = global.activeDistroId,
            liveHydrants = liveHydrants,
            distros = distroMap,
            deployingId = curDeploying,
            uninstallingIds = curUninstalling,
            hasMasterBlueprint = hasBlueprint
        )

        val prev = _state.value
        if (prev.revision == 0L || !prev.contentEquals(candidate)) {
            val updated = candidate.copy(revision = revGen.incrementAndGet())
            _state.value = updated
            if (prev.revision > 0L) {
                EntropicUiCompanion.notifyProviderChanged(appCtx)
            }
            return updated
        }
        return prev
    }

    /**
     * Lifecycle-scoped reactive observer: immediately refreshes on STARTED, polls cross-process
     * :session state cleanly every [pollIntervalMs] ONLY while visible, and invokes [onUpdate] on
     * the Main thread whenever the snapshot changes.
     */
    fun observeLive(
        owner: LifecycleOwner,
        context: Context,
        pollIntervalMs: Long = 1500L,
        onUpdate: (AppUiSnapshot) -> Unit
    ) {
        val appCtx = context.applicationContext
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch(Dispatchers.IO) {
                    while (isActive) {
                        runCatching { refreshNow(appCtx) }
                        delay(pollIntervalMs)
                    }
                }
                var lastRev = -1L
                state.collect { snap ->
                    if (snap.revision > 0L && snap.revision != lastRev) {
                        lastRev = snap.revision
                        onUpdate(snap)
                    }
                }
            }
        }
    }

    private fun readLiveHydrants(context: Context): List<LiveHydrantSnapshot> {
        val rtDir = EntropicContracts.entropicRuntimeDir(context)
        val f = File(rtDir, EntropicContracts.FILE_NODES_STATE)
        if (!f.isFile) {
            val af = File(rtDir, EntropicSessionService.ACTIVE_STATE_FILE)
            if (!af.isFile) return emptyList()
            val active = runCatching { JSONObject(af.readText()) }.getOrNull() ?: return emptyList()
            val id = active.optString("distro_id").orEmpty()
            val ph = active.optString("session_phase").orEmpty()
            if (id.isBlank() || ph == EntropicSessionService.PHASE_STOPPED) return emptyList()
            return listOf(
                LiveHydrantSnapshot(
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
                        LiveHydrantSnapshot(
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
}
